//! The two session transports behind one interface: WebSocket binary messages and the length-prefixed duplex
//! stream (`POST /v1/relay/stream`, contract 03 §1.3). Both carry codec frames; this layer adds and strips only the
//! transport framing.

use crate::ws;
use aether_codec::Codec;
use aether_core::http::{BoxError, Request};
use bytes::{Buf, Bytes, BytesMut};
use http_body::Frame;
use http_body_util::BodyExt;
use hyper::upgrade::Upgraded;
use hyper_util::rt::TokioIo;
use std::io;
use std::pin::Pin;
use std::task::{Context, Poll};
use std::time::Duration;
use tokio::io::{AsyncWriteExt, ReadHalf, WriteHalf};
use tokio::sync::mpsc;

/// Largest codec frame in either direction (Go `MaxFrameSize`).
pub const MAX_FRAME: usize = 256 << 10;

/// What a read produced.
pub enum Inbound {
    Frame(Bytes),
    /// A WebSocket ping; answer with [`Conn::pong`].
    Ping(Bytes),
    /// The transport ended (or must end) — with the WebSocket close frame to answer, if any.
    End(Option<(u16, String)>),
}

/// The transport failed or the peer is gone.
#[derive(Debug)]
pub struct Closed;

type Io = TokioIo<Upgraded>;

pub enum Conn {
    Ws { reader: ws::Reader<ReadHalf<Io>>, writer: WriteHalf<Io> },
    Stream { body: aether_core::http::Body, buf: BytesMut, tx: mpsc::Sender<Bytes> },
}

impl Conn {
    pub fn websocket(upgraded: Upgraded) -> Conn {
        // hyper hands over bytes it read past the handshake through `Upgraded` itself, so nothing is left over here.
        let (r, w) = tokio::io::split(TokioIo::new(upgraded));
        Conn::Ws { reader: ws::Reader::new(r, MAX_FRAME, Bytes::new()), writer: w }
    }

    /// The stream transport over `req`'s body; returns the connection and the response body to send.
    pub fn stream(req: Request) -> (Conn, ChannelBody) {
        // A short queue: a slow reader stalls this session's writes (as Go's blocking write does) instead of
        // buffering without bound.
        let (tx, rx) = mpsc::channel(8);
        (Conn::Stream { body: req.into_body(), buf: BytesMut::new(), tx }, ChannelBody { rx })
    }

    /// The next inbound frame. Cancel-safe.
    pub async fn read(&mut self) -> Inbound {
        match self {
            Conn::Ws { reader, .. } => match reader.next().await {
                Ok(ws::Event::Binary(b)) => Inbound::Frame(b),
                Ok(ws::Event::Ping(p)) => Inbound::Ping(p),
                Ok(ws::Event::Close(code, reason)) => Inbound::End(Some((code, reason))),
                Err(_) => Inbound::End(None),
            },
            Conn::Stream { body, buf, .. } => loop {
                if buf.len() >= 4 {
                    let n = u32::from_be_bytes([buf[0], buf[1], buf[2], buf[3]]) as usize;
                    if n == 0 || n > MAX_FRAME {
                        return Inbound::End(None);
                    }
                    if buf.len() >= 4 + n {
                        buf.advance(4);
                        let frame = buf.split_to(n).freeze();
                        ws::release_if_drained(buf);
                        return Inbound::Frame(frame);
                    }
                    buf.reserve(4 + n - buf.len());
                }
                match body.frame().await {
                    Some(Ok(f)) => {
                        if let Ok(data) = f.into_data() {
                            buf.extend_from_slice(&data);
                        }
                    }
                    Some(Err(_)) | None => return Inbound::End(None),
                }
            },
        }
    }

