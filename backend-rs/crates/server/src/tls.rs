//! TLS 1.3 configuration: a certificate chain and key from PEM files, or a freshly generated ECDSA P-256
//! self-signed development certificate (as the Go gateway does) when none is configured.
//!
//! Only TLS 1.3 is enabled, on the pure-Rust graviola provider: its hand-scheduled AES-GCM (AES-NI + PCLMULQDQ),
//! X25519 and P-256 cost about a third of ring's handshake CPU on Zen 1 and it offers the X25519MLKEM768
//! post-quantum hybrid group first. Stateless session tickets let reconnecting phones resume without a full
//! handshake and keep no per-client state on the server.

use graviola::hashing::{Hash, Sha256};
use graviola::signing::ecdsa::{P256, SigningKey};
use rustls::ServerConfig;
use rustls::server::{ClientHello, ResolvesServerCert};
use rustls::sign::CertifiedKey;
use rustls_pki_types::pem::PemObject;
use rustls_pki_types::{CertificateDer, PrivateKeyDer};
use std::path::Path;
use std::sync::{Arc, PoisonError, RwLock};
use std::time::Duration;

/// How often configured certificate files are read again, so a renewal needs no restart.
const RELOAD_EVERY: Duration = Duration::from_secs(60);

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

const DEV_VALIDITY: Duration = Duration::from_secs(90 * 24 * 3600);
/// A pinned certificate cannot rotate without every phone connecting again.
const PINNED_VALIDITY: Duration = Duration::from_secs(20 * 365 * 24 * 3600);

/// Hosts the development certificate is valid for (Go `LoadTLS` defaults plus extras).
pub const DEV_HOSTS: [&str; 4] = ["localhost", "gateway", "127.0.0.1", "::1"];

/// The protocol a certificate authority asks for when it checks who holds an address (RFC 8737).
pub const ACME_ALPN: &[u8] = b"acme-tls/1";

/// The certificate every listener presents, swapped in place when it is renewed.
#[derive(Debug)]
pub struct Certificate {
    live: RwLock<Arc<CertifiedKey>>,
    /// Presented only to an authority's check, while an order is open.
    challenge: RwLock<Option<Arc<CertifiedKey>>>,
}

impl Certificate {
    fn new(certified: Arc<CertifiedKey>) -> Arc<Self> {
        Arc::new(Self { live: RwLock::new(certified), challenge: RwLock::new(None) })
    }

    pub(crate) fn current(&self) -> Arc<CertifiedKey> {
        self.live.read().unwrap_or_else(PoisonError::into_inner).clone()
    }

    pub(crate) fn replace(&self, key: Arc<CertifiedKey>) {
        *self.live.write().unwrap_or_else(PoisonError::into_inner) = key;
    }

    fn set_challenge(&self, key: Option<Arc<CertifiedKey>>) {
        *self.challenge.write().unwrap_or_else(PoisonError::into_inner) = key;
    }

    pub(crate) fn clear_challenge(&self) {
        self.set_challenge(None);
    }

    /// The leaf certificate in use (what tests pin).
    #[cfg(test)]
    pub(crate) fn leaf(&self) -> CertificateDer<'static> {
        self.current().cert[0].clone()
    }

    /// Unix time at which the certificate in use stops being valid.
    pub fn expires_at(&self) -> Option<i64> {
        self.current().cert.first().and_then(|c| not_after(c))
    }
}

impl ResolvesServerCert for Certificate {
    fn resolve(&self, hello: ClientHello<'_>) -> Option<Arc<CertifiedKey>> {
        if hello.alpn().is_some_and(|mut offered| offered.all(|p| p == ACME_ALPN)) {
            return self.challenge.read().unwrap_or_else(PoisonError::into_inner).clone();
        }
        Some(self.current())
    }
}

