//! TLS 1.3 configuration: a certificate chain and key from PEM files, or a freshly generated ECDSA P-256
//! self-signed development certificate (as the Go gateway does) when none is configured.
//!
//! Only TLS 1.3 is enabled, on the pure-Rust graviola provider: its hand-scheduled AES-GCM (AES-NI + PCLMULQDQ),
//! X25519 and P-256 cost about a third of ring's handshake CPU on Zen 1 and it offers the X25519MLKEM768
//! post-quantum hybrid group first. Stateless session tickets let reconnecting phones resume without a full
//! handshake and keep no per-client state on the server.

use graviola::hashing::Sha256;
use graviola::signing::ecdsa::{P256, SigningKey};
use rustls::ServerConfig;
use rustls_pki_types::pem::PemObject;
use rustls_pki_types::{CertificateDer, PrivateKeyDer};
use std::sync::Arc;

/// TLS setup failures (fatal at startup).
#[derive(Debug, thiserror::Error)]
pub enum TlsError {
    #[error("read {path}: {source}")]
    Read { path: String, source: std::io::Error },
    #[error("parse {path}: {message}")]
    Parse { path: String, message: String },
    #[error("tls: {0}")]
    Rustls(#[from] rustls::Error),
    #[error("self-signed certificate: {0}")]
    SelfSigned(String),
    #[error("quic: {0}")]
    Quic(String),
}

/// Hosts the development certificate is valid for (Go `LoadTLS` defaults plus extras).
pub const DEV_HOSTS: [&str; 4] = ["localhost", "gateway", "127.0.0.1", "::1"];

/// The gateway's certificate chain and key, loaded (or generated) once and shared by every TLS listener: TCP,
/// QUIC and TURN-over-TLS present the same certificate, which a client pinning it requires.
pub struct Identity {
    pub(crate) certs: Vec<CertificateDer<'static>>,
    key: PrivateKeyDer<'static>,
}

impl Identity {
    /// Loads the PEM pair, or generates the development certificate when neither file is configured.
    pub fn load(cert_file: Option<&str>, key_file: Option<&str>, extra_hosts: &[String]) -> Result<Self, TlsError> {
        let (certs, key) = match (cert_file, key_file) {
            (Some(c), Some(k)) => load_pem(c, k)?,
            _ => self_signed(extra_hosts)?,
        };
        Ok(Identity { certs, key })
    }
}

/// Builds the TCP/TLS server configuration advertising `alpn` (e.g. `h2`, `http/1.1`).
pub fn server_config(id: &Identity, alpn: &[&[u8]]) -> Result<Arc<ServerConfig>, TlsError> {
    let provider = Arc::new(rustls_graviola::default_provider());
    let mut cfg = ServerConfig::builder_with_provider(provider)
        .with_protocol_versions(&[&rustls::version::TLS13])?
        .with_no_client_auth()
        .with_single_cert(id.certs.clone(), id.key.clone_key())?;
    cfg.alpn_protocols = alpn.iter().map(|p| p.to_vec()).collect();
    cfg.ticketer = rustls_graviola::Ticketer::new()?;
    // Tickets replace the server-side session cache, which would otherwise grow with every client.
    cfg.session_storage = Arc::new(rustls::server::NoServerSessionStorage {});
    cfg.send_tls13_tickets = 2;
    Ok(Arc::new(cfg))
}

/// Builds the QUIC (HTTP/3) server configuration.
///
/// The handshake (key exchange incl. X25519MLKEM768, signatures, randomness) stays on graviola; only the record
/// layer comes from *ring*, whose TLS 1.3 suites carry the QUIC packet- and header-protection hooks that graviola's
/// do not (and quinn's rustls integration is bound to *ring* anyway). 0-RTT stays off, as in the Go gateway:
/// replayable early data is not worth one round trip on a long-lived relay connection.
pub fn quic_config(id: &Identity) -> Result<quinn::crypto::rustls::QuicServerConfig, TlsError> {
    use rustls::crypto::ring::cipher_suite;
    let provider = Arc::new(rustls::crypto::CryptoProvider {
        cipher_suites: vec![
            cipher_suite::TLS13_AES_128_GCM_SHA256,
            cipher_suite::TLS13_AES_256_GCM_SHA384,
            cipher_suite::TLS13_CHACHA20_POLY1305_SHA256,
        ],
        ..rustls_graviola::default_provider()
    });
    let mut cfg = ServerConfig::builder_with_provider(provider)
        .with_protocol_versions(&[&rustls::version::TLS13])?
        .with_no_client_auth()
        .with_single_cert(id.certs.clone(), id.key.clone_key())?;
    cfg.alpn_protocols = vec![b"h3".to_vec()];
    cfg.ticketer = rustls::crypto::ring::Ticketer::new()?;
    cfg.session_storage = Arc::new(rustls::server::NoServerSessionStorage {});
    cfg.send_tls13_tickets = 2;
    cfg.max_early_data_size = 0;
    quinn::crypto::rustls::QuicServerConfig::try_from(cfg).map_err(|e| TlsError::Quic(e.to_string()))
}

fn load_pem(
    cert_file: &str,
    key_file: &str,
) -> Result<(Vec<CertificateDer<'static>>, PrivateKeyDer<'static>), TlsError> {
    let read = |path: &str| std::fs::read(path).map_err(|source| TlsError::Read { path: path.to_owned(), source });
    let cert_pem = read(cert_file)?;
    let key_pem = read(key_file)?;
    let certs: Vec<CertificateDer<'static>> = CertificateDer::pem_slice_iter(&cert_pem)
        .collect::<Result<_, _>>()
        .map_err(|e| TlsError::Parse { path: cert_file.to_owned(), message: e.to_string() })?;
    if certs.is_empty() {
        return Err(TlsError::Parse { path: cert_file.to_owned(), message: "no certificate".into() });
    }
    let key = PrivateKeyDer::from_pem_slice(&key_pem)
        .map_err(|e| TlsError::Parse { path: key_file.to_owned(), message: e.to_string() })?;
    Ok((certs, key))
}

fn self_signed(extra_hosts: &[String]) -> Result<(Vec<CertificateDer<'static>>, PrivateKeyDer<'static>), TlsError> {
    let mut hosts: Vec<String> = DEV_HOSTS.iter().map(|h| (*h).to_owned()).collect();
    hosts.extend(extra_hosts.iter().cloned());
    let key = DevKey::generate()?;
    let mut params = rcgen::CertificateParams::new(hosts).map_err(|e| TlsError::SelfSigned(e.to_string()))?;
    params.distinguished_name.push(rcgen::DnType::CommonName, "aether-dev");
    params.distinguished_name.push(rcgen::DnType::OrganizationName, "Aether development");
    let now = std::time::SystemTime::now();
    params.not_before = (now - std::time::Duration::from_secs(3600)).into();
    params.not_after = (now + std::time::Duration::from_secs(90 * 24 * 3600)).into();
    params.key_usages = vec![rcgen::KeyUsagePurpose::DigitalSignature];
    params.extended_key_usages = vec![rcgen::ExtendedKeyUsagePurpose::ServerAuth];
    // A positive 127-bit random serial (RFC 5280 §4.1.2.2), as rcgen's own crypto backend would draw.
    let mut serial = [0u8; 16];
    graviola::random::fill(&mut serial).map_err(|e| TlsError::SelfSigned(format!("{e:?}")))?;
    serial[0] &= 0x7f;
    params.serial_number = Some(rcgen::SerialNumber::from_slice(&serial));
    let cert = params.self_signed(&key).map_err(|e| TlsError::SelfSigned(e.to_string()))?;
    let mut buf = [0u8; 256];
    let pkcs8 = key.key.to_pkcs8_der(&mut buf).map_err(|e| TlsError::SelfSigned(format!("{e:?}")))?;
    let der = PrivateKeyDer::try_from(pkcs8.to_vec()).map_err(|e| TlsError::SelfSigned(e.to_string()))?;
    Ok((vec![cert.der().clone()], der))
}

/// An ECDSA P-256 key generated and used by graviola, signing the development certificate through rcgen's
/// `SigningKey` hook so no second cryptography library is linked.
struct DevKey {
    key: SigningKey<P256>,
    public: [u8; 65],
}

impl DevKey {
    fn generate() -> Result<Self, TlsError> {
        let key = SigningKey::<P256>::generate().map_err(|e| TlsError::SelfSigned(format!("{e:?}")))?;
        let public = key.private_key.public_key_uncompressed();
        Ok(Self { key, public })
    }
}

impl rcgen::PublicKeyData for DevKey {
    fn der_bytes(&self) -> &[u8] {
        &self.public
    }

