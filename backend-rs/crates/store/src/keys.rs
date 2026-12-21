//! `KeyStore`: PQXDH prekeys.
//!
//! Per device, `device_keys` holds the one-time counters, the id of the last-resort PQ key and the newest two
//! signed prekeys (newest first: the current key plus one predecessor for in-flight initiations). One-time keys
//! live in `one_time_prekeys` / `pq_prekeys` keyed by `(user, device, key_id)`, so the lowest id is the first key
//! of the device's range. As in PostgreSQL, one-time PQ keys and the last-resort key share one id space.

use crate::codec::{Dec, Enc, arr_at, dev_key, key};
use crate::error::{Corrupt, OpErr, StoreError, fail};
use crate::model::limits::*;
use crate::model::*;
use crate::store::{Store, rget};
use crate::tables::T;
use crate::writer::{W, successor};
use aether_core::Ulid;

/// The per-device key state.
#[derive(Default)]
struct DevKeys {
    one_time: u32,
    pq: u32,
    last_resort: Option<u32>,
    /// Newest first, at most two.
    signed: Vec<SignedPreKey>,
}

fn enc_devkeys(s: &DevKeys) -> Vec<u8> {
    let mut e = Enc::new(16 + s.signed.len() * 100);
    e.u32(s.one_time).u32(s.pq);
    match s.last_resort {
        Some(id) => e.u8(1).u32(id),
        None => e.u8(0).u32(0),
    };
    e.u8(s.signed.len() as u8);
    for k in &s.signed {
        e.u32(k.key_id).raw(&k.public_key).raw(&k.signature);
    }
    e.done()
}

fn dec_devkeys(b: &[u8]) -> Result<DevKeys, Corrupt> {
    let mut d = Dec::new(b, "device keys")?;
    let one_time = d.u32()?;
    let pq = d.u32()?;
    let has_lr = d.u8()?;
    let lr = d.u32()?;
    let n = d.u8()?;
    let mut signed = Vec::with_capacity(n as usize);
    for _ in 0..n {
        signed.push(SignedPreKey {
            key_id: d.u32()?,
            public_key: d.take(KEY_BYTES)?.to_vec(),
            signature: d.take(SIGNATURE_BYTES)?.to_vec(),
        });
    }
    Ok(DevKeys { one_time, pq, last_resort: (has_lr == 1).then_some(lr), signed })
}

fn prekey_key(dk: &[u8; 17], key_id: u32) -> [u8; 21] {
    key(&[dk, &key_id.to_be_bytes()])
}

fn enc_otk(public_key: &[u8]) -> Vec<u8> {
    Enc::new(KEY_BYTES).raw(public_key).done()
}

fn enc_pq(k: &PqPreKey, last_resort: bool) -> Vec<u8> {
    Enc::new(1 + PQ_KEY_BYTES + SIGNATURE_BYTES).u8(u8::from(last_resort)).raw(&k.public_key).raw(&k.signature).done()
}

/// Whether a stored PQ row is the last-resort key.
fn pq_is_last_resort(b: &[u8]) -> Result<bool, Corrupt> {
    Ok(Dec::new(b, "pq prekey")?.u8()? == 1)
}

fn dec_pq(key_id: u32, b: &[u8]) -> Result<PqPreKey, Corrupt> {
    let mut d = Dec::new(b, "pq prekey")?;
    let last_resort = d.u8()? == 1;
    Ok(PqPreKey {
        key_id,
        last_resort,
        public_key: d.take(PQ_KEY_BYTES)?.to_vec(),
        signature: d.take(SIGNATURE_BYTES)?.to_vec(),
    })
}

fn key_id_of(k: &[u8]) -> Result<u32, Corrupt> {
    arr_at::<4>(k, 17).map(u32::from_be_bytes)
}

fn check(ok: bool, what: &str) -> Result<(), StoreError> {
    if ok { Ok(()) } else { Err(StoreError::invalid(what)) }
}

