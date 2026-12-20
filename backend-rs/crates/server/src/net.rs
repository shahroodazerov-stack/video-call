//! The TCP side of the gateway: a TLS 1.3 listener serving HTTP/1.1 (+ WebSocket upgrades) and HTTP/2 from one
//! port, with connection admission, handshake/header timeouts and graceful shutdown.
//!
//! Resource posture (one small server, tens of thousands of mostly idle phones):
//! * no task per idle *request*: hyper parks idle keep-alive connections without allocating;
//! * HTTP/2 flow-control windows are kept small (a relay stream carries kilobytes, not megabytes), which bounds
//!   the buffers a slow reader can pin;
//! * admission is a semaphore: past `max_connections` new connections wait in the kernel backlog instead of
//!   consuming memory;
//! * the TLS handshake plus request headers must finish within `header_timeout` (slowloris protection that still
//!   admits a 2G phone behind a 15 s radio blackout).

use aether_core::http::{RemoteAddr, Request, Response, boxed};
use hyper::body::Incoming;
use hyper::service::service_fn;
use hyper_util::rt::{TokioExecutor, TokioIo, TokioTimer};
use hyper_util::server::conn::auto;
use hyper_util::server::graceful::GracefulShutdown;
use std::convert::Infallible;
use std::future::Future;
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{Semaphore, watch};
use tokio_rustls::TlsAcceptor;

/// Tunables of the TCP listener.
#[derive(Debug, Clone)]
pub struct Limits {
    /// Concurrent connections admitted (HTTP/1.1, HTTP/2 and upgraded WebSockets together).
    pub max_connections: usize,
    /// Deadline for the TLS handshake and the first request's headers.
    pub header_timeout: Duration,
    /// HTTP/2 concurrent streams per connection (a relay session holds one long-lived stream).
    pub h2_max_streams: u32,
    /// HTTP/2 per-stream receive window.
    pub h2_stream_window: u32,
    /// HTTP/2 per-connection receive window.
    pub h2_conn_window: u32,
    /// HTTP/2 PING interval used to detect dead peers (and keep NAT bindings open).
    pub h2_keepalive: Duration,
    /// Optional `Alt-Svc` value advertising HTTP/3.
    pub alt_svc: Option<http::HeaderValue>,
}

impl Default for Limits {
    fn default() -> Self {
        Limits {
            max_connections: 100_000,
            header_timeout: Duration::from_secs(30),
            h2_max_streams: 256,
            h2_stream_window: 256 << 10,
            h2_conn_window: 1 << 20,
            h2_keepalive: Duration::from_secs(30),
            alt_svc: None,
        }
    }
}

/// Request handler shared by every connection.
pub trait Handler: Send + Sync + 'static {
    /// Answers one request.
    fn handle(&self, req: Request) -> impl Future<Output = Response> + Send;
}

/// Binds `addr` with SO_REUSEADDR and a deep backlog.
pub fn bind(addr: SocketAddr) -> std::io::Result<TcpListener> {
    let socket = if addr.is_ipv4() { tokio::net::TcpSocket::new_v4()? } else { tokio::net::TcpSocket::new_v6()? };
    socket.set_reuseaddr(true)?;
    socket.set_nodelay(true)?;
    socket.bind(addr)?;
    socket.listen(4096)
}

/// Serves TLS connections from `listener` until `shutdown` flips to true, then drains in-flight connections for
/// at most `drain`.
pub async fn serve<H: Handler>(
    listener: TcpListener,
    acceptor: TlsAcceptor,
    handler: Arc<H>,
    limits: Limits,
    mut shutdown: watch::Receiver<bool>,
    drain: Duration,
) {
    let permits = Arc::new(Semaphore::new(limits.max_connections));
    let graceful = GracefulShutdown::new();
    let limits = Arc::new(limits);
    let mut builder = auto::Builder::new(TokioExecutor::new());
    builder
        .http1()
        .timer(TokioTimer::new())
        .header_read_timeout(limits.header_timeout)
        .keep_alive(true)
        .max_buf_size(64 << 10);
    builder
        .http2()
        .timer(TokioTimer::new())
        .max_concurrent_streams(limits.h2_max_streams)
        .initial_stream_window_size(limits.h2_stream_window)
        .initial_connection_window_size(limits.h2_conn_window)
        .adaptive_window(false)
        .max_frame_size(16 << 10)
        .max_send_buf_size(64 << 10)
        .max_header_list_size(16 << 10)
        .keep_alive_interval(Some(limits.h2_keepalive))
        .keep_alive_timeout(Duration::from_secs(20));
    let builder = Arc::new(builder);
    loop {
        let permit = tokio::select! {
            p = permits.clone().acquire_owned() => match p { Ok(p) => p, Err(_) => break },
            _ = shutdown.changed() => break,
        };
        let (tcp, peer) = tokio::select! {
            r = listener.accept() => match r {
                Ok(v) => v,
                Err(_) => {
                    // EMFILE/ENFILE or a transient network error: back off briefly instead of spinning.
                    tokio::time::sleep(Duration::from_millis(20)).await;
                    continue;
                }
            },
            _ = shutdown.changed() => break,
        };
        let _ = tcp.set_nodelay(true);
        let acceptor = acceptor.clone();
        let handler = handler.clone();
        let limits = limits.clone();
        let builder = builder.clone();
        let watcher = graceful.watcher();
        tokio::spawn(async move {
            let _permit = permit;
            let Some(tls) = handshake(&acceptor, tcp, limits.header_timeout).await else { return };
            let service = service_fn(move |req: hyper::Request<Incoming>| {
                let handler = handler.clone();
                let limits = limits.clone();
                async move {
                    let mut req = req.map(boxed);
                    req.extensions_mut().insert(RemoteAddr(peer));
                    let mut resp = handler.handle(req).await;
                    if let Some(v) = &limits.alt_svc {
                        resp.headers_mut().insert(http::header::ALT_SVC, v.clone());
                    }
                    Ok::<_, Infallible>(resp)
                }
            });
            let conn = builder.serve_connection_with_upgrades(TokioIo::new(tls), service);
            let _ = watcher.watch(conn.into_owned()).await;
        });
    }
    drop(listener);
    let _ = tokio::time::timeout(drain, graceful.shutdown()).await;
}

async fn handshake(
    acceptor: &TlsAcceptor,
    tcp: TcpStream,
    timeout: Duration,
) -> Option<tokio_rustls::server::TlsStream<TcpStream>> {
    tokio::time::timeout(timeout, acceptor.accept(tcp)).await.ok()?.ok()
}
