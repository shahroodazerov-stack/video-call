//! Outbound HTTPS plumbing shared by the transports: rustls client configs on the process-default crypto provider,
//! TCP dialling over a vetted address list, and a hyper connector for the pooled FCM client.
//!
//! Resource notes: one `ClientConfig` per transport (a few hundred bytes plus the shared, process-wide webpki trust
//! anchors), a 64-entry TLS session cache so reconnects resume instead of doing a full handshake, and no task per
//! connection beyond what hyper needs to drive an open one.

use crate::error::PushError;
use http::Uri;
use hyper::rt::{Read, ReadBufCursor, Write};
use hyper_util::client::legacy::connect::{Connected, Connection};
use hyper_util::rt::TokioIo;
use rustls::client::Resumption;
use rustls::crypto::CryptoProvider;
use rustls::{ClientConfig, RootCertStore};
use rustls_pki_types::ServerName;
use std::io;
use std::net::SocketAddr;
use std::pin::Pin;
use std::sync::{Arc, OnceLock};
use std::task::{Context, Poll};
use std::time::Duration;
use tokio::net::TcpStream;
use tokio_rustls::TlsConnector;
use tokio_rustls::client::TlsStream;

/// TLS sessions remembered for resumption, per transport.
const SESSION_CACHE: usize = 64;

/// The Mozilla root program (webpki-roots), built once per process and shared.
pub(crate) fn webpki_roots() -> Arc<RootCertStore> {
    static ROOTS: OnceLock<Arc<RootCertStore>> = OnceLock::new();
    ROOTS.get_or_init(|| Arc::new(RootCertStore { roots: webpki_roots::TLS_SERVER_ROOTS.to_vec() })).clone()
}

/// A client config on the process-default [`CryptoProvider`] (the server installs one at startup), trusting `roots`
/// (webpki-roots when `None`) and offering `alpn`. TLS 1.3 and 1.2 are both allowed: UnifiedPush servers are
/// self-hosted and not all of them speak 1.3.
pub(crate) fn client_config(roots: Option<Arc<RootCertStore>>, alpn: &[&[u8]]) -> Result<Arc<ClientConfig>, PushError> {
    let provider = CryptoProvider::get_default().cloned().ok_or(PushError::NoCryptoProvider)?;
    let mut cfg = ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()?
        .with_root_certificates(roots.unwrap_or_else(webpki_roots))
        .with_no_client_auth();
    cfg.alpn_protocols = alpn.iter().map(|p| p.to_vec()).collect();
    cfg.resumption = Resumption::in_memory_sessions(SESSION_CACHE);
    Ok(Arc::new(cfg))
}

fn invalid(msg: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, msg)
}

/// Host (without IPv6 brackets) and port of an `https` URI.
pub(crate) fn https_host_port(uri: &Uri) -> io::Result<(&str, u16)> {
    if uri.scheme_str() != Some("https") {
        return Err(invalid("only https is supported"));
    }
    let authority = uri.authority().ok_or_else(|| invalid("missing host"))?;
    if authority.as_str().contains('@') {
        return Err(invalid("credentials in the authority are refused"));
    }
    let host = authority.host().trim_start_matches('[').trim_end_matches(']');
    if host.is_empty() {
        return Err(invalid("missing host"));
    }
    Ok((host, authority.port_u16().unwrap_or(443)))
}

/// Dials the addresses in order and returns the first connection that opens.
pub(crate) async fn tcp_connect(addrs: &[SocketAddr]) -> io::Result<TcpStream> {
    let mut last = io::Error::new(io::ErrorKind::NotFound, "no address to dial");
    for addr in addrs {
        match TcpStream::connect(addr).await {
            Ok(s) => {
                // Small request/response exchanges: do not let Nagle hold the request back.
                let _ = s.set_nodelay(true);
                return Ok(s);
            }
            Err(e) => last = e,
        }
    }
    Err(last)
}

/// Runs the TLS handshake for `host` over `tcp`.
pub(crate) async fn tls_handshake(tls: &TlsConnector, host: &str, tcp: TcpStream) -> io::Result<TlsStream<TcpStream>> {
    let name = ServerName::try_from(host.to_owned()).map_err(|_| invalid("invalid server name"))?;
    tls.connect(name, tcp).await
}

/// A TLS connection as hyper sees it; reports a negotiated `h2` ALPN so the pooled client multiplexes requests over
/// one HTTP/2 connection.
pub(crate) struct TlsConn {
    io: TokioIo<TlsStream<TcpStream>>,
    h2: bool,
}

