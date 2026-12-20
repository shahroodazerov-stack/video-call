//! Pre-key fetch budget. Every bundle fetch consumes one of the target device's one-time pre-keys, so an
//! unlimited fetcher could drain a user's supply and push every new session onto the signed (last-resort) pre-key,
//! which loses the per-session forward secrecy one-time keys give. Two token buckets bound it:
//! * per requester and target user: a handful an hour (a reinstall or a new linked device needs a few);
//! * per requester overall: enough to set up a large group at once.
//!
//! Fetching one's own devices is not charged. A refused fetch charges nothing. Memory: one bucket (24 bytes plus
//! the key) per active requester and pair, pruned once they refill.

use crate::phone::Bucket;
use aether_core::Ulid;
use std::collections::HashMap;
use std::sync::Mutex;

/// Bundle fetches allowed per hour.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FetchLimits {
    /// Fetches of one target user by one requester.
    pub per_target_hourly: u32,
    /// Fetches by one requester of anyone.
    pub per_requester_hourly: u32,
}

impl Default for FetchLimits {
    fn default() -> Self {
        FetchLimits { per_target_hourly: 20, per_requester_hourly: 600 }
    }
}

const PRUNE_AT: usize = 100_000;

#[derive(Default)]
struct State {
    pairs: HashMap<[u8; 32], Bucket>,
    requesters: HashMap<[u8; 16], Bucket>,
}

/// [`FetchLimits`] in force.
pub(crate) struct FetchBudget {
    limits: Mutex<FetchLimits>,
    state: Mutex<State>,
}

impl FetchBudget {
    pub(crate) fn new(limits: FetchLimits) -> FetchBudget {
        FetchBudget { limits: Mutex::new(limits), state: Mutex::new(State::default()) }
    }

    pub(crate) fn set_limits(&self, limits: FetchLimits) {
        if let Ok(mut l) = self.limits.lock() {
            *l = limits;
        }
    }

    /// Charges one fetch of `target`'s bundles to `requester`; `Err(retry_after_ms)` when either bucket is spent.
    pub(crate) fn take(&self, requester: Ulid, target: Ulid, now_ms: i64) -> Result<(), u64> {
        if requester == target {
            return Ok(());
        }
        let limits = self.limits.lock().map(|l| *l).unwrap_or_default();
        let Ok(mut st) = self.state.lock() else { return Err(1000) };
        let st = &mut *st;
        let (pair_cap, req_cap) = (limits.per_target_hourly, limits.per_requester_hourly);
        if st.pairs.len() > PRUNE_AT {
            st.pairs.retain(|_, b| {
                b.refill(pair_cap, now_ms);
                b.0 < f64::from(pair_cap)
            });
        }
        if st.requesters.len() > PRUNE_AT {
            st.requesters.retain(|_, b| {
                b.refill(req_cap, now_ms);
                b.0 < f64::from(req_cap)
            });
        }
        let mut key = [0u8; 32];
        key[..16].copy_from_slice(requester.as_bytes());
        key[16..].copy_from_slice(target.as_bytes());
        let pair = st.pairs.entry(key).or_insert_with(|| Bucket::full(pair_cap, now_ms));
        pair.take(pair_cap, now_ms)?;
        let overall = st.requesters.entry(*requester.as_bytes()).or_insert_with(|| Bucket::full(req_cap, now_ms));
        if let Err(wait) = overall.take(req_cap, now_ms) {
            if let Some(b) = st.pairs.get_mut(&key) {
                b.0 += 1.0;
            }
            return Err(wait);
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn user(n: u8) -> Ulid {
        Ulid([n; 16])
    }

    #[test]
    fn one_requester_cannot_drain_one_target() {
        let b = FetchBudget::new(FetchLimits { per_target_hourly: 3, per_requester_hourly: 100 });
        let t = 1_000_000;
        for _ in 0..3 {
            assert_eq!(b.take(user(1), user(2), t), Ok(()));
        }
        assert_eq!(b.take(user(1), user(2), t), Err(1_200_000), "a token every 20 minutes");
        assert_eq!(b.take(user(1), user(3), t), Ok(()), "other targets are unaffected");
        assert_eq!(b.take(user(4), user(2), t), Ok(()), "other requesters are unaffected");
        assert_eq!(b.take(user(1), user(2), t + 1_200_000), Ok(()), "refills");
        for _ in 0..10 {
            assert_eq!(b.take(user(2), user(2), t), Ok(()), "own devices are free");
        }
    }

    #[test]
    fn the_overall_bucket_bounds_fan_out_and_refunds_the_pair() {
        let b = FetchBudget::new(FetchLimits { per_target_hourly: 2, per_requester_hourly: 5 });
        let t = 0;
        for n in 10..15 {
            assert_eq!(b.take(user(1), user(n), t), Ok(()));
        }
        assert!(b.take(user(1), user(20), t).is_err());
        // The refused fetch did not spend user 20's pair bucket: after the overall bucket refills, both fetches pass.
        let later = t + 1_440_000;
        assert_eq!(b.take(user(1), user(20), later), Ok(()));
        assert_eq!(b.take(user(1), user(20), later + 720_000), Ok(()));
    }
}
