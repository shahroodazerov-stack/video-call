//! Optional direct TLS WebSocket for a constrained first connection.
use super::{Listener, Result};
use bytes::Bytes;
use futures_util::{SinkExt, StreamExt};
use http::{header, Uri};
use std::{net::SocketAddr, sync::Arc, time::Duration};
use tokio::{net::TcpSocket, sync::mpsc};
use tokio_tungstenite::tungstenite::{
    client::IntoClientRequest, protocol::WebSocketConfig, Error, Message,
};

const DIRECT: &[u8] = b"aether-relay/1";
const FRAME: usize = 256 << 10;
const PROTOCOL: &str = "aether.relay.v1";

pub(super) async fn connect(
    addr: SocketAddr,
    url: Uri,
    roots: rustls::RootCertStore,
    mut outbound: mpsc::Receiver<Bytes>,
    listener: &mut impl Listener,
) -> Result<i32> {
    // Use the same hybrid-first key exchange policy as the QUIC connector.
    let provider = rustls::crypto::aws_lc_rs::default_provider();
    let mut tls = rustls::ClientConfig::builder_with_provider(Arc::new(provider))
        .with_protocol_versions(&[&rustls::version::TLS13])?
        .with_root_certificates(roots)
        .with_no_client_auth();
    // This connector creates a fresh verifier and store for each connection.
    // RFC 9149 avoids paying for tickets that cannot be reused by this instance.
    tls.send_ticket_request = Some(rustls::client::TicketRequest {
        new_session_count: 0,
        resumption_count: 0,
    });
    tls.alpn_protocols = vec![DIRECT.to_vec(), b"http/1.1".to_vec()];
    let host = url.host().ok_or("host")?.trim_matches(['[', ']']);
    let name = rustls::pki_types::ServerName::try_from(host.to_owned())?;
    let socket = if addr.is_ipv4() {
        TcpSocket::new_v4()?
    } else {
        TcpSocket::new_v6()?
    };
    #[cfg(any(target_os = "android", target_os = "linux"))]
    // Bound retransmissions in both directions, including server flights
    // and coalesced records outside write_ordered. Leave room for the
    // encrypted 384-byte write and TCP options within one segment.
    let _ = socket2::SockRef::from(&socket).set_tcp_mss(544);
    let started = tokio::time::Instant::now();
    let connected = tokio::time::timeout(Duration::from_secs(90), socket.connect(addr)).await?;
    // Internal selection only. Never return this signal after TLS starts.
    // Keep a slow socket alive for the full exchange instead of abandoning
    // its SYN and starting a second connection behind it.
    if url.path() == "/v1/relay/auto" && started.elapsed() < Duration::from_millis(900) {
        return Ok(-2);
    }
    let tcp = connected?;
    tcp.set_nodelay(true)?;
    let slow = started.elapsed() >= Duration::from_millis(900);
    let tcp = Startup::new(tcp, slow);
    let stream = tokio_rustls::TlsConnector::from(Arc::new(tls))
        .connect(name, tcp)
        .await?;
    let verified = stream.get_ref().1;
    let compact = verified.alpn_protocol() == Some(DIRECT);
    if !compact && verified.alpn_protocol() != Some(b"http/1.1") {
        return Err("ALPN".into());
    }
    let mut bearer = header::HeaderValue::from_bytes(
        &listener.authorize(verified.peer_certificates().ok_or("no identity")?)?,
    )?;
    if !bearer.as_bytes().starts_with(b"Bearer ") {
        return Err("missing auth".into());
    }
    bearer.set_sensitive(true);
    if compact {
        return direct(stream, bearer.as_bytes(), outbound, listener, |_tls| {
            #[cfg(any(target_os = "android", target_os = "linux"))]
            let _ = socket2::SockRef::from(&_tls.get_ref().0.inner).set_tcp_cork(false);
            // Only observe a delayed connection. A duplicate descriptor is held
            // by the writer task and never used to read or write application data.
            if started.elapsed() >= Duration::from_secs(3) {
                socket2::SockRef::from(&_tls.get_ref().0.inner)
                    .try_clone()
                    .ok()
            } else {
                None
            }
        })
        .await;
    }
    #[cfg(any(target_os = "android", target_os = "linux"))]
    let _ = socket2::SockRef::from(&stream.get_ref().0.inner).set_tcp_cork(false);
    let authority = url.authority().ok_or("authority")?;
    let mut request = format!("wss://{authority}/v1/relay/ws").into_client_request()?;
    request.headers_mut().insert(header::AUTHORIZATION, bearer);
    request.headers_mut().insert(
        header::SEC_WEBSOCKET_PROTOCOL,
        header::HeaderValue::from_static(PROTOCOL),
    );
    let config = WebSocketConfig::default()
        .write_buffer_size(0)
        .max_write_buffer_size(FRAME + 1024)
        .max_frame_size(Some(FRAME))
        .max_message_size(Some(FRAME));
    let (mut ws, response) =
        match tokio_tungstenite::client_async_with_config(request, stream, Some(config)).await {
            Ok(pair) => pair,
            Err(Error::Http(r)) => return Ok(r.status().as_u16().into()),
            Err(e) => return Err(e.into()),
        };
    if response
        .headers()
        .get(header::SEC_WEBSOCKET_PROTOCOL)
        .and_then(|s| s.to_str().ok())
        != Some(PROTOCOL)
    {
        return Err("missing subprotocol".into());
    }
    listener.ready()?;
    loop {
        tokio::select! {
            data=outbound.recv()=>match data {
                Some(data) if !data.is_empty() && data.len()<=FRAME =>ws.send(Message::Binary(data)).await?,
                Some(_)=>return Err("invalid frame".into()),
                None=>break,
            },
            item=ws.next()=>match item.transpose()?{
                Some(Message::Binary(data)) if !data.is_empty() =>listener.receive(&data)?,
                Some(Message::Ping(_))=>ws.flush().await?,
                Some(Message::Pong(_))=>{},
                Some(Message::Close(_))|None=>break,
                _=>return Err("expected binary".into()),
            }
        }
    }
    Ok(0)
}

