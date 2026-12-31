//! Configuration from `AETHER_*` environment variables.
//!
//! Every variable the Go gateway reads keeps its name, default, parsing rules and validation order (contract 06 §14),
//! so one environment file drives either gateway. Variables that select the Go gateway's external services
//! (`AETHER_DATABASE_URL`, `AETHER_REDIS_*`, `AETHER_S3_*`) are accepted and ignored with a warning: this gateway
//! keeps everything embedded. Variables new to the Rust gateway are listed under "Rust gateway" below.

use aether_core::b64;
use std::net::{IpAddr, SocketAddr};
use std::ops::RangeInclusive;
use std::path::PathBuf;
use std::time::Duration;

/// A configuration error (fatal at startup); the message names the variable like the Go gateway does.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
#[error("{0}")]
pub struct ConfigError(pub String);

/// Durability of storage commits.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Durability {
    /// fsync on every group commit (default).
    Immediate,
    /// Commits reach the OS page cache only; a power cut may lose the last seconds.
    Eventual,
}

/// Resource profile (`AETHER_PROFILE=standard|micro`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Profile {
    /// Default multi-core gateway profile.
    Standard,
    /// Ultra-lean profile for 128–512 MiB VPS nodes and replaceable stealth edge bridges:
    /// single-thread Tokio runtime, 2 MiB redb cache, HTTP/3 off by default, clamped 16 KiB socket
    /// buffers, 4 KiB TLS buffer limit, and a 256 KiB global stealth replay pool.
    Micro,
}

/// Laptop standby wake-lock & battery-guard policy (`AETHER_LAPTOP_STANDBY=auto|on|off`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LaptopStandbyMode {
    /// Activate automatically whenever a system battery is detected (default; inert on desktops/VPS).
    Auto,
    /// Always hold the OS sleep/standby wake lock and run the power supervisor.
    On,
    /// Never hold an OS wake lock or run the battery/suspend guard.
    Off,
}

/// What this process runs.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Role {
    /// The whole gateway (default).
    Gateway,
    /// Only the STUN/TURN relay: no database, no HTTP. Extra boxes in this role carry call media for a gateway
    /// that lists them in `AETHER_TURN_URIS` and shares their `AETHER_TURN_SECRET`.
    Turn,
    /// A live copy of the gateway at `AETHER_REPLICATION_PEER`, ready to be promoted (`docs/REPLICATION.md`).
    Standby,
    /// The third box of a pair that takes over by itself: it only says which gateway may be active.
    Witness,
    /// Replaceable stealth edge bridge (REALITY TLS 1.3 + CDN WebSocket fronting) forwarding to a hidden origin or next hop.
    Bridge,
}

/// Stealth TLS 1.3 REALITY + CDN fronting listener settings.
#[derive(Clone)]
pub struct StealthConfig {
    pub listen: Option<SocketAddr>,
    pub static_secret: [u8; 32],
    pub short_ids: Vec<[u8; 4]>,
    pub cover_snis: Vec<String>,
    pub cover_origin: String,
    pub cdn_path: Option<String>,
    pub bucket_padding: bool,
}

/// Upstream hop target for `AETHER_ROLE=bridge`.
#[derive(Clone)]
pub struct BridgeUpstreamConfig {
    pub addr: String,
    pub pubkey: [u8; 32],
    pub short_id: [u8; 4],
    pub cover_sni: String,
}

/// A pair of gateways, one active and one standby.
#[derive(Clone)]
pub struct Replication {
    /// The other box's own origin.
    pub peer: String,
    /// The third box that decides automatic takeover (`AETHER_WITNESS`); none means an operator decides.
    pub witness: Option<String>,
    /// Shared secret, as configured (base64): the bearer token of every replication request.
    pub secret: String,
    /// PEM file of the certificates to trust instead of the public authorities.
    pub ca: Option<PathBuf>,
}

/// The complete gateway configuration.
// Fields for services not yet wired into the binary are read once their crates land.
#[allow(dead_code)]
#[derive(Clone)]
pub struct Config {
    /// `AETHER_ROLE`: `gateway` (default), `turn` or `standby`.
    pub role: Role,
    /// The other box (`AETHER_REPLICATION_PEER`, `AETHER_REPLICATION_SECRET`, `AETHER_REPLICATION_CA`).
    pub replication: Option<Replication>,
    // ---- Shared with the Go gateway ----
    pub http_addr: SocketAddr,
    pub public_url: String,
    pub tls_cert: Option<String>,
    /// `AETHER_PRIVATE`: answer only requests that carry the connection code's key.
    pub private: bool,
    pub tls_key: Option<String>,
    pub jwt_seed: [u8; 32],
    pub jwt_issuer: String,
    pub access_ttl: Duration,
    pub url_signing_key: Vec<u8>,
    pub media_url_ttl: Duration,
    pub dev_otp: String,
    pub otp_webhook_url: String,
    pub otp_webhook_secret: Option<Vec<u8>>,
    /// Where user reports are handed over (`AETHER_REPORT_WEBHOOK_URL`; empty keeps them queued) and the secret shared
    /// with the moderation service (`AETHER_REPORT_WEBHOOK_SECRET`), which also signs its actions.
    pub report_webhook_url: String,
    pub report_webhook_secret: Option<Vec<u8>>,
    pub phone_pepper: Vec<u8>,
    pub webauthn_rp_id: String,
    pub webauthn_origins: Vec<String>,
    pub android_packages: Vec<String>,
    pub android_cert_sha256: Vec<String>,
    pub turn_secret: String,
    pub turn_uris: Vec<String>,
    pub turn_ttl: Duration,
    pub livekit_url: String,
    pub livekit_api_key: String,
    pub livekit_api_secret: String,
    /// Names of ignored Go-only variables that were set (reported once at startup).
    pub ignored: Vec<&'static str>,
    /// Secrets that were unset and drawn at random; [`crate::secrets::persist_generated`] pins them in the data
    /// directory so a restart does not orphan phone hashes or invalidate every token.
    pub generated: Vec<&'static str>,

