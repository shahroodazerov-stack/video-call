//! Wall-clock access. Services take a [`Clock`] so tests can pin and advance time deterministically.

use std::sync::Arc;
use std::sync::atomic::{AtomicI64, Ordering};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

/// Milliseconds since the Unix epoch from the system clock.
pub fn unix_millis() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_millis() as u64)
}

/// A source of the current time in Unix milliseconds.
#[derive(Clone)]
pub struct Clock(Inner);

#[derive(Clone)]
enum Inner {
    System,
    Manual(Arc<AtomicI64>),
}

impl Clock {
    /// The system clock.
    pub fn system() -> Clock {
        Clock(Inner::System)
    }

    /// A manually driven clock starting at `start_ms` (tests).
    pub fn manual(start_ms: i64) -> Clock {
        Clock(Inner::Manual(Arc::new(AtomicI64::new(start_ms))))
    }

    /// Current time in Unix milliseconds.
    pub fn now_ms(&self) -> i64 {
        match &self.0 {
            Inner::System => unix_millis() as i64,
            Inner::Manual(t) => t.load(Ordering::Relaxed),
        }
    }

    /// Current time in whole Unix seconds.
    pub fn now_secs(&self) -> i64 {
        self.now_ms().div_euclid(1000)
    }

    /// Advances a manual clock (no effect on the system clock).
    pub fn advance(&self, by: Duration) {
        if let Inner::Manual(t) = &self.0 {
            t.fetch_add(by.as_millis() as i64, Ordering::Relaxed);
        }
    }

    /// Sets a manual clock (no effect on the system clock).
    pub fn set_ms(&self, ms: i64) {
        if let Inner::Manual(t) = &self.0 {
            t.store(ms, Ordering::Relaxed);
        }
    }
}

impl Default for Clock {
    fn default() -> Self {
        Clock::system()
    }
}

impl std::fmt::Debug for Clock {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match &self.0 {
            Inner::System => f.write_str("Clock::System"),
            Inner::Manual(t) => write!(f, "Clock::Manual({})", t.load(Ordering::Relaxed)),
        }
    }
}