// One bounded preface, then the same uint32 big-endian frames as the H3 relay.
// Do not reconnect using a different protocol after a refusal.
async fn direct<T: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin>(
    mut stream: T,
    auth: &[u8],
    mut outbound: mpsc::Receiver<Bytes>,
    listener: &mut impl Listener,
    authenticated: impl FnOnce(&T) -> Option<socket2::Socket>,
) -> Result<i32> {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    if !(8..=4096).contains(&auth.len()) {
        return Err("authorization length".into());
    }
    let mut prefix = Vec::with_capacity(auth.len() + 2);
    prefix.extend_from_slice(&(auth.len() as u16).to_be_bytes());
    prefix.extend_from_slice(auth);
    stream.write_all(&prefix).await?;
    drop(prefix);
    stream.flush().await?;
    let status = http::StatusCode::from_u16(stream.read_u16().await?)?;
    if status != http::StatusCode::OK {
        return Ok(status.as_u16().into());
    }
    let monitor = authenticated(&stream);
    listener.direct_ready()?;
    let (mut reader, mut writer) = tokio::io::split(stream);
    let send = async {
        while let Some(data) = outbound.recv().await {
            if !(1..=FRAME).contains(&data.len()) {
                return Err("frame too large".into());
            }
            let mut bytes = Vec::with_capacity(4 + data.len());
            bytes.extend_from_slice(&(data.len() as u32).to_be_bytes());
            bytes.extend_from_slice(&data);
            write_ordered(&mut writer, &bytes, monitor.as_ref()).await?;
        }
        Ok::<i32, Box<dyn std::error::Error>>(0)
    };
    let receive = async {
        loop {
            let n = reader.read_u32().await? as usize;
            if !(1..=FRAME).contains(&n) {
                return Err("invalid frame".into());
            }
            let mut frame = vec![0; n];
            reader.read_exact(&mut frame).await?;
            listener.receive(&frame)?;
        }
    };
    tokio::select! {r=send=>r,r=receive=>r}
}

