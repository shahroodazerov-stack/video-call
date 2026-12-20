//! Binary key and value encodings.
//!
//! Keys are fixed-width big-endian composites so that byte order equals the order the queries need (prefix and
//! range scans). Times inside keys are sign-flipped (`ts`), so negative values sort first. Records start with a
//! format-version byte ([`V1`]); index entries hold fixed-width raw values (or nothing).

use crate::error::Corrupt;
use aether_core::Ulid;

/// Format version of every record written by this build.
pub(crate) const V1: u8 = 1;

/// A time as an order-preserving 8-byte key component.
#[inline]
pub(crate) fn ts(t: i64) -> [u8; 8] {
    ((t as u64) ^ (1u64 << 63)).to_be_bytes()
}

/// Inverse of [`ts`].
#[inline]
pub(crate) fn ts_decode(b: [u8; 8]) -> i64 {
    (u64::from_be_bytes(b) ^ (1u64 << 63)) as i64
}

/// An `i32` as an order-preserving 4-byte key component.
#[inline]
pub(crate) fn i32_key(v: i32) -> [u8; 4] {
    ((v as u32) ^ (1u32 << 31)).to_be_bytes()
}

/// Concatenates `parts` into a fixed-width key. The caller's parts always sum to `N` (checked in debug builds).
#[inline]
pub(crate) fn key<const N: usize>(parts: &[&[u8]]) -> [u8; N] {
    let mut out = [0u8; N];
    let mut off = 0;
    for p in parts {
        let end = off + p.len();
        if let Some(dst) = out.get_mut(off..end) {
            dst.copy_from_slice(p);
        }
        off = end;
    }
    debug_assert_eq!(off, N, "key parts do not fill the key");
    out
}

/// `(user, device)` prefix.
#[inline]
pub(crate) fn dev_key(user: &Ulid, dev: u8) -> [u8; 17] {
    key(&[&user.0, &[dev]])
}

/// Reads a ULID out of a key or value slice at `at`.
#[inline]
pub(crate) fn ulid_at(b: &[u8], at: usize) -> Result<Ulid, Corrupt> {
    b.get(at..at + 16).and_then(|s| <[u8; 16]>::try_from(s).ok()).map(Ulid).ok_or(Corrupt("key"))
}

/// Reads a fixed-width array out of a key or value slice at `at`.
#[inline]
pub(crate) fn arr_at<const N: usize>(b: &[u8], at: usize) -> Result<[u8; N], Corrupt> {
    b.get(at..at + N).and_then(|s| <[u8; N]>::try_from(s).ok()).ok_or(Corrupt("key"))
}

/// A record encoder.
pub(crate) struct Enc(Vec<u8>);

impl Enc {
    /// A record of about `cap` bytes, starting with the format version.
    pub(crate) fn new(cap: usize) -> Enc {
        let mut v = Vec::with_capacity(cap + 1);
        v.push(V1);
        Enc(v)
    }

    pub(crate) fn u8(&mut self, v: u8) -> &mut Enc {
        self.0.push(v);
        self
    }

    pub(crate) fn u16(&mut self, v: u16) -> &mut Enc {
        self.0.extend_from_slice(&v.to_be_bytes());
        self
    }

    pub(crate) fn u32(&mut self, v: u32) -> &mut Enc {
        self.0.extend_from_slice(&v.to_be_bytes());
        self
    }

    pub(crate) fn i32(&mut self, v: i32) -> &mut Enc {
        self.0.extend_from_slice(&v.to_be_bytes());
        self
    }

    pub(crate) fn i64(&mut self, v: i64) -> &mut Enc {
        self.0.extend_from_slice(&v.to_be_bytes());
        self
    }

    /// Raw bytes (fixed-width fields or the trailing field).
    pub(crate) fn raw(&mut self, b: &[u8]) -> &mut Enc {
        self.0.extend_from_slice(b);
        self
    }

    /// A length-prefixed field (u32 length).
    pub(crate) fn var(&mut self, b: &[u8]) -> &mut Enc {
        // Every stored field is bounded far below 4 GiB by input validation.
        let n = u32::try_from(b.len()).unwrap_or(u32::MAX);
        self.u32(n);
        self.0.extend_from_slice(b);
        self
    }

