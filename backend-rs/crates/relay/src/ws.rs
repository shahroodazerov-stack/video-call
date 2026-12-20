//! A minimal RFC 6455 server endpoint, exactly as much WebSocket as the relay needs (contract 03 §1.2): binary
//! messages up to 256 KiB, fragmentation, ping/pong and the close handshake; no extensions (permessage-deflate is
//! never negotiated). Hand-rolled to keep a session's footprint to one read buffer and no extra tasks.

use bytes::{Buf, Bytes, BytesMut};
use http::header::{self, HeaderMap, HeaderValue};
use http::{Method, StatusCode, Version};
use sha1::{Digest, Sha1};
use std::io;
use tokio::io::{AsyncRead, AsyncReadExt};

/// The relay's negotiated subprotocol.
pub const SUBPROTOCOL: &str = "aether.relay.v1";
const GUID: &[u8] = b"258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

const OP_CONT: u8 = 0x0;
const OP_TEXT: u8 = 0x1;
const OP_BINARY: u8 = 0x2;
pub const OP_CLOSE: u8 = 0x8;
const OP_PING: u8 = 0x9;
pub const OP_PONG: u8 = 0xA;

/// Close codes.
pub const CLOSE_NORMAL: u16 = 1000;
/// RFC 6455 §7.4.1 registry: the server is restarting; reconnect later.
pub const CLOSE_SERVICE_RESTART: u16 = 1012;
pub const CLOSE_PROTOCOL: u16 = 1002;
pub const CLOSE_TOO_BIG: u16 = 1009;

/// Why a handshake was refused: status, body and extra headers (coder/websocket's `http.Error` responses).
#[derive(Debug)]
pub struct Refusal {
    pub status: StatusCode,
    pub message: String,
    pub headers: Vec<(header::HeaderName, HeaderValue)>,
}

fn has_token(headers: &HeaderMap, name: header::HeaderName, token: &str) -> bool {
    headers
        .get_all(name)
        .iter()
        .filter_map(|v| v.to_str().ok())
        .flat_map(|v| v.split(','))
        .any(|t| t.trim().eq_ignore_ascii_case(token))
}

/// The accepted handshake: `Sec-WebSocket-Accept` and the echoed subprotocol, if the client offered ours.
#[derive(Debug)]
pub struct Accept {
    pub accept: String,
    pub protocol: Option<HeaderValue>,
}

/// Validates an upgrade request in coder/websocket's order (§1.2 table).
pub fn check_handshake(method: &Method, version: Version, headers: &HeaderMap) -> Result<Accept, Refusal> {
    let upgrade_headers = || {
        vec![
            (header::CONNECTION, HeaderValue::from_static("Upgrade")),
            (header::UPGRADE, HeaderValue::from_static("websocket")),
        ]
    };
    if version < Version::HTTP_11 {
        return Err(Refusal {
            status: StatusCode::UPGRADE_REQUIRED,
            message: "WebSocket protocol violation: handshake request must be at least HTTP/1.1".into(),
            headers: Vec::new(),
        });
    }
    if !has_token(headers, header::CONNECTION, "upgrade") {
        let got = headers.get(header::CONNECTION).and_then(|v| v.to_str().ok()).unwrap_or("");
        return Err(Refusal {
            status: StatusCode::UPGRADE_REQUIRED,
            message: format!("WebSocket protocol violation: Connection header {got:?} does not contain Upgrade"),
            headers: upgrade_headers(),
        });
    }
    if !has_token(headers, header::UPGRADE, "websocket") {
        let got = headers.get(header::UPGRADE).and_then(|v| v.to_str().ok()).unwrap_or("");
        return Err(Refusal {
            status: StatusCode::UPGRADE_REQUIRED,
            message: format!("WebSocket protocol violation: Upgrade header {got:?} does not contain websocket"),
            headers: upgrade_headers(),
        });
    }
    if method != Method::GET {
        return Err(Refusal {
            status: StatusCode::METHOD_NOT_ALLOWED,
            message: format!("WebSocket protocol violation: handshake request method is not GET but {method:?}"),
            headers: Vec::new(),
        });
    }
    let version_ok = headers.get(header::SEC_WEBSOCKET_VERSION).is_some_and(|v| v.as_bytes() == b"13");
    if !version_ok {
        return Err(Refusal {
            status: StatusCode::BAD_REQUEST,
            message: "unsupported WebSocket protocol version (only 13 is supported)".into(),
            headers: vec![(header::SEC_WEBSOCKET_VERSION, HeaderValue::from_static("13"))],
        });
    }
    let mut keys = headers.get_all(header::SEC_WEBSOCKET_KEY).iter();
    let key = match (keys.next(), keys.next()) {
        (Some(k), None) => k.to_str().unwrap_or("").trim(),
        _ => "",
    };
    if aether_core::b64::decode_std(key).map_or(true, |k| k.len() != 16) {
        return Err(Refusal {
            status: StatusCode::BAD_REQUEST,
            message: format!("WebSocket protocol violation: invalid Sec-WebSocket-Key {key:?}"),
            headers: Vec::new(),
        });
    }
    if let Some(origin) = headers.get(header::ORIGIN) {
        let host = headers.get(header::HOST).and_then(|v| v.to_str().ok()).unwrap_or("");
        if !origin_matches(origin.to_str().unwrap_or(""), host) {
            return Err(Refusal {
                status: StatusCode::FORBIDDEN,
                message: "request Origin is not authorized".into(),
                headers: Vec::new(),
            });
        }
    }
    let protocol = headers
        .get_all(header::SEC_WEBSOCKET_PROTOCOL)
        .iter()
        .filter_map(|v| v.to_str().ok())
        .flat_map(|v| v.split(','))
        .map(str::trim)
        .find(|p| p.eq_ignore_ascii_case(SUBPROTOCOL))
        .and_then(|p| HeaderValue::from_str(p).ok());
    Ok(Accept { accept: accept_key(key), protocol })
}

