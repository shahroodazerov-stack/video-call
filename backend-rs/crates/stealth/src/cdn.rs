//! CDN-compatible HTTPS/WebSocket fronting transport (Cloudflare, Fastly, ArvanCloud).
//!
//! Outer HTTP upgrade looks identical to an ordinary Android browser WebSocket to a benign
//! telemetry/events path (`GET /api/v2/events HTTP/1.1`), carrying NO `Aether-*` headers,
//! NO `Sec-WebSocket-Protocol: aether.*`, and NO plaintext `Authorization: Bearer`.
//!
//! Inside the WebSocket binary stream, client and bridge run the exact same X25519
//! authenticated REALITY handshake (`client_handshake` / `server_accept`), so:
//! * Even the CDN operator terminating outer TLS cannot read inner auth tokens or frames.
//! * Unauthorized HTTP requests or active probes to the bridge receive a benign HTML/404 decoy.

use crate::reality::{
    AcceptOutcome, RealityClientConfig, RealityServerConfig, StealthError, StealthRecordStream, client_handshake,
    server_accept,
};
use base64::Engine;
use base64::engine::general_purpose::STANDARD;
use ring::digest::{Context, SHA1_FOR_LEGACY_USE_ONLY};
use ring::rand::{SecureRandom, SystemRandom};
use std::io;
use std::pin::Pin;
use std::task::{Context as TaskContext, Poll};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, ReadBuf};

pub const DEFAULT_COVER_PATH: &str = "/api/v2/events";
const BROWSER_USER_AGENT: &str =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
const WS_GUID: &str = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
const DECOY_HTTP_RESPONSE: &[u8] =
    b"HTTP/1.1 404 Not Found\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: 45\r\nConnection: close\r\n\r\n<!doctype html><html><body>404</body></html>\n";

/// Client configuration for CDN-fronted stealth WebSocket mode.
#[derive(Clone)]
pub struct CdnClientConfig {
    /// HTTP `Host` header (the worker/origin domain routed by the CDN edge).
    pub host_header: String,
    /// Benign cover path (e.g. `/api/v2/events`).
    pub cover_path: String,
    /// Inner REALITY config (authenticates to the bridge inside the CDN WebSocket).
    pub inner: RealityClientConfig,
}

/// Bridge-side configuration for accepting CDN-fronted stealth WebSockets.
#[derive(Clone)]
pub struct CdnServerConfig {
    pub expected_path: String,
    pub inner: RealityServerConfig,
}

/// Performs an innocent browser-like HTTP/1.1 WebSocket upgrade over an already-TLS-wrapped
/// CDN stream, then establishes the inner end-to-end encrypted REALITY session inside binary frames.
pub async fn cdn_client_connect<S: AsyncRead + AsyncWrite + Unpin + Send + 'static>(
    mut tls_stream: S,
    cfg: &CdnClientConfig,
    now_s: u64,
) -> Result<StealthRecordStream<WsStreamAdapter<S>>, StealthError> {
    let mut nonce = [0u8; 16];
    SystemRandom::new().fill(&mut nonce).map_err(|_| StealthError::Crypto("ws key rng"))?;
    let ws_key = STANDARD.encode(nonce);
    let expected_accept = ws_accept_key(&ws_key);

    let path = if cfg.cover_path.is_empty() { DEFAULT_COVER_PATH } else { cfg.cover_path.as_str() };
    let req = format!(
        "GET {path} HTTP/1.1\r\n\
         Host: {}\r\n\
         User-Agent: {BROWSER_USER_AGENT}\r\n\
         Upgrade: websocket\r\n\
         Connection: Upgrade\r\n\
         Sec-WebSocket-Key: {ws_key}\r\n\
         Sec-WebSocket-Version: 13\r\n\r\n",
        cfg.host_header
    );
    tls_stream.write_all(req.as_bytes()).await?;
    tls_stream.flush().await?;

    let response = read_http_head(&mut tls_stream).await?;
    let head = std::str::from_utf8(&response).map_err(|_| StealthError::Protocol("non-utf8 ws response"))?;
    if !head.starts_with("HTTP/1.1 101 ") {
        return Err(StealthError::Unauthorized);
    }
    let accept_ok = head.lines().any(|line| {
        line.split_once(':')
            .is_some_and(|(k, v)| k.eq_ignore_ascii_case("sec-websocket-accept") && v.trim() == expected_accept)
    });
    if !accept_ok {
        return Err(StealthError::Protocol("bad sec-websocket-accept"));
    }

    let ws_io = WsStreamAdapter::new(tls_stream, true);
    client_handshake(ws_io, &cfg.inner, now_s).await
}

