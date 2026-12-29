//! `AccountStore`: verification sessions, challenges, users and registration, account passkeys, identity keys,
//! devices and push endpoints, provisioning envelopes, history-transfer chunks and account deletion.

use crate::codec::{Dec, Enc, arr_at, dev_key, key, ts, ulid_at};
use crate::error::{Corrupt, OpErr, StoreError, fail};
use crate::model::limits::*;
use crate::model::*;
use crate::store::{Store, rget, rscan_prefix};
use crate::tables::T;
use crate::writer::W;
use aether_core::Ulid;

fn check(ok: bool, what: &str) -> Result<(), StoreError> {
    if ok { Ok(()) } else { Err(StoreError::invalid(what)) }
}

// ---------------------------------------------------------------------------------------------------------------
// Records

const F_PHONE: u8 = 1;
const F_LOCK: u8 = 2;
const F_CRED: u8 = 4;
const F_PUBKEY: u8 = 8;

pub(crate) fn enc_user(u: &User) -> Vec<u8> {
    let mut flags = 0;
    let mut e = Enc::new(128);
    for (f, v) in [
        (F_PHONE, &u.phone_hash),
        (F_LOCK, &u.registration_lock),
        (F_CRED, &u.passkey_credential_id),
        (F_PUBKEY, &u.passkey_public_key),
    ] {
        if v.is_some() {
            flags |= f;
        }
    }
    e.u8(flags).i64(u.created_at).u32(u.passkey_sign_count);
    for v in
        [&u.phone_hash, &u.registration_lock, &u.passkey_credential_id, &u.passkey_public_key].into_iter().flatten()
    {
        e.var(v);
    }
    e.done()
}

pub(crate) fn dec_user(id: Ulid, b: &[u8]) -> Result<User, Corrupt> {
    let mut d = Dec::new(b, "user")?;
    let flags = d.u8()?;
    let created_at = d.i64()?;
    let passkey_sign_count = d.u32()?;
    let mut opt = |f: u8| -> Result<Option<Vec<u8>>, Corrupt> {
        if flags & f != 0 { Ok(Some(d.var()?.to_vec())) } else { Ok(None) }
    };
    let phone_hash = opt(F_PHONE)?;
    let registration_lock = opt(F_LOCK)?;
    let passkey_credential_id = opt(F_CRED)?;
    let passkey_public_key = opt(F_PUBKEY)?;
    Ok(User {
        id,
        phone_hash,
        passkey_credential_id,
        passkey_public_key,
        passkey_sign_count,
        registration_lock,
        created_at,
    })
}

fn enc_device(d: &Device) -> Vec<u8> {
    let mut e = Enc::new(64 + d.encrypted_name.len());
    e.u32(d.registration_id).i64(d.created_at).i64(d.last_seen_at).raw(&d.auth_key);
    match &d.push {
        Some(p) => e.u8(p.kind.code()).var(p.address.as_bytes()),
        None => e.u8(0),
    };
    e.raw(&d.encrypted_name);
    e.done()
}

pub(crate) fn dec_device(user_id: Ulid, device_id: u8, b: &[u8]) -> Result<Device, Corrupt> {
    let mut d = Dec::new(b, "device")?;
    let registration_id = d.u32()?;
    let created_at = d.i64()?;
    let last_seen_at = d.i64()?;
    let auth_key = d.take(KEY_BYTES)?.to_vec();
    let kind = d.u8()?;
    let push = if kind == 0 {
        None
    } else {
        let kind = PushKind::from_code(kind).ok_or(Corrupt("device"))?;
        let address = String::from_utf8(d.var()?.to_vec()).map_err(|_| Corrupt("device"))?;
        Some(PushEndpoint { kind, address })
    };
    let encrypted_name = d.rest().to_vec();
    Ok(Device { user_id, device_id, auth_key, registration_id, encrypted_name, created_at, last_seen_at, push })
}

/// The registration id of a device record (without decoding the rest).
pub(crate) fn dec_device_registration(b: &[u8]) -> Result<u32, Corrupt> {
    Dec::new(b, "device")?.u32()
}

/// The auth key of a device record (the token-verification hot path).
fn dec_device_auth_key(b: &[u8]) -> Result<Vec<u8>, Corrupt> {
    let mut d = Dec::new(b, "device")?;
    d.take(4 + 8 + 8)?;
    Ok(d.take(KEY_BYTES)?.to_vec())
}

/// An identity row: the Ed25519 identity key and the optional X25519 agreement key.
pub(crate) struct Identity {
    pub(crate) public_key: Vec<u8>,
    pub(crate) agreement: Option<IdentityAgreement>,
}

fn enc_identity(updated_at: i64, public_key: &[u8], agreement: Option<&IdentityAgreement>) -> Vec<u8> {
    let mut e = Enc::new(8 + 32 + 1 + 96);
    e.i64(updated_at).raw(public_key);
    match agreement {
        Some(a) => e.u8(1).raw(&a.key).raw(&a.signature),
        None => e.u8(0),
    };
    e.done()
}

pub(crate) fn dec_identity(b: &[u8]) -> Result<Identity, Corrupt> {
    let mut d = Dec::new(b, "identity")?;
    d.i64()?;
    let public_key = d.take(KEY_BYTES)?.to_vec();
    let agreement = if d.u8()? == 1 {
        Some(IdentityAgreement { key: d.take(KEY_BYTES)?.to_vec(), signature: d.take(SIGNATURE_BYTES)?.to_vec() })
    } else {
        None
    };
    Ok(Identity { public_key, agreement })
}

fn enc_passkey(p: &AccountPasskey) -> Vec<u8> {
    let mut e = Enc::new(16 + 4 + 16 + p.public_key.len());
    e.raw(&p.user_id.0).u32(p.sign_count).i64(p.created_at).i64(p.last_used_at).raw(&p.public_key);
    e.done()
}

