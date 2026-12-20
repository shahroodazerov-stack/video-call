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

/// Formats Unix milliseconds like Go's `time.Time` JSON encoding in UTC: RFC 3339, fractional seconds with
/// trailing zeros trimmed, `Z` (e.g. `2026-01-02T03:04:05.123Z`, `2026-01-02T03:04:05Z`).
pub fn rfc3339_ms(ms: i64) -> String {
    let secs = ms.div_euclid(1000);
    let frac = ms.rem_euclid(1000);
    let days = secs.div_euclid(86_400);
    let tod = secs.rem_euclid(86_400);
    // Howard Hinnant's days_from_civil inverse.
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = if m <= 2 { y + 1 } else { y };
    let (h, mi, s) = (tod / 3600, tod % 3600 / 60, tod % 60);
    let mut out = format!("{y:04}-{m:02}-{d:02}T{h:02}:{mi:02}:{s:02}");
    if frac != 0 {
        let f = format!("{frac:03}");
        out.push('.');
        out.push_str(f.trim_end_matches('0'));
    }
    out.push('Z');
    out
}

#[cfg(test)]
mod rfc3339_tests {
    #[test]
    fn formats_like_go() {
        assert_eq!(super::rfc3339_ms(0), "1970-01-01T00:00:00Z");
        assert_eq!(super::rfc3339_ms(1_767_225_600_500), "2026-01-01T00:00:00.5Z");
        assert_eq!(super::rfc3339_ms(1_767_312_000_123), "2026-01-02T00:00:00.123Z");
        assert_eq!(super::rfc3339_ms(951_782_400_000), "2000-02-29T00:00:00Z");
        assert_eq!(super::rfc3339_ms(-62_135_596_800_000), "0001-01-01T00:00:00Z");
    }
}
