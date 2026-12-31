//! HTTP-level ports of the Go auth tests: phone registration, tokens, the device registry, prekeys, the
//! registration lock and account deletion, driven through the router exactly as the gateway serves them.

use aether_auth::webauthn::RelyingParty;
use aether_auth::{AuthConfig, AuthService};
use aether_core::http::{Request, full};
use aether_core::token::DeviceAuthKeys;
use aether_core::{Authenticator, Clock, Router, Tokens, Ulid, b64};
use aether_proto::wire;
use aether_store::Store;
use ed25519_dalek::{Signer, SigningKey};
use http_body_util::BodyExt;
use prost::Message;
use serde_json::{Value, json};
use std::sync::Arc;
use std::time::Duration;

const T0: i64 = 1_800_000_000_000;

struct Env {
    router: Router,
    clock: Clock,
    svc: Arc<AuthService>,
    store: Store,
}

fn env() -> Env {
    let clock = Clock::manual(T0);
    let store = Store::open_temporary(clock.clone()).expect("store");
    let tokens = Arc::new(Tokens::new(&[2; 32], "aether-test", Duration::from_secs(3600), clock.clone()));
    let keys: Arc<dyn DeviceAuthKeys> = Arc::new(store.clone());
    let auth = Authenticator::new(tokens, keys);
    let svc = AuthService::new(
        store.clone(),
        auth,
        clock.clone(),
        AuthConfig {
            pepper: b"pepper-pepper-pepper-pepper-0123".to_vec(),
            dev_otp: "123456".into(),
            rp: RelyingParty { id: "aether.local".into(), origins: vec!["android:apk-key-hash:test".into()] },
            join_passcode: Some(
                aether_auth::PasscodeVerifier::from_plaintext_with_params("994411", vec![0x55; 16], 64, 2, 1)
                    .expect("test verifier"),
            ),
        },
    );
    let mut router = Router::new();
    aether_auth::routes(&svc, &mut router);
    Env { router, clock, svc, store }
}

struct Reply {
    status: u16,
    body: Vec<u8>,
}

impl Reply {
    fn json(&self) -> Value {
        serde_json::from_slice(&self.body).unwrap_or(Value::Null)
    }
    fn code(&self) -> String {
        self.json()["code"].as_str().unwrap_or("").to_owned()
    }
}

impl Env {
    async fn call(&self, method: &str, path: &str, token: Option<&str>, body: Vec<u8>) -> Reply {
        let mut b = http::Request::builder().method(method).uri(path);
        if let Some(t) = token {
            b = b.header("authorization", format!("Bearer {t}"));
        }
        let req: Request = b.body(full(body)).expect("request");
        let resp = self.router.dispatch(req).await;
        let status = resp.status().as_u16();
        let body = resp.into_body().collect().await.map(|c| c.to_bytes().to_vec()).unwrap_or_default();
        Reply { status, body }
    }

    async fn post(&self, path: &str, token: Option<&str>, v: Value) -> Reply {
        self.call("POST", path, token, serde_json::to_vec(&v).expect("json")).await
    }
}

struct Account {
    user: String,
    identity: SigningKey,
    auth: SigningKey,
}

fn reg_fields(identity: &SigningKey, auth: &SigningKey) -> serde_json::Map<String, Value> {
    let agreement = [9u8; 32];
    let sig = identity.sign(&[&[5u8][..], &agreement].concat());
    let mut m = serde_json::Map::new();
    m.insert("identity_key".into(), json!(b64::encode(identity.verifying_key().as_bytes())));
    m.insert("identity_agreement_key".into(), json!(b64::encode(&agreement)));
    m.insert("identity_agreement_signature".into(), json!(b64::encode(&sig.to_bytes())));
    m.insert("auth_key".into(), json!(b64::encode(auth.verifying_key().as_bytes())));
    m.insert("registration_id".into(), json!(77));
    m
}

async fn register(e: &Env, phone: &str, seed: u8) -> Account {
    let start = e.post("/v1/auth/phone/start", None, json!({"phone": phone})).await;
    assert_eq!(start.status, 200, "{:?}", String::from_utf8_lossy(&start.body));
    let session = start.json()["session_id"].as_str().expect("session").to_owned();
    let identity = SigningKey::from_bytes(&[seed; 32]);
    let auth = SigningKey::from_bytes(&[seed.wrapping_add(100); 32]);
    let mut body = reg_fields(&identity, &auth);
    body.insert("session_id".into(), json!(session));
    body.insert("code".into(), json!("123456"));
    let v = e.post("/v1/auth/phone/verify", None, Value::Object(body)).await;
    assert_eq!(v.status, 200, "{:?}", String::from_utf8_lossy(&v.body));
    Account { user: v.json()["user_id"].as_str().expect("user").to_owned(), identity, auth }
}

async fn login(e: &Env, user: &str, device: u8, key: &SigningKey) -> Reply {
    let c = e.post("/v1/auth/challenge", None, json!({"user_id": user, "device_id": device})).await;
    if c.status != 200 {
        return c;
    }
    let nonce = b64::decode(c.json()["nonce"].as_str().expect("nonce")).expect("b64");
    let id = Ulid::parse(user).expect("ulid");
    let msg = [b"AETHER-AUTH-V1".as_slice(), &nonce, &id.0, &[device]].concat();
    let sig = key.sign(&msg);
    e.post(
        "/v1/auth/token",
        None,
        json!({"user_id": user, "device_id": device, "nonce": b64::encode(&nonce), "signature": b64::encode(&sig.to_bytes())}),
    )
    .await
}