/// `Origin` passes when its URL host (with port) equals `Host`, ignoring case.
fn origin_matches(origin: &str, host: &str) -> bool {
    let Some((_, rest)) = origin.split_once("://") else { return false };
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    let authority = authority.rsplit_once('@').map_or(authority, |(_, h)| h);
    !authority.is_empty() && authority.eq_ignore_ascii_case(host)
}

/// `base64(SHA-1(key ‖ GUID))`.
pub fn accept_key(key: &str) -> String {
    let mut h = Sha1::new();
    h.update(key.as_bytes());
    h.update(GUID);
    aether_core::b64::encode(&h.finalize())
}

/// The header of an unmasked server frame with FIN set, written right-aligned into a 10-byte array; returns the
/// array and the header's length.
pub fn frame_header(opcode: u8, len: usize) -> ([u8; 10], usize) {
    let mut h = [0u8; 10];
    let n = if len < 126 {
        h[8] = 0x80 | opcode;
        h[9] = len as u8;
        2
    } else if len <= 0xffff {
        h[6] = 0x80 | opcode;
        h[7] = 126;
        h[8..10].copy_from_slice(&(len as u16).to_be_bytes());
        4
    } else {
        h[0] = 0x80 | opcode;
        h[1] = 127;
        h[2..10].copy_from_slice(&(len as u64).to_be_bytes());
        10
    };
    (h, n)
}

/// A whole control frame (close/pong) as bytes.
pub fn control_frame(opcode: u8, payload: &[u8]) -> Vec<u8> {
    let (h, n) = frame_header(opcode, payload.len());
    let mut v = Vec::with_capacity(n + payload.len());
    v.extend_from_slice(&h[10 - n..]);
    v.extend_from_slice(payload);
    v
}

/// A close frame with `code` and `reason`.
pub fn close_frame(code: u16, reason: &str) -> Vec<u8> {
    let mut p = Vec::with_capacity(2 + reason.len());
    p.extend_from_slice(&code.to_be_bytes());
    p.extend_from_slice(reason.as_bytes());
    control_frame(OP_CLOSE, &p)
}

/// What the reader produced.
#[derive(Debug, PartialEq, Eq)]
pub enum Event {
    /// One complete binary message.
    Binary(Bytes),
    /// A ping to answer with a pong carrying this payload.
    Ping(Bytes),
    /// The session must end; answer with this close frame (code, reason) unless the transport is gone.
    Close(u16, String),
}

