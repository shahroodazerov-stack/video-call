//! 128-bit ULIDs (48-bit millisecond timestamp + 80 random bits) with the 26-character Crockford base32 text
//! form, byte-for-byte compatible with the Go gateway (`internal/ulid`) and the Kotlin client (`core/common`).

use std::fmt;
use std::str::FromStr;
use std::sync::Mutex;

const ALPHABET: &[u8; 32] = b"0123456789ABCDEFGHJKMNPQRSTVWXYZ";

const DECODE: [u8; 256] = {
    let mut t = [0xFFu8; 256];
    let mut i = 0;
    while i < 32 {
        let c = ALPHABET[i];
        t[c as usize] = i as u8;
        t[(c | 0x20) as usize] = i as u8;
        i += 1;
    }
    t
};

/// A ULID in its 16-byte binary form (the wire and storage representation).
#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Default)]
pub struct Ulid(pub [u8; 16]);

/// Malformed ULID text or bytes.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
#[error("ulid: invalid")]
pub struct InvalidUlid;

impl Ulid {
    /// The all-zero id.
    pub const ZERO: Ulid = Ulid([0; 16]);

    /// Returns a fresh, process-wide strictly increasing ULID.
    pub fn new() -> Ulid {
        GENERATOR.next(crate::clock::unix_millis())
    }

    /// Validates and converts a 16-byte slice.
    pub fn from_slice(b: &[u8]) -> Result<Ulid, InvalidUlid> {
        <[u8; 16]>::try_from(b).map(Ulid).map_err(|_| InvalidUlid)
    }

    /// The 16 raw bytes.
    pub fn as_bytes(&self) -> &[u8; 16] {
        &self.0
    }

    /// The embedded millisecond timestamp.
    pub fn timestamp_ms(&self) -> u64 {
        let b = &self.0;
        u64::from(b[0]) << 40
            | u64::from(b[1]) << 32
            | u64::from(b[2]) << 24
            | u64::from(b[3]) << 16
            | u64::from(b[4]) << 8
            | u64::from(b[5])
    }

    /// Whether every byte is zero.
    pub fn is_zero(&self) -> bool {
        self.0 == [0; 16]
    }

    /// Writes the canonical 26-character form into `out` without allocating.
    pub fn encode(&self, out: &mut [u8; 26]) {
        // 130 output bits: two leading zero bits then the 128 id bits, 5 at a time.
        let mut buf: u64 = 0;
        let mut bits: u32 = 2;
        let mut o = 0;
        for &b in &self.0 {
            buf = (buf << 8) | u64::from(b);
            bits += 8;
            while bits >= 5 {
                bits -= 5;
                out[o] = ALPHABET[((buf >> bits) & 0x1F) as usize];
                o += 1;
            }
        }
    }

    /// Decodes the 26-character text form (either case).
    pub fn parse(s: &str) -> Result<Ulid, InvalidUlid> {
        let s = s.as_bytes();
        if s.len() != 26 {
            return Err(InvalidUlid);
        }
        let first = DECODE[s[0] as usize];
        if first == 0xFF || first > 7 {
            return Err(InvalidUlid);
        }
        let mut id = [0u8; 16];
        let mut buf: u64 = u64::from(first & 0x7);
        let mut bits: u32 = 3;
        let mut o = 0;
        for &c in &s[1..] {
            let v = DECODE[c as usize];
            if v == 0xFF {
                return Err(InvalidUlid);
            }
            buf = (buf << 5) | u64::from(v);
            bits += 5;
            if bits >= 8 {
                bits -= 8;
                id[o] = (buf >> bits) as u8;
                o += 1;
            }
        }
        Ok(Ulid(id))
    }
}

impl fmt::Display for Ulid {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let mut out = [0u8; 26];
        self.encode(&mut out);
        // The alphabet is ASCII, so this never fails.
        f.write_str(std::str::from_utf8(&out).map_err(|_| fmt::Error)?)
    }
}

impl fmt::Debug for Ulid {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "Ulid({self})")
    }
}

