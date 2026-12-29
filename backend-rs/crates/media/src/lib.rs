//! Media and backup objects (contract 04 §1–§2): tus 1.0.0 resumable uploads in fixed 64 KiB chunks, HMAC-signed
//! ranged downloads that re-verify every chunk digest, and the per-account encrypted backup namespace — all on the
//! local filesystem ([`blobs`]) with metadata in the embedded store.
//!
//! Memory posture: uploads hold at most one 64 KiB chunk per request; downloads and backup reads stream 64 KiB at
//! a time through a 2-slot channel; backup writes stream to a temporary file. Nothing scales with object size.

mod backup;
pub mod blobs;
pub mod body;
mod checkpoint;
mod download;
pub mod httpdate;
pub mod serve;
pub mod signer;
mod tus;

use aether_auth::{AccountPurger, BoxFuture};
use aether_core::http::{ApiError, Request, Response};
use aether_core::{Authenticator, Clock, Principal, Router, Ulid};
use aether_store::Store;
use blobs::Blobs;
use signer::Signer;
use std::sync::Arc;
use std::time::Duration;

/// Fixed upload/storage chunk (one tus PATCH = one chunk).
pub const CHUNK_SIZE: usize = 64 << 10;
/// Largest media object (2 GiB of ciphertext).
pub const MAX_UPLOAD_SIZE: i64 = 2 << 30;
/// Media retention after creation.
pub const RETENTION_MS: i64 = 30 * 24 * 3600 * 1000;
/// Expired uploads removed per store read by the reaper.
const REAP_BATCH: usize = 256;
/// Largest backup object.
pub const MAX_BACKUP_OBJECT: u64 = 5 << 20;

/// Static configuration.
#[derive(Debug, Clone)]
pub struct MediaConfig {
    /// Origin used in tus `Location` and signed URLs (no trailing slash).
    pub public_url: String,
    /// HMAC key for download URLs (≥ 32 bytes).
    pub url_key: Vec<u8>,
    /// Signed-URL lifetime.
    pub url_ttl: Duration,
}

/// The media + backup service.
pub struct MediaService {
    store: Store,
    blobs: Arc<Blobs>,
    authn: Authenticator,
    clock: Clock,
    signer: Signer,
    public_url: String,
    /// Serialises PATCHes per upload (contract G-M2: blob and row stay consistent under racing retries).
    patch_locks: Box<[tokio::sync::Mutex<()>]>,
    /// Bytes of backup objects one account may keep (0 = unlimited).
    backup_quota: std::sync::atomic::AtomicU64,
}

/// Default [`MediaService::set_backup_quota`]: 2 GiB per account.
pub const DEFAULT_BACKUP_QUOTA: u64 = 2 << 30;

impl MediaService {
    pub fn new(store: Store, blobs: Arc<Blobs>, authn: Authenticator, clock: Clock, cfg: MediaConfig) -> Arc<Self> {
        Arc::new(MediaService {
            store,
            blobs,
            authn,
            clock,
            signer: Signer::new(cfg.url_key, cfg.url_ttl.as_secs() as i64),
            public_url: cfg.public_url.trim_end_matches('/').to_owned(),
            patch_locks: (0..64).map(|_| tokio::sync::Mutex::new(())).collect(),
            backup_quota: std::sync::atomic::AtomicU64::new(DEFAULT_BACKUP_QUOTA),
        })
    }

    /// Bytes of backup objects one account may keep; a PUT that would pass it gets 413 `quota_exceeded` (a
    /// replaced object's old size does not count). 0 removes the limit.
    pub fn set_backup_quota(&self, bytes: u64) {
        self.backup_quota.store(bytes, std::sync::atomic::Ordering::Relaxed);
    }

    fn now(&self) -> i64 {
        self.clock.now_ms()
    }

    fn principal(&self, req: &Request) -> Result<Principal, Response> {
        self.authn.require(req).map_err(ApiError::into_response)
    }

    fn patch_lock(&self, id: &Ulid) -> &tokio::sync::Mutex<()> {
        &self.patch_locks[usize::from(id.0[15]) % self.patch_locks.len()]
    }

