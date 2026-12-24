//! Ports of Go's `TestCallEndpoints`, `TestBrokerMemory` and `TestBrokerRequestedRoomIsCreateOrJoin`.

#![allow(clippy::unwrap_used)]

use aether_calls::{CallsService, LiveKitSettings, TurnSettings, identity};
use aether_core::http::{Request, full};
use aether_core::token::key_fingerprint;
use aether_core::{Authenticator, Clock, Principal, Router, Tokens, Ulid};
use aether_store::{Device, Registration, Store, User};
use http_body_util::BodyExt;
use serde_json::Value;
use std::sync::Arc;
use std::time::Duration;

const T0: i64 = 1_800_000_000_000;

struct Env {
    router: Router,
    clock: Clock,
    tokens: Arc<Tokens>,
    store: Store,
}

fn env(turn: bool, livekit: bool) -> Env {
    let clock = Clock::manual(T0);
    let store = Store::open_temporary(clock.clone()).unwrap();
    let tokens = Arc::new(Tokens::new(&[2; 32], "t", Duration::from_secs(365 * 86_400), clock.clone()));
    let authn = Authenticator::new(tokens.clone(), Arc::new(store.clone()));
    let turn = if turn {
        TurnSettings {
            secret: b"aether-turn-secret".to_vec(),
            uris: vec!["turns:turn.aether.local:443?transport=tcp".into()],
            ttl: Duration::from_secs(86_400),
        }
    } else {
        TurnSettings::default()
    };
    let livekit = LiveKitSettings {
        url: "wss://lk.example".into(),
        api_key: if livekit { "APIaether".into() } else { String::new() },
        api_secret: "dev-livekit-secret-change-me-0123456789".into(),
    };
    let svc = CallsService::new(store.clone(), authn, clock.clone(), turn, livekit);
    let mut router = Router::new();
    aether_calls::routes(&svc, &mut router);
    Env { router, clock, tokens, store }
}

impl Env {
    async fn device(&self, id: Ulid, device: u8) -> String {
        let auth_key = vec![device; 32];
        if device == 1 {
            self.store
                .register(Registration {
                    user: User { id, phone_hash: Some(id.as_bytes().repeat(2)), ..User::default() },
                    identity_key: vec![5; 32],
                    identity_agreement: None,
                    primary: Device {
                        user_id: id,
                        device_id: 1,
                        auth_key: auth_key.clone(),
                        registration_id: 1,
                        ..Device::default()
                    },
                })
                .await
                .unwrap();
        }
        self.tokens.issue(Principal { user_id: id, device_id: 1 }, &key_fingerprint(&auth_key))
    }

    async fn call(&self, method: &str, path: &str, token: Option<&str>, body: &str) -> (u16, http::HeaderMap, Value) {
        let mut b = http::Request::builder().method(method).uri(path);
        if let Some(t) = token {
            b = b.header("authorization", format!("Bearer {t}"));
        }
        if !body.is_empty() {
            b = b.header("content-length", body.len());
        }
        let req: Request = b.body(full(body.as_bytes().to_vec())).unwrap();
        let resp = self.router.dispatch(req).await;
        let status = resp.status().as_u16();
        let headers = resp.headers().clone();
        let bytes = resp.into_body().collect().await.unwrap().to_bytes();
        (status, headers, serde_json::from_slice(&bytes).unwrap_or(Value::Null))
    }
}