impl FromStr for Ulid {
    type Err = InvalidUlid;
    fn from_str(s: &str) -> Result<Self, Self::Err> {
        Ulid::parse(s)
    }
}

impl serde::Serialize for Ulid {
    fn serialize<S: serde::Serializer>(&self, s: S) -> Result<S::Ok, S::Error> {
        let mut out = [0u8; 26];
        self.encode(&mut out);
        s.serialize_str(std::str::from_utf8(&out).map_err(serde::ser::Error::custom)?)
    }
}

impl<'de> serde::Deserialize<'de> for Ulid {
    fn deserialize<D: serde::Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let s = <std::borrow::Cow<'de, str>>::deserialize(d)?;
        Ulid::parse(&s).map_err(serde::de::Error::custom)
    }
}

/// Produces strictly increasing ULIDs, even within one millisecond.
#[derive(Default)]
pub struct Generator {
    last: Mutex<Ulid>,
}

static GENERATOR: Generator = Generator { last: Mutex::new(Ulid::ZERO) };

impl Generator {
    /// A generator with no history.
    pub const fn new() -> Generator {
        Generator { last: Mutex::new(Ulid::ZERO) }
    }

    /// Returns the next id for the wall-clock time `now_ms`.
    pub fn next(&self, now_ms: u64) -> Ulid {
        let mut last = self.last.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        let mut id = [0u8; 16];
        id[..6].copy_from_slice(&now_ms.to_be_bytes()[2..]);
        if !last.is_zero() && now_ms <= last.timestamp_ms() {
            // Same (or earlier) millisecond: increment the previous id's 80-bit randomness.
            id = last.0;
            for b in id[6..].iter_mut().rev() {
                *b = b.wrapping_add(1);
                if *b != 0 {
                    break;
                }
            }
        } else {
            crate::rand::fill(&mut id[6..]);
        }
        *last = Ulid(id);
        Ulid(id)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip_and_kotlin_vector() {
        let id = Ulid([0x01, 0x8F, 0x3A, 0x6B, 0x2C, 0x00, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10]);
        let s = id.to_string();
        assert_eq!(s.len(), 26);
        assert_eq!(Ulid::parse(&s), Ok(id));
        assert_eq!(Ulid::parse(&s.to_lowercase()), Ok(id));
        assert_eq!(Ulid([0xFF; 16]).to_string(), "7ZZZZZZZZZZZZZZZZZZZZZZZZZ");
        assert_eq!(Ulid::ZERO.to_string(), "00000000000000000000000000");
    }

    #[test]
    fn parse_rejects() {
        for s in ["", "8ZZZZZZZZZZZZZZZZZZZZZZZZZ", "0000000000000000000000000U", "000000000000000000000000000"] {
            assert!(Ulid::parse(s).is_err(), "{s:?} accepted");
        }
        assert!(Ulid::from_slice(&[0; 15]).is_err());
    }

    #[test]
    fn monotonic_within_millisecond() {
        let g = Generator::new();
        let fixed = 1_765_000_000_000;
        let mut prev = g.next(fixed);
        for _ in 0..10_000 {
            let n = g.next(fixed);
            assert!(n > prev && n.to_string() > prev.to_string());
            prev = n;
        }
        assert_eq!(prev.timestamp_ms(), fixed);
    }

    #[test]
    fn hostile_text_never_panics_and_canonical_text_round_trips() {
        let mut rng = crate::fuzz::Rng::new(0x011d);
        let alphabet = b"0123456789ABCDEFGHJKMNPQRSTVWXYZabcdefghijklmnopqrstuvwxyzILOU-\xc3\xa9";
        for _ in 0..4000 {
            let n = rng.below(30);
            let s = String::from_utf8_lossy(&rng.text(n, alphabet)).into_owned();
            if let Ok(id) = Ulid::parse(&s) {
                assert_eq!(Ulid::parse(&id.to_string()), Ok(id));
            }
            let id = Ulid(rng.bytes(16).try_into().unwrap());
            assert_eq!(Ulid::parse(&id.to_string()), Ok(id));
        }
    }
}