/// Reads client frames. Cancel-safe: the only await point is a buffered read, so a dropped `next()` loses nothing.
/// Smallest read: an idle session waits with this much reserved. Relay frames (pings, receipts, short messages)
/// mostly fit; a larger one is read in a second step sized from its header, which costs a copy out of TLS's
/// already-decrypted buffer, not a system call.
const READ_CHUNK: usize = 256;

/// Drops an emptied read buffer, so a session holds no read memory between messages. Without this the buffer keeps
/// (and on its next `reserve` reclaims) the allocation of the largest message it ever carried, up to the 256 KiB
/// frame limit, for the life of the connection; a fresh 1 KiB allocation per message costs far less than that.
pub(crate) fn release_if_drained(buf: &mut BytesMut) {
    if buf.is_empty() {
        *buf = BytesMut::new();
    }
}

pub struct Reader<R> {
    io: R,
    buf: BytesMut,
    limit: usize,
    /// The message being reassembled from fragments: its opcode and the payload so far.
    partial: Option<(u8, BytesMut)>,
}

impl<R: AsyncRead + Unpin> Reader<R> {
    /// A reader accepting messages of at most `limit` bytes; `leftover` is data already read past the handshake.
    pub fn new(io: R, limit: usize, leftover: Bytes) -> Self {
        Reader { io, buf: BytesMut::from(&leftover[..]), limit, partial: None }
    }

    /// The next event; `Err` when the transport failed or ended.
    pub async fn next(&mut self) -> io::Result<Event> {
        loop {
            match self.parse() {
                Parsed::Event(e) => {
                    release_if_drained(&mut self.buf);
                    return Ok(e);
                }
                Parsed::Need(n) => {
                    let want = n.saturating_sub(self.buf.len()).max(READ_CHUNK);
                    if self.buf.capacity() - self.buf.len() < want {
                        self.buf.reserve(want);
                    }
                    if self.io.read_buf(&mut self.buf).await? == 0 {
                        return Err(io::ErrorKind::UnexpectedEof.into());
                    }
                }
            }
        }
    }

    fn too_big(&self) -> Event {
        Event::Close(CLOSE_TOO_BIG, format!("read limited at {} bytes", self.limit + 1))
    }

    /// Consumes at most one frame from the buffer.
    fn parse(&mut self) -> Parsed {
        loop {
            let b = &self.buf[..];
            if b.len() < 2 {
                return Parsed::Need(2);
            }
            let fin = b[0] & 0x80 != 0;
            let rsv = b[0] & 0x70;
            let opcode = b[0] & 0x0f;
            let masked = b[1] & 0x80 != 0;
            let (len, mut hlen) = match b[1] & 0x7f {
                126 if b.len() >= 4 => (u64::from(u16::from_be_bytes([b[2], b[3]])), 4),
                127 if b.len() >= 10 => (u64::from_be_bytes([b[2], b[3], b[4], b[5], b[6], b[7], b[8], b[9]]), 10),
                126 => return Parsed::Need(4),
                127 => return Parsed::Need(10),
                n => (u64::from(n), 2),
            };
            if rsv != 0 || !masked {
                return Parsed::Event(Event::Close(CLOSE_PROTOCOL, "protocol error".into()));
            }
            let control = opcode & 0x8 != 0;
            if control && (len > 125 || !fin) {
                return Parsed::Event(Event::Close(CLOSE_PROTOCOL, "invalid control frame".into()));
            }
            let so_far = self.partial.as_ref().map_or(0, |(_, p)| p.len()) as u64;
            if !control && so_far + len > self.limit as u64 {
                return Parsed::Event(self.too_big());
            }
            let len = len as usize;
            hlen += 4;
            if b.len() < hlen + len {
                return Parsed::Need(hlen + len);
            }
            let mask = [b[hlen - 4], b[hlen - 3], b[hlen - 2], b[hlen - 1]];
            self.buf.advance(hlen);
            let mut payload = self.buf.split_to(len);
            for (i, byte) in payload.iter_mut().enumerate() {
                *byte ^= mask[i & 3];
            }
            match opcode {
                OP_PING => return Parsed::Event(Event::Ping(payload.freeze())),
                OP_PONG => continue,
                OP_CLOSE => {
                    let code = if payload.len() >= 2 { u16::from_be_bytes([payload[0], payload[1]]) } else { 1005 };
                    // Echo the peer's code (1005 "no status" is answered with an empty-status normal close).
                    let code = if code == 1005 { CLOSE_NORMAL } else { code };
                    return Parsed::Event(Event::Close(code, String::new()));
                }
                OP_BINARY | OP_TEXT if self.partial.is_none() => {
                    if fin {
                        return Parsed::Event(self.message(opcode, payload));
                    }
                    self.partial = Some((opcode, payload));
                }
                OP_CONT => {
                    let Some((op, mut acc)) = self.partial.take() else {
                        return Parsed::Event(Event::Close(CLOSE_PROTOCOL, "unexpected continuation frame".into()));
                    };
                    acc.extend_from_slice(&payload);
                    if fin {
                        return Parsed::Event(self.message(op, acc));
                    }
                    self.partial = Some((op, acc));
                }
                _ => return Parsed::Event(Event::Close(CLOSE_PROTOCOL, "unexpected frame".into())),
            }
        }
    }

