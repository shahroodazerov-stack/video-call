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

const FRAME: usize = 256 << 10;
const PROTOCOL: &str = "aether.relay.v1";

// Use the kernel's bounded linear retry policy for sparse interactive writes
// only after WebSocket negotiation. A kernel without this option retains its
// normal backoff. Never change global settings or the TLS handshake.
#[cfg(any(target_os = "android", target_os = "linux"))]
fn thin_stream(socket: &tokio::net::TcpStream) -> std::io::Result<()> {
    use std::os::fd::AsRawFd;
    let enabled: libc::c_int = 1;
    // SAFETY: the borrowed socket and initialized integer outlive this synchronous
    // setsockopt call, which copies exactly one integer and retains no pointer.
    let rc = unsafe {
        libc::setsockopt(
            socket.as_raw_fd(),
            libc::IPPROTO_TCP,
            libc::TCP_THIN_LINEAR_TIMEOUTS,
            std::ptr::addr_of!(enabled).cast(),
            std::mem::size_of_val(&enabled) as libc::socklen_t,
        )
    };
    if rc == 0 {
        Ok(())
    } else {
        Err(std::io::Error::last_os_error())
    }
}

pub(super) async fn connect(
    addr: SocketAddr,
    url: Uri,
    roots: rustls::RootCertStore,
    mut outbound: mpsc::Receiver<Bytes>,
    listener: &mut impl Listener,
) -> Result<i32> {
    // Offer the same first share that the gateway selected on the platform WebSocket.
    // Keep the supported groups and TLS 1.3 validation. No changes to the QUIC client.
    let mut provider = rustls::crypto::ring::default_provider();
    provider
        .kx_groups
        .sort_by_key(|g| g.name() != rustls::NamedGroup::secp384r1);
    let mut tls = rustls::ClientConfig::builder_with_provider(Arc::new(provider))
        .with_protocol_versions(&[&rustls::version::TLS13])?
        .with_root_certificates(roots)
        .with_no_client_auth();
    tls.alpn_protocols = vec![b"http/1.1".to_vec()];
    let host = url.host().ok_or("host")?.trim_matches(['[', ']']);
    let name = rustls::pki_types::ServerName::try_from(host.to_owned())?;
    let socket = if addr.is_ipv4() {
        TcpSocket::new_v4()?
    } else {
        TcpSocket::new_v6()?
    };
    #[cfg(any(target_os = "android", target_os = "linux"))]
    let _ = socket2::SockRef::from(&socket).set_tcp_mss(512);
    let tcp = tokio::time::timeout(Duration::from_secs(90), socket.connect(addr)).await??;
    tcp.set_nodelay(true)?;
    let stream = tokio_rustls::TlsConnector::from(Arc::new(tls))
        .connect(name, tcp)
        .await?;
    let verified = stream.get_ref().1;
    if verified.alpn_protocol() != Some(b"http/1.1") {
        return Err("ALPN".into());
    }
    let mut bearer = header::HeaderValue::from_bytes(
        &listener.authorize(verified.peer_certificates().ok_or("no identity")?)?,
    )?;
    if !bearer.as_bytes().starts_with(b"Bearer ") {
        return Err("missing auth".into());
    }
    bearer.set_sensitive(true);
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
    #[cfg(any(target_os = "android", target_os = "linux"))]
    let _ = thin_stream(ws.get_ref().get_ref().0);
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

#[cfg(all(test, target_os = "linux"))]
#[tokio::test]
async fn kernel_accepts_thin_stream_option_on_established_loopback() {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let client = tokio::net::TcpStream::connect(listener.local_addr().unwrap())
        .await
        .unwrap();
    let (_peer, _) = listener.accept().await.unwrap();
    thin_stream(&client).unwrap();
}