fn dec_passkey(credential_id: &[u8], b: &[u8]) -> Result<AccountPasskey, Corrupt> {
    let mut d = Dec::new(b, "passkey")?;
    Ok(AccountPasskey {
        user_id: d.ulid()?,
        sign_count: d.u32()?,
        created_at: d.i64()?,
        last_used_at: d.i64()?,
        public_key: d.rest().to_vec(),
        credential_id: credential_id.to_vec(),
    })
}

fn passkey_index_key(user: &Ulid, created_at: i64, credential_id: &[u8]) -> Vec<u8> {
    let mut k = Vec::with_capacity(24 + credential_id.len());
    k.extend_from_slice(&user.0);
    k.extend_from_slice(&ts(created_at));
    k.extend_from_slice(credential_id);
    k
}

fn enc_verification(v: &VerificationSession) -> Vec<u8> {
    let mut e = Enc::new(128);
    e.i32(v.attempts).i64(v.expires_at).i32(v.discovery_bucket).var(&v.phone_hash).var(&v.code_hash);
    match &v.discovery_tag {
        Some(t) => e.u8(1).var(t),
        None => e.u8(0),
    };
    e.done()
}

fn dec_verification(id: Ulid, b: &[u8]) -> Result<VerificationSession, Corrupt> {
    let mut d = Dec::new(b, "verification")?;
    let attempts = d.i32()?;
    let expires_at = d.i64()?;
    let discovery_bucket = d.i32()?;
    let phone_hash = d.var()?.to_vec();
    let code_hash = d.var()?.to_vec();
    let discovery_tag = if d.u8()? == 1 { Some(d.var()?.to_vec()) } else { None };
    Ok(VerificationSession { id, phone_hash, code_hash, attempts, expires_at, discovery_bucket, discovery_tag })
}

pub(crate) fn verification_expiry_key(expires_at: i64, id: &Ulid) -> [u8; 24] {
    key(&[&ts(expires_at), &id.0])
}

fn enc_challenge(c: &Challenge) -> Vec<u8> {
    let mut e = Enc::new(32);
    e.u8(c.purpose.code()).raw(&c.user_id.0).u8(c.device_id).i64(c.expires_at);
    e.done()
}

fn dec_challenge(nonce: &[u8], b: &[u8]) -> Result<Challenge, Corrupt> {
    let mut d = Dec::new(b, "challenge")?;
    let purpose = ChallengePurpose::from_code(d.u8()?).ok_or(Corrupt("challenge"))?;
    Ok(Challenge { nonce: nonce.to_vec(), purpose, user_id: d.ulid()?, device_id: d.u8()?, expires_at: d.i64()? })
}

pub(crate) fn challenge_expiry_key(expires_at: i64, nonce: &[u8; 32]) -> [u8; 40] {
    key(&[&ts(expires_at), nonce])
}

pub(crate) fn challenge_user_key(user: &Ulid, nonce: &[u8; 32]) -> [u8; 48] {
    key(&[&user.0, nonce])
}

fn enc_expiring(expires_at: i64, data: &[u8]) -> Vec<u8> {
    let mut e = Enc::new(8 + data.len());
    e.i64(expires_at).raw(data);
    e.done()
}

/// `(expires_at, data)` of a provisioning or history record.
pub(crate) fn dec_expiring<'a>(b: &'a [u8], what: &'static str) -> Result<(i64, &'a [u8]), Corrupt> {
    let mut d = Dec::new(b, what)?;
    let exp = d.i64()?;
    Ok((exp, d.rest()))
}

/// The history bytes an account holds (`history_usage`).
fn history_usage(w: &mut W<'_>, user: &[u8]) -> Result<u64, OpErr> {
    let held = w.get_with(T::HistoryUsage, user, |v| arr_at::<8>(v, 0).map(u64::from_be_bytes))?;
    Ok(held.unwrap_or(0))
}

fn set_history_usage(w: &mut W<'_>, user: &[u8], bytes: u64) -> Result<(), OpErr> {
    if bytes == 0 {
        w.del(T::HistoryUsage, user)?;
        Ok(())
    } else {
        w.put(T::HistoryUsage, user, &bytes.to_be_bytes())
    }
}

/// Subtracts a removed chunk from its account's usage. Saturates: chunks written before the table existed were
/// never counted.
pub(crate) fn release_history(w: &mut W<'_>, hk: &[u8; 36], len: u64) -> Result<(), OpErr> {
    let held = history_usage(w, &hk[..16])?;
    set_history_usage(w, &hk[..16], held.saturating_sub(len))
}

pub(crate) fn provisioning_expiry_key(expires_at: i64, id: &[u8; 16]) -> [u8; 24] {
    key(&[&ts(expires_at), id])
}

pub(crate) fn history_key(user: &Ulid, transfer: &[u8; 16], index: i32) -> [u8; 36] {
    key(&[&user.0, transfer, &crate::codec::i32_key(index)])
}

pub(crate) fn history_expiry_key(expires_at: i64, hk: &[u8; 36]) -> [u8; 44] {
    key(&[&ts(expires_at), hk])
}

fn enc_deletion(d: &AccountDeletion) -> Vec<u8> {
    let mut e = Enc::new(9);
    e.u8(d.channel.as_u8()).i64(d.deleted_at);
    e.done()
}

fn dec_deletion(user_id: Ulid, b: &[u8]) -> Result<AccountDeletion, Corrupt> {
    let mut d = Dec::new(b, "deletion")?;
    let channel = DeletionChannel::from_u8(d.u8()?).ok_or(Corrupt("deletion"))?;
    Ok(AccountDeletion { user_id, channel, deleted_at: d.i64()? })
}

// ---------------------------------------------------------------------------------------------------------------
// Validation (PostgreSQL CHECK constraints)

fn check_user_row(u: &User) -> Result<(), StoreError> {
    check(u.phone_hash.as_ref().is_none_or(|p| p.len() == HASH_BYTES), "phone_hash must be 32 bytes")?;
    check(
        u.passkey_credential_id.as_ref().is_none_or(|c| c.len() <= MAX_CREDENTIAL_ID),
        "passkey credential id too long",
    )?;
    check(u.passkey_public_key.as_ref().is_none_or(|k| k.len() <= MAX_PUBLIC_KEY), "passkey public key too long")
}

