//! Per-device send budgets: a token bucket charged for every frame that makes the gateway store, fan out or hand
//! out something (sends, peer receipts, presence, prekey requests, call signals), so one account cannot flood a mailbox, the disk or another
//! account's one-time prekeys. Over budget the frame is refused with `RATE_LIMITED` and `retry_after_ms`, which
//! clients honour by backing off (`CircuitBreaker.trip`).
//!
//! A session keeps its bucket locally (no shared state on the hot path). A bucket that is not full when its session
//! ends is parked under the device and resumed by the next session, so reconnecting does not refill it; parked
//! buckets that would be full again are dropped, so the map only holds devices that recently sent heavily.

use aether_core::Ulid;
use std::collections::HashMap;
use std::sync::Mutex;

/// Bucket size and refill rate.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct SendLimits {
    /// Tokens a full bucket holds (the largest burst).
    pub burst: u32,
    /// Tokens added per second.
    pub per_second: u32,
}

impl Default for SendLimits {
    /// A burst of 2048 covers a 1024-recipient fan-out plus an offline outbox flush; 64 per second is far above what
    /// a person types.
    fn default() -> Self {
        SendLimits { burst: 2048, per_second: 64 }
    }
}

/// One device's bucket.
#[derive(Debug, Clone, Copy)]
pub(crate) struct Bucket {
    tokens: f64,
    at_ms: i64,
}

impl Bucket {
    pub(crate) fn full(limits: SendLimits, now_ms: i64) -> Bucket {
        Bucket { tokens: f64::from(limits.burst), at_ms: now_ms }
    }

    fn refill(&mut self, limits: SendLimits, now_ms: i64) {
        let elapsed = (now_ms - self.at_ms).max(0) as f64 / 1000.0;
        self.tokens = (self.tokens + elapsed * f64::from(limits.per_second)).min(f64::from(limits.burst));
        self.at_ms = now_ms.max(self.at_ms);
    }

    /// Takes `cost` tokens, or returns how many milliseconds until they are there.
    pub(crate) fn take(&mut self, cost: u32, limits: SendLimits, now_ms: i64) -> Result<(), u32> {
        self.refill(limits, now_ms);
        let cost = f64::from(cost.min(limits.burst));
        if self.tokens >= cost {
            self.tokens -= cost;
            return Ok(());
        }
        let wait = (cost - self.tokens) / f64::from(limits.per_second.max(1)) * 1000.0;
        Err((wait.ceil() as u32).max(1))
    }

    fn is_full(&self, limits: SendLimits, now_ms: i64) -> bool {
        let mut b = *self;
        b.refill(limits, now_ms);
        b.tokens >= f64::from(limits.burst)
    }
}

/// Parked buckets of devices whose session ended with tokens spent.
#[derive(Default)]
pub(crate) struct Parked {
    map: Mutex<HashMap<(Ulid, u8), Bucket>>,
}

/// Sweep the parked map once it holds this many devices.
const SWEEP_AT: usize = 4096;

impl Parked {
    /// The bucket a new session of `device` starts with.
    pub(crate) fn resume(&self, user: Ulid, device: u8, limits: SendLimits, now_ms: i64) -> Bucket {
        let parked = self.map.lock().ok().and_then(|mut m| m.remove(&(user, device)));
        parked.unwrap_or_else(|| Bucket::full(limits, now_ms))
    }

    /// Keeps `bucket` for the device's next session unless it would be full by then anyway.
    pub(crate) fn park(&self, user: Ulid, device: u8, bucket: Bucket, limits: SendLimits, now_ms: i64) {
        if bucket.is_full(limits, now_ms) {
            return;
        }
        let Ok(mut m) = self.map.lock() else { return };
        if m.len() >= SWEEP_AT {
            m.retain(|_, b| !b.is_full(limits, now_ms));
        }
        m.insert((user, device), bucket);
    }

    #[cfg(test)]
    pub(crate) fn len(&self) -> usize {
        self.map.lock().map(|m| m.len()).unwrap_or(0)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const L: SendLimits = SendLimits { burst: 10, per_second: 5 };

    #[test]
    fn spends_refills_and_says_how_long_to_wait() {
        let mut b = Bucket::full(L, 0);
        assert_eq!(b.take(8, L, 0), Ok(()));
        assert_eq!(b.take(4, L, 0), Err(400), "2 tokens short at 5/s");
        assert_eq!(b.take(4, L, 400), Ok(()));
        assert_eq!(b.take(1, L, 400), Err(200));
        // Never more than the burst, and a cost above it waits for a full bucket instead of never fitting.
        assert_eq!(b.take(1, L, 100_000), Ok(()));
        assert_eq!(b.take(50, L, 100_000), Err(200));
        assert_eq!(b.take(50, L, 100_200), Ok(()));
    }

    #[test]
    fn a_reconnect_resumes_the_spent_bucket_and_full_ones_are_not_kept() {
        let parked = Parked::default();
        let (user, other) = (Ulid::new(), Ulid::new());
        let mut b = parked.resume(user, 1, L, 0);
        assert_eq!(b.take(10, L, 0), Ok(()));
        parked.park(user, 1, b, L, 0);
        parked.park(other, 1, Bucket::full(L, 0), L, 0);
        assert_eq!(parked.len(), 1);

        let mut again = parked.resume(user, 1, L, 1_000);
        assert_eq!(again.take(6, L, 1_000), Err(200), "5 tokens back after a second, not a full bucket");
        assert_eq!(parked.len(), 0);
        assert_eq!(parked.resume(user, 2, L, 1_000).take(10, L, 1_000), Ok(()), "devices are separate");
    }
}