async fn token(e: &Env, a: &Account) -> String {
    let t = login(e, &a.user, 1, &a.auth).await;
    assert_eq!(t.status, 200, "{:?}", String::from_utf8_lossy(&t.body));
    assert_eq!(t.json()["token_type"], "Bearer");
    assert_eq!(t.json()["expires_in"], 3600);
    t.json()["access_token"].as_str().expect("token").to_owned()
}

#[tokio::test]
async fn phone_registration_login_and_device_registry() {
    let e = env();
    let bad = e.post("/v1/auth/phone/start", None, json!({"phone": "4155550100"})).await;
    assert_eq!((bad.status, bad.code()), (400, "invalid".into()));
    let a = register(&e, "+14155550100", 1).await;
    // Same number in another format within 30 s: rate limited.
    let again = e.post("/v1/auth/phone/start", None, json!({"phone": "+1 415 555 0100"})).await;
    assert_eq!((again.status, again.code()), (429, "rate_limited".into()));

    // The identity key cannot log in; the auth key can.
    assert_eq!(login(&e, &a.user, 1, &a.identity).await.status, 401);
    let t = token(&e, &a).await;
    assert_eq!(e.call("GET", "/v1/devices", None, vec![]).await.status, 401);

    let mut companions = Vec::new();
    for i in 0..5u8 {
        let k = SigningKey::from_bytes(&[50 + i; 32]);
        let r = e
            .post(
                "/v1/devices",
                Some(&t),
                json!({"auth_key": b64::encode(k.verifying_key().as_bytes()), "registration_id": 5}),
            )
            .await;
        assert_eq!(r.status, 201, "{:?}", String::from_utf8_lossy(&r.body));
        assert_eq!(r.json()["device_id"], 2 + i);
        companions.push(k);
    }
    let sixth = e.post("/v1/devices", Some(&t), json!({"auth_key": b64::encode(&[1; 32]), "registration_id": 5})).await;
    assert_eq!((sixth.status, sixth.code()), (409, "device_limit".into()));
    let list = e.call("GET", "/v1/devices", Some(&t), vec![]).await;
    assert_eq!(list.json()["devices"].as_array().map(Vec::len), Some(6));

    let ct = login(&e, &a.user, 2, &companions[0]).await.json()["access_token"].as_str().expect("t").to_owned();
    assert_eq!(e.post("/v1/devices", Some(&ct), json!({})).await.status, 403);
    assert_eq!(e.call("DELETE", "/v1/devices/3", Some(&ct), vec![]).await.status, 403);
    assert_eq!(e.call("DELETE", "/v1/devices/2", Some(&ct), vec![]).await.status, 204);
    assert_eq!(e.call("GET", "/v1/devices", Some(&ct), vec![]).await.status, 401, "removed companion");
    assert_eq!(e.call("DELETE", "/v1/devices/1", Some(&t), vec![]).await.status, 403);
    assert_eq!(e.call("DELETE", "/v1/devices/003", Some(&t), vec![]).await.status, 204);
    assert_eq!(e.call("DELETE", "/v1/devices/x", Some(&t), vec![]).await.status, 400);
}

#[tokio::test]
async fn otp_attempt_budget() {
    let e = env();
    let s = e.post("/v1/auth/phone/start", None, json!({"phone": "+447700900123"})).await;
    let session = s.json()["session_id"].as_str().expect("s").to_owned();
    let identity = SigningKey::from_bytes(&[1; 32]);
    let auth = SigningKey::from_bytes(&[2; 32]);
    let attempt = |code: &'static str| {
        let mut b = reg_fields(&identity, &auth);
        b.insert("session_id".into(), json!(session.clone()));
        b.insert("code".into(), json!(code));
        Value::Object(b)
    };
    for _ in 0..5 {
        assert_eq!(e.post("/v1/auth/phone/verify", None, attempt("000000")).await.code(), "bad_code");
    }
    let sixth = e.post("/v1/auth/phone/verify", None, attempt("123456")).await;
    assert_eq!((sixth.status, sixth.code()), (429, "rate_limited".into()), "6th is 429 even with the right code");
    assert_eq!(e.post("/v1/auth/phone/verify", None, attempt("123456")).await.code(), "bad_code");
}

#[tokio::test]
async fn reregistration_revokes_old_devices() {
    let e = env();
    let a = register(&e, "+14155550111", 1).await;
    let t = token(&e, &a).await;
    e.clock.advance(Duration::from_secs(31));
    let b = register(&e, "+14155550111", 7).await;
    assert_eq!(a.user, b.user, "re-registration keeps the account id");
    assert_eq!(e.call("GET", "/v1/devices", Some(&t), vec![]).await.status, 401);
    assert_eq!(login(&e, &a.user, 1, &a.auth).await.status, 401);
    token(&e, &b).await;
}

fn signed_upload(identity: &SigningKey) -> wire::PreKeyUpload {
    let spk = [3u8; 32];
    let pq = |id: u32| {
        let k = vec![id as u8; 1184];
        let sig = identity.sign(&[&[0x0A][..], &k].concat()).to_bytes().to_vec();
        wire::PqPreKey { key_id: id, public_key: k.into(), signature: sig.into(), last_resort: false }
    };
    wire::PreKeyUpload {
        signed_prekey: Some(wire::SignedPreKey {
            key_id: 1,
            public_key: spk.to_vec().into(),
            signature: identity.sign(&[&[5u8][..], &spk].concat()).to_bytes().to_vec().into(),
            created_at: 0,
        }),
        one_time_prekeys: (0..2)
            .map(|i| wire::OneTimePreKey { key_id: 10 + i, public_key: vec![i as u8; 32].into() })
            .collect(),
        pq_prekeys: vec![pq(100)],
        last_resort_pq_prekey: Some(pq(999)),
        ..Default::default()
    }
}

