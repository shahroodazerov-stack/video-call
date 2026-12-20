//! `MailboxStore`: the offline queue.
//!
//! Rows are keyed `(user, device, seq)` so a device's pending envelopes are one ordered range scan. `seq` comes
//! from one store-wide counter that the writer advances inside the batch transaction: seqs are assigned in commit
//! order and become visible atomically with their rows, so a reader that has seen seq N never later observes a
//! new row with a smaller seq for the same device.

use crate::codec::{Dec, Enc, arr_at, dev_key, key, ts};
use crate::error::{Corrupt, OpErr, StoreError};
use crate::model::limits::MAX_ENVELOPE_PAYLOAD;
use crate::model::{Envelope, MAILBOX_RETENTION_MS};
use crate::store::{Store, rscan};
use crate::tables::T;
use crate::writer::{W, successor};
use aether_core::Ulid;
use bytes::Bytes;

pub(crate) fn row_key(dk: &[u8; 17], seq: u64) -> [u8; 25] {
    key(&[dk, &seq.to_be_bytes()])
}

fn message_key(dk: &[u8; 17], message: &Ulid) -> [u8; 33] {
    key(&[dk, &message.0])
}

pub(crate) fn expiry_key(expires_at: i64, row: &[u8; 25]) -> [u8; 33] {
    key(&[&ts(expires_at), row])
}

fn enc_row(message: &Ulid, server_ts: i64, deliver_at: i64, expires_at: i64, payload: &[u8]) -> Vec<u8> {
    let mut e = Enc::new(16 + 24 + payload.len());
    e.raw(&message.0).i64(server_ts).i64(deliver_at).i64(expires_at).raw(payload);
    e.done()
}

struct Row<'a> {
    message: Ulid,
    server_ts: i64,
    deliver_at: i64,
    expires_at: i64,
    payload: &'a [u8],
}

fn dec_row(b: &[u8]) -> Result<Row<'_>, Corrupt> {
    let mut d = Dec::new(b, "mailbox")?;
    Ok(Row { message: d.ulid()?, server_ts: d.i64()?, deliver_at: d.i64()?, expires_at: d.i64()?, payload: d.rest() })
}

/// Deletes every mailbox row of a device (`dk` = user ‖ device) with its index entries.
pub(crate) fn purge_device(w: &mut W<'_>, dk: &[u8; 17]) -> Result<(), OpErr> {
    let rows = w.scan_prefix(T::Mailbox, dk, |k, v| Ok(Some((arr_at::<25>(k, 0)?, dec_row(v)?.expires_at))))?;
    if rows.is_empty() {
        return Ok(());
    }
    for (rk, exp) in &rows {
        w.del(T::MailboxExpiry, &expiry_key(*exp, rk))?;
    }
    w.purge_prefix(T::Mailbox, dk)?;
    w.purge_prefix(T::MailboxByMessage, dk)
}

/// Removes one mailbox row by key with its index entries; returns whether it existed.
pub(crate) fn delete_row(w: &mut W<'_>, rk: &[u8; 25]) -> Result<bool, OpErr> {
    let Some((msg, exp)) = w.take_with(T::Mailbox, rk, |v| dec_row(v).map(|r| (r.message, r.expires_at)))? else {
        return Ok(false);
    };
    let dk: [u8; 17] = arr_at(rk, 0)?;
    w.del(T::MailboxByMessage, &message_key(&dk, &msg))?;
    w.del(T::MailboxExpiry, &expiry_key(exp, rk))?;
    Ok(true)
}

fn enqueue_op(w: &mut W<'_>, envs: &[Envelope]) -> Result<(), OpErr> {
    let retention_end = w.now.saturating_add(MAILBOX_RETENTION_MS);
    let mut last_dev: Option<[u8; 17]> = None;
    for e in envs {
        let dk = dev_key(&e.user_id, e.device_id);
        // Devices removed meanwhile are skipped instead of failing the whole fan-out.
        if last_dev != Some(dk) {
            if !w.has(T::Devices, &dk)? {
                continue;
            }
            last_dev = Some(dk);
        }
        let mk = message_key(&dk, &e.message_id);
        if w.has(T::MailboxByMessage, &mk)? {
            continue;
        }
        let seq = w.next_seq();
        let server_ts = if e.server_ts == 0 { w.now } else { e.server_ts };
        let expires_at = if e.expires_at == 0 { retention_end } else { e.expires_at };
        let rk = row_key(&dk, seq);
        w.put(T::Mailbox, &rk, &enc_row(&e.message_id, server_ts, e.deliver_at, expires_at, &e.payload))?;
        w.put(T::MailboxByMessage, &mk, &seq.to_be_bytes())?;
        w.put(T::MailboxExpiry, &expiry_key(expires_at, &rk), &[])?;
    }
    Ok(())
}

fn ack_op(w: &mut W<'_>, user: Ulid, dev: u8, ids: &[Ulid]) -> Result<usize, OpErr> {
    let dk = dev_key(&user, dev);
    let mut n = 0;
    for id in ids {
        let mk = message_key(&dk, id);
        let Some(seq) = w.get_with(T::MailboxByMessage, &mk, |v| arr_at::<8>(v, 0).map(u64::from_be_bytes))? else {
            continue;
        };
        if delete_row(w, &row_key(&dk, seq))? {
            n += 1;
        }
    }
    Ok(n)
}

impl Store {
    /// Queues envelopes, all or nothing. An envelope for a device that does not exist is skipped; one whose
    /// `(user, device, message_id)` is already queued is ignored (the original row, payload and seq are kept).
    /// `server_ts == 0` means now; `expires_at == 0` means now + 30 days. Seqs increase in slice order.
    /// `InvalidInput` for a payload over 1 MiB.
    pub async fn enqueue(&self, envs: Vec<Envelope>) -> Result<(), StoreError> {
        if envs.is_empty() {
            return Ok(());
        }
        if envs.iter().any(|e| e.payload.len() > MAX_ENVELOPE_PAYLOAD) {
            return Err(StoreError::invalid("envelope payload too large"));
        }
        self.write(move |w| enqueue_op(w, &envs)).await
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