/// The agreement key to store: `None` for absent or empty (SQL NULL), else validated.
fn agreement_of(a: Option<&IdentityAgreement>) -> Result<Option<&IdentityAgreement>, StoreError> {
    match a {
        None => Ok(None),
        Some(a) if a.key.is_empty() && a.signature.is_empty() => Ok(None),
        Some(a) => {
            check(a.key.len() == KEY_BYTES, "agreement key must be 32 bytes")?;
            check(a.signature.len() == SIGNATURE_BYTES, "agreement signature must be 64 bytes")?;
            Ok(Some(a))
        }
    }
}

fn check_device_row(d: &Device) -> Result<(), StoreError> {
    check(d.auth_key.len() == KEY_BYTES, "auth_key must be 32 bytes")?;
    check(
        d.registration_id > 0 && d.registration_id <= MAX_REGISTRATION_ID,
        "registration_id must be in 1..=2147483647",
    )?;
    check(d.encrypted_name.len() <= MAX_DEVICE_NAME, "encrypted device name too long")
}

// ---------------------------------------------------------------------------------------------------------------
// Cascades

/// Deletes a device row and everything hanging off it (prekeys, mailbox). Returns whether the device existed.
pub(crate) fn delete_device_rows(w: &mut W<'_>, user: &Ulid, dev: u8) -> Result<bool, OpErr> {
    let dk = dev_key(user, dev);
    let existed = w.del(T::Devices, &dk)?;
    crate::keys::purge_device(w, &dk)?;
    crate::mailbox::purge_device(w, &dk)?;
    Ok(existed)
}

fn device_ids(w: &mut W<'_>, user: &Ulid) -> Result<Vec<u8>, OpErr> {
    w.scan_prefix(T::Devices, &user.0, |k, _| Ok(k.get(16).copied()))
}

fn delete_all_devices(w: &mut W<'_>, user: &Ulid) -> Result<(), OpErr> {
    for dev in device_ids(w, user)? {
        delete_device_rows(w, user, dev)?;
    }
    Ok(())
}

fn delete_history_rows(w: &mut W<'_>, prefix: &[u8]) -> Result<(), OpErr> {
    let rows = w.scan_prefix(T::History, prefix, |k, v| {
        let hk: [u8; 36] = arr_at(k, 0)?;
        let (exp, data) = dec_expiring(v, "history")?;
        Ok(Some((hk, exp, data.len() as u64)))
    })?;
    for (hk, exp, len) in &rows {
        w.del(T::HistoryExpiry, &history_expiry_key(*exp, hk))?;
        release_history(w, hk, *len)?;
    }
    w.purge_prefix(T::History, prefix)
}

fn delete_challenge_rows(w: &mut W<'_>, nonce: &[u8; 32]) -> Result<Option<Challenge>, OpErr> {
    let Some(c) = w.take_with(T::Challenges, nonce, |v| dec_challenge(nonce, v))? else {
        return Ok(None);
    };
    w.del(T::ChallengesExpiry, &challenge_expiry_key(c.expires_at, nonce))?;
    if !c.user_id.is_zero() {
        w.del(T::ChallengesByUser, &challenge_user_key(&c.user_id, nonce))?;
    }
    Ok(Some(c))
}

// ---------------------------------------------------------------------------------------------------------------
// Operations

impl Store {
    // ---- verification sessions ----

    /// Inserts a verification session. `Conflict` for a duplicate id; `InvalidInput` unless both hashes are 32
    /// bytes (and `attempts` fits PG `smallint`).
    pub async fn create_verification(&self, v: VerificationSession) -> Result<(), StoreError> {
        self.room()?;
        self.write(move |w| {
            check(v.phone_hash.len() == HASH_BYTES, "phone_hash must be 32 bytes")?;
            check(v.code_hash.len() == HASH_BYTES, "code_hash must be 32 bytes")?;
            check(i16::try_from(v.attempts).is_ok(), "attempts out of range")?;
            check(v.discovery_tag.as_ref().is_none_or(|t| t.len() <= MAX_DISCOVERY_TAG), "discovery tag too long")?;
            if w.has(T::Verifications, &v.id.0)? {
                return fail(StoreError::Conflict);
            }
            w.put(T::Verifications, &v.id.0, &enc_verification(&v))?;
            w.put(T::VerificationsExpiry, &verification_expiry_key(v.expires_at, &v.id), &[])?;
            Ok(())
        })
        .await
    }

    /// The session, even when expired (the caller checks `now >= expires_at`). `NotFound` when absent.
    pub fn get_verification(&self, id: Ulid) -> Result<VerificationSession, StoreError> {
        let r = self.rtx()?;
        rget(&r.t(T::Verifications)?, &id.0, |v| dec_verification(id, v))?.ok_or(StoreError::NotFound)
    }

    /// Atomically increments the attempt counter and returns the new value (1 on a fresh session).
    pub async fn bump_verification_attempts(&self, id: Ulid) -> Result<i32, StoreError> {
        self.write(move |w| {
            let Some(mut v) = w.get_with(T::Verifications, &id.0, |b| dec_verification(id, b))? else {
                return fail(StoreError::NotFound);
            };
            v.attempts = v
                .attempts
                .checked_add(1)
                .filter(|a| i16::try_from(*a).is_ok())
                .ok_or_else(|| OpErr::Store(StoreError::invalid("attempts out of range")))?;
            w.put(T::Verifications, &id.0, &enc_verification(&v))?;
            Ok(v.attempts)
        })
        .await
    }

    /// Deletes the session; never fails for a missing one.
    pub async fn delete_verification(&self, id: Ulid) -> Result<(), StoreError> {
        self.write(move |w| {
            if let Some(exp) =
                w.take_with(T::Verifications, &id.0, |b| dec_verification(id, b).map(|v| v.expires_at))?
            {
                w.del(T::VerificationsExpiry, &verification_expiry_key(exp, &id))?;
            }
            Ok(())
        })
        .await
    }

