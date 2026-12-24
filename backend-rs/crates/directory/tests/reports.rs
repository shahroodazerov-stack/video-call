//! User reports and signed moderation actions (contract 09 §1–§3).

#![allow(clippy::unwrap_used)]

use aether_auth::SessionRevoker;
use aether_core::http::{Request, full};
use aether_core::token::key_fingerprint;
use aether_core::{Authenticator, Clock, Principal, Router, Tokens, Ulid};
use aether_directory::reports::{ReportService, routes, signature};
use aether_store::{AccountDeletion, DeletionChannel, Device, Registration, Store, User};
use http_body_util::BodyExt;
use serde_json::{Value, json};
use std::sync::{Arc, Mutex};
use std::time::Duration;

const SECRET: &[u8] = b"report-webhook-secret-0123456789";
const T0: i64 = 1_800_000_000_000;

#[derive(Default)]
struct Revoked(Mutex<Vec<(Ulid, Vec<u8>)>>);
impl SessionRevoker for Revoked {
    fn revoke(&self, user: Ulid, devices: &[u8]) {
        self.0.lock().unwrap().push((user, devices.to_vec()));
    }
}

struct Env {
    router: Router,
    clock: Clock,
    tokens: Arc<Tokens>,
    store: Store,
    authn: Authenticator,
    revoked: Arc<Revoked>,
}

fn env(secret: Option<&[u8]>) -> Env {
    let clock = Clock::manual(T0);
    let store = Store::open_temporary(clock.clone()).unwrap();
    let tokens = Arc::new(Tokens::new(&[2; 32], "t", Duration::from_secs(365 * 86_400), clock.clone()));
    let authn = Authenticator::new(tokens.clone(), Arc::new(store.clone()));
    let revoked = Arc::new(Revoked::default());
    let svc =
        ReportService::new(store.clone(), authn.clone(), clock.clone(), secret.map(<[u8]>::to_vec), revoked.clone());
    let mut router = Router::new();
    routes(&svc, &mut router);
    Env { router, clock, tokens, store, authn, revoked }
}

impl Env {
    async fn register(&self, id: Ulid, phone: u8) -> String {
        self.store
            .register(Registration {
                user: User { id, phone_hash: Some(vec![phone; 32]), ..User::default() },
                identity_key: vec![5; 32],
                identity_agreement: None,
                primary: Device {
                    user_id: id,
                    device_id: 1,
                    auth_key: vec![7; 32],
                    registration_id: 1,
                    ..Device::default()
                },
            })
            .await
            .unwrap();
        self.tokens.issue(Principal { user_id: id, device_id: 1 }, &key_fingerprint(&[7; 32]))
    }

    async fn call(&self, path: &str, header: (&str, String), body: &str) -> (u16, Value) {
        let req: Request = http::Request::builder()
            .method("POST")
            .uri(path)
            .header(header.0, header.1)
            .body(full(body.as_bytes().to_vec()))
            .unwrap();
        let resp = self.router.dispatch(req).await;
        let status = resp.status().as_u16();
        let bytes = resp.into_body().collect().await.unwrap().to_bytes();
        (status, serde_json::from_slice(&bytes).unwrap_or(Value::Null))
    }

    async fn report(&self, token: &str, body: &Value) -> (u16, Value) {
        self.call("/v1/reports", ("authorization", format!("Bearer {token}")), &body.to_string()).await
    }

    async fn act(&self, body: &Value) -> u16 {
        let body = body.to_string();
        self.call("/v1/moderation/actions", ("x-aether-signature", signature(SECRET, body.as_bytes())), &body).await.0
    }
}

fn with(base: &Value, field: &str, v: Value) -> Value {
    let mut b = base.clone();
    b[field] = v;
    b
}