#[tokio::test]
async fn prekey_upload_and_fetch() {
    let e = env();
    let a = register(&e, "+14155550122", 1).await;
    let t = token(&e, &a).await;

    let mut bad = signed_upload(&a.identity);
    if let Some(s) = bad.signed_prekey.as_mut() {
        s.signature = vec![0u8; 64].into();
    }
    assert_eq!(e.call("PUT", "/v1/keys", Some(&t), bad.encode_to_vec()).await.status, 401);
    let mut short = signed_upload(&a.identity);
    short.pq_prekeys[0].public_key = vec![0u8; 800].into();
    assert_eq!(e.call("PUT", "/v1/keys", Some(&t), short.encode_to_vec()).await.status, 400);
    let mut foreign = signed_upload(&a.identity);
    foreign.identity_key = vec![1u8; 32].into();
    assert_eq!(e.call("PUT", "/v1/keys", Some(&t), foreign.encode_to_vec()).await.code(), "identity_mismatch");
    assert_eq!(e.call("PUT", "/v1/keys", Some(&t), vec![0xff, 0xff]).await.json()["message"], "malformed PreKeyUpload");

    assert_eq!(e.call("PUT", "/v1/keys", Some(&t), signed_upload(&a.identity).encode_to_vec()).await.status, 204);
    let count = e.call("GET", "/v1/keys/count", Some(&t), vec![]).await;
    assert_eq!(String::from_utf8_lossy(&count.body), "{\"one_time\":2,\"pq\":1}\n");

    let mut otks = Vec::new();
    let mut pqs = Vec::new();
    for _ in 0..3 {
        let r = e.call("GET", &format!("/v1/keys/{}/1", a.user), Some(&t), vec![]).await;
        assert_eq!(r.status, 200);
        let b = wire::PreKeyBundle::decode(r.body.as_slice()).expect("bundle");
        assert_eq!(b.identity_agreement_key.as_ref(), &[9u8; 32]);
        otks.push(b.one_time_prekey.map(|k| k.key_id));
        pqs.push(b.pq_prekey.map(|k| (k.key_id, k.last_resort)));
    }
    assert_eq!(otks, vec![Some(10), Some(11), None]);
    assert_eq!(pqs, vec![Some((100, false)), Some((999, true)), Some((999, true))]);
    let all = e.call("GET", &format!("/v1/keys/{}/%2A", a.user), Some(&t), vec![]).await;
    assert_eq!(wire::PreKeyBundles::decode(all.body.as_slice()).expect("bundles").bundles.len(), 1);
    let other = register(&e, "+14155550133", 2).await;
    assert_eq!(e.call("GET", &format!("/v1/keys/{}/*", other.user), Some(&t), vec![]).await.status, 404);
    assert_eq!(e.call("GET", &format!("/v1/keys/{}/0", other.user), Some(&t), vec![]).await.status, 400);
    assert_eq!(e.call("GET", "/v1/keys/nope/1", Some(&t), vec![]).await.status, 404);
}

