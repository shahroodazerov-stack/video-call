//! Calls on a private gateway's own port. A phone sends an ordinary HTTPS upgrade request, carrying the access key
//! like every other request, and speaks TURN on the upgraded connection. Without the key the request is answered
//! like any other: by a plain web server, so probing the port finds no relay.

use aether_core::http::{RemoteAddr, Request, Response, empty};
use aether_core::router::Router;
use aether_turn::TurnHandle;
use http::{HeaderValue, StatusCode, header};
use hyper_util::rt::TokioIo;
use std::net::SocketAddr;
use std::sync::{Arc, OnceLock};
use tokio::sync::watch;

/// What the app asks to be upgraded to; anything that looks like any WebSocket client's request.
pub const PATH: &str = "GET /v1/relay/turn";

pub fn route(router: &mut Router, turn: Arc<OnceLock<TurnHandle>>, shutdown: watch::Receiver<bool>) {
    router.route(PATH, move |mut req: Request, _| {
        let (turn, shutdown) = (turn.get().cloned(), shutdown.clone());
        async move {
            let Some(turn) = turn else {
                let mut r = Response::new(empty());
                *r.status_mut() = StatusCode::NOT_FOUND;
                return r;
            };
            let unknown = SocketAddr::from(([0, 0, 0, 0], 0));
            let peer = req.extensions().get::<RemoteAddr>().map_or(unknown, |a| a.0);
            let on_upgrade = hyper::upgrade::on(&mut req);
            tokio::spawn(async move {
                if let Ok(upgraded) = on_upgrade.await {
                    turn.serve_stream(TokioIo::new(upgraded), peer, unknown, true, shutdown).await;
                }
            });
            let mut r = Response::new(empty());
            *r.status_mut() = StatusCode::SWITCHING_PROTOCOLS;
            r.headers_mut().insert(header::UPGRADE, HeaderValue::from_static("websocket"));
            r.headers_mut().insert(header::CONNECTION, HeaderValue::from_static("Upgrade"));
            r
        }
    });
}
