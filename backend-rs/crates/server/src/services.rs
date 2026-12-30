//! Assembles the services on one store and wires their cross-service hooks.

use crate::config::{self, Config};
use aether_auth::webauthn::RelyingParty;
use aether_auth::{AuthConfig, AuthService, BoxFuture, OtpSender};
use aether_core::token::DeviceAuthKeys;
use aether_core::{Authenticator, Clock, Router, Tokens};
use aether_store::{Store, StoreOptions};
use std::sync::Arc;
use std::time::Duration;

/// Lifetime of a sealed-sender certificate; clients renew well before it ends.
const SENDER_CERTIFICATE_TTL: Duration = Duration::from_secs(24 * 3600);

/// Every service, sharing one store.
pub struct Services {
    pub store: Store,
    pub auth: Arc<AuthService>,
    pub relay: Arc<aether_relay::Relay>,
    pub blobs: Arc<aether_media::blobs::Blobs>,
    pub media: Arc<aether_media::MediaService>,
    pub calls: Arc<aether_calls::CallsService>,
    pub directory: Arc<aether_directory::DirectoryService>,
    pub reports: Arc<aether_directory::reports::ReportService>,
    pub preview: Arc<aether_preview::PreviewService>,
    /// The push wake-up scheduler (its counters feed `/metrics`).
    pub push: Arc<PushWaker>,
}