    // ---- Rust gateway ----
    /// Directory holding the database file and blobs (`AETHER_DATA_DIR`, default `./data`).
    pub data_dir: PathBuf,
    /// Async worker threads (`AETHER_WORKERS`, default 2).
    pub workers: usize,
    /// Blocking-pool threads for file I/O (`AETHER_BLOCKING_THREADS`, default 4).
    pub blocking_threads: usize,
    /// Storage page cache (`AETHER_DB_CACHE_MB`, default 32).
    pub db_cache_bytes: usize,
    /// `AETHER_DB_DURABILITY` = `immediate` (default) | `eventual`.
    pub db_durability: Durability,
    /// Concurrent TCP connections (`AETHER_MAX_CONNECTIONS`, default 100000).
    pub max_connections: usize,
    /// Concurrent QUIC connections (`AETHER_H3_MAX_CONNECTIONS`, default 40000, at most `AETHER_MAX_CONNECTIONS`).
    /// An idle QUIC session costs about four times a WebSocket one (46 vs 11 KiB); past this cap new QUIC
    /// handshakes are refused and phones fall back to the WebSocket at once, so the memory ceiling holds more phones.
    pub h3_max_connections: usize,
    /// Connections one network (IPv4 address or IPv6 /64) may hold over TCP and QUIC together
    /// (`AETHER_MAX_CONNECTIONS_PER_NETWORK`, default 4096; 0 disables; loopback is exempt).
    pub max_connections_per_network: u32,
    /// Serve HTTP/3 on UDP `http_addr` (`AETHER_HTTP3`, default true).
    pub http3: bool,
    /// Opt in only on dedicated intermittent-link listeners. Affects every H3 connection.
    pub h3_contact_probes: bool,
    /// Offer aether-relay/1 on the application TLS listener. Disabled by default.
    pub direct_tls: bool,
    /// Built-in TURN relay: UDP+TCP listen address (`AETHER_TURN_LISTEN`, e.g. `:3478`; empty disables it).
    pub turn_listen: Option<SocketAddr>,
    /// TURN-over-TLS listen address (`AETHER_TURN_TLS_LISTEN`, e.g. `:5349`; uses the gateway certificate).
    pub turn_tls_listen: Option<SocketAddr>,
    /// TURN realm (`AETHER_TURN_REALM`, default `aether`).
    pub turn_realm: String,
    /// Public IP advertised in relayed addresses (`AETHER_TURN_EXTERNAL_IP`).
    pub turn_external_ip: Option<IpAddr>,
    /// Relay port range (`AETHER_TURN_RELAY_PORTS`, default `49160-49200`).
    pub turn_relay_ports: RangeInclusive<u16>,
    /// FCM service-account JSON path (`AETHER_FCM_CREDENTIALS`; empty disables FCM wake-ups).
    pub fcm_credentials: Option<PathBuf>,
    /// Sealed-sender trust root, an Ed25519 seed (`AETHER_SEALED_SENDER_ROOT`, base64; generated and kept in the
    /// data directory when unset). Clients pin its public key, so it must not change.
    pub sealed_sender_root: [u8; 32],
    /// Sealed-sender server signing key seed, certified by the root (`AETHER_SEALED_SENDER_KEY`; generated likewise).
    pub sealed_sender_key: [u8; 32],
    /// Id of that server key, bumped when it rotates (`AETHER_SEALED_SENDER_KEY_ID`, default 1).
    pub sealed_sender_key_id: u32,
    /// Key-transparency log signing key, an Ed25519 seed (`AETHER_KT_LOG_KEY`; generated and kept like the other
    /// secrets). Clients pin its public key: changing it makes every client reject the log.
    pub kt_log_key: [u8; 32],
    /// Online backups: snapshots, secrets and a blob mirror go here (`AETHER_BACKUP_DIR`; empty disables them).
    pub backup_dir: Option<PathBuf>,
    /// `AETHER_BACKUP_KEY` (standard base64, 32 bytes): seals the database and secrets in each snapshot.
    pub backup_key: Option<[u8; 32]>,
    /// Time between backups (`AETHER_BACKUP_INTERVAL`, Go duration, default `24h`, at least `1m`).
    pub backup_interval: Duration,
    /// Snapshots kept (`AETHER_BACKUP_KEEP`, default 7).
    pub backup_keep: usize,
    /// Relay send budget per device: burst (`AETHER_RELAY_SEND_BURST`, default 2048 frames) and refill
    /// (`AETHER_RELAY_SEND_RATE`, default 64 per second). Sends cost one plus one per fan-out recipient; peer
    /// receipts, presence, prekey requests and call signals cost one.
    pub relay_send_burst: u32,
    pub relay_send_rate: u32,
    /// Window phones spread their reconnects over when the gateway restarts (`AETHER_RESTART_RECONNECT_SPREAD_SECS`,
    /// default 30, at most 600; 0 reconnects at once). Sent to every live session as `SERVER_RESTARTING` on shutdown.
    pub restart_spread: Duration,
    /// Per-device offline mailbox bounds: envelopes (`AETHER_MAILBOX_MAX_ENVELOPES`, default 50 000) and payload
    /// MiB (`AETHER_MAILBOX_MAX_MIB`, default 64). A send whose every recipient device is full is refused with
    /// `MAILBOX_FULL`, so the sender keeps it and retries.
    pub mailbox_max_envelopes: u32,
    pub mailbox_max_bytes: u64,
    /// Disk space kept free under the data directory (`AETHER_DB_MIN_FREE_MIB`, default 256; 0 disables): below
    /// it, registrations, sends, uploads and backups are refused (503 `storage_full`, relay `MAILBOX_FULL`) while
    /// reads, deliveries, acknowledgements and deletions keep working.
    pub db_min_free_bytes: u64,
    /// Compact the database at startup when at least this much of the file is free pages and that is a quarter of
    /// it (`AETHER_DB_COMPACT_MIN_FREE_MIB`, default 64; 0 never compacts). Gives a drained message burst's disk
    /// space back to the file system.
    pub db_compact_min_free_bytes: u64,
    /// SMS spend limits: verification codes per network (IPv4 address or IPv6 /64) per hour
    /// (`AETHER_SMS_PER_NETWORK_HOURLY`, default 10) and per gateway per hour (`AETHER_SMS_HOURLY`, default 1000).
    /// Only codes actually sent by SMS count; loopback peers only count against the gateway limit.
    /// Per-account storage quotas: declared bytes of unexpired media uploads (`AETHER_MEDIA_QUOTA_MIB`, default
    /// 4096) and bytes of backup objects (`AETHER_BACKUP_QUOTA_MIB`, default 2048); 0 disables either.
    pub media_quota_bytes: u64,
    pub backup_quota_bytes: u64,
    pub sms_per_network_hourly: u32,
    pub sms_hourly: u32,
    /// Pre-key bundle fetches an hour per requester and target user (`AETHER_PREKEY_FETCH_PER_TARGET_HOURLY`,
    /// default 20) and per requester (`AETHER_PREKEY_FETCH_HOURLY`, default 600); fetching one's own devices is free.
    pub prekey_fetch_per_target_hourly: u32,
    pub prekey_fetch_hourly: u32,
    /// Plain-HTTP `GET /metrics` listener (`AETHER_METRICS_ADDR`, e.g. `127.0.0.1:9464`; empty disables it).
    pub metrics_addr: Option<SocketAddr>,
    /// Log filter (`AETHER_LOG`, default `info`).
    pub log: String,
    /// Stealth REALITY TLS 1.3 + CDN fronting listener settings.
    pub stealth: StealthConfig,
    /// Upstream hop target when `AETHER_ROLE=bridge`.
    pub bridge_upstream: Option<BridgeUpstreamConfig>,
    /// Resource profile (`AETHER_PROFILE=standard|micro`).
    pub profile: Profile,
    /// Run Tokio on a single-thread `current_thread` reactor (`AETHER_SINGLE_THREAD`).
    pub single_thread: bool,
    /// Per-connection rustls internal buffer limit (`AETHER_TLS_BUFFER_LIMIT_KB`, 0 disables).
    pub tls_buffer_limit: Option<usize>,
    /// Optional TCP `SO_RCVBUF`/`SO_SNDBUF` clamp (`AETHER_SOCKET_BUF_KB`, 0 leaves OS defaults).
    pub socket_buf_bytes: Option<usize>,
    /// Global stealth blackout-resumption replay pool ceiling (`AETHER_STEALTH_REPLAY_POOL_KB`).
    pub stealth_replay_pool_bytes: usize,
    /// Interval for adaptive heap trimming checks (`heap::TRIM_INTERVAL` vs `heap::MICRO_TRIM_INTERVAL`).
    pub heap_trim_interval: Duration,
    /// Laptop standby wake-lock & battery-guard policy (`AETHER_LAPTOP_STANDBY`, default `auto`).
    pub laptop_standby: LaptopStandbyMode,
    /// Minimum DC battery percentage before graceful shutdown (`AETHER_MIN_BATTERY_PCT`, default `20`; `0` disables).
    pub min_battery_pct: u8,
    /// Power/battery polling & suspend-jump check interval (`AETHER_POWER_POLL_SECS`, default `15`, `5..=300`).
    pub power_poll_interval: Duration,
    /// Argon2id join-passcode verifier (`AETHER_JOIN_PASSCODE` / `AETHER_JOIN_PASSCODE_HASH`; off unless one is set).
    pub join_passcode: Option<aether_auth::PasscodeVerifier>,
    /// Auto-open the loopback operator dashboard in the system browser on startup (`AETHER_DASHBOARD_OPEN`).
    pub dashboard_open: bool,
}