    // ---- challenges ----

    /// Stores a single-use challenge. `InvalidInput` unless the nonce is 32 bytes; `Conflict` for a duplicate.
    pub async fn put_challenge(&self, c: Challenge) -> Result<(), StoreError> {
        self.write(move |w| {
            let Ok(nonce) = <[u8; 32]>::try_from(c.nonce.as_slice()) else {
                return fail(StoreError::invalid("nonce must be 32 bytes"));
            };
            if w.has(T::Challenges, &nonce)? {
                return fail(StoreError::Conflict);
            }
            w.put(T::Challenges, &nonce, &enc_challenge(&c))?;
            w.put(T::ChallengesExpiry, &challenge_expiry_key(c.expires_at, &nonce), &[])?;
            if !c.user_id.is_zero() {
                w.put(T::ChallengesByUser, &challenge_user_key(&c.user_id, &nonce), &[])?;
            }
            Ok(())
        })
        .await
    }

    /// Atomically removes and returns the challenge. `NotFound` when absent, and also when `now >= expires_at`
    /// (the expired challenge is consumed all the same). The purpose is not checked.
    pub async fn take_challenge(&self, nonce: &[u8], now: i64) -> Result<Challenge, StoreError> {
        let Ok(nonce) = <[u8; 32]>::try_from(nonce) else {
            return Err(StoreError::NotFound);
        };
        self.write(move |w| match delete_challenge_rows(w, &nonce)? {
            Some(c) if now < c.expires_at => Ok(c),
            _ => fail(StoreError::NotFound),
        })
        .await
    }

    // ---- users and registration ----

    /// Creates the account, or resets the existing one with the same phone hash / registration passkey (every
    /// device with its prekeys and mailbox is removed, the identity key replaced, the agreement key replaced or
    /// cleared, the registration lock kept). Returns the stored user (the existing id on re-registration).
    ///
    /// `InvalidInput` without phone hash and passkey credential (or for a CHECK violation); `Conflict` when the
    /// phone matches one account and the credential another, or when a new account's id is taken.
    pub async fn register(&self, r: Registration) -> Result<User, StoreError> {
        self.room()?;
        if r.user.phone_hash.is_none() && r.user.passkey_credential_id.is_none() {
            return Err(StoreError::invalid("account needs a phone hash or a passkey"));
        }
        self.write(move |w| register_op(w, r)).await
    }

    /// Registers an anonymous phone-less account (for censorship/blackout environments where SMS and
    /// passkey cloud sync are unreachable). Authenticated purely by its device Ed25519 keypair.
    pub async fn register_anonymous(&self, r: Registration) -> Result<User, StoreError> {
        self.room()?;
        self.write(move |w| register_op(w, r)).await
    }

    /// Moves `user_id` to another phone hash, replacing the registration-lock hash when `lock_hash` is given.
    /// `NotFound` for unknown users; `Conflict` when another account has the number.
    pub async fn change_phone(
        &self,
        user_id: Ulid,
        phone_hash: Vec<u8>,
        lock_hash: Option<Vec<u8>>,
    ) -> Result<(), StoreError> {
        self.room()?;
        self.write(move |w| {
            let Some(mut u) = w.get_with(T::Users, &user_id.0, |v| dec_user(user_id, v))? else {
                return fail(StoreError::NotFound);
            };
            if let Some(holder) = w.get_with(T::UsersByPhone, &phone_hash, |v| ulid_at(v, 0))?
                && holder != user_id
            {
                return fail(StoreError::Conflict);
            }
            if let Some(old) = &u.phone_hash {
                w.del(T::UsersByPhone, old)?;
            }
            w.put(T::UsersByPhone, &phone_hash, &user_id.0)?;
            crate::moderation::carry_to_user(w, &phone_hash, &user_id)?;
            u.phone_hash = Some(phone_hash);
            if lock_hash.is_some() {
                u.registration_lock = lock_hash;
            }
            check_user_row(&u)?;
            w.put(T::Users, &user_id.0, &enc_user(&u))?;
            Ok(())
        })
        .await
    }

    /// The account with this phone hash (with its registration lock).
    pub fn user_by_phone_hash(&self, phone_hash: &[u8]) -> Result<User, StoreError> {
        self.user_by_index(T::UsersByPhone, phone_hash)
    }

    /// The account whose registration passkey has this credential id (account passkeys are not consulted).
    pub fn user_by_passkey(&self, credential_id: &[u8]) -> Result<User, StoreError> {
        self.user_by_index(T::UsersByCredential, credential_id)
    }

    fn user_by_index(&self, index: T, k: &[u8]) -> Result<User, StoreError> {
        let r = self.rtx()?;
        let id = rget(&r.t(index)?, k, |v| ulid_at(v, 0))?.ok_or(StoreError::NotFound)?;
        rget(&r.t(T::Users)?, &id.0, |v| dec_user(id, v))?.ok_or(StoreError::NotFound)
    }

    /// Sets the registration passkey's signature counter.
    pub async fn update_passkey_sign_count(&self, user_id: Ulid, count: u32) -> Result<(), StoreError> {
        self.write(move |w| {
            let Some(mut u) = w.get_with(T::Users, &user_id.0, |v| dec_user(user_id, v))? else {
                return fail(StoreError::NotFound);
            };
            u.passkey_sign_count = count;
            w.put(T::Users, &user_id.0, &enc_user(&u))
        })
        .await
    }

    /// The account. `NotFound` when absent.
    pub fn get_user(&self, user_id: Ulid) -> Result<User, StoreError> {
        let r = self.rtx()?;
        rget(&r.t(T::Users)?, &user_id.0, |v| dec_user(user_id, v))?.ok_or(StoreError::NotFound)
    }