#[tokio::test]
async fn a_report_is_checked_and_queued_for_the_webhook() {
    let e = env(None);
    let (ada, eve) = (Ulid::new(), Ulid::new());
    let (a, b) = (e.register(ada, 1).await, e.register(eve, 2).await);
    let (id, msg) = (Ulid::new(), Ulid::new());
    let r = json!({
        "id": id, "reported_user": eve, "reason": "child_safety", "context": "direct",
        "messages": [{"id": msg, "sent_at": 5, "kind": "voice_note"}],
    });
    for bad in [
        with(&r, "reported_user", json!(ada)),
        with(&r, "reason", json!("boring")),
        with(&r, "note", json!("é".repeat(1001))),
        with(&r, "extra", json!(1)),
        with(&r, "messages", json!(vec![r["messages"][0].clone(); 6])),
        with(&r, "messages", json!([{"id": msg, "sent_at": 5, "kind": "text", "text": "x".repeat(2001)}])),
    ] {
        assert_eq!(e.report(&a, &bad).await.0, 400, "{bad}");
    }
    assert_eq!(e.report(&a, &with(&r, "reported_user", json!(Ulid::new()))).await.0, 404);
    assert_eq!(e.report("nope", &r).await.0, 401);

    assert_eq!(e.report(&a, &r).await, (201, json!({"id": id, "received_at": T0})));
    e.clock.advance(Duration::from_secs(9));
    assert_eq!(e.report(&a, &r).await, (201, json!({"id": id, "received_at": T0})), "a retry is the same report");
    assert_eq!(e.report(&b, &with(&r, "reported_user", json!(ada))).await.0, 409, "someone else's id");

    let q = e.store.next_report(None).unwrap().unwrap();
    assert_eq!(
        serde_json::from_slice::<Value>(&q.body).unwrap(),
        json!({
            "id": id, "reported_user": eve, "reason": "child_safety", "context": "direct", "note": "",
            "messages": [{"id": msg, "sent_at": 5, "kind": "voice_note", "text": ""}],
            "reporter": ada, "received_at": T0,
        })
    );
    assert_eq!(e.store.next_report(Some(id)).unwrap(), None);
    e.store.delete_report(id).await.unwrap();
    assert_eq!(e.store.next_report(None).unwrap(), None);

    let mut last = 0;
    for _ in 0..20 {
        last = e.report(&a, &with(&r, "id", json!(Ulid::new()))).await.0;
    }
    assert_eq!(last, 429);
}

#[tokio::test]
async fn a_signed_suspension_ends_access_until_it_is_lifted() {
    let e = env(Some(SECRET));
    let eve = Ulid::new();
    let token = e.register(eve, 2).await;
    let act =
        |action: &str, until: i64, at: i64| json!({"user": eve, "action": action, "until": until, "issued_at": at});

    let body = act("suspend", 0, T0).to_string();
    let forged = signature(b"another secret", body.as_bytes());
    assert_eq!(e.call("/v1/moderation/actions", ("x-aether-signature", forged), &body).await.0, 401);
    assert_eq!(e.call("/v1/moderation/actions", ("x-other", String::new()), &body).await.0, 401);
    assert_eq!(e.act(&act("suspend", 0, T0 - 301_000)).await, 401, "stale");
    assert_eq!(e.act(&act("reinstate", 5, T0)).await, 400);
    assert_eq!(e.act(&json!({"user": Ulid::new(), "action": "suspend", "until": 0, "issued_at": T0})).await, 404);
    assert!(e.authn.authenticate_token(&token).is_some());

    assert_eq!(e.act(&act("suspend", 0, T0)).await, 204);
    assert!(e.authn.authenticate_token(&token).is_none());
    assert_eq!(*e.revoked.0.lock().unwrap(), [(eve, vec![1, 2, 3, 4, 5, 6])]);
    assert_eq!(e.act(&act("reinstate", 0, T0 + 1)).await, 204);
    assert!(e.authn.authenticate_token(&token).is_some());
    assert_eq!(e.act(&act("suspend", 0, T0)).await, 409, "a replay of the first action");

    // A temporary suspension ends by itself.
    assert_eq!(e.act(&act("suspend", T0 + 60_000, T0 + 2)).await, 204);
    assert!(e.store.suspended(&eve).unwrap());
    e.clock.advance(Duration::from_secs(60));
    assert!(!e.store.suspended(&eve).unwrap());

    // Deleting the account and registering the number again does not lift one.
    assert_eq!(e.act(&act("suspend", 0, T0 + 60_000)).await, 204);
    e.store
        .delete_account(AccountDeletion { user_id: eve, channel: DeletionChannel::OnWeb, deleted_at: T0 })
        .await
        .unwrap();
    let again = Ulid::new();
    e.register(again, 2).await;
    assert!(e.store.suspended(&again).unwrap());
    let other = Ulid::new();
    e.register(other, 3).await;
    assert!(!e.store.suspended(&other).unwrap());

    let off = env(None);
    assert_eq!(off.act(&act("suspend", 0, T0)).await, 503);
}
