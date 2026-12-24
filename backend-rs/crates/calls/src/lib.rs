//! Calls over HTTP (contract 05 §3–§4): coturn REST credentials (`GET /v1/calls/turn`) and the LiveKit group-room
//! token broker (`/v1/calls/rooms…`) with an in-memory slot registry, and persistent call links that open such a room
//! (`/v1/calls/links…`, contract 09 §4). 1:1 signalling lives in the relay.
//!
//! The registry is one mutex around a map of rooms; each room holds at most 64 slot expiries. Expired rooms are
//! dropped lazily on join and swept when the map grows, so memory tracks the number of live rooms.

mod jwt;
mod links;

use aether_core::http::{ApiError, Request, Response, json, read_body, status};
use aether_core::{Authenticator, Clock, Params, Principal, Router, Ulid};
use aether_store::Store;
use http::StatusCode;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::fmt::Write as _;
use std::sync::{Arc, Mutex};
use std::time::Duration;

/// Seats per room.
pub const MAX_PARTICIPANTS: usize = 64;
/// LiveKit token and slot lifetime.
pub const TOKEN_TTL: Duration = Duration::from_secs(6 * 3600);
/// Room lifetime from creation.
pub const ROOM_TTL: Duration = Duration::from_secs(24 * 3600);
/// Sweep expired rooms once the registry holds this many.
const SWEEP_AT: usize = 1024;

/// TURN REST settings.
#[derive(Debug, Clone, Default)]
pub struct TurnSettings {
    pub secret: Vec<u8>,
    pub uris: Vec<String>,
    pub ttl: Duration,
}

impl TurnSettings {
    fn enabled(&self) -> bool {
        !self.secret.is_empty() && !self.uris.is_empty()
    }
}

/// LiveKit settings.
#[derive(Debug, Clone, Default)]
pub struct LiveKitSettings {
    pub url: String,
    pub api_key: String,
    pub api_secret: String,
}

impl LiveKitSettings {
    fn enabled(&self) -> bool {
        !self.url.is_empty() && !self.api_key.is_empty() && !self.api_secret.is_empty()
    }
}

struct Room {
    expires_ms: i64,
    /// identity → slot expiry (ms).
    members: HashMap<String, i64>,
}

#[derive(Debug, PartialEq, Eq)]
enum RoomError {
    NotFound,
    Full,
}

/// The calls HTTP service.
pub struct CallsService {
    store: Store,
    authn: Authenticator,
    clock: Clock,
    turn: TurnSettings,
    livekit: LiveKitSettings,
    rooms: Mutex<HashMap<String, Room>>,
}

/// `lowercase_hex(user) ":" device` — the LiveKit identity and the client's call participant id.
pub fn identity(p: &Principal) -> String {
    let mut s = String::with_capacity(44);
    aether_core::hex::push(&mut s, p.user_id.as_bytes());
    let _ = write!(s, ":{}", p.device_id);
    s
}

#[derive(Serialize)]
struct Grant<'a> {
    room: &'a str,
    url: &'a str,
    token: String,
    expires_at: i64,
    participants: usize,
    max_participants: usize,
}

impl CallsService {
    pub fn new(
        store: Store,
        authn: Authenticator,
        clock: Clock,
        turn: TurnSettings,
        livekit: LiveKitSettings,
    ) -> Arc<Self> {
        Arc::new(CallsService { store, authn, clock, turn, livekit, rooms: Mutex::new(HashMap::new()) })
    }

    fn principal(&self, req: &Request) -> Result<Principal, Response> {
        self.authn.require(req).map_err(ApiError::into_response)
    }

    async fn turn(self: Arc<Self>, req: Request, _: Params) -> Response {
        let p = match self.principal(&req) {
            Ok(p) => p,
            Err(r) => return r,
        };
        if !self.turn.enabled() {
            return ApiError::new(StatusCode::SERVICE_UNAVAILABLE, "turn_unavailable", "calls: TURN is not configured")
                .into_response();
        }
        let ttl_ms = i64::try_from(self.turn.ttl.as_millis()).unwrap_or(i64::MAX / 2);
        let expiry = (self.clock.now_ms().saturating_add(ttl_ms)).div_euclid(1000);
        let (username, password) =
            aether_turn::auth::rest_credentials(&self.turn.secret, &p.user_id.to_string(), expiry);
        #[derive(Serialize)]
        struct Out {
            username: String,
            password: String,
            ttl_s: u32,
            uris: Vec<String>,
        }
        let ttl_s = u32::try_from(self.turn.ttl.as_secs()).unwrap_or(u32::MAX);
        let uris =
            aether_turn::pick::uris_for(&self.turn.uris, p.user_id.as_bytes(), aether_turn::pick::HOSTS_PER_USER);
        json(StatusCode::OK, &Out { username, password, ttl_s, uris })
    }

    fn unavailable() -> Response {
        ApiError::new(StatusCode::SERVICE_UNAVAILABLE, "livekit_unavailable", "calls: LiveKit is not configured")
            .into_response()
    }