    /// Deletes one upload's chunk files, then its rows; returns the number of chunk files removed.
    async fn remove_upload(&self, id: Ulid) -> Result<u64, String> {
        let _guard = self.patch_lock(&id).lock().await;
        let chunks = match self.store.chunks(id) {
            Ok(c) => c,
            Err(aether_store::StoreError::NotFound) => return Ok(0),
            Err(e) => return Err(e.to_string()),
        };
        let mut paths: Vec<_> = chunks.iter().filter_map(|c| self.blobs.path(&c.object_key).ok()).collect();
        let n = paths.len() as u64;
        paths.push(self.blobs.path(&checkpoint::key(id)).map_err(|e| e.to_string())?);
        let blobs = self.blobs.clone();
        blobs::blocking(move || blobs.remove_all(&paths)).await.map_err(|e| e.to_string())?;
        match self.store.delete_media(id).await {
            Ok(()) | Err(aether_store::StoreError::NotFound) => Ok(n),
            Err(e) => Err(e.to_string()),
        }
    }

    /// Deletes up to `batch` expired uploads with their chunk files; returns how many uploads went. An expired
    /// upload is never served again (410), so without this its bytes would stay on disk for good.
    pub async fn reap_expired(&self, batch: usize) -> Result<usize, String> {
        let now = self.now();
        let ids = self.store.expired_media(now, now - RETENTION_MS, batch).map_err(|e| e.to_string())?;
        for id in &ids {
            self.remove_upload(*id).await?;
        }
        Ok(ids.len())
    }

    /// Runs [`Self::reap_expired`] every `interval`, in bounded batches until nothing expired is left.
    pub async fn reap_periodically(self: Arc<Self>, interval: std::time::Duration) {
        let mut tick = tokio::time::interval(interval);
        tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        loop {
            tick.tick().await;
            let mut total = 0;
            loop {
                match self.reap_expired(REAP_BATCH).await {
                    Ok(n) => {
                        total += n;
                        if n < REAP_BATCH {
                            break;
                        }
                    }
                    Err(e) => {
                        tracing::warn!(error = %e, "media: expired uploads not removed");
                        break;
                    }
                }
                tokio::task::yield_now().await;
            }
            if total > 0 {
                tracing::info!(uploads = total, "media: removed expired uploads");
            }
        }
    }

    /// Deletes every upload of `user` with its chunk files; returns the number of chunk files removed.
    async fn purge_media(&self, user: Ulid) -> Result<u64, String> {
        let mut total = 0;
        for id in self.store.media_owned_by(user).map_err(|e| e.to_string())? {
            total += self.remove_upload(id).await?;
        }
        Ok(total)
    }
}

/// Media IDs with full 80-bit randomness (contract G-M1: neighbours are not guessable), still time-ordered.
fn random_id(now_ms: i64) -> Ulid {
    let mut id = [0u8; 16];
    id[..6].copy_from_slice(&(now_ms as u64).to_be_bytes()[2..]);
    aether_core::rand::fill(&mut id[6..]);
    Ulid(id)
}

/// Erases an account's uploads (account deletion).
pub struct MediaPurger(pub Arc<MediaService>);

impl AccountPurger for MediaPurger {
    fn purge(&self, user: Ulid) -> BoxFuture<'_, Result<u64, String>> {
        Box::pin(self.0.purge_media(user))
    }
}

/// Erases an account's backup namespace (account deletion).
pub struct BackupPurger(pub Arc<MediaService>);

impl AccountPurger for BackupPurger {
    fn purge(&self, user: Ulid) -> BoxFuture<'_, Result<u64, String>> {
        Box::pin(self.0.purge_backup(user))
    }
}

/// Registers the media and backup routes.
pub fn routes(svc: &Arc<MediaService>, r: &mut Router) {
    macro_rules! route {
        ($pattern:literal, $method:ident) => {{
            let s = svc.clone();
            r.route($pattern, move |req, params| s.clone().$method(req, params));
        }};
    }
    route!("OPTIONS /v1/media/uploads", tus_options);
    route!("OPTIONS /v1/media/uploads/{id}", tus_options);
    route!("POST /v1/media/uploads", tus_create);
    route!("HEAD /v1/media/uploads/{id}", tus_head);
    route!("PATCH /v1/media/uploads/{id}", tus_patch);
    route!("DELETE /v1/media/uploads/{id}", tus_delete);
    route!("POST /v1/media/{id}/url", sign_url);
    route!("GET /v1/media/{id}", download);
    route!("PUT /v1/backup/objects/{name...}", backup_put);
    // HEAD first: on equally specific patterns the router keeps the first registered, and a GET pattern also
    // answers HEAD.
    route!("HEAD /v1/backup/objects/{name...}", backup_head);
    route!("GET /v1/backup/objects/{name...}", backup_get);
    route!("DELETE /v1/backup/objects/{name...}", backup_delete);
    route!("GET /v1/backup/list", backup_list);
}
