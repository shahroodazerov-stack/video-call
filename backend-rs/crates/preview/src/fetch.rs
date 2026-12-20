//! The anonymous upstream client (Go `NewClient` + `get`, contract §3.6–3.7).
//!
//! Every request is a fresh GET carrying only `Host`, `User-Agent`, `Accept` and `Accept-Encoding: gzip`: no cookie
//! jar, no proxy, nothing from the client's request. Names are resolved here and every resolved address must be
//! public and on port 80/443 before it is dialled, so DNS rebinding cannot reach an internal service. Redirects
//! are followed by hand (at most two, i.e. three requests) and every hop is re-validated. Bodies are bounded after
//! gzip decoding, so a compression bomb costs at most the limit.

use crate::gourl::{self, GoUrl};
use crate::netpolicy::{self, Policy};
use bytes::Bytes;
use http_body_util::{BodyExt, Empty};
use hyper_util::rt::TokioIo;
use rustls_pki_types::ServerName;
use std::io::Write;
use std::net::{IpAddr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::net::TcpStream;
use tokio::time::Instant;

pub(crate) const USER_AGENT: &str = "AetherLinkPreview/1.0 (+privacy proxy; no cookies)";
const DIAL_TIMEOUT: Duration = Duration::from_secs(5);
const TLS_TIMEOUT: Duration = Duration::from_secs(5);
const HEADER_TIMEOUT: Duration = Duration::from_secs(6);
/// `len(via) >= maxRedirects` fails, so three requests at most.
const MAX_REQUESTS: usize = 3;

/// The ways a fetch can fail; each maps to one response (§3.3).
#[derive(Debug, PartialEq, Eq)]
pub(crate) enum FetchError {
    /// Dial guard or redirect policy (422 `BLOCKED_DESTINATION`).
    Blocked,
    /// The content type is not the one asked for (422 `NOT_HTML` for pages).
    WrongType,
    /// A strict body limit was exceeded.
    TooLarge,
    /// Anything else (502 `UPSTREAM`).
    Upstream(&'static str),
}

/// A fetched body and the URL of the request that produced it.
pub(crate) struct Fetched {
    pub body: Vec<u8>,
    pub final_url: GoUrl,
}

/// What a fetch asks for.
pub(crate) struct Want {
    pub accept: &'static str,
    pub limit: usize,
    pub type_ok: fn(&[u8]) -> bool,
    /// Cut bodies over the limit instead of failing (an HTML head is all that is needed).
    pub truncate: bool,
}

/// The upstream client.
pub(crate) struct Fetcher {
    tls: tokio_rustls::TlsConnector,
    policy: Policy,
}

impl Fetcher {
    /// TLS 1.2 and 1.3 on graviola, verified against the Mozilla roots (`webpki-roots`) plus `extra_roots`.
    pub(crate) fn new(
        policy: Policy,
        extra_roots: &[rustls_pki_types::CertificateDer<'static>],
    ) -> Result<Fetcher, rustls::Error> {
        let mut roots = rustls::RootCertStore { roots: webpki_roots::TLS_SERVER_ROOTS.to_vec() };
        for r in extra_roots {
            roots.add(r.clone())?;
        }
        let mut config = rustls::ClientConfig::builder_with_provider(Arc::new(rustls_graviola::default_provider()))
            .with_safe_default_protocol_versions()?
            .with_root_certificates(roots)
            .with_no_client_auth();
        config.alpn_protocols = vec![b"http/1.1".to_vec()];
        Ok(Fetcher { tls: tokio_rustls::TlsConnector::from(Arc::new(config)), policy })
    }

    /// Go `get`: follows redirects under the policy and returns the final 2xx body.
    pub(crate) async fn get(&self, url: &GoUrl, want: &Want, deadline: Instant) -> Result<Fetched, FetchError> {
        let mut current = url.clone();
        let mut requests = 0;
        loop {
            requests += 1;
            // net/http's NewRequest: `http://h:/` is requested (and reported) as `http://h/`.
            current.remove_empty_port();
            let resp = tokio::time::timeout_at(deadline, self.request(&current, want.accept, deadline))
                .await
                .map_err(|_| FetchError::Upstream("timeout"))??;
            let status = resp.status().as_u16();
            let location = resp.headers().get(http::header::LOCATION).map(|v| v.as_bytes().to_vec());
            if matches!(status, 301 | 302 | 303 | 307 | 308)
                && let Some(location) = location
            {
                if requests >= MAX_REQUESTS {
                    return Err(FetchError::Upstream("too many redirects"));
                }
                let mut next = current.join(&location).map_err(|_| FetchError::Upstream("bad redirect"))?;
                // CheckRedirect: validateURL(target, nil); a failure is the dial guard's error.
                if netpolicy::validate(&next.to_bytes(), &self.policy.extra_ports).is_err() {
                    return Err(FetchError::Blocked);
                }
                next.clear_fragment();
                current = next;
                continue;
            }
            if !(200..=299).contains(&status) {
                return Err(FetchError::Upstream("status"));
            }
            let content_type = resp.headers().get(http::header::CONTENT_TYPE).map(|v| v.as_bytes()).unwrap_or(b"");
            if !(want.type_ok)(content_type) {
                return Err(FetchError::WrongType);
            }
            let gzip = resp
                .headers()
                .get(http::header::CONTENT_ENCODING)
                .is_some_and(|v| v.as_bytes().eq_ignore_ascii_case(b"gzip"));
            let body = tokio::time::timeout_at(deadline, read_body(resp.into_body(), gzip, want.limit))
                .await
                .map_err(|_| FetchError::Upstream("timeout"))??;
            let body = match body {
                Body::Complete(b) => b,
                Body::Over(mut b) if want.truncate => {
                    b.truncate(want.limit);
                    b
                }
                Body::Over(_) => return Err(FetchError::TooLarge),
            };
            return Ok(Fetched { body, final_url: current });
        }
    }

    async fn request(
        &self,
        url: &GoUrl,
        accept: &'static str,
        deadline: Instant,
    ) -> Result<http::Response<hyper::body::Incoming>, FetchError> {
        let https = url.scheme.eq_ignore_ascii_case(b"https");
        let host = std::str::from_utf8(url.hostname()).map_err(|_| FetchError::Upstream("host"))?.to_owned();
        let port = match url.port() {
            b"" => {
                if https {
                    443
                } else {
                    80
                }
            }
            p => std::str::from_utf8(p).ok().and_then(|p| p.parse::<u16>().ok()).ok_or(FetchError::Upstream("port"))?,
        };
        let tcp = self.dial(&host, port, deadline).await?;
        let mut uri = url.request_uri();
        if uri.is_empty() {
            uri.push(b'/');
        }
        let host_header = &url.host;
        let req = http::Request::get(http::Uri::try_from(uri).map_err(|_| FetchError::Upstream("uri"))?)
            .header(
                http::header::HOST,
                http::HeaderValue::from_bytes(host_header).map_err(|_| FetchError::Upstream("host"))?,
            )
            .header(http::header::USER_AGENT, USER_AGENT)
            .header(http::header::ACCEPT, accept)
            .header(http::header::ACCEPT_ENCODING, "gzip")
            .body(Empty::<Bytes>::new())
            .map_err(|_| FetchError::Upstream("request"))?;
        if https {
            let name = ServerName::try_from(host).map_err(|_| FetchError::Upstream("server name"))?;
            let tls = tokio::time::timeout(TLS_TIMEOUT, self.tls.connect(name, tcp))
                .await
                .map_err(|_| FetchError::Upstream("tls timeout"))?
                .map_err(|_| FetchError::Upstream("tls"))?;
            send(tls, req).await
        } else {
            send(tcp, req).await
        }
    }

    /// Resolves `host` and dials the first address the dial guard admits.
    async fn dial(&self, host: &str, port: u16, deadline: Instant) -> Result<TcpStream, FetchError> {
        let addrs: Vec<SocketAddr> = match host.parse::<IpAddr>() {
            Ok(ip) => vec![SocketAddr::new(ip, port)],
            Err(_) => tokio::time::timeout_at(deadline, tokio::net::lookup_host((host, port)))
                .await
                .map_err(|_| FetchError::Upstream("dns timeout"))?
                .map_err(|_| FetchError::Upstream("dns"))?
                .collect(),
        };
        let allowed: Vec<SocketAddr> = addrs.into_iter().filter(|a| self.policy.may_dial(*a)).collect();
        if allowed.is_empty() {
            return Err(FetchError::Blocked);
        }
        for addr in allowed {
            let dial_deadline = deadline.min(Instant::now() + DIAL_TIMEOUT);
            if let Ok(Ok(s)) = tokio::time::timeout_at(dial_deadline, TcpStream::connect(addr)).await {
                let _ = s.set_nodelay(true);
                return Ok(s);
            }
        }
        Err(FetchError::Upstream("dial"))
    }
}

async fn send<S>(io: S, req: http::Request<Empty<Bytes>>) -> Result<http::Response<hyper::body::Incoming>, FetchError>
where
    S: AsyncRead + AsyncWrite + Send + Unpin + 'static,
{
    let (mut sender, conn) = hyper::client::conn::http1::Builder::new()
        .max_buf_size(64 << 10)
        .handshake(TokioIo::new(io))
        .await
        .map_err(|_| FetchError::Upstream("handshake"))?;
    // The connection task ends with the response body (or when it is dropped).
    tokio::spawn(async move {
        let _ = conn.await;
    });
    tokio::time::timeout(HEADER_TIMEOUT, sender.send_request(req))
        .await
        .map_err(|_| FetchError::Upstream("header timeout"))?
        .map_err(|_| FetchError::Upstream("request"))
}

enum Body {
    Complete(Vec<u8>),
    /// More than `limit` bytes arrived; holds at least `limit + 1` of them.
    Over(Vec<u8>),
}

/// A sink that keeps at most `cap` bytes and then refuses more, which stops a gzip decoder mid-stream.
struct Capped {
    buf: Vec<u8>,
    cap: usize,
}

impl Write for Capped {
    fn write(&mut self, data: &[u8]) -> std::io::Result<usize> {
        let room = self.cap - self.buf.len();
        if room == 0 {
            return Err(std::io::Error::other("limit"));
        }
        let n = room.min(data.len());
        self.buf.extend_from_slice(&data[..n]);
        Ok(n)
    }

    fn flush(&mut self) -> std::io::Result<()> {
        Ok(())
    }
}

/// Reads at most `limit + 1` decoded bytes.
async fn read_body(mut body: hyper::body::Incoming, gzip: bool, limit: usize) -> Result<Body, FetchError> {
    let cap = limit + 1;
    let mut plain = Capped { buf: Vec::new(), cap };
    let mut gz = gzip.then(|| flate2::write::GzDecoder::new(Capped { buf: Vec::new(), cap }));
    while let Some(frame) = body.frame().await {
        let frame = frame.map_err(|_| FetchError::Upstream("body"))?;
        let Ok(data) = frame.into_data() else { continue };
        let full = match gz.as_mut() {
            Some(d) => d.write_all(&data).is_err() && d.get_ref().buf.len() >= cap,
            None => plain.write_all(&data).is_err(),
        };
        if full {
            break;
        }
    }
    let buf = match gz {
        Some(mut d) => {
            if d.get_ref().buf.len() < cap && d.try_finish().is_err() && d.get_ref().buf.len() < cap {
                return Err(FetchError::Upstream("gzip"));
            }
            std::mem::take(&mut d.get_mut().buf)
        }
        None => plain.buf,
    };
    Ok(if buf.len() > limit { Body::Over(buf) } else { Body::Complete(buf) })
}

/// Re-export for the service: Go `url.ParseQuery(q).Get("url")`.
pub(crate) fn query_url(raw_query: &[u8]) -> Vec<u8> {
    gourl::query_get(raw_query, b"url")
}