/// The gateway's certificate chain and key, shared by every TLS listener: TCP, QUIC and TURN-over-TLS present the
/// same certificate, which a client pinning it requires.
pub struct Identity {
    certificate: Arc<Certificate>,
    /// The configured files, when there are any.
    files: Option<(String, String)>,
    /// The kept self-signed pair, when this box made its own.
    own: Option<(Arc<CertifiedKey>, Arc<Vec<u8>>)>,
}

/// What it takes to get a public certificate over the gateway's own key.
pub struct Issuable {
    pub certificate: Arc<Certificate>,
    self_signed: Arc<CertifiedKey>,
    pkcs8: Arc<Vec<u8>>,
}

impl Issuable {
    /// Presents the self-signed certificate again.
    pub fn restore(&self) {
        self.certificate.replace(self.self_signed.clone());
    }

    /// Pairs a PEM chain with the gateway's key; an error when the chain is for another key.
    pub fn pair(&self, chain: &[u8]) -> Result<Arc<CertifiedKey>, TlsError> {
        let certs: Vec<CertificateDer<'static>> = CertificateDer::pem_slice_iter(chain)
            .collect::<Result<_, _>>()
            .map_err(|e| TlsError::Parse { path: "public certificate".into(), message: e.to_string() })?;
        let key = PrivateKeyDer::try_from(self.pkcs8.to_vec())
            .map_err(|e| TlsError::Parse { path: "key".into(), message: e.to_owned() })?;
        certify(certs, key)
    }

    /// Answers a TLS-ALPN-01 check for `ip` with `digest` of the key authorization (RFC 8737 §3).
    pub fn answer(&self, ip: std::net::IpAddr, digest: &[u8]) -> Result<(), TlsError> {
        let key = DevKey::generate()?;
        let mut params = address_params(ip)?;
        params.custom_extensions = vec![rcgen::CustomExtension::new_acme_identifier(digest)];
        let cert = params.self_signed(&key).map_err(|e| TlsError::SelfSigned(e.to_string()))?;
        // Not `certify`: its key check refuses the critical extension that makes this a challenge certificate.
        let signer = rustls_graviola::default_provider().key_provider.load_private_key(key.private_der()?)?;
        self.certificate.set_challenge(Some(Arc::new(CertifiedKey::new(vec![cert.der().clone()], signer))));
        Ok(())
    }

    /// A certificate signing request for `ip` over the gateway's key, DER.
    pub fn signing_request(&self, ip: std::net::IpAddr) -> Result<Vec<u8>, TlsError> {
        let key = DevKey::from_pkcs8(&self.pkcs8)?;
        let request = address_params(ip)?.serialize_request(&key).map_err(|e| TlsError::SelfSigned(e.to_string()))?;
        Ok(request.der().to_vec())
    }
}

/// Parameters naming only an address: authorities refuse a common name that is not one of the names.
fn address_params(ip: std::net::IpAddr) -> Result<rcgen::CertificateParams, TlsError> {
    let mut params =
        rcgen::CertificateParams::new(vec![ip.to_string()]).map_err(|e| TlsError::SelfSigned(e.to_string()))?;
    params.distinguished_name = rcgen::DistinguishedName::new();
    Ok(params)
}

impl Identity {
    /// Loads the PEM pair, or generates the development certificate when neither file is configured.
    pub fn load(cert_file: Option<&str>, key_file: Option<&str>, extra_hosts: &[String]) -> Result<Self, TlsError> {
        let (certified, files) = match (cert_file, key_file) {
            (Some(c), Some(k)) => {
                let (certs, key) = load_pem(c, k)?;
                (certify(certs, key)?, Some((c.to_owned(), k.to_owned())))
            }
            _ => {
                tracing::warn!(
                    "AETHER_TLS_CERT and AETHER_TLS_KEY are not set: serving a self-signed development certificate, \
                     which release builds of the app reject"
                );
                let (certs, key) = self_signed(extra_hosts, DEV_VALIDITY)?;
                (certify(certs, key)?, None)
            }
        };
        Ok(Identity { certificate: Certificate::new(certified), files, own: None })
    }