#[cfg(test)]
#[tokio::test]
async fn direct_preface_and_frame_bounds() {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    #[derive(Default)]
    struct Sink {
        ready: bool,
        frames: usize,
    }
    impl Listener for Sink {
        fn authorize(
            &mut self,
            _: &[rustls::pki_types::CertificateDer<'static>],
        ) -> Result<Vec<u8>> {
            unreachable!()
        }
        fn ready(&mut self) -> Result<()> {
            self.ready = true;
            Ok(())
        }
        fn receive(&mut self, data: &[u8]) -> Result<()> {
            assert_eq!(data, [1, 2, 3]);
            self.frames += 1;
            Ok(())
        }
    }
    for status in [401u16, 200] {
        let (client, mut server) = tokio::io::duplex(128);
        let mut sink = Sink::default();
        let (tx, rx) = mpsc::channel(1);
        tx.send(Bytes::from_static(&[1, 2, 3])).await.unwrap();
        let job = tokio::spawn(async move {
            let mut preface = [0; 16];
            server.read_exact(&mut preface).await.unwrap();
            assert_eq!(&preface, b"\x00\x0eBearer fixture");
            server.write_u16(status).await.unwrap();
            if status == 200 {
                let mut frame = [0; 7];
                server.read_exact(&mut frame).await.unwrap();
                assert_eq!(frame, [0, 0, 0, 3, 1, 2, 3]);
                server.write_all(&frame).await.unwrap();
                server.write_u32(u32::MAX).await.unwrap();
            }
        });
        let mut authenticated = false;
        let result = direct(client, b"Bearer fixture", rx, &mut sink, |_| {
            authenticated = true;
            None
        })
        .await;
        assert_eq!(authenticated, status == 200);
        job.await.unwrap();
        assert_eq!(sink.ready, status == 200);
        assert_eq!(sink.frames, usize::from(status == 200));
        if status == 200 {
            assert_eq!(result.unwrap_err().to_string(), "invalid frame")
        } else {
            assert_eq!(result.unwrap(), 401)
        }
    }
}

// Limit queued bytes for a delayed, multi-segment relay write. Each chunk
// remains inside the verified TLS session and the frame prefix is unchanged.
// Bound all pacing pauses together, even if TCP stops making progress.
fn write_size(length: usize, delayed: bool) -> usize {
    if delayed && (897..=4096).contains(&length) {
        384
    } else {
        length.max(1)
    }
}

async fn write_ordered(
    writer: &mut (impl tokio::io::AsyncWrite + Unpin),
    bytes: &[u8],
    monitor: Option<&socket2::Socket>,
) -> std::io::Result<()> {
    use tokio::io::AsyncWriteExt;
    #[cfg(any(target_os = "android", target_os = "linux"))]
    let mut pauses = 0;
    for (_i, part) in bytes
        .chunks(write_size(bytes.len(), monitor.is_some()))
        .enumerate()
    {
        #[cfg(any(target_os = "android", target_os = "linux"))]
        if let Some(socket) = monitor {
            while _i > 0 && pauses < 48 && outstanding(socket) {
                tokio::time::sleep(Duration::from_secs(1)).await;
                pauses += 1;
            }
            // A sample can become available only after the first authenticated
            // write. Never request linear retries on an unmeasured socket.
            let _ = socket.set_tcp_thin_linear_timeouts(measured_slow_path(socket));
        }
        writer.write_all(part).await?;
        writer.flush().await?;
    }
    Ok(())
}

#[cfg(any(target_os = "android", target_os = "linux"))]
fn outstanding(socket: &socket2::Socket) -> bool {
    // tcpi_unacked reports segments in flight. No positive application
    // acknowledgement or delivery is inferred from these TCP counters.
    info(socket).is_some_and(|p| p[6] != 0)
}

#[cfg(test)]
#[tokio::test]
async fn bounded_stream_writes_preserve_bytes_and_small_frames() {
    assert_eq!(write_size(836, true), 836);
    assert_eq!(write_size(1670, false), 1670);
    assert_eq!(write_size(1670, true), 384);
    assert_eq!(write_size(65536, true), 65536);
    let socket = socket2::Socket::new(socket2::Domain::IPV4, socket2::Type::STREAM, None).unwrap();
    let data = vec![17; 1670];
    let mut output = Vec::new();
    write_ordered(&mut output, &data, Some(&socket))
        .await
        .unwrap();
    assert_eq!(output, data);
}

// Linux UAPI tcp_info has a stable prefix shared with Android. Only read
// through tcpi_rtt. A SYN or TLS retry can leave the kernel without an RTT
// sample even after a lengthy connection setup, so elapsed time is insufficient.
#[cfg(any(target_os = "android", target_os = "linux"))]
fn measured_slow_path(stream: &impl std::os::fd::AsRawFd) -> bool {
    info(stream).as_ref().is_some_and(linear_candidate)
}
#[cfg(any(target_os = "android", target_os = "linux"))]
fn info(stream: &impl std::os::fd::AsRawFd) -> Option<[u32; 18]> {
    let mut prefix = [0u32; 18];
    let mut size = std::mem::size_of_val(&prefix) as libc::socklen_t;
    // SAFETY: a live borrowed socket, a writable initialized 72-byte buffer and
    // its exact byte length are held throughout this synchronous getsockopt.
    let result = unsafe {
        libc::getsockopt(
            stream.as_raw_fd(),
            libc::IPPROTO_TCP,
            libc::TCP_INFO,
            prefix.as_mut_ptr().cast(),
            &mut size,
        )
    };
    checked_info(result, size, prefix)
}
#[cfg(any(target_os = "android", target_os = "linux"))]
fn checked_info(result: i32, size: libc::socklen_t, prefix: [u32; 18]) -> Option<[u32; 18]> {
    (result == 0 && size as usize == std::mem::size_of_val(&prefix)).then_some(prefix)
}
#[cfg(any(target_os = "android", target_os = "linux"))]
fn linear_candidate(prefix: &[u32; 18]) -> bool {
    // tcpi_rto at byte 8 and tcpi_rtt at byte 68, both microseconds.
    prefix[17] >= 1_000_000 && prefix[2] >= prefix[17]
}

#[cfg(all(test, target_os = "linux"))]
#[tokio::test]
async fn sparse_retries_require_a_real_slow_sample() {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let client = tokio::net::TcpStream::connect(listener.local_addr().unwrap())
        .await
        .unwrap();
    let (_peer, _) = listener.accept().await.unwrap();
    assert!(!measured_slow_path(&client));
    assert_eq!(platform_write_state(std::os::fd::AsFd::as_fd(&client)), 0);
    let mut example = [0; 18];
    example[2] = 120_000_000;
    assert!(!linear_candidate(&example));
    example[17] = 5_000_000;
    assert!(checked_info(0, 68, example).is_none());
    assert!(checked_info(-1, 72, example).is_none());
    assert!(linear_candidate(&example));
    example[2] = 4_000;
    assert!(!linear_candidate(&example));
}

use std::{
    future::Future,
    io,
    pin::Pin,
    task::{Context, Poll},
};
use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};