impl TlsConn {
    pub(crate) fn new(stream: TlsStream<TcpStream>) -> TlsConn {
        let h2 = stream.get_ref().1.alpn_protocol() == Some(b"h2");
        TlsConn { io: TokioIo::new(stream), h2 }
    }
}

impl Read for TlsConn {
    fn poll_read(self: Pin<&mut Self>, cx: &mut Context<'_>, buf: ReadBufCursor<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.get_mut().io).poll_read(cx, buf)
    }
}

impl Write for TlsConn {
    fn poll_write(self: Pin<&mut Self>, cx: &mut Context<'_>, buf: &[u8]) -> Poll<io::Result<usize>> {
        Pin::new(&mut self.get_mut().io).poll_write(cx, buf)
    }

    fn poll_flush(self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.get_mut().io).poll_flush(cx)
    }

    fn poll_shutdown(self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.get_mut().io).poll_shutdown(cx)
    }

    fn is_write_vectored(&self) -> bool {
        self.io.is_write_vectored()
    }

    fn poll_write_vectored(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        bufs: &[io::IoSlice<'_>],
    ) -> Poll<io::Result<usize>> {
        Pin::new(&mut self.get_mut().io).poll_write_vectored(cx, bufs)
    }
}

impl Connection for TlsConn {
    fn connected(&self) -> Connected {
        let c = Connected::new();
        if self.h2 { c.negotiated_h2() } else { c }
    }
}

/// Connector for operator-configured hosts (the FCM API and the OAuth token endpoint): system DNS, then TCP and TLS
/// under `timeout` each.
#[derive(Clone)]
pub(crate) struct HttpsConnector {
    tls: TlsConnector,
    timeout: Duration,
}

impl HttpsConnector {
    pub(crate) fn new(cfg: Arc<ClientConfig>, timeout: Duration) -> HttpsConnector {
        HttpsConnector { tls: TlsConnector::from(cfg), timeout }
    }

    async fn dial(self, uri: Uri) -> io::Result<TlsConn> {
        let (host, port) = https_host_port(&uri)?;
        let tcp = tokio::time::timeout(self.timeout, async {
            let addrs: Vec<SocketAddr> = tokio::net::lookup_host((host, port)).await?.collect();
            tcp_connect(&addrs).await
        })
        .await
        .map_err(|_| io::Error::new(io::ErrorKind::TimedOut, "connect timed out"))??;
        let tls = tokio::time::timeout(self.timeout, tls_handshake(&self.tls, host, tcp))
            .await
            .map_err(|_| io::Error::new(io::ErrorKind::TimedOut, "tls handshake timed out"))??;
        Ok(TlsConn::new(tls))
    }
}

impl tower_service::Service<Uri> for HttpsConnector {
    type Response = TlsConn;
    type Error = io::Error;
    type Future = Pin<Box<dyn std::future::Future<Output = io::Result<TlsConn>> + Send>>;

    fn poll_ready(&mut self, _cx: &mut Context<'_>) -> Poll<Result<(), Self::Error>> {
        Poll::Ready(Ok(()))
    }

    fn call(&mut self, uri: Uri) -> Self::Future {
        Box::pin(self.clone().dial(uri))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn hp(s: &str) -> io::Result<(String, u16)> {
        let uri: Uri = s.parse().map_err(|_| invalid("parse"))?;
        https_host_port(&uri).map(|(h, p)| (h.to_owned(), p))
    }

    #[test]
    fn host_port_extraction() {
        assert_eq!(hp("https://fcm.googleapis.com/v1").ok(), Some(("fcm.googleapis.com".into(), 443)));
        assert_eq!(hp("https://127.0.0.1:8443/x").ok(), Some(("127.0.0.1".into(), 8443)));
        assert_eq!(hp("https://[::1]:9/x").ok(), Some(("::1".into(), 9)));
        assert!(hp("http://example.com/").is_err());
        assert!(hp("https://user:pw@example.com/").is_err());
        assert!(hp("/relative").is_err());
    }

    #[test]
    fn config_requires_a_process_default_provider_or_works_with_one() {
        // Either no provider is installed in this test binary (a clear error, never a panic) or one is.
        match client_config(None, &[b"h2"]) {
            Ok(cfg) => assert_eq!(cfg.alpn_protocols, vec![b"h2".to_vec()]),
            Err(e) => assert!(matches!(e, PushError::NoCryptoProvider), "{e}"),
        }
        assert!(!webpki_roots().is_empty());
    }
}