    /// [`Identity::load`], except that without configured files the self-signed certificate is created once
    /// under `dir` and reused: phones pin its key, so it must survive restarts.
    pub fn load_or_create(cert_file: Option<&str>, key_file: Option<&str>, dir: &Path) -> Result<Self, TlsError> {
        if cert_file.is_some() || key_file.is_some() {
            return Self::load(cert_file, key_file, &[]);
        }
        let (cert_path, key_path) = (dir.join("self-signed.crt.der"), dir.join("self-signed.key.der"));
        let (certs, key) = match (std::fs::read(&cert_path), std::fs::read(&key_path)) {
            (Ok(cert), Ok(key)) => {
                let key = PrivateKeyDer::try_from(key)
                    .map_err(|e| TlsError::Parse { path: key_path.display().to_string(), message: e.to_owned() })?;
                (vec![CertificateDer::from(cert)], key)
            }
            (Err(e), _) | (_, Err(e)) if e.kind() != std::io::ErrorKind::NotFound => {
                return Err(TlsError::Read { path: dir.display().to_string(), source: e });
            }
            _ => {
                let (certs, key) = self_signed(&[], PINNED_VALIDITY)?;
                let write = |path: &Path, bytes: &[u8]| {
                    write_private(path, bytes)
                        .map_err(|source| TlsError::Read { path: path.display().to_string(), source })
                };
                std::fs::create_dir_all(dir)
                    .map_err(|source| TlsError::Read { path: dir.display().to_string(), source })?;
                write(&key_path, key.secret_der())?;
                write(&cert_path, &certs[0])?;
                (certs, key)
            }
        };
        let pkcs8 = Arc::new(key.secret_der().to_vec());
        let certified = certify(certs, key)?;
        let own = Some((certified.clone(), pkcs8));
        Ok(Identity { certificate: Certificate::new(certified), files: None, own })
    }

    /// SHA-256 of the leaf's `SubjectPublicKeyInfo`: what a phone pins.
    pub fn public_key_sha256(&self) -> Option<[u8; 32]> {
        let cert = self.certificate.current().cert.first()?.clone();
        let spki = subject_public_key_info(&cert)?;
        let mut digest = [0u8; 32];
        digest.copy_from_slice(Sha256::hash(spki).as_ref());
        Some(digest)
    }

    /// The live certificate (for metrics).
    pub fn certificate(&self) -> Arc<Certificate> {
        self.certificate.clone()
    }

    /// `Some` for a self-signed identity kept on disk, which a public certificate can be layered over.
    pub fn issuable(&self) -> Option<Issuable> {
        self.own.as_ref().map(|(self_signed, pkcs8)| Issuable {
            certificate: self.certificate.clone(),
            self_signed: self_signed.clone(),
            pkcs8: pkcs8.clone(),
        })
    }

    /// Reads the files again and switches new handshakes over when they hold a different, matching pair; `true`
    /// when they did. A pair that does not load (half-written, key of another certificate) keeps the current one.
    fn reload(&self) -> Result<bool, TlsError> {
        let Some((c, k)) = &self.files else { return Ok(false) };
        let (certs, key) = load_pem(c, k)?;
        if certs == self.certificate.current().cert {
            return Ok(false);
        }
        self.certificate.replace(certify(certs, key)?);
        Ok(true)
    }

    /// Watches the configured files for as long as the process runs, so a renewed certificate takes effect
    /// without a restart (which would end relayed calls).
    pub fn watch(&self) {
        if self.files.is_none() {
            return;
        }
        let this = Identity { certificate: self.certificate.clone(), files: self.files.clone(), own: None };
        tokio::spawn(async move {
            let mut tick = tokio::time::interval(RELOAD_EVERY);
            tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
            tick.tick().await;
            loop {
                tick.tick().await;
                match this.reload() {
                    Ok(true) => tracing::info!("tls: certificate reloaded"),
                    Ok(false) => {}
                    Err(e) => tracing::error!(error = %e, "tls: cannot reload the certificate; keeping the old one"),
                }
            }
        });
    }
}