impl std::fmt::Debug for Config {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        // Secrets are deliberately omitted.
        f.debug_struct("Config")
            .field("profile", &self.profile)
            .field("single_thread", &self.single_thread)
            .field("laptop_standby", &self.laptop_standby)
            .field("http_addr", &self.http_addr)
            .field("public_url", &self.public_url)
            .field("data_dir", &self.data_dir)
            .field("workers", &self.workers)
            .field("http3", &self.http3)
            .field("direct_tls", &self.direct_tls)
            .field("private", &self.private)
            .field("h3_contact_probes", &self.h3_contact_probes)
            .field("turn_listen", &self.turn_listen)
            .finish_non_exhaustive()
    }
}

/// Reads the process environment.
#[allow(dead_code)]
pub fn load() -> Result<Config, ConfigError> {
    load_from(|k| std::env::var(k).unwrap_or_default())
}

/// Reads configuration through `get` (tests inject a map).
pub fn load_from(get: impl Fn(&str) -> String) -> Result<Config, ConfigError> {
    let or = |k: &str, def: &str| {
        let v = get(k);
        if v.is_empty() { def.to_owned() } else { v }
    };
    let err = |k: &str, e: String| ConfigError(format!("{k}: {e}"));

    let mut ignored = Vec::new();
    for k in [
        "AETHER_DATABASE_URL",
        "AETHER_REDIS_ADDR",
        "AETHER_REDIS_PASSWORD",
        "AETHER_S3_ENDPOINT",
        "AETHER_S3_ACCESS_KEY",
        "AETHER_S3_SECRET_KEY",
    ] {
        if !get(k).is_empty() {
            ignored.push(k);
        }
    }
    // Validation order follows the Go gateway (first failure wins).
    let s3_ssl = get("AETHER_S3_USE_SSL");
    if !s3_ssl.is_empty() {
        parse_bool(&s3_ssl).map_err(|e| err("AETHER_S3_USE_SSL", e))?;
    }
    let access_ttl = duration_or(&get("AETHER_ACCESS_TTL"), Duration::from_secs(24 * 3600))
        .map_err(|e| err("AETHER_ACCESS_TTL", e))?;
    let media_url_ttl = duration_or(&get("AETHER_MEDIA_URL_TTL"), Duration::from_secs(15 * 60))
        .map_err(|e| err("AETHER_MEDIA_URL_TTL", e))?;
    let turn_ttl =
        duration_or(&get("AETHER_TURN_TTL"), Duration::from_secs(24 * 3600)).map_err(|e| err("AETHER_TURN_TTL", e))?;
    let android_packages = list(&get("AETHER_ANDROID_PACKAGES"));
    let android_cert_sha256 = list(&get("AETHER_ANDROID_CERT_SHA256"));
    if android_packages.is_empty() != android_cert_sha256.is_empty() {
        return Err(ConfigError("AETHER_ANDROID_PACKAGES and AETHER_ANDROID_CERT_SHA256 must be set together".into()));
    }
    let webauthn_rp_id = or("AETHER_WEBAUTHN_RP_ID", "aether.local");
    let webauthn_origins = list(&or("AETHER_WEBAUTHN_ORIGINS", &format!("https://{webauthn_rp_id}")));
    let mut generated = Vec::new();
    for k in [
        "AETHER_PHONE_PEPPER",
        "AETHER_JWT_SEED",
        "AETHER_URL_SIGNING_KEY",
        "AETHER_SEALED_SENDER_ROOT",
        "AETHER_SEALED_SENDER_KEY",
        "AETHER_KT_LOG_KEY",
    ] {
        if get(k).is_empty() {
            generated.push(k);
        }
    }
    let phone_pepper = secret_bytes(&get("AETHER_PHONE_PEPPER")).map_err(|e| err("AETHER_PHONE_PEPPER", e))?;
    let webhook = |url_var: &str, secret_var: &str| -> Result<(String, Option<Vec<u8>>), ConfigError> {
        let (url, secret) = (get(url_var), get(secret_var));
        let secret =
            if secret.is_empty() { None } else { Some(secret_bytes(&secret).map_err(|e| err(secret_var, e))?) };
        if !url.is_empty() {
            if secret.is_none() {
                return Err(ConfigError(format!("{secret_var} is required with {url_var}")));
            }
            aether_push::check_webhook_url(&url).map_err(|e| err(url_var, e))?;
        }
        Ok((url, secret))
    };
    let (otp_webhook_url, otp_webhook_secret) = webhook("AETHER_OTP_WEBHOOK_URL", "AETHER_OTP_WEBHOOK_SECRET")?;
    let (report_webhook_url, report_webhook_secret) =
        webhook("AETHER_REPORT_WEBHOOK_URL", "AETHER_REPORT_WEBHOOK_SECRET")?;
    let jwt_seed = seed32(&get("AETHER_JWT_SEED")).map_err(|e| err("AETHER_JWT_SEED", e))?;
    let url_signing_key = secret_bytes(&get("AETHER_URL_SIGNING_KEY")).map_err(|e| err("AETHER_URL_SIGNING_KEY", e))?;
    let tls_cert = Some(get("AETHER_TLS_CERT")).filter(|s| !s.is_empty());
    let tls_key = Some(get("AETHER_TLS_KEY")).filter(|s| !s.is_empty());
    if tls_cert.is_some() != tls_key.is_some() {
        return Err(ConfigError("AETHER_TLS_CERT and AETHER_TLS_KEY must be set together".into()));
    }
    let livekit_api_key = get("AETHER_LIVEKIT_API_KEY");
    let livekit_api_secret = get("AETHER_LIVEKIT_API_SECRET");
    if livekit_api_key.is_empty() != livekit_api_secret.is_empty() {
        return Err(ConfigError("AETHER_LIVEKIT_API_KEY and AETHER_LIVEKIT_API_SECRET must be set together".into()));
    }
    let http_addr = parse_addr(&or("AETHER_HTTP_ADDR", ":8443")).map_err(|e| err("AETHER_HTTP_ADDR", e))?;

    // Rust gateway knobs.
    let profile = match or("AETHER_PROFILE", "standard").as_str() {
        "standard" => Profile::Standard,
        "micro" => Profile::Micro,
        other => return Err(err("AETHER_PROFILE", format!("unknown value {other:?} (standard|micro)"))),
    };
    let is_micro = profile == Profile::Micro;
    let role = match or("AETHER_ROLE", "gateway").as_str() {
        "gateway" => Role::Gateway,
        "turn" => Role::Turn,
        "standby" => Role::Standby,
        "witness" => Role::Witness,
        "bridge" => Role::Bridge,
        other => {
            return Err(err("AETHER_ROLE", format!("unknown value {other:?} (gateway|turn|standby|witness|bridge)")));
        }
    };
    let workers = usize_or(&get("AETHER_WORKERS"), if is_micro || role == Role::Bridge { 1 } else { 2 }, 1, 64)
        .map_err(|e| err("AETHER_WORKERS", e))?;
    let default_single_thread =
        if is_micro || (role == Role::Bridge && get("AETHER_WORKERS").is_empty()) { "true" } else { "false" };
    let single_thread =
        parse_bool(&or("AETHER_SINGLE_THREAD", default_single_thread)).map_err(|e| err("AETHER_SINGLE_THREAD", e))?;
    let blocking_threads = usize_or(&get("AETHER_BLOCKING_THREADS"), if is_micro { 2 } else { 4 }, 1, 512)
        .map_err(|e| err("AETHER_BLOCKING_THREADS", e))?;
    let db_cache_mb = usize_or(&get("AETHER_DB_CACHE_MB"), if is_micro { 2 } else { 32 }, 1, 65_536)
        .map_err(|e| err("AETHER_DB_CACHE_MB", e))?;
    let db_durability = match or("AETHER_DB_DURABILITY", "immediate").as_str() {
        "immediate" => Durability::Immediate,
        "eventual" => Durability::Eventual,
        other => return Err(err("AETHER_DB_DURABILITY", format!("unknown value {other:?} (immediate|eventual)"))),
    };
    let max_connections = usize_or(&get("AETHER_MAX_CONNECTIONS"), 100_000, 16, 10_000_000)
        .map_err(|e| err("AETHER_MAX_CONNECTIONS", e))?;
    let h3_max_connections =
        usize_or(&get("AETHER_H3_MAX_CONNECTIONS"), if is_micro { 4_000 } else { 40_000 }, 16, 10_000_000)
            .map_err(|e| err("AETHER_H3_MAX_CONNECTIONS", e))?
            .min(max_connections);
    let max_connections_per_network =
        usize_or(&get("AETHER_MAX_CONNECTIONS_PER_NETWORK"), crate::peers::DEFAULT_PER_NETWORK as usize, 0, 10_000_000)
            .map_err(|e| err("AETHER_MAX_CONNECTIONS_PER_NETWORK", e))? as u32;
    let http3 =
        parse_bool(&or("AETHER_HTTP3", if is_micro { "false" } else { "true" })).map_err(|e| err("AETHER_HTTP3", e))?;
    let tls_buffer_limit_kb = usize_or(&get("AETHER_TLS_BUFFER_LIMIT_KB"), if is_micro { 8 } else { 0 }, 0, 1024)
        .map_err(|e| err("AETHER_TLS_BUFFER_LIMIT_KB", e))?;
    let tls_buffer_limit = (tls_buffer_limit_kb > 0).then_some(tls_buffer_limit_kb << 10);
    let socket_buf_kb = usize_or(&get("AETHER_SOCKET_BUF_KB"), if is_micro { 16 } else { 0 }, 0, 4096)
        .map_err(|e| err("AETHER_SOCKET_BUF_KB", e))?;
    let socket_buf_bytes = (socket_buf_kb > 0).then_some(socket_buf_kb << 10);
    let stealth_replay_pool_bytes =
        usize_or(&get("AETHER_STEALTH_REPLAY_POOL_KB"), if is_micro { 256 } else { 16_384 }, 16, 1 << 20)
            .map_err(|e| err("AETHER_STEALTH_REPLAY_POOL_KB", e))?
            << 10;
    let heap_trim_interval = if is_micro { crate::heap::MICRO_TRIM_INTERVAL } else { crate::heap::TRIM_INTERVAL };
    let backup_dir = Some(get("AETHER_BACKUP_DIR")).filter(|d| !d.is_empty()).map(PathBuf::from);
    let backup_key = match get("AETHER_BACKUP_KEY") {
        v if v.is_empty() => None,
        v => Some(
            b64::decode_std(&v)
                .ok()
                .and_then(|k| <[u8; 32]>::try_from(k).ok())
                .ok_or_else(|| err("AETHER_BACKUP_KEY", "must be 32 bytes of base64".to_owned()))?,
        ),
    };
    let backup_interval = duration_or(&get("AETHER_BACKUP_INTERVAL"), Duration::from_secs(24 * 3600))
        .and_then(|d| if d < Duration::from_secs(60) { Err("must be at least 1m".into()) } else { Ok(d) })
        .map_err(|e| err("AETHER_BACKUP_INTERVAL", e))?;
    let backup_keep = usize_or(&get("AETHER_BACKUP_KEEP"), 7, 1, 1_000).map_err(|e| err("AETHER_BACKUP_KEEP", e))?;
    let relay_send_burst = usize_or(&get("AETHER_RELAY_SEND_BURST"), 2048, 16, 1_000_000)
        .map_err(|e| err("AETHER_RELAY_SEND_BURST", e))? as u32;
    let relay_send_rate = usize_or(&get("AETHER_RELAY_SEND_RATE"), 64, 1, 1_000_000)
        .map_err(|e| err("AETHER_RELAY_SEND_RATE", e))? as u32;
    let restart_spread = usize_or(&get("AETHER_RESTART_RECONNECT_SPREAD_SECS"), 30, 0, 600)
        .map_err(|e| err("AETHER_RESTART_RECONNECT_SPREAD_SECS", e))?;
    let restart_spread = Duration::from_secs(restart_spread as u64);
    let mailbox_max_envelopes = usize_or(&get("AETHER_MAILBOX_MAX_ENVELOPES"), 50_000, 100, 10_000_000)
        .map_err(|e| err("AETHER_MAILBOX_MAX_ENVELOPES", e))? as u32;
    let mailbox_max_bytes = (usize_or(&get("AETHER_MAILBOX_MAX_MIB"), 64, 1, 1 << 20)
        .map_err(|e| err("AETHER_MAILBOX_MAX_MIB", e))? as u64)
        << 20;
    let db_min_free_bytes = (usize_or(&get("AETHER_DB_MIN_FREE_MIB"), 256, 0, 1 << 24)
        .map_err(|e| err("AETHER_DB_MIN_FREE_MIB", e))? as u64)
        << 20;
    let db_compact_min_free_bytes = (usize_or(&get("AETHER_DB_COMPACT_MIN_FREE_MIB"), 64, 0, 1 << 24)
        .map_err(|e| err("AETHER_DB_COMPACT_MIN_FREE_MIB", e))? as u64)
        << 20;
    let mib = |name: &str, def: usize| -> Result<u64, ConfigError> {
        Ok((usize_or(&get(name), def, 0, 1 << 30).map_err(|e| err(name, e))? as u64) << 20)
    };
    let media_quota_bytes = mib("AETHER_MEDIA_QUOTA_MIB", 4096)?;
    let backup_quota_bytes = mib("AETHER_BACKUP_QUOTA_MIB", 2048)?;
    let sms_per_network_hourly = usize_or(&get("AETHER_SMS_PER_NETWORK_HOURLY"), 10, 1, 1_000_000)
        .map_err(|e| err("AETHER_SMS_PER_NETWORK_HOURLY", e))? as u32;
    let sms_hourly =
        usize_or(&get("AETHER_SMS_HOURLY"), 1000, 1, 10_000_000).map_err(|e| err("AETHER_SMS_HOURLY", e))? as u32;
    let prekey_fetch_per_target_hourly = usize_or(&get("AETHER_PREKEY_FETCH_PER_TARGET_HOURLY"), 20, 1, 1_000_000)
        .map_err(|e| err("AETHER_PREKEY_FETCH_PER_TARGET_HOURLY", e))? as u32;
    let prekey_fetch_hourly = usize_or(&get("AETHER_PREKEY_FETCH_HOURLY"), 600, 1, 10_000_000)
        .map_err(|e| err("AETHER_PREKEY_FETCH_HOURLY", e))? as u32;
    let metrics_addr = match get("AETHER_METRICS_ADDR") {
        v if v.is_empty() => None,
        v => Some(parse_addr(&v).map_err(|e| err("AETHER_METRICS_ADDR", e))?),
    };
    let opt_addr = |k: &str| -> Result<Option<SocketAddr>, ConfigError> {
        let v = get(k);
        if v.is_empty() { Ok(None) } else { parse_addr(&v).map(Some).map_err(|e| err(k, e)) }
    };
    let turn_listen = opt_addr("AETHER_TURN_LISTEN")?;
    let turn_tls_listen = opt_addr("AETHER_TURN_TLS_LISTEN")?;
    let turn_external_ip = match get("AETHER_TURN_EXTERNAL_IP") {
        v if v.is_empty() => None,
        v => Some(v.parse::<IpAddr>().map_err(|e| err("AETHER_TURN_EXTERNAL_IP", e.to_string()))?),
    };
    let turn_relay_ports =
        port_range(&or("AETHER_TURN_RELAY_PORTS", "49160-49200")).map_err(|e| err("AETHER_TURN_RELAY_PORTS", e))?;
    let sealed_sender_root =
        seed32(&get("AETHER_SEALED_SENDER_ROOT")).map_err(|e| err("AETHER_SEALED_SENDER_ROOT", e))?;
    let sealed_sender_key = seed32(&get("AETHER_SEALED_SENDER_KEY")).map_err(|e| err("AETHER_SEALED_SENDER_KEY", e))?;
    let kt_log_key = seed32(&get("AETHER_KT_LOG_KEY")).map_err(|e| err("AETHER_KT_LOG_KEY", e))?;
    let sealed_sender_key_id = usize_or(&get("AETHER_SEALED_SENDER_KEY_ID"), 1, 1, i32::MAX as usize)
        .map_err(|e| err("AETHER_SEALED_SENDER_KEY_ID", e))? as u32;
    let turn_secret = get("AETHER_TURN_SECRET");
    if turn_listen.is_some() && turn_secret.is_empty() {
        return Err(ConfigError("AETHER_TURN_SECRET is required with AETHER_TURN_LISTEN".into()));
    }
    if role == Role::Turn && turn_listen.is_none() {
        return Err(ConfigError("AETHER_ROLE=turn needs AETHER_TURN_LISTEN".into()));
    }

    let https = |name: &str| {
        let url = get(name);
        if url.is_empty() || url.starts_with("https://") {
            Ok(Some(url.trim_end_matches('/').to_owned()).filter(|u| !u.is_empty()))
        } else {
            Err(ConfigError(format!("{name} must be an https URL")))
        }
    };
    let (peer, witness) = (https("AETHER_REPLICATION_PEER")?, https("AETHER_WITNESS")?);
    let secret = get("AETHER_REPLICATION_SECRET");
    // The witness talks to nobody; the gateways need their peer.
    let replication = if role == Role::Witness {
        Some(secret).filter(|s| !s.is_empty()).map(|s| (String::new(), s))
    } else {
        match (peer, secret) {
            (None, secret) if secret.is_empty() && witness.is_none() => None,
            (Some(peer), secret) if !secret.is_empty() => Some((peer, secret)),
            _ => {
                return Err(ConfigError(
                    "AETHER_REPLICATION_PEER and AETHER_REPLICATION_SECRET must be set together".into(),
                ));
            }
        }
    };
    let replication = match replication {
        None => None,
        Some((peer, secret)) => {
            secret_bytes(&secret).map_err(|e| err("AETHER_REPLICATION_SECRET", e))?;
            let ca = Some(get("AETHER_REPLICATION_CA")).filter(|s| !s.is_empty()).map(PathBuf::from);
            Some(Replication { peer, witness, secret, ca })
        }
    };
    if role == Role::Witness && replication.is_none() {
        return Err(ConfigError("AETHER_ROLE=witness needs AETHER_REPLICATION_SECRET".into()));
    }
    if role == Role::Standby && replication.is_none() {
        return Err(ConfigError("AETHER_ROLE=standby needs AETHER_REPLICATION_PEER".into()));
    }

    let stealth_listen = opt_addr("AETHER_STEALTH_LISTEN")?;
    let stealth_secret = seed32(&get("AETHER_STEALTH_SECRET")).map_err(|e| err("AETHER_STEALTH_SECRET", e))?;
    let short_id_strs = list(&or("AETHER_STEALTH_SHORT_IDS", "01020304"));
    let mut short_ids = Vec::with_capacity(short_id_strs.len());
    for s in short_id_strs {
        short_ids.push(parse_short_id(&s).map_err(|e| err("AETHER_STEALTH_SHORT_IDS", e))?);
    }
    let cover_snis = list(&get("AETHER_STEALTH_COVER_SNIS"));
    let cover_origin = or("AETHER_STEALTH_COVER_ORIGIN", "127.0.0.1:443");
    let cdn_path = Some(get("AETHER_STEALTH_CDN_PATH")).filter(|s| !s.is_empty());
    let bucket_padding = parse_bool(&or("AETHER_STEALTH_BUCKET_PADDING", "true"))
        .map_err(|e| err("AETHER_STEALTH_BUCKET_PADDING", e))?;
    let stealth = StealthConfig {
        listen: stealth_listen,
        static_secret: stealth_secret,
        short_ids,
        cover_snis,
        cover_origin,
        cdn_path,
        bucket_padding,
    };
    let bridge_upstream = {
        let addr = get("AETHER_BRIDGE_UPSTREAM_ADDR");
        if addr.is_empty() {
            if role == Role::Bridge {
                return Err(ConfigError("AETHER_ROLE=bridge needs AETHER_BRIDGE_UPSTREAM_ADDR".into()));
            }
            None
        } else {
            let pubkey_raw = get("AETHER_BRIDGE_UPSTREAM_PUBKEY");
            let pubkey = seed32_required(&pubkey_raw).map_err(|e| err("AETHER_BRIDGE_UPSTREAM_PUBKEY", e))?;
            let short_id = parse_short_id(&or("AETHER_BRIDGE_UPSTREAM_SHORT_ID", "01020304"))
                .map_err(|e| err("AETHER_BRIDGE_UPSTREAM_SHORT_ID", e))?;
            let cover_sni = or("AETHER_BRIDGE_UPSTREAM_SNI", "cdn.jsdelivr.net");
            Some(BridgeUpstreamConfig { addr, pubkey, short_id, cover_sni })
        }
    };
    let laptop_standby = match or("AETHER_LAPTOP_STANDBY", "auto").as_str() {
        "auto" => LaptopStandbyMode::Auto,
        "on" => LaptopStandbyMode::On,
        "off" => LaptopStandbyMode::Off,
        other => return Err(err("AETHER_LAPTOP_STANDBY", format!("unknown value {other:?} (auto|on|off)"))),
    };
    let min_battery_pct =
        usize_or(&get("AETHER_MIN_BATTERY_PCT"), 20, 0, 95).map_err(|e| err("AETHER_MIN_BATTERY_PCT", e))? as u8;
    let power_poll_secs =
        usize_or(&get("AETHER_POWER_POLL_SECS"), 15, 5, 300).map_err(|e| err("AETHER_POWER_POLL_SECS", e))?;
    let power_poll_interval = Duration::from_secs(power_poll_secs as u64);
    let join_passcode = match (get("AETHER_JOIN_PASSCODE_HASH"), get("AETHER_JOIN_PASSCODE")) {
        (hash, _) if !hash.trim().is_empty() => {
            Some(aether_auth::PasscodeVerifier::parse_phc(&hash).map_err(|e| err("AETHER_JOIN_PASSCODE_HASH", e))?)
        }
        (_, raw) if !raw.trim().is_empty() => match raw.trim().to_ascii_lowercase().as_str() {
            "off" | "disabled" | "none" => None,
            _ => Some(aether_auth::PasscodeVerifier::from_plaintext(&raw).map_err(|e| err("AETHER_JOIN_PASSCODE", e))?),
        },
        _ => None,
    };
    let dashboard_open =
        parse_bool(&or("AETHER_DASHBOARD_OPEN", "false")).map_err(|e| err("AETHER_DASHBOARD_OPEN", e))?;

    let private = parse_bool(&or("AETHER_PRIVATE", "false")).map_err(|e| err("AETHER_PRIVATE", e))?;
    // A private gateway has no address of its own to put in a link: phones reach it by whatever their connection code
    // says, so links are left relative and the phone resolves them against the address it is using.
    let public_url = or("AETHER_PUBLIC_URL", if private { "" } else { "https://localhost:8443" });

    Ok(Config {
        role,
        replication,
        http_addr,
        public_url: public_url.trim_end_matches('/').to_owned(),
        private,
        tls_cert,
        tls_key,
        jwt_seed,
        jwt_issuer: or("AETHER_JWT_ISSUER", "aether-gateway"),
        access_ttl,
        url_signing_key,
        media_url_ttl,
        dev_otp: get("AETHER_DEV_OTP"),
        otp_webhook_url,
        otp_webhook_secret,
        report_webhook_url,
        report_webhook_secret,
        phone_pepper,
        webauthn_rp_id,
        webauthn_origins,
        android_packages,
        android_cert_sha256,
        turn_secret,
        turn_uris: list(&get("AETHER_TURN_URIS")),
        turn_ttl,
        livekit_url: get("AETHER_LIVEKIT_URL"),
        livekit_api_key,
        livekit_api_secret,
        ignored,
        generated,
        sealed_sender_root,
        sealed_sender_key,
        sealed_sender_key_id,
        kt_log_key,
        data_dir: PathBuf::from(or("AETHER_DATA_DIR", "./data")),
        workers,
        blocking_threads,
        db_cache_bytes: db_cache_mb << 20,
        db_durability,
        max_connections,
        h3_max_connections,
        max_connections_per_network,
        http3,
        direct_tls: parse_bool(&or("AETHER_DIRECT_TLS", "false")).map_err(|e| err("AETHER_DIRECT_TLS", e))?,
        h3_contact_probes: parse_bool(&or("AETHER_H3_CONTACT_PROBES", "false"))
            .map_err(|e| err("AETHER_H3_CONTACT_PROBES", e))?,
        turn_listen,
        turn_tls_listen,
        turn_realm: or("AETHER_TURN_REALM", "aether"),
        turn_external_ip,
        turn_relay_ports,
        fcm_credentials: Some(get("AETHER_FCM_CREDENTIALS")).filter(|s| !s.is_empty()).map(PathBuf::from),
        backup_dir,
        backup_key,
        backup_interval,
        backup_keep,
        metrics_addr,
        relay_send_burst,
        relay_send_rate,
        restart_spread,
        mailbox_max_envelopes,
        mailbox_max_bytes,
        db_min_free_bytes,
        db_compact_min_free_bytes,
        sms_per_network_hourly,
        sms_hourly,
        prekey_fetch_per_target_hourly,
        prekey_fetch_hourly,
        media_quota_bytes,
        backup_quota_bytes,
        log: or("AETHER_LOG", "info"),
        stealth,
        bridge_upstream,
        profile,
        single_thread,
        tls_buffer_limit,
        socket_buf_bytes,
        stealth_replay_pool_bytes,
        heap_trim_interval,
        laptop_standby,
        min_battery_pct,
        power_poll_interval,
        join_passcode,
        dashboard_open,
    })
}

