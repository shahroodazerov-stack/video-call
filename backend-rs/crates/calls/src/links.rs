//! Call links (contract 09 §4). The link's media key lives in the URL fragment and never reaches the gateway.

use crate::CallsService;
use aether_core::b64;
use aether_core::http::{ApiError, Request, Response, json, read_json, status};
use aether_core::{Params, Principal, Ulid};
use aether_store::{CallLink, StoreError};
use http::StatusCode;
use serde::{Deserialize, Serialize};
use std::sync::Arc;

#[derive(Serialize)]
struct LinkBody {
    token: String,
    video: bool,
    creator: Ulid,
    created_at: i64,
    expires_at: i64,
    participants: usize,
}

fn store_error(e: StoreError) -> Response {
    match e {
        StoreError::NotFound => ApiError::not_found(),
        StoreError::Full => ApiError::storage_full(),
        StoreError::QuotaExceeded => {
            ApiError::new(StatusCode::CONFLICT, "too_many_links", "delete a call link before making another")
        }
        e => {
            tracing::error!(error = %e, "call links: store failure");
            ApiError::internal()
        }
    }
    .into_response()
}

impl CallsService {
    fn link_body(&self, l: &CallLink) -> LinkBody {
        LinkBody {
            token: b64::encode_url(&l.token),
            video: l.video,
            creator: l.creator,
            created_at: l.created_at,
            expires_at: l.expires_at,
            participants: self.seats(&l.room.to_string(), self.clock.now_ms()),
        }
    }

    /// The caller, once the token and the LiveKit settings are in order.
    fn link_caller(&self, req: &Request) -> Result<Principal, Response> {
        let p = self.principal(req)?;
        if self.livekit.enabled() { Ok(p) } else { Err(Self::unavailable()) }
    }

    fn find_link(&self, params: &Params) -> Result<CallLink, Response> {
        self.store.call_link(&link_token(params)?).map_err(store_error)
    }

    pub(crate) async fn create_link(self: Arc<Self>, req: Request, _: Params) -> Response {
        #[derive(Deserialize)]
        #[serde(deny_unknown_fields)]
        struct Body {
            video: bool,
        }
        let p = match self.link_caller(&req) {
            Ok(p) => p,
            Err(r) => return r,
        };
        let body: Body = match read_json(req).await {
            Ok(b) => b,
            Err(e) => return e.into_response(),
        };
        match self.store.create_call_link(p.user_id, aether_core::rand::bytes(), body.video).await {
            Ok(l) => json(StatusCode::CREATED, &self.link_body(&l)),
            Err(e) => store_error(e),
        }
    }

    pub(crate) async fn list_links(self: Arc<Self>, req: Request, _: Params) -> Response {
        #[derive(Serialize)]
        struct Out {
            links: Vec<LinkBody>,
        }
        let p = match self.link_caller(&req) {
            Ok(p) => p,
            Err(r) => return r,
        };
        match self.store.call_links(p.user_id) {
            Ok(links) => json(StatusCode::OK, &Out { links: links.iter().map(|l| self.link_body(l)).collect() }),
            Err(e) => store_error(e),
        }
    }

    pub(crate) async fn show_link(self: Arc<Self>, req: Request, params: Params) -> Response {
        match self.link_caller(&req).and_then(|_| self.find_link(&params)) {
            Ok(l) => json(StatusCode::OK, &self.link_body(&l)),
            Err(r) => r,
        }
    }

    pub(crate) async fn join_link(self: Arc<Self>, req: Request, params: Params) -> Response {
        match self.link_caller(&req).and_then(|p| Ok((p, self.find_link(&params)?))) {
            Ok((p, l)) => {
                let room = l.room.to_string();
                self.create(&room, self.clock.now_ms());
                self.grant(&room, &p, StatusCode::OK)
            }
            Err(r) => r,
        }
    }

    pub(crate) async fn delete_link(self: Arc<Self>, req: Request, params: Params) -> Response {
        let (p, token) = match self.link_caller(&req).and_then(|p| Ok((p, link_token(&params)?))) {
            Ok(x) => x,
            Err(r) => return r,
        };
        match self.store.delete_call_link(p.user_id, token).await {
            Ok(()) => status(StatusCode::NO_CONTENT),
            Err(e) => store_error(e),
        }
    }
}

fn link_token(params: &Params) -> Result<[u8; 16], Response> {
    b64::decode_url(params.get("token"))
        .ok()
        .and_then(|b| b.try_into().ok())
        .ok_or_else(|| ApiError::not_found().into_response())
}
