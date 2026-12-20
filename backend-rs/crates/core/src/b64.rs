//! Base64 as the Go gateway speaks it: responses use standard padded base64; requests accept the standard or
//! URL-safe alphabet, padded or not (WebAuthn clients send unpadded base64url).

use base64::Engine;
use base64::engine::general_purpose::{STANDARD, STANDARD_NO_PAD, URL_SAFE_NO_PAD};
use std::fmt;
use std::ops::Deref;

/// Malformed base64 input.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
#[error("illegal base64 data")]
pub struct InvalidBase64;

/// Decodes standard or URL-safe base64, with or without padding (Go `httpx.DecodeBase64`).
pub fn decode(s: &str) -> Result<Vec<u8>, InvalidBase64> {
    let s = s.trim_end_matches('=');
    if s.bytes().any(|b| b == b'-' || b == b'_') {
        URL_SAFE_NO_PAD.decode(s).map_err(|_| InvalidBase64)
    } else {
        STANDARD_NO_PAD.decode(s).map_err(|_| InvalidBase64)
    }
}

/// Standard padded base64.
pub fn encode(b: &[u8]) -> String {
    STANDARD.encode(b)
}

/// URL-safe base64 without padding.
pub fn encode_url(b: &[u8]) -> String {
    URL_SAFE_NO_PAD.encode(b)
}

/// Strict URL-safe unpadded decoding (used where the Go code calls `base64.RawURLEncoding` directly).
pub fn decode_url(s: &str) -> Result<Vec<u8>, InvalidBase64> {
    URL_SAFE_NO_PAD.decode(s).map_err(|_| InvalidBase64)
}

/// Strict standard padded decoding (used where the Go code calls `base64.StdEncoding` directly).
pub fn decode_std(s: &str) -> Result<Vec<u8>, InvalidBase64> {
    STANDARD.decode(s).map_err(|_| InvalidBase64)
}

/// A byte string that serializes as standard base64 and deserializes from any base64 flavour (Go `httpx.Bytes`).
#[derive(Clone, Default, PartialEq, Eq, Hash)]
pub struct B64(pub Vec<u8>);

impl B64 {
    /// Whether the byte string is empty (Go's `omitempty` skips such fields).
    pub fn is_empty(&self) -> bool {
        self.0.is_empty()
    }

    /// Unwraps the bytes.
    pub fn into_inner(self) -> Vec<u8> {
        self.0
    }
}

impl Deref for B64 {
    type Target = [u8];
    fn deref(&self) -> &[u8] {
        &self.0
    }
}

impl From<Vec<u8>> for B64 {
    fn from(v: Vec<u8>) -> Self {
        B64(v)
    }
}

impl From<&[u8]> for B64 {
    fn from(v: &[u8]) -> Self {
        B64(v.to_vec())
    }
}

impl fmt::Debug for B64 {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        // Never print key material or ciphertext; the length is enough to debug shapes.
        write!(f, "B64(len={})", self.0.len())
    }
}

impl serde::Serialize for B64 {
    fn serialize<S: serde::Serializer>(&self, s: S) -> Result<S::Ok, S::Error> {
        s.serialize_str(&encode(&self.0))
    }
}

impl<'de> serde::Deserialize<'de> for B64 {
    fn deserialize<D: serde::Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        // Go decodes JSON null into a nil slice.
        let s = <Option<std::borrow::Cow<'de, str>>>::deserialize(d)?;
        match s {
            None => Ok(B64::default()),
            Some(s) => decode(&s).map(B64).map_err(serde::de::Error::custom),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn accepts_every_flavour() {
        let want = vec![0xfb, 0xff, 0xfe, 0x01];
        for s in ["+//+AQ==", "+//+AQ", "-__-AQ", "-__-AQ=="] {
            assert_eq!(decode(s), Ok(want.clone()), "{s}");
        }
        assert_eq!(encode(&want), "+//+AQ==");
        assert!(decode("!!").is_err());
    }

    #[test]
    fn serde_round_trip() {
        let v: B64 = serde_json::from_str("\"aGk\"").unwrap_or_default();
        assert_eq!(v.0, b"hi");
        assert_eq!(serde_json::to_string(&v).unwrap_or_default(), "\"aGk=\"");
        let n: B64 = serde_json::from_str("null").unwrap_or_else(|_| B64(vec![1]));
        assert!(n.is_empty());
    }

    #[test]
    fn hostile_input_never_panics_and_valid_input_round_trips() {
        let mut rng = crate::fuzz::Rng::new(0xb64);
        let alphabet = b"ABCZaz09+/-_=\n \r.";
        for _ in 0..4000 {
            let n = rng.below(40);
            let s = String::from_utf8(rng.text(n, alphabet)).unwrap_or_default();
            let _ = (decode(&s), decode_url(&s), decode_std(&s));
            let raw = rng.bytes(n);
            assert_eq!(decode(&encode(&raw)).as_deref(), Ok(&raw[..]));
            assert_eq!(decode_url(&encode_url(&raw)).as_deref(), Ok(&raw[..]));
        }
    }
}
