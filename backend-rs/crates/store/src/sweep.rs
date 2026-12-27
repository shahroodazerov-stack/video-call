//! Expiry sweeping.
//!
//! The Go gateway never deletes most expired rows; every read path already treats them as absent. Deleting them
//! is therefore unobservable, and keeps the file small. Swept: verification sessions and challenges with
//! `expires_at <= now` (they are expired iff `now >= expires_at`), mailbox rows, provisioning envelopes and
//! history chunks with `expires_at <= now` (live iff `expires_at > now`). Media rows are never swept: an expired
//! upload answers 410 `expired`, a missing one 404.

use crate::accounts::{
    challenge_expiry_key, challenge_user_key, dec_expiring, history_expiry_key, provisioning_expiry_key,
    release_history, verification_expiry_key,
};
use crate::codec::{arr_at, ts, ulid_at};
use crate::error::{Corrupt, OpErr};
use crate::store::Store;
use crate::tables::T;
use crate::writer::W;

/// Expired rows a `put_provisioning` / `put_history_chunk` purges on the side (PostgreSQL purges all of them on
/// every put; the sweeper handles the rest).
pub(crate) const OPPORTUNISTIC: usize = 16;

/// Rows deleted by one [`Store::sweep`] call.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct SweepStats {
    pub verifications: u64,
    pub challenges: u64,
    pub mailbox: u64,
    pub provisioning: u64,
    pub history: u64,
}

impl SweepStats {
    /// All rows deleted.
    pub fn total(&self) -> u64 {
        self.verifications + self.challenges + self.mailbox + self.provisioning + self.history
    }
}

/// The exclusive upper bound of expiry-index keys with `expires_at <= now`.
fn expired_bound(now: i64) -> Option<[u8; 8]> {
    now.checked_add(1).map(ts)
}

/// Up to `budget` expiry-index keys of `t` whose time is `<= now`.
fn expired_keys(w: &mut W<'_>, t: T, now: i64, budget: usize) -> Result<Vec<Vec<u8>>, OpErr> {
    let hi = expired_bound(now);
    w.scan(t, &[], hi.as_ref().map(|h| &h[..]), budget, |k, _| Ok(Some(k.to_vec())))
}

fn exp_of(k: &[u8]) -> Result<i64, Corrupt> {
    arr_at::<8>(k, 0).map(crate::codec::ts_decode)
}

pub(crate) fn sweep_verifications(w: &mut W<'_>, now: i64, budget: &mut usize) -> Result<u64, OpErr> {
    let keys = expired_keys(w, T::VerificationsExpiry, now, *budget)?;
    for k in &keys {
        let id = ulid_at(k, 8)?;
        w.del(T::Verifications, &id.0)?;
        w.del(T::VerificationsExpiry, &verification_expiry_key(exp_of(k)?, &id))?;
    }
    *budget -= keys.len();
    Ok(keys.len() as u64)
}

pub(crate) fn sweep_challenges(w: &mut W<'_>, now: i64, budget: &mut usize) -> Result<u64, OpErr> {
    let keys = expired_keys(w, T::ChallengesExpiry, now, *budget)?;
    for k in &keys {
        let nonce: [u8; 32] = arr_at(k, 8)?;
        // The user id sits at offset 2 of the challenge record (after the version and purpose bytes).
        if let Some(user) = w.take_with(T::Challenges, &nonce, |v| ulid_at(v, 2))?
            && !user.is_zero()
        {
            w.del(T::ChallengesByUser, &challenge_user_key(&user, &nonce))?;
        }
        w.del(T::ChallengesExpiry, &challenge_expiry_key(exp_of(k)?, &nonce))?;
    }
    *budget -= keys.len();
    Ok(keys.len() as u64)
}

pub(crate) fn sweep_provisioning(w: &mut W<'_>, now: i64, budget: &mut usize) -> Result<u64, OpErr> {
    let keys = expired_keys(w, T::ProvisioningExpiry, now, *budget)?;
    for k in &keys {
        let id: [u8; 16] = arr_at(k, 8)?;
        w.del(T::Provisioning, &id)?;
        w.del(T::ProvisioningExpiry, &provisioning_expiry_key(exp_of(k)?, &id))?;
    }
    *budget -= keys.len();
    Ok(keys.len() as u64)
}