/// Checks that the key belongs to the leaf certificate and pairs them up.
fn certify(certs: Vec<CertificateDer<'static>>, key: PrivateKeyDer<'static>) -> Result<Arc<CertifiedKey>, TlsError> {
    if is_rsa(&key) {
        tracing::warn!(
            "the TLS key is RSA: every full handshake signs with it at roughly 13x the CPU of ECDSA P-256 \
             (3.6k vs 48k signatures/s per core), which caps how fast phones can reconnect after a restart; \
             issue an ECDSA P-256 certificate (e.g. certbot --key-type ecdsa)"
        );
    }
    Ok(Arc::new(CertifiedKey::from_der(certs, key, &rustls_graviola::default_provider())?))
}

/// One DER element: its tag, contents and whatever follows it.
fn der(input: &[u8]) -> Option<(u8, &[u8], &[u8])> {
    let (&tag, rest) = input.split_first()?;
    let (&first, mut rest) = rest.split_first()?;
    let mut len = usize::from(first);
    if first >= 0x80 {
        let n = usize::from(first & 0x7f);
        if n == 0 || n > 3 || rest.len() < n {
            return None;
        }
        len = rest[..n].iter().fold(0, |acc, &b| (acc << 8) | usize::from(b));
        rest = &rest[n..];
    }
    (rest.len() >= len).then(|| (tag, &rest[..len], &rest[len..]))
}

/// The whole `SubjectPublicKeyInfo` element, header included.
fn subject_public_key_info(cert: &[u8]) -> Option<&[u8]> {
    let (_, certificate, _) = der(cert)?;
    let (_, tbs, _) = der(certificate)?;
    // version [0] (absent in v1), serialNumber, signature, issuer, validity, subject.
    let (tag, _, mut rest) = der(tbs)?;
    for _ in 0..if tag == 0xa0 { 5 } else { 4 } {
        rest = der(rest)?.2;
    }
    let after = der(rest)?.2;
    Some(&rest[..rest.len() - after.len()])
}

/// Writes a file only its owner can read (on Windows it inherits the folder's permissions).
pub(crate) fn write_private(path: &Path, bytes: &[u8]) -> std::io::Result<()> {
    use std::io::Write as _;
    let mut options = std::fs::OpenOptions::new();
    options.write(true).create(true).truncate(true);
    #[cfg(unix)]
    std::os::unix::fs::OpenOptionsExt::mode(&mut options, 0o600);
    options.open(path)?.write_all(bytes)
}

/// `notAfter` of an X.509 certificate as Unix time.
fn not_after(cert: &[u8]) -> Option<i64> {
    let (_, certificate, _) = der(cert)?;
    let (_, tbs, _) = der(certificate)?;
    // version [0] (absent in v1), serialNumber, signature, issuer, validity.
    let (tag, _, mut rest) = der(tbs)?;
    for _ in 0..if tag == 0xa0 { 3 } else { 2 } {
        rest = der(rest)?.2;
    }
    let (_, validity, _) = der(rest)?;
    let (tag, time, _) = der(der(validity)?.2)?;
    let text = std::str::from_utf8(time).ok()?.strip_suffix('Z')?;
    if !text.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let (year, rest) = match (tag, text.len()) {
        // UTCTime: two-digit years from 1950 to 2049 (RFC 5280 §4.1.2.5.1).
        (0x17, 12) => {
            let y: i64 = text[..2].parse().ok()?;
            (if y < 50 { 2000 + y } else { 1900 + y }, &text[2..])
        }
        (0x18, 14) => (text[..4].parse().ok()?, &text[4..]),
        _ => return None,
    };
    let field = |i: usize| rest[i * 2..i * 2 + 2].parse::<i64>().ok();
    let (month, day) = (field(0)?, field(1)?);
    // Days since 1970-01-01 of a proleptic Gregorian date, counting years from March.
    let y = if month <= 2 { year - 1 } else { year };
    let day_of_year = (153 * ((month + 9) % 12) + 2) / 5 + day - 1;
    let days = y * 365 + y.div_euclid(4) - y.div_euclid(100) + y.div_euclid(400) + day_of_year - 719_468;
    Some(days * 86_400 + field(2)? * 3600 + field(3)? * 60 + field(4)?)
}

