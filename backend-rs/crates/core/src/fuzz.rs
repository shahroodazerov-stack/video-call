//! Deterministic input generation for the robustness tests of every hand-written parser.
//!
//! The release profile aborts on panic, so a parser that panics on hostile bytes takes the whole gateway down.
//! Each parser's tests feed it random bytes and mutations of valid inputs from this generator and assert that it
//! returns (any result) without panicking. Seeds are fixed, so a failure reproduces exactly.

/// A xorshift64* generator.
#[derive(Debug, Clone)]
pub struct Rng(u64);

/// Byte values that tend to sit on parser boundaries: zero, sign bits, all ones, varint continuation bits.
const EDGES: [u8; 10] = [0x00, 0x01, 0x7f, 0x80, 0x81, 0xfe, 0xff, b'<', b'"', b'%'];

impl Rng {
    pub fn new(seed: u64) -> Rng {
        Rng(seed | 1)
    }

    pub fn next_u64(&mut self) -> u64 {
        self.0 ^= self.0 >> 12;
        self.0 ^= self.0 << 25;
        self.0 ^= self.0 >> 27;
        self.0.wrapping_mul(0x2545_F491_4F6C_DD1D)
    }

    /// A value in `0..bound` (`bound > 0`; slight modulo bias is irrelevant here).
    pub fn below(&mut self, bound: usize) -> usize {
        (self.next_u64() % bound.max(1) as u64) as usize
    }

    /// `n` random bytes.
    pub fn bytes(&mut self, n: usize) -> Vec<u8> {
        (0..n).map(|_| self.next_u64() as u8).collect()
    }

    /// `n` bytes drawn from `alphabet`.
    pub fn text(&mut self, n: usize, alphabet: &[u8]) -> Vec<u8> {
        (0..n).map(|_| alphabet[self.below(alphabet.len())]).collect()
    }

    /// `seed` after one to four random edits: bit flips, boundary bytes, truncation, insertion, deletion, and
    /// duplication of a slice (which repeats length prefixes and nesting).
    pub fn mutate(&mut self, seed: &[u8]) -> Vec<u8> {
        let mut b = seed.to_vec();
        for _ in 0..=self.below(4) {
            let at = self.below(b.len() + 1);
            match self.below(7) {
                0 if !b.is_empty() => {
                    let i = at.min(b.len() - 1);
                    b[i] ^= 1 << self.below(8);
                }
                1 if !b.is_empty() => {
                    let i = at.min(b.len() - 1);
                    b[i] = EDGES[self.below(EDGES.len())];
                }
                2 => b.truncate(at),
                3 => {
                    let n = 1 + self.below(8);
                    let ins = self.bytes(n);
                    b.splice(at..at, ins);
                }
                4 if at < b.len() => {
                    let end = (at + 1 + self.below(8)).min(b.len());
                    b.drain(at..end);
                }
                5 if at < b.len() => {
                    let end = (at + 1 + self.below(32)).min(b.len());
                    let dup = b[at..end].to_vec();
                    b.splice(at..at, dup);
                }
                _ => {
                    let edge = EDGES[self.below(EDGES.len())];
                    let ins = vec![edge; 1 + self.below(4)];
                    b.splice(at..at, ins);
                }
            }
        }
        b
    }

    /// Calls `f` `rounds` times with, in turn, random bytes (up to `max_len`) and a mutation of one of `seeds`.
    pub fn exercise(&mut self, seeds: &[&[u8]], rounds: usize, max_len: usize, mut f: impl FnMut(&[u8])) {
        for s in seeds {
            f(s);
        }
        for i in 0..rounds {
            let input = if i % 2 == 0 || seeds.is_empty() {
                let n = self.below(max_len + 1);
                self.bytes(n)
            } else {
                let s = seeds[self.below(seeds.len())];
                self.mutate(s)
            };
            f(&input);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn is_deterministic_and_mutations_stay_near_the_seed() {
        let (mut a, mut b) = (Rng::new(7), Rng::new(7));
        assert_eq!(a.bytes(64), b.bytes(64));
        let seed = b"0123456789abcdef".repeat(4);
        let mut changed = 0;
        for _ in 0..1000 {
            let m = a.mutate(&seed);
            assert!(m.len() <= seed.len() * 2 + 64);
            changed += usize::from(m != seed);
        }
        assert!(changed > 900, "{changed}");
    }
}