/// Opens the database under `AETHER_DATA_DIR` and builds the services.
pub fn build(cfg: &Config, clock: Clock) -> Result<Services, String> {
    std::fs::create_dir_all(&cfg.data_dir).map_err(|e| format!("data dir {}: {e}", cfg.data_dir.display()))?;
    let path = cfg.data_dir.join("aether.redb");
    let opts = StoreOptions {
        cache_bytes: cfg.db_cache_bytes,
        durability: match cfg.db_durability {
            config::Durability::Immediate => aether_store::Durability::Immediate,
            config::Durability::Eventual => aether_store::Durability::Eventual,
        },
        mailbox_max_envelopes: cfg.mailbox_max_envelopes,
        mailbox_max_bytes: cfg.mailbox_max_bytes,
        min_free_bytes: cfg.db_min_free_bytes,
        compact_min_free_bytes: cfg.db_compact_min_free_bytes,
        media_quota_bytes: cfg.media_quota_bytes,
        ..StoreOptions::default()
    };
    let store = Store::open(&path, opts, clock.clone()).map_err(|e| format!("open {}: {e}", path.display()))?;

    let tokens = Arc::new(Tokens::new(&cfg.jwt_seed, cfg.jwt_issuer.clone(), cfg.access_ttl, clock.clone()));
    let keys: Arc<dyn DeviceAuthKeys> = Arc::new(store.clone());
    let authenticator = Authenticator::new(tokens, keys);
    let relay = aether_relay::Relay::new(
        store.clone(),
        authenticator.clone(),
        clock.clone(),
        aether_relay::TurnConfig {
            secret: cfg.turn_secret.as_bytes().to_vec(),
            uris: cfg.turn_uris.clone(),
            ttl: cfg.turn_ttl,
        },
    );
    let blobs = aether_media::blobs::Blobs::open(cfg.data_dir.join("blobs"), true)
        .map_err(|e| format!("blob dir {}: {e}", cfg.data_dir.join("blobs").display()))?;
    let blobs = Arc::new(blobs);
    let media = aether_media::MediaService::new(
        store.clone(),
        blobs.clone(),
        authenticator.clone(),
        clock.clone(),
        aether_media::MediaConfig {
            public_url: cfg.public_url.clone(),
            url_key: cfg.url_signing_key.clone(),
            url_ttl: cfg.media_url_ttl,
        },
    );
    media.set_backup_quota(cfg.backup_quota_bytes);
    let calls = aether_calls::CallsService::new(
        store.clone(),
        authenticator.clone(),
        clock.clone(),
        aether_calls::TurnSettings {
            secret: cfg.turn_secret.as_bytes().to_vec(),
            uris: cfg.turn_uris.clone(),
            ttl: cfg.turn_ttl,
        },
        aether_calls::LiveKitSettings {
            url: cfg.livekit_url.clone(),
            api_key: cfg.livekit_api_key.clone(),
            api_secret: cfg.livekit_api_secret.clone(),
        },
    );
    let oprf = Arc::new(
        aether_directory::oprf::Oprf::new(&cfg.phone_pepper).map_err(|_| "directory: cannot derive OPRF key")?,
    );
    let directory = aether_directory::DirectoryService::new(
        store.clone(),
        authenticator.clone(),
        clock.clone(),
        oprf.clone(),
        aether_directory::Limits::default(),
    );
    let reports = aether_directory::reports::ReportService::new(
        store.clone(),
        authenticator.clone(),
        clock.clone(),
        cfg.report_webhook_secret.clone(),
        relay.clone(),
    );
    let preview = aether_preview::PreviewService::new(authenticator.clone(), clock.clone())?;
    let clock_for_push = clock.clone();
    let auth = AuthService::new(
        store.clone(),
        authenticator,
        clock,
        AuthConfig {
            pepper: cfg.phone_pepper.clone(),
            dev_otp: cfg.dev_otp.clone(),
            rp: RelyingParty { id: cfg.webauthn_rp_id.clone(), origins: cfg.webauthn_origins.clone() },
            join_passcode: cfg.join_passcode.clone(),
        },
    );
    auth.set_sender_certificates(aether_auth::sealed::SenderCertificates::new(
        &cfg.sealed_sender_root,
        &cfg.sealed_sender_key,
        cfg.sealed_sender_key_id,
        SENDER_CERTIFICATE_TTL,
    ));
    auth.set_kt_log(aether_auth::kt::KtLog::new(&cfg.kt_log_key));
    auth.set_sms_limits(aether_auth::phone::SmsLimits {
        per_network_hourly: cfg.sms_per_network_hourly,
        global_hourly: cfg.sms_hourly,
    });
    auth.set_fetch_limits(aether_auth::fetch::FetchLimits {
        per_target_hourly: cfg.prekey_fetch_per_target_hourly,
        per_requester_hourly: cfg.prekey_fetch_hourly,
    });
    if !cfg.otp_webhook_url.is_empty() {
        let secret = cfg.otp_webhook_secret.clone().unwrap_or_default();
        let client =
            aether_push::WebhookClient::new(Duration::from_secs(5)).map_err(|e| format!("otp webhook: {e}"))?;
        auth.set_otp_sender(Arc::new(OtpWebhook { url: cfg.otp_webhook_url.clone(), secret, client }));
    }
    relay.set_send_limits(aether_relay::SendLimits { burst: cfg.relay_send_burst, per_second: cfg.relay_send_rate });
    relay.set_restart_spread_ms(u32::try_from(cfg.restart_spread.as_millis()).unwrap_or(u32::MAX));
    let push = push_waker(cfg, &store, &clock_for_push)?;
    relay.set_waker(push.clone());
    // Account deletion ends the account's live relay sessions.
    auth.set_revoker(relay.clone());
    // Account deletion erases uploaded media, then backups (Go order), before the account rows go.
    auth.add_purger(Arc::new(aether_media::MediaPurger(media.clone())));
    auth.add_purger(Arc::new(aether_media::BackupPurger(media.clone())));
    // Registration publishes the number's discovery entry (bucket + OPRF tag).
    auth.set_discovery(oprf);
    Ok(Services { store, auth, relay, blobs, media, calls, directory, reports, preview, push })
}

impl Services {
    /// Registers every route.
    pub fn routes(&self, router: &mut Router) {
        aether_auth::routes(&self.auth, router);
        aether_relay::routes(&self.relay, router);
        aether_media::routes(&self.media, router);
        aether_calls::routes(&self.calls, router);
        aether_directory::routes(&self.directory, router);
        aether_directory::reports::routes(&self.reports, router);
        aether_preview::routes(&self.preview, router);
    }
}