/// True for an RSA private key: PKCS#1, or PKCS#8 carrying the rsaEncryption OID (1.2.840.113549.1.1.1).
fn is_rsa(key: &PrivateKeyDer<'_>) -> bool {
    const RSA_ENCRYPTION: [u8; 11] = [0x06, 0x09, 0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x01, 0x01];
    match key {
        PrivateKeyDer::Pkcs1(_) => true,
        PrivateKeyDer::Pkcs8(k) => {
            // The algorithm identifier sits in the first few dozen bytes, ahead of the key material.
            let head = &k.secret_pkcs8_der()[..k.secret_pkcs8_der().len().min(32)];
            head.windows(RSA_ENCRYPTION.len()).any(|w| w == RSA_ENCRYPTION)
        }
        _ => false,
    }
}

/// Builds the TCP/TLS server configuration advertising `alpn` (e.g. `h2`, `http/1.1`).
pub fn server_config(id: &Identity, alpn: &[&[u8]]) -> Result<Arc<ServerConfig>, TlsError> {
    let provider = Arc::new(rustls_graviola::default_provider());
    let mut cfg = ServerConfig::builder_with_provider(provider)
        .with_protocol_versions(&[&rustls::version::TLS13])?
        .with_no_client_auth()
        .with_cert_resolver(id.certificate());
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
pub fn quic_config(id: &Identity, records: bool) -> Result<quinn::crypto::rustls::QuicServerConfig, TlsError> {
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
        .with_cert_resolver(id.certificate());
    cfg.alpn_protocols = vec![b"h3".to_vec()];
    if records {
        cfg.alpn_protocols.insert(0, aether_records::ALPN.to_vec());
    }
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

fn self_signed(
    extra_hosts: &[String],
    validity: Duration,
) -> Result<(Vec<CertificateDer<'static>>, PrivateKeyDer<'static>), TlsError> {
    let mut hosts: Vec<String> = DEV_HOSTS.iter().map(|h| (*h).to_owned()).collect();
    hosts.extend(extra_hosts.iter().cloned());
    let key = DevKey::generate()?;
    let mut params = rcgen::CertificateParams::new(hosts).map_err(|e| TlsError::SelfSigned(e.to_string()))?;
    params.distinguished_name.push(rcgen::DnType::CommonName, "aether-dev");
    params.distinguished_name.push(rcgen::DnType::OrganizationName, "Aether development");
    let now = std::time::SystemTime::now();
    params.not_before = (now - std::time::Duration::from_secs(3600)).into();
    params.not_after = (now + validity).into();
    params.key_usages = vec![rcgen::KeyUsagePurpose::DigitalSignature];
    params.extended_key_usages = vec![rcgen::ExtendedKeyUsagePurpose::ServerAuth];
    // A positive 127-bit random serial (RFC 5280 §4.1.2.2), as rcgen's own crypto backend would draw.
    let mut serial = [0u8; 16];
    graviola::random::fill(&mut serial).map_err(|e| TlsError::SelfSigned(format!("{e:?}")))?;
    serial[0] &= 0x7f;
    params.serial_number = Some(rcgen::SerialNumber::from_slice(&serial));
    let cert = params.self_signed(&key).map_err(|e| TlsError::SelfSigned(e.to_string()))?;
    Ok((vec![cert.der().clone()], key.private_der()?))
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

    fn from_pkcs8(der: &[u8]) -> Result<Self, TlsError> {
        let key = SigningKey::<P256>::from_pkcs8_der(der).map_err(|e| TlsError::SelfSigned(format!("{e:?}")))?;
        let public = key.private_key.public_key_uncompressed();
        Ok(Self { key, public })
    }

    fn private_der(&self) -> Result<PrivateKeyDer<'static>, TlsError> {
        let mut buf = [0u8; 256];
        let pkcs8 = self.key.to_pkcs8_der(&mut buf).map_err(|e| TlsError::SelfSigned(format!("{e:?}")))?;
        PrivateKeyDer::try_from(pkcs8.to_vec()).map_err(|e| TlsError::SelfSigned(e.to_string()))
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
    use rustls_pki_types::{PrivateKeyDer, PrivatePkcs1KeyDer, PrivatePkcs8KeyDer};

    #[test]
    fn mobile_client_interoperability() {
        use rustls::{HandshakeKind, NamedGroup};
        // Android 14 offered X25519 first and required a retry. Exercise that path
        // and the single-flight path without constraining the server provider.
        mobile_handshake(NamedGroup::X25519, HandshakeKind::FullWithHelloRetryRequest, false);
        let plain = mobile_handshake(NamedGroup::secp384r1, HandshakeKind::Full, false);
        let compressed = mobile_handshake(NamedGroup::secp384r1, HandshakeKind::Full, true);
        assert!(compressed < plain, "expected smaller certificate flight, got {compressed} vs {plain}");
    }

    fn mobile_handshake(initial: rustls::NamedGroup, expected: rustls::HandshakeKind, compress: bool) -> usize {
        use rustls::{ClientConfig, ClientConnection, NamedGroup, RootCertStore, ServerConnection};
        use std::sync::Arc;

        let id = super::Identity::load(None, None, &[]).unwrap();
        let cfg = super::server_config(&id, &[]).unwrap();
        let mut server = ServerConnection::new(cfg.clone()).unwrap();
        let mut mobile = rustls_graviola::default_provider();
        mobile
            .kx_groups
            .retain(|g| matches!(g.name(), NamedGroup::X25519 | NamedGroup::secp256r1 | NamedGroup::secp384r1));
        mobile.kx_groups.sort_by_key(|g| g.name() != initial);
        assert_eq!(mobile.kx_groups.len(), 3);
        let mut roots = RootCertStore::empty();
        roots.add(id.certificate().leaf()).unwrap();
        let mut client = ClientConfig::builder_with_provider(Arc::new(mobile))
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_root_certificates(roots)
            .with_no_client_auth();
        if !compress {
            client.cert_decompressors.clear();
        }
        let mut server_bytes = 0;
        let mut client = ClientConnection::new(Arc::new(client), "localhost".try_into().unwrap()).unwrap();
        let mut flights = 0;
        while client.is_handshaking() || server.is_handshaking() {
            assert!(flights < 3, "handshake did not complete");
            let mut hello = Vec::new();
            while client.wants_write() {
                client.write_tls(&mut hello).unwrap();
            }
            let mut input = hello.as_slice();
            while !input.is_empty() {
                assert_ne!(server.read_tls(&mut input).unwrap(), 0);
                server.process_new_packets().unwrap();
            }
            if !server.is_handshaking() {
                break;
            }
            let mut flight = Vec::new();
            while server.wants_write() {
                server.write_tls(&mut flight).unwrap();
            }
            server_bytes += flight.len();
            flights += 1;
            let mut input = flight.as_slice();
            while !input.is_empty() {
                assert_ne!(client.read_tls(&mut input).unwrap(), 0);
                client.process_new_packets().unwrap();
            }
        }
        assert!(!client.is_handshaking() && !server.is_handshaking());
        assert_eq!(server.handshake_kind(), Some(expected));
        assert_eq!(flights, if expected == rustls::HandshakeKind::Full { 1 } else { 2 });
        server_bytes
    }

    #[test]
    fn rsa_keys_are_recognised() {
        let (_, key) = super::self_signed(&[], super::DEV_VALIDITY).unwrap();
        assert!(!super::is_rsa(&key), "the development key is ECDSA");
        // PKCS#8 header of an RSA key: SEQUENCE, version 0, AlgorithmIdentifier { rsaEncryption, NULL }.
        let mut rsa8 = vec![0x30, 0x82, 0x04, 0xbd, 0x02, 0x01, 0x00, 0x30, 0x0d];
        rsa8.extend_from_slice(&[0x06, 0x09, 0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00]);
        rsa8.extend_from_slice(&[0x04, 0x82, 0x04, 0xa7, 0x30]);
        assert!(super::is_rsa(&PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(rsa8))));
        assert!(super::is_rsa(&PrivateKeyDer::Pkcs1(PrivatePkcs1KeyDer::from(vec![0x30, 0x82]))));
    }

    #[test]
    fn self_signed_config_builds() {
        let id = super::Identity::load(None, None, &["example.test".into()]).unwrap();
        let cfg = super::server_config(&id, &[b"h2", b"http/1.1"]);
        assert!(cfg.is_ok(), "{:?}", cfg.err());
        assert!(super::quic_config(&id, false).is_ok());
    }

    #[test]
    fn expiry_is_read_from_the_certificate() {
        let id = super::Identity::load(None, None, &[]).unwrap();
        let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_secs() as i64;
        let left = id.certificate().expires_at().unwrap() - now;
        assert!((left - 90 * 86_400).abs() < 60, "{left}");
        assert_eq!(super::not_after(b"not a certificate"), None);
    }

    #[test]
    fn a_renewed_certificate_replaces_the_old_one() {
        let dir = tempfile::tempdir().unwrap();
        let (cert, key) = (dir.path().join("cert.pem"), dir.path().join("key.pem"));
        let write = |pair: &(String, String)| {
            std::fs::write(&cert, &pair.0).unwrap();
            std::fs::write(&key, &pair.1).unwrap();
        };
        let issue = || {
            let (certs, key) = super::self_signed(&[], super::DEV_VALIDITY).unwrap();
            (pem("CERTIFICATE", &certs[0]), pem("PRIVATE KEY", key.secret_der()))
        };
        let (old, new) = (issue(), issue());
        write(&old);
        let id = super::Identity::load(cert.to_str(), key.to_str(), &[]).unwrap();
        let live = id.certificate();
        let first = live.current().cert.clone();
        assert!(!id.reload().unwrap(), "unchanged files");
        // Renewal caught half way: the new certificate beside the old key.
        std::fs::write(&cert, &new.0).unwrap();
        assert!(id.reload().is_err());
        assert_eq!(live.current().cert, first);
        write(&new);
        assert!(id.reload().unwrap());
        assert_ne!(live.current().cert, first);
    }

    fn pem(label: &str, der: &[u8]) -> String {
        let body = aether_core::b64::encode(der);
        format!("-----BEGIN {label}-----\n{body}\n-----END {label}-----\n")
    }

    #[test]
    fn dev_certificate_signature_verifies() {
        use graviola::signing::ecdsa::VerifyingKey;
        let key = super::DevKey::generate().unwrap();
        let sig = rcgen::SigningKey::sign(&key, b"aether").unwrap();
        let vk = VerifyingKey::<graviola::signing::ecdsa::P256>::from_x962_uncompressed(&key.public).unwrap();
        vk.verify_asn1::<graviola::hashing::Sha256>(&[b"aether"], &sig).unwrap();
    }

    #[test]
    fn a_self_signed_identity_keeps_its_key_across_restarts() {
        let dir = tempfile::tempdir().unwrap();
        let first = super::Identity::load_or_create(None, None, dir.path()).unwrap();
        let again = super::Identity::load_or_create(None, None, dir.path()).unwrap();
        assert_eq!(first.public_key_sha256().unwrap(), again.public_key_sha256().unwrap());
        let other = tempfile::tempdir().unwrap();
        let second = super::Identity::load_or_create(None, None, other.path()).unwrap();
        assert_ne!(first.public_key_sha256(), second.public_key_sha256());
    }
}