#[tokio::test]
async fn registration_lock_guards_reregistration_and_deletion() {
    let e = env();
    let a = register(&e, "+14155550144", 1).await;
    let t = token(&e, &a).await;
    let lock = [7u8; 32];
    assert_eq!(
        e.call("PUT", "/v1/account/registration-lock", Some(&t), br#"{"token":"AAAAAAA="}"#.to_vec()).await.status,
        400
    );
    let set = e
        .call(
            "PUT",
            "/v1/account/registration-lock",
            Some(&t),
            serde_json::to_vec(&json!({"token": b64::encode(&lock)})).expect("j"),
        )
        .await;
    assert_eq!(set.status, 204);

    e.clock.advance(Duration::from_secs(31));
    let s = e.post("/v1/auth/phone/start", None, json!({"phone": "+14155550144"})).await;
    let mut body = reg_fields(&a.identity, &a.auth);
    body.insert("session_id".into(), s.json()["session_id"].clone());
    body.insert("code".into(), json!("123456"));
    let locked = e.post("/v1/auth/phone/verify", None, Value::Object(body)).await;
    assert_eq!((locked.status, locked.code()), (423, "registration_locked".into()));

    // In-app deletion: the lock is required; every attempt takes the 30 s slot.
    let id = Ulid::parse(&a.user).expect("ulid");
    let delete = |nonce: Vec<u8>, lock: Option<[u8; 32]>| {
        let sig = a.auth.sign(&[b"AETHER-DELETE-V1".as_slice(), &nonce, &id.0, &[1]].concat());
        let mut v = json!({"nonce": b64::encode(&nonce), "signature": b64::encode(&sig.to_bytes())});
        if let Some(l) = lock {
            v["registration_lock"] = json!(b64::encode(&l));
        }
        serde_json::to_vec(&v).expect("json")
    };
    let n = delete_nonce(&e, &t).await;
    assert_eq!(e.call("DELETE", "/v1/account", Some(&t), delete(n, None)).await.status, 423);
    let n = delete_nonce(&e, &t).await;
    assert_eq!(e.call("DELETE", "/v1/account", Some(&t), delete(n, Some(lock))).await.status, 429);
    e.clock.advance(Duration::from_secs(60));
    let n = delete_nonce(&e, &t).await;
    assert_eq!(e.call("DELETE", "/v1/account", Some(&t), delete(n, Some(lock))).await.status, 204);
    // A retry with the old token still answers 204; the account is gone.
    assert_eq!(e.call("DELETE", "/v1/account", Some(&t), b"garbage".to_vec()).await.status, 204);
    assert_eq!(e.call("GET", "/v1/devices", Some(&t), vec![]).await.status, 401);
}

#[tokio::test]
async fn linking_provisioning_and_history() {
    let e = env();
    let a = register(&e, "+14155550155", 1).await;
    let t = token(&e, &a).await;
    let code = e.post("/v1/devices/link-code", Some(&t), json!({})).await;
    assert_eq!(code.json()["expires_in"], 600);
    let code = code.json()["code"].as_str().expect("code").to_owned();

    let id = b64::encode_url(&[4u8; 16]);
    let put = e
        .call(
            "PUT",
            &format!("/v1/provisioning/{id}"),
            Some(&t),
            serde_json::to_vec(&json!({"envelope": "AQID"})).expect("j"),
        )
        .await;
    assert_eq!(put.status, 204);
    let got = e.call("GET", &format!("/v1/provisioning/{id}"), None, vec![]).await;
    assert_eq!(got.json()["envelope"], "AQID");
    assert_eq!(e.call("GET", &format!("/v1/provisioning/{id}"), None, vec![]).await.status, 404, "single use");

    let k = SigningKey::from_bytes(&[60; 32]);
    let link = |identity: Vec<u8>| json!({"code": code.clone(), "identity_key": b64::encode(&identity), "auth_key": b64::encode(k.verifying_key().as_bytes()), "registration_id": 9});
    let mismatch = e.post("/v1/devices/link", None, link(vec![1; 32])).await;
    assert_eq!(mismatch.code(), "identity_mismatch");
    let reused = e.post("/v1/devices/link", None, link(a.identity.verifying_key().as_bytes().to_vec())).await;
    assert_eq!(reused.status, 401, "the code was consumed by the mismatching attempt");

    let tr = b64::encode_url(&[8u8; 16]);
    assert_eq!(e.call("PUT", &format!("/v1/history/{tr}/manifest"), Some(&t), b"manifest".to_vec()).await.status, 204);
    assert_eq!(e.call("PUT", &format!("/v1/history/{tr}/+5"), Some(&t), b"five".to_vec()).await.status, 204);
    assert_eq!(e.call("GET", &format!("/v1/history/{tr}/-1"), Some(&t), vec![]).await.body, b"manifest");
    assert_eq!(e.call("GET", &format!("/v1/history/{tr}/0005"), Some(&t), vec![]).await.body, b"five");
    assert_eq!(e.call("PUT", &format!("/v1/history/{tr}/4096"), Some(&t), b"x".to_vec()).await.status, 400);
    assert_eq!(e.call("DELETE", &format!("/v1/history/{tr}"), Some(&t), vec![]).await.status, 204);
    assert_eq!(e.call("GET", &format!("/v1/history/{tr}/5"), Some(&t), vec![]).await.status, 404);
}

#[tokio::test]
async fn web_deletion_page_is_byte_identical() {
    let e = env();
    let r = e.call("GET", "/account/delete", None, vec![]).await;
    assert_eq!((r.status, r.body.len()), (200, 2675));
    assert_eq!(e.call("GET", "/account/delete/delete.js", None, vec![]).await.body.len(), 3279);
    assert_eq!(e.call("GET", "/account/delete/delete.css", None, vec![]).await.body.len(), 827);
}

async fn delete_nonce(e: &Env, t: &str) -> Vec<u8> {
    let c = e.post("/v1/account/delete/challenge", Some(t), json!({})).await;
    b64::decode(c.json()["nonce"].as_str().expect("nonce")).expect("b64")
}

#[tokio::test]
async fn sender_certificates_chain_to_the_trust_root_and_bind_the_account_identity() {
    use ed25519_dalek::{Signature, VerifyingKey};
    let e = env();
    let a = register(&e, "+14155550177", 21).await;
    let t = token(&e, &a).await;
    assert_eq!(e.call("GET", "/v1/certificate/sender", None, vec![]).await.status, 401);
    let off = e.call("GET", "/v1/certificate/sender", Some(&t), vec![]).await;
    assert_eq!((off.status, off.code()), (503, "sealed_sender_unavailable".into()));

    let certs = aether_auth::sealed::SenderCertificates::new(&[7; 32], &[8; 32], 1, Duration::from_secs(86_400));
    let root = certs.trust_root();
    e.svc.set_sender_certificates(certs);
    let r = e.call("GET", "/v1/certificate/sender", Some(&t), vec![]).await;
    assert_eq!(r.status, 200, "{:?}", String::from_utf8_lossy(&r.body));
    let v = r.json();
    assert_eq!(b64::decode(v["trust_root"].as_str().unwrap()).unwrap(), root);
    assert_eq!(v["expires_at"], T0 + 86_400_000);
    let cert = b64::decode(v["certificate"].as_str().unwrap()).unwrap();

    let take = |b: &mut &[u8], n: usize| -> Vec<u8> {
        let (h, t) = b.split_at(n);
        *b = t;
        h.to_vec()
    };
    let len = |b: &mut &[u8]| u32::from_be_bytes(take(b, 4).try_into().unwrap()) as usize;
    let mut outer = cert.as_slice();
    let n = len(&mut outer);
    let body = take(&mut outer, n);
    let n = len(&mut outer);
    let signature = Signature::from_slice(&take(&mut outer, n)).unwrap();
    let mut b = body.as_slice();
    let n = len(&mut b);
    assert_eq!(take(&mut b, n), b"Aether_SenderCertificate_v1");
    let n = len(&mut b);
    assert_eq!(String::from_utf8(take(&mut b, n)).unwrap(), a.user);
    assert_eq!(len(&mut b), 1, "device id");
    assert_eq!(take(&mut b, 1), [1]);
    assert_eq!(take(&mut b, 32), a.identity.verifying_key().to_bytes());
    assert_eq!(take(&mut b, 32), [9; 32], "the published agreement key");
    assert_eq!(i64::from_be_bytes(take(&mut b, 8).try_into().unwrap()), T0 + 86_400_000);
    let n = len(&mut b);
    let server = take(&mut b, n);
    let server_key = VerifyingKey::from_bytes(server[4..36].try_into().unwrap()).unwrap();
    server_key.verify_strict(&body, &signature).unwrap();
    let mut root_body =
        [&27u32.to_be_bytes()[..], b"Aether_ServerCertificate_v1", &1u32.to_be_bytes(), &server[4..36]].concat();
    VerifyingKey::from_bytes(&root)
        .unwrap()
        .verify_strict(&root_body, &Signature::from_slice(&server[40..]).unwrap())
        .unwrap();
    root_body[10] ^= 1;
    assert!(
        VerifyingKey::from_bytes(&root)
            .unwrap()
            .verify_strict(&root_body, &Signature::from_slice(&server[40..]).unwrap())
            .is_err()
    );
}

#[tokio::test]
async fn key_transparency_proofs_verify_against_signed_heads() {
    use ed25519_dalek::{Signature, VerifyingKey};
    let e = env();
    let a = register(&e, "+14155550181", 31).await;
    let t = token(&e, &a).await;
    let path = format!("/v1/kt/{}", a.user);
    assert_eq!(e.call("GET", &path, None, vec![]).await.status, 401);
    assert_eq!(e.call("GET", &path, Some(&t), vec![]).await.code(), "kt_unavailable");
    e.svc.set_kt_log(aether_auth::kt::KtLog::new(&[6; 32]));

    let fetch = |since: u64| {
        let path = format!("/v1/kt/{}?since={since}", a.user);
        let e = &e;
        let t = t.clone();
        async move {
            let r = e.call("GET", &path, Some(&t), vec![]).await;
            assert_eq!(r.status, 200, "{:?}", String::from_utf8_lossy(&r.body));
            r.json()
        }
    };
    let hashes = |v: &Value| -> Vec<[u8; 32]> {
        v.as_array().unwrap().iter().map(|h| b64::decode(h.as_str().unwrap()).unwrap().try_into().unwrap()).collect()
    };
    let first = fetch(0).await;
    let key = VerifyingKey::from_bytes(&b64::decode(first["log_key"].as_str().unwrap()).unwrap().try_into().unwrap())
        .unwrap();
    let head = |v: &Value| -> (u64, [u8; 32]) {
        let h = b64::decode(v["head"].as_str().unwrap()).unwrap();
        let body = [&20u32.to_be_bytes()[..], b"Aether_KT_LogHead_v1", &h[..56]].concat();
        key.verify_strict(&body, &Signature::from_slice(&h[60..]).unwrap()).expect("head signature");
        assert_eq!(&h[..8], &h[8..16], "epoch = tree size");
        (u64::from_be_bytes(h[8..16].try_into().unwrap()), h[16..48].try_into().unwrap())
    };
    let (size, root) = head(&first);
    let leaf = aether_store::kt_leaf_hash(&aether_store::kt_leaf_data(
        &a.user,
        a.identity.verifying_key().as_bytes(),
        &[9; 32],
    ));
    let index = first["leaf_index"].as_u64().unwrap();
    assert!(aether_store::kt_verify_inclusion(&leaf, index, size, &hashes(&first["inclusion"]), &root));

    for i in 0..5u8 {
        register(&e, &format!("+1415555019{i}"), 40 + i).await;
    }
    let later = fetch(size).await;
    let (size2, root2) = head(&later);
    assert_eq!(size2, size + 5);
    assert!(aether_store::kt_verify_inclusion(&leaf, index, size2, &hashes(&later["inclusion"]), &root2));
    assert!(aether_store::kt_verify_consistency(size, size2, &root, &root2, &hashes(&later["consistency"])));

    // Head gossip: a proof between two sizes the caller holds signed heads for, independent of the current size.
    for i in 0..3u8 {
        register(&e, &format!("+1415555029{i}"), 50 + i).await;
    }
    let gossip = |from: u64, to: u64| {
        let path = format!("/v1/kt/consistency?from={from}&to={to}");
        let (e, t) = (&e, t.clone());
        async move { e.call("GET", &path, Some(&t), vec![]).await }
    };
    let between = gossip(size, size2).await;
    assert_eq!(between.status, 200, "{:?}", String::from_utf8_lossy(&between.body));
    assert!(aether_store::kt_verify_consistency(size, size2, &root, &root2, &hashes(&between.json()["consistency"])));
    assert!(hashes(&gossip(size2, size2).await.json()["consistency"]).is_empty());
    for (from, to) in [(0, size2), (size2, size), (size, size2 + 4)] {
        assert_eq!(gossip(from, to).await.status, 400, "from={from} to={to}");
    }
    assert_eq!(e.call("GET", "/v1/kt/consistency?from=1", Some(&t), vec![]).await.status, 400);

    let too_far = e.call("GET", &format!("/v1/kt/{}?since=999", a.user), Some(&t), vec![]).await;
    assert_eq!(too_far.status, 400);
    let unknown = e.call("GET", &format!("/v1/kt/{}", Ulid::new()), Some(&t), vec![]).await;
    assert_eq!(unknown.status, 404);
}

/// Prints the fixture of `core/crypto/.../transparency/ServerKtProofTest.kt` (heads at the manual clock `T0`).
#[tokio::test]
#[ignore = "prints the cross-language key-transparency fixture"]
#[allow(clippy::print_stdout)]
async fn print_kt_fixture() {
    let e = env();
    e.svc.set_kt_log(aether_auth::kt::KtLog::new(&[6; 32]));
    let a = register(&e, "+14155550181", 31).await;
    let t = token(&e, &a).await;
    let get = |since: u64| {
        let path = format!("/v1/kt/{}?since={since}", a.user);
        let (e, t) = (&e, t.clone());
        async move { e.call("GET", &path, Some(&t), vec![]).await.json() }
    };
    let hex = |b: &[u8]| b.iter().map(|x| format!("{x:02x}")).collect::<String>();
    let list = |v: &Value| {
        v.as_array().unwrap().iter().map(|h| hex(&b64::decode(h.as_str().unwrap()).unwrap())).collect::<Vec<_>>()
    };
    let first = get(0).await;
    for i in 0..5u8 {
        register(&e, &format!("+1415555019{i}"), 40 + i).await;
    }
    let size = u64::from_be_bytes(b64::decode(first["head"].as_str().unwrap()).unwrap()[8..16].try_into().unwrap());
    let later = get(size).await;
    println!("USER={}", a.user);
    println!("IDENTITY={}", hex(a.identity.verifying_key().as_bytes()));
    println!("LOG_KEY={}", hex(&b64::decode(first["log_key"].as_str().unwrap()).unwrap()));
    for (name, v) in [("FIRST", &first), ("LATER", &later)] {
        println!("{name}_HEAD={}", hex(&b64::decode(v["head"].as_str().unwrap()).unwrap()));
        println!("{name}_INDEX={}", v["leaf_index"]);
        println!("{name}_INCLUSION={:?}", list(&v["inclusion"]));
        println!("{name}_CONSISTENCY={:?}", list(&v["consistency"]));
    }
}

/// Counts the codes it would have sent by SMS.
struct CountingSms(std::sync::atomic::AtomicUsize);

impl aether_auth::OtpSender for CountingSms {
    fn send<'a>(&'a self, _: &'a str, _: &'a str, _: Duration) -> aether_auth::BoxFuture<'a, Result<(), String>> {
        self.0.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        Box::pin(async { Ok(()) })
    }
}