    /// Stores (32 bytes) or with `None` clears the registration-lock hash. `NotFound` for unknown users.
    pub async fn set_registration_lock(&self, user_id: Ulid, lock_hash: Option<Vec<u8>>) -> Result<(), StoreError> {
        self.write(move |w| {
            let Some(mut u) = w.get_with(T::Users, &user_id.0, |v| dec_user(user_id, v))? else {
                return fail(StoreError::NotFound);
            };
            check(
                lock_hash.as_ref().is_none_or(|l| l.len() == REGISTRATION_LOCK_BYTES),
                "registration lock must be 32 bytes",
            )?;
            u.registration_lock = lock_hash;
            w.put(T::Users, &user_id.0, &enc_user(&u))
        })
        .await
    }

    // ---- account passkeys ----

    /// Adds a passkey to an account. `InvalidInput` for an empty credential or public key (or a credential
    /// longer than 1023 bytes); `NotFound` for an unknown user; `Conflict` when the credential is any account's
    /// registration passkey or already an account passkey. `created_at == 0` means now.
    pub async fn add_passkey(&self, p: AccountPasskey) -> Result<(), StoreError> {
        self.room()?;
        if p.credential_id.is_empty() || p.public_key.is_empty() {
            return Err(StoreError::invalid("passkey needs a credential id and a public key"));
        }
        self.write(move |w| {
            let mut p = p;
            if !w.has(T::Users, &p.user_id.0)? {
                return fail(StoreError::NotFound);
            }
            if w.has(T::UsersByCredential, &p.credential_id)? {
                return fail(StoreError::Conflict);
            }
            check(p.credential_id.len() <= MAX_CREDENTIAL_ID, "credential id must be 1..1023 bytes")?;
            check(p.public_key.len() <= MAX_PUBLIC_KEY, "passkey public key too long")?;
            if w.has(T::Passkeys, &p.credential_id)? {
                return fail(StoreError::Conflict);
            }
            if p.created_at == 0 {
                p.created_at = w.now;
            }
            p.last_used_at = 0;
            w.put(T::Passkeys, &p.credential_id, &enc_passkey(&p))?;
            w.put(T::PasskeysByUser, &passkey_index_key(&p.user_id, p.created_at, &p.credential_id), &[])?;
            Ok(())
        })
        .await
    }

    /// The account's added passkeys, ordered by `created_at` then credential id (bytewise). Unknown user → empty.
    pub fn list_passkeys(&self, user_id: Ulid) -> Result<Vec<AccountPasskey>, StoreError> {
        let r = self.rtx()?;
        let creds = rscan_prefix(&r.t(T::PasskeysByUser)?, &user_id.0, |k, _| Ok(k.get(24..).map(<[u8]>::to_vec)))?;
        let passkeys = r.t(T::Passkeys)?;
        let mut out = Vec::with_capacity(creds.len());
        for c in creds {
            if let Some(p) = rget(&passkeys, &c, |v| dec_passkey(&c, v))? {
                out.push(p);
            }
        }
        Ok(out)
    }

    /// The account passkey with this credential id (registration passkeys are not consulted).
    pub fn passkey_by_credential(&self, credential_id: &[u8]) -> Result<AccountPasskey, StoreError> {
        let r = self.rtx()?;
        rget(&r.t(T::Passkeys)?, credential_id, |v| dec_passkey(credential_id, v))?.ok_or(StoreError::NotFound)
    }

    /// Records a successful assertion. `NotFound` unless the credential belongs to `user_id`.
    pub async fn touch_passkey(
        &self,
        user_id: Ulid,
        credential_id: &[u8],
        sign_count: u32,
        at: i64,
    ) -> Result<(), StoreError> {
        let cred = credential_id.to_vec();
        self.write(move |w| {
            let Some(mut p) = w.get_with(T::Passkeys, &cred, |v| dec_passkey(&cred, v))? else {
                return fail(StoreError::NotFound);
            };
            if p.user_id != user_id {
                return fail(StoreError::NotFound);
            }
            p.sign_count = sign_count;
            p.last_used_at = at;
            w.put(T::Passkeys, &cred, &enc_passkey(&p))
        })
        .await
    }

    /// Removes an account passkey. `NotFound` unless the credential belongs to `user_id`.
    pub async fn remove_passkey(&self, user_id: Ulid, credential_id: &[u8]) -> Result<(), StoreError> {
        let cred = credential_id.to_vec();
        self.write(move |w| {
            let Some(p) = w.get_with(T::Passkeys, &cred, |v| dec_passkey(&cred, v))? else {
                return fail(StoreError::NotFound);
            };
            if p.user_id != user_id {
                return fail(StoreError::NotFound);
            }
            w.del(T::Passkeys, &cred)?;
            w.del(T::PasskeysByUser, &passkey_index_key(&user_id, p.created_at, &cred))?;
            Ok(())
        })
        .await
    }

    // ---- identity keys ----

    /// The account's 32-byte Ed25519 identity key. `NotFound` without one.
    pub fn identity_key(&self, user_id: Ulid) -> Result<Vec<u8>, StoreError> {
        let r = self.rtx()?;
        rget(&r.t(T::Identity)?, &user_id.0, dec_identity)?.map(|i| i.public_key).ok_or(StoreError::NotFound)
    }

    /// The account's Ed25519 identity key and its X25519 agreement key, when published. `NotFound` without one.
    pub fn identity_keys(&self, user_id: Ulid) -> Result<(Vec<u8>, Option<IdentityAgreement>), StoreError> {
        let r = self.rtx()?;
        rget(&r.t(T::Identity)?, &user_id.0, dec_identity)?
            .map(|i| (i.public_key, i.agreement))
            .ok_or(StoreError::NotFound)
    }

    /// Publishes (overwrites) the account's X25519 identity agreement key; both fields empty clears it.
    /// `NotFound` without an identity key.
    pub async fn set_identity_agreement(&self, user_id: Ulid, a: IdentityAgreement) -> Result<(), StoreError> {
        self.write(move |w| {
            let Some(ident) = w.get_with(T::Identity, &user_id.0, dec_identity)? else {
                return fail(StoreError::NotFound);
            };
            let agreement = agreement_of(Some(&a))?;
            let rec = enc_identity(w.now, &ident.public_key, agreement);
            w.put(T::Identity, &user_id.0, &rec)?;
            if let Some(a) = agreement {
                crate::kt::append(w, &user_id, &ident.public_key, &a.key)?;
            }
            Ok(())
        })
        .await
    }

