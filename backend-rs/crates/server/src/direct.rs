//! Opt-in TLS 1.3 ALPN for the existing duplex relay. No HTTP parsing or
//! application frames on this route until the gateway admits the bearer.
use crate::net::{Handler, observe};
use aether_core::http::{DelayedRelayHandshake, RemoteAddr, boxed};
use bytes::Bytes;
use http_body::Frame;
use http_body_util::BodyExt;
use std::{
    convert::Infallible,
    io,
    net::SocketAddr,
    pin::Pin,
    sync::Arc,
    task::{Context, Poll},
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt},
    sync::{SemaphorePermit, mpsc},
    time::timeout,
};

pub const ALPN: &[u8] = b"aether-relay/1";
const MAX_AUTH: usize = 4096;
const WRITE: Duration = Duration::from_secs(120);
struct Input(mpsc::Receiver<Bytes>);
impl http_body::Body for Input {
    type Data = Bytes;
    type Error = Infallible;
    fn poll_frame(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Result<Frame<Bytes>, Infallible>>> {
        self.0.poll_recv(cx).map(|b| b.map(|bytes| Ok(Frame::data(bytes))))
    }
}
async fn credentials(stream: &mut (impl AsyncRead + Unpin)) -> io::Result<http::HeaderValue> {
    let n = usize::from(stream.read_u16().await?);
    if !(8..=MAX_AUTH).contains(&n) {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let mut data = vec![0; n];
    stream.read_exact(&mut data).await?;
    if !data.starts_with(b"Bearer ") {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let mut value = http::HeaderValue::from_bytes(&data).map_err(|_| io::ErrorKind::InvalidData)?;
    value.set_sensitive(true);
    Ok(value)
}
pub async fn serve<T: AsyncRead + AsyncWrite + Unpin, H: Handler>(
    mut tls: T,
    handler: &H,
    peer: SocketAddr,
    limit: Duration,
    slot: Option<SemaphorePermit<'_>>,
) -> io::Result<()> {
    let auth = timeout(limit, credentials(&mut tls)).await??;
    let slow = slot.is_some();
    drop(slot);
    observe(b"direct_tls");
    let (tx, response) = admit(handler, peer, limit, auth, slow, None).await?;
    let status = response.status();
    timeout(WRITE, async {
        tls.write_u16(status.as_u16()).await?;
        tls.flush().await
    })
    .await??;
    if status != http::StatusCode::OK {
        return Ok(());
    }
    forward(tls, tx, response).await
}

async fn admit<H: Handler>(
    handler: &H,
    peer: SocketAddr,
    limit: Duration,
    auth: http::HeaderValue,
    slow: bool,
    dedicated: Option<aether_core::http::DedicatedRelay>,
) -> io::Result<(mpsc::Sender<Bytes>, aether_core::http::Response)> {
    let (tx, rx) = mpsc::channel(1);
    let mut req = http::Request::post("/v1/relay/stream")
        .header(http::header::CONTENT_TYPE, "application/vnd.aether.frames")
        .header(http::header::AUTHORIZATION, auth)
        .body(boxed(Input(rx)))
        .map_err(|_| io::ErrorKind::InvalidData)?;
    req.extensions_mut().insert(RemoteAddr(peer));
    if let Some(transport) = dedicated {
        req.extensions_mut().insert(transport);
    }
    if slow {
        req.extensions_mut().insert(DelayedRelayHandshake);
    }
    let response = timeout(limit, handler.handle(req)).await?;
    Ok((tx, response))
}

pub async fn records<H: Handler>(
    conn: &quinn::Connection,
    handler: &H,
    peer: SocketAddr,
    limit: Duration,
) -> io::Result<()> {
    let (mut send, recv, auth) = timeout(limit, async {
        let (send, mut recv) = conn.accept_bi().await?;
        let auth = credentials(&mut recv).await?;
        Ok::<_, io::Error>((send, recv, auth))
    })
    .await??;
    observe(b"quic_records");
    let path = conn.clone();
    let dedicated = aether_core::http::DedicatedRelay {
        contact_probes: true,
        id: path.stable_id(),
        retire: Arc::new(move || path.close(0u32.into(), b"replaced relay")),
    };
    let (tx, response) = admit(handler, peer, limit, auth, false, Some(dedicated)).await?;
    let status = response.status();
    timeout(limit, send.write_u16(status.as_u16())).await??;
    if status != http::StatusCode::OK {
        send.finish().map_err(io::Error::other)?;
        let _ = timeout(limit, send.stopped()).await;
        return Ok(());
    }
    let (app, link) = tokio::io::duplex(8192);
    tokio::select! {
    r=aether_records::pump(conn,send,recv,link)=>r,
    ()=probe_slow_records(conn)=>Ok(()),
    r=forward(app,tx,response)=>r,
    }
}

// An ACK for offset zero cannot advance the sender's watch (initially zero).
// It is an ack-eliciting datagram, never evidence of application progress.
// Keep it out of the queue when there is already useful work to transmit.
fn should_probe(rtt: Duration, quiet: Duration, space: usize) -> bool {
    rtt >= Duration::from_secs(1) && quiet >= Duration::from_secs(7) && space == aether_records::BUFFER
}

async fn probe_slow_records(conn: &quinn::Connection) {
    let counts = || {
        let stats = conn.stats();
        (stats.udp_tx.datagrams, stats.udp_rx.datagrams)
    };
    let mut last = counts();
    let mut idle = tokio::time::Instant::now();
    loop {
        let interval = if conn.rtt() < Duration::from_secs(1) { 7 } else { 1 };
        tokio::time::sleep(Duration::from_secs(interval)).await;
        let current = counts();
        if current != last {
            last = current;
            idle = tokio::time::Instant::now();
        } else if should_probe(conn.rtt(), idle.elapsed(), conn.datagram_send_buffer_space()) {
            let _ = timeout(Duration::from_millis(100), conn.send_datagram_wait(Bytes::from_static(&[0; 8]))).await;
            idle = tokio::time::Instant::now();
        }
    }
}

async fn forward<T: AsyncRead + AsyncWrite + Unpin>(
    tls: T,
    tx: mpsc::Sender<Bytes>,
    response: aether_core::http::Response,
) -> io::Result<()> {
    let mut body = response.into_body();
    let (mut reader, mut writer) = tokio::io::split(tls);
    let input = async {
        let mut buf = vec![0; 8192];
        loop {
            let n = reader.read(&mut buf).await?;
            if n == 0 || tx.send(Bytes::copy_from_slice(&buf[..n])).await.is_err() {
                return Ok(());
            }
        }
    };
    let output = async {
        while let Some(frame) = body.frame().await {
            let data =
                frame.map_err(|_| io::ErrorKind::BrokenPipe)?.into_data().map_err(|_| io::ErrorKind::InvalidData)?;
            timeout(WRITE, async {
                writer.write_all(&data).await?;
                writer.flush().await
            })
            .await??;
        }
        Ok(())
    };
    tokio::select! {r=input=>r,r=output=>r}
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn idle_fast_or_queued_sessions_do_not_probe() {
        let space = aether_records::BUFFER;
        let idle = Duration::from_secs(7);
        let slow = Duration::from_secs(2);
        assert!(!should_probe(Duration::from_millis(80), idle, space));
        assert!(!should_probe(slow, Duration::from_secs(6), space));
        assert!(!should_probe(slow, idle, space - 1));
        assert!(should_probe(slow, idle, space));
    }

    struct Echo;
    impl Handler for Echo {
        async fn handle(&self, req: aether_core::http::Request) -> aether_core::http::Response {
            assert_eq!(req.uri().path(), "/v1/relay/stream");
            assert!(req.extensions().get::<RemoteAddr>().is_some());
            let value = &req.headers()[http::header::AUTHORIZATION];
            assert!(value.is_sensitive());
            if value != "Bearer fixture" {
                return aether_core::http::status(http::StatusCode::UNAUTHORIZED);
            }
            http::Response::new(req.into_body())
        }
    }
    #[tokio::test]
    async fn bounded_auth_and_existing_stream_framing() {
        for (token, status) in [("Bearer fixture", 200u16), ("Bearer expired", 401u16)] {
            let (mut client, server) = tokio::io::duplex(1024);
            let job = tokio::spawn(serve(server, &Echo, ([127, 0, 0, 1], 1).into(), Duration::from_secs(2), None));
            client.write_u16(token.len() as u16).await.unwrap();
            client.write_all(token.as_bytes()).await.unwrap();
            assert_eq!(client.read_u16().await.unwrap(), status);
            if status == 200 {
                let raw = [0, 0, 0, 3, 1, 2, 3];
                client.write_all(&raw).await.unwrap();
                let mut reply = [0; 7];
                client.read_exact(&mut reply).await.unwrap();
                assert_eq!(reply, raw);
            }
            drop(client);
            job.await.unwrap().unwrap();
        }
        for mut invalid in [&b"\0\0"[..], &b"\x10\x01"[..], &b"\0\x08Bearer \n"[..]] {
            assert!(credentials(&mut invalid).await.is_err());
        }
    }
}
