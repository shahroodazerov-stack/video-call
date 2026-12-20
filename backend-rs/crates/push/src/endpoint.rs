//! Push endpoints as the account service stores them (contract 01 §8.12, contract 06 `PushEndpoint`): an FCM
//! registration token or a UnifiedPush endpoint URL. Pushes never carry content, so the address is the only datum.

use std::fmt;

/// Longest accepted address in bytes (Go `auth.maxPushAddress`, Postgres `octet_length(push_address) <= 2048`).
pub const MAX_PUSH_ADDRESS: usize = 2048;

/// A push transport, with the wire names the client sends in `PUT /v1/devices/self/push`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, serde::Serialize, serde::Deserialize)]
pub enum PushKind {
    /// Firebase Cloud Messaging (`"fcm"`): the address is a registration token.
    #[serde(rename = "fcm")]
    Fcm,
    /// UnifiedPush (`"unifiedpush"`): the address is an `https://` endpoint URL chosen by the distributor.
    #[serde(rename = "unifiedpush")]
    UnifiedPush,
}

impl PushKind {
    /// The wire / storage name (`fcm`, `unifiedpush`).
    pub const fn as_str(self) -> &'static str {
        match self {
            PushKind::Fcm => "fcm",
            PushKind::UnifiedPush => "unifiedpush",
        }
    }

    /// Parses a wire name exactly (case-sensitive, like Go's `store.PushKind` comparison).
    pub fn parse(s: &str) -> Option<PushKind> {
        match s {
            "fcm" => Some(PushKind::Fcm),
            "unifiedpush" => Some(PushKind::UnifiedPush),
            _ => None,
        }
    }
}

impl fmt::Display for PushKind {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

/// Why an endpoint was refused; the messages are the Go gateway's, so `auth: invalid request: <message>` can be
/// produced verbatim by the HTTP layer.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum InvalidEndpoint {
    /// `kind` is not exactly `fcm` or `unifiedpush`.
    #[error("unknown push kind")]
    Kind,
    /// Empty address, or longer than [`MAX_PUSH_ADDRESS`] bytes.
    #[error("push address")]
    Address,
    /// A UnifiedPush address that does not start with `https://`.
    #[error("UnifiedPush endpoints must be https URLs")]
    NotHttps,
}

/// A device's wake-up address. `Debug` never prints the address: an FCM token or a UnifiedPush URL is a bearer
/// capability for waking the device.
#[derive(Clone, PartialEq, Eq)]
pub struct PushEndpoint {
    /// The transport.
    pub kind: PushKind,
    /// The FCM registration token or the UnifiedPush endpoint URL.
    pub address: String,
}

impl PushEndpoint {
    /// Validates `(kind, address)` exactly as Go `auth.Service.SetPushEndpoint` does, in the same order: kind, then
    /// address length (bytes), then the case-sensitive `https://` prefix for UnifiedPush. FCM tokens are otherwise
    /// unvalidated.
    pub fn new(kind: &str, address: impl Into<String>) -> Result<PushEndpoint, InvalidEndpoint> {
        let kind = PushKind::parse(kind).ok_or(InvalidEndpoint::Kind)?;
        let address = address.into();
        if address.is_empty() || address.len() > MAX_PUSH_ADDRESS {
            return Err(InvalidEndpoint::Address);
        }
        if kind == PushKind::UnifiedPush && !address.starts_with("https://") {
            return Err(InvalidEndpoint::NotHttps);
        }
        Ok(PushEndpoint { kind, address })
    }

    /// An FCM endpoint (no validation; use [`PushEndpoint::new`] for client input).
    pub fn fcm(token: impl Into<String>) -> PushEndpoint {
        PushEndpoint { kind: PushKind::Fcm, address: token.into() }
    }

    /// A UnifiedPush endpoint (no validation; use [`PushEndpoint::new`] for client input).
    pub fn unifiedpush(url: impl Into<String>) -> PushEndpoint {
        PushEndpoint { kind: PushKind::UnifiedPush, address: url.into() }
    }
}

impl fmt::Debug for PushEndpoint {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "PushEndpoint {{ kind: {}, address: <{} bytes> }}", self.kind, self.address.len())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The validation half of Go `TestPushEndpointRegistry` (the HTTP half belongs to the auth service): `apns`, an
    /// empty address and an `http://` UnifiedPush endpoint are refused; an https UnifiedPush endpoint is accepted.
    #[test]
    fn go_push_endpoint_registry_validation() {
        assert_eq!(PushEndpoint::new("apns", "tok"), Err(InvalidEndpoint::Kind));
        assert_eq!(PushEndpoint::new("fcm", ""), Err(InvalidEndpoint::Address));
        assert_eq!(PushEndpoint::new("unifiedpush", "http://up.example/x"), Err(InvalidEndpoint::NotHttps));
        let ok = PushEndpoint::new("unifiedpush", "https://up.example/x");
        assert_eq!(ok, Ok(PushEndpoint::unifiedpush("https://up.example/x")));
    }

    #[test]
    fn validation_order_and_edges_match_go() {
        // Kind is checked first, even when the address is also bad.
        assert_eq!(PushEndpoint::new("FCM", ""), Err(InvalidEndpoint::Kind));
        assert_eq!(PushEndpoint::new("UnifiedPush", "https://x"), Err(InvalidEndpoint::Kind));
        // Length before scheme; the limit counts bytes, not characters.
        assert_eq!(PushEndpoint::new("unifiedpush", "h".repeat(2049)), Err(InvalidEndpoint::Address));
        let two_byte = "é".repeat(1025);
        assert_eq!(two_byte.chars().count(), 1025);
        assert_eq!(PushEndpoint::new("fcm", two_byte), Err(InvalidEndpoint::Address));
        assert!(PushEndpoint::new("fcm", "t".repeat(2048)).is_ok());
        // The prefix check is case-sensitive.
        assert_eq!(PushEndpoint::new("unifiedpush", "HTTPS://up.example"), Err(InvalidEndpoint::NotHttps));
        // FCM tokens are not otherwise validated.
        assert!(PushEndpoint::new("fcm", "http://not-a-token").is_ok());
        assert_eq!(InvalidEndpoint::NotHttps.to_string(), "UnifiedPush endpoints must be https URLs");
        assert_eq!(InvalidEndpoint::Kind.to_string(), "unknown push kind");
        assert_eq!(InvalidEndpoint::Address.to_string(), "push address");
    }

    #[test]
    fn kind_wire_names_round_trip() {
        for k in [PushKind::Fcm, PushKind::UnifiedPush] {
            assert_eq!(PushKind::parse(k.as_str()), Some(k));
            let json = serde_json::to_string(&k).unwrap_or_default();
            assert_eq!(json, format!("\"{}\"", k.as_str()));
            assert_eq!(serde_json::from_str::<PushKind>(&json).ok(), Some(k));
        }
        assert_eq!(PushKind::parse("apns"), None);
    }

    #[test]
    fn debug_never_prints_the_address() {
        let e = PushEndpoint::fcm("secret-registration-token");
        let s = format!("{e:?}");
        assert!(!s.contains("secret"), "{s}");
        assert!(s.contains("25 bytes"), "{s}");
    }
}
