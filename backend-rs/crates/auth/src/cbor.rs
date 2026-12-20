//! The strict CBOR subset WebAuthn needs (contract 01 §9.7): definite lengths only, map keys that are integers or
//! text, no duplicate keys, nesting depth at most 16. Trailing bytes after the item are returned, not rejected.

/// Deepest nesting accepted (the top item is depth 0).
pub const MAX_DEPTH: usize = 16;

/// A decoded CBOR item.
#[derive(Debug, Clone, PartialEq)]
pub enum Value {
    /// Major type 0 up to `i64::MAX`, or major type 1.
    Int(i64),
    /// Major type 0 above `i64::MAX`.
    Uint(u64),
    Bytes(Vec<u8>),
    /// Text (not UTF-8 validated, like Go's decoder).
    Text(Vec<u8>),
    Array(Vec<Value>),
    Map(Vec<(Key, Value)>),
    Bool(bool),
    /// `null` and `undefined`.
    Null,
    Float(f64),
}

/// A map key.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Key {
    Int(i64),
    Text(Vec<u8>),
}

/// A malformed item.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Malformed;

impl Value {
    /// The value of map entry `key`.
    pub fn get(&self, key: &Key) -> Option<&Value> {
        match self {
            Value::Map(m) => m.iter().find(|(k, _)| k == key).map(|(_, v)| v),
            _ => None,
        }
    }

    /// An integer map entry.
    pub fn int(&self, key: i64) -> Option<&Value> {
        self.get(&Key::Int(key))
    }

    /// A text map entry.
    pub fn text(&self, key: &str) -> Option<&Value> {
        self.get(&Key::Text(key.as_bytes().to_vec()))
    }

    /// The integer, or 0 when absent or mistyped (Go reads `int64` with a failing type assertion as 0).
    pub fn as_i64(v: Option<&Value>) -> i64 {
        match v {
            Some(Value::Int(i)) => *i,
            _ => 0,
        }
    }
}

/// Decodes one item from the front of `b`, returning it and the remaining bytes.
pub fn decode(b: &[u8]) -> Result<(Value, &[u8]), Malformed> {
    item(b, 0)
}

fn head(b: &[u8]) -> Result<(u8, u8, u64, &[u8]), Malformed> {
    let (&first, rest) = b.split_first().ok_or(Malformed)?;
    let (major, info) = (first >> 5, first & 0x1f);
    let (arg, rest) = match info {
        0..=23 => (u64::from(info), rest),
        24..=27 => {
            let n = 1usize << (info - 24);
            if rest.len() < n {
                return Err(Malformed);
            }
            let mut v = 0u64;
            for &x in &rest[..n] {
                v = (v << 8) | u64::from(x);
            }
            (v, &rest[n..])
        }
        _ => return Err(Malformed),
    };
    Ok((major, info, arg, rest))
}

fn item(b: &[u8], depth: usize) -> Result<(Value, &[u8]), Malformed> {
    if depth > MAX_DEPTH {
        return Err(Malformed);
    }
    let (major, info, arg, rest) = head(b)?;
    match major {
        0 => Ok((i64::try_from(arg).map_or(Value::Uint(arg), Value::Int), rest)),
        1 => {
            let n = i64::try_from(arg).map_err(|_| Malformed)?;
            Ok((Value::Int(-1 - n), rest))
        }
        2 | 3 => {
            let n = usize::try_from(arg).map_err(|_| Malformed)?;
            if n > rest.len() {
                return Err(Malformed);
            }
            let (s, rest) = rest.split_at(n);
            Ok((if major == 2 { Value::Bytes(s.to_vec()) } else { Value::Text(s.to_vec()) }, rest))
        }
        4 => {
            let n = usize::try_from(arg).map_err(|_| Malformed)?;
            if n > rest.len() {
                return Err(Malformed);
            }
            let mut out = Vec::with_capacity(n);
            let mut rest = rest;
            for _ in 0..n {
                let (v, r) = item(rest, depth + 1)?;
                out.push(v);
                rest = r;
            }
            Ok((Value::Array(out), rest))
        }
        5 => {
            let n = usize::try_from(arg).map_err(|_| Malformed)?;
            if n > rest.len() {
                return Err(Malformed);
            }
            let mut out: Vec<(Key, Value)> = Vec::with_capacity(n);
            let mut rest = rest;
            for _ in 0..n {
                let (k, r) = item(rest, depth + 1)?;
                let key = match k {
                    Value::Int(i) => Key::Int(i),
                    Value::Text(t) => Key::Text(t),
                    _ => return Err(Malformed),
                };
                if out.iter().any(|(e, _)| *e == key) {
                    return Err(Malformed);
                }
                let (v, r) = item(r, depth + 1)?;
                out.push((key, v));
                rest = r;
            }
            Ok((Value::Map(out), rest))
        }
        6 => item(rest, depth + 1),
        _ => match info {
            20 => Ok((Value::Bool(false), rest)),
            21 => Ok((Value::Bool(true), rest)),
            22 | 23 => Ok((Value::Null, rest)),
            25 => Ok((Value::Float(half(arg as u16)), rest)),
            26 => Ok((Value::Float(f64::from(f32::from_bits(arg as u32))), rest)),
            27 => Ok((Value::Float(f64::from_bits(arg)), rest)),
            _ => Err(Malformed),
        },
    }
}

fn half(h: u16) -> f64 {
    let exp = (h >> 10) & 0x1f;
    let mant = f64::from(h & 0x3ff);
    let v = match exp {
        0 => mant * 2f64.powi(-24),
        31 => {
            if mant == 0.0 {
                f64::INFINITY
            } else {
                f64::NAN
            }
        }
        e => (1.0 + mant / 1024.0) * 2f64.powi(i32::from(e) - 15),
    };
    if h & 0x8000 != 0 { -v } else { v }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn hex(s: &str) -> Vec<u8> {
        (0..s.len()).step_by(2).map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap()).collect()
    }

    #[test]
    fn rejects_malformed_like_go() {
        for v in ["", "1f", "5f", "5900", "4201", "a101", "a20101 0102".replace(' ', "").as_str(), "a1410001"] {
            assert!(decode(&hex(v)).is_err(), "{v}");
        }
        assert!(decode(&[0x81; 40]).is_err(), "depth");
    }

    #[test]
    fn accepts_and_returns_rest() {
        let b = hex("a2010220f5ff");
        let (v, rest) = decode(&b).unwrap();
        assert_eq!(rest, &[0xff]);
        assert_eq!(v.int(1), Some(&Value::Int(2)));
        assert_eq!(v.int(-1), Some(&Value::Bool(true)));
    }

    #[test]
    fn hostile_items_never_panic() {
        let seeds = [hex("a2010220f5ff"), hex("a363666d74646e6f6e65"), vec![0x81; 16], hex("f97c00fb3ff0000000000000")];
        let seeds: Vec<&[u8]> = seeds.iter().map(Vec::as_slice).collect();
        let mut rng = aether_core::fuzz::Rng::new(0xcb);
        rng.exercise(&seeds, 30_000, 48, |b| {
            if let Ok((_, rest)) = decode(b) {
                assert!(rest.len() < b.len(), "an item consumes at least its head");
            }
        });
    }
}
