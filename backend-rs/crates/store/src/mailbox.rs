//! `MailboxStore`: the offline queue.
//!
//! Rows are keyed `(user, device, seq)` so a device's pending envelopes are one ordered range scan. `seq` comes
//! from one store-wide counter that the writer advances inside the batch transaction: seqs are assigned in commit
//! order and become visible atomically with their rows, so a reader that has seen seq N never later observes a
//! new row with a smaller seq for the same device.

use crate::codec::{Dec, Enc, arr_at, dev_key, key};
use crate::error::{Corrupt, OpErr, StoreError};
use crate::model::limits::MAX_ENVELOPE_PAYLOAD;
use crate::model::{Envelope, MAILBOX_RETENTION_MS};
use crate::store::{Store, rscan};
use crate::tables::{T, def};
use crate::writer::{W, successor};
use aether_core::Ulid;
use bytes::Bytes;
use redb::ReadableTable;

pub(crate) fn row_key(dk: &[u8; 17], seq: u64) -> [u8; 25] {
    key(&[dk, &seq.to_be_bytes()])
}

fn message_key(dk: &[u8; 17], message: &Ulid) -> [u8; 33] {
    key(&[dk, &message.0])
}

fn enc_row(message: &Ulid, server_ts: i64, deliver_at: i64, expires_at: i64, payload: &[u8]) -> Vec<u8> {
    let mut e = Enc::new(16 + 24 + payload.len());
    e.raw(&message.0).i64(server_ts).i64(deliver_at).i64(expires_at).raw(payload);
    e.done()
}

pub(crate) struct Row<'a> {
    message: Ulid,
    server_ts: i64,
    deliver_at: i64,
    pub(crate) expires_at: i64,
    payload: &'a [u8],
}

pub(crate) fn dec_row(b: &[u8]) -> Result<Row<'_>, Corrupt> {
    let mut d = Dec::new(b, "mailbox")?;
    Ok(Row { message: d.ulid()?, server_ts: d.i64()?, deliver_at: d.i64()?, expires_at: d.i64()?, payload: d.rest() })
}

/// Per-device mailbox bounds.
#[derive(Debug, Clone, Copy)]
pub(crate) struct Quota {
    pub(crate) envelopes: u32,
    pub(crate) bytes: u64,
}

/// A device's queued envelopes and payload bytes (`mailbox_usage`).
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub(crate) struct Usage {
    pub(crate) envelopes: u32,
    pub(crate) bytes: u64,
}

impl Usage {
    fn dec(v: &[u8]) -> Result<Usage, Corrupt> {
        let c = || Corrupt("mailbox_usage");
        let envelopes = arr_at::<4>(v, 0).map_err(|_| c())?;
        let bytes = arr_at::<8>(v, 4).map_err(|_| c())?;
        if v.len() != 12 {
            return Err(c());
        }
        Ok(Usage { envelopes: u32::from_be_bytes(envelopes), bytes: u64::from_be_bytes(bytes) })
    }

    fn enc(self) -> [u8; 12] {
        let mut b = [0; 12];
        b[..4].copy_from_slice(&self.envelopes.to_be_bytes());
        b[4..].copy_from_slice(&self.bytes.to_be_bytes());
        b
    }

    fn admits(self, q: Quota, len: usize) -> bool {
        self.envelopes < q.envelopes && self.bytes.saturating_add(len as u64) <= q.bytes
    }
}

fn usage_of(w: &mut W<'_>, dk: &[u8; 17]) -> Result<Usage, OpErr> {
    Ok(w.get_with(T::MailboxUsage, dk, Usage::dec)?.unwrap_or_default())
}

fn set_usage(w: &mut W<'_>, dk: &[u8; 17], u: Usage) -> Result<(), OpErr> {
    if u == Usage::default() {
        w.del(T::MailboxUsage, dk)?;
        Ok(())
    } else {
        w.put(T::MailboxUsage, dk, &u.enc())
    }
}

/// Subtracts `removed` (envelopes, bytes) from the device's usage.
fn release(w: &mut W<'_>, dk: &[u8; 17], removed: Usage) -> Result<(), OpErr> {
    if removed == Usage::default() {
        return Ok(());
    }
    let u = usage_of(w, dk)?;
    let left = Usage {
        envelopes: u.envelopes.saturating_sub(removed.envelopes),
        bytes: u.bytes.saturating_sub(removed.bytes),
    };
    // An emptied mailbox drops its usage row even if the counters drifted.
    set_usage(w, dk, left)
}

