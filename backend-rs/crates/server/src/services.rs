//! Assembles the services on one store and wires their cross-service hooks.

use crate::config::{self, Config};
use aether_auth::webauthn::RelyingParty;
use aether_auth::{AuthConfig, AuthService, BoxFuture, OtpSender};
use aether_core::token::DeviceAuthKeys;
use aether_core::{Authenticator, Clock, Router, Tokens};
use aether_store::{Store, StoreOptions};
use hmac::{Hmac, KeyInit, Mac};
use sha2::Sha256;
use std::sync::Arc;
use std::time::Duration;

/// Lifetime of a sealed-sender certificate; clients renew well before it ends.
const SENDER_CERTIFICATE_TTL: Duration = Duration::from_secs(24 * 3600);

/// Every service, sharing one store.
pub struct Services {
    pub store: Store,
    pub auth: Arc<AuthService>,
    pub relay: Arc<aether_relay::Relay>,
    pub media: Arc<aether_media::MediaService>,
    pub calls: Arc<aether_calls::CallsService>,
    pub directory: Arc<aether_directory::DirectoryService>,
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
    let media = aether_media::MediaService::new(
        store.clone(),
        Arc::new(blobs),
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
    Ok(Services { store, auth, relay, media, calls, directory, preview, push })
}

impl Services {
    /// Registers every route.
    pub fn routes(&self, router: &mut Router) {
        aether_auth::routes(&self.auth, router);
        aether_relay::routes(&self.relay, router);
        aether_media::routes(&self.media, router);
        aether_calls::routes(&self.calls, router);
        aether_directory::routes(&self.directory, router);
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
    let pusher = aether_push::Pusher::new(aether_push::PusherConfig::default(), transports, on_gone, clock.clone())
        .map_err(|e| format!("push: {e}"))?;
    Ok(Arc::new(PushWaker(pusher)))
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

    fn signature(secret: &[u8], body: &[u8]) -> String {
        let Ok(mut mac) = <Hmac<Sha256> as KeyInit>::new_from_slice(secret) else { return String::new() };
        mac.update(body);
        aether_auth::phone::hex(&mac.finalize().into_bytes())
    }
}

impl OtpSender for OtpWebhook {
    fn send<'a>(&'a self, e164: &'a str, code: &'a str, ttl: Duration) -> BoxFuture<'a, Result<(), String>> {
        Box::pin(async move {
            let body = Self::body(e164, code, ttl);
            let headers = [
                ("content-type", "application/json".to_owned()),
                ("x-aether-signature", Self::signature(&self.secret, &body)),
            ];
            match self.client.post(&self.url, &headers, body).await? {
                s if (200..300).contains(&s) => Ok(()),
                s => Err(format!("webhook answered {s}")),
            }
        })
    }
}

/// Deletes expired auth state and mailbox rows every `interval`, a bounded batch at a time.
pub async fn sweep_periodically(store: Store, clock: Clock, interval: Duration) {
    let mut tick = tokio::time::interval(interval);
    tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    tick.tick().await;
    loop {
        tick.tick().await;
        let s = store.sweep(clock.now_ms(), 10_000).await;
        if s.total() > 0 {
            tracing::debug!(rows = s.total(), "store: swept expired rows");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::OtpWebhook;
    use std::time::Duration;

    #[test]
    fn webhook_go_vector() {
        let body = OtpWebhook::body("+447700900123", "042133", Duration::from_secs(600));
        assert_eq!(body, br#"{"code":"042133","to":"+447700900123","ttl_s":600}"#);
        assert_eq!(
            OtpWebhook::signature(b"webhook-secret-webhook-secret-01", &body),
            "fbb7a4215e18cf156c82173c824abea13bf33a2b3f5ef06efe3256e2202ab21a"
        );
    }
}
