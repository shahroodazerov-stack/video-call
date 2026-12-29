//! REALITY-style TLS 1.3 stealth transport with transparent active-probe fallback.
//!
//! Wire properties:
//! * Client sends an authentic TLS 1.3 `ClientHello` (~290-360 B, fits in one 544 B TCP segment)
//!   with a genuine cover-site SNI, standard `h2`/`http/1.1` ALPN (zero custom ALPNs),
//!   and an X25519 AEAD-authenticated token concealed inside the 32-byte `legacy_session_id`.
//! * Any unauthorized connection, scanner, browser, or replayed ClientHello fails AEAD/replay
//!   verification; the bridge transparently splices raw TCP bytes to the real cover website on
//!   port 443 so active probes see the genuine cover site's certificate and HTTP responses.
//! * Authorized clients receive a genuine TLS 1.3 `ServerHello` + `ChangeCipherSpec` +
//!   `ApplicationData` confirmation (~220 B total) with forward-secret X25519 session keys.
//! * Post-handshake frames travel inside standard TLS 1.3 `ApplicationData` records (`0x17 0x03 0x03`)
//!   encrypted with ChaCha20-Poly1305 and padded to lightweight discrete size buckets.

use crate::x25519::{PublicKey, SecretKey};
use bytes::{BufMut, Bytes, BytesMut};
use ring::aead::{Aad, CHACHA20_POLY1305, LessSafeKey, Nonce, UnboundKey};
use ring::digest::{Context, SHA256};
use ring::hkdf::{HKDF_SHA256, KeyType, Salt};
use ring::rand::{SecureRandom, SystemRandom};
use std::io;
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use thiserror::Error;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::TcpStream;
use zeroize::Zeroize;

pub const PROTOCOL_VERSION: u8 = 1;
pub const FLAG_COMPACT_WIRE: u8 = 1 << 0;
pub const FLAG_RESUME_HINT: u8 = 1 << 1;
pub const FLAG_BUCKET_PADDING: u8 = 1 << 2;

/// Maximum ClientHello size buffered while deciding authenticate-vs-splice.
pub const MAX_INITIAL_HELLO: usize = 4096;
/// Maximum inner payload per TLS 1.3 ApplicationData record (RFC 8446 caps records at 16 KiB).
pub const MAX_RECORD_PAYLOAD: usize = 15_800;
/// Allowed clock skew between client and bridge for anti-replay timestamps.
pub const MAX_CLOCK_SKEW_S: u64 = 120;
const REPLAY_EPOCH_S: u64 = MAX_CLOCK_SKEW_S * 2;
/// 8,192 u64 words = 64 KiB (524,288 bits) per generation; two generations = 128 KiB fixed RAM.
const BLOOM_WORDS: usize = 8_192;
const BLOOM_BIT_MASK: usize = (BLOOM_WORDS * 64) - 1;
/// Scratch buffer capacity retained on active streams; larger bursts are freed immediately after send/recv.
pub const IDLE_SCRATCH_CAP: usize = 2048;

const TLS_RECORD_CHANGE_CIPHER_SPEC: u8 = 0x14;
const TLS_RECORD_HANDSHAKE: u8 = 0x16;
const TLS_RECORD_APP_DATA: u8 = 0x17;
const TLS_HANDSHAKE_CLIENT_HELLO: u8 = 0x01;
const TLS_HANDSHAKE_SERVER_HELLO: u8 = 0x02;

const EXT_SERVER_NAME: u16 = 0x0000;
const EXT_SUPPORTED_GROUPS: u16 = 0x000a;
const EXT_EC_POINT_FORMATS: u16 = 0x000b;
const EXT_SIGNATURE_ALGORITHMS: u16 = 0x000d;
const EXT_ALPN: u16 = 0x0010;
const EXT_EXTENDED_MASTER_SECRET: u16 = 0x0017;
const EXT_SUPPORTED_VERSIONS: u16 = 0x002b;
const EXT_PSK_KEY_EXCHANGE_MODES: u16 = 0x002d;
const EXT_KEY_SHARE: u16 = 0x0033;
const EXT_RENEGOTIATION_INFO: u16 = 0xff01;

const GROUP_X25519: u16 = 0x001d;
const CIPHER_CHACHA20_POLY1305: u16 = 0x1303;