fn parse_short_id(s: &str) -> Result<[u8; 4], String> {
    if s.len() != 8 {
        return Err("short_id must be 8 hex chars".into());
    }
    let mut out = [0u8; 4];
    for (i, slot) in out.iter_mut().enumerate() {
        *slot = u8::from_str_radix(&s[i * 2..i * 2 + 2], 16).map_err(|_| "invalid hex in short_id".to_owned())?;
    }
    Ok(out)
}

fn seed32_required(v: &str) -> Result<[u8; 32], String> {
    if v.is_empty() {
        return Err("must be set".into());
    }
    let k = b64::decode_std(v)
        .or_else(|_| base64::Engine::decode(&base64::engine::general_purpose::URL_SAFE_NO_PAD, v))
        .map_err(|e| e.to_string())?;
    <[u8; 32]>::try_from(k.as_slice()).map_err(|_| "must be 32 bytes".to_owned())
}

/// Go `list`: split on commas, trim, drop empty items.
fn list(v: &str) -> Vec<String> {
    v.split(',').map(str::trim).filter(|s| !s.is_empty()).map(str::to_owned).collect()
}

/// Go `strconv.ParseBool`.
fn parse_bool(v: &str) -> Result<bool, String> {
    match v {
        "1" | "t" | "T" | "TRUE" | "true" | "True" => Ok(true),
        "0" | "f" | "F" | "FALSE" | "false" | "False" => Ok(false),
        _ => Err(format!("strconv.ParseBool: parsing {v:?}: invalid syntax")),
    }
}