/// Accepts an incoming CDN-fronted HTTP/1.1 WebSocket on the bridge. Non-matching paths or
/// unauthenticated probes receive a generic `404 Not Found` HTML decoy.
pub async fn cdn_server_accept<S: AsyncRead + AsyncWrite + Unpin + Send + 'static>(
    mut stream: S,
    cfg: &CdnServerConfig,
    now_s: u64,
) -> Result<Option<StealthRecordStream<WsStreamAdapter<S>>>, StealthError> {
    let head_bytes = match read_http_head(&mut stream).await {
        Ok(b) => b,
        Err(_) => {
            let _ = stream.write_all(DECOY_HTTP_RESPONSE).await;
            let _ = stream.shutdown().await;
            return Ok(None);
        }
    };
    let Ok(head) = std::str::from_utf8(&head_bytes) else {
        let _ = stream.write_all(DECOY_HTTP_RESPONSE).await;
        let _ = stream.shutdown().await;
        return Ok(None);
    };
    let mut lines = head.lines();
    let request_line = lines.next().unwrap_or_default();
    let expected_path = if cfg.expected_path.is_empty() { DEFAULT_COVER_PATH } else { cfg.expected_path.as_str() };
    let mut parts = request_line.split_whitespace();
    let method = parts.next().unwrap_or_default();
    let path = parts.next().unwrap_or_default();
    if method != "GET" || path != expected_path {
        let _ = stream.write_all(DECOY_HTTP_RESPONSE).await;
        let _ = stream.shutdown().await;
        return Ok(None);
    }
    let mut ws_key: Option<&str> = None;
    let mut has_upgrade = false;
    for line in lines {
        if let Some((k, v)) = line.split_once(':') {
            if k.eq_ignore_ascii_case("sec-websocket-key") {
                ws_key = Some(v.trim());
            } else if k.eq_ignore_ascii_case("upgrade") && v.trim().eq_ignore_ascii_case("websocket") {
                has_upgrade = true;
            }
        }
    }
    let Some(ws_key) = ws_key.filter(|_| has_upgrade) else {
        let _ = stream.write_all(DECOY_HTTP_RESPONSE).await;
        let _ = stream.shutdown().await;
        return Ok(None);
    };

    let accept = ws_accept_key(ws_key);
    let resp = format!(
        "HTTP/1.1 101 Switching Protocols\r\n\
         Upgrade: websocket\r\n\
         Connection: Upgrade\r\n\
         Sec-WebSocket-Accept: {accept}\r\n\r\n"
    );
    stream.write_all(resp.as_bytes()).await?;
    stream.flush().await?;

    let ws_io = WsStreamAdapter::new(stream, false);
    match server_accept(ws_io, &cfg.inner, now_s, None).await? {
        AcceptOutcome::Authenticated { stream, .. } => Ok(Some(*stream)),
        AcceptOutcome::Probe { mut stream, .. } => {
            let _ = stream.close_ws().await;
            Ok(None)
        }
    }
}

fn ws_accept_key(key: &str) -> String {
    let mut ctx = Context::new(&SHA1_FOR_LEGACY_USE_ONLY);
    ctx.update(key.as_bytes());
    ctx.update(WS_GUID.as_bytes());
    STANDARD.encode(ctx.finish().as_ref())
}

async fn read_http_head<S: AsyncRead + Unpin>(io: &mut S) -> Result<Vec<u8>, StealthError> {
    let mut buf = Vec::with_capacity(512);
    let mut byte = [0u8; 1];
    while buf.len() < 4096 {
        let n = io.read(&mut byte).await?;
        if n == 0 {
            return Err(StealthError::Protocol("eof reading http head"));
        }
        buf.push(byte[0]);
        if buf.ends_with(b"\r\n\r\n") {
            return Ok(buf);
        }
    }
    Err(StealthError::Protocol("http head too large"))
}

