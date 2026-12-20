//! Ports of Go's `directory_test.go` and `discovery_test.go` HTTP tests.

#![allow(clippy::unwrap_used)]

use aether_core::http::{Request, full};
use aether_core::token::key_fingerprint;
use aether_core::{Authenticator, Clock, Principal, Router, Tokens, Ulid};
use aether_directory::oprf::{Oprf, hash_to_curve};
use aether_directory::{DirectoryService, Limits};
use aether_store::{Device, Registration, Store, User};
use http_body_util::BodyExt;
use serde_json::{Value, json};
use std::sync::Arc;
use std::time::Duration;

struct Env {
    router: Router,
    clock: Clock,
    tokens: Arc<Tokens>,
    store: Store,
    oprf: Arc<Oprf>,
}

fn env(limits: Limits) -> Env {
    let clock = Clock::manual(1_800_000_000_000);
    let store = Store::open_temporary(clock.clone()).unwrap();
    let tokens = Arc::new(Tokens::new(&[2; 32], "t", Duration::from_secs(365 * 86_400), clock.clone()));
    let authn = Authenticator::new(tokens.clone(), Arc::new(store.clone()));
    let oprf = Arc::new(Oprf::new(b"test-pepper").unwrap());
    let svc = DirectoryService::new(store.clone(), authn, clock.clone(), oprf.clone(), limits);
    let mut router = Router::new();
    aether_directory::routes(&svc, &mut router);
    Env { router, clock, tokens, store, oprf }
}

impl Env {
    async fn user(&self) -> (Ulid, String) {
        let id = Ulid::new();
        let auth_key = id.as_bytes().repeat(2);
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
        (id, self.tokens.issue(Principal { user_id: id, device_id: 1 }, &key_fingerprint(&auth_key)))
    }

    async fn call(&self, method: &str, path: &str, token: &str, body: &str) -> (u16, String) {
        let req: Request = http::Request::builder()
            .method(method)
            .uri(path)
            .header("authorization", format!("Bearer {token}"))
            .body(full(body.as_bytes().to_vec()))
            .unwrap();
        let resp = self.router.dispatch(req).await;
        let status = resp.status().as_u16();
        let bytes = resp.into_body().collect().await.unwrap().to_bytes();
        (status, String::from_utf8_lossy(&bytes).into_owned())
    }
}

fn code(body: &str) -> String {
    serde_json::from_str::<Value>(body).map(|v| v["code"].as_str().unwrap_or("").to_owned()).unwrap_or_default()
}

