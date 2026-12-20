//! Streamed response bodies fed by a producer task through a small channel (bounded memory per response).

use aether_core::http::{Body, BoxError, boxed};
use bytes::Bytes;
use http_body::Frame;
use std::pin::Pin;
use std::task::{Context, Poll};
use tokio::sync::mpsc;

/// The producer side; dropping it ends the body, sending an `Err` aborts it (the connection/stream is reset
/// rather than finished cleanly with a short body).
pub type Sender = mpsc::Sender<Result<Bytes, BoxError>>;

struct ChanBody {
    rx: mpsc::Receiver<Result<Bytes, BoxError>>,
}

impl http_body::Body for ChanBody {
    type Data = Bytes;
    type Error = BoxError;

    fn poll_frame(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Result<Frame<Bytes>, BoxError>>> {
        self.rx.poll_recv(cx).map(|o| o.map(|r| r.map(Frame::data)))
    }
}

/// A body and its feeder.
pub fn channel() -> (Sender, Body) {
    let (tx, rx) = mpsc::channel(2);
    (tx, boxed(ChanBody { rx }))
}
