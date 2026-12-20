//! Signed heads of the key-transparency log (gap G13) in the client's `SignedLogHead` format
//! (`core/crypto/.../transparency/KeyTransparency.kt`):
//! `long(epoch) ‖ long(tree_size) ‖ root[32] ‖ long(timestamp_ms) ‖ bytes(sig)` with
//! `sig = Ed25519(str("Aether_KT_LogHead_v1") ‖ long(epoch) ‖ long(tree_size) ‖ root ‖ long(timestamp_ms))`.
//!
//! The epoch *is* the tree size: it grows exactly when the log does, survives restarts without extra state, and one
//! epoch can only ever name one root (the client's equivocation check). A head is re-signed when the log grew or the
//! cached one is older than [`RESIGN_AFTER_MS`], so clients always get a fresh timestamp.

use ed25519_dalek::{Signer, SigningKey};
use std::sync::Mutex;

const TAG: &str = "Aether_KT_LogHead_v1";
/// Heads older than this are re-signed (clients reject heads older than seven days).
pub const RESIGN_AFTER_MS: i64 = 3_600_000;

/// The log's signing key and its newest head.
pub struct KtLog {
    key: SigningKey,
    newest: Mutex<Option<(u64, i64, Vec<u8>)>>,
}

impl KtLog {
    pub fn new(seed: &[u8; 32]) -> KtLog {
        KtLog { key: SigningKey::from_bytes(seed), newest: Mutex::new(None) }
    }

    /// The Ed25519 key clients pin to verify heads.
    pub fn public_key(&self) -> [u8; 32] {
        self.key.verifying_key().to_bytes()
    }

    /// A serialized head for the tree of `size` leaves with `root`, timestamped no earlier than an hour before `now`.
    pub fn head(&self, size: u64, root: &[u8; 32], now_ms: i64) -> Vec<u8> {
        let mut newest = self.newest.lock().unwrap_or_else(|p| p.into_inner());
        match newest.as_ref() {
            Some((s, ts, head)) if *s == size && now_ms - ts < RESIGN_AFTER_MS => head.clone(),
            // A concurrent reader already signed a larger tree: serve this snapshot's head without caching it.
            Some((s, _, _)) if *s > size => self.sign(size, root, now_ms),
            _ => {
                let head = self.sign(size, root, now_ms);
                *newest = Some((size, now_ms, head.clone()));
                head
            }
        }
    }

    fn sign(&self, size: u64, root: &[u8; 32], ts: i64) -> Vec<u8> {
        let epoch = size;
        let mut body = Vec::with_capacity(4 + TAG.len() + 8 + 8 + 32 + 8);
        body.extend_from_slice(&(TAG.len() as u32).to_be_bytes());
        body.extend_from_slice(TAG.as_bytes());
        body.extend_from_slice(&epoch.to_be_bytes());
        body.extend_from_slice(&size.to_be_bytes());
        body.extend_from_slice(root);
        body.extend_from_slice(&ts.to_be_bytes());
        let sig = self.key.sign(&body).to_bytes();
        let mut out = Vec::with_capacity(8 + 8 + 32 + 8 + 4 + 64);
        out.extend_from_slice(&epoch.to_be_bytes());
        out.extend_from_slice(&size.to_be_bytes());
        out.extend_from_slice(root);
        out.extend_from_slice(&ts.to_be_bytes());
        out.extend_from_slice(&(sig.len() as u32).to_be_bytes());
        out.extend_from_slice(&sig);
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use ed25519_dalek::{Signature, VerifyingKey};

    #[test]
    fn heads_verify_and_are_reused_until_the_log_grows_or_ages() {
        let log = KtLog::new(&[3; 32]);
        let key = VerifyingKey::from_bytes(&log.public_key()).unwrap();
        let h = log.head(5, &[9; 32], 1_000);
        assert_eq!(h.len(), 8 + 8 + 32 + 8 + 4 + 64);
        assert_eq!(&h[..8], &5u64.to_be_bytes(), "epoch is the tree size");
        let mut body = [&(TAG.len() as u32).to_be_bytes()[..], TAG.as_bytes()].concat();
        body.extend_from_slice(&h[..56]);
        key.verify_strict(&body, &Signature::from_slice(&h[60..]).unwrap()).unwrap();

        assert_eq!(log.head(5, &[9; 32], 2_000), h, "same tree, fresh enough: cached");
        assert_ne!(log.head(5, &[9; 32], 1_000 + RESIGN_AFTER_MS), h, "re-signed with a new timestamp");
        let grown = log.head(6, &[8; 32], 3_000);
        assert_eq!(&grown[..8], &6u64.to_be_bytes());
        let older = log.head(5, &[9; 32], 3_000);
        assert_eq!(&older[..8], &5u64.to_be_bytes(), "a lagging snapshot gets its own head");
        assert_eq!(log.head(6, &[8; 32], 3_001), grown, "and does not evict the newest");
    }
}