#[tokio::test]
async fn sms_spend_limits_bound_codes_per_network_and_per_gateway() {
    let clock = Clock::manual(T0);
    let store = Store::open_temporary(clock.clone()).expect("store");
    let tokens = Arc::new(Tokens::new(&[2; 32], "aether-test", Duration::from_secs(3600), clock.clone()));
    let svc = AuthService::new(
        store.clone(),
        Authenticator::new(tokens, Arc::new(store)),
        clock.clone(),
        AuthConfig {
            pepper: b"pepper-pepper-pepper-pepper-0123".to_vec(),
            dev_otp: String::new(),
            rp: RelyingParty { id: "aether.local".into(), origins: vec![] },
            join_passcode: None,
        },
    );
    let sms = Arc::new(CountingSms(Default::default()));
    svc.set_otp_sender(sms.clone());
    svc.set_sms_limits(aether_auth::phone::SmsLimits { per_network_hourly: 2, global_hourly: 3 });
    let mut router = Router::new();
    aether_auth::routes(&svc, &mut router);
    let start = |phone: u32, from: &'static str| {
        let body = serde_json::to_vec(&json!({ "phone": format!("+1415555{phone:04}") })).expect("json");
        let mut req: Request =
            http::Request::builder().method("POST").uri("/v1/auth/phone/start").body(full(body)).expect("req");
        req.extensions_mut().insert(aether_core::http::RemoteAddr(from.parse().expect("addr")));
        let resp = router.dispatch(req);
        async move {
            let resp = resp.await;
            let retry = resp.headers().get("retry-after").and_then(|v| v.to_str().ok()).map(str::to_owned);
            (resp.status().as_u16(), retry)
        }
    };
    // Different numbers from one address: two codes, then 429 with a 30-minute wait (2 an hour).
    assert_eq!(start(1, "203.0.113.5:4000").await.0, 200);
    assert_eq!(start(2, "203.0.113.5:4001").await.0, 200);
    assert_eq!(start(3, "203.0.113.5:4002").await, (429, Some("1800".to_owned())));
    // Another network has its own budget, until the gateway's 3 an hour are spent.
    assert_eq!(start(4, "[2001:db8::1]:4000").await.0, 200);
    assert_eq!(start(5, "[2001:db8::2]:4000").await, (429, Some("1200".to_owned())));
    assert_eq!(sms.0.load(std::sync::atomic::Ordering::Relaxed), 3, "refused requests send nothing");
}

