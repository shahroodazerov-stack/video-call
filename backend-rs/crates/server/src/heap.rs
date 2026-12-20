//! Returning freed heap to the kernel.
//!
//! glibc keeps freed memory in per-thread arenas and only gives the top of the main heap back on its own. A gateway
//! whose load swings (a burst of reconnecting phones, then quiet) would otherwise sit at its high-water RSS forever.
//! `malloc_trim(0)` releases every free page in every arena (via `MADV_DONTNEED`), so once a minute the process
//! shrinks back towards its live set. It costs well under a millisecond on a heap of a few hundred megabytes.
//! On musl (static builds) the allocator already unmaps eagerly and this is a no-op.

use std::time::Duration;

/// How often the heap is trimmed.
pub const TRIM_INTERVAL: Duration = Duration::from_secs(60);

/// Releases free heap pages to the kernel; returns whether anything was released.
pub fn trim() -> bool {
    imp::trim()
}

#[cfg(all(target_os = "linux", target_env = "gnu"))]
#[allow(unsafe_code)]
mod imp {
    unsafe extern "C" {
        fn malloc_trim(pad: usize) -> i32;
    }

    pub fn trim() -> bool {
        // SAFETY: malloc_trim takes no pointers, only inspects allocator state under the allocator's own locks, and
        // is documented as safe to call at any time from any thread.
        unsafe { malloc_trim(0) != 0 }
    }
}

#[cfg(not(all(target_os = "linux", target_env = "gnu")))]
mod imp {
    pub fn trim() -> bool {
        false
    }
}

/// Trims the heap every [`TRIM_INTERVAL`] until the runtime stops.
pub async fn trim_periodically() {
    let mut tick = tokio::time::interval(TRIM_INTERVAL);
    tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    tick.tick().await;
    loop {
        tick.tick().await;
        // On the blocking pool: trimming walks every arena and must not stall a reactor thread.
        let _ = tokio::task::spawn_blocking(trim).await;
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn trim_is_callable() {
        let v: Vec<Vec<u8>> = (0..1024).map(|_| vec![0u8; 4096]).collect();
        drop(v);
        let _ = super::trim();
    }
}
