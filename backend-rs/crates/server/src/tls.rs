//! TLS 1.3 configuration: a certificate chain and key from PEM files, or a freshly generated ECDSA P-256
//! self-signed development certificate (as the Go gateway does) when none is configured.
//!
//! Only TLS 1.3 with the ring provider is enabled: AES-GCM runs on AES-NI + PCLMULQDQ on the Ryzen 2400G and an
//! ECDSA P-256 handshake costs a fraction of RSA. Stateless session tickets let reconnecting phones resume without
//! a full handshake.

use rustls::ServerConfig;
use rustls::crypto::ring;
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
}

/// Hosts the development certificate is valid for (Go `LoadTLS` defaults plus extras).
pub const DEV_HOSTS: [&str; 4] = ["localhost", "gateway", "127.0.0.1", "::1"];

/// Builds the server configuration advertising `alpn` (e.g. `h2`, `http/1.1`).
pub fn server_config(
    cert_file: Option<&str>,
    key_file: Option<&str>,
    extra_hosts: &[String],
    alpn: &[&[u8]],
) -> Result<Arc<ServerConfig>, TlsError> {
    let (certs, key) = match (cert_file, key_file) {
        (Some(c), Some(k)) => load_pem(c, k)?,
        _ => self_signed(extra_hosts)?,
    };
    let provider = Arc::new(ring::default_provider());
    let mut cfg = ServerConfig::builder_with_provider(provider)
        .with_protocol_versions(&[&rustls::version::TLS13])?
        .with_no_client_auth()
        .with_single_cert(certs, key)?;
    cfg.alpn_protocols = alpn.iter().map(|p| p.to_vec()).collect();
    cfg.ticketer = ring::Ticketer::new()?;
    // Tickets replace the server-side session cache, which would otherwise grow with every client.
    cfg.session_storage = Arc::new(rustls::server::NoServerSessionStorage {});
    cfg.send_tls13_tickets = 2;
    Ok(Arc::new(cfg))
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
    let key = rcgen::KeyPair::generate_for(&rcgen::PKCS_ECDSA_P256_SHA256)
        .map_err(|e| TlsError::SelfSigned(e.to_string()))?;
    let mut params = rcgen::CertificateParams::new(hosts).map_err(|e| TlsError::SelfSigned(e.to_string()))?;
    params.distinguished_name.push(rcgen::DnType::CommonName, "aether-dev");
    params.distinguished_name.push(rcgen::DnType::OrganizationName, "Aether development");
    let now = std::time::SystemTime::now();
    params.not_before = (now - std::time::Duration::from_secs(3600)).into();
    params.not_after = (now + std::time::Duration::from_secs(90 * 24 * 3600)).into();
    params.key_usages = vec![rcgen::KeyUsagePurpose::DigitalSignature];
    params.extended_key_usages = vec![rcgen::ExtendedKeyUsagePurpose::ServerAuth];
    let cert = params.self_signed(&key).map_err(|e| TlsError::SelfSigned(e.to_string()))?;
    let key = PrivateKeyDer::try_from(key.serialize_der()).map_err(|e| TlsError::SelfSigned(e.to_string()))?;
    Ok((vec![cert.der().clone()], key))
}

#[cfg(test)]
mod tests {
    #[test]
    fn self_signed_config_builds() {
        let cfg = super::server_config(None, None, &["example.test".into()], &[b"h2", b"http/1.1"]);
        assert!(cfg.is_ok(), "{:?}", cfg.err());
    }
}
