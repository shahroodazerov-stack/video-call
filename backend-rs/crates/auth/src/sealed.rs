//! Sealed-sender certificates (closes gap G11): `GET /v1/certificate/sender` attests "account A, device D owns
//! identity key K until T". The client puts the certificate *inside* a sealed envelope
//! (`EncryptedMessage.UNIDENTIFIED_SENDER`), so stored mailbox rows and the recipient's envelope carry no sender, and
//! only the recipient, after decrypting, learns who wrote. The relay already strips the sender of such envelopes.
//!
//! Byte formats are the client's (`core/crypto/.../sealed/SenderCertificate.kt`, big-endian, `u32`-length-prefixed
//! variable fields):
//!
//! * server certificate `= int(key_id) ‖ server_key[32] ‖ bytes(sig_root(str(SERVER_TAG) ‖ int(key_id) ‖ server_key))`
//! * sender certificate `= bytes(body) ‖ bytes(sig_server(body))`, with
//!   `body = str(SENDER_TAG) ‖ str(account) ‖ int(device) ‖ 0x01 ‖ identity[32] ‖ agreement[32] ‖ long(expires_ms)
//!   ‖ bytes(server certificate)`.
//!
//! The trust root signs only the server key, so the server key can rotate under the same root (clients pin the root).

use ed25519_dalek::{Signer, SigningKey};
use std::time::Duration;

const SERVER_TAG: &str = "Aether_ServerCertificate_v1";
const SENDER_TAG: &str = "Aether_SenderCertificate_v1";
/// `IdentityKey.TYPE` on the client: an Ed25519 signing key followed by its X25519 agreement key.
const IDENTITY_TYPE: u8 = 0x01;

/// Issues sender certificates under one server key certified by the trust root.
pub struct SenderCertificates {
    root_public: [u8; 32],
    server: SigningKey,
    server_cert: Vec<u8>,
    ttl: Duration,
}

impl SenderCertificates {
    /// `root_seed` and `server_seed` are Ed25519 private key seeds; `key_id` names the server key for rotation.
    pub fn new(root_seed: &[u8; 32], server_seed: &[u8; 32], key_id: u32, ttl: Duration) -> SenderCertificates {
        let root = SigningKey::from_bytes(root_seed);
        let server = SigningKey::from_bytes(server_seed);
        let server_public = server.verifying_key().to_bytes();
        let mut body = Vec::with_capacity(4 + SERVER_TAG.len() + 4 + 32);
        put_str(&mut body, SERVER_TAG);
        body.extend_from_slice(&key_id.to_be_bytes());
        body.extend_from_slice(&server_public);
        let signature = root.sign(&body).to_bytes();
        let mut server_cert = Vec::with_capacity(4 + 32 + 4 + 64);
        server_cert.extend_from_slice(&key_id.to_be_bytes());
        server_cert.extend_from_slice(&server_public);
        put_bytes(&mut server_cert, &signature);
        SenderCertificates { root_public: root.verifying_key().to_bytes(), server, server_cert, ttl }
    }

    /// The Ed25519 public key clients pin to validate every certificate chain.
    pub fn trust_root(&self) -> [u8; 32] {
        self.root_public
    }

    /// How long an issued certificate stays valid.
    pub fn ttl(&self) -> Duration {
        self.ttl
    }

    /// A certificate for `account`/`device` owning `identity` (Ed25519) with `agreement` (X25519), valid until
    /// `expires_at_ms`.
    pub fn issue(
        &self,
        account: &str,
        device: u32,
        identity: &[u8; 32],
        agreement: &[u8; 32],
        expires_at_ms: i64,
    ) -> Vec<u8> {
        let mut body = Vec::with_capacity(160 + account.len() + self.server_cert.len());
        put_str(&mut body, SENDER_TAG);
        put_str(&mut body, account);
        body.extend_from_slice(&device.to_be_bytes());
        body.push(IDENTITY_TYPE);
        body.extend_from_slice(identity);
        body.extend_from_slice(agreement);
        body.extend_from_slice(&expires_at_ms.to_be_bytes());
        put_bytes(&mut body, &self.server_cert);
        let signature = self.server.sign(&body).to_bytes();
        let mut out = Vec::with_capacity(body.len() + 4 + 4 + 64);
        put_bytes(&mut out, &body);
        put_bytes(&mut out, &signature);
        out
    }
}