#[derive(Debug, Error)]
pub enum StealthError {
    #[error("io error: {0}")]
    Io(#[from] io::Error),
    #[error("crypto failure: {0}")]
    Crypto(&'static str),
    #[error("malformed TLS record: {0}")]
    Protocol(&'static str),
    #[error("unauthorized stealth handshake")]
    Unauthorized,
    #[error("frame too large")]
    FrameTooLarge,
}

/// Client-side parameters for initiating a REALITY stealth TLS 1.3 handshake.
#[derive(Clone)]
pub struct RealityClientConfig {
    pub cover_sni: String,
    pub bridge_public_key: PublicKey,
    pub short_id: [u8; 4],
    pub flags: u8,
    pub resume_hint: [u8; 6],
    pub bucket_padding: bool,
}

/// Server/bridge-side parameters for accepting REALITY stealth connections.
#[derive(Clone)]
pub struct RealityServerConfig {
    pub static_secret: SecretKey,
    pub allowed_short_ids: Vec<[u8; 4]>,
    pub allowed_snis: Vec<String>,
    /// Real cover website `host:port` (e.g. `example.org:443`) spliced for unauthorized probes.
    pub cover_origin: String,
    pub bucket_padding: bool,
    pub replay_cache: Arc<ReplayCache>,
}

struct RotatingBloom {
    current: Box<[u64]>,
    previous: Box<[u64]>,
    epoch: u64,
    initialized: bool,
}

impl Default for RotatingBloom {
    fn default() -> Self {
        Self {
            current: vec![0u64; BLOOM_WORDS].into_boxed_slice(),
            previous: vec![0u64; BLOOM_WORDS].into_boxed_slice(),
            epoch: 0,
            initialized: false,
        }
    }
}

#[inline]
fn splitmix64(mut x: u64) -> u64 {
    x = x.wrapping_add(0x9E37_79B9_7F4A_7C15);
    x = (x ^ (x >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
    x = (x ^ (x >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
    x ^ (x >> 31)
}

#[inline]
fn bloom_indices(key: &[u8; 32]) -> [usize; 4] {
    let w0 = u64::from_le_bytes([key[0], key[1], key[2], key[3], key[4], key[5], key[6], key[7]]);
    let w1 = u64::from_le_bytes([key[8], key[9], key[10], key[11], key[12], key[13], key[14], key[15]]);
    let w2 = u64::from_le_bytes([key[16], key[17], key[18], key[19], key[20], key[21], key[22], key[23]]);
    let w3 = u64::from_le_bytes([key[24], key[25], key[26], key[27], key[28], key[29], key[30], key[31]]);
    let m0 = splitmix64(w0 ^ splitmix64(w2 ^ 0x9E37_79B9_7F4A_7C15));
    let m1 = splitmix64(w1 ^ splitmix64(w3 ^ 0xBF58_476D_1CE4_E5B9));
    let a = splitmix64(m0 ^ m1);
    let b = splitmix64(a ^ m0.rotate_left(27));
    [
        (a as usize) & BLOOM_BIT_MASK,
        ((a >> 20) as usize) & BLOOM_BIT_MASK,
        (b as usize) & BLOOM_BIT_MASK,
        ((b >> 20) as usize) & BLOOM_BIT_MASK,
    ]
}

#[inline]
fn bloom_contains(bits: &[u64], idxs: &[usize; 4]) -> bool {
    idxs.iter().all(|&bit| (bits[bit >> 6] & (1u64 << (bit & 63))) != 0)
}

#[inline]
fn bloom_insert(bits: &mut [u64], idxs: &[usize; 4]) {
    for &bit in idxs {
        bits[bit >> 6] |= 1u64 << (bit & 63);
    }
}

/// Fixed-memory (~128 KiB) two-generation rotating Bloom anti-replay cache rejecting replayed
/// ephemeral X25519 keys within `2 * MAX_CLOCK_SKEW_S` in O(1) time with zero heap growth.
#[derive(Default)]
pub struct ReplayCache {
    bloom: Mutex<RotatingBloom>,
}

impl ReplayCache {
    pub fn new() -> Arc<Self> {
        Arc::new(Self::default())
    }

    /// Fixed heap + struct footprint of this cache in bytes (~128 KiB).
    pub fn approx_memory_bytes(&self) -> usize {
        BLOOM_WORDS * std::mem::size_of::<u64>() * 2 + std::mem::size_of::<Self>()
    }

    /// Returns `true` if `client_eph` is fresh and records it; `false` on replay.
    pub fn check_and_insert(&self, client_eph: [u8; 32], now_s: u64) -> bool {
        let Ok(mut guard) = self.bloom.lock() else {
            return false;
        };
        let state = &mut *guard;
        let epoch = now_s / REPLAY_EPOCH_S;
        if !state.initialized {
            state.epoch = epoch;
            state.initialized = true;
        } else if epoch > state.epoch {
            if epoch == state.epoch + 1 {
                std::mem::swap(&mut state.previous, &mut state.current);
                state.current.fill(0);
            } else {
                state.previous.fill(0);
                state.current.fill(0);
            }
            state.epoch = epoch;
        }
        let idxs = bloom_indices(&client_eph);
        if bloom_contains(&state.current, &idxs) || bloom_contains(&state.previous, &idxs) {
            return false;
        }
        bloom_insert(&mut state.current, &idxs);
        true
    }
}

/// Metadata recovered from a verified client handshake.
#[derive(Debug, Clone)]
pub struct VerifiedClientHello {
    pub cover_sni: String,
    pub short_id: [u8; 4],
    pub flags: u8,
    pub resume_hint: [u8; 6],
    pub timestamp_s: u64,
}

/// Outcome of inspecting an incoming TCP connection on port 443.
pub enum AcceptOutcome<S> {
    /// Authenticated Aether stealth session ready for multiplexed tunnel traffic.
    Authenticated { stream: Box<StealthRecordStream<S>>, client: VerifiedClientHello },
    /// Unauthorized / probe / replay: raw bytes buffered so the bridge can transparently splice to `cover_origin`.
    Probe { stream: S, initial_bytes: Vec<u8> },
}

/// Bidirectional AEAD-encrypted record stream disguised as TLS 1.3 `ApplicationData` records.
pub struct StealthRecordStream<S> {
    io: S,
    tx_key: LessSafeKey,
    rx_key: LessSafeKey,
    tx_iv: [u8; 12],
    rx_iv: [u8; 12],
    tx_seq: u64,
    rx_seq: u64,
    bucket_padding: bool,
    tx_buf: Vec<u8>,
    rx_buf: Vec<u8>,
    pub session_id: [u8; 16],
    pub negotiated_flags: u8,
}

impl<S> StealthRecordStream<S> {
    pub fn into_inner(self) -> S {
        self.io
    }

    pub fn get_ref(&self) -> &S {
        &self.io
    }

    /// Releases scratch buffers back to `0 B` capacity when a stream goes idle.
    pub fn shrink_idle(&mut self) {
        if self.tx_buf.capacity() > 0 {
            self.tx_buf = Vec::new();
        }
        if self.rx_buf.capacity() > 0 {
            self.rx_buf = Vec::new();
        }
    }

    /// Current combined scratch buffer capacity in bytes (used by memory regression checks).
    pub fn scratch_capacity_bytes(&self) -> usize {
        self.tx_buf.capacity() + self.rx_buf.capacity()
    }
}

impl<S: AsyncRead + AsyncWrite + Unpin> StealthRecordStream<S> {
    /// Sends one encrypted frame disguised as a TLS 1.3 `ApplicationData` record.
    pub async fn send_frame(&mut self, payload: &[u8]) -> Result<(), StealthError> {
        self.send_frame_with_header(&[], payload).await
    }

    /// Sends one encrypted frame concatenating `prefix` and `payload` directly into the stream's
    /// reusable TX buffer (zero intermediate heap allocation in steady state).
    pub async fn send_frame_with_header(&mut self, prefix: &[u8], payload: &[u8]) -> Result<(), StealthError> {
        let total_payload = prefix.len().saturating_add(payload.len());
        if total_payload > MAX_RECORD_PAYLOAD {
            return Err(StealthError::FrameTooLarge);
        }
        if self.tx_seq == u64::MAX {
            return Err(StealthError::Crypto("tx sequence exhausted"));
        }
        let raw_len = 2 + total_payload + 1;
        let padded_len = if self.bucket_padding { bucket_size(raw_len) } else { raw_len };
        let tag_len = CHACHA20_POLY1305.tag_len();
        let ct_len = padded_len + tag_len;
        let wire_len = 5 + ct_len;
        let header = [TLS_RECORD_APP_DATA, 0x03, 0x03, (ct_len >> 8) as u8, (ct_len & 0xff) as u8];

        self.tx_buf.clear();
        self.tx_buf.resize(wire_len, 0);
        self.tx_buf[0..5].copy_from_slice(&header);
        self.tx_buf[5..7].copy_from_slice(&(total_payload as u16).to_be_bytes());
        self.tx_buf[7..7 + prefix.len()].copy_from_slice(prefix);
        self.tx_buf[7 + prefix.len()..7 + total_payload].copy_from_slice(payload);
        // Inner content type trailer (RFC 8446 §5.2 style).
        self.tx_buf[5 + padded_len - 1] = TLS_RECORD_APP_DATA;

        let nonce = make_nonce(&self.tx_iv, self.tx_seq);
        self.tx_seq += 1;

        let tag = self
            .tx_key
            .seal_in_place_separate_tag(nonce, Aad::from(&header), &mut self.tx_buf[5..5 + padded_len])
            .map_err(|_| StealthError::Crypto("aead seal failed"))?;
        self.tx_buf[5 + padded_len..wire_len].copy_from_slice(tag.as_ref());

        let write_res = async {
            self.io.write_all(&self.tx_buf).await?;
            self.io.flush().await
        }
        .await;
        if self.tx_buf.capacity() > IDLE_SCRATCH_CAP {
            self.tx_buf = Vec::new();
        }
        write_res?;
        Ok(())
    }

    /// Reads and authenticates one TLS 1.3 `ApplicationData` record. Returns `Ok(None)` on clean EOF.
    pub async fn recv_frame(&mut self) -> Result<Option<Bytes>, StealthError> {
        let Some(range) = self.recv_into_scratch().await? else {
            return Ok(None);
        };
        let out = Bytes::copy_from_slice(&self.rx_buf[range]);
        if self.rx_buf.capacity() > IDLE_SCRATCH_CAP {
            self.rx_buf = Vec::new();
        }
        Ok(Some(out))
    }

    /// Reads and authenticates one record directly into `out`, avoiding per-frame allocations when
    /// pumping frames across bridge hops. Returns `Ok(false)` on clean EOF.
    pub async fn recv_frame_into(&mut self, out: &mut Vec<u8>) -> Result<bool, StealthError> {
        let Some(range) = self.recv_into_scratch().await? else {
            return Ok(false);
        };
        out.clear();
        out.extend_from_slice(&self.rx_buf[range]);
        if self.rx_buf.capacity() > IDLE_SCRATCH_CAP {
            self.rx_buf = Vec::new();
        }
        Ok(true)
    }

    async fn recv_into_scratch(&mut self) -> Result<Option<std::ops::Range<usize>>, StealthError> {
        let mut header = [0u8; 5];
        if !read_exact_or_eof(&mut self.io, &mut header).await? {
            return Ok(None);
        }
        if header[0] != TLS_RECORD_APP_DATA || header[1] != 0x03 || header[2] != 0x03 {
            return Err(StealthError::Protocol("unexpected record header"));
        }
        let ct_len = u16::from_be_bytes([header[3], header[4]]) as usize;
        if ct_len < CHACHA20_POLY1305.tag_len() + 3 || ct_len > 16_384 + 256 {
            return Err(StealthError::Protocol("invalid record length"));
        }
        if self.rx_seq == u64::MAX {
            return Err(StealthError::Crypto("rx sequence exhausted"));
        }
        self.rx_buf.clear();
        self.rx_buf.resize(ct_len, 0);
        self.io.read_exact(&mut self.rx_buf).await?;
        let nonce = make_nonce(&self.rx_iv, self.rx_seq);
        self.rx_seq += 1;

        let plain = self
            .rx_key
            .open_in_place(nonce, Aad::from(&header), &mut self.rx_buf)
            .map_err(|_| StealthError::Crypto("aead open failed"))?;
        if plain.len() < 3 || plain[plain.len() - 1] != TLS_RECORD_APP_DATA {
            return Err(StealthError::Protocol("invalid inner record trailer"));
        }
        let data_len = u16::from_be_bytes([plain[0], plain[1]]) as usize;
        if 2 + data_len + 1 > plain.len() {
            return Err(StealthError::Protocol("truncated inner payload"));
        }
        Ok(Some(2..2 + data_len))
    }
}

/// Performs the client side of the REALITY TLS 1.3 stealth handshake over any stream `S`.
pub async fn client_handshake<S: AsyncRead + AsyncWrite + Unpin>(
    mut io: S,
    cfg: &RealityClientConfig,
    now_s: u64,
) -> Result<StealthRecordStream<S>, StealthError> {
    let rng = SystemRandom::new();
    let client_eph = SecretKey::generate().map_err(StealthError::Crypto)?;
    let client_eph_pub = client_eph.public_key();
    let mut client_random = [0u8; 32];
    rng.fill(&mut client_random).map_err(|_| StealthError::Crypto("rng failed"))?;

    let mut static_shared =
        client_eph.diffie_hellman(&cfg.bridge_public_key).ok_or(StealthError::Crypto("weak bridge public key"))?;

    let auth_key = derive_auth_key(&static_shared, &client_random[0..16])?;
    let mut auth_plain = [0u8; 16];
    auth_plain[0] = PROTOCOL_VERSION;
    auth_plain[1] = cfg.flags;
    auth_plain[2..6].copy_from_slice(&cfg.short_id);
    auth_plain[6..10].copy_from_slice(&(now_s as u32).to_be_bytes());
    auth_plain[10..16].copy_from_slice(&cfg.resume_hint);

    let auth_nonce =
        Nonce::try_assume_unique_for_key(&client_random[16..28]).map_err(|_| StealthError::Crypto("nonce"))?;
    let mut session_id = [0u8; 32];
    session_id[..16].copy_from_slice(&auth_plain);
    let tag = auth_key
        .seal_in_place_separate_tag(auth_nonce, Aad::from(cfg.cover_sni.as_bytes()), &mut session_id[..16])
        .map_err(|_| StealthError::Crypto("auth seal"))?;
    session_id[16..32].copy_from_slice(tag.as_ref());

    let client_hello = build_client_hello(&client_random, &session_id, &cfg.cover_sni, &client_eph_pub.0)?;
    io.write_all(&client_hello).await?;
    io.flush().await?;

    // Read TLS 1.3 ServerHello record.
    let server_hello = read_tls_record(&mut io, TLS_RECORD_HANDSHAKE, 2048).await?;
    let parsed_sh = parse_server_hello(&server_hello)?;
    if parsed_sh.session_id != session_id {
        static_shared.zeroize();
        return Err(StealthError::Protocol("server session_id mismatch"));
    }

    // Read optional RFC 8446 middlebox compatibility ChangeCipherSpec record.
    let mut next_hdr = [0u8; 5];
    io.read_exact(&mut next_hdr).await?;
    let confirm_hdr = if next_hdr[0] == TLS_RECORD_CHANGE_CIPHER_SPEC {
        let ccs_len = u16::from_be_bytes([next_hdr[3], next_hdr[4]]) as usize;
        if ccs_len > 16 {
            static_shared.zeroize();
            return Err(StealthError::Protocol("invalid ccs length"));
        }
        let mut ccs_body = vec![0u8; ccs_len];
        io.read_exact(&mut ccs_body).await?;
        let mut app_hdr = [0u8; 5];
        io.read_exact(&mut app_hdr).await?;
        app_hdr
    } else {
        next_hdr
    };

    if confirm_hdr[0] != TLS_RECORD_APP_DATA || confirm_hdr[1] != 0x03 || confirm_hdr[2] != 0x03 {
        static_shared.zeroize();
        return Err(StealthError::Protocol("expected ServerConfirm ApplicationData"));
    }
    let confirm_len = u16::from_be_bytes([confirm_hdr[3], confirm_hdr[4]]) as usize;
    if confirm_len < CHACHA20_POLY1305.tag_len() + 20 || confirm_len > 512 {
        static_shared.zeroize();
        return Err(StealthError::Protocol("invalid ServerConfirm length"));
    }
    let mut confirm_buf = vec![0u8; confirm_len];
    io.read_exact(&mut confirm_buf).await?;

    let mut eph_shared = client_eph
        .diffie_hellman(&PublicKey(parsed_sh.server_eph_pub))
        .ok_or(StealthError::Crypto("weak server ephemeral key"))?;

    let transcript = transcript_hash(&client_hello, &server_hello);
    let keys = derive_session_keys(&static_shared, &eph_shared, &transcript)?;
    static_shared.zeroize();
    eph_shared.zeroize();

    let rx_key = LessSafeKey::new(
        UnboundKey::new(&CHACHA20_POLY1305, &keys.s2c_key).map_err(|_| StealthError::Crypto("s2c key"))?,
    );
    let tx_key = LessSafeKey::new(
        UnboundKey::new(&CHACHA20_POLY1305, &keys.c2s_key).map_err(|_| StealthError::Crypto("c2s key"))?,
    );

    // Decrypt and verify ServerConfirm (record seq 0 on s2c).
    let confirm_nonce = make_nonce(&keys.s2c_iv, 0);
    let confirm_plain = rx_key
        .open_in_place(confirm_nonce, Aad::from(&confirm_hdr), &mut confirm_buf)
        .map_err(|_| StealthError::Unauthorized)?;
    if confirm_plain.len() < 19
        || confirm_plain[0] != PROTOCOL_VERSION
        || confirm_plain[confirm_plain.len() - 1] != TLS_RECORD_APP_DATA
    {
        return Err(StealthError::Protocol("invalid ServerConfirm body"));
    }
    let negotiated_flags = confirm_plain[1];
    let mut negotiated_session_id = [0u8; 16];
    negotiated_session_id.copy_from_slice(&confirm_plain[2..18]);

    Ok(StealthRecordStream {
        io,
        tx_key,
        rx_key,
        tx_iv: keys.c2s_iv,
        rx_iv: keys.s2c_iv,
        tx_seq: 0,
        rx_seq: 1, // ServerConfirm consumed seq 0
        bucket_padding: cfg.bucket_padding,
        tx_buf: Vec::new(),
        rx_buf: Vec::new(),
        session_id: negotiated_session_id,
        negotiated_flags,
    })
}

/// Inspects an incoming port-443 connection: authenticates genuine Aether clients or returns
/// `AcceptOutcome::Probe` with exact buffered bytes for transparent TCP splicing to `cover_origin`.
pub async fn server_accept<S: AsyncRead + AsyncWrite + Unpin>(
    mut io: S,
    cfg: &RealityServerConfig,
    now_s: u64,
    session_id_override: Option<[u8; 16]>,
) -> Result<AcceptOutcome<S>, StealthError> {
    let mut head = [0u8; 5];
    let mut filled = 0;
    while filled < 5 {
        let n = io.read(&mut head[filled..]).await?;
        if n == 0 {
            return Ok(AcceptOutcome::Probe { stream: io, initial_bytes: head[..filled].to_vec() });
        }
        filled += n;
        // Not a TLS handshake record (e.g. plain HTTP scanner): immediately hand off to splice/cover.
        if filled >= 1 && head[0] != TLS_RECORD_HANDSHAKE {
            return Ok(AcceptOutcome::Probe { stream: io, initial_bytes: head[..filled].to_vec() });
        }
    }
    let rec_len = u16::from_be_bytes([head[3], head[4]]) as usize;
    if rec_len == 0 || rec_len + 5 > MAX_INITIAL_HELLO {
        return Ok(AcceptOutcome::Probe { stream: io, initial_bytes: head.to_vec() });
    }
    let mut initial = Vec::with_capacity(5 + rec_len);
    initial.extend_from_slice(&head);
    initial.resize(5 + rec_len, 0);
    let mut read = 5;
    while read < initial.len() {
        let n = io.read(&mut initial[read..]).await?;
        if n == 0 {
            initial.truncate(read);
            return Ok(AcceptOutcome::Probe { stream: io, initial_bytes: initial });
        }
        read += n;
    }

    let Some(parsed) = parse_client_hello(&initial) else {
        return Ok(AcceptOutcome::Probe { stream: io, initial_bytes: initial });
    };

    if !cfg.allowed_snis.is_empty() && !cfg.allowed_snis.iter().any(|s| s.eq_ignore_ascii_case(&parsed.sni)) {
        return Ok(AcceptOutcome::Probe { stream: io, initial_bytes: initial });
    }

    let Some(mut static_shared) = cfg.static_secret.diffie_hellman(&PublicKey(parsed.client_eph_pub)) else {
        return Ok(AcceptOutcome::Probe { stream: io, initial_bytes: initial });
    };

    let Ok(auth_key) = derive_auth_key(&static_shared, &parsed.client_random[0..16]) else {
        static_shared.zeroize();
        return Ok(AcceptOutcome::Probe { stream: io, initial_bytes: initial });
    };
    let Ok(auth_nonce) = Nonce::try_assume_unique_for_key(&parsed.client_random[16..28]) else {
        static_shared.zeroize();
        return Ok(AcceptOutcome::Probe { stream: io, initial_bytes: initial });
    };
    let mut auth_buf = parsed.session_id;
    let Ok(plain) = auth_key.open_in_place(auth_nonce, Aad::from(parsed.sni.as_bytes()), &mut auth_buf) else {
        static_shared.zeroize();
        return Ok(AcceptOutcome::Probe { stream: io, initial_bytes: initial });
    };
    if plain.len() != 16 || plain[0] != PROTOCOL_VERSION {
        static_shared.zeroize();
        return Ok(AcceptOutcome::Probe { stream: io, initial_bytes: initial });
    }
    let flags = plain[1];
    let mut short_id = [0u8; 4];
    short_id.copy_from_slice(&plain[2..6]);
    let ts_s = u64::from(u32::from_be_bytes([plain[6], plain[7], plain[8], plain[9]]));
    let mut resume_hint = [0u8; 6];
    resume_hint.copy_from_slice(&plain[10..16]);

    if !cfg.allowed_short_ids.is_empty() && !cfg.allowed_short_ids.contains(&short_id) {
        static_shared.zeroize();
        return Ok(AcceptOutcome::Probe { stream: io, initial_bytes: initial });
    }
    if now_s.abs_diff(ts_s) > MAX_CLOCK_SKEW_S {
        static_shared.zeroize();
        return Ok(AcceptOutcome::Probe { stream: io, initial_bytes: initial });
    }
    if !cfg.replay_cache.check_and_insert(parsed.client_eph_pub, now_s) {
        static_shared.zeroize();
        return Ok(AcceptOutcome::Probe { stream: io, initial_bytes: initial });
    }

    // Authenticated Aether client! Generate ephemeral server key for forward secrecy.
    let rng = SystemRandom::new();
    let server_eph = SecretKey::generate().map_err(StealthError::Crypto)?;
    let server_eph_pub = server_eph.public_key();
    let mut server_random = [0u8; 32];
    rng.fill(&mut server_random).map_err(|_| StealthError::Crypto("rng failed"))?;

    let server_hello = build_server_hello(&server_random, &parsed.session_id, &server_eph_pub.0)?;
    let mut eph_shared = server_eph
        .diffie_hellman(&PublicKey(parsed.client_eph_pub))
        .ok_or(StealthError::Crypto("weak client ephemeral key"))?;

    let transcript = transcript_hash(&initial, &server_hello);
    let keys = derive_session_keys(&static_shared, &eph_shared, &transcript)?;
    static_shared.zeroize();
    eph_shared.zeroize();

    let tx_key = LessSafeKey::new(
        UnboundKey::new(&CHACHA20_POLY1305, &keys.s2c_key).map_err(|_| StealthError::Crypto("s2c key"))?,
    );
    let rx_key = LessSafeKey::new(
        UnboundKey::new(&CHACHA20_POLY1305, &keys.c2s_key).map_err(|_| StealthError::Crypto("c2s key"))?,
    );

    let session_id = match session_id_override {
        Some(id) => id,
        None => {
            let mut id = [0u8; 16];
            rng.fill(&mut id).map_err(|_| StealthError::Crypto("rng failed"))?;
            id
        }
    };

    // Build compact ServerConfirm inside first ApplicationData record (seq 0 on s2c).
    let negotiated_flags = flags;
    let confirm_plain_len = if cfg.bucket_padding { 64 } else { 19 };
    let mut confirm_plain = vec![0u8; confirm_plain_len];
    confirm_plain[0] = PROTOCOL_VERSION;
    confirm_plain[1] = negotiated_flags;
    confirm_plain[2..18].copy_from_slice(&session_id);
    confirm_plain[confirm_plain_len - 1] = TLS_RECORD_APP_DATA;

    let confirm_ct_len = confirm_plain_len + CHACHA20_POLY1305.tag_len();
    let confirm_hdr = [TLS_RECORD_APP_DATA, 0x03, 0x03, (confirm_ct_len >> 8) as u8, (confirm_ct_len & 0xff) as u8];
    let confirm_nonce = make_nonce(&keys.s2c_iv, 0);
    let confirm_tag = tx_key
        .seal_in_place_separate_tag(confirm_nonce, Aad::from(&confirm_hdr), &mut confirm_plain)
        .map_err(|_| StealthError::Crypto("confirm seal"))?;

    // Coalesce ServerHello + ChangeCipherSpec + ServerConfirm into one TCP write (<220 B).
    let mut flight = BytesMut::with_capacity(server_hello.len() + 6 + 5 + confirm_ct_len);
    flight.extend_from_slice(&server_hello);
    flight.extend_from_slice(&[TLS_RECORD_CHANGE_CIPHER_SPEC, 0x03, 0x03, 0x00, 0x01, 0x01]);
    flight.extend_from_slice(&confirm_hdr);
    flight.extend_from_slice(&confirm_plain);
    flight.extend_from_slice(confirm_tag.as_ref());
    io.write_all(&flight).await?;
    io.flush().await?;

    Ok(AcceptOutcome::Authenticated {
        stream: Box::new(StealthRecordStream {
            io,
            tx_key,
            rx_key,
            tx_iv: keys.s2c_iv,
            rx_iv: keys.c2s_iv,
            tx_seq: 1, // ServerConfirm consumed seq 0
            rx_seq: 0,
            bucket_padding: cfg.bucket_padding,
            tx_buf: Vec::new(),
            rx_buf: Vec::new(),
            session_id,
            negotiated_flags,
        }),
        client: VerifiedClientHello { cover_sni: parsed.sni, short_id, flags, resume_hint, timestamp_s: ts_s },
    })
}

/// Transparently splices an unauthorized / active-probe TCP connection directly to `cover_origin`.
pub async fn splice_to_cover(
    mut client: TcpStream,
    initial_bytes: &[u8],
    cover_origin: &str,
    connect_timeout: Duration,
) -> io::Result<()> {
    let mut upstream = tokio::time::timeout(connect_timeout, TcpStream::connect(cover_origin))
        .await
        .map_err(|_| io::Error::new(io::ErrorKind::TimedOut, "cover origin connect timeout"))??;
    let _ = upstream.set_nodelay(true);
    if !initial_bytes.is_empty() {
        upstream.write_all(initial_bytes).await?;
    }
    let _ = tokio::io::copy_bidirectional(&mut client, &mut upstream).await;
    Ok(())
}

/// Current Unix timestamp in seconds.
pub fn now_unix_s() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_secs()
}

/// Lightweight discrete size buckets balancing DPI length hiding with 320 b/s efficiency.
pub fn bucket_size(raw_len: usize) -> usize {
    const SMALL_BUCKETS: [usize; 6] = [64, 128, 192, 256, 384, 512];
    for b in SMALL_BUCKETS {
        if raw_len <= b {
            return b;
        }
    }
    let rounded = raw_len.div_ceil(64) * 64;
    rounded.min(MAX_RECORD_PAYLOAD + 3)
}

// ---------------------------------------------------------------------------
// TLS 1.3 Wire Serialization & Parsing
// ---------------------------------------------------------------------------

struct ParsedClientHello {
    client_random: [u8; 32],
    session_id: [u8; 32],
    sni: String,
    client_eph_pub: [u8; 32],
}

struct ParsedServerHello {
    session_id: [u8; 32],
    server_eph_pub: [u8; 32],
}

fn build_client_hello(
    client_random: &[u8; 32],
    session_id: &[u8; 32],
    sni: &str,
    client_eph_pub: &[u8; 32],
) -> Result<Vec<u8>, StealthError> {
    if sni.is_empty() || sni.len() > 253 {
        return Err(StealthError::Protocol("invalid cover SNI"));
    }

    let mut exts = BytesMut::with_capacity(220);

    // 1. server_name (SNI)
    let sni_bytes = sni.as_bytes();
    let sni_entry_len = 1 + 2 + sni_bytes.len();
    put_ext(&mut exts, EXT_SERVER_NAME, |b| {
        b.put_u16(sni_entry_len as u16);
        b.put_u8(0x00); // host_name
        b.put_u16(sni_bytes.len() as u16);
        b.extend_from_slice(sni_bytes);
    });
    // 2. extended_master_secret
    put_ext(&mut exts, EXT_EXTENDED_MASTER_SECRET, |_| {});
    // 3. renegotiation_info
    put_ext(&mut exts, EXT_RENEGOTIATION_INFO, |b| b.put_u8(0));
    // 4. supported_groups
    put_ext(&mut exts, EXT_SUPPORTED_GROUPS, |b| {
        b.put_u16(6);
        b.put_u16(GROUP_X25519);
        b.put_u16(0x0017); // secp256r1
        b.put_u16(0x0018); // secp384r1
    });
    // 5. ec_point_formats
    put_ext(&mut exts, EXT_EC_POINT_FORMATS, |b| {
        b.put_u8(1);
        b.put_u8(0);
    });
    // 6. ALPN: ONLY standard browser protocols ("h2", "http/1.1") — zero custom ALPNs!
    put_ext(&mut exts, EXT_ALPN, |b| {
        b.put_u16(12);
        b.put_u8(2);
        b.extend_from_slice(b"h2");
        b.put_u8(8);
        b.extend_from_slice(b"http/1.1");
    });
    // 7. signature_algorithms
    put_ext(&mut exts, EXT_SIGNATURE_ALGORITHMS, |b| {
        const SIGS: [u16; 8] = [0x0403, 0x0804, 0x0401, 0x0503, 0x0805, 0x0501, 0x0806, 0x0601];
        b.put_u16((SIGS.len() * 2) as u16);
        for s in SIGS {
            b.put_u16(s);
        }
    });
    // 8. supported_versions (TLS 1.3 + TLS 1.2)
    put_ext(&mut exts, EXT_SUPPORTED_VERSIONS, |b| {
        b.put_u8(4);
        b.put_u16(0x0304);
        b.put_u16(0x0303);
    });
    // 9. psk_key_exchange_modes
    put_ext(&mut exts, EXT_PSK_KEY_EXCHANGE_MODES, |b| {
        b.put_u8(1);
        b.put_u8(1); // psk_dhe_ke
    });
    // 10. key_share (X25519)
    put_ext(&mut exts, EXT_KEY_SHARE, |b| {
        b.put_u16(2 + 2 + 32);
        b.put_u16(GROUP_X25519);
        b.put_u16(32);
        b.extend_from_slice(client_eph_pub);
    });

    const CIPHERS: [u16; 8] = [0x1301, 0x1302, CIPHER_CHACHA20_POLY1305, 0xc02b, 0xc02f, 0xcca9, 0xcca8, 0xc02c];

    let mut body = BytesMut::with_capacity(96 + exts.len());
    body.put_u16(0x0303); // legacy_version TLS 1.2
    body.extend_from_slice(client_random);
    body.put_u8(32);
    body.extend_from_slice(session_id);
    body.put_u16((CIPHERS.len() * 2) as u16);
    for c in CIPHERS {
        body.put_u16(c);
    }
    body.put_u8(1);
    body.put_u8(0); // null compression
    body.put_u16(exts.len() as u16);
    body.extend_from_slice(&exts);

    let hs_len = body.len();
    let rec_len = 4 + hs_len;
    let mut rec = Vec::with_capacity(5 + rec_len);
    rec.push(TLS_RECORD_HANDSHAKE);
    rec.extend_from_slice(&[0x03, 0x01]); // TLS 1.0 record compatibility version (RFC 8446 §5.1)
    rec.extend_from_slice(&(rec_len as u16).to_be_bytes());
    rec.push(TLS_HANDSHAKE_CLIENT_HELLO);
    rec.push(((hs_len >> 16) & 0xff) as u8);
    rec.push(((hs_len >> 8) & 0xff) as u8);
    rec.push((hs_len & 0xff) as u8);
    rec.extend_from_slice(&body);
    Ok(rec)
}

fn build_server_hello(
    server_random: &[u8; 32],
    session_id: &[u8; 32],
    server_eph_pub: &[u8; 32],
) -> Result<Vec<u8>, StealthError> {
    let mut exts = BytesMut::with_capacity(64);
    put_ext(&mut exts, EXT_SUPPORTED_VERSIONS, |b| b.put_u16(0x0304));
    put_ext(&mut exts, EXT_KEY_SHARE, |b| {
        b.put_u16(GROUP_X25519);
        b.put_u16(32);
        b.extend_from_slice(server_eph_pub);
    });

    let mut body = BytesMut::with_capacity(80 + exts.len());
    body.put_u16(0x0303);
    body.extend_from_slice(server_random);
    body.put_u8(32);
    body.extend_from_slice(session_id);
    body.put_u16(CIPHER_CHACHA20_POLY1305);
    body.put_u8(0);
    body.put_u16(exts.len() as u16);
    body.extend_from_slice(&exts);

    let hs_len = body.len();
    let rec_len = 4 + hs_len;
    let mut rec = Vec::with_capacity(5 + rec_len);
    rec.push(TLS_RECORD_HANDSHAKE);
    rec.extend_from_slice(&[0x03, 0x03]);
    rec.extend_from_slice(&(rec_len as u16).to_be_bytes());
    rec.push(TLS_HANDSHAKE_SERVER_HELLO);
    rec.push(((hs_len >> 16) & 0xff) as u8);
    rec.push(((hs_len >> 8) & 0xff) as u8);
    rec.push((hs_len & 0xff) as u8);
    rec.extend_from_slice(&body);
    Ok(rec)
}

fn put_ext(out: &mut BytesMut, ext_type: u16, fill: impl FnOnce(&mut BytesMut)) {
    let mut payload = BytesMut::new();
    fill(&mut payload);
    out.put_u16(ext_type);
    out.put_u16(payload.len() as u16);
    out.extend_from_slice(&payload);
}

fn parse_client_hello(record: &[u8]) -> Option<ParsedClientHello> {
    if record.len() < 5 + 4 + 38 || record[0] != TLS_RECORD_HANDSHAKE {
        return None;
    }
    let rec_len = u16::from_be_bytes([record[3], record[4]]) as usize;
    let hs = record.get(5..5 + rec_len)?;
    if hs.len() < 4 || hs[0] != TLS_HANDSHAKE_CLIENT_HELLO {
        return None;
    }
    let hs_len = ((hs[1] as usize) << 16) | ((hs[2] as usize) << 8) | (hs[3] as usize);
    let mut cur = hs.get(4..4 + hs_len)?;

    let _legacy_ver = take_u16(&mut cur)?;
    let client_random: [u8; 32] = take_slice(&mut cur, 32)?.try_into().ok()?;
    let sid_len = usize::from(*take_slice(&mut cur, 1)?.first()?);
    if sid_len != 32 {
        return None;
    }
    let session_id: [u8; 32] = take_slice(&mut cur, 32)?.try_into().ok()?;
    let cs_len = usize::from(take_u16(&mut cur)?);
    let _ciphers = take_slice(&mut cur, cs_len)?;
    let comp_len = usize::from(*take_slice(&mut cur, 1)?.first()?);
    let _comp = take_slice(&mut cur, comp_len)?;
    let exts_len = usize::from(take_u16(&mut cur)?);
    let mut exts = take_slice(&mut cur, exts_len)?;

    let mut sni: Option<String> = None;
    let mut client_eph_pub: Option<[u8; 32]> = None;

    while !exts.is_empty() {
        let ext_type = take_u16(&mut exts)?;
        let ext_len = usize::from(take_u16(&mut exts)?);
        let mut ext_data = take_slice(&mut exts, ext_len)?;
        match ext_type {
            EXT_SERVER_NAME => {
                let list_len = usize::from(take_u16(&mut ext_data)?);
                let mut list = take_slice(&mut ext_data, list_len)?;
                while !list.is_empty() {
                    let name_type = *take_slice(&mut list, 1)?.first()?;
                    let name_len = usize::from(take_u16(&mut list)?);
                    let name_bytes = take_slice(&mut list, name_len)?;
                    if name_type == 0 {
                        sni = std::str::from_utf8(name_bytes).ok().map(str::to_owned);
                    }
                }
            }
            EXT_KEY_SHARE => {
                let shares_len = usize::from(take_u16(&mut ext_data)?);
                let mut shares = take_slice(&mut ext_data, shares_len)?;
                while !shares.is_empty() {
                    let group = take_u16(&mut shares)?;
                    let klen = usize::from(take_u16(&mut shares)?);
                    let kbytes = take_slice(&mut shares, klen)?;
                    if group == GROUP_X25519 && klen == 32 {
                        client_eph_pub = kbytes.try_into().ok();
                    }
                }
            }
            _ => {}
        }
    }

    Some(ParsedClientHello { client_random, session_id, sni: sni?, client_eph_pub: client_eph_pub? })
}

fn parse_server_hello(record: &[u8]) -> Result<ParsedServerHello, StealthError> {
    if record.len() < 5 + 4 + 38 || record[0] != TLS_RECORD_HANDSHAKE {
        return Err(StealthError::Protocol("not a ServerHello record"));
    }
    let rec_len = u16::from_be_bytes([record[3], record[4]]) as usize;
    let hs = record.get(5..5 + rec_len).ok_or(StealthError::Protocol("truncated ServerHello"))?;
    if hs.len() < 4 || hs[0] != TLS_HANDSHAKE_SERVER_HELLO {
        return Err(StealthError::Protocol("expected ServerHello handshake"));
    }
    let hs_len = ((hs[1] as usize) << 16) | ((hs[2] as usize) << 8) | (hs[3] as usize);
    let mut cur = hs.get(4..4 + hs_len).ok_or(StealthError::Protocol("ServerHello length"))?;

    let _legacy_ver = take_u16(&mut cur).ok_or(StealthError::Protocol("sh version"))?;
    let _server_random = take_slice(&mut cur, 32).ok_or(StealthError::Protocol("sh random"))?;
    let sid_len =
        usize::from(*take_slice(&mut cur, 1).and_then(|s| s.first()).ok_or(StealthError::Protocol("sh sid len"))?);
    if sid_len != 32 {
        return Err(StealthError::Protocol("sh sid != 32"));
    }
    let session_id: [u8; 32] =
        take_slice(&mut cur, 32).and_then(|s| s.try_into().ok()).ok_or(StealthError::Protocol("sh sid"))?;
    let cipher = take_u16(&mut cur).ok_or(StealthError::Protocol("sh cipher"))?;
    if cipher != CIPHER_CHACHA20_POLY1305 {
        return Err(StealthError::Protocol("unexpected cipher suite"));
    }
    let _comp = take_slice(&mut cur, 1).ok_or(StealthError::Protocol("sh comp"))?;
    let exts_len = usize::from(take_u16(&mut cur).ok_or(StealthError::Protocol("sh exts len"))?);
    let mut exts = take_slice(&mut cur, exts_len).ok_or(StealthError::Protocol("sh exts"))?;

    let mut server_eph_pub: Option<[u8; 32]> = None;
    let mut tls13 = false;
    while !exts.is_empty() {
        let ext_type = take_u16(&mut exts).ok_or(StealthError::Protocol("sh ext type"))?;
        let ext_len = usize::from(take_u16(&mut exts).ok_or(StealthError::Protocol("sh ext len"))?);
        let mut ext_data = take_slice(&mut exts, ext_len).ok_or(StealthError::Protocol("sh ext data"))?;
        match ext_type {
            EXT_SUPPORTED_VERSIONS => {
                if take_u16(&mut ext_data) == Some(0x0304) {
                    tls13 = true;
                }
            }
            EXT_KEY_SHARE => {
                let group = take_u16(&mut ext_data).ok_or(StealthError::Protocol("sh ks group"))?;
                let klen = usize::from(take_u16(&mut ext_data).ok_or(StealthError::Protocol("sh ks len"))?);
                let kbytes = take_slice(&mut ext_data, klen).ok_or(StealthError::Protocol("sh ks bytes"))?;
                if group == GROUP_X25519 && klen == 32 {
                    server_eph_pub = kbytes.try_into().ok();
                }
            }
            _ => {}
        }
    }
    if !tls13 {
        return Err(StealthError::Protocol("server did not select TLS 1.3"));
    }
    Ok(ParsedServerHello {
        session_id,
        server_eph_pub: server_eph_pub.ok_or(StealthError::Protocol("missing server key_share"))?,
    })
}

async fn read_tls_record<S: AsyncRead + Unpin>(
    io: &mut S,
    expected_type: u8,
    max_len: usize,
) -> Result<Vec<u8>, StealthError> {
    let mut hdr = [0u8; 5];
    io.read_exact(&mut hdr).await?;
    if hdr[0] != expected_type {
        return Err(StealthError::Protocol("unexpected TLS record type"));
    }
    let body_len = u16::from_be_bytes([hdr[3], hdr[4]]) as usize;
    if body_len == 0 || 5 + body_len > max_len {
        return Err(StealthError::Protocol("TLS record size out of bounds"));
    }
    let mut rec = vec![0u8; 5 + body_len];
    rec[..5].copy_from_slice(&hdr);
    io.read_exact(&mut rec[5..]).await?;
    Ok(rec)
}

async fn read_exact_or_eof<S: AsyncRead + Unpin>(io: &mut S, buf: &mut [u8]) -> io::Result<bool> {
    let mut filled = 0;
    while filled < buf.len() {
        let n = io.read(&mut buf[filled..]).await?;
        if n == 0 {
            return if filled == 0 {
                Ok(false)
            } else {
                Err(io::Error::new(io::ErrorKind::UnexpectedEof, "truncated record header"))
            };
        }
        filled += n;
    }
    Ok(true)
}

fn take_slice<'a>(cur: &mut &'a [u8], n: usize) -> Option<&'a [u8]> {
    if cur.len() < n {
        return None;
    }
    let (head, tail) = cur.split_at(n);
    *cur = tail;
    Some(head)
}

fn take_u16(cur: &mut &[u8]) -> Option<u16> {
    let b = take_slice(cur, 2)?;
    Some(u16::from_be_bytes([b[0], b[1]]))
}

// ---------------------------------------------------------------------------
// Key Derivation (HKDF-SHA256)
// ---------------------------------------------------------------------------

struct RawKeyLen(usize);

impl KeyType for RawKeyLen {
    fn len(&self) -> usize {
        self.0
    }
}

struct SessionKeys {
    c2s_key: [u8; 32],
    s2c_key: [u8; 32],
    c2s_iv: [u8; 12],
    s2c_iv: [u8; 12],
}

fn derive_auth_key(static_shared: &[u8; 32], salt_bytes: &[u8]) -> Result<LessSafeKey, StealthError> {
    let salt = Salt::new(HKDF_SHA256, salt_bytes);
    let prk = salt.extract(static_shared);
    let mut key_bytes = [0u8; 32];
    prk.expand(&[b"aether-reality-auth-v1"], RawKeyLen(32))
        .map_err(|_| StealthError::Crypto("hkdf expand"))?
        .fill(&mut key_bytes)
        .map_err(|_| StealthError::Crypto("hkdf fill"))?;
    let unbound = UnboundKey::new(&CHACHA20_POLY1305, &key_bytes).map_err(|_| StealthError::Crypto("auth key"))?;
    key_bytes.zeroize();
    Ok(LessSafeKey::new(unbound))
}

fn transcript_hash(client_hello: &[u8], server_hello: &[u8]) -> [u8; 32] {
    let mut ctx = Context::new(&SHA256);
    ctx.update(client_hello);
    ctx.update(server_hello);
    let digest = ctx.finish();
    let mut out = [0u8; 32];
    out.copy_from_slice(digest.as_ref());
    out
}

fn derive_session_keys(
    static_shared: &[u8; 32],
    eph_shared: &[u8; 32],
    transcript: &[u8; 32],
) -> Result<SessionKeys, StealthError> {
    let mut ikm = [0u8; 64];
    ikm[..32].copy_from_slice(static_shared);
    ikm[32..].copy_from_slice(eph_shared);
    let salt = Salt::new(HKDF_SHA256, transcript);
    let prk = salt.extract(&ikm);
    ikm.zeroize();

    let mut material = [0u8; 88];
    prk.expand(&[b"aether-reality-session-v1"], RawKeyLen(88))
        .map_err(|_| StealthError::Crypto("session hkdf expand"))?
        .fill(&mut material)
        .map_err(|_| StealthError::Crypto("session hkdf fill"))?;

    let mut c2s_key = [0u8; 32];
    let mut s2c_key = [0u8; 32];
    let mut c2s_iv = [0u8; 12];
    let mut s2c_iv = [0u8; 12];
    c2s_key.copy_from_slice(&material[0..32]);
    s2c_key.copy_from_slice(&material[32..64]);
    c2s_iv.copy_from_slice(&material[64..76]);
    s2c_iv.copy_from_slice(&material[76..88]);
    material.zeroize();

    Ok(SessionKeys { c2s_key, s2c_key, c2s_iv, s2c_iv })
}

fn make_nonce(iv: &[u8; 12], seq: u64) -> Nonce {
    let mut n = *iv;
    let seq_bytes = seq.to_be_bytes();
    for i in 0..8 {
        n[4 + i] ^= seq_bytes[i];
    }
    Nonce::assume_unique_for_key(n)
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;
    use tokio::net::TcpListener;

    #[tokio::test]
    async fn reality_handshake_under_700_bytes_and_zero_aether_fingerprints() {
        let server_sk = SecretKey::generate().unwrap();
        let server_pk = server_sk.public_key();
        let short_id = [0xde, 0xad, 0xbe, 0xef];
        let now = 1_750_000_000u64;

        let server_cfg = RealityServerConfig {
            static_secret: server_sk,
            allowed_short_ids: vec![short_id],
            allowed_snis: vec!["cdn.jsdelivr.net".into()],
            cover_origin: "127.0.0.1:1".into(),
            bucket_padding: true,
            replay_cache: ReplayCache::new(),
        };
        let client_cfg = RealityClientConfig {
            cover_sni: "cdn.jsdelivr.net".into(),
            bridge_public_key: server_pk,
            short_id,
            flags: FLAG_COMPACT_WIRE | FLAG_BUCKET_PADDING,
            resume_hint: [1, 2, 3, 4, 5, 6],
            bucket_padding: true,
        };

        // Tap wire bytes in both directions to assert exact DPI & size budgets.
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let server_addr = listener.local_addr().unwrap();
        let tap_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let tap_addr = tap_listener.local_addr().unwrap();

        let captured_c2s = Arc::new(Mutex::new(Vec::<u8>::new()));
        let captured_s2c = Arc::new(Mutex::new(Vec::<u8>::new()));
        let c2s_log = captured_c2s.clone();
        let s2c_log = captured_s2c.clone();

        let tap = tokio::spawn(async move {
            let (client_side, _) = tap_listener.accept().await.unwrap();
            let server_side = TcpStream::connect(server_addr).await.unwrap();
            let (mut cr, mut cw) = client_side.into_split();
            let (mut sr, mut sw) = server_side.into_split();
            let up = tokio::spawn(async move {
                let mut buf = [0u8; 4096];
                while let Ok(n) = cr.read(&mut buf).await {
                    if n == 0 {
                        break;
                    }
                    c2s_log.lock().unwrap().extend_from_slice(&buf[..n]);
                    if sw.write_all(&buf[..n]).await.is_err() {
                        break;
                    }
                }
            });
            let down = tokio::spawn(async move {
                let mut buf = [0u8; 4096];
                while let Ok(n) = sr.read(&mut buf).await {
                    if n == 0 {
                        break;
                    }
                    s2c_log.lock().unwrap().extend_from_slice(&buf[..n]);
                    if cw.write_all(&buf[..n]).await.is_err() {
                        break;
                    }
                }
            });
            let _ = tokio::join!(up, down);
        });

        let srv = tokio::spawn(async move {
            let (tcp, _) = listener.accept().await.unwrap();
            let AcceptOutcome::Authenticated { mut stream, client } =
                server_accept(tcp, &server_cfg, now, None).await.unwrap()
            else {
                panic!("expected authenticated client");
            };
            assert_eq!(client.cover_sni, "cdn.jsdelivr.net");
            assert_eq!(client.short_id, short_id);
            let msg = stream.recv_frame().await.unwrap().unwrap();
            assert_eq!(msg.as_ref(), b"salam az iran");
            stream.send_frame(b"received safely").await.unwrap();
        });

        let cli_tcp = TcpStream::connect(tap_addr).await.unwrap();
        let mut cli = client_handshake(cli_tcp, &client_cfg, now).await.unwrap();
        // Capture handshake-only byte sizes BEFORE sending app frames.
        let hs_up = captured_c2s.lock().unwrap().len();
        let hs_down = captured_s2c.lock().unwrap().len();
        assert!(hs_up <= 400, "ClientHello must fit one 544B MSS segment, got {hs_up}B");
        assert!(hs_down <= 260, "Server flight must stay ultra-compact, got {hs_down}B");
        assert!(hs_up + hs_down < 700, "Total cold handshake must be <700B, got {}", hs_up + hs_down);

        cli.send_frame(b"salam az iran").await.unwrap();
        let reply = cli.recv_frame().await.unwrap().unwrap();
        assert_eq!(reply.as_ref(), b"received safely");
        drop(cli);
        srv.await.unwrap();
        tap.await.unwrap();

        // DPI audit: zero Aether identifiers, valid TLS 1.3 records, cover SNI present, no custom ALPN.
        let c2s = captured_c2s.lock().unwrap();
        let s2c = captured_s2c.lock().unwrap();
        assert_eq!(&c2s[0..3], &[0x16, 0x03, 0x01]);
        assert_eq!(&s2c[0..3], &[0x16, 0x03, 0x03]);
        assert!(c2s.windows(16).any(|w| w == b"cdn.jsdelivr.net"));
        for forbidden in
            [&b"aether"[..], &b"Aether"[..], &b"relay"[..], &b"salam"[..], &b"received"[..], &b"Bearer"[..]]
        {
            assert!(!c2s.windows(forbidden.len()).any(|w| w == forbidden), "leaked {:?} uplink", forbidden);
            assert!(!s2c.windows(forbidden.len()).any(|w| w == forbidden), "leaked {:?} downlink", forbidden);
        }
    }

    #[tokio::test]
    async fn active_probe_and_replay_transparently_splice_to_cover_site() {
        // Fake "real cover website" serving an innocuous HTTP/TLS response.
        let cover = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let cover_addr = cover.local_addr().unwrap();
        let cover_task = tokio::spawn(async move {
            for _ in 0..2 {
                let (mut s, _) = cover.accept().await.unwrap();
                let mut req = [0u8; 512];
                let _ = s.read(&mut req).await;
                s.write_all(b"COVER_WEBSITE_REAL_RESPONSE").await.unwrap();
                let _ = s.shutdown().await;
            }
        });

        let server_sk = SecretKey::generate().unwrap();
        let server_pk = server_sk.public_key();
        let now = 1_750_000_000u64;
        let server_cfg = RealityServerConfig {
            static_secret: server_sk,
            allowed_short_ids: vec![[1, 2, 3, 4]],
            allowed_snis: vec!["www.example.org".into()],
            cover_origin: cover_addr.to_string(),
            bucket_padding: true,
            replay_cache: ReplayCache::new(),
        };

        // 1. Plain HTTP / unauthorized scanner probe -> spliced straight to cover site.
        let bridge = Arc::new(TcpListener::bind("127.0.0.1:0").await.unwrap());
        let bridge_addr = bridge.local_addr().unwrap();
        let cfg1 = server_cfg.clone();
        let b1 = bridge.clone();
        let srv1 = tokio::spawn(async move {
            let (tcp, _) = b1.accept().await.unwrap();
            match server_accept(tcp, &cfg1, now, None).await.unwrap() {
                AcceptOutcome::Probe { stream, initial_bytes } => {
                    splice_to_cover(stream, &initial_bytes, &cfg1.cover_origin, Duration::from_secs(2)).await.unwrap();
                }
                AcceptOutcome::Authenticated { .. } => panic!("scanner must never authenticate"),
            }
        });
        let mut scanner = TcpStream::connect(bridge_addr).await.unwrap();
        scanner.write_all(b"GET / HTTP/1.1\r\nHost: www.example.org\r\n\r\n").await.unwrap();
        let mut got = Vec::new();
        scanner.read_to_end(&mut got).await.unwrap();
        drop(scanner);
        assert_eq!(got, b"COVER_WEBSITE_REAL_RESPONSE");
        srv1.await.unwrap();

        // 2. Capture a genuine ClientHello, authenticate it once, then REPLAY exact bytes -> must splice to cover!
        let eph = SecretKey::generate().unwrap();
        let mut rand_bytes = [0u8; 32];
        SystemRandom::new().fill(&mut rand_bytes).unwrap();
        let shared = eph.diffie_hellman(&server_pk).unwrap();
        let auth_key = derive_auth_key(&shared, &rand_bytes[0..16]).unwrap();
        let mut sid = [0u8; 32];
        sid[0] = PROTOCOL_VERSION;
        sid[2..6].copy_from_slice(&[1, 2, 3, 4]);
        sid[6..10].copy_from_slice(&(now as u32).to_be_bytes());
        let tag = auth_key
            .seal_in_place_separate_tag(
                Nonce::try_assume_unique_for_key(&rand_bytes[16..28]).unwrap(),
                Aad::from(b"www.example.org".as_slice()),
                &mut sid[..16],
            )
            .unwrap();
        sid[16..32].copy_from_slice(tag.as_ref());
        let valid_hello = build_client_hello(&rand_bytes, &sid, "www.example.org", &eph.public_key().0).unwrap();

        // First presentation authenticates.
        let (mut c1, s1) = tokio::io::duplex(2048);
        c1.write_all(&valid_hello).await.unwrap();
        assert!(matches!(
            server_accept(s1, &server_cfg, now, None).await.unwrap(),
            AcceptOutcome::Authenticated { .. }
        ));

        // Second presentation (replay by censor!) is treated as Probe and spliced to cover!
        let cfg2 = server_cfg.clone();
        let b2 = bridge.clone();
        let srv2 = tokio::spawn(async move {
            let (tcp, _) = b2.accept().await.unwrap();
            match server_accept(tcp, &cfg2, now + 1, None).await.unwrap() {
                AcceptOutcome::Probe { stream, initial_bytes } => {
                    splice_to_cover(stream, &initial_bytes, &cfg2.cover_origin, Duration::from_secs(2)).await.unwrap();
                }
                AcceptOutcome::Authenticated { .. } => panic!("replayed ClientHello must be rejected"),
            }
        });
        let mut replayer = TcpStream::connect(bridge_addr).await.unwrap();
        replayer.write_all(&valid_hello).await.unwrap();
        let mut got2 = Vec::new();
        replayer.read_to_end(&mut got2).await.unwrap();
        drop(replayer);
        assert_eq!(got2, b"COVER_WEBSITE_REAL_RESPONSE");
        srv2.await.unwrap();
        cover_task.await.unwrap();
    }
}