    fn message(&mut self, opcode: u8, payload: BytesMut) -> Event {
        if opcode == OP_TEXT {
            // The relay speaks binary only; a text message ends the session (Go: "text frames are not supported").
            return Event::Close(CLOSE_NORMAL, "session closed".into());
        }
        Event::Binary(payload.freeze())
    }
}

enum Parsed {
    Event(Event),
    Need(usize),
}

#[cfg(test)]
mod tests {
    use super::*;

    fn masked(opcode: u8, fin: bool, payload: &[u8]) -> Vec<u8> {
        let mask = [0x11, 0x22, 0x33, 0x44];
        let mut v = vec![if fin { 0x80 } else { 0 } | opcode];
        match payload.len() {
            n if n < 126 => v.push(0x80 | n as u8),
            n if n <= 0xffff => {
                v.push(0x80 | 126);
                v.extend_from_slice(&(n as u16).to_be_bytes());
            }
            n => {
                v.push(0x80 | 127);
                v.extend_from_slice(&(n as u64).to_be_bytes());
            }
        }
        v.extend_from_slice(&mask);
        v.extend(payload.iter().enumerate().map(|(i, b)| b ^ mask[i & 3]));
        v
    }

    async fn events(wire: Vec<u8>, limit: usize) -> Vec<Event> {
        let mut r = Reader::new(&wire[..], limit, Bytes::new());
        let mut out = Vec::new();
        while let Ok(e) = r.next().await {
            let stop = matches!(e, Event::Close(..));
            out.push(e);
            if stop {
                break;
            }
        }
        out
    }

    #[test]
    fn rfc_accept_vector() {
        assert_eq!(accept_key("dGhlIHNhbXBsZSBub25jZQ=="), "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=");
    }

    #[tokio::test]
    async fn reassembles_fragments_and_answers_control_frames() {
        let mut wire = masked(OP_BINARY, false, b"he");
        wire.extend(masked(OP_PING, true, b"p"));
        wire.extend(masked(OP_CONT, true, b"llo"));
        wire.extend(masked(OP_BINARY, true, &[7u8; 70_000]));
        wire.extend(masked(OP_CLOSE, true, &1001u16.to_be_bytes()));
        let ev = events(wire, 256 << 10).await;
        assert_eq!(ev[0], Event::Ping(Bytes::from_static(b"p")));
        assert_eq!(ev[1], Event::Binary(Bytes::from_static(b"hello")));
        assert_eq!(ev[2], Event::Binary(Bytes::from(vec![7u8; 70_000])));
        assert_eq!(ev[3], Event::Close(1001, String::new()));
    }

    #[tokio::test]
    async fn a_large_message_does_not_pin_its_buffer() {
        use tokio::io::AsyncWriteExt;
        let (mut tx, rx) = tokio::io::duplex(512 << 10);
        let mut r = Reader::new(rx, 256 << 10, Bytes::new());
        tx.write_all(&masked(OP_BINARY, true, &[7u8; 200_000])).await.unwrap();
        let big = r.next().await.unwrap();
        assert!(matches!(&big, Event::Binary(b) if b.len() == 200_000));
        drop(big);
        assert_eq!(r.buf.capacity(), 0, "the drained buffer was released");
        tx.write_all(&masked(OP_BINARY, true, b"small")).await.unwrap();
        assert_eq!(r.next().await.unwrap(), Event::Binary(Bytes::from_static(b"small")));
        assert_eq!(r.buf.capacity(), 0);
        tx.write_all(&masked(OP_BINARY, true, b"one")).await.unwrap();
        tx.write_all(&masked(OP_BINARY, true, b"two")).await.unwrap();
        tx.flush().await.unwrap();
        assert_eq!(r.next().await.unwrap(), Event::Binary(Bytes::from_static(b"one")));
        assert_eq!(r.next().await.unwrap(), Event::Binary(Bytes::from_static(b"two")), "pipelined data kept");
    }