fn duration_or(v: &str, def: Duration) -> Result<Duration, String> {
    if v.is_empty() {
        return Ok(def);
    }
    let d = parse_go_duration(v)?;
    if d.is_zero() {
        return Err("must be positive".into());
    }
    Ok(d)
}

/// Go `time.ParseDuration` for non-negative values: `[0-9.]+(ns|us|µs|ms|s|m|h)` repeated, or `0`.
pub fn parse_go_duration(s: &str) -> Result<Duration, String> {
    let bad = || format!("time: invalid duration {s:?}");
    let body = s.strip_prefix('+').unwrap_or(s);
    if body.starts_with('-') {
        return Err("must be positive".into());
    }
    if body == "0" {
        return Ok(Duration::ZERO);
    }
    if body.is_empty() {
        return Err(bad());
    }
    let mut total_ns: f64 = 0.0;
    let mut rest = body;
    while !rest.is_empty() {
        let num_len = rest
            .find(|c: char| !(c.is_ascii_digit() || c == '.'))
            .ok_or_else(|| format!("time: missing unit in duration {s:?}"))?;
        if num_len == 0 {
            return Err(bad());
        }
        let num: f64 = rest[..num_len].parse().map_err(|_| bad())?;
        rest = &rest[num_len..];
        let unit_len = rest.find(|c: char| c.is_ascii_digit() || c == '.').unwrap_or(rest.len());
        let unit = match &rest[..unit_len] {
            "ns" => 1.0,
            "us" | "µs" | "μs" => 1e3,
            "ms" => 1e6,
            "s" => 1e9,
            "m" => 60e9,
            "h" => 3600e9,
            "" => return Err(format!("time: missing unit in duration {s:?}")),
            u => return Err(format!("time: unknown unit {u:?} in duration {s:?}")),
        };
        total_ns += num * unit;
        rest = &rest[unit_len..];
    }
    if !total_ns.is_finite() || total_ns > 9.2e18 {
        return Err(bad());
    }
    Ok(Duration::from_nanos(total_ns as u64))
}

