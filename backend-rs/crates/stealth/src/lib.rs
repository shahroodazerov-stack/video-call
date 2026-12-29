//! Anti-censorship stealth transport crate shared by `aether-server`, `aether-bridge`,
//! and the Android native JNI library (`native/relay-h3`).
//!
//! Layers:
//! * [`x25519`]: constant-time RFC 7748 X25519 for persistent static bridge keys.
//! * [`reality`]: REALITY-style TLS 1.3 camouflage (<700 B cold handshake, cover SNI, standard
//!   `h2`/`http/1.1` ALPN only, transparent raw-TCP splice to the real cover site on active probes).
//! * [`cdn`]: CDN-compatible HTTP/1.1 WebSocket fronting (Cloudflare / ArvanCloud / Fastly) with
//!   inner end-to-end encrypted REALITY authentication.
//! * [`mux`]: blackout-resumable channel multiplexer (authenticated relay, unauthenticated sealed
//!   sender, REST/media HTTP proxy, TCP-tunneled TURN) with a 64 KiB replay ring buffer.
//! * [`descriptor`]: signed `aether-bridge://v1/...` URI codec for zero-leak bridge rotation.

pub mod call;
pub mod cdn;
pub mod descriptor;
pub mod mux;
pub mod reality;
pub mod x25519;

use tokio::net::TcpStream;

/// Applies constrained-link TCP socket hints (544 B MSS, TCP_NODELAY, optional thin linear timeouts)
/// for reliable 320 b/s operation through lossy throttled links.
pub fn tune_slow_tcp(stream: &TcpStream, enable_thin_linear: bool) {
    let _ = stream.set_nodelay(true);
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        let sock = socket2::SockRef::from(stream);
        let _ = sock.set_tcp_mss(544);
        if enable_thin_linear {
            let _ = sock.set_tcp_thin_linear_timeouts(true);
        }
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    let _ = enable_thin_linear;
}

/// Clamps kernel TCP send/receive buffers when running in a memory-constrained micro/edge profile so
/// tens of thousands of mostly-idle stealth sockets do not pin megabytes of kernel `sk_buff` RAM.
pub fn tune_socket_buffers(stream: &TcpStream, buf_bytes: Option<usize>) {
    let Some(bytes) = buf_bytes else {
        return;
    };
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        let sock = socket2::SockRef::from(stream);
        let _ = sock.set_recv_buffer_size(bytes);
        let _ = sock.set_send_buffer_size(bytes);
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    let _ = (stream, bytes);
}
