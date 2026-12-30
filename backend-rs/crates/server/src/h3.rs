//! The UDP side of the gateway: HTTP/3 over QUIC on the same port number as the TCP listener, serving the same
//! routes. The Android client's primary relay transport is a Cronet bidirectional stream (`POST /v1/relay/stream`)
//! over HTTP/3, so a phone keeps its session across Wi-Fi ↔ cellular hand-overs (QUIC connection migration) and a
//! lost packet stalls only its own stream.
//!
//! Resource posture, matching the TCP listener:
//! * by default no server keep-alive: the phone's adaptive heartbeat decides when its radio wakes; the idle timeout (the
//!   lower of ours and Cronet's 300 s) reaps silent peers;
//! * small flow-control windows (a relay stream carries kilobytes), few concurrent streams, datagrams off by default;
//! * admission by a semaphore: past `max_connections`, new handshakes are refused instead of buffered.

use crate::net::Handler;
use aether_core::http::{BoxError, RemoteAddr, Response, boxed};
use bytes::{Buf, Bytes};
use h3::server::RequestStream;
use http_body::{Body as _, Frame};
use std::net::SocketAddr;
use std::pin::Pin;
use std::sync::Arc;
use std::task::{Context, Poll};
use std::time::Duration;
use tokio::sync::{Semaphore, watch};

/// HTTP/3 `H3_EXCESSIVE_LOAD` (RFC 9114 §8.1): the peer is generating excessive load.
const H3_EXCESSIVE_LOAD: u32 = 0x107;

/// Tunables of the QUIC listener.
#[derive(Debug, Clone)]
pub struct Limits {
    /// Concurrent QUIC connections admitted.
    pub max_connections: usize,
    /// Dedicated intermittent-link listener only. Never use PING as evidence of application progress.
    pub contact_probes: bool,
    /// Whether this endpoint also advertises the coded record protocol.
    pub records: bool,
    /// Idle timeout we advertise (the effective one is the lower of both peers').
    pub idle_timeout: Duration,
    /// Deadline for the handshake plus the first request's headers.
    pub header_timeout: Duration,
    /// Concurrent client-initiated request streams per connection.
    pub max_streams: u32,
    /// Per-stream receive window.
    pub stream_window: u32,
    /// Per-connection receive window.
    pub conn_window: u32,
    /// Connections one network may hold, counted once the handshake has proven the source address (an Initial's
    /// address can be spoofed, and a spoofer must not be able to spend a victim network's share).
    pub per_network: Arc<crate::peers::PeerLimit>,
    /// Connection counters (shared with `/metrics`).
    pub gauge: Arc<crate::metrics::ConnGauge>,
    /// Live peer connection registry (shared with the local operator dashboard).
    pub peers: Option<Arc<crate::telemetry::PeerRegistry>>,
}

impl Default for Limits {
    fn default() -> Self {
        Limits {
            max_connections: 100_000,
            contact_probes: false,
            records: false,
            idle_timeout: Duration::from_secs(300),
            header_timeout: Duration::from_secs(30),
            // quinn pre-allocates state for every stream the peer may open, so this is memory per connection. A phone
            // needs its relay stream plus a few concurrent REST or media requests; past the limit it waits for credit.
            max_streams: 16,
            stream_window: 256 << 10,
            conn_window: 1 << 20,
            per_network: crate::peers::PeerLimit::new(crate::peers::DEFAULT_PER_NETWORK),
            gauge: Arc::default(),
            peers: None,
        }
    }
}

impl Limits {
    /// Compact QUIC limits for memory-constrained deployments when HTTP/3 is explicitly enabled.
    pub fn micro() -> Self {
        Limits {
            idle_timeout: Duration::from_secs(120),
            max_streams: 4,
            stream_window: 32 << 10,
            conn_window: 128 << 10,
            ..Self::default()
        }
    }
}

