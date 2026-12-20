//! The LiveKit access token (contract 05 §4.5): HS256 compact JWS with the exact claim order the Go library emits.

use hmac::{Hmac, KeyInit, Mac};
use serde::Serialize;
use sha2::Sha256;

/// `base64url({"alg":"HS256","typ":"JWT"})`.
const HEADER_B64: &str = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9";

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Video<'a> {
    room_join: bool,
    room: &'a str,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct RoomConfig<'a> {
    name: &'a str,
    empty_timeout: u32,
    departure_timeout: u32,
    max_participants: u32,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Claims<'a> {
    iss: &'a str,
    sub: &'a str,
    exp: i64,
    nbf: i64,
    iat: i64,
    identity: &'a str,
    video: Video<'a>,
    room_config: RoomConfig<'a>,
}

/// The claims JSON, with `encoding/json`'s HTML escaping.
pub(crate) fn payload(api_key: &str, identity: &str, room: &str, iat: i64, ttl_s: i64) -> Vec<u8> {
    let claims = Claims {
        iss: api_key,
        sub: identity,
        exp: iat + ttl_s,
        nbf: iat,
        iat,
        identity,
        video: Video { room_join: true, room },
        room_config: RoomConfig {
            name: room,
            empty_timeout: 300,
            departure_timeout: 30,
            max_participants: super::MAX_PARTICIPANTS as u32,
        },
    };
    let raw = serde_json::to_vec(&claims).unwrap_or_default();
    let mut out = Vec::with_capacity(raw.len());
    for &c in &raw {
        match c {
            b'<' => out.extend_from_slice(b"\\u003c"),
            b'>' => out.extend_from_slice(b"\\u003e"),
            b'&' => out.extend_from_slice(b"\\u0026"),
            c => out.push(c),
        }
    }
    out
}

/// `header.payload.HMAC-SHA256(secret, header.payload)`, all base64url without padding.
pub(crate) fn livekit_token(api_key: &str, api_secret: &str, identity: &str, room: &str, iat: i64) -> String {
    let mut token = String::with_capacity(512);
    token.push_str(HEADER_B64);
    token.push('.');
    token.push_str(&aether_core::b64::encode_url(&payload(
        api_key,
        identity,
        room,
        iat,
        super::TOKEN_TTL.as_secs() as i64,
    )));
    let Ok(mut mac) = Hmac::<Sha256>::new_from_slice(api_secret.as_bytes()) else {
        return String::new();
    };
    mac.update(token.as_bytes());
    let sig = mac.finalize().into_bytes();
    token.push('.');
    token.push_str(&aether_core::b64::encode_url(&sig));
    token
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn payload_matches_go_bytes() {
        let p =
            payload("APIaether", "01927f726cd31d115158b83e93c0f47e:3", "01J9ZQ4V6K3M8N2P5R7T9W1X3Z", 1797734729, 3600);
        assert_eq!(
            String::from_utf8(p).unwrap(),
            r#"{"iss":"APIaether","sub":"01927f726cd31d115158b83e93c0f47e:3","exp":1797738329,"nbf":1797734729,"iat":1797734729,"identity":"01927f726cd31d115158b83e93c0f47e:3","video":{"roomJoin":true,"room":"01J9ZQ4V6K3M8N2P5R7T9W1X3Z"},"roomConfig":{"name":"01J9ZQ4V6K3M8N2P5R7T9W1X3Z","emptyTimeout":300,"departureTimeout":30,"maxParticipants":64}}"#
        );
    }

    #[test]
    fn token_verifies_with_the_secret_only() {
        let t = livekit_token("k", "secret", "id:1", "ROOM", 100);
        let (signed, sig) = t.rsplit_once('.').unwrap();
        assert!(signed.starts_with(HEADER_B64));
        let check = |key: &[u8]| {
            let mut mac = Hmac::<Sha256>::new_from_slice(key).unwrap();
            mac.update(signed.as_bytes());
            aether_core::b64::encode_url(&mac.finalize().into_bytes()) == sig
        };
        assert!(check(b"secret"));
        assert!(!check(b"wrong"));
        assert_eq!(aether_core::b64::decode_url(HEADER_B64).unwrap(), br#"{"alg":"HS256","typ":"JWT"}"#);
    }
}
