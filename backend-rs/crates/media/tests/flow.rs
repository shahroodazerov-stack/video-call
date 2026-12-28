//! HTTP-level ports of Go's `media_test.go` and `backup_test.go`, driven through the router.

#![allow(clippy::unwrap_used)]

use aether_core::http::{Request, full};
use aether_core::token::key_fingerprint;
use aether_core::{Authenticator, Clock, Principal, Router, Tokens, Ulid};
use aether_media::blobs::Blobs;
use aether_media::{BackupPurger, MediaConfig, MediaPurger, MediaService};
use aether_store::{Device, Registration, Store, User};
use http_body_util::BodyExt;
use sha2::{Digest, Sha256};
use std::sync::Arc;
use std::time::Duration;

const T0: i64 = 1_800_000_000_000;

struct Env {
    router: Router,
    clock: Clock,
    tokens: Arc<Tokens>,
    store: Store,
    svc: Arc<MediaService>,
    dir: tempfile::TempDir,
}

struct Reply {
    status: u16,
    headers: http::HeaderMap,
    body: Vec<u8>,
}

impl Reply {
    fn h(&self, name: &str) -> &str {
        self.headers.get(name).and_then(|v| v.to_str().ok()).unwrap_or("")
    }
    fn code(&self) -> String {
        serde_json::from_slice::<serde_json::Value>(&self.body)
            .map(|v| v["code"].as_str().unwrap_or("").to_owned())
            .unwrap_or_default()
    }
}

fn env() -> Env {
    let clock = Clock::manual(T0);
    let store = Store::open_temporary(clock.clone()).expect("store");
    let tokens = Arc::new(Tokens::new(&[2; 32], "t", Duration::from_secs(365 * 86_400), clock.clone()));
    let authn = Authenticator::new(tokens.clone(), Arc::new(store.clone()));
    let dir = tempfile::tempdir().expect("dir");
    let blobs = Arc::new(Blobs::open(dir.path(), false).expect("blobs"));
    let svc = MediaService::new(
        store.clone(),
        blobs,
        authn,
        clock.clone(),
        MediaConfig {
            public_url: "https://chat.example".into(),
            url_key: vec![7; 32],
            url_ttl: Duration::from_secs(900),
        },
    );
    let mut router = Router::new();
    aether_media::routes(&svc, &mut router);
    Env { router, clock, tokens, store, svc, dir }
}