/// Opens the QUIC endpoint on `addr` (dual-stack wildcard falls back to IPv4 like the TCP side).
pub fn bind(
    addr: SocketAddr,
    crypto: quinn::crypto::rustls::QuicServerConfig,
    limits: &Limits,
) -> std::io::Result<quinn::Endpoint> {
    let mut transport = quinn::TransportConfig::default();
    // Let QUIC schedule probes even when application datagrams are stalled
    // behind its congestion window. Only enabled on the opt-in listener.
    let fixed_probes = limits.contact_probes;
    if limits.records {
        transport.congestion_controller_factory(Arc::new(quinn::congestion::BbrConfig::default()));
    }
    transport
        .max_idle_timeout(quinn::IdleTimeout::try_from(limits.idle_timeout).ok())
        .keep_alive_interval(fixed_probes.then_some(Duration::from_secs(4)))
        .max_concurrent_bidi_streams(limits.max_streams.into())
        // HTTP/3 needs the client's control and two QPACK streams; nothing else is accepted.
        .max_concurrent_uni_streams(4u32.into())
        .stream_receive_window(limits.stream_window.into())
        .receive_window(limits.conn_window.into())
        .send_window(u64::from(limits.conn_window))
        .datagram_receive_buffer_size(limits.contact_probes.then_some(aether_records::BUFFER))
        .datagram_send_buffer_size(aether_records::BUFFER)
        // A connection keeps a transmit buffer sized for its largest GSO batch for life; relay traffic is small
        // frames, so one datagram per send keeps that buffer at one MTU.
        .enable_segmentation_offload(false);
    let mut server = quinn::ServerConfig::with_crypto(Arc::new(crypto));
    server.transport_config(Arc::new(transport));
    // Phones roam between networks; quinn validates the new path before using it.
    server.migration(true);
    let socket = match std::net::UdpSocket::bind(addr) {
        Err(e) if addr.ip().is_unspecified() && addr.is_ipv6() && e.raw_os_error() == Some(97) => {
            std::net::UdpSocket::bind(SocketAddr::from(([0, 0, 0, 0], addr.port())))?
        }
        r => r?,
    };
    quinn::Endpoint::new(quinn::EndpointConfig::default(), Some(server), socket, Arc::new(quinn::TokioRuntime))
}

/// Serves HTTP/3 until `shutdown` flips to true, then sends GOAWAY on every connection and waits at most `drain`
/// for in-flight requests before closing the endpoint.
pub async fn serve<H: Handler>(
    endpoint: quinn::Endpoint,
    handler: Arc<H>,
    limits: Limits,
    mut shutdown: watch::Receiver<bool>,
    drain: Duration,
) {
    let permits = Arc::new(Semaphore::new(limits.max_connections));
    let limits = Arc::new(limits);
    loop {
        let incoming = tokio::select! {
            i = endpoint.accept() => match i { Some(i) => i, None => break },
            _ = shutdown.changed() => break,
        };
        let Ok(permit) = permits.clone().try_acquire_owned() else {
            limits.gauge.refused();
            incoming.refuse();
            continue;
        };
        let handler = handler.clone();
        let limits = limits.clone();
        let stop = shutdown.clone();
        let open = limits.gauge.open();
        tokio::spawn(async move {
            let _permit = permit;
            let _open = open;
            connection(incoming, handler, &limits, stop).await;
        });
    }
    endpoint.set_server_config(None);
    let _ = tokio::time::timeout(drain, endpoint.wait_idle()).await;
    endpoint.close(quinn::VarInt::from_u32(0), b"shutting down");
}