    // ---- devices ----

    /// One device. `push` is set only when both kind and address are stored.
    pub fn get_device(&self, user_id: Ulid, device_id: u8) -> Result<Device, StoreError> {
        let r = self.rtx()?;
        rget(&r.t(T::Devices)?, &dev_key(&user_id, device_id), |v| dec_device(user_id, device_id, v))?
            .ok_or(StoreError::NotFound)
    }

    /// The account's devices by ascending id; unknown user → empty.
    pub fn list_devices(&self, user_id: Ulid) -> Result<Vec<Device>, StoreError> {
        let r = self.rtx()?;
        rscan_prefix(&r.t(T::Devices)?, &user_id.0, |k, v| {
            let dev = k.get(16).copied().ok_or(Corrupt("device key"))?;
            dec_device(user_id, dev, v).map(Some)
        })
    }

    pub(crate) fn device_auth_key_of(&self, user_id: &Ulid, device_id: u8) -> Result<Option<Vec<u8>>, StoreError> {
        let r = self.rtx()?;
        rget(&r.t(T::Devices)?, &dev_key(user_id, device_id), dec_device_auth_key)
    }

    /// Adds a companion with the lowest free id in 2..=6 (input `device_id` ignored) and returns the stored row.
    /// `NotFound` for an unknown user; `DeviceLimit` when every id is taken.
    pub async fn add_device(&self, d: Device) -> Result<Device, StoreError> {
        self.room()?;
        self.write(move |w| {
            let user = d.user_id;
            if !w.has(T::Users, &user.0)? {
                return fail(StoreError::NotFound);
            }
            let taken = device_ids(w, &user)?;
            let Some(free) = (2..=MAX_DEVICES).find(|id| !taken.contains(id)) else {
                return fail(StoreError::DeviceLimit);
            };
            check_device_row(&d)?;
            let dev = Device {
                user_id: user,
                device_id: free,
                auth_key: d.auth_key,
                registration_id: d.registration_id,
                encrypted_name: d.encrypted_name,
                created_at: w.now,
                last_seen_at: w.now,
                push: None,
            };
            w.put(T::Devices, &dev_key(&user, free), &enc_device(&dev))?;
            Ok(dev)
        })
        .await
    }

    /// Removes a device (any id, the primary included) with its prekeys and mailbox. `NotFound` when absent.
    pub async fn remove_device(&self, user_id: Ulid, device_id: u8) -> Result<(), StoreError> {
        self.write(move |w| {
            if !w.has(T::Devices, &dev_key(&user_id, device_id))? {
                return fail(StoreError::NotFound);
            }
            delete_device_rows(w, &user_id, device_id)?;
            Ok(())
        })
        .await
    }

    /// Sets `last_seen_at`. `NotFound` when absent.
    pub async fn touch_device(&self, user_id: Ulid, device_id: u8, at: i64) -> Result<(), StoreError> {
        self.update_device(user_id, device_id, move |d| {
            d.last_seen_at = at;
            Ok(())
        })
        .await
    }

    /// Stores (or with `None` clears) the device's push wake-up address. `NotFound` when absent; `InvalidInput`
    /// for an address over 2048 bytes.
    pub async fn set_push_endpoint(
        &self,
        user_id: Ulid,
        device_id: u8,
        endpoint: Option<PushEndpoint>,
    ) -> Result<(), StoreError> {
        self.update_device(user_id, device_id, move |d| {
            check(endpoint.as_ref().is_none_or(|e| e.address.len() <= MAX_PUSH_ADDRESS), "push address too long")?;
            d.push = endpoint;
            Ok(())
        })
        .await
    }

    async fn update_device(
        &self,
        user_id: Ulid,
        device_id: u8,
        f: impl FnOnce(&mut Device) -> Result<(), StoreError> + Send + 'static,
    ) -> Result<(), StoreError> {
        self.write(move |w| {
            let dk = dev_key(&user_id, device_id);
            let Some(mut d) = w.get_with(T::Devices, &dk, |v| dec_device(user_id, device_id, v))? else {
                return fail(StoreError::NotFound);
            };
            f(&mut d)?;
            w.put(T::Devices, &dk, &enc_device(&d))
        })
        .await
    }

    // ---- provisioning envelopes ----

    /// Parks a sealed provisioning envelope. `InvalidInput` unless the id is 16 bytes and the envelope at most
    /// 16384 bytes; `Conflict` while an unexpired envelope waits under the id (an expired one is replaced).
    pub async fn put_provisioning(&self, id: Vec<u8>, envelope: Vec<u8>, expires_at: i64) -> Result<(), StoreError> {
        self.room()?;
        self.write(move |w| {
            let Ok(id) = <[u8; 16]>::try_from(id.as_slice()) else {
                return fail(StoreError::invalid("provisioning id must be 16 bytes"));
            };
            check(envelope.len() <= MAX_PROVISIONING_ENVELOPE, "provisioning envelope too large")?;
            if let Some(old) = w.get_with(T::Provisioning, &id, |v| dec_expiring(v, "provisioning").map(|e| e.0))? {
                if old > w.now {
                    return fail(StoreError::Conflict);
                }
                w.del(T::Provisioning, &id)?;
                w.del(T::ProvisioningExpiry, &provisioning_expiry_key(old, &id))?;
            }
            let (now, mut budget) = (w.now, crate::sweep::OPPORTUNISTIC);
            crate::sweep::sweep_provisioning(w, now, &mut budget)?;
            w.put(T::Provisioning, &id, &enc_expiring(expires_at, &envelope))?;
            w.put(T::ProvisioningExpiry, &provisioning_expiry_key(expires_at, &id), &[])?;
            Ok(())
        })
        .await
    }