#[tokio::test]
async fn claim_lookup_and_release() {
    let e = env(Limits::default());
    let (ada, a) = e.user().await;
    let (_, b) = e.user().await;
    assert_eq!(
        e.call("PUT", "/v1/account/username", &a, r#"{"username":"@Ada_L"}"#).await,
        (200, "{\"username\":\"ada_l\"}\n".into())
    );
    let (s, body) = e.call("PUT", "/v1/account/username", &b, r#"{"username":"ada_l"}"#).await;
    assert_eq!((s, code(&body).as_str()), (409, "username_taken"));
    let (s, body) = e.call("PUT", "/v1/account/username", &b, r#"{"username":"x"}"#).await;
    assert_eq!((s, code(&body).as_str()), (400, "invalid_username"));
    assert_eq!(e.call("PUT", "/v1/account/username", &b, "").await.0, 400);
    assert_eq!(e.call("PUT", "/v1/account/username", &b, r#"{"username":"bob","x":1}"#).await.0, 400);
    let (s, body) = e.call("GET", "/v1/usernames/ADA_L", &b, "").await;
    assert_eq!((s, body), (200, format!("{{\"user_id\":\"{ada}\",\"username\":\"ada_l\"}}\n")));
    assert_eq!(e.call("GET", "/v1/usernames/%40Ada_l", &b, "").await.0, 200);
    assert_eq!(e.call("GET", "/v1/usernames/x", &b, "").await.0, 404, "invalid names are not found");
    assert_eq!(e.call("DELETE", "/v1/account/username", &a, "").await.0, 204);
    assert_eq!(e.call("DELETE", "/v1/account/username", &a, "").await.0, 204);
    assert_eq!(e.call("GET", "/v1/usernames/ada_l", &b, "").await.0, 404);
    assert_eq!(e.call("PUT", "/v1/account/username", &b, r#"{"username":"ada_l"}"#).await.0, 200);
}

#[tokio::test]
async fn lookups_are_rate_limited_per_account() {
    let e = env(Limits { lookups_per_minute: 3, discovery_per_day: 0 });
    let (_, t) = e.user().await;
    for _ in 0..3 {
        assert_eq!(e.call("GET", "/v1/usernames/nobody", &t, "").await.0, 404);
    }
    let (s, body) = e.call("GET", "/v1/usernames/nobody", &t, "").await;
    assert_eq!((s, code(&body).as_str()), (429, "rate_limited"));
    e.clock.advance(Duration::from_secs(60));
    assert_eq!(e.call("GET", "/v1/usernames/nobody", &t, "").await.0, 404);
}

#[tokio::test]
async fn discovery_matches_the_go_http_vector() {
    let e = env(Limits::default());
    let (_, t) = e.user().await;
    let (s, body) = e
        .call(
            "POST",
            "/v1/discovery",
            &t,
            r#"{"items":[{"b":7707,"p":"AsCwL9N+8dBkEHLYjaj8u3tZCktS7qzD3jujzDpIe3Cr"}]}"#,
        )
        .await;
    assert_eq!(
        (s, body.as_str()),
        (200, "{\"evaluated\":[\"fijcohIAI3vtHlFKXHFUQweDv47/b+lreAIPUiF0Ifc=\"],\"entries\":[]}\n")
    );
}

#[tokio::test]
async fn discovery_finds_registered_contacts_and_never_the_caller() {
    let e = env(Limits::default());
    let (me, t) = e.user().await;
    let mut ada = Ulid::default();
    for (i, number) in ["+15550000001", "+15550000003", "+15550000004"].into_iter().enumerate() {
        let (id, _) = e.user().await;
        if i == 0 {
            ada = id;
        }
        let (b, tag) = e.oprf.entry(number).unwrap();
        e.store.set_discovery(id, b, &tag).await.unwrap();
    }
    // The caller's own entry shares a bucket with a query but must never come back.
    let (b, tag) = e.oprf.entry("+15550000002").unwrap();
    e.store.set_discovery(me, b, &tag).await.unwrap();

    let items: Vec<Value> = ["+15550000002", "+15550000099", "+15550000001"]
        .iter()
        .map(|n| {
            let p = hash_to_curve(e.oprf.field(), n);
            json!({"b": aether_directory::oprf::bucket(n), "p": aether_core::b64::encode(&p)})
        })
        .collect();
    let (s, body) = e.call("POST", "/v1/discovery", &t, &json!({ "items": items }).to_string()).await;
    assert_eq!(s, 200, "{body}");
    assert!(!body.contains("5550000"));
    let v: Value = serde_json::from_str(&body).unwrap();
    assert_eq!(v["evaluated"].as_array().unwrap().len(), 3);
    let entries = v["entries"].as_array().unwrap();
    assert_eq!(entries.len(), 1);
    assert_eq!(entries[0]["u"], ada.to_string());
    assert_eq!(entries[0]["b"], 7707);
    let x = aether_core::b64::decode(v["evaluated"][2].as_str().unwrap()).unwrap();
    let tag = aether_directory::oprf::tag(&x.try_into().unwrap());
    assert_eq!(entries[0]["t"], aether_core::b64::encode(&tag));
}

#[tokio::test]
async fn discovery_validates_and_rate_limits() {
    let e = env(Limits { lookups_per_minute: 0, discovery_per_day: 600 });
    let (_, t) = e.user().await;
    let p = aether_core::b64::encode(&hash_to_curve(e.oprf.field(), "+15550000001"));
    let item = json!({"b": 1, "p": p});
    for bad in [
        json!({"items": []}).to_string(),
        json!({"items": [{"b": 70000, "p": p}]}).to_string(),
        json!({"items": [{"b": 1, "p": "AQID"}]}).to_string(),
        json!({"items": [{"b": 1, "p": "%%%"}]}).to_string(),
        json!({"items": [{"b": 1, "p": p, "x": 1}]}).to_string(),
        json!({"items": vec![item.clone(); 501]}).to_string(),
    ] {
        let (s, body) = e.call("POST", "/v1/discovery", &t, &bad).await;
        assert_eq!((s, code(&body).as_str()), (400, "invalid"), "{body}");
    }
    // Three of those were charged one unit each (validated after charging): 597 left.
    assert_eq!(
        e.call("POST", "/v1/discovery", &t, &json!({"items": vec![item.clone(); 500]}).to_string()).await.0,
        200
    );
    let (s, body) = e.call("POST", "/v1/discovery", &t, &json!({"items": vec![item.clone(); 200]}).to_string()).await;
    assert_eq!((s, code(&body).as_str()), (429, "rate_limited"));
    e.clock.advance(Duration::from_secs(25 * 3600));
    assert_eq!(e.call("POST", "/v1/discovery", &t, &json!({"items": vec![item; 200]}).to_string()).await.0, 200);
}