async fn connection<H: Handler>(
    incoming: quinn::Incoming,
    handler: Arc<H>,
    limits: &Limits,
    mut stop: watch::Receiver<bool>,
) {
    crate::net::observe(b"quic_initial");
    let setup = async {
        let conn = incoming.await.ok()?;
        crate::net::observe(b"quic_negotiated");
        let peer = conn.remote_address();
        let Some(slot) = limits.per_network.admit(peer.ip()) else {
            limits.gauge.refused_network();
            conn.close(quinn::VarInt::from_u32(H3_EXCESSIVE_LOAD), b"too many connections from this network");
            return None;
        };
        if limits.contact_probes
            && conn
                .handshake_data()
                .and_then(|h| h.downcast::<quinn::crypto::rustls::HandshakeData>().ok())
                .and_then(|h| h.protocol)
                .as_deref()
                == Some(aether_records::ALPN)
        {
            return Some((None, peer, slot, conn));
        }
        let h3 = h3::server::builder()
            .max_field_section_size(16 << 10)
            .send_grease(false)
            .build::<_, Bytes>(h3_quinn::Connection::new(conn.clone()))
            .await
            .ok()?;
        Some((Some(h3), peer, slot, conn))
    };
    // Transient futures are boxed so they do not inflate the task, which lives as long as the connection: an idle
    // phone then costs the connection state, not the largest future it ever awaited.
    let Ok(Some((h3, peer, _slot, conn))) = Box::pin(tokio::time::timeout(limits.header_timeout, setup)).await else {
        crate::net::observe(b"quic_setup_failed");
        return;
    };
    let peer_handle = limits.peers.as_ref().map(|reg| reg.register(peer, "quic"));
    let Some(mut h3) = h3 else {
        if !*stop.borrow() {
            tokio::select! {
                _ = crate::direct::records(&conn, &*handler, peer, limits.header_timeout) => {},
                _ = stop.changed() => {},
                () = crate::telemetry::wait_kicked(peer_handle.as_ref()) => {
                    conn.close(0u32.into(), b"operator disconnect");
                }
            }
        }
        return;
    };
    let mut stopping = *stop.borrow();
    if stopping {
        let _ = Box::pin(h3.shutdown(0)).await;
    }
    // A peer that opens no request is closed, however diligently it keeps the connection alive.
    // A reachable idle peer can ACK QUIC probes indefinitely. Bound the time without
    // inbound stream traffic separately. Header deadlines and admission still apply.
    let mut streams = conn.stats().frame_rx.stream;
    let idle = tokio::time::sleep(limits.idle_timeout);
    tokio::pin!(idle);
    let mut requested = false;
    loop {
        let resolver = tokio::select! {
            () = tokio::time::sleep(limits.header_timeout), if !requested => return,
            () = crate::telemetry::wait_kicked(peer_handle.as_ref()) => {
                conn.close(0u32.into(), b"operator disconnect");
                return;
            }
            () = &mut idle, if limits.contact_probes => {
                let current = conn.stats().frame_rx.stream;
                if current == streams {
                    conn.close(0u32.into(), b"idle stream");
                    return;
                }
                streams = current;
                idle.as_mut().reset(tokio::time::Instant::now() + limits.idle_timeout);
                continue;
            }
            r = Box::pin(h3.accept()) => match r {
                Ok(Some(r)) => r,
                // Closed by the peer, idle timeout, GOAWAY completed, or a protocol error.
                _ => return,
            },
            _ = stop.changed(), if !stopping => {
                stopping = true;
                let _ = Box::pin(h3.shutdown(0)).await;
                continue;
            }
        };
        requested = true;
        let handler = handler.clone();
        let header_timeout = limits.header_timeout;
        let transport = conn.clone();
        let contact_probes = limits.contact_probes;
        let window = u64::from(limits.conn_window);
        tokio::spawn(async move {
            let resolve = Box::pin(tokio::time::timeout(header_timeout, resolver.resolve_request()));
            let Ok(Ok((req, stream))) = resolve.await else { return };
            #[cfg(all(feature = "software-observer", target_os = "linux"))]
            crate::net::observe(match req.uri().path() {
                "/v1/relay/stream" => b"h3_stream",
                _ => b"h3_other",
            });
            let mut req = req;
            let mut path = None;
            if req.uri().path() == "/v1/relay/stream"
                && req.headers().get("aether-relay-mode").is_some_and(|v| v == "dedicated-v1")
            {
                if contact_probes && req.method() == http::Method::POST {
                    path = Some((transport.clone(), window));
                }
                req.extensions_mut().insert(aether_core::http::DedicatedRelay {
                    contact_probes,
                    id: transport.stable_id(),
                    retire: Arc::new(move || transport.close(0u32.into(), b"replaced relay")),
                });
            }
            respond(&*handler, req, stream, peer, path).await;
        });
    }
}

fn relay_window(normal: u64, rtt: Duration) -> u64 {
    if rtt >= Duration::from_secs(1) { normal.min(850) } else { normal }
}

#[test]
fn long_path_limits_do_not_increase_operator_caps() {
    assert_eq!(relay_window(512, Duration::from_secs(3)), 512);
    assert_eq!(relay_window(1 << 20, Duration::from_secs(3)), 850);
    assert_eq!(relay_window(1 << 20, Duration::from_millis(90)), 1 << 20);
}

type Stream = RequestStream<h3_quinn::BidiStream<Bytes>, Bytes>;