    #[tokio::test]
    async fn enforces_the_read_limit_and_refuses_text() {
        let ev = events(masked(OP_BINARY, true, &[0u8; 101]), 100).await;
        assert_eq!(ev, vec![Event::Close(CLOSE_TOO_BIG, "read limited at 101 bytes".into())]);
        let ev = events(masked(OP_BINARY, true, &[0u8; 100]), 100).await;
        assert_eq!(ev.len(), 1);
        assert!(matches!(ev[0], Event::Binary(_)));
        let ev = events(masked(OP_TEXT, true, b"hi"), 100).await;
        assert_eq!(ev, vec![Event::Close(CLOSE_NORMAL, "session closed".into())]);
        let mut unmasked = masked(OP_BINARY, true, b"x");
        unmasked[1] &= 0x7f;
        let ev = events(unmasked, 100).await;
        assert!(matches!(ev[0], Event::Close(CLOSE_PROTOCOL, _)));
    }

    #[test]
    fn handshake_rules() {
        let mut h = HeaderMap::new();
        h.insert(header::CONNECTION, HeaderValue::from_static("keep-alive, Upgrade"));
        h.insert(header::UPGRADE, HeaderValue::from_static("WebSocket"));
        h.insert(header::SEC_WEBSOCKET_VERSION, HeaderValue::from_static("13"));
        h.insert(header::SEC_WEBSOCKET_KEY, HeaderValue::from_static("dGhlIHNhbXBsZSBub25jZQ=="));
        h.insert(header::SEC_WEBSOCKET_PROTOCOL, HeaderValue::from_static("x, Aether.Relay.V1"));
        let a = check_handshake(&Method::GET, Version::HTTP_11, &h).unwrap();
        assert_eq!(a.accept, "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=");
        assert_eq!(a.protocol.unwrap(), "Aether.Relay.V1");
        assert_eq!(check_handshake(&Method::HEAD, Version::HTTP_11, &h).unwrap_err().status, 405);
        assert_eq!(check_handshake(&Method::GET, Version::HTTP_2, &HeaderMap::new()).unwrap_err().status, 426);
        h.insert(header::ORIGIN, HeaderValue::from_static("https://evil.example"));
        h.insert(header::HOST, HeaderValue::from_static("chat.example:8443"));
        assert_eq!(check_handshake(&Method::GET, Version::HTTP_11, &h).unwrap_err().status, 403);
        h.insert(header::ORIGIN, HeaderValue::from_static("https://CHAT.example:8443/x"));
        assert!(check_handshake(&Method::GET, Version::HTTP_11, &h).is_ok());
        h.insert(header::SEC_WEBSOCKET_VERSION, HeaderValue::from_static("8"));
        assert_eq!(check_handshake(&Method::GET, Version::HTTP_11, &h).unwrap_err().status, 400);
    }

    #[tokio::test]
    async fn hostile_streams_never_panic_or_exceed_the_limit() {
        let mut valid = masked(OP_BINARY, false, b"frag");
        valid.extend(masked(OP_PING, true, b"p"));
        valid.extend(masked(OP_CONT, true, &[3u8; 300]));
        valid.extend(masked(OP_BINARY, true, &[4u8; 200]));
        valid.extend(masked(OP_CLOSE, true, &1000u16.to_be_bytes()));
        let mut rng = aether_core::fuzz::Rng::new(0x3e);
        let mut inputs = Vec::new();
        rng.exercise(&[&valid], 6000, 96, |b| inputs.push(b.to_vec()));
        for wire in inputs {
            for e in events(wire, 256).await {
                if let Event::Binary(b) | Event::Ping(b) = e {
                    assert!(b.len() <= 256);
                }
            }
        }
    }
}