/// Builds the push wake-up scheduler: UnifiedPush always (endpoints are SSRF-guarded https URLs), FCM when
/// `AETHER_FCM_CREDENTIALS` names a service-account file. Endpoints the push service reports gone are cleared.
fn push_waker(cfg: &Config, store: &Store, clock: &Clock) -> Result<Arc<PushWaker>, String> {
    let fcm: Option<Arc<dyn aether_push::PushTransport>> = match &cfg.fcm_credentials {
        Some(path) => {
            let mut json =
                std::fs::read(path).map_err(|e| format!("AETHER_FCM_CREDENTIALS {}: {e}", path.display()))?;
            let account = aether_push::ServiceAccount::from_json(&json);
            json.fill(0);
            let account = account.map_err(|e| format!("AETHER_FCM_CREDENTIALS: {e}"))?;
            let t = aether_push::FcmTransport::new(aether_push::FcmConfig::new(account), clock.clone())
                .map_err(|e| format!("fcm: {e}"))?;
            Some(Arc::new(t))
        }
        None => None,
    };
    let up = aether_push::UnifiedPushTransport::new(aether_push::UnifiedPushConfig::default(), clock.clone())
        .map_err(|e| format!("unifiedpush: {e}"))?;
    let transports = aether_push::Transports { fcm, unifiedpush: Some(Arc::new(up)) };
    let gone_store = store.clone();
    let on_gone: aether_push::OnGone = Box::new(move |user, device| {
        let store = gone_store.clone();
        tokio::spawn(async move {
            if let Err(e) = store.set_push_endpoint(user, device, None).await {
                tracing::warn!(error = %e, "push: clearing a gone endpoint failed");
            }
        });
    });
    let pusher = aether_push::Pusher::new(push_config(), transports, on_gone, clock.clone())
        .map_err(|e| format!("push: {e}"))?;
    Ok(Arc::new(PushWaker(pusher)))
}

/// One group message wakes every offline member at once. The library's 4096-entry queue drops the oldest wake-ups
/// after a few large groups, so every trackable device gets a queue slot and each worker multiplexes more sends.
fn push_config() -> aether_push::PusherConfig {
    let defaults = aether_push::PusherConfig::default();
    aether_push::PusherConfig { queue_capacity: defaults.max_tracked, sends_per_worker: 64, ..defaults }
}

/// Adapts the push scheduler to the relay's waker hook.
pub struct PushWaker(aether_push::Pusher);

impl PushWaker {
    /// The scheduler's counters.
    pub fn stats(&self) -> aether_push::PushStats {
        self.0.stats()
    }
}

impl aether_relay::Waker for PushWaker {
    fn wake(&self, user: aether_core::Ulid, device: u8, endpoint: &aether_store::PushEndpoint) {
        let ep = match endpoint.kind {
            aether_store::PushKind::Fcm => aether_push::PushEndpoint::fcm(endpoint.address.clone()),
            aether_store::PushKind::UnifiedPush => aether_push::PushEndpoint::unifiedpush(endpoint.address.clone()),
        };
        self.0.wake(user, device, ep);
    }

    fn cancel(&self, user: aether_core::Ulid, device: u8) {
        self.0.cancel(user, device);
    }
}

/// Go's webhook OTP sender: `POST <url>` with `{"code","to","ttl_s"}` signed by `X-Aether-Signature`.
struct OtpWebhook {
    url: String,
    secret: Vec<u8>,
    client: aether_push::WebhookClient,
}

impl OtpWebhook {
    fn body(e164: &str, code: &str, ttl: Duration) -> Vec<u8> {
        #[derive(serde::Serialize)]
        struct Body<'a> {
            code: &'a str,
            to: &'a str,
            ttl_s: u64,
        }
        serde_json::to_vec(&Body { code, to: e164, ttl_s: ttl.as_secs() }).unwrap_or_default()
    }
}