    pub(crate) fn done(&mut self) -> Vec<u8> {
        std::mem::take(&mut self.0)
    }
}

/// A record decoder.
pub(crate) struct Dec<'a> {
    b: &'a [u8],
    what: &'static str,
}

impl<'a> Dec<'a> {
    /// Checks the format version of a `what` record.
    pub(crate) fn new(b: &'a [u8], what: &'static str) -> Result<Dec<'a>, Corrupt> {
        match b.split_first() {
            Some((&V1, rest)) => Ok(Dec { b: rest, what }),
            _ => Err(Corrupt(what)),
        }
    }

    pub(crate) fn take(&mut self, n: usize) -> Result<&'a [u8], Corrupt> {
        if self.b.len() < n {
            return Err(Corrupt(self.what));
        }
        let (h, t) = self.b.split_at(n);
        self.b = t;
        Ok(h)
    }

    pub(crate) fn arr<const N: usize>(&mut self) -> Result<[u8; N], Corrupt> {
        let what = self.what;
        self.take(N).and_then(|s| <[u8; N]>::try_from(s).map_err(|_| Corrupt(what)))
    }

    pub(crate) fn u8(&mut self) -> Result<u8, Corrupt> {
        Ok(self.arr::<1>()?[0])
    }

    pub(crate) fn u16(&mut self) -> Result<u16, Corrupt> {
        self.arr().map(u16::from_be_bytes)
    }

    pub(crate) fn u32(&mut self) -> Result<u32, Corrupt> {
        self.arr().map(u32::from_be_bytes)
    }

    pub(crate) fn i32(&mut self) -> Result<i32, Corrupt> {
        self.arr().map(i32::from_be_bytes)
    }

    pub(crate) fn i64(&mut self) -> Result<i64, Corrupt> {
        self.arr().map(i64::from_be_bytes)
    }

    pub(crate) fn ulid(&mut self) -> Result<Ulid, Corrupt> {
        self.arr().map(Ulid)
    }

    pub(crate) fn var(&mut self) -> Result<&'a [u8], Corrupt> {
        let n = self.u32()? as usize;
        self.take(n)
    }

    /// The remaining bytes (the trailing field).
    pub(crate) fn rest(&mut self) -> &'a [u8] {
        std::mem::take(&mut self.b)
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn orderings_are_preserved() {
        let times = [i64::MIN, -5, -1, 0, 1, 1_765_000_000_000, i64::MAX];
        for w in times.windows(2) {
            assert!(ts(w[0]) < ts(w[1]));
            assert_eq!(ts_decode(ts(w[0])), w[0]);
        }
        let idx = [i32::MIN, -1, 0, 1, 4095, i32::MAX];
        for w in idx.windows(2) {
            assert!(i32_key(w[0]) < i32_key(w[1]));
            assert_eq!((u32::from_be_bytes(i32_key(w[1])) ^ (1u32 << 31)) as i32, w[1]);
        }
    }

    #[test]
    fn records_round_trip_and_reject_truncation() {
        let rec = Enc::new(32).u8(7).u16(9).u32(10).i32(-3).i64(-4).var(b"abc").raw(b"tail").done();
        let mut d = Dec::new(&rec, "t").unwrap();
        assert_eq!(
            (d.u8().unwrap(), d.u16().unwrap(), d.u32().unwrap(), d.i32().unwrap(), d.i64().unwrap()),
            (7, 9, 10, -3, -4)
        );
        assert_eq!(d.var().unwrap(), b"abc");
        assert_eq!(d.rest(), b"tail");
        assert!(Dec::new(&[2, 0], "t").is_err());
        assert!(Dec::new(&[], "t").is_err());
        let mut short = Dec::new(&rec[..4], "t").unwrap();
        assert!(short.u8().is_ok() && short.u32().is_err());
        let k: [u8; 5] = key(&[&[1, 2], &[3], &[4, 5]]);
        assert_eq!(k, [1, 2, 3, 4, 5]);
    }
}