/// Rebuilds `mailbox_usage` from the mailbox (the schema 1 → 2 upgrade). Returns the devices with envelopes.
pub(crate) fn rebuild_usage(txn: &redb::WriteTransaction) -> Result<usize, StoreError> {
    let mailbox = txn.open_table(def(T::Mailbox))?;
    let mut usage = txn.open_table(def(T::MailboxUsage))?;
    let mut cur: Option<([u8; 17], Usage)> = None;
    let mut devices = 0;
    let mut flush = |usage: &mut redb::Table<'_, &'static [u8], &'static [u8]>, c: Option<([u8; 17], Usage)>| {
        if let Some((dk, u)) = c {
            devices += 1;
            usage.insert(&dk[..], &u.enc()[..]).map(|_| ())
        } else {
            Ok(())
        }
    };
    for entry in mailbox.iter()? {
        let (k, v) = entry?;
        let dk: [u8; 17] = arr_at(k.value(), 0)?;
        let len = dec_row(v.value())?.payload.len() as u64;
        match &mut cur {
            Some((d, u)) if *d == dk => {
                u.envelopes = u.envelopes.saturating_add(1);
                u.bytes = u.bytes.saturating_add(len);
            }
            _ => {
                flush(&mut usage, cur.take())?;
                cur = Some((dk, Usage { envelopes: 1, bytes: len }));
            }
        }
    }
    flush(&mut usage, cur.take())?;
    Ok(devices)
}

/// Deletes every mailbox row of a device (`dk` = user ‖ device) with its index entries.
pub(crate) fn purge_device(w: &mut W<'_>, dk: &[u8; 17]) -> Result<(), OpErr> {
    w.purge_prefix(T::Mailbox, dk)?;
    w.purge_prefix(T::MailboxByMessage, dk)?;
    w.del(T::MailboxUsage, dk)?;
    Ok(())
}

/// Removes one mailbox row by key with its index entry; returns its payload size if it existed. The caller
/// [`release`]s the usage (batched per device).
fn delete_row(w: &mut W<'_>, rk: &[u8; 25]) -> Result<Option<u64>, OpErr> {
    let Some((msg, len)) = w.take_with(T::Mailbox, rk, |v| dec_row(v).map(|r| (r.message, r.payload.len() as u64)))?
    else {
        return Ok(None);
    };
    let dk: [u8; 17] = arr_at(rk, 0)?;
    w.del(T::MailboxByMessage, &message_key(&dk, &msg))?;
    Ok(Some(len))
}

/// Deletes the rows `rks` (in key order) and releases their usage; returns how many existed.
pub(crate) fn delete_rows(w: &mut W<'_>, rks: &[[u8; 25]]) -> Result<usize, OpErr> {
    let mut n = 0;
    let mut cur: Option<([u8; 17], Usage)> = None;
    for rk in rks {
        let Some(len) = delete_row(w, rk)? else { continue };
        n += 1;
        let dk: [u8; 17] = arr_at(rk, 0)?;
        match &mut cur {
            Some((d, u)) if *d == dk => {
                u.envelopes += 1;
                u.bytes += len;
            }
            _ => {
                if let Some((d, u)) = cur.take() {
                    release(w, &d, u)?;
                }
                cur = Some((dk, Usage { envelopes: 1, bytes: len }));
            }
        }
    }
    if let Some((d, u)) = cur {
        release(w, &d, u)?;
    }
    Ok(n)
}

/// Queues `envs`; returns how many were refused because their device's mailbox is full.
/// Stores `envs` in one transaction; `on_full(i)` is called for each envelope refused by the mailbox quota.
fn enqueue_op(w: &mut W<'_>, envs: &[Envelope], quota: Quota, mut on_full: impl FnMut(usize)) -> Result<usize, OpErr> {
    let retention_end = w.now.saturating_add(MAILBOX_RETENTION_MS);
    // The current device and its usage, written back when the device changes.
    let mut cur: Option<([u8; 17], Usage, bool)> = None;
    let mut full = 0;
    for (i, e) in envs.iter().enumerate() {
        let dk = dev_key(&e.user_id, e.device_id);
        if cur.as_ref().is_none_or(|c| c.0 != dk) {
            if let Some((d, u, true)) = cur.take() {
                set_usage(w, &d, u)?;
            }
            // Devices removed meanwhile are skipped instead of failing the whole fan-out.
            if !w.has(T::Devices, &dk)? {
                continue;
            }
            cur = Some((dk, usage_of(w, &dk)?, false));
        }
        let Some((_, usage, dirty)) = cur.as_mut() else { continue };
        let mk = message_key(&dk, &e.message_id);
        if w.has(T::MailboxByMessage, &mk)? {
            continue;
        }
        if !usage.admits(quota, e.payload.len()) {
            full += 1;
            on_full(i);
            continue;
        }
        usage.envelopes += 1;
        usage.bytes += e.payload.len() as u64;
        *dirty = true;
        let seq = w.next_seq();
        let server_ts = if e.server_ts == 0 { w.now } else { e.server_ts };
        let expires_at = if e.expires_at == 0 { retention_end } else { e.expires_at };
        let rk = row_key(&dk, seq);
        w.put(T::Mailbox, &rk, &enc_row(&e.message_id, server_ts, e.deliver_at, expires_at, &e.payload))?;
        w.put(T::MailboxByMessage, &mk, &seq.to_be_bytes())?;
    }
    if let Some((d, u, true)) = cur {
        set_usage(w, &d, u)?;
    }
    Ok(full)
}