impl OtpSender for OtpWebhook {
    fn send<'a>(&'a self, e164: &'a str, code: &'a str, ttl: Duration) -> BoxFuture<'a, Result<(), String>> {
        Box::pin(async move {
            let body = Self::body(e164, code, ttl);
            match post_signed(&self.client, &self.url, &self.secret, body).await? {
                s if (200..300).contains(&s) => Ok(()),
                s => Err(format!("webhook answered {s}")),
            }
        })
    }
}

/// POSTs a JSON body signed with `X-Aether-Signature`; the response status.
async fn post_signed(
    client: &aether_push::WebhookClient,
    url: &str,
    secret: &[u8],
    body: Vec<u8>,
) -> Result<u16, String> {
    let headers = [
        ("content-type", "application/json".to_owned()),
        ("x-aether-signature", aether_directory::reports::signature(secret, &body)),
    ];
    client.post(url, &headers, body).await
}

/// Pause between looks at an empty report queue, and the first retry delay.
const REPORT_POLL: Duration = Duration::from_secs(5);
/// Longest delay between attempts while the moderation service fails.
const REPORT_MAX_DELAY: Duration = Duration::from_secs(600);
/// Undeliverable reports are deleted after this long: they hold people's messages.
const REPORT_RETENTION_MS: i64 = 90 * 24 * 3600 * 1000;

/// Hands queued reports to the moderation service (contract 09 §2) until the process exits.
pub async fn deliver_reports(
    store: Store,
    clock: Clock,
    client: aether_push::WebhookClient,
    url: String,
    secret: Vec<u8>,
) {
    let mut last = None;
    let mut delay = REPORT_POLL;
    loop {
        // After a failure the next report goes first, so one the service chokes on does not hold up the rest.
        let next = store.next_report(last).and_then(|r| if r.is_none() { store.next_report(None) } else { Ok(r) });
        let r = match next {
            Ok(Some(r)) => r,
            Ok(None) => {
                tokio::time::sleep(REPORT_POLL).await;
                continue;
            }
            Err(e) => {
                tracing::error!(error = %e, "reports: reading the queue failed");
                tokio::time::sleep(REPORT_MAX_DELAY).await;
                continue;
            }
        };
        last = Some(r.id);
        let expired = clock.now_ms() - r.received_at > REPORT_RETENTION_MS;
        let done = match post_signed(&client, &url, &secret, r.body).await {
            Ok(200..300) => true,
            Ok(400) => {
                tracing::error!(report = %r.id, "reports: the moderation service refused a report; dropped");
                true
            }
            failed => {
                tracing::warn!(outcome = ?failed, retry_s = delay.as_secs(), "reports: delivery failed");
                if expired {
                    tracing::error!(report = %r.id, "reports: undeliverable for 90 days; dropped");
                }
                expired
            }
        };
        if done && store.delete_report(r.id).await.is_ok() {
            delay = REPORT_POLL;
        } else {
            tokio::time::sleep(delay).await;
            delay = (delay * 2).min(REPORT_MAX_DELAY);
        }
    }
}

/// Rows one sweep batch may delete, and the most batches run back to back per tick.
const SWEEP_BATCH: usize = 10_000;
const SWEEP_MAX_BATCHES: usize = 100;

/// Deletes expired auth state and mailbox rows every `interval`, in bounded batches until the backlog is drained.
/// A full batch means more may be waiting; one batch per tick would fall behind under load and, because the
/// mailbox is swept last with what is left of the batch, never reach it.
pub async fn sweep_periodically(store: Store, clock: Clock, interval: Duration) {
    let mut tick = tokio::time::interval(interval);
    tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    tick.tick().await;
    loop {
        tick.tick().await;
        let rows = sweep_backlog(&store, &clock, SWEEP_BATCH).await;
        if rows > 0 {
            tracing::debug!(rows, "store: swept expired rows");
        }
    }
}

/// Sweeps `batch` rows at a time until a batch comes back short; returns the rows deleted.
async fn sweep_backlog(store: &Store, clock: &Clock, batch: usize) -> u64 {
    let mut rows = 0;
    for _ in 0..SWEEP_MAX_BATCHES {
        let n = store.sweep(clock.now_ms(), batch).await.total();
        rows += n;
        if n < batch as u64 {
            break;
        }
    }
    rows
}