async fn respond<H: Handler>(
    handler: &H,
    req: http::Request<()>,
    stream: Stream,
    peer: SocketAddr,
    path: Option<(quinn::Connection, u64)>,
) {
    let (mut send, recv) = stream.split();
    let mut req = req.map(|()| boxed(RecvBody { recv: Some(recv) }));
    req.extensions_mut().insert(RemoteAddr(peer));
    // A relay stream keeps this task alive for the whole session; the router's future is done once the response
    // head exists, so it lives on the heap only that long.
    let resp: Response = Box::pin(handler.handle(req)).await;
    let (mut parts, mut body) = resp.into_parts();
    strip_connection_headers(&mut parts.headers);
    if Box::pin(send.send_response(http::Response::from_parts(parts, ()))).await.is_err() {
        return;
    }
    while let Some(frame) = std::future::poll_fn(|cx| Pin::new(&mut body).poll_frame(cx)).await {
        let sent = match frame {
            Ok(f) => match f.into_data() {
                Ok(data) if data.is_empty() => Ok(()),
                Ok(data) => {
                    // Keep successive relay frames from merging into long retransmission trains.
                    // This changes local write credit only, never the peer's flow-control limits.
                    if let Some((conn, normal)) = &path {
                        conn.set_send_window(relay_window(*normal, conn.rtt()));
                    }
                    send.send_data(data).await
                }
                Err(f) => match f.into_trailers() {
                    Ok(trailers) => send.send_trailers(trailers).await,
                    Err(_) => Ok(()),
                },
            },
            Err(_) => {
                send.stop_stream(h3::error::Code::H3_INTERNAL_ERROR);
                return;
            }
        };
        if sent.is_err() {
            return;
        }
    }
    let _ = send.finish().await;
}

/// Connection-specific fields are malformed in HTTP/3 (RFC 9114 §4.2); handlers written for HTTP/1.1 may set them.
fn strip_connection_headers(h: &mut http::HeaderMap) {
    for name in [
        http::header::CONNECTION,
        http::header::TRANSFER_ENCODING,
        http::header::UPGRADE,
        http::HeaderName::from_static("keep-alive"),
        http::HeaderName::from_static("proxy-connection"),
    ] {
        h.remove(name);
    }
}

/// A request body read from the h3 stream.
struct RecvBody {
    recv: Option<RequestStream<h3_quinn::RecvStream, Bytes>>,
}

impl http_body::Body for RecvBody {
    type Data = Bytes;
    type Error = BoxError;