fn check_upload(up: &PreKeyUpload) -> Result<(), StoreError> {
    if let Some(s) = &up.signed_pre_key {
        check(s.key_id <= MAX_KEY_ID, "key id out of range")?;
        check(s.public_key.len() == KEY_BYTES, "signed prekey must be 32 bytes")?;
        check(s.signature.len() == SIGNATURE_BYTES, "signed prekey signature must be 64 bytes")?;
    }
    for k in &up.one_time_pre_keys {
        check(k.key_id <= MAX_KEY_ID, "key id out of range")?;
        check(k.public_key.len() == KEY_BYTES, "one-time prekey must be 32 bytes")?;
    }
    for k in up.pq_pre_keys.iter().chain(&up.last_resort_pq) {
        check(k.key_id <= MAX_KEY_ID, "key id out of range")?;
        check(k.public_key.len() == PQ_KEY_BYTES, "PQ prekey must be 1184 bytes")?;
        check(k.signature.len() == SIGNATURE_BYTES, "PQ prekey signature must be 64 bytes")?;
    }
    Ok(())
}

/// Deletes every prekey of a device (`dk` = user ‖ device).
pub(crate) fn purge_device(w: &mut W<'_>, dk: &[u8; 17]) -> Result<(), OpErr> {
    w.del(T::DeviceKeys, dk)?;
    w.purge_prefix(T::OneTime, dk)?;
    w.purge_prefix(T::Pq, dk)
}

fn put_pre_keys_op(w: &mut W<'_>, user: Ulid, dev: u8, up: PreKeyUpload) -> Result<(), OpErr> {
    let dk = dev_key(&user, dev);
    if !w.has(T::Devices, &dk)? {
        return fail(StoreError::NotFound);
    }
    check_upload(&up)?;
    if up.signed_pre_key.is_none()
        && up.one_time_pre_keys.is_empty()
        && up.pq_pre_keys.is_empty()
        && up.last_resort_pq.is_none()
    {
        return Ok(());
    }
    let mut st = w.get_with(T::DeviceKeys, &dk, dec_devkeys)?.unwrap_or_default();
    if let Some(s) = up.signed_pre_key {
        st.signed.retain(|k| k.key_id != s.key_id);
        st.signed.insert(0, s);
        st.signed.truncate(2);
    }
    for k in &up.one_time_pre_keys {
        let kk = prekey_key(&dk, k.key_id);
        if !w.has(T::OneTime, &kk)? {
            st.one_time += 1;
        }
        w.put(T::OneTime, &kk, &enc_otk(&k.public_key))?;
    }
    for k in &up.pq_pre_keys {
        let kk = prekey_key(&dk, k.key_id);
        match w.get_with(T::Pq, &kk, pq_is_last_resort)? {
            // Uploading a one-time key under the last-resort id converts that row (as PostgreSQL does).
            Some(true) => {
                st.pq += 1;
                st.last_resort = None;
            }
            Some(false) => {}
            None => st.pq += 1,
        }
        w.put(T::Pq, &kk, &enc_pq(k, false))?;
    }
    if let Some(lr) = &up.last_resort_pq {
        if let Some(old) = st.last_resort.take() {
            w.del(T::Pq, &prekey_key(&dk, old))?;
        }
        let kk = prekey_key(&dk, lr.key_id);
        if w.get_with(T::Pq, &kk, pq_is_last_resort)? == Some(false) {
            st.pq = st.pq.saturating_sub(1);
        }
        w.put(T::Pq, &kk, &enc_pq(lr, true))?;
        st.last_resort = Some(lr.key_id);
    }
    w.put(T::DeviceKeys, &dk, &enc_devkeys(&st))
}