fn put_bytes(out: &mut Vec<u8>, b: &[u8]) {
    out.extend_from_slice(&(b.len() as u32).to_be_bytes());
    out.extend_from_slice(b);
}

fn put_str(out: &mut Vec<u8>, s: &str) {
    put_bytes(out, s.as_bytes());
}

#[cfg(test)]
mod tests {
    use super::*;
    use ed25519_dalek::{Signature, VerifyingKey};

    struct Reader<'a>(&'a [u8]);

    impl<'a> Reader<'a> {
        fn raw(&mut self, n: usize) -> &'a [u8] {
            let (h, t) = self.0.split_at(n);
            self.0 = t;
            h
        }
        fn u32(&mut self) -> u32 {
            u32::from_be_bytes(self.raw(4).try_into().unwrap())
        }
        fn bytes(&mut self) -> &'a [u8] {
            let n = self.u32() as usize;
            self.raw(n)
        }
    }

    #[test]
    fn chain_verifies_and_matches_the_client_layout() {
        let certs = SenderCertificates::new(&[1; 32], &[2; 32], 7, Duration::from_secs(86_400));
        let root = VerifyingKey::from_bytes(&certs.trust_root()).unwrap();
        let cert = certs.issue("01ARZ3NDEKTSV4RRFFQ69G5FAV", 3, &[4; 32], &[5; 32], 1_700_000_000_000);

        let mut outer = Reader(&cert);
        let body = outer.bytes();
        let signature = outer.bytes();
        assert!(outer.0.is_empty());

        let mut r = Reader(body);
        assert_eq!(r.bytes(), SENDER_TAG.as_bytes());
        assert_eq!(r.bytes(), b"01ARZ3NDEKTSV4RRFFQ69G5FAV");
        assert_eq!(r.u32(), 3);
        assert_eq!(r.raw(1), [IDENTITY_TYPE]);
        assert_eq!(r.raw(32), [4; 32]);
        assert_eq!(r.raw(32), [5; 32]);
        assert_eq!(i64::from_be_bytes(r.raw(8).try_into().unwrap()), 1_700_000_000_000);
        let mut server = Reader(r.bytes());
        assert!(r.0.is_empty());
        assert_eq!(server.u32(), 7);
        let server_key = VerifyingKey::from_bytes(server.raw(32).try_into().unwrap()).unwrap();
        let server_sig = Signature::from_slice(server.bytes()).unwrap();
        assert!(server.0.is_empty());

        let mut server_body = Vec::new();
        put_str(&mut server_body, SERVER_TAG);
        server_body.extend_from_slice(&7u32.to_be_bytes());
        server_body.extend_from_slice(server_key.as_bytes());
        root.verify_strict(&server_body, &server_sig).unwrap();
        server_key.verify_strict(body, &Signature::from_slice(signature).unwrap()).unwrap();
        // A tampered body no longer verifies.
        let mut forged = body.to_vec();
        forged[40] ^= 1;
        assert!(server_key.verify_strict(&forged, &Signature::from_slice(signature).unwrap()).is_err());
    }
}

#[cfg(test)]
mod fixture {
    #[test]
    #[ignore = "prints the cross-language fixture used by the Android SenderCertificate test"]
    #[allow(clippy::print_stdout)]
    fn print_fixture() {
        let certs = super::SenderCertificates::new(&[7; 32], &[8; 32], 1, std::time::Duration::from_secs(1));
        let identity = ed25519_dalek::SigningKey::from_bytes(&[4; 32]).verifying_key().to_bytes();
        let cert = certs.issue("01ARZ3NDEKTSV4RRFFQ69G5FAV", 2, &identity, &[5; 32], 1_900_000_000_000);
        let hex = |b: &[u8]| b.iter().map(|x| format!("{x:02x}")).collect::<String>();
        println!("ROOT={}\nIDENTITY={}\nCERT={}", hex(&certs.trust_root()), hex(&identity), hex(&cert));
    }
}