impl Env {
    async fn user(&self, phone: u8) -> (Ulid, String) {
        let id = Ulid::new();
        let auth_key = vec![phone; 32];
        self.store
            .register(Registration {
                user: User { id, phone_hash: Some(vec![phone; 32]), ..User::default() },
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
            .expect("register");
        (id, self.tokens.issue(Principal { user_id: id, device_id: 1 }, &key_fingerprint(&auth_key)))
    }

    async fn call(
        &self,
        method: &str,
        path: &str,
        token: Option<&str>,
        headers: &[(&str, &str)],
        body: Vec<u8>,
    ) -> Reply {
        let mut b = http::Request::builder().method(method).uri(path);
        if let Some(t) = token {
            b = b.header("authorization", format!("Bearer {t}"));
        }
        for (k, v) in headers {
            b = b.header(*k, *v);
        }
        let req: Request = b.body(full(body)).expect("request");
        let resp = self.router.dispatch(req).await;
        let status = resp.status().as_u16();
        let headers = resp.headers().clone();
        let body = match resp.into_body().collect().await {
            Ok(c) => c.to_bytes().to_vec(),
            Err(_) => b"<aborted>".to_vec(),
        };
        Reply { status, headers, body }
    }

    fn blob_count(&self) -> usize {
        fn walk(p: &std::path::Path) -> usize {
            std::fs::read_dir(p)
                .map_or(0, |rd| rd.flatten().map(|e| if e.path().is_dir() { walk(&e.path()) } else { 1 }).sum())
        }
        walk(&self.dir.path().join("media"))
    }

    async fn create(&self, t: &str, len: usize) -> String {
        let n = len.to_string();
        let r = self
            .call("POST", "/v1/media/uploads", Some(t), &[("tus-resumable", "1.0.0"), ("upload-length", &n)], vec![])
            .await;
        assert_eq!(r.status, 201, "{}", String::from_utf8_lossy(&r.body));
        let loc = r.h("location").to_owned();
        assert!(loc.starts_with("https://chat.example/v1/media/uploads/"));
        loc.rsplit('/').next().unwrap().to_owned()
    }

    async fn patch(&self, t: &str, id: &str, offset: usize, chunk: &[u8]) -> Reply {
        let sum = format!("sha256 {}", aether_core::b64::encode(&Sha256::digest(chunk)));
        let off = offset.to_string();
        let h = [
            ("tus-resumable", "1.0.0"),
            ("content-type", "application/offset+octet-stream"),
            ("upload-offset", off.as_str()),
            ("upload-checksum", sum.as_str()),
        ];
        self.call("PATCH", &format!("/v1/media/uploads/{id}"), Some(t), &h, chunk.to_vec()).await
    }

    async fn upload(&self, t: &str, data: &[u8]) -> String {
        let id = self.create(t, data.len()).await;
        for (i, c) in data.chunks(65_536).enumerate() {
            let r = self.patch(t, &id, i * 65_536, c).await;
            assert_eq!(r.status, 204, "{}", String::from_utf8_lossy(&r.body));
        }
        id
    }
}

fn object(len: usize) -> Vec<u8> {
    (0..len).map(|i| (i % 251) as u8).collect()
}

#[tokio::test]
async fn tus_discovery() {
    let e = env();
    let r = e.call("OPTIONS", "/v1/media/uploads", None, &[], vec![]).await;
    assert_eq!(r.status, 204);
    assert_eq!(r.h("tus-version"), "1.0.0");
    assert_eq!(r.h("tus-extension"), "creation,checksum,termination,expiration");
    assert_eq!(r.h("tus-checksum-algorithm"), "sha256");
    assert_eq!(r.h("aether-chunk-size"), "65536");
    assert_eq!(r.h("tus-max-size"), "2147483648");
}

#[tokio::test]
async fn small_download_negotiates_only_on_complete_authenticated_objects() {
    let e = env();
    let (_, alice) = e.user(1).await;
    let (_, bob) = e.user(2).await;
    let opt = &[("aether-object", "inline-v1")];
    for size in [1024, 1025] {
        let data = object(size);
        let id = e.create(&alice, size).await;
        let path = format!("/v1/media/{id}/url");
        assert_eq!(e.call("POST", &path, None, opt, vec![]).await.status, 401);
        assert_eq!(e.call("POST", &path, Some(&bob), opt, vec![]).await.status, 409);
        assert_eq!(e.patch(&alice, &id, 0, &data).await.status, 204);
        let legacy = e.call("POST", &path, Some(&bob), &[], vec![]).await;
        assert_eq!(legacy.status, 200);
        assert_eq!(legacy.h("aether-object"), "");
        let reply = e.call("POST", &path, Some(&bob), opt, vec![]).await;
        assert_eq!(reply.status, 200);
        if size == 1024 {
            assert_eq!(reply.h("aether-object"), "inline-v1");
            assert_eq!(reply.h("content-type"), "application/octet-stream");
            assert_eq!(reply.body, data);
        } else {
            assert_eq!(reply.body, legacy.body);
        }
    }
}

#[tokio::test]
async fn resumable_upload_and_ranged_download() {
    let e = env();
    let (_, alice) = e.user(1).await;
    let (_, bob) = e.user(2).await;
    let data = object(3 * 65_536 + 1234);
    let id = e.create(&alice, data.len()).await;
    let r = e.patch(&alice, &id, 0, &data[..65_536]).await;
    assert_eq!((r.status, r.h("upload-offset")), (204, "65536"));
    assert_eq!(r.h("upload-expires"), "Sun, 14 Feb 2027 08:00:00 GMT");
    let r =
        e.call("HEAD", &format!("/v1/media/uploads/{id}"), Some(&alice), &[("tus-resumable", "1.0.0")], vec![]).await;
    assert_eq!((r.status, r.h("upload-offset"), r.h("upload-length")), (200, "65536", "197842"));
    let r = e.call("POST", &format!("/v1/media/{id}/url"), Some(&bob), &[], vec![]).await;
    assert_eq!((r.status, r.code().as_str()), (409, "incomplete"));
    // A lost 204: the retried PATCH learns the authoritative offset.
    let r = e.patch(&alice, &id, 0, &data[..65_536]).await;
    assert_eq!((r.status, r.code().as_str(), r.h("upload-offset")), (409, "offset_mismatch", "65536"));
    for (i, c) in data.chunks(65_536).enumerate().skip(1) {
        assert_eq!(e.patch(&alice, &id, i * 65_536, c).await.status, 204);
    }
    let r = e.patch(&alice, &id, data.len(), b"x").await;
    assert_eq!((r.status, r.code().as_str()), (409, "complete"));

    let r = e.call("POST", &format!("/v1/media/{id}/url"), Some(&bob), &[], vec![]).await;
    assert_eq!(r.status, 200);
    let v: serde_json::Value = serde_json::from_slice(&r.body).unwrap();
    assert!(String::from_utf8_lossy(&r.body).contains("\\u0026sig="), "Go-escaped ampersand");
    assert_eq!(v["expires_at"].as_i64(), Some(T0 / 1000 + 900));
    let url = v["url"].as_str().unwrap().strip_prefix("https://chat.example").unwrap().to_owned();

    let full = e.call("GET", &url, None, &[], vec![]).await;
    assert_eq!((full.status, full.body.len()), (200, data.len()));
    assert_eq!(full.body, data);
    assert_eq!(full.h("accept-ranges"), "bytes");
    let mut m = Sha256::new();
    for c in data.chunks(65_536) {
        m.update(Sha256::digest(c));
    }
    let manifest = m.finalize();
    assert_eq!(full.h("aether-chunk-manifest-sha256"), aether_core::b64::encode(&manifest));
    let etag = full.h("etag").to_owned();
    assert_eq!(etag.len(), 34);

    let len = data.len();
    for (range, start, end) in [
        ("bytes=0-9".to_owned(), 0, 9),
        ("bytes=65530-65545".to_owned(), 65_530, 65_545),
        ("bytes=131072-".to_owned(), 131_072, len - 1),
        (format!("bytes={}-{}", len - 100, len - 1), len - 100, len - 1),
        ("bytes=-50".to_owned(), len - 50, len - 1),
    ] {
        let r = e.call("GET", &url, None, &[("range", &range)], vec![]).await;
        assert_eq!(r.status, 206, "{range}");
        assert_eq!(r.h("content-range"), format!("bytes {start}-{end}/{len}"));
        assert_eq!(r.body, data[start..=end]);
    }
    let r = e.call("GET", &url, None, &[("range", &format!("bytes={}-", len + 10))], vec![]).await;
    assert_eq!((r.status, r.h("content-range")), (416, format!("bytes */{len}").as_str()));
    let r = e.call("GET", &url, None, &[("range", "bytes=0-1, 10-11")], vec![]).await;
    assert_eq!(r.status, 206);
    assert!(r.h("content-type").starts_with("multipart/byteranges; boundary="));
    assert_eq!(r.body.len().to_string(), r.h("content-length"));
    let r = e.call("GET", &url, None, &[("if-none-match", &etag)], vec![]).await;
    assert_eq!((r.status, r.h("etag")), (304, etag.as_str()));
    let r = e.call("HEAD", &url, None, &[], vec![]).await;
    assert_eq!((r.status, r.h("content-length"), r.body.len()), (200, len.to_string().as_str(), 0));

    let bad = url.replace("sig=", "sig=A");
    assert_eq!(e.call("GET", &bad, None, &[], vec![]).await.status, 403);
    let other = e.upload(&alice, b"other").await;
    let swapped = url.replace(&id, &other);
    assert_eq!(e.call("GET", &swapped, None, &[], vec![]).await.status, 403);
    assert_eq!(e.call("GET", &format!("/v1/media/{}", Ulid::new()), None, &[], vec![]).await.status, 403);
    // A tampered chunk aborts the body instead of finishing it short.
    let path = e.dir.path().join(format!("media/{id}/1"));
    std::fs::write(&path, vec![0u8; 65_536]).unwrap();
    assert_eq!(e.call("GET", &url, None, &[], vec![]).await.body, b"<aborted>");
    e.clock.advance(Duration::from_secs(16 * 60));
    assert_eq!(e.call("GET", &url, None, &[], vec![]).await.status, 410);

    let del = |t: String| {
        let e = &e;
        let id = id.clone();
        async move {
            e.call("DELETE", &format!("/v1/media/uploads/{id}"), Some(&t), &[("tus-resumable", "1.0.0")], vec![])
                .await
                .status
        }
    };
    assert_eq!(del(bob.clone()).await, 404);
    assert_eq!(e.blob_count(), 5);
    assert_eq!(del(alice.clone()).await, 204);
    assert_eq!(del(alice.clone()).await, 404);
    assert_eq!(e.blob_count(), 1, "all four chunk files of the deleted upload are gone");
}

#[tokio::test]
async fn upload_rejections() {
    let e = env();
    let (_, alice) = e.user(1).await;
    let (_, bob) = e.user(2).await;
    let tus = ("tus-resumable", "1.0.0");
    let create = |h: Vec<(&'static str, &'static str)>, t: Option<String>| {
        let e = &e;
        async move { e.call("POST", "/v1/media/uploads", t.as_deref(), &h, vec![]).await }
    };
    assert_eq!(create(vec![tus, ("upload-length", "10")], None).await.status, 401);
    let r = create(vec![("upload-length", "10")], Some(alice.clone())).await;
    assert_eq!((r.status, r.h("tus-version")), (412, "1.0.0"));
    assert_eq!(create(vec![tus, ("upload-length", "0")], Some(alice.clone())).await.code(), "bad_length");
    assert_eq!(create(vec![tus, ("upload-defer-length", "1")], Some(alice.clone())).await.code(), "defer_unsupported");
    assert_eq!(create(vec![tus, ("upload-length", "2147483649")], Some(alice.clone())).await.status, 413);
    assert_eq!(create(vec![tus, ("upload-length", "+5")], Some(alice.clone())).await.status, 201);

    let data = object(65_536 + 10);
    let id = e.create(&alice, data.len()).await;
    let path = format!("/v1/media/uploads/{id}");
    let sum = format!("sha256 {}", aether_core::b64::encode(&Sha256::digest(&data[..65_536])));
    let octets = ("content-type", "application/offset+octet-stream");
    let call = |h: Vec<(&str, &str)>, body: &[u8], t: &str| {
        let e = &e;
        let path = path.clone();
        let h: Vec<(String, String)> = h.into_iter().map(|(a, b)| (a.to_owned(), b.to_owned())).collect();
        let body = body.to_vec();
        let t = t.to_owned();
        async move {
            let h: Vec<(&str, &str)> = h.iter().map(|(a, b)| (a.as_str(), b.as_str())).collect();
            e.call("PATCH", &path, Some(&t), &h, body).await
        }
    };
    let wrong = format!("sha256 {}", aether_core::b64::encode(&[0u8; 32]));
    let r = call(vec![tus, octets, ("upload-offset", "0"), ("upload-checksum", &wrong)], &data[..65_536], &alice).await;
    assert_eq!((r.status, r.code().as_str()), (460, "checksum_mismatch"));
    let r = call(vec![tus, octets, ("upload-offset", "0")], &data[..65_536], &alice).await;
    assert_eq!(r.code(), "checksum_required");
    let r =
        call(vec![tus, octets, ("upload-offset", "0"), ("upload-checksum", "md5 AAAA")], &data[..65_536], &alice).await;
    assert_eq!(r.code(), "checksum_required");
    let r = call(vec![tus, octets, ("upload-offset", "5"), ("upload-checksum", &sum)], &data[..65_536], &alice).await;
    assert_eq!((r.status, r.code().as_str(), r.h("upload-offset")), (409, "offset_mismatch", "0"));
    let r = call(vec![tus, octets, ("upload-offset", "0"), ("upload-checksum", &sum)], &data[..100], &alice).await;
    assert_eq!((r.status, r.code().as_str()), (400, "chunk_size"));
    let r = call(vec![tus, octets, ("upload-offset", "0"), ("upload-checksum", &sum)], &[1u8; 65_537], &alice).await;
    assert_eq!(r.code(), "chunk_size");
    let r = call(vec![tus, octets, ("upload-offset", "0"), ("upload-checksum", &sum)], &data[..65_536], &bob).await;
    assert_eq!(r.status, 404, "a foreign upload is indistinguishable from a missing one");
    let r = call(vec![tus, ("upload-offset", "0"), ("upload-checksum", &sum)], &data[..65_536], &bob).await;
    assert_eq!(r.status, 415, "content type is checked before ownership");
    let r = e.call("PATCH", "/v1/media/uploads/nope", Some(&alice), &[tus, octets], vec![]).await;
    assert_eq!(r.status, 404);
    assert_eq!(e.blob_count(), 0, "no rejected request stored a chunk");
    e.upload_rest(&alice, &id, &data).await;
    let r = call(vec![tus, octets, ("upload-offset", "65546"), ("upload-checksum", &sum)], b"x", &alice).await;
    assert_eq!((r.status, r.code().as_str()), (409, "complete"));
    e.clock.advance(Duration::from_secs(31 * 86_400));
    let r = e.call("HEAD", &path, Some(&alice), &[tus], vec![]).await;
    assert_eq!(r.status, 410);
}

impl Env {
    async fn upload_rest(&self, t: &str, id: &str, data: &[u8]) {
        for (i, c) in data.chunks(65_536).enumerate() {
            assert_eq!(self.patch(t, id, i * 65_536, c).await.status, 204);
        }
    }
}

#[tokio::test]
async fn purge_deletes_only_the_owners_uploads() {
    let e = env();
    let (alice_id, alice) = e.user(1).await;
    let (_, bob) = e.user(2).await;
    e.upload(&alice, &object(65_537)).await;
    e.upload(&alice, &object(10)).await;
    let bobs = e.upload(&bob, &object(65_537)).await;
    assert_eq!(e.blob_count(), 5);
    let purger = MediaPurger(e.svc.clone());
    assert_eq!(aether_auth::AccountPurger::purge(&purger, alice_id).await, Ok(3));
    assert_eq!(e.blob_count(), 2);
    assert!(e.store.media_owned_by(alice_id).unwrap().is_empty());
    let r =
        e.call("HEAD", &format!("/v1/media/uploads/{bobs}"), Some(&bob), &[("tus-resumable", "1.0.0")], vec![]).await;
    assert_eq!(r.h("upload-offset"), "65537");
    assert_eq!(aether_auth::AccountPurger::purge(&purger, alice_id).await, Ok(0));
}

#[tokio::test]
async fn backup_objects_are_isolated_per_account() {
    let e = env();
    let (alice_id, alice) = e.user(1).await;
    let (_, bob) = e.user(2).await;
    let big = object(3 << 20);
    assert_eq!(e.call("PUT", "/v1/backup/objects/chunk/ab12", Some(&alice), &[], big.clone()).await.status, 204);
    assert_eq!(e.call("PUT", "/v1/backup/objects/manifest/ff00", Some(&alice), &[], b"m".to_vec()).await.status, 204);
    let r = e.call("GET", "/v1/backup/objects/chunk/ab12", Some(&alice), &[], vec![]).await;
    assert_eq!((r.status, r.body == big), (200, true));
    assert_eq!(e.call("HEAD", "/v1/backup/objects/chunk/ab12", Some(&alice), &[], vec![]).await.status, 200);
    let r = e.call("HEAD", "/v1/backup/objects/chunk/zz", Some(&alice), &[], vec![]).await;
    assert_eq!((r.status, r.h("content-type")), (404, ""));
    let r = e.call("GET", "/v1/backup/list?prefix=chunk/", Some(&alice), &[], vec![]).await;
    assert_eq!(r.body, b"{\"names\":[\"chunk/ab12\"]}\n");
    assert_eq!(e.call("GET", "/v1/backup/objects/chunk/ab12", Some(&bob), &[], vec![]).await.status, 404);
    let r = e.call("GET", "/v1/backup/list", Some(&bob), &[], vec![]).await;
    assert_eq!(r.body, b"{\"names\":[]}\n");
    // Names are checked on the decoded path.
    let r = e.call("GET", "/v1/backup/objects/chunk%2Fab12", Some(&alice), &[], vec![]).await;
    assert_eq!(r.status, 200);

    for bad in ["chunk/../x", "Chunk/AB", "chunk/a%20b", "chunk/", "chunk/%2E%2E/x"] {
        let r = e.call("PUT", &format!("/v1/backup/objects/{bad}"), Some(&alice), &[], b"x".to_vec()).await;
        assert!(r.status == 400 || r.status == 404, "{bad}: {}", r.status);
    }
    let r = e.call("PUT", "/v1/backup/objects/chunk/huge", Some(&alice), &[], vec![0; (5 << 20) + 1]).await;
    assert_eq!((r.status, r.code().as_str()), (413, "too_large"));
    assert_eq!(e.call("PUT", "/v1/backup/objects/chunk/exact", Some(&alice), &[], vec![0; 5 << 20]).await.status, 204);
    assert_eq!(e.call("GET", "/v1/backup/list", None, &[], vec![]).await.status, 401);
    assert_eq!(e.call("GET", "/v1/backup/list?prefix=a..b", Some(&alice), &[], vec![]).await.status, 400);

    for i in 0..1005 {
        e.call("PUT", &format!("/v1/backup/objects/chunk/n{i}"), Some(&alice), &[], vec![1]).await;
    }
    let purger = BackupPurger(e.svc.clone());
    assert_eq!(aether_auth::AccountPurger::purge(&purger, alice_id).await, Ok(1008));
    assert_eq!(e.call("GET", "/v1/backup/list", Some(&alice), &[], vec![]).await.body, b"{\"names\":[]}\n");
}

#[tokio::test]
async fn backup_objects_are_bounded_by_the_account_quota() {
    let e = env();
    e.svc.set_backup_quota(100);
    let (_, alice) = e.user(31).await;
    let (_, bob) = e.user(32).await;
    let put = |t: &str, name: &str, n: usize| {
        let (t, path) = (t.to_owned(), format!("/v1/backup/objects/{name}"));
        let e = &e;
        async move {
            let r = e.call("PUT", &path, Some(&t), &[], vec![7; n]).await;
            (r.status, r.code())
        }
    };
    assert_eq!(put(&alice, "chunk/a", 60).await.0, 204);
    assert_eq!(put(&alice, "chunk/b", 60).await, (413, "quota_exceeded".to_owned()));
    assert_eq!(
        e.call("HEAD", "/v1/backup/objects/chunk/b", Some(&alice), &[], vec![]).await.status,
        404,
        "nothing kept"
    );
    // Replacing an object frees its old size first.
    assert_eq!(put(&alice, "chunk/a", 90).await.0, 204);
    assert_eq!(put(&alice, "chunk/c", 20).await.0, 413);
    // Other accounts have their own quota; shrinking an object makes room.
    assert_eq!(put(&bob, "chunk/a", 100).await.0, 204);
    assert_eq!(put(&alice, "chunk/a", 10).await.0, 204);
    assert_eq!(put(&alice, "chunk/c", 20).await.0, 204);
    // 0 lifts the limit.
    e.svc.set_backup_quota(0);
    assert_eq!(put(&bob, "chunk/b", 1000).await.0, 204);
}

#[tokio::test]
async fn deleting_backup_objects_frees_the_quota_and_is_idempotent() {
    let e = env();
    e.svc.set_backup_quota(100);
    let (_, alice) = e.user(33).await;
    let (_, bob) = e.user(34).await;
    let long = format!("chunk/{}", "a".repeat(240));
    for (name, n) in [("chunk/a", 60), (long.as_str(), 30)] {
        let r = e.call("PUT", &format!("/v1/backup/objects/{name}"), Some(&alice), &[], vec![7; n]).await;
        assert_eq!(r.status, 204, "{name}");
    }
    assert_eq!(e.call("PUT", "/v1/backup/objects/chunk/b", Some(&alice), &[], vec![7; 60]).await.status, 413);
    // Another account's delete of the same name touches only its own namespace.
    assert_eq!(e.call("DELETE", "/v1/backup/objects/chunk/a", Some(&bob), &[], vec![]).await.status, 204);
    assert_eq!(e.call("HEAD", "/v1/backup/objects/chunk/a", Some(&alice), &[], vec![]).await.status, 200);
    for name in ["chunk/a", long.as_str(), "chunk/a"] {
        let r = e.call("DELETE", &format!("/v1/backup/objects/{name}"), Some(&alice), &[], vec![]).await;
        assert_eq!(r.status, 204, "{name}");
        let r = e.call("HEAD", &format!("/v1/backup/objects/{name}"), Some(&alice), &[], vec![]).await;
        assert_eq!(r.status, 404, "{name}");
    }
    let r = e.call("GET", "/v1/backup/list", Some(&alice), &[], vec![]).await;
    assert_eq!(r.body, b"{\"names\":[]}\n");
    assert_eq!(e.call("PUT", "/v1/backup/objects/chunk/b", Some(&alice), &[], vec![7; 100]).await.status, 204);
    assert_eq!(e.call("DELETE", "/v1/backup/objects/chunk/a..b", Some(&alice), &[], vec![]).await.status, 400);
    assert_eq!(e.call("DELETE", "/v1/backup/objects/chunk/b", None, &[], vec![]).await.status, 401);
    assert_eq!(e.call("HEAD", "/v1/backup/objects/chunk/b", Some(&alice), &[], vec![]).await.status, 200);
}

#[tokio::test]
async fn expired_uploads_leave_the_disk() {
    let e = env();
    let (_, alice) = e.user(1).await;
    let old = e.upload(&alice, &object(65_536 + 10)).await;
    e.clock.advance(Duration::from_secs(20 * 86_400));
    let recent = e.upload(&alice, &object(100)).await;
    assert_eq!(e.blob_count(), 3);
    assert_eq!(e.svc.reap_expired(16).await.unwrap(), 0, "nothing has expired yet");

    e.clock.advance(Duration::from_secs(11 * 86_400));
    assert_eq!(e.svc.reap_expired(16).await.unwrap(), 1);
    assert_eq!(e.blob_count(), 1, "the expired upload's two chunk files are gone, the recent one stays");
    let tus = ("tus-resumable", "1.0.0");
    assert_eq!(e.call("HEAD", &format!("/v1/media/uploads/{old}"), Some(&alice), &[tus], vec![]).await.status, 404);
    assert_eq!(e.call("HEAD", &format!("/v1/media/uploads/{recent}"), Some(&alice), &[tus], vec![]).await.status, 200);
    assert_eq!(e.svc.reap_expired(16).await.unwrap(), 0, "a second pass finds nothing");

    e.clock.advance(Duration::from_secs(20 * 86_400));
    assert_eq!(e.svc.reap_expired(16).await.unwrap(), 1);
    assert_eq!(e.blob_count(), 0);
}

#[tokio::test]
async fn checkpoint_resume_exposes_only_complete_media() {
    let e = env();
    let (_, alice) = e.user(1).await;
    let (_, bob) = e.user(2).await;
    let data = object(5003);
    let checksum = |b: &[u8]| format!("sha256 {}", aether_core::b64::encode(&Sha256::digest(b)));
    let digest = checksum(&data);
    let head = [("tus-resumable", "1.0.0"), ("aether-checkpoint", "v1"), ("aether-object-checksum", digest.as_str())];
    for size in [256, 512, 1024, 4096] {
        let id = e.create(&alice, data.len()).await;
        let upload = format!("/v1/media/uploads/{id}");
        let issue = format!("/v1/media/{id}/url");
        for (index, part) in data.chunks(size).enumerate() {
            let offset = (index * size).to_string();
            let r = e.call("HEAD", &upload, Some(&alice), &head, vec![]).await;
            assert_eq!((r.status, r.h("upload-offset")), (200, "0"));
            assert_eq!(r.h("aether-checkpoint"), "v1");
            assert_eq!(r.h("aether-prefix"), offset);
            let r = e.call("POST", &issue, Some(&bob), &[], vec![]).await;
            assert_eq!((r.status, r.code().as_str()), (409, "incomplete"));
            let sum = checksum(part);
            let mut h = head.to_vec();
            h.extend([
                ("content-type", "application/offset+octet-stream"),
                ("upload-offset", "0"),
                ("upload-checksum", sum.as_str()),
                ("aether-prefix", offset.as_str()),
            ]);
            let r = e.call("PATCH", &upload, Some(&alice), &h, part.to_vec()).await;
            assert_eq!(r.status, 204);
            let end = index * size + part.len();
            if end < data.len() {
                assert_eq!(r.h("upload-offset"), "0");
                assert_eq!(r.h("aether-prefix"), end.to_string());
            } else {
                assert_eq!(r.h("upload-offset"), data.len().to_string());
            }
        }
        let r = e.call("POST", &issue, Some(&bob), &[], vec![]).await;
        assert_eq!(r.status, 200);
        let v: serde_json::Value = serde_json::from_slice(&r.body).unwrap();
        let url = v["url"].as_str().unwrap().strip_prefix("https://chat.example").unwrap();
        let full = e.call("GET", url, None, &[], vec![]).await;
        assert_eq!(full.status, 200);
        assert_eq!(full.body, data);
    }
    assert_eq!(e.blob_count(), 4);
}