fn take_bundle_op(w: &mut W<'_>, user: Ulid, dev: u8) -> Result<Bundle, OpErr> {
    let dk = dev_key(&user, dev);
    let Some(registration_id) = w.get_with(T::Devices, &dk, crate::accounts::dec_device_registration)? else {
        return fail(StoreError::NotFound);
    };
    let Some(identity) = w.get_with(T::Identity, &user.0, crate::accounts::dec_identity)? else {
        return fail(StoreError::NotFound);
    };
    let mut st = w.get_with(T::DeviceKeys, &dk, dec_devkeys)?.unwrap_or_default();
    let Some(signed) = st.signed.first().cloned() else {
        return fail(StoreError::NotFound);
    };
    let hi = successor(&dk);
    let lo = prekey_key(&dk, 0);
    let mut changed = false;

    let one_time_pre_key = match w
        .scan(T::OneTime, &lo, hi.as_deref(), 1, |k, v| {
            let mut d = Dec::new(v, "one-time prekey")?;
            Ok(Some(OneTimePreKey { key_id: key_id_of(k)?, public_key: d.take(KEY_BYTES)?.to_vec() }))
        })?
        .pop()
    {
        Some(k) => {
            w.del(T::OneTime, &prekey_key(&dk, k.key_id))?;
            st.one_time = st.one_time.saturating_sub(1);
            changed = true;
            Some(k)
        }
        None => None,
    };

    let one_time_pq = w
        .scan(T::Pq, &lo, hi.as_deref(), 1, |k, v| {
            let id = key_id_of(k)?;
            let pq = dec_pq(id, v)?;
            Ok((!pq.last_resort).then_some(pq))
        })?
        .pop();
    let pq_pre_key = match one_time_pq {
        Some(k) => {
            w.del(T::Pq, &prekey_key(&dk, k.key_id))?;
            st.pq = st.pq.saturating_sub(1);
            changed = true;
            Some(k)
        }
        None => match st.last_resort {
            Some(id) => w.get_with(T::Pq, &prekey_key(&dk, id), |v| dec_pq(id, v))?,
            None => None,
        },
    };
    if changed {
        w.put(T::DeviceKeys, &dk, &enc_devkeys(&st))?;
    }
    Ok(Bundle {
        user_id: user,
        device_id: dev,
        registration_id,
        identity_key: identity.public_key,
        identity_agreement: identity.agreement,
        signed_pre_key: signed,
        one_time_pre_key,
        pq_pre_key,
    })
}

impl Store {
    /// Stores a prekey upload for a device, all or nothing: the signed prekey (keeping the previous one as
    /// predecessor), one-time keys (an existing id is replaced), one-time PQ keys and the last-resort PQ key
    /// (replacing the previous last-resort key). `NotFound` for an unknown device; `InvalidInput` for a wrong key
    /// length or a key id above 2^31-1. An empty upload is a no-op.
    pub async fn put_pre_keys(&self, user_id: Ulid, device_id: u8, up: PreKeyUpload) -> Result<(), StoreError> {
        self.room()?;
        self.write(move |w| put_pre_keys_op(w, user_id, device_id, up)).await
    }

    /// Returns a bundle, atomically consuming the lowest-id one-time prekey and the lowest-id one-time PQ prekey
    /// (else serving the last-resort PQ key, which is never consumed). Each one-time key is handed out at most
    /// once. `NotFound` without device, identity key or signed prekey.
    pub async fn take_bundle(&self, user_id: Ulid, device_id: u8) -> Result<Bundle, StoreError> {
        self.write(move |w| take_bundle_op(w, user_id, device_id)).await
    }

    /// [`Store::take_bundle`] for each of `devices` in one transaction (one commit), in the given order; devices
    /// without a bundle (`NotFound`) are left out.
    pub async fn take_bundles(&self, user_id: Ulid, devices: Vec<u8>) -> Result<Vec<Bundle>, StoreError> {
        self.write(move |w| {
            let mut out = Vec::with_capacity(devices.len());
            for d in devices {
                match take_bundle_op(w, user_id, d) {
                    Ok(b) => out.push(b),
                    Err(OpErr::Store(StoreError::NotFound)) => {}
                    Err(e) => return Err(e),
                }
            }
            Ok(out)
        })
        .await
    }

    /// Remaining one-time keys of a device; `{0, 0}` (no error) for an unknown device.
    pub fn pre_key_counts(&self, user_id: Ulid, device_id: u8) -> Result<PreKeyCounts, StoreError> {
        let r = self.rtx()?;
        let st = rget(&r.t(T::DeviceKeys)?, &dev_key(&user_id, device_id), dec_devkeys)?.unwrap_or_default();
        Ok(PreKeyCounts { one_time: st.one_time, pq: st.pq })
    }
}