    /// Codec-frames `payload` (a serialized `ServerFrame`) and sends it.
    pub async fn write(&mut self, codec: &Codec, payload: &[u8]) -> Result<(), Closed> {
        match self {
            Conn::Ws { writer, .. } => {
                // [header space][codec frame], header written right-aligned in front: one buffer, one TLS record.
                let mut out = Vec::with_capacity(10 + payload.len() + 1);
                out.extend_from_slice(&[0u8; 10]);
                let n = codec.encode_into(payload, &mut out);
                let (h, hn) = ws::frame_header(0x2, n);
                out[10 - hn..10].copy_from_slice(&h[10 - hn..]);
                writer.write_all(&out[10 - hn..]).await.map_err(|_| Closed)?;
                writer.flush().await.map_err(|_| Closed)
            }
            Conn::Stream { tx, .. } => {
                let mut out = Vec::with_capacity(4 + payload.len() + 1);
                out.extend_from_slice(&[0u8; 4]);
                let n = codec.encode_into(payload, &mut out);
                if n > MAX_FRAME {
                    return Err(Closed);
                }
                out[..4].copy_from_slice(&(n as u32).to_be_bytes());
                tx.send(Bytes::from(out)).await.map_err(|_| Closed)
            }
        }
    }

    /// Sends an already codec-framed payload (such as a `0x20` compact frame) verbatim.
    pub async fn write_preencoded(&mut self, frame: &[u8]) -> Result<(), Closed> {
        if frame.len() > MAX_FRAME {
            return Err(Closed);
        }
        match self {
            Conn::Ws { writer, .. } => {
                let mut out = Vec::with_capacity(10 + frame.len());
                out.extend_from_slice(&[0u8; 10]);
                out.extend_from_slice(frame);
                let (h, hn) = ws::frame_header(0x2, frame.len());
                out[10 - hn..10].copy_from_slice(&h[10 - hn..]);
                writer.write_all(&out[10 - hn..]).await.map_err(|_| Closed)?;
                writer.flush().await.map_err(|_| Closed)
            }
            Conn::Stream { tx, .. } => {
                let mut out = Vec::with_capacity(4 + frame.len());
                out.extend_from_slice(&(frame.len() as u32).to_be_bytes());
                out.extend_from_slice(frame);
                tx.send(Bytes::from(out)).await.map_err(|_| Closed)
            }
        }
    }

    /// Answers a WebSocket ping.
    pub async fn pong(&mut self, payload: &[u8]) -> Result<(), Closed> {
        if let Conn::Ws { writer, .. } = self {
            writer.write_all(&ws::control_frame(ws::OP_PONG, payload)).await.map_err(|_| Closed)?;
            writer.flush().await.map_err(|_| Closed)?;
        }
        Ok(())
    }

    /// Ends the transport: WebSocket close handshake (`reply`, default 1000 "session closed", waiting up to 5 s for
    /// the peer's close as coder/websocket does); the stream's response body simply ends.
    pub async fn close(self, reply: Option<(u16, String)>, peer_closed: bool) {
        match self {
            Conn::Ws { mut reader, mut writer } => {
                let (code, reason) = reply.unwrap_or((ws::CLOSE_NORMAL, "session closed".into()));
                // Bounded: a peer that stopped reading would otherwise hold the closing session for ever.
                let sent = tokio::time::timeout(Duration::from_secs(30), async {
                    writer.write_all(&ws::close_frame(code, &reason)).await?;
                    writer.flush().await
                });
                if matches!(sent.await, Ok(Ok(()))) {
                    if !peer_closed {
                        let _ = tokio::time::timeout(Duration::from_secs(5), async {
                            while let Ok(ev) = reader.next().await {
                                if matches!(ev, ws::Event::Close(..)) {
                                    break;
                                }
                            }
                        })
                        .await;
                    }
                    let _ = tokio::time::timeout(Duration::from_secs(5), writer.shutdown()).await;
                }
            }
            Conn::Stream { .. } => {}
        }
    }
}

/// The streamed response body of `/v1/relay/stream`: frames queued by the session, ending when it closes.
pub struct ChannelBody {
    pub(crate) rx: mpsc::Receiver<Bytes>,
}

impl http_body::Body for ChannelBody {
    type Data = Bytes;
    type Error = BoxError;

    fn poll_frame(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Result<Frame<Bytes>, BoxError>>> {
        self.rx.poll_recv(cx).map(|o| o.map(|b| Ok(Frame::data(b))))
    }

    fn is_end_stream(&self) -> bool {
        self.rx.is_closed() && self.rx.is_empty()
    }
}

impl From<io::Error> for Closed {
    fn from(_: io::Error) -> Closed {
        Closed
    }
}