/// Go `secretBytes`: empty ⇒ 32 random bytes; else padded standard base64 of at least 32 bytes.
fn secret_bytes(v: &str) -> Result<Vec<u8>, String> {
    if v.is_empty() {
        return Ok(aether_core::rand::bytes::<32>().to_vec());
    }
    let k = b64::decode_std(v).map_err(|e| e.to_string())?;
    if k.len() < 32 {
        return Err("must be at least 32 bytes".into());
    }
    Ok(k)
}

fn seed32(v: &str) -> Result<[u8; 32], String> {
    if v.is_empty() {
        return Ok(aether_core::rand::bytes::<32>());
    }
    let k = b64::decode_std(v).map_err(|e| e.to_string())?;
    <[u8; 32]>::try_from(k.as_slice()).map_err(|_| "seed must be 32 bytes".to_owned())
}

/// Parses Go-style listen addresses: `:8443`, `0.0.0.0:8443`, `[::]:8443`.
fn parse_addr(v: &str) -> Result<SocketAddr, String> {
    if let Some(port) = v.strip_prefix(':') {
        let port: u16 = port.parse().map_err(|_| format!("invalid port in {v:?}"))?;
        return Ok(SocketAddr::from(([0, 0, 0, 0, 0, 0, 0, 0], port)));
    }
    v.parse().map_err(|_| format!("invalid address {v:?}"))
}