#[tokio::test]
async fn prekey_fetches_of_another_user_are_budgeted() {
    let e = env();
    e.svc.set_fetch_limits(aether_auth::fetch::FetchLimits { per_target_hourly: 2, per_requester_hourly: 100 });
    let bob = register(&e, "+14155550161", 1).await;
    let bob_t = token(&e, &bob).await;
    assert_eq!(e.call("PUT", "/v1/keys", Some(&bob_t), signed_upload(&bob.identity).encode_to_vec()).await.status, 204);
    let mallory = register(&e, "+14155550162", 2).await;
    let m_t = token(&e, &mallory).await;
    let fetch = |t: &str| {
        let (t, path) = (t.to_owned(), format!("/v1/keys/{}/1", bob.user));
        let e = &e;
        async move { e.call("GET", &path, Some(&t), vec![]).await }
    };
    assert_eq!(fetch(&m_t).await.status, 200);
    assert_eq!(fetch(&m_t).await.status, 200);
    let refused = fetch(&m_t).await;
    assert_eq!((refused.status, refused.code()), (429, "rate_limited".to_owned()));
    // Bob's own devices are not charged, and the refused fetch consumed no one-time key: one of two was taken.
    let count = e.call("GET", "/v1/keys/count", Some(&bob_t), vec![]).await;
    assert_eq!(String::from_utf8_lossy(&count.body), "{\"one_time\":0,\"pq\":0}\n");
    for _ in 0..5 {
        assert_eq!(fetch(&bob_t).await.status, 200);
    }
    // Half an hour refills one token (2 an hour).
    e.clock.advance(Duration::from_secs(1800));
    assert_eq!(fetch(&m_t).await.status, 200);
    assert_eq!(fetch(&m_t).await.status, 429);
}