pub(crate) fn sweep_history(w: &mut W<'_>, now: i64, budget: &mut usize) -> Result<u64, OpErr> {
    let keys = expired_keys(w, T::HistoryExpiry, now, *budget)?;
    for k in &keys {
        let hk: [u8; 36] = arr_at(k, 8)?;
        // A re-put moves the row's expiry: only delete the row when it still carries this one.
        let exp = exp_of(k)?;
        let row = w.get_with(T::History, &hk, |v| dec_expiring(v, "history").map(|(e, d)| (e, d.len() as u64)))?;
        if let Some((_, len)) = row.filter(|r| r.0 == exp) {
            w.del(T::History, &hk)?;
            release_history(w, &hk, len)?;
        }
        w.del(T::HistoryExpiry, &history_expiry_key(exp, &hk))?;
    }
    *budget -= keys.len();
    Ok(keys.len() as u64)
}

/// Visits up to `budget` mailbox rows from `cursor` (wrapping at the end) and deletes the expired ones. Reads
/// already treat expired rows as absent, so this is garbage collection only: a steady walk instead of an expiry
/// index keeps every enqueue and acknowledgement one B-tree update cheaper. Returns the rows deleted.
pub(crate) fn sweep_mailbox(w: &mut W<'_>, now: i64, budget: &mut usize, cursor: &mut Vec<u8>) -> Result<u64, OpErr> {
    if *budget == 0 {
        return Ok(0);
    }
    let visit = *budget;
    let rows = w.scan(T::Mailbox, cursor, None, visit, |k, v| {
        let expired = crate::mailbox::dec_row(v)?.expires_at <= now;
        Ok(Some((arr_at::<25>(k, 0)?, expired)))
    })?;
    *cursor = match rows.last() {
        // A short page reached the end: start over next time.
        Some((k, _)) if rows.len() == visit => crate::writer::successor(k).unwrap_or_default(),
        _ => Vec::new(),
    };
    let expired: Vec<[u8; 25]> = rows.into_iter().filter_map(|(rk, e)| e.then_some(rk)).collect();
    let n = crate::mailbox::delete_rows(w, &expired)?;
    *budget -= n;
    Ok(n as u64)
}

impl Store {
    /// Deletes up to `budget` rows that expired at or before `now_ms` (verification sessions, challenges,
    /// mailbox rows, provisioning envelopes, history chunks; never media), through the expiry indexes. Call it
    /// periodically; a result with `total() == budget` means more may be waiting. Failures are logged and count
    /// as nothing deleted.
    pub async fn sweep(&self, now_ms: i64, budget: usize) -> SweepStats {
        if budget == 0 {
            return SweepStats::default();
        }
        let mut cursor = self.inner.mailbox_cursor.lock().map(|c| c.clone()).unwrap_or_default();
        let r = self
            .write(move |w| {
                let mut left = budget;
                let challenges = sweep_challenges(w, now_ms, &mut left)?;
                let verifications = sweep_verifications(w, now_ms, &mut left)?;
                let provisioning = sweep_provisioning(w, now_ms, &mut left)?;
                let history = sweep_history(w, now_ms, &mut left)?;
                let mailbox = sweep_mailbox(w, now_ms, &mut left, &mut cursor)?;
                Ok((SweepStats { challenges, verifications, provisioning, history, mailbox }, cursor))
            })
            .await;
        match r {
            Ok((s, next)) => {
                if let Ok(mut c) = self.inner.mailbox_cursor.lock() {
                    *c = next;
                }
                if s.total() > 0 {
                    tracing::debug!(deleted = s.total(), "store: swept expired rows");
                }
                s
            }
            Err(e) => {
                tracing::warn!(error = %e, "store: sweep failed");
                SweepStats::default()
            }
        }
    }
}