    fn algorithm(&self) -> &'static rcgen::SignatureAlgorithm {
        &rcgen::PKCS_ECDSA_P256_SHA256
    }
}

impl rcgen::SigningKey for DevKey {
    fn sign(&self, msg: &[u8]) -> Result<Vec<u8>, rcgen::Error> {
        let mut sig = [0u8; 80];
        let der = self.key.sign_asn1::<Sha256>(&[msg], &mut sig).map_err(|_| rcgen::Error::RemoteKeyError)?;
        Ok(der.to_vec())
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn self_signed_config_builds() {
        let id = super::Identity::load(None, None, &["example.test".into()]).unwrap();
        let cfg = super::server_config(&id, &[b"h2", b"http/1.1"]);
        assert!(cfg.is_ok(), "{:?}", cfg.err());
        assert!(super::quic_config(&id).is_ok());
    }

    #[test]
    fn dev_certificate_signature_verifies() {
        use graviola::signing::ecdsa::VerifyingKey;
        let key = super::DevKey::generate().unwrap();
        let sig = rcgen::SigningKey::sign(&key, b"aether").unwrap();
        let vk = VerifyingKey::<graviola::signing::ecdsa::P256>::from_x962_uncompressed(&key.public).unwrap();
        vk.verify_asn1::<graviola::hashing::Sha256>(&[b"aether"], &sig).unwrap();
    }
}