/// Bridges an RFC 6455 binary WebSocket connection onto a tokio `DuplexStream` via background
/// pump tasks so callers get a clean, cancel-safe `AsyncRead + AsyncWrite` byte stream.
pub struct WsStreamAdapter<S> {
    duplex: tokio::io::DuplexStream,
    _marker: std::marker::PhantomData<S>,
}

impl<S: AsyncRead + AsyncWrite + Unpin + Send + 'static> WsStreamAdapter<S> {
    pub fn new(io: S, client_mask: bool) -> Self {
        let (app, mut pump) = tokio::io::duplex(32_768);
        let (mut raw_r, mut raw_w) = tokio::io::split(io);
        tokio::spawn(async move {
            let (mut pump_r, mut pump_w) = tokio::io::split(&mut pump);
            let to_ws = async {
                let mut buf = vec![0u8; 16_384];
                loop {
                    let n = pump_r.read(&mut buf).await?;
                    if n == 0 {
                        let _ = write_ws_frame(&mut raw_w, 0x88, &[], client_mask).await;
                        break;
                    }
                    write_ws_frame(&mut raw_w, 0x82, &buf[..n], client_mask).await?;
                }
                Ok::<(), io::Error>(())
            };
            let from_ws = async {
                loop {
                    let Some((opcode, payload)) = read_ws_frame(&mut raw_r, !client_mask).await? else {
                        break;
                    };
                    match opcode {
                        0x02 | 0x00 => {
                            if !payload.is_empty() {
                                pump_w.write_all(&payload).await?;
                            }
                        }
                        0x08 => break, // Close
                        0x09 | 0x0a => {} // Ping/Pong ignored at inner tunnel
                        _ => return Err(io::Error::new(io::ErrorKind::InvalidData, "ws opcode")),
                    }
                }
                Ok::<(), io::Error>(())
            };
            tokio::select! { _ = to_ws => {}, _ = from_ws => {} };
        });
        Self { duplex: app, _marker: std::marker::PhantomData }
    }

    pub async fn close_ws(&mut self) -> io::Result<()> {
        self.duplex.shutdown().await
    }
}

impl<S: Unpin> AsyncRead for WsStreamAdapter<S> {
    fn poll_read(mut self: Pin<&mut Self>, cx: &mut TaskContext<'_>, buf: &mut ReadBuf<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.duplex).poll_read(cx, buf)
    }
}

impl<S: Unpin> AsyncWrite for WsStreamAdapter<S> {
    fn poll_write(mut self: Pin<&mut Self>, cx: &mut TaskContext<'_>, buf: &[u8]) -> Poll<io::Result<usize>> {
        Pin::new(&mut self.duplex).poll_write(cx, buf)
    }
    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut TaskContext<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.duplex).poll_flush(cx)
    }
    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut TaskContext<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.duplex).poll_shutdown(cx)
    }
}

async fn write_ws_frame<W: AsyncWrite + Unpin>(
    w: &mut W,
    first_byte: u8,
    payload: &[u8],
    mask: bool,
) -> io::Result<()> {
    let mut frame = Vec::with_capacity(14 + payload.len());
    frame.push(first_byte);
    let mask_bit = if mask { 0x80u8 } else { 0x00u8 };
    if payload.len() < 126 {
        frame.push(mask_bit | (payload.len() as u8));
    } else if payload.len() <= u16::MAX as usize {
        frame.push(mask_bit | 126);
        frame.extend_from_slice(&(payload.len() as u16).to_be_bytes());
    } else {
        frame.push(mask_bit | 127);
        frame.extend_from_slice(&(payload.len() as u64).to_be_bytes());
    }
    if mask {
        let mut key = [0u8; 4];
        SystemRandom::new()
            .fill(&mut key)
            .map_err(|_| io::Error::other("ws mask rng"))?;
        frame.extend_from_slice(&key);
        for (i, &b) in payload.iter().enumerate() {
            frame.push(b ^ key[i & 3]);
        }
    } else {
        frame.extend_from_slice(payload);
    }
    w.write_all(&frame).await?;
    w.flush().await
}

