//! Signed `aether-bridge://v1/<base64url>` bridge descriptors.
//!
//! A bridge descriptor gives an Android client everything needed to reach a replaceable
//! stealth edge bridge (or CDN front) without ever shipping or resolving the hidden origin
//! gateway IP or domain.

use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use ring::signature::{ED25519, Ed25519KeyPair, UnparsedPublicKey};
use serde::{Deserialize, Serialize};
use thiserror::Error;

pub const URI_PREFIX: &str = "aether-bridge://v1/";
const SIGN_DOMAIN: &[u8] = b"aether-bridge-descriptor-v1\0";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum BridgeMode {
    /// REALITY-style TLS 1.3 stealth directly to a bridge VPS (or domestic Iran NIN hop) on TCP/443.
    Reality,
    /// CDN-fronted HTTPS/WebSocket to Cloudflare, Fastly, ArvanCloud, or reverse proxy.
    CdnWs,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct BridgeDescriptor {
    /// Stable local identifier (e.g. "tehran-hop-1", "cf-front-a").
    pub id: String,
    pub mode: BridgeMode,
    /// Pinned IPv4/IPv6 literal (zero DNS) or CDN front hostname. Never the origin gateway host.
    pub endpoint_host: String,
    pub port: u16,
    /// Genuine innocent SNI sent in TLS ClientHello (e.g. a real cover website or CDN edge domain).
    pub cover_sni: String,
    /// Optional HTTP `Host` header for CDN fronting (e.g. worker/origin host routed by CDN).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub host_header: Option<String>,
    /// Optional innocent HTTP path for CDN mode (default `/api/v2/events`).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cover_path: Option<String>,
    /// 32-byte static X25519 public key of the bridge (base64url).
    pub bridge_pubkey: String,
    /// 4-byte operator short ID (8 lowercase hex chars).
    pub short_id: String,
    /// Optional SHA-256 SPKI pin (`sha256/<b64>`) for CDN TLS validation.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub spki_pin: Option<String>,
    /// Priority weight (higher preferred during pool selection).
    #[serde(default = "default_weight")]
    pub weight: u16,
    /// Optional expiry Unix timestamp in seconds (0 = no expiry).
    #[serde(default)]
    pub expires_at_s: u64,
    /// Optional base64url Ed25519 signature over `SIGN_DOMAIN || canonical_payload`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub signature: Option<String>,
}

fn default_weight() -> u16 {
    100
}

#[derive(Debug, Error)]
pub enum DescriptorError {
    #[error("invalid bridge URI prefix")]
    Prefix,
    #[error("invalid base64url payload")]
    Base64,
    #[error("invalid descriptor JSON: {0}")]
    Json(String),
    #[error("invalid descriptor field: {0}")]
    Field(&'static str),
    #[error("invalid bridge signature")]
    Signature,
    #[error("bridge descriptor expired")]
    Expired,
}

impl BridgeDescriptor {
    /// Decodes the 32-byte X25519 bridge public key.
    pub fn pubkey_bytes(&self) -> Result<[u8; 32], DescriptorError> {
        let raw = URL_SAFE_NO_PAD.decode(&self.bridge_pubkey).map_err(|_| DescriptorError::Field("bridge_pubkey"))?;
        <[u8; 32]>::try_from(raw.as_slice()).map_err(|_| DescriptorError::Field("bridge_pubkey"))
    }

    /// Decodes the 4-byte short ID from 8 hex characters.
    pub fn short_id_bytes(&self) -> Result<[u8; 4], DescriptorError> {
        if self.short_id.len() != 8 {
            return Err(DescriptorError::Field("short_id"));
        }
        let mut out = [0u8; 4];
        for (i, slot) in out.iter_mut().enumerate() {
            *slot = u8::from_str_radix(&self.short_id[i * 2..i * 2 + 2], 16)
                .map_err(|_| DescriptorError::Field("short_id"))?;
        }
        Ok(out)
    }

    /// Validates structural fields (never permits blank cover SNI, port 0, or malformed keys).
    pub fn validate(&self, now_s: u64) -> Result<(), DescriptorError> {
        if self.id.is_empty() || self.id.len() > 64 {
            return Err(DescriptorError::Field("id"));
        }
        if self.endpoint_host.is_empty() || self.endpoint_host.len() > 253 || self.endpoint_host.contains('/') {
            return Err(DescriptorError::Field("endpoint_host"));
        }
        if self.port == 0 {
            return Err(DescriptorError::Field("port"));
        }
        if self.cover_sni.is_empty() || self.cover_sni.len() > 253 || self.cover_sni.contains('/') {
            return Err(DescriptorError::Field("cover_sni"));
        }
        if self.expires_at_s != 0 && now_s > self.expires_at_s {
            return Err(DescriptorError::Expired);
        }
        let _ = self.pubkey_bytes()?;
        let _ = self.short_id_bytes()?;
        if let Some(path) = &self.cover_path
            && (!path.starts_with('/') || path.contains('\r') || path.contains('\n'))
        {
            return Err(DescriptorError::Field("cover_path"));
        }
        Ok(())
    }

    /// Canonical signing bytes (all fields except `signature`).
    fn signing_bytes(&self) -> Result<Vec<u8>, DescriptorError> {
        let mut unsigned = self.clone();
        unsigned.signature = None;
        let json = serde_json::to_vec(&unsigned).map_err(|e| DescriptorError::Json(e.to_string()))?;
        let mut msg = Vec::with_capacity(SIGN_DOMAIN.len() + json.len());
        msg.extend_from_slice(SIGN_DOMAIN);
        msg.extend_from_slice(&json);
        Ok(msg)
    }

    /// Signs this descriptor with an operator Ed25519 keypair.
    pub fn sign(&mut self, keypair: &Ed25519KeyPair) -> Result<(), DescriptorError> {
        let msg = self.signing_bytes()?;
        let sig = keypair.sign(&msg);
        self.signature = Some(URL_SAFE_NO_PAD.encode(sig.as_ref()));
        Ok(())
    }

    /// Verifies the operator Ed25519 signature against `operator_pubkey` (32 bytes).
    pub fn verify_signature(&self, operator_pubkey: &[u8; 32]) -> Result<(), DescriptorError> {
        let sig_b64 = self.signature.as_deref().ok_or(DescriptorError::Signature)?;
        let sig = URL_SAFE_NO_PAD.decode(sig_b64).map_err(|_| DescriptorError::Signature)?;
        let msg = self.signing_bytes()?;
        UnparsedPublicKey::new(&ED25519, operator_pubkey)
            .verify(&msg, &sig)
            .map_err(|_| DescriptorError::Signature)
    }

    /// Serializes to an `aether-bridge://v1/<base64url>` URI.
    pub fn to_uri(&self) -> Result<String, DescriptorError> {
        let json = serde_json::to_vec(self).map_err(|e| DescriptorError::Json(e.to_string()))?;
        Ok(format!("{URI_PREFIX}{}", URL_SAFE_NO_PAD.encode(json)))
    }

    /// Parses and validates an `aether-bridge://v1/<base64url>` URI.
    pub fn from_uri(uri: &str, now_s: u64) -> Result<Self, DescriptorError> {
        let encoded = uri.trim().strip_prefix(URI_PREFIX).ok_or(DescriptorError::Prefix)?;
        if encoded.len() > 8192 {
            return Err(DescriptorError::Base64);
        }
        let raw = URL_SAFE_NO_PAD.decode(encoded).map_err(|_| DescriptorError::Base64)?;
        let desc: Self = serde_json::from_slice(&raw).map_err(|e| DescriptorError::Json(e.to_string()))?;
        desc.validate(now_s)?;
        Ok(desc)
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;
    use ring::rand::SystemRandom;
    use ring::signature::KeyPair;

    #[test]
    fn bridge_uri_round_trip_and_signature_verification() {
        let rng = SystemRandom::new();
        let pkcs8 = Ed25519KeyPair::generate_pkcs8(&rng).unwrap();
        let kp = Ed25519KeyPair::from_pkcs8(pkcs8.as_ref()).unwrap();
        let op_pub: [u8; 32] = kp.public_key().as_ref().try_into().unwrap();

        let mut desc = BridgeDescriptor {
            id: "edge-eu-1".into(),
            mode: BridgeMode::Reality,
            endpoint_host: "203.0.113.42".into(),
            port: 443,
            cover_sni: "www.example.org".into(),
            host_header: None,
            cover_path: None,
            bridge_pubkey: URL_SAFE_NO_PAD.encode([0x42u8; 32]),
            short_id: "0a1b2c3d".into(),
            spki_pin: None,
            weight: 100,
            expires_at_s: 2_000_000_000,
            signature: None,
        };
        desc.sign(&kp).unwrap();
        let uri = desc.to_uri().unwrap();
        assert!(uri.starts_with(URI_PREFIX));

        let parsed = BridgeDescriptor::from_uri(&uri, 1_800_000_000).unwrap();
        parsed.verify_signature(&op_pub).unwrap();
        assert_eq!(parsed.short_id_bytes().unwrap(), [0x0a, 0x1b, 0x2c, 0x3d]);
        assert_eq!(parsed.pubkey_bytes().unwrap(), [0x42u8; 32]);

        // Tampering fails verification.
        let mut tampered = parsed.clone();
        tampered.endpoint_host = "198.51.100.1".into();
        assert!(tampered.verify_signature(&op_pub).is_err());

        // Expiry is enforced.
        assert!(BridgeDescriptor::from_uri(&uri, 2_000_000_001).is_err());
    }
}