#[tokio::test]
async fn turn_credentials_follow_the_coturn_rest_scheme() {
    let e = env(true, true);
    let alice = Ulid::parse("01J9ZQ4V6K3M8N2P5R7T9W1X3Y").unwrap();
    let t = e.device(alice, 1).await;
    let (s, h, v) = e.call("GET", "/v1/calls/turn", Some(&t), "").await;
    assert_eq!(s, 200);
    assert_eq!(h["cache-control"], "no-store");
    assert_eq!(v["username"], "1800086400:01J9ZQ4V6K3M8N2P5R7T9W1X3Y");
    assert_eq!(v["password"], "5UOcveF92H7kWtj1And+75JNYes=");
    assert_eq!(v["ttl_s"], 86400);
    assert_eq!(v["uris"][0], "turns:turn.aether.local:443?transport=tcp");
    assert_eq!(e.call("GET", "/v1/calls/turn", None, "").await.0, 401);
    assert_eq!(e.call("HEAD", "/v1/calls/turn", Some(&t), "").await.0, 200);

    let off = env(false, false);
    let t = off.device(alice, 1).await;
    let (s, _, v) = off.call("GET", "/v1/calls/turn", Some(&t), "").await;
    assert_eq!((s, v["code"].as_str()), (503, Some("turn_unavailable")));
    assert_eq!(off.call("POST", "/v1/calls/rooms", Some(&t), "").await.0, 503);
    assert_eq!(off.call("POST", "/v1/calls/rooms", Some(&t), "{\"x\":1}").await.0, 400, "decode precedes the gate");
    assert_eq!(off.call("DELETE", "/v1/calls/rooms/X/participant", Some(&t), "").await.0, 503);
}

#[tokio::test]
async fn broker_fills_rooms_to_sixty_four_and_expires_slots() {
    let e = env(true, true);
    let owner = Ulid::new();
    let t = e.device(owner, 1).await;
    let (s, _, g) = e.call("POST", "/v1/calls/rooms", Some(&t), "").await;
    assert_eq!(s, 201);
    assert_eq!((g["participants"].as_u64(), g["max_participants"].as_u64()), (Some(1), Some(64)));
    assert_eq!(g["url"], "wss://lk.example");
    assert_eq!(g["expires_at"], (T0 / 1000) + 6 * 3600);
    let room = g["room"].as_str().unwrap().to_owned();
    let token = g["token"].as_str().unwrap();
    let claims: Value =
        serde_json::from_slice(&aether_core::b64::decode_url(token.split('.').nth(1).unwrap()).unwrap()).unwrap();
    assert_eq!(claims["iss"], "APIaether");
    assert_eq!(claims["identity"], identity(&Principal { user_id: owner, device_id: 1 }));
    assert_eq!(claims["video"], serde_json::json!({"roomJoin": true, "room": room}));
    assert_eq!(claims["roomConfig"]["maxParticipants"], 64);

    let join = format!("/v1/calls/rooms/{room}/token");
    for i in 2..=64 {
        let t = e.device(Ulid::new(), 1).await;
        let (s, _, g) = e.call("POST", &join, Some(&t), "").await;
        assert_eq!((s, g["participants"].as_u64()), (200, Some(i)));
    }
    let late = e.device(Ulid::new(), 1).await;
    let (s, _, v) = e.call("POST", &join, Some(&late), "").await;
    assert_eq!((s, v["code"].as_str()), (409, Some("room_full")));
    let (s, _, g) = e.call("POST", &join, Some(&t), "").await;
    assert_eq!((s, g["participants"].as_u64()), (200, Some(64)), "rejoin never full");
    assert_eq!(e.call("DELETE", &format!("/v1/calls/rooms/{room}/participant"), Some(&t), "").await.0, 204);
    assert_eq!(e.call("POST", &join, Some(&late), "").await.0, 200);

    e.clock.advance(Duration::from_secs(7 * 3600));
    let (s, _, g) = e.call("POST", &join, Some(&t), "").await;
    assert_eq!((s, g["participants"].as_u64()), (200, Some(1)));
    assert_eq!(e.call("POST", "/v1/calls/rooms/01J9ZQ4V6K3M8N2P5R7T9W1X3Z/token", Some(&t), "").await.0, 404);
    assert_eq!(e.call("POST", "/v1/calls/rooms/not-a-ulid/token", Some(&t), "").await.0, 404);
    assert_eq!(e.call("DELETE", "/v1/calls/rooms/whatever/participant", Some(&t), "").await.0, 204);

    e.clock.advance(Duration::from_secs(18 * 3600));
    assert_eq!(e.call("POST", &join, Some(&t), "").await.0, 404, "rooms expire a day after creation");
}