#[cfg(test)]
mod tests {
    use super::OtpWebhook;
    use std::time::Duration;

    #[allow(clippy::unwrap_used)]
    #[tokio::test]
    async fn a_sweep_backlog_larger_than_one_batch_is_drained() {
        let clock = aether_core::Clock::manual(1_000_000);
        let store = aether_store::Store::open_temporary(clock.clone()).unwrap();
        for i in 0..25u8 {
            store.put_provisioning(vec![i; 16], vec![1], 2_000_000).await.unwrap();
        }
        clock.advance(Duration::from_secs(2000));
        assert_eq!(super::sweep_backlog(&store, &clock, 10).await, 25);
    }

    #[test]
    fn webhook_go_vector() {
        let body = OtpWebhook::body("+447700900123", "042133", Duration::from_secs(600));
        assert_eq!(body, br#"{"code":"042133","to":"+447700900123","ttl_s":600}"#);
        assert_eq!(
            aether_directory::reports::signature(b"webhook-secret-webhook-secret-01", &body),
            "fbb7a4215e18cf156c82173c824abea13bf33a2b3f5ef06efe3256e2202ab21a"
        );
    }

    /// A moderation service that fails, then refuses, then accepts.
    #[allow(clippy::unwrap_used)]
    #[tokio::test]
    async fn reports_are_retried_until_the_service_answers() {
        use aether_core::{Clock, Ulid};
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let _ = rustls_graviola::default_provider().install_default();
        let clock = Clock::system();
        let store = aether_store::Store::open_temporary(clock.clone()).unwrap();
        let user = Ulid::new();
        let device = aether_store::Device { auth_key: vec![1; 32], registration_id: 1, ..Default::default() };
        let account = aether_store::User { id: user, phone_hash: Some(vec![1; 32]), ..Default::default() };
        let reg = aether_store::Registration {
            user: account,
            identity_key: vec![1; 32],
            identity_agreement: None,
            primary: device,
        };
        store.register(reg).await.unwrap();
        for i in 1..=2 {
            let body = format!("{{\"n\":{i}}}").into_bytes();
            let r = aether_store::QueuedReport { id: Ulid([i; 16]), reporter: user, received_at: clock.now_ms(), body };
            store.queue_report(r, user).await.unwrap();
        }
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("http://{}/reports", listener.local_addr().unwrap());
        let client = aether_push::WebhookClient::new(Duration::from_secs(5)).unwrap();
        let loop_ = tokio::spawn(super::deliver_reports(store.clone(), clock, client, url, b"secret".to_vec()));
        let mut seen = Vec::new();
        for answer in ["500 Oops", "400 Bad Request", "204 No Content"] {
            let (mut c, _) = listener.accept().await.unwrap();
            let mut buf = Vec::new();
            while !buf.ends_with(b"}") {
                assert!(c.read_buf(&mut buf).await.unwrap() > 0);
            }
            let text = String::from_utf8(buf).unwrap();
            let body = text.split_once("\r\n\r\n").unwrap().1.to_owned();
            let sig = aether_directory::reports::signature(b"secret", body.as_bytes());
            assert!(text.to_lowercase().contains(&format!("x-aether-signature: {sig}")));
            seen.push(body);
            let reply = format!("HTTP/1.1 {answer}\r\nConnection: close\r\nContent-Length: 0\r\n\r\n");
            c.write_all(reply.as_bytes()).await.unwrap();
        }
        assert_eq!(seen, ["{\"n\":1}", "{\"n\":2}", "{\"n\":1}"], "a failing report goes to the back");
        for _ in 0..100 {
            if store.next_report(None).unwrap().is_none() {
                break;
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        assert_eq!(store.next_report(None).unwrap(), None);
        loop_.abort();
    }

    /// The restore drill: a gateway with an account, a photo, a queued message, a call link and a suspension is backed
    /// up and lost; the one started from the backup serves all of it, to the same access token.
    #[allow(clippy::unwrap_used)]
    #[tokio::test]
    async fn a_lost_gateway_comes_back_from_its_backup() {
        use crate::{backup, config, secrets};
        use aether_core::http::{Request, full};
        use aether_core::{Clock, Principal, Router, Ulid, token::key_fingerprint};
        use http_body_util::BodyExt;
        use sha2::{Digest, Sha256};

        async fn call(
            r: &Router,
            method: &str,
            path: &str,
            token: &str,
            body: &[u8],
            h: &[(&str, &str)],
        ) -> (u16, String, Vec<u8>) {
            let mut b =
                http::Request::builder().method(method).uri(path).header("authorization", format!("Bearer {token}"));
            for (k, v) in h {
                b = b.header(*k, *v);
            }
            let req: Request = b.body(full(body.to_vec())).unwrap();
            let resp = r.dispatch(req).await;
            let location = resp.headers().get("location").map(|v| v.to_str().unwrap().to_owned()).unwrap_or_default();
            let status = resp.status().as_u16();
            (status, location, resp.into_body().collect().await.unwrap().to_bytes().to_vec())
        }
        let start = |data: &std::path::Path| {
            let dir = data.to_string_lossy().into_owned();
            let mut cfg = config::load_from(|k| match k {
                "AETHER_DATA_DIR" => dir.clone(),
                "AETHER_LIVEKIT_URL" => "wss://lk.example".into(),
                "AETHER_LIVEKIT_API_KEY" | "AETHER_LIVEKIT_API_SECRET" => "k".into(),
                "AETHER_DB_MIN_FREE_MIB" => "0".into(),
                _ => String::new(),
            })
            .unwrap();
            secrets::persist_generated(&mut cfg).unwrap();
            let svc = super::build(&cfg, Clock::system()).unwrap();
            let mut router = Router::new();
            svc.routes(&mut router);
            (cfg, svc, router)
        };

        let _ = rustls_graviola::default_provider().install_default();
        let tmp = tempfile::tempdir().unwrap();
        let (live, fresh) = (tmp.path().join("live"), tmp.path().join("fresh"));
        let (cfg, svc, router) = start(&live);
        let mut users = Vec::new();
        for i in 1..=2u8 {
            let id = Ulid::new();
            let device = aether_store::Device { auth_key: vec![i; 32], registration_id: 1, ..Default::default() };
            let user = aether_store::User { id, phone_hash: Some(vec![i; 32]), ..Default::default() };
            let reg = aether_store::Registration {
                user,
                identity_key: vec![i; 32],
                identity_agreement: None,
                primary: device,
            };
            svc.store.register(reg).await.unwrap();
            users.push(id);
        }
        let (ada, eve) = (users[0], users[1]);
        let tokens = aether_core::Tokens::new(&cfg.jwt_seed, cfg.jwt_issuer.clone(), cfg.access_ttl, Clock::system());
        let token = tokens.issue(Principal { user_id: ada, device_id: 1 }, &key_fingerprint(&[1; 32]));

        let photo = vec![42u8; 70_000];
        let media_id = |url: &str| url["/v1/media/".len()..].split('?').next().unwrap().to_owned();
        let upload = |r: Router, t: String, photo: Vec<u8>| async move {
            let len = photo.len().to_string();
            let tus = ("tus-resumable", "1.0.0");
            let (s, location, _) =
                call(&r, "POST", "/v1/media/uploads", &t, b"", &[tus, ("upload-length", &len)]).await;
            assert_eq!(s, 201);
            let path = location[location.find("/v1/").unwrap()..].to_owned();
            for (i, chunk) in photo.chunks(65_536).enumerate() {
                let offset = (i * 65_536).to_string();
                let sum = format!("sha256 {}", aether_core::b64::encode(&Sha256::digest(chunk)));
                let octets = ("content-type", "application/offset+octet-stream");
                let h = [tus, octets, ("upload-offset", offset.as_str()), ("upload-checksum", sum.as_str())];
                assert_eq!(call(&r, "PATCH", &path, &t, chunk, &h).await.0, 204);
            }
            // The signed download link handed out before the loss must outlive it.
            let sign = format!("{}/url", path.replace("/uploads", ""));
            let (_, _, body) = call(&r, "POST", &sign, &t, b"", &[]).await;
            let url = serde_json::from_slice::<serde_json::Value>(&body).unwrap()["url"].as_str().unwrap().to_owned();
            let path = url[url.find("/v1/").unwrap()..].to_owned();
            (r, path)
        };
        let (router, kept) = upload(router, token.clone(), photo.clone()).await;
        let (router, deleted_later) = upload(router, token.clone(), photo.clone()).await;
        assert_eq!(call(&router, "PUT", "/v1/backup/objects/manifest", &token, b"sealed", &[]).await.0, 204);
        let (s, _, link) = call(&router, "POST", "/v1/calls/links", &token, b"{\"video\":true}", &[]).await;
        assert_eq!(s, 201);
        let link: serde_json::Value = serde_json::from_slice(&link).unwrap();
        let link = format!("/v1/calls/links/{}", link["token"].as_str().unwrap());
        let mail = aether_store::Envelope {
            user_id: ada,
            device_id: 1,
            message_id: Ulid::new(),
            payload: bytes::Bytes::from_static(b"ciphertext"),
            ..Default::default()
        };
        svc.store.enqueue(vec![mail.clone()]).await.unwrap();
        svc.store.set_suspension(eve, None, 1).await.unwrap();
        svc.store.set_suspension(eve, Some(0), 2).await.unwrap();

        // Two backups: a photo deleted between them is only in the second run's trash, and the first needs it.
        let dir = tmp.path().join("backup");
        let plan = backup::Plan { dir: dir.clone(), data_dir: live.clone(), keep: 7, key: Some([9; 32]) };
        backup::run_once(&svc.store, &plan, 1_798_394_101).unwrap();
        let gone = Ulid::parse(&media_id(&deleted_later)).unwrap();
        svc.store.delete_media(gone).await.unwrap();
        std::fs::remove_dir_all(live.join("blobs/media").join(gone.to_string())).unwrap();
        backup::run_once(&svc.store, &plan, 1_798_480_501).unwrap();
        svc.store.close().await.unwrap();
        drop((svc, router));
        std::fs::remove_dir_all(&live).unwrap();

        assert!(backup::restore(&dir, &fresh, None, None).is_err(), "a sealed snapshot needs its key");
        let r = backup::restore(&dir, &fresh, Some("20261227T175501Z"), Some(&[9; 32])).unwrap();
        assert_eq!((r.blobs, r.chunks, r.missing), (5, 4, 0));
        assert!(backup::restore(&dir, &fresh, None, Some(&[9; 32])).is_err(), "never over an existing database");
        let (_, svc, router) = start(&fresh);
        for path in [&kept, &deleted_later] {
            let (s, _, got) = call(&router, "GET", path, &token, b"", &[]).await;
            assert_eq!((s, got == photo), (200, true));
        }
        assert_eq!(call(&router, "GET", "/v1/backup/objects/manifest", &token, b"", &[]).await.2, b"sealed");
        assert_eq!(call(&router, "GET", &link, &token, b"", &[]).await.0, 200);
        let pending = svc.store.pending(ada, 1, 0, Clock::system().now_ms(), 10).unwrap();
        assert_eq!((pending.len(), &pending[0].payload), (1, &mail.payload));
        assert!(svc.store.suspended(&eve).unwrap());

        // The newest snapshot no longer knows the deleted photo; a chunk lost from the backup is reported.
        std::fs::remove_file(dir.join("blobs").join(format!("media/{}/1", media_id(&kept)))).unwrap();
        let r = backup::restore(&dir, &tmp.path().join("third"), None, Some(&[9; 32])).unwrap();
        assert_eq!((r.stamp.as_str(), r.chunks, r.missing), ("20261228T175501Z", 2, 1));
    }
}
