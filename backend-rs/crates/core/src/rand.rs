//! Operating-system randomness (getrandom). Failure to read the OS CSPRNG is unrecoverable for a server that mints
//! keys, nonces and ids, so it aborts instead of degrading.

/// Fills `buf` from the OS CSPRNG.
pub fn fill(buf: &mut [u8]) {
    if let Err(e) = getrandom::fill(buf) {
        // No safe fallback exists: continuing would hand out predictable nonces and ids.
        panic!("OS randomness unavailable: {e}");
    }
}

/// Returns `N` random bytes.
pub fn bytes<const N: usize>() -> [u8; N] {
    let mut b = [0u8; N];
    fill(&mut b);
    b
}

/// A uniformly random integer in `0..bound` (`bound > 0`), without modulo bias.
pub fn below(bound: u64) -> u64 {
    assert!(bound > 0, "bound must be positive");
    let zone = u64::MAX - (u64::MAX % bound);
    loop {
        let v = u64::from_le_bytes(bytes::<8>());
        if v < zone {
            return v % bound;
        }
    }
}