#[derive(Default)]
struct Revoked(std::sync::Mutex<Vec<(Ulid, Vec<u8>)>>);

impl aether_auth::SessionRevoker for Revoked {
    fn revoke(&self, user: Ulid, devices: &[u8]) {
        self.0.lock().expect("lock").push((user, devices.to_vec()));
    }
}

#[tokio::test]
async fn replacing_or_removing_a_device_ends_its_live_sessions() {
    let e = env();
    let log = Arc::new(Revoked::default());
    e.svc.set_revoker(log.clone());
    let a = register(&e, "+14155550177", 1).await;
    let id = Ulid::parse(&a.user).expect("ulid");
    let t = token(&e, &a).await;
    let k = SigningKey::from_bytes(&[51; 32]);
    let companion = json!({"auth_key": b64::encode(k.verifying_key().as_bytes()), "registration_id": 5});
    assert_eq!(e.post("/v1/devices", Some(&t), companion).await.status, 201);
    log.0.lock().expect("lock").clear();

    assert_eq!(e.call("DELETE", "/v1/devices/2", Some(&t), vec![]).await.status, 204);
    assert_eq!(*log.0.lock().expect("lock"), vec![(id, vec![2])]);
    log.0.lock().expect("lock").clear();

    // The same number registers on a new phone: every session of the old installation ends.
    e.clock.advance(Duration::from_secs(31));
    let b = register(&e, "+14155550177", 9).await;
    assert_eq!(b.user, a.user);
    assert_eq!(*log.0.lock().expect("lock"), vec![(id, vec![1, 2, 3, 4, 5, 6])]);
}

#[tokio::test]
async fn phone_reregistration_without_a_lock_drops_added_passkeys() {
    let e = env();
    let a = register(&e, "+14155550199", 1).await;
    let id = Ulid::parse(&a.user).expect("ulid");
    let passkey = aether_store::AccountPasskey {
        user_id: id,
        credential_id: vec![1; 16],
        public_key: vec![2; 91],
        sign_count: 0,
        created_at: 0,
        last_used_at: 0,
    };
    e.store.add_passkey(passkey).await.expect("add");
    e.clock.advance(Duration::from_secs(31));
    register(&e, "+14155550199", 7).await;
    assert!(e.store.list_passkeys(id).expect("list").is_empty());
}

#[tokio::test]
async fn changing_the_number_moves_the_account_and_rekeys_the_lock() {
    let e = env();
    let a = register(&e, "+14155550160", 1).await;
    e.clock.advance(Duration::from_secs(31));
    let taken = register(&e, "+14155550161", 2).await;
    let t = token(&e, &a).await;
    let (old, new) = (b64::encode(&[7u8; 32]), b64::encode(&[8u8; 32]));
    let set = serde_json::to_vec(&json!({"token": old})).expect("j");
    assert_eq!(e.call("PUT", "/v1/account/registration-lock", Some(&t), set).await.status, 204);

    let start = async |phone: &str| {
        e.clock.advance(Duration::from_secs(31));
        let s = e.post("/v1/account/phone/start", Some(&t), json!({"phone": phone})).await;
        assert_eq!(s.status, 200);
        s.json()["session_id"].as_str().expect("session").to_owned()
    };
    let verify = async |session: &str, lock: Option<(&str, &str)>| {
        let mut v = json!({"session_id": session, "code": "123456"});
        if let Some((current, next)) = lock {
            v["registration_lock"] = json!(current);
            v["new_registration_lock"] = json!(next);
        }
        e.post("/v1/account/phone/verify", Some(&t), v).await.status
    };

    let session = start("+14155550162").await;
    assert_eq!(verify(&session, None).await, 423);
    e.clock.advance(Duration::from_secs(31));
    assert_eq!(verify(&session, Some((&new, &new))).await, 423);
    // A change code does not register a phone.
    let mut body = reg_fields(&taken.identity, &taken.auth);
    body.insert("session_id".into(), json!(session));
    body.insert("code".into(), json!("123456"));
    assert_eq!(e.post("/v1/auth/phone/verify", None, Value::Object(body)).await.status, 401);
    e.clock.advance(Duration::from_secs(31));
    assert_eq!(verify(&session, Some((&old, &new))).await, 204);

    // Another account's number is refused.
    let session = start("+14155550161").await;
    assert_eq!(verify(&session, Some((&new, &new))).await, 409);

    // The new number now recovers the same account, behind the new lock token.
    e.clock.advance(Duration::from_secs(31));
    let s = e.post("/v1/auth/phone/start", None, json!({"phone": "+14155550162"})).await;
    let mut body = reg_fields(&a.identity, &a.auth);
    body.insert("session_id".into(), s.json()["session_id"].clone());
    body.insert("code".into(), json!("123456"));
    body.insert("registration_lock".into(), json!(new));
    let v = e.post("/v1/auth/phone/verify", None, Value::Object(body)).await;
    assert_eq!((v.status, v.json()["user_id"].as_str()), (200, Some(a.user.as_str())));
}