#[tokio::test]
async fn requested_room_is_create_or_join() {
    let e = env(true, true);
    let a = e.device(Ulid::new(), 1).await;
    let b = e.device(Ulid::new(), 1).await;
    let body = r#"{"room":"01j9zq4v6k3m8n2p5r7t9w1x3z"}"#;
    let (s, _, g) = e.call("POST", "/v1/calls/rooms", Some(&a), body).await;
    assert_eq!((s, g["room"].as_str(), g["participants"].as_u64()), (201, Some("01J9ZQ4V6K3M8N2P5R7T9W1X3Z"), Some(1)));
    let (s, _, g) = e.call("POST", "/v1/calls/rooms", Some(&b), body).await;
    assert_eq!((s, g["participants"].as_u64()), (201, Some(2)));
    let (s, _, v) = e.call("POST", "/v1/calls/rooms", Some(&a), r#"{"room":"not-a-ulid"}"#).await;
    assert_eq!((s, v["message"].as_str()), (400, Some("calls: room id must be a ULID")));
    assert_eq!(e.call("POST", "/v1/calls/rooms", Some(&a), "null").await.0, 201);
}

#[tokio::test]
async fn call_links_open_one_room_until_deleted_or_expired() {
    let e = env(true, true);
    let owner = Ulid::new();
    let (a, b) = (e.device(owner, 1).await, e.device(Ulid::new(), 1).await);
    let (s, _, l) = e.call("POST", "/v1/calls/links", Some(&a), r#"{"video":true}"#).await;
    assert_eq!((s, l["video"].as_bool(), l["participants"].as_u64()), (201, Some(true), Some(0)));
    assert_eq!((l["creator"].as_str(), l["created_at"].as_i64()), (Some(owner.to_string().as_str()), Some(T0)));
    assert_eq!(l["expires_at"], T0 + 90 * 86_400_000);
    assert!(l.get("room").is_none(), "the room is only for people who join");
    let path = format!("/v1/calls/links/{}", l["token"].as_str().unwrap());
    let join = format!("{path}/join");

    let (s, _, g1) = e.call("POST", &join, Some(&a), "").await;
    let (_, _, g2) = e.call("POST", &join, Some(&b), "").await;
    assert_eq!((s, g2["participants"].as_u64()), (200, Some(2)));
    assert_eq!(g1["room"], g2["room"]);
    assert_eq!(e.call("GET", &path, Some(&b), "").await.2["participants"], 2);
    // The room registry forgets a room after a day; the link opens it again.
    e.clock.advance(Duration::from_secs(25 * 3600));
    let (s, _, g3) = e.call("POST", &join, Some(&b), "").await;
    assert_eq!((s, &g3["room"], g3["participants"].as_u64()), (200, &g1["room"], Some(1)));

    assert_eq!(e.call("GET", "/v1/calls/links", Some(&a), "").await.2["links"].as_array().unwrap().len(), 1);
    assert_eq!(e.call("GET", "/v1/calls/links", Some(&b), "").await.2["links"], serde_json::json!([]));
    assert_eq!(e.call("DELETE", &path, Some(&b), "").await.0, 404, "only the creator deletes");
    assert_eq!(e.call("DELETE", &path, Some(&a), "").await.0, 204);
    assert_eq!(e.call("POST", &join, Some(&b), "").await.0, 404);

    let (_, _, l) = e.call("POST", "/v1/calls/links", Some(&a), r#"{"video":false}"#).await;
    let path = format!("/v1/calls/links/{}", l["token"].as_str().unwrap());
    e.clock.advance(Duration::from_secs(90 * 86_400));
    assert_eq!(e.call("GET", &path, Some(&a), "").await.0, 404, "expired");
    for bad in ["/v1/calls/links/short", "/v1/calls/links/!!!!!!!!!!!!!!!!!!!!!!"] {
        assert_eq!(e.call("GET", bad, Some(&a), "").await.0, 404);
    }
    assert_eq!(e.call("GET", &path, None, "").await.0, 401);
    assert_eq!(e.call("POST", "/v1/calls/links", Some(&a), "{}").await.0, 400);
}

#[tokio::test]
async fn an_account_holds_a_hundred_live_links() {
    let e = env(true, true);
    let t = e.device(Ulid::new(), 1).await;
    for _ in 0..100 {
        assert_eq!(e.call("POST", "/v1/calls/links", Some(&t), r#"{"video":false}"#).await.0, 201);
    }
    let (s, _, v) = e.call("POST", "/v1/calls/links", Some(&t), r#"{"video":false}"#).await;
    assert_eq!((s, v["code"].as_str()), (409, Some("too_many_links")));
    e.clock.advance(Duration::from_secs(90 * 86_400));
    assert_eq!(e.call("POST", "/v1/calls/links", Some(&t), r#"{"video":false}"#).await.0, 201, "expired ones go");
}

/// The few LiveKit signalling messages the room test reads and writes (livekit_rtc.proto, livekit_models.proto).
mod signal {
    #[derive(Clone, PartialEq, prost::Message)]
    pub struct Room {
        #[prost(string, tag = "2")]
        pub name: String,
        #[prost(uint32, tag = "4")]
        pub max_participants: u32,
    }
    #[derive(Clone, PartialEq, prost::Message)]
    pub struct Participant {
        #[prost(string, tag = "2")]
        pub identity: String,
    }
    #[derive(Clone, PartialEq, prost::Message)]
    pub struct Join {
        #[prost(message, optional, tag = "1")]
        pub room: Option<Room>,
        #[prost(message, optional, tag = "2")]
        pub participant: Option<Participant>,
        #[prost(message, repeated, tag = "3")]
        pub others: Vec<Participant>,
    }
    #[derive(Clone, PartialEq, prost::Message)]
    pub struct Update {
        #[prost(message, repeated, tag = "1")]
        pub participants: Vec<Participant>,
    }
    #[derive(Clone, PartialEq, prost::Message)]
    pub struct TrackPublished {
        #[prost(string, tag = "1")]
        pub cid: String,
    }
    #[derive(Clone, PartialEq, prost::Message)]
    pub struct Response {
        #[prost(message, optional, tag = "1")]
        pub join: Option<Join>,
        #[prost(message, optional, tag = "5")]
        pub update: Option<Update>,
        #[prost(message, optional, tag = "6")]
        pub published: Option<TrackPublished>,
    }
    #[derive(Clone, PartialEq, prost::Message)]
    pub struct AddTrack {
        #[prost(string, tag = "1")]
        pub cid: String,
        #[prost(string, tag = "2")]
        pub name: String,
    }
    #[derive(Clone, PartialEq, prost::Message)]
    pub struct Request {
        #[prost(message, optional, tag = "4")]
        pub add_track: Option<AddTrack>,
    }
}

type Socket = tokio_tungstenite::WebSocketStream<tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>>;

/// Opens the signalling connection a LiveKit client opens; `Err` carries the HTTP status of a refusal.
async fn enter(sfu: &str, token: &str) -> Result<(Socket, signal::Join), u16> {
    use tokio_tungstenite::tungstenite::Error;
    match tokio_tungstenite::connect_async(format!("ws://{sfu}/rtc?access_token={token}&protocol=9")).await {
        Ok((mut ws, _)) => {
            let join = until(&mut ws, |r| r.join).await;
            Ok((ws, join))
        }
        Err(Error::Http(r)) => Err(r.status().as_u16()),
        Err(e) => panic!("{e}"),
    }
}

async fn until<T>(ws: &mut Socket, pick: impl Fn(signal::Response) -> Option<T>) -> T {
    use futures_util::StreamExt;
    let found = async {
        loop {
            let m = ws.next().await.expect("LiveKit closed the connection").unwrap();
            if m.is_binary()
                && let Some(t) = pick(prost::Message::decode(m.into_data()).unwrap())
            {
                return t;
            }
        }
    };
    tokio::time::timeout(Duration::from_secs(10), found).await.expect("LiveKit did not answer")
}

struct Sfu(std::process::Child);
impl Drop for Sfu {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

/// Grants from the gateway let people into rooms of a real LiveKit server, for a group call and for a call link.
/// `LIVEKIT_SERVER` names the server's binary.
#[tokio::test]
#[ignore = "needs a LiveKit server binary in LIVEKIT_SERVER"]
async fn grants_open_rooms_on_a_real_livekit_server() {
    use futures_util::SinkExt;
    let free = || std::net::TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port();
    let (port, tcp, udp) = (free(), free(), free());
    let config = format!(
        "{{port: {port}, bind_addresses: [127.0.0.1], rtc: {{tcp_port: {tcp}, udp_port: {udp}, use_external_ip: false}}, \
         keys: {{APIaether: dev-livekit-secret-change-me-0123456789}}}}"
    );
    let server = std::env::var("LIVEKIT_SERVER").expect("LIVEKIT_SERVER");
    let _sfu = Sfu(std::process::Command::new(server).args(["--config-body", &config]).spawn().unwrap());
    let sfu = format!("127.0.0.1:{port}");
    for _ in 0..100 {
        if tokio::net::TcpStream::connect(&sfu).await.is_ok() {
            break;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }

    let e = env(true, true);
    e.clock.set_ms(Clock::system().now_ms());
    let (alice, bob) = (Ulid::new(), Ulid::new());
    let (a, b) = (e.device(alice, 1).await, e.device(bob, 1).await);
    let id = |user_id| identity(&Principal { user_id, device_id: 1 });

    let (_, _, group) = e.call("POST", "/v1/calls/rooms", Some(&a), "").await;
    let group_join = format!("/v1/calls/rooms/{}/token", group["room"].as_str().unwrap());
    let (_, _, link) = e.call("POST", "/v1/calls/links", Some(&a), r#"{"video":true}"#).await;
    let link_join = format!("/v1/calls/links/{}/join", link["token"].as_str().unwrap());
    let mut rooms = Vec::new();
    for path in [&group_join, &link_join] {
        let (s, _, ga) = e.call("POST", path, Some(&a), "").await;
        assert_eq!(s, 200, "{path}");
        let (mut wa, ja) = enter(&sfu, ga["token"].as_str().unwrap()).await.unwrap();
        let room = ja.room.unwrap();
        assert_eq!(room.name, ga["room"].as_str().unwrap());
        assert_eq!(room.max_participants, 64, "LiveKit enforces the gateway's limit too");
        assert_eq!(ja.participant.unwrap().identity, id(alice));
        assert!(ja.others.is_empty());

        let (_, _, gb) = e.call("POST", path, Some(&b), "").await;
        let (_wb, jb) = enter(&sfu, gb["token"].as_str().unwrap()).await.unwrap();
        assert_eq!(jb.room.unwrap().name, room.name);
        assert_eq!(jb.others.iter().map(|p| p.identity.as_str()).collect::<Vec<_>>(), [id(alice)]);
        until(&mut wa, |r| r.update?.participants.iter().any(|p| p.identity == id(bob)).then_some(())).await;

        let track = signal::AddTrack { cid: "mic".into(), name: "microphone".into() };
        let ask = prost::Message::encode_to_vec(&signal::Request { add_track: Some(track) });
        wa.send(ask.into()).await.unwrap();
        assert_eq!(until(&mut wa, |r| r.published).await.cid, "mic", "a member may publish");
        rooms.push(room.name);
    }
    assert_ne!(rooms[0], rooms[1]);

    let token = group["token"].as_str().unwrap();
    let forged = format!("{}.{}", token.rsplit_once('.').unwrap().0, aether_core::b64::encode_url(&[0; 32]));
    assert_eq!(enter(&sfu, &forged).await.err(), Some(401));
}