fn usize_or(v: &str, def: usize, min: usize, max: usize) -> Result<usize, String> {
    if v.is_empty() {
        return Ok(def);
    }
    let n: usize = v.parse().map_err(|_| format!("not a number: {v:?}"))?;
    if !(min..=max).contains(&n) {
        return Err(format!("must be between {min} and {max}"));
    }
    Ok(n)
}

fn port_range(v: &str) -> Result<RangeInclusive<u16>, String> {
    let (a, b) = v.split_once('-').ok_or_else(|| format!("expected LOW-HIGH, got {v:?}"))?;
    let (a, b): (u16, u16) =
        (a.trim().parse().map_err(|_| "bad low port")?, b.trim().parse().map_err(|_| "bad high port")?);
    if a == 0 || a > b {
        return Err(format!("invalid range {v:?}"));
    }
    Ok(a..=b)
}

#[cfg(test)]
mod example_tests {
    #![allow(clippy::unwrap_used)]

    /// `deploy/aether.env.example` with its blanks filled in is a configuration the gateway starts with.
    #[test]
    fn the_example_environment_file_loads() {
        let secret = aether_core::b64::encode(&[7; 32]);
        let vars: std::collections::HashMap<&str, &str> = include_str!("../../../deploy/aether.env.example")
            .lines()
            .filter(|l| !l.starts_with('#'))
            .filter_map(|l| l.split_once('='))
            .collect();
        let cfg = super::load_from(|k| match vars.get(k).copied() {
            Some("") if k == "AETHER_ANDROID_PACKAGES" => "app.example".into(),
            Some("") if k == "AETHER_ANDROID_CERT_SHA256" => "AB".repeat(32),
            Some("") if k == "AETHER_OTP_WEBHOOK_URL" => "http://127.0.0.1:8080/otp".into(),
            Some("") if k == "AETHER_TURN_EXTERNAL_IP" => "203.0.113.1".into(),
            Some("") => secret.clone(),
            v => v.unwrap_or_default().into(),
        })
        .unwrap();
        assert_eq!(cfg.http_addr.port(), 443);
        assert!(cfg.tls_cert.is_some() && cfg.metrics_addr.unwrap().ip().is_loopback());
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;

    #[test]
    fn passcode_sign_up_is_off_until_a_code_is_set() {
        assert!(load(&[]).expect("config").join_passcode.is_none());
        let set = load(&[("AETHER_JOIN_PASSCODE", "731904")]).expect("config");
        assert!(set.join_passcode.is_some_and(|v| v.verify("731904")));
    }

    fn load(vars: &[(&str, &str)]) -> Result<Config, ConfigError> {
        let m: HashMap<String, String> = vars.iter().map(|(k, v)| ((*k).to_owned(), (*v).to_owned())).collect();
        load_from(|k| m.get(k).cloned().unwrap_or_default())
    }

    #[test]
    fn defaults() {
        let c = load(&[]).unwrap_or_else(|e| panic!("{e}"));
        assert_eq!(c.http_addr.port(), 8443);
        assert_eq!(c.public_url, "https://localhost:8443");
        assert_eq!(c.access_ttl, Duration::from_secs(86_400));
        assert_eq!(c.media_url_ttl, Duration::from_secs(900));
        assert_eq!(c.webauthn_origins, vec!["https://aether.local".to_owned()]);
        assert_eq!(c.jwt_issuer, "aether-gateway");
        assert_eq!(c.workers, 2);
        assert!(c.turn_listen.is_none());
        assert_eq!(c.turn_relay_ports, 49160..=49200);
    }

    #[test]
    fn a_private_gateway_hands_out_relative_links() {
        let c = load(&[("AETHER_PRIVATE", "true")]).unwrap_or_else(|e| panic!("{e}"));
        assert_eq!(c.public_url, "");
        let c = load(&[("AETHER_PRIVATE", "true"), ("AETHER_PUBLIC_URL", "https://chat.example/")])
            .unwrap_or_else(|e| panic!("{e}"));
        assert_eq!(c.public_url, "https://chat.example");
    }

    #[test]
    fn go_validation_messages() {
        let cases: &[(&[(&str, &str)], &str)] = &[
            (&[("AETHER_S3_USE_SSL", "yes")], "AETHER_S3_USE_SSL: strconv.ParseBool: parsing \"yes\": invalid syntax"),
            (&[("AETHER_ACCESS_TTL", "0")], "AETHER_ACCESS_TTL: must be positive"),
            (
                &[("AETHER_ANDROID_PACKAGES", "a")],
                "AETHER_ANDROID_PACKAGES and AETHER_ANDROID_CERT_SHA256 must be set together",
            ),
            (&[("AETHER_PHONE_PEPPER", "AAAA")], "AETHER_PHONE_PEPPER: must be at least 32 bytes"),
            (
                &[("AETHER_OTP_WEBHOOK_URL", "https://x")],
                "AETHER_OTP_WEBHOOK_SECRET is required with AETHER_OTP_WEBHOOK_URL",
            ),
            (&[("AETHER_JWT_SEED", "AAAA")], "AETHER_JWT_SEED: seed must be 32 bytes"),
            (&[("AETHER_TLS_CERT", "c")], "AETHER_TLS_CERT and AETHER_TLS_KEY must be set together"),
            (
                &[("AETHER_LIVEKIT_API_KEY", "k")],
                "AETHER_LIVEKIT_API_KEY and AETHER_LIVEKIT_API_SECRET must be set together",
            ),
        ];
        for (vars, want) in cases {
            assert_eq!(load(vars).err().map(|e| e.0), Some((*want).to_owned()), "{vars:?}");
        }
    }

    #[test]
    fn backup_settings() {
        let off = load(&[]).unwrap_or_else(|e| panic!("{e}"));
        assert!(!off.h3_contact_probes);
        assert!(!off.direct_tls);
        assert!(load(&[("AETHER_DIRECT_TLS", "true")]).unwrap_or_else(|e| panic!("{e}")).direct_tls);
        assert!(load(&[("AETHER_H3_CONTACT_PROBES", "true")]).unwrap_or_else(|e| panic!("{e}")).h3_contact_probes);
        assert!(load(&[("AETHER_H3_CONTACT_PROBES", "maybe")]).is_err());
        assert_eq!((off.max_connections, off.h3_max_connections), (100_000, 40_000));
        let c = load(&[("AETHER_MAX_CONNECTIONS", "1000")]).unwrap_or_else(|e| panic!("{e}"));
        assert_eq!(c.h3_max_connections, 1000, "never above the overall cap");
        let c = load(&[("AETHER_H3_MAX_CONNECTIONS", "500")]).unwrap_or_else(|e| panic!("{e}"));
        assert_eq!(c.h3_max_connections, 500);
        assert_eq!((off.backup_dir, off.backup_interval, off.backup_keep), (None, Duration::from_secs(86_400), 7));
        let on = load(&[
            ("AETHER_BACKUP_DIR", "/srv/backup"),
            ("AETHER_BACKUP_INTERVAL", "6h"),
            ("AETHER_BACKUP_KEEP", "28"),
        ])
        .unwrap_or_else(|e| panic!("{e}"));
        assert_eq!(on.backup_dir.as_deref(), Some(std::path::Path::new("/srv/backup")));
        assert_eq!((on.backup_interval, on.backup_keep), (Duration::from_secs(6 * 3600), 28));
        assert!(load(&[("AETHER_BACKUP_INTERVAL", "30s")]).is_err());
        assert!(load(&[("AETHER_BACKUP_KEEP", "0")]).is_err());
        assert_eq!(off.metrics_addr, None);
        let m = load(&[("AETHER_METRICS_ADDR", "127.0.0.1:9464")]).unwrap_or_else(|e| panic!("{e}"));
        assert_eq!(m.metrics_addr.map(|a| a.port()), Some(9464));
        assert!(load(&[("AETHER_METRICS_ADDR", "nope")]).is_err());
        assert_eq!((off.relay_send_burst, off.relay_send_rate), (2048, 64));
        let r = load(&[("AETHER_RELAY_SEND_BURST", "100"), ("AETHER_RELAY_SEND_RATE", "5")])
            .unwrap_or_else(|e| panic!("{e}"));
        assert_eq!((r.relay_send_burst, r.relay_send_rate), (100, 5));
        assert!(load(&[("AETHER_RELAY_SEND_RATE", "0")]).is_err());
        assert_eq!(off.restart_spread, Duration::from_secs(30));
        let r = load(&[("AETHER_RESTART_RECONNECT_SPREAD_SECS", "0")]).unwrap_or_else(|e| panic!("{e}"));
        assert_eq!(r.restart_spread, Duration::ZERO);
        assert!(load(&[("AETHER_RESTART_RECONNECT_SPREAD_SECS", "601")]).is_err());
        assert_eq!((off.mailbox_max_envelopes, off.mailbox_max_bytes), (50_000, 64 << 20));
        let q = load(&[("AETHER_MAILBOX_MAX_ENVELOPES", "1000"), ("AETHER_MAILBOX_MAX_MIB", "8")])
            .unwrap_or_else(|e| panic!("{e}"));
        assert_eq!((q.mailbox_max_envelopes, q.mailbox_max_bytes), (1000, 8 << 20));
        assert!(load(&[("AETHER_MAILBOX_MAX_ENVELOPES", "10")]).is_err());
        assert!(load(&[("AETHER_MAILBOX_MAX_MIB", "0")]).is_err());
        assert_eq!(off.db_min_free_bytes, 256 << 20);
        let z = load(&[("AETHER_DB_MIN_FREE_MIB", "0")]).unwrap_or_else(|e| panic!("{e}"));
        assert_eq!(z.db_min_free_bytes, 0);
        assert_eq!(off.db_compact_min_free_bytes, 64 << 20);
        let c = load(&[("AETHER_DB_COMPACT_MIN_FREE_MIB", "0")]).unwrap_or_else(|e| panic!("{e}"));
        assert_eq!(c.db_compact_min_free_bytes, 0);
        assert_eq!((off.sms_per_network_hourly, off.sms_hourly), (10, 1000));
        let sms = load(&[("AETHER_SMS_PER_NETWORK_HOURLY", "4"), ("AETHER_SMS_HOURLY", "50")])
            .unwrap_or_else(|e| panic!("{e}"));
        assert_eq!((sms.sms_per_network_hourly, sms.sms_hourly), (4, 50));
        assert!(load(&[("AETHER_SMS_HOURLY", "0")]).is_err());
        assert_eq!((off.prekey_fetch_per_target_hourly, off.prekey_fetch_hourly), (20, 600));
        let f = load(&[("AETHER_PREKEY_FETCH_PER_TARGET_HOURLY", "5"), ("AETHER_PREKEY_FETCH_HOURLY", "50")])
            .unwrap_or_else(|e| panic!("{e}"));
        assert_eq!((f.prekey_fetch_per_target_hourly, f.prekey_fetch_hourly), (5, 50));
        assert!(load(&[("AETHER_PREKEY_FETCH_HOURLY", "0")]).is_err());
        assert_eq!((off.media_quota_bytes, off.backup_quota_bytes), (4 << 30, 2 << 30));
        let q = load(&[("AETHER_MEDIA_QUOTA_MIB", "0"), ("AETHER_BACKUP_QUOTA_MIB", "10")])
            .unwrap_or_else(|e| panic!("{e}"));
        assert_eq!((q.media_quota_bytes, q.backup_quota_bytes), (0, 10 << 20));
    }

    #[test]
    fn jwt_seed_vector() {
        let c = load(&[("AETHER_JWT_SEED", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")])
            .unwrap_or_else(|e| panic!("{e}"));
        assert_eq!(c.jwt_seed, [0u8; 32]);
    }

    #[test]
    fn go_durations() {
        assert_eq!(parse_go_duration("1h30m"), Ok(Duration::from_secs(5400)));
        assert_eq!(parse_go_duration("1.5h"), Ok(Duration::from_secs(5400)));
        assert_eq!(parse_go_duration("300ms"), Ok(Duration::from_millis(300)));
        assert_eq!(parse_go_duration("90s"), Ok(Duration::from_secs(90)));
        assert!(parse_go_duration("10").is_err());
        assert!(parse_go_duration("1d").is_err());
        assert!(parse_go_duration("").is_err());
    }

    #[test]
    fn listen_addresses_and_ignored_vars() {
        let c = load(&[("AETHER_HTTP_ADDR", "127.0.0.1:9443"), ("AETHER_DATABASE_URL", "postgres://x")])
            .unwrap_or_else(|e| panic!("{e}"));
        assert_eq!(c.http_addr, "127.0.0.1:9443".parse().unwrap_or(c.http_addr));
        assert_eq!(c.ignored, vec!["AETHER_DATABASE_URL"]);
        assert!(load(&[("AETHER_TURN_LISTEN", ":3478")]).is_err(), "TURN needs a secret");
        assert_eq!(c.role, Role::Gateway);
        assert!(load(&[("AETHER_ROLE", "turn")]).is_err(), "a TURN node needs a listener");
        assert!(load(&[("AETHER_ROLE", "edge")]).is_err());
        let t = load(&[("AETHER_ROLE", "turn"), ("AETHER_TURN_LISTEN", "0.0.0.0:3478"), ("AETHER_TURN_SECRET", "s")])
            .unwrap_or_else(|e| panic!("{e}"));
        assert_eq!(t.role, Role::Turn);
    }

    #[test]
    fn laptop_standby_settings() {
        let def = load(&[]).unwrap_or_else(|e| panic!("{e}"));
        assert_eq!(def.laptop_standby, LaptopStandbyMode::Auto);
        assert_eq!(def.min_battery_pct, 20);
        assert_eq!(def.power_poll_interval, Duration::from_secs(15));

        let on =
            load(&[("AETHER_LAPTOP_STANDBY", "on"), ("AETHER_MIN_BATTERY_PCT", "0"), ("AETHER_POWER_POLL_SECS", "5")])
                .unwrap_or_else(|e| panic!("{e}"));
        assert_eq!(on.laptop_standby, LaptopStandbyMode::On);
        assert_eq!(on.min_battery_pct, 0);
        assert_eq!(on.power_poll_interval, Duration::from_secs(5));

        let off = load(&[
            ("AETHER_LAPTOP_STANDBY", "off"),
            ("AETHER_MIN_BATTERY_PCT", "95"),
            ("AETHER_POWER_POLL_SECS", "300"),
        ])
        .unwrap_or_else(|e| panic!("{e}"));
        assert_eq!(off.laptop_standby, LaptopStandbyMode::Off);
        assert_eq!(off.min_battery_pct, 95);
        assert_eq!(off.power_poll_interval, Duration::from_secs(300));

        assert!(load(&[("AETHER_LAPTOP_STANDBY", "always")]).is_err());
        assert!(load(&[("AETHER_MIN_BATTERY_PCT", "96")]).is_err());
        assert!(load(&[("AETHER_POWER_POLL_SECS", "4")]).is_err());
        assert!(load(&[("AETHER_POWER_POLL_SECS", "301")]).is_err());
    }
}