    /// Atomically removes and returns the envelope. `NotFound` when absent or expired (`now >= expires_at`; the
    /// expired envelope is consumed).
    pub async fn take_provisioning(&self, id: &[u8], now: i64) -> Result<Vec<u8>, StoreError> {
        let Ok(id) = <[u8; 16]>::try_from(id) else {
            return Err(StoreError::NotFound);
        };
        self.write(move |w| {
            let Some((exp, env)) =
                w.take_with(T::Provisioning, &id, |v| dec_expiring(v, "provisioning").map(|(e, d)| (e, d.to_vec())))?
            else {
                return fail(StoreError::NotFound);
            };
            w.del(T::ProvisioningExpiry, &provisioning_expiry_key(exp, &id))?;
            if now >= exp {
                return fail(StoreError::NotFound);
            }
            Ok(env)
        })
        .await
    }

    // ---- history-transfer chunks ----

    /// Stores (or replaces, extending the expiry) one history-transfer chunk; index -1 is the manifest.
    /// `InvalidInput` for a transfer id that is not 16 bytes, an index outside -1..=4095, data over 1 MiB or an
    /// unknown user; `QuotaExceeded` when the account would hold more than
    /// [`crate::StoreOptions::history_quota_bytes`].
    pub async fn put_history_chunk(
        &self,
        user_id: Ulid,
        transfer: Vec<u8>,
        index: i32,
        data: Vec<u8>,
        expires_at: i64,
    ) -> Result<(), StoreError> {
        self.room()?;
        let quota = self.inner.history_quota;
        self.write(move |w| {
            let Ok(transfer) = <[u8; 16]>::try_from(transfer.as_slice()) else {
                return fail(StoreError::invalid("transfer id must be 16 bytes"));
            };
            check((MIN_HISTORY_INDEX..=MAX_HISTORY_INDEX).contains(&index), "history index out of range")?;
            check(data.len() <= MAX_HISTORY_CHUNK, "history chunk too large")?;
            if !w.has(T::Users, &user_id.0)? {
                return fail(StoreError::invalid("history chunk for an unknown user"));
            }
            let hk = history_key(&user_id, &transfer, index);
            let (now, mut budget) = (w.now, crate::sweep::OPPORTUNISTIC);
            crate::sweep::sweep_history(w, now, &mut budget)?;
            let old = w.get_with(T::History, &hk, |v| dec_expiring(v, "history").map(|(e, d)| (e, d.len() as u64)))?;
            let replaced = old.map_or(0, |(_, len)| len);
            let held = history_usage(w, &user_id.0)?.saturating_sub(replaced).saturating_add(data.len() as u64);
            if quota > 0 && held > quota {
                return fail(StoreError::QuotaExceeded);
            }
            if let Some((exp, _)) = old {
                w.del(T::HistoryExpiry, &history_expiry_key(exp, &hk))?;
            }
            set_history_usage(w, &user_id.0, held)?;
            w.put(T::History, &hk, &enc_expiring(expires_at, &data))?;
            w.put(T::HistoryExpiry, &history_expiry_key(expires_at, &hk), &[])?;
            Ok(())
        })
        .await
    }

    /// The chunk's data while `expires_at > now`; else `NotFound`. Reading does not consume it.
    pub fn get_history_chunk(
        &self,
        user_id: Ulid,
        transfer: &[u8],
        index: i32,
        now: i64,
    ) -> Result<Vec<u8>, StoreError> {
        let Ok(transfer) = <[u8; 16]>::try_from(transfer) else {
            return Err(StoreError::NotFound);
        };
        let r = self.rtx()?;
        rget(&r.t(T::History)?, &history_key(&user_id, &transfer, index), |v| {
            dec_expiring(v, "history").map(|(e, d)| (e > now).then(|| d.to_vec()))
        })?
        .flatten()
        .ok_or(StoreError::NotFound)
    }

    /// Deletes every chunk of a transfer (no error when there is none).
    pub async fn delete_history(&self, user_id: Ulid, transfer: &[u8]) -> Result<(), StoreError> {
        let Ok(transfer) = <[u8; 16]>::try_from(transfer) else {
            return Ok(());
        };
        self.write(move |w| delete_history_rows(w, &key::<32>(&[&user_id.0, &transfer]))).await
    }

    // ---- account deletion ----

    /// Removes the user and everything it owns in one transaction (devices with prekeys, mailboxes and push
    /// endpoints, identity, passkeys, username, discovery entry, history chunks, media rows, challenges) and
    /// records `d` as the audit entry (an existing entry is kept). `NotFound` when the user does not exist.
    pub async fn delete_account(&self, d: AccountDeletion) -> Result<(), StoreError> {
        self.write(move |w| delete_account_op(w, d)).await
    }

    /// The audit entry of a deleted account; `NotFound` when it was never deleted.
    pub fn account_deletion(&self, user_id: Ulid) -> Result<AccountDeletion, StoreError> {
        let r = self.rtx()?;
        rget(&r.t(T::Deletions)?, &user_id.0, |v| dec_deletion(user_id, v))?.ok_or(StoreError::NotFound)
    }

    // ---- unauthenticated sealed-sender delivery keys ----

    /// Stores `salt[16] || sha256(salt || delivery_key)[32]` for `user_id` so unauthenticated
    /// `POST /v1/messages/sealed` can verify delivery access without learning the sender's identity.
    pub async fn set_delivery_key(&self, user_id: Ulid, salted_hash: [u8; 48]) -> Result<(), StoreError> {
        self.write(move |w| {
            if !w.has(T::Users, &user_id.0)? {
                return fail(StoreError::NotFound);
            }
            w.put(T::DeliveryKeys, &user_id.0, &salted_hash)?;
            Ok(())
        })
        .await
    }

    /// Removes `user_id`'s unauthenticated sealed-sender delivery key.
    pub async fn clear_delivery_key(&self, user_id: Ulid) -> Result<(), StoreError> {
        self.write(move |w| {
            w.del(T::DeliveryKeys, &user_id.0)?;
            Ok(())
        })
        .await
    }