// Bound the first flight on delayed TCP connections. A full hybrid ClientHello
// is larger than one segment. Keep the TLS byte stream intact, yielding between
// segments until the first server bytes. No delay on normal connections.
struct Startup {
    inner: tokio::net::TcpStream,
    starting: bool,
    pause: Option<Pin<Box<tokio::time::Sleep>>>,
    holds: u8,
}
impl Startup {
    fn new(inner: tokio::net::TcpStream, starting: bool) -> Self {
        Self {
            inner,
            starting,
            pause: None,
            holds: 0,
        }
    }
}
impl AsyncRead for Startup {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        let before = buf.filled().len();
        let result = Pin::new(&mut self.inner).poll_read(cx, buf);
        if self.starting && buf.filled().len() > before {
            self.starting = false;
            self.pause = None;
            // Pack Finished with the following verified preface where possible.
            // The kernel's partial-frame timer caps each cork at 200ms.
            #[cfg(any(target_os = "linux", target_os = "android"))]
            let _ = socket2::SockRef::from(&self.inner).set_tcp_cork(true);
        }
        result
    }
}
impl AsyncWrite for Startup {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        data: &[u8],
    ) -> Poll<io::Result<usize>> {
        if !self.starting || data.is_empty() {
            return Pin::new(&mut self.inner).poll_write(cx, data);
        }
        if let Some(wait) = self.pause.as_mut() {
            std::task::ready!(wait.as_mut().poll(cx));
            self.pause = None;
        }
        #[cfg(any(target_os = "android", target_os = "linux"))]
        if let Some(sample) = info(&self.inner) {
            // Use the same measured RTT and RTO guard as post-authentication
            // writes. Leave room for the kernel to repair previous segments.
            let _ = socket2::SockRef::from(&self.inner)
                .set_tcp_thin_linear_timeouts(linear_candidate(&sample));
            if sample[6] >= 2 && self.holds < 40 {
                self.holds += 1;
                let mut timer = Box::pin(tokio::time::sleep(Duration::from_secs(1)));
                if timer.as_mut().poll(cx).is_pending() {
                    self.pause = Some(timer);
                    return Poll::Pending;
                }
            }
        }
        let result = Pin::new(&mut self.inner).poll_write(cx, &data[..data.len().min(384)]);
        if matches!(result, Poll::Ready(Ok(n)) if n > 0) {
            self.pause = Some(Box::pin(tokio::time::sleep(Duration::from_secs(7))));
        }
        result
    }
    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner).poll_flush(cx)
    }
    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner).poll_shutdown(cx)
    }
}
#[cfg(test)]
#[tokio::test]
async fn delayed_startup_bounds_first_write_only() {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let tcp = tokio::net::TcpStream::connect(listener.local_addr().unwrap())
        .await
        .unwrap();
    let (mut peer, _) = listener.accept().await.unwrap();
    let mut client = Startup::new(tcp, true);
    let bytes = [42; 1536];
    assert_eq!(client.write(&bytes).await.unwrap(), 384);
    assert!(
        tokio::time::timeout(Duration::from_millis(50), client.write(&bytes[384..]))
            .await
            .is_err()
    );
    peer.write_u8(1).await.unwrap();
    assert_eq!(client.read_u8().await.unwrap(), 1);
    tokio::time::timeout(Duration::from_secs(1), client.write_all(&bytes[384..]))
        .await
        .unwrap()
        .unwrap();
    let mut got = [0; 1536];
    peer.read_exact(&mut got).await.unwrap();
    assert_eq!(got, bytes);
}

#[cfg(any(target_os = "android", target_os = "linux"))]
pub(super) fn platform_write_state(fd: std::os::fd::BorrowedFd<'_>) -> i32 {
    let Some(sample) = info(&fd) else { return -1 };
    let slow = linear_candidate(&sample);
    let _ = socket2::SockRef::from(&fd).set_tcp_thin_linear_timeouts(slow);
    // Return a bounded hint only, never ACK state or message progress.
    if sample[6] > 0 {
        1
    } else {
        0
    }
}