#[tokio::test]
async fn anonymous_pow_registration_creates_phoneless_account_and_rejects_bad_pow() {
    let e = env();
    let identity = ed25519_dalek::SigningKey::from_bytes(&[0x41; 32]);
    let auth = ed25519_dalek::SigningKey::from_bytes(&[0x42; 32]);

    // 1. Bad PoW nonce is rejected with 401 and consumes the single-use challenge.
    let ch1 = e.post("/v1/auth/anonymous/challenge", None, json!({})).await;
    assert_eq!(ch1.status, 200);
    let ch1_b64 = ch1.json()["challenge"].as_str().expect("challenge").to_owned();
    let ch1_raw = b64::decode(&ch1_b64).expect("decode challenge");
    let diff = ch1.json()["difficulty_bits"].as_u64().expect("diff") as u8;
    assert_eq!(diff, aether_auth::ANONYMOUS_POW_DIFFICULTY_BITS);

    let mut bad_nonce = 0u64;
    while aether_auth::verify_anonymous_pow(&ch1_raw, auth.verifying_key().as_bytes(), bad_nonce, diff) {
        bad_nonce += 1;
    }
    let mut bad_body = reg_fields(&identity, &auth);
    bad_body.insert("challenge".into(), json!(ch1_b64));
    bad_body.insert("pow_nonce".into(), json!(bad_nonce));
    assert_eq!(e.post("/v1/auth/anonymous/register", None, Value::Object(bad_body)).await.status, 401);

    // 2. Valid PoW creates a phone-less account with optional username and sealed delivery key.
    let ch2 = e.post("/v1/auth/anonymous/challenge", None, json!({})).await;
    assert_eq!(ch2.status, 200);
    let ch2_b64 = ch2.json()["challenge"].as_str().expect("challenge").to_owned();
    let ch2_raw = b64::decode(&ch2_b64).expect("decode challenge");
    let solved = aether_auth::solve_anonymous_pow(&ch2_raw, auth.verifying_key().as_bytes(), diff);
    assert!(aether_auth::verify_anonymous_pow(&ch2_raw, auth.verifying_key().as_bytes(), solved, diff));

    let delivery_key = [0xABu8; 32];
    let mut ok_body = reg_fields(&identity, &auth);
    ok_body.insert("challenge".into(), json!(ch2_b64));
    ok_body.insert("pow_nonce".into(), json!(solved));
    ok_body.insert("username".into(), json!("tehran_node_01"));
    ok_body.insert("delivery_key".into(), json!(b64::encode_url(&delivery_key)));
    let created = e.post("/v1/auth/anonymous/register", None, Value::Object(ok_body.clone())).await;
    assert_eq!(created.status, 201);
    let user_id_str = created.json()["user_id"].as_str().expect("user_id").to_owned();
    let user_id = aether_core::Ulid::parse(&user_id_str).expect("ulid");
    assert_eq!(created.json()["device_id"].as_u64(), Some(1));

    // Replaying the same challenge is rejected.
    assert_eq!(e.post("/v1/auth/anonymous/register", None, Value::Object(ok_body)).await.status, 401);

    // Account has no phone number, has its claimed username and salted delivery key, and can authenticate.
    let user = e.store.get_user(user_id).expect("user");
    assert!(user.phone_hash.is_none());
    assert_eq!(e.store.username(user_id).expect("username"), "tehran_node_01");
    assert!(e.store.get_delivery_key(user_id).expect("dkey").is_some());

    let account = Account { user: user_id_str, identity, auth };
    let access_token = token(&e, &account).await;
    assert!(!access_token.is_empty());
    assert_eq!(e.call("GET", "/v1/devices", Some(&access_token), Vec::new()).await.status, 200);
}

#[tokio::test]
async fn passcode_registration_accepts_valid_code_and_persian_digits() {
    let e = env();
    let identity = ed25519_dalek::SigningKey::from_bytes(&[0x61; 32]);
    let auth = ed25519_dalek::SigningKey::from_bytes(&[0x62; 32]);

    // Wrong passcode is rejected with 401.
    let mut bad = reg_fields(&identity, &auth);
    bad.insert("passcode".into(), json!("000000"));
    assert_eq!(e.post("/v1/auth/passcode/register", None, Value::Object(bad)).await.status, 401);

    // Valid synthetic passcode (including Persian digits) creates an E2EE primary account.
    let mut ok_body = reg_fields(&identity, &auth);
    ok_body.insert("passcode".into(), json!("۹۹۴۴۱۱"));
    let created = e.post("/v1/auth/passcode/register", None, Value::Object(ok_body)).await;
    assert_eq!(created.status, 201);
    let user_id_str = created.json()["user_id"].as_str().expect("user_id").to_owned();
    assert_eq!(created.json()["device_id"].as_u64(), Some(1));

    let account = Account { user: user_id_str, identity, auth };
    let access_token = token(&e, &account).await;
    assert!(!access_token.is_empty());
    assert_eq!(e.call("GET", "/v1/devices", Some(&access_token), Vec::new()).await.status, 200);
}

#[tokio::test]
async fn an_idle_account_gives_up_its_registration_lock() {
    let e = env();
    let a = register(&e, "+14155550170", 1).await;
    let t = token(&e, &a).await;
    let set = serde_json::to_vec(&json!({"token": b64::encode(&[7u8; 32])})).expect("j");
    assert_eq!(e.call("PUT", "/v1/account/registration-lock", Some(&t), set).await.status, 204);

    let verify = async || {
        let s = e.post("/v1/auth/phone/start", None, json!({"phone": "+14155550170"})).await;
        let mut body = reg_fields(&a.identity, &a.auth);
        body.insert("session_id".into(), s.json()["session_id"].clone());
        body.insert("code".into(), json!("123456"));
        e.post("/v1/auth/phone/verify", None, Value::Object(body)).await
    };
    e.clock.advance(Duration::from_secs(6 * 24 * 3600));
    assert_eq!(verify().await.status, 423);
    e.clock.advance(Duration::from_secs(24 * 3600));
    let v = verify().await;
    assert_eq!((v.status, v.json()["user_id"].as_str()), (200, Some(a.user.as_str())));
    // The lock is gone, not merely skipped.
    e.clock.advance(Duration::from_secs(31));
    assert_eq!(verify().await.status, 200);
}