fn ack_op(w: &mut W<'_>, user: Ulid, dev: u8, ids: &[Ulid]) -> Result<usize, OpErr> {
    let dk = dev_key(&user, dev);
    let mut rks = Vec::with_capacity(ids.len());
    for id in ids {
        let mk = message_key(&dk, id);
        if let Some(seq) = w.get_with(T::MailboxByMessage, &mk, |v| arr_at::<8>(v, 0).map(u64::from_be_bytes))? {
            rks.push(row_key(&dk, seq));
        }
    }
    // Duplicate ids resolve to the same row: delete it once.
    rks.sort_unstable();
    rks.dedup();
    delete_rows(w, &rks)
}

impl Store {
    /// Queues envelopes, all or nothing. An envelope for a device that does not exist is skipped; one whose
    /// `(user, device, message_id)` is already queued is ignored (the original row, payload and seq are kept); one
    /// that would take its device past the mailbox quota ([`crate::StoreOptions::mailbox_max_envelopes`],
    /// [`crate::StoreOptions::mailbox_max_bytes`]) is refused. Returns how many were refused for the quota.
    /// `server_ts == 0` means now; `expires_at == 0` means now + 30 days. Seqs increase in slice order.
    /// `InvalidInput` for a payload over 1 MiB.
    pub async fn enqueue(&self, envs: Vec<Envelope>) -> Result<usize, StoreError> {
        self.room()?;
        if envs.is_empty() {
            return Ok(0);
        }
        if envs.iter().any(|e| e.payload.len() > MAX_ENVELOPE_PAYLOAD) {
            return Err(StoreError::invalid("envelope payload too large"));
        }
        let quota = self.inner.quota;
        let full = self.write(move |w| enqueue_op(w, &envs, quota, |_| ())).await?;
        if full > 0 {
            self.inner.mailbox_full.fetch_add(full as u64, std::sync::atomic::Ordering::Relaxed);
        }
        Ok(full)
    }

    /// [`Store::enqueue`] that names the refused envelopes: the ascending indices into `envs` that a full mailbox
    /// turned away. One transaction (one group commit) for the whole list, however many accounts it spans.
    pub async fn enqueue_each(&self, envs: Vec<Envelope>) -> Result<Vec<usize>, StoreError> {
        self.room()?;
        if envs.is_empty() {
            return Ok(Vec::new());
        }
        if envs.iter().any(|e| e.payload.len() > MAX_ENVELOPE_PAYLOAD) {
            return Err(StoreError::invalid("envelope payload too large"));
        }
        let quota = self.inner.quota;
        let refused = self
            .write(move |w| {
                let mut refused = Vec::new();
                enqueue_op(w, &envs, quota, |i| refused.push(i))?;
                Ok(refused)
            })
            .await?;
        if !refused.is_empty() {
            self.inner.mailbox_full.fetch_add(refused.len() as u64, std::sync::atomic::Ordering::Relaxed);
        }
        Ok(refused)
    }

    /// Up to `limit` envelopes of one device with `seq > after_seq`, deliverable (`deliver_at` unset or
    /// `<= now`) and unexpired (`expires_at > now`), in seq order. Envelopes not yet deliverable are skipped
    /// without blocking later ones. `expires_at` is not returned (0).
    pub fn pending(
        &self,
        user_id: Ulid,
        device_id: u8,
        after_seq: i64,
        now: i64,
        limit: usize,
    ) -> Result<Vec<Envelope>, StoreError> {
        if limit == 0 {
            return Ok(Vec::new());
        }
        let Some(start) = u64::try_from(after_seq.max(0)).ok().and_then(|s| s.checked_add(1)) else {
            return Ok(Vec::new());
        };
        let dk = dev_key(&user_id, device_id);
        let hi = successor(&dk);
        let r = self.rtx()?;
        rscan(&r.t(T::Mailbox)?, &row_key(&dk, start), hi.as_deref(), limit, |k, v| {
            let row = dec_row(v)?;
            if (row.deliver_at != 0 && row.deliver_at > now) || row.expires_at <= now {
                return Ok(None);
            }
            let seq = arr_at::<8>(k, 17).map(u64::from_be_bytes)?;
            Ok(Some(Envelope {
                user_id,
                device_id,
                message_id: row.message,
                seq: i64::try_from(seq).unwrap_or(i64::MAX),
                payload: Bytes::copy_from_slice(row.payload),
                server_ts: row.server_ts,
                deliver_at: row.deliver_at,
                expires_at: 0,
            }))
        })
    }

    /// Deletes the device's envelopes with these message ids and returns how many existed (unknown ids are
    /// ignored, duplicates counted once; another device's envelopes are never touched).
    pub async fn ack(&self, user_id: Ulid, device_id: u8, message_ids: &[Ulid]) -> Result<usize, StoreError> {
        if message_ids.is_empty() {
            return Ok(0);
        }
        let ids = message_ids.to_vec();
        self.write(move |w| ack_op(w, user_id, device_id, &ids)).await
    }
}