    fn poll_frame(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Result<Frame<Bytes>, BoxError>>> {
        let Some(recv) = self.recv.as_mut() else { return Poll::Ready(None) };
        match recv.poll_recv_data(cx) {
            Poll::Pending => Poll::Pending,
            Poll::Ready(Ok(Some(mut buf))) => Poll::Ready(Some(Ok(Frame::data(buf.copy_to_bytes(buf.remaining()))))),
            Poll::Ready(Ok(None)) => {
                self.recv = None;
                Poll::Ready(None)
            }
            Poll::Ready(Err(e)) => {
                self.recv = None;
                Poll::Ready(Some(Err(Box::new(e))))
            }
        }
    }

    fn is_end_stream(&self) -> bool {
        self.recv.is_none()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use aether_core::http::Request;

    /// `GET /hello` answers with the peer's address; `POST /echo` streams the request body straight back, frame by
    /// frame, the way the relay stream interleaves both directions.
    struct Echo;

    impl Handler for Echo {
        async fn handle(&self, req: Request) -> Response {
            match req.uri().path() {
                "/hello" => {
                    let peer = req.extensions().get::<RemoteAddr>().map(|a| a.0.ip().to_string());
                    let mut r =
                        http::Response::new(boxed(http_body_util::Full::new(Bytes::from(peer.unwrap_or_default()))));
                    r.headers_mut().insert(http::header::CONNECTION, http::HeaderValue::from_static("close"));
                    r
                }
                _ => http::Response::new(req.into_body()),
            }
        }
    }

    async fn client(id: &crate::tls::Identity, server: SocketAddr) -> quinn::Connection {
        let mut roots = rustls::RootCertStore::empty();
        roots.add(id.certificate().leaf()).unwrap();
        let provider = Arc::new(rustls::crypto::CryptoProvider {
            cipher_suites: vec![rustls::crypto::ring::cipher_suite::TLS13_AES_128_GCM_SHA256],
            ..rustls_graviola::default_provider()
        });
        let mut tls = rustls::ClientConfig::builder_with_provider(provider)
            .with_protocol_versions(&[&rustls::version::TLS13])
            .unwrap()
            .with_root_certificates(roots)
            .with_no_client_auth();
        tls.alpn_protocols = vec![b"h3".to_vec()];
        let crypto = quinn::crypto::rustls::QuicClientConfig::try_from(tls).unwrap();
        let mut ep = quinn::Endpoint::client("127.0.0.1:0".parse().unwrap()).unwrap();
        ep.set_default_client_config(quinn::ClientConfig::new(Arc::new(crypto)));
        ep.connect(server, "localhost").unwrap().await.unwrap()
    }

    #[tokio::test]
    async fn pings_alone_cannot_keep_idle_streams_open() {
        let id = crate::tls::Identity::load(None, None, &[]).unwrap();
        let limits = Limits { contact_probes: true, idle_timeout: Duration::from_secs(9), ..Limits::default() };
        let endpoint =
            bind("127.0.0.1:0".parse().unwrap(), crate::tls::quic_config(&id, false).unwrap(), &limits).unwrap();
        let addr = endpoint.local_addr().unwrap();
        let (_stop, rx) = watch::channel(false);
        let server = tokio::spawn(serve(endpoint, Arc::new(Echo), limits, rx, Duration::from_secs(2)));
        let conn = client(&id, addr).await;
        let (mut driver, mut send) = ::h3::client::new(h3_quinn::Connection::new(conn.clone())).await.unwrap();
        let drive = tokio::spawn(async move { std::future::poll_fn(|cx| driver.poll_close(cx)).await });
        let mut s = send.send_request(http::Request::post("https://localhost/echo").body(()).unwrap()).await.unwrap();
        s.send_data(Bytes::from_static(b"active")).await.unwrap();
        assert_eq!(s.recv_response().await.unwrap().status(), 200);
        assert!(s.recv_data().await.unwrap().is_some());
        let err = tokio::time::timeout(Duration::from_secs(25), conn.closed()).await.unwrap();
        assert!(matches!(err, quinn::ConnectionError::ApplicationClosed(ref e) if e.reason == b"idle stream"[..]));
        assert!(conn.stats().frame_rx.ping > 0);
        drive.abort();
        server.abort();
    }

    #[tokio::test]
    async fn requests_and_full_duplex_streams_over_http3() {
        let id = crate::tls::Identity::load(None, None, &[]).unwrap();
        let limits = Limits::default();
        let endpoint =
            bind("127.0.0.1:0".parse().unwrap(), crate::tls::quic_config(&id, false).unwrap(), &limits).unwrap();
        let addr = endpoint.local_addr().unwrap();
        let (stop_tx, stop_rx) = watch::channel(false);
        let server = tokio::spawn(serve(endpoint, Arc::new(Echo), limits, stop_rx, Duration::from_secs(2)));

        let conn = client(&id, addr).await;
        let (mut driver, mut send) = ::h3::client::new(h3_quinn::Connection::new(conn)).await.unwrap();
        let drive = tokio::spawn(async move { std::future::poll_fn(|cx| driver.poll_close(cx)).await });

        let mut s = send.send_request(http::Request::get("https://localhost/hello").body(()).unwrap()).await.unwrap();
        s.finish().await.unwrap();
        let resp = s.recv_response().await.unwrap();
        assert_eq!(resp.status(), 200);
        assert!(resp.headers().get(http::header::CONNECTION).is_none(), "connection-specific field leaked");
        let mut body = Vec::new();
        while let Some(mut chunk) = s.recv_data().await.unwrap() {
            body.extend_from_slice(&chunk.copy_to_bytes(chunk.remaining()));
        }
        assert_eq!(body, b"127.0.0.1");

        // Each frame comes back before the next is sent: the response streams while the request is still open.
        let mut s = send.send_request(http::Request::post("https://localhost/echo").body(()).unwrap()).await.unwrap();
        s.send_data(Bytes::from_static(b"frame-1")).await.unwrap();
        assert_eq!(s.recv_response().await.unwrap().status(), 200);
        let mut got = s.recv_data().await.unwrap().unwrap();
        assert_eq!(got.copy_to_bytes(got.remaining()), &b"frame-1"[..]);
        s.send_data(Bytes::from_static(b"frame-2")).await.unwrap();
        let mut got = s.recv_data().await.unwrap().unwrap();
        assert_eq!(got.copy_to_bytes(got.remaining()), &b"frame-2"[..]);
        s.finish().await.unwrap();
        assert!(s.recv_data().await.unwrap().is_none());

        // Shutdown: GOAWAY, then the endpoint closes once the client is gone.
        stop_tx.send(true).unwrap();
        drop(send);
        let _ = tokio::time::timeout(Duration::from_secs(5), drive).await;
        tokio::time::timeout(Duration::from_secs(5), server).await.unwrap().unwrap();
    }
}