    /// Returns `Some(salt[16] || sha256(salt || key)[32])` when `user_id` configured a delivery key.
    pub fn get_delivery_key(&self, user_id: Ulid) -> Result<Option<[u8; 48]>, StoreError> {
        let r = self.rtx()?;
        rget(&r.t(T::DeliveryKeys)?, &user_id.0, |v| arr_at::<48>(v, 0))
    }
}

fn register_op(w: &mut W<'_>, r: Registration) -> Result<User, OpErr> {
    let by_phone = match &r.user.phone_hash {
        Some(p) => w.get_with(T::UsersByPhone, p, |v| ulid_at(v, 0))?,
        None => None,
    };
    let by_cred = match &r.user.passkey_credential_id {
        Some(c) => w.get_with(T::UsersByCredential, c, |v| ulid_at(v, 0))?,
        None => None,
    };
    let split = matches!((by_phone, by_cred), (Some(a), Some(b)) if a != b);
    let mut u = r.user.clone();
    u.registration_lock = None;
    let existing = match by_phone.or(by_cred) {
        Some(id) => Some(
            w.get_with(T::Users, &id.0, |v| dec_user(id, v))?
                .ok_or_else(|| OpErr::Fatal("user index points at a missing user".into()))?,
        ),
        None => None,
    };
    if let Some(ex) = &existing {
        u.id = ex.id;
        u.created_at = ex.created_at;
        u.registration_lock = ex.registration_lock.clone();
        if u.phone_hash.is_none() {
            u.phone_hash = ex.phone_hash.clone();
        }
        if u.passkey_credential_id.is_none() {
            u.passkey_credential_id = ex.passkey_credential_id.clone();
            u.passkey_public_key = ex.passkey_public_key.clone();
            u.passkey_sign_count = ex.passkey_sign_count;
        }
    }
    // Same order as PostgreSQL: the users row's CHECKs, then its unique keys, then identity and device rows.
    check_user_row(&u)?;
    if split || (existing.is_none() && w.has(T::Users, &u.id.0)?) {
        return fail(StoreError::Conflict);
    }
    check(r.identity_key.len() == KEY_BYTES, "identity key must be 32 bytes")?;
    let agreement = agreement_of(r.identity_agreement.as_ref())?;
    check_device_row(&r.primary)?;

    match &existing {
        Some(ex) => {
            delete_all_devices(w, &u.id)?;
            if ex.phone_hash != u.phone_hash {
                if let Some(p) = &ex.phone_hash {
                    w.del(T::UsersByPhone, p)?;
                }
                if let Some(p) = &u.phone_hash {
                    w.put(T::UsersByPhone, p, &u.id.0)?;
                }
            }
            if ex.passkey_credential_id != u.passkey_credential_id {
                if let Some(c) = &ex.passkey_credential_id {
                    w.del(T::UsersByCredential, c)?;
                }
                if let Some(c) = &u.passkey_credential_id {
                    w.put(T::UsersByCredential, c, &u.id.0)?;
                }
            }
        }
        None => {
            u.created_at = w.now;
            if let Some(p) = &u.phone_hash {
                w.put(T::UsersByPhone, p, &u.id.0)?;
                crate::moderation::carry_to_user(w, p, &u.id)?;
            }
            if let Some(c) = &u.passkey_credential_id {
                w.put(T::UsersByCredential, c, &u.id.0)?;
            }
        }
    }
    w.put(T::Users, &u.id.0, &enc_user(&u))?;
    let ident = enc_identity(w.now, &r.identity_key, agreement);
    w.put(T::Identity, &u.id.0, &ident)?;
    if let Some(a) = agreement {
        crate::kt::append(w, &u.id, &r.identity_key, &a.key)?;
    }
    let primary = Device {
        user_id: u.id,
        device_id: PRIMARY_DEVICE,
        auth_key: r.primary.auth_key,
        registration_id: r.primary.registration_id,
        encrypted_name: r.primary.encrypted_name,
        created_at: w.now,
        last_seen_at: w.now,
        push: None,
    };
    w.put(T::Devices, &dev_key(&u.id, PRIMARY_DEVICE), &enc_device(&primary))?;
    Ok(u)
}

fn delete_account_op(w: &mut W<'_>, d: AccountDeletion) -> Result<(), OpErr> {
    let id = d.user_id;
    let Some(u) = w.take_with(T::Users, &id.0, |v| dec_user(id, v))? else {
        return fail(StoreError::NotFound);
    };
    if let Some(p) = &u.phone_hash {
        w.del(T::UsersByPhone, p)?;
    }
    if let Some(c) = &u.passkey_credential_id {
        w.del(T::UsersByCredential, c)?;
    }
    delete_all_devices(w, &id)?;
    w.del(T::Identity, &id.0)?;
    w.del(T::DeliveryKeys, &id.0)?;
    // The log is append-only: the leaf stays, but the account no longer resolves to it.
    w.del(T::KtAccounts, &id.0)?;
    // Account passkeys.
    let creds = w.scan_prefix(T::PasskeysByUser, &id.0, |k, _| Ok(k.get(24..).map(<[u8]>::to_vec)))?;
    for c in &creds {
        w.del(T::Passkeys, c)?;
    }
    w.purge_prefix(T::PasskeysByUser, &id.0)?;
    crate::directory::delete_user_rows(w, &id)?;
    crate::links::delete_user_rows(w, &id)?;
    crate::moderation::carry_to_phone(w, &id, u.phone_hash.as_deref())?;
    delete_history_rows(w, &id.0)?;
    crate::media::delete_owner_rows(w, &id)?;
    // Challenges carry no foreign key: remove every challenge naming the user, whatever its purpose.
    let nonces = w.scan_prefix(T::ChallengesByUser, &id.0, |k, _| arr_at::<32>(k, 16).map(Some))?;
    for n in &nonces {
        delete_challenge_rows(w, n)?;
    }
    if !w.has(T::Deletions, &id.0)? {
        w.put(T::Deletions, &id.0, &enc_deletion(&d))?;
    }
    Ok(())
}