async fn read_ws_frame<R: AsyncRead + Unpin>(
    r: &mut R,
    require_mask: bool,
) -> io::Result<Option<(u8, Vec<u8>)>> {
    let mut hdr = [0u8; 2];
    match r.read_exact(&mut hdr).await {
        Ok(_) => {}
        Err(e) if e.kind() == io::ErrorKind::UnexpectedEof => return Ok(None),
        Err(e) => return Err(e),
    }
    let opcode = hdr[0] & 0x0f;
    let masked = (hdr[1] & 0x80) != 0;
    if require_mask && !masked {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "unmasked client ws frame"));
    }
    let len = match hdr[1] & 0x7f {
        126 => {
            let mut b = [0u8; 2];
            r.read_exact(&mut b).await?;
            usize::from(u16::from_be_bytes(b))
        }
        127 => {
            let mut b = [0u8; 8];
            r.read_exact(&mut b).await?;
            usize::try_from(u64::from_be_bytes(b))
                .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "ws frame size"))?
        }
        n => usize::from(n),
    };
    if len > 256 * 1024 {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "ws frame too large"));
    }
    let mask_key = if masked {
        let mut k = [0u8; 4];
        r.read_exact(&mut k).await?;
        Some(k)
    } else {
        None
    };
    let mut payload = vec![0u8; len];
    r.read_exact(&mut payload).await?;
    if let Some(k) = mask_key {
        for (i, b) in payload.iter_mut().enumerate() {
            *b ^= k[i & 3];
        }
    }
    Ok(Some((opcode, payload)))
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;
    use crate::reality::{FLAG_BUCKET_PADDING, ReplayCache};
    use crate::x25519::SecretKey;

    #[tokio::test]
    async fn cdn_ws_fronting_hides_aether_headers_and_returns_decoy_404_to_probes() {
        let sk = SecretKey::generate().unwrap();
        let pk = sk.public_key();
        let now = 1_750_000_000u64;
        let server_cfg = CdnServerConfig {
            expected_path: "/api/v2/events".into(),
            inner: RealityServerConfig {
                static_secret: sk,
                allowed_short_ids: vec![[9, 8, 7, 6]],
                allowed_snis: vec!["static.cdn.example".into()],
                cover_origin: "127.0.0.1:1".into(),
                bucket_padding: true,
                replay_cache: ReplayCache::new(),
            },
        };
        let client_cfg = CdnClientConfig {
            host_header: "worker.cdn.example".into(),
            cover_path: "/api/v2/events".into(),
            inner: RealityClientConfig {
                cover_sni: "static.cdn.example".into(),
                bridge_public_key: pk,
                short_id: [9, 8, 7, 6],
                flags: FLAG_BUCKET_PADDING,
                resume_hint: [0; 6],
                bucket_padding: true,
            },
        };

        // 1. Authorized CDN-fronted connection succeeds.
        let (c_io, s_io) = tokio::io::duplex(32_768);
        let srv_cfg = server_cfg.clone();
        let srv = tokio::spawn(async move {
            let mut s = cdn_server_accept(s_io, &srv_cfg, now).await.unwrap().unwrap();
            let msg = s.recv_frame().await.unwrap().unwrap();
            assert_eq!(msg.as_ref(), b"fronted-hello");
            s.send_frame(b"fronted-ok").await.unwrap();
        });
        let mut cli = cdn_client_connect(c_io, &client_cfg, now).await.unwrap();
        cli.send_frame(b"fronted-hello").await.unwrap();
        assert_eq!(cli.recv_frame().await.unwrap().unwrap().as_ref(), b"fronted-ok");
        drop(cli);
        srv.await.unwrap();

        // 2. Active HTTP probe to wrong path gets generic 404 HTML decoy.
        let (mut p_cli, p_srv) = tokio::io::duplex(4096);
        let srv_probe = tokio::spawn(async move {
            assert!(cdn_server_accept(p_srv, &server_cfg, now).await.unwrap().is_none());
        });
        p_cli.write_all(b"GET /v1/relay/ws HTTP/1.1\r\nHost: worker.cdn.example\r\n\r\n").await.unwrap();
        let mut resp = Vec::new();
        p_cli.read_to_end(&mut resp).await.unwrap();
        assert!(resp.starts_with(b"HTTP/1.1 404 Not Found"));
        srv_probe.await.unwrap();
    }
}