    fn room_error(e: RoomError) -> Response {
        match e {
            RoomError::NotFound => ApiError::new(StatusCode::NOT_FOUND, "not_found", "no such room").into_response(),
            RoomError::Full => {
                ApiError::new(StatusCode::CONFLICT, "room_full", "room has reached 64 participants").into_response()
            }
        }
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, HashMap<String, Room>> {
        self.rooms.lock().unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    /// Creates the room unless an unexpired one exists (its slots and expiry are kept).
    fn create(&self, room: &str, now: i64) {
        let mut rooms = self.lock();
        if rooms.len() >= SWEEP_AT {
            rooms.retain(|_, r| now <= r.expires_ms);
        }
        if rooms.get(room).is_some_and(|r| now < r.expires_ms) {
            return;
        }
        let expires_ms = now + ROOM_TTL.as_millis() as i64;
        rooms.insert(room.to_owned(), Room { expires_ms, members: HashMap::new() });
    }

    fn join(&self, room: &str, identity: &str, now: i64, until: i64) -> Result<usize, RoomError> {
        let mut rooms = self.lock();
        let Some(r) = rooms.get_mut(room) else {
            return Err(RoomError::NotFound);
        };
        if now > r.expires_ms {
            rooms.remove(room);
            return Err(RoomError::NotFound);
        }
        r.members.retain(|_, exp| *exp > now);
        if !r.members.contains_key(identity) && r.members.len() >= MAX_PARTICIPANTS {
            return Err(RoomError::Full);
        }
        r.members.insert(identity.to_owned(), until);
        Ok(r.members.len())
    }

    /// Seats taken in `room` now.
    fn seats(&self, room: &str, now: i64) -> usize {
        self.lock().get(room).map_or(0, |r| r.members.values().filter(|exp| **exp > now).count())
    }

    fn leave(&self, room: &str, identity: &str) {
        if let Some(r) = self.lock().get_mut(room) {
            r.members.remove(identity);
        }
    }

    /// Reserves a slot and mints the grant.
    fn grant(&self, room: &str, p: &Principal, status_code: StatusCode) -> Response {
        let now = self.clock.now_ms();
        let ttl_ms = TOKEN_TTL.as_millis() as i64;
        let id = identity(p);
        let participants = match self.join(room, &id, now, now + ttl_ms) {
            Ok(n) => n,
            Err(e) => return Self::room_error(e),
        };
        let token =
            jwt::livekit_token(&self.livekit.api_key, &self.livekit.api_secret, &id, room, now.div_euclid(1000));
        json(
            status_code,
            &Grant {
                room,
                url: &self.livekit.url,
                token,
                expires_at: (now + ttl_ms).div_euclid(1000),
                participants,
                max_participants: MAX_PARTICIPANTS,
            },
        )
    }

    async fn create_room(self: Arc<Self>, req: Request, _: Params) -> Response {
        #[derive(Deserialize, Default)]
        #[serde(deny_unknown_fields, default)]
        struct Body {
            room: Option<String>,
        }
        let p = match self.principal(&req) {
            Ok(p) => p,
            Err(r) => return r,
        };
        // Go decodes unless Content-Length is exactly 0 (an empty chunked body is an EOF error).
        let has_body = match req.headers().get(http::header::CONTENT_LENGTH).and_then(|v| v.to_str().ok()) {
            Some(n) => n.trim() != "0",
            None => {
                req.headers().contains_key(http::header::TRANSFER_ENCODING)
                    || !http_body::Body::is_end_stream(req.body())
            }
        };
        let mut requested = String::new();
        if has_body {
            let (parts, body) = req.into_parts();
            let bytes = match read_body(&parts.headers, body, aether_core::http::MAX_JSON_BODY).await {
                Ok(b) => b,
                Err(e) => return ApiError::invalid(e.to_string()).into_response(),
            };
            if bytes.iter().all(u8::is_ascii_whitespace) {
                return ApiError::invalid("EOF").into_response();
            }
            match aether_core::http::parse_json::<Option<Body>>(&bytes) {
                Ok(b) => requested = b.and_then(|b| b.room).unwrap_or_default(),
                Err(e) => return e.into_response(),
            }
        }
        if !self.livekit.enabled() {
            return Self::unavailable();
        }
        let room = if requested.is_empty() {
            Ulid::new().to_string()
        } else {
            match Ulid::parse(&requested) {
                Ok(id) => id.to_string(),
                Err(_) => return ApiError::invalid("calls: room id must be a ULID").into_response(),
            }
        };
        self.create(&room, self.clock.now_ms());
        self.grant(&room, &p, StatusCode::CREATED)
    }

    async fn join_room(self: Arc<Self>, req: Request, params: Params) -> Response {
        let p = match self.principal(&req) {
            Ok(p) => p,
            Err(r) => return r,
        };
        if !self.livekit.enabled() {
            return Self::unavailable();
        }
        let room = params.get("room");
        if Ulid::parse(room).is_err() {
            return Self::room_error(RoomError::NotFound);
        }
        self.grant(room, &p, StatusCode::OK)
    }

    async fn leave_room(self: Arc<Self>, req: Request, params: Params) -> Response {
        let p = match self.principal(&req) {
            Ok(p) => p,
            Err(r) => return r,
        };
        if !self.livekit.enabled() {
            return Self::unavailable();
        }
        self.leave(params.get("room"), &identity(&p));
        status(StatusCode::NO_CONTENT)
    }
}

/// Registers the calls routes.
pub fn routes(svc: &Arc<CallsService>, r: &mut Router) {
    macro_rules! route {
        ($pattern:literal, $method:ident) => {{
            let s = svc.clone();
            r.route($pattern, move |req, params| s.clone().$method(req, params));
        }};
    }
    route!("GET /v1/calls/turn", turn);
    route!("POST /v1/calls/rooms", create_room);
    route!("POST /v1/calls/rooms/{room}/token", join_room);
    route!("DELETE /v1/calls/rooms/{room}/participant", leave_room);
    route!("POST /v1/calls/links", create_link);
    route!("GET /v1/calls/links", list_links);
    route!("GET /v1/calls/links/{token}", show_link);
    route!("POST /v1/calls/links/{token}/join", join_link);
    route!("DELETE /v1/calls/links/{token}", delete_link);
}
