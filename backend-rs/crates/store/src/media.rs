//! `MediaStore`: resumable uploads and their chunks (the bytes live in the blob store).

use crate::codec::{Dec, Enc, arr_at, key};
use crate::error::{Corrupt, OpErr, StoreError, fail};
use crate::model::limits::*;
use crate::model::{MediaChunk, MediaObject};
use crate::store::{Store, rget, rscan_prefix};
use crate::tables::T;
use crate::writer::W;
use aether_core::Ulid;
use redb::ReadableTable;

fn check(ok: bool, what: &str) -> Result<(), StoreError> {
    if ok { Ok(()) } else { Err(StoreError::invalid(what)) }
}

/// A media row: the object plus the number of distinct chunks recorded (completion = all indexes present).
fn enc_media(m: &MediaObject, chunks: u32) -> Vec<u8> {
    let mut e = Enc::new(80);
    e.raw(&m.owner_id.0)
        .i64(m.total_size)
        .i32(m.chunk_size)
        .i32(m.chunk_count)
        .i64(m.received)
        .i64(m.completed_at)
        .i64(m.created_at)
        .i64(m.expires_at)
        .u32(chunks);
    e.done()
}

fn dec_media(id: Ulid, b: &[u8]) -> Result<(MediaObject, u32), Corrupt> {
    let mut d = Dec::new(b, "media")?;
    let m = MediaObject {
        id,
        owner_id: d.ulid()?,
        total_size: d.i64()?,
        chunk_size: d.i32()?,
        chunk_count: d.i32()?,
        received: d.i64()?,
        completed_at: d.i64()?,
        created_at: d.i64()?,
        expires_at: d.i64()?,
    };
    Ok((m, d.u32()?))
}

fn chunk_key(media: &Ulid, index: i32) -> [u8; 20] {
    // Indexes are validated non-negative before they reach a key.
    key(&[&media.0, &(index as u32).to_be_bytes()])
}

fn owner_key(owner: &Ulid, media: &Ulid) -> [u8; 32] {
    key(&[&owner.0, &media.0])
}

fn enc_chunk(c: &MediaChunk) -> Vec<u8> {
    let mut e = Enc::new(4 + 32 + c.object_key.len());
    e.i32(c.size).raw(&c.sha256).raw(c.object_key.as_bytes());
    e.done()
}

fn dec_chunk(media_id: Ulid, k: &[u8], b: &[u8]) -> Result<MediaChunk, Corrupt> {
    let index = arr_at::<4>(k, 16).map(u32::from_be_bytes)? as i32;
    let mut d = Dec::new(b, "media chunk")?;
    let size = d.i32()?;
    let sha256 = d.take(HASH_BYTES)?.to_vec();
    let object_key = String::from_utf8(d.rest().to_vec()).map_err(|_| Corrupt("media chunk"))?;
    Ok(MediaChunk { media_id, index, size, sha256, object_key })
}

fn delete_media_rows(w: &mut W<'_>, id: &Ulid, owner: &Ulid) -> Result<(), OpErr> {
    w.del(T::MediaByOwner, &owner_key(owner, id))?;
    w.purge_prefix(T::MediaChunks, &id.0)
}

/// Deletes every media row (and chunk row) owned by `owner`.
pub(crate) fn delete_owner_rows(w: &mut W<'_>, owner: &Ulid) -> Result<(), OpErr> {
    let ids = w.scan_prefix(T::MediaByOwner, &owner.0, |k, _| crate::codec::ulid_at(k, 16).map(Some))?;
    for id in &ids {
        w.del(T::Media, &id.0)?;
        delete_media_rows(w, id, owner)?;
    }
    Ok(())
}

/// Declared bytes of `owner`'s unexpired uploads (expired ones wait for the sweep but no longer count).
fn held_bytes(w: &mut W<'_>, owner: &Ulid) -> Result<u64, OpErr> {
    let ids = w.scan_prefix(T::MediaByOwner, &owner.0, |k, _| crate::codec::ulid_at(k, 16).map(Some))?;
    let now = w.now;
    let mut held = 0u64;
    for id in ids {
        let live = w.get_with(T::Media, &id.0, |v| dec_media(id, v).map(|(m, _)| (m.expires_at > now).then_some(m)))?;
        if let Some(Some(m)) = live {
            held = held.saturating_add(m.total_size.max(0) as u64);
        }
    }
    Ok(held)
}

fn put_chunk_op(w: &mut W<'_>, c: MediaChunk, now: i64) -> Result<MediaObject, OpErr> {
    let id = c.media_id;
    let Some((mut m, mut chunks)) = w.get_with(T::Media, &id.0, |v| dec_media(id, v))? else {
        return fail(StoreError::NotFound);
    };
    if c.index < 0 || c.index >= m.chunk_count {
        return fail(StoreError::invalid("chunk index out of range"));
    }
    check((1..=MEDIA_CHUNK_SIZE).contains(&c.size), "chunk size must be 1..=65536")?;
    check(c.sha256.len() == HASH_BYTES, "chunk sha256 must be 32 bytes")?;
    check(c.object_key.len() <= MAX_OBJECT_KEY, "object key too long")?;
    let ck = chunk_key(&id, c.index);
    if let Some(same) = w.get_with(T::MediaChunks, &ck, |v| {
        let mut d = Dec::new(v, "media chunk")?;
        d.i32()?;
        Ok(d.take(HASH_BYTES)? == c.sha256.as_slice())
    })? {
        // Idempotent replay of the same digest; a different digest for a recorded index is a conflict.
        return if same { Ok(m) } else { fail(StoreError::Conflict) };
    }
    w.put(T::MediaChunks, &ck, &enc_chunk(&c))?;
    m.received += i64::from(c.size);
    chunks += 1;
    if m.completed_at == 0 && i64::from(chunks) == i64::from(m.chunk_count) {
        m.completed_at = now;
    }
    w.put(T::Media, &id.0, &enc_media(&m, chunks))?;
    Ok(m)
}

impl Store {
    /// Records a new upload (`received = 0`, incomplete). `InvalidInput` unless `total_size > 0`,
    /// `chunk_size == 65536` and `chunk_count > 0`, or when the owner does not exist; `Conflict` for a duplicate id;
    /// `QuotaExceeded` when the owner's unexpired uploads plus this one would pass the media quota.
    pub async fn create_media(&self, m: MediaObject) -> Result<(), StoreError> {
        self.room()?;
        let quota = self.inner.media_quota;
        self.write(move |w| {
            check(m.total_size > 0, "total_size must be positive")?;
            check(m.chunk_size == MEDIA_CHUNK_SIZE, "chunk_size must be 65536")?;
            check(m.chunk_count > 0, "chunk_count must be positive")?;
            if w.has(T::Media, &m.id.0)? {
                return fail(StoreError::Conflict);
            }
            if !w.has(T::Users, &m.owner_id.0)? {
                return fail(StoreError::invalid("media owner does not exist"));
            }
            if quota > 0 && held_bytes(w, &m.owner_id)?.saturating_add(m.total_size.max(0) as u64) > quota {
                return fail(StoreError::QuotaExceeded);
            }
            let m = MediaObject { received: 0, completed_at: 0, ..m };
            w.put(T::Media, &m.id.0, &enc_media(&m, 0))?;
            w.put(T::MediaByOwner, &owner_key(&m.owner_id, &m.id), &[])?;
            Ok(())
        })
        .await
    }

    /// The upload, expired or not (the caller checks `now > expires_at`). `NotFound` when absent.
    pub fn get_media(&self, id: Ulid) -> Result<MediaObject, StoreError> {
        let r = self.rtx()?;
        rget(&r.t(T::Media)?, &id.0, |v| dec_media(id, v).map(|x| x.0))?.ok_or(StoreError::NotFound)
    }

    /// Records a chunk (serialised per object) and returns the updated object: `received` grows by the chunk size
    /// and `completed_at` becomes `now` when the last missing index arrives. Replaying a recorded index with the
    /// same digest returns the object unchanged; another digest is `Conflict`. `NotFound` for an unknown object;
    /// `InvalidInput` for an index outside `0..chunk_count`, a size outside 1..=65536 or a digest that is not 32
    /// bytes.
    pub async fn put_chunk(&self, c: MediaChunk, now: i64) -> Result<MediaObject, StoreError> {
        self.room()?;
        self.write(move |w| put_chunk_op(w, c, now)).await
    }

    /// The recorded chunks by ascending index (possibly none). `NotFound` for an unknown object.
    pub fn chunks(&self, id: Ulid) -> Result<Vec<MediaChunk>, StoreError> {
        let r = self.rtx()?;
        if rget(&r.t(T::Media)?, &id.0, |_| Ok(()))?.is_none() {
            return Err(StoreError::NotFound);
        }
        rscan_prefix(&r.t(T::MediaChunks)?, &id.0, |k, v| dec_chunk(id, k, v).map(Some))
    }

    /// Deletes the upload and its chunk rows (blob bytes are not touched). `NotFound` when absent.
    pub async fn delete_media(&self, id: Ulid) -> Result<(), StoreError> {
        self.write(move |w| {
            let Some((m, _)) = w.take_with(T::Media, &id.0, |v| dec_media(id, v))? else {
                return fail(StoreError::NotFound);
            };
            delete_media_rows(w, &id, &m.owner_id)
        })
        .await
    }

    /// Up to `limit` uploads whose `expires_at` is before `now`, oldest first. Media ids begin with their creation
    /// time (big-endian ms) and an upload expires a fixed time after it is created, so only ids created before
    /// `created_before` are read: the scan never walks the live part of the table.
    pub fn expired_media(&self, now: i64, created_before: i64, limit: usize) -> Result<Vec<Ulid>, StoreError> {
        let r = self.rtx()?;
        let hi = (created_before.max(0) as u64).to_be_bytes();
        crate::store::rscan(&r.t(T::Media)?, &[], Some(&hi[2..]), limit, |k, v| {
            let id = crate::codec::ulid_at(k, 0)?;
            let (m, _) = dec_media(id, v)?;
            Ok((m.expires_at < now).then_some(id))
        })
    }

    /// The ids of every upload of `owner`, ascending.
    pub fn media_owned_by(&self, owner: Ulid) -> Result<Vec<Ulid>, StoreError> {
        let r = self.rtx()?;
        rscan_prefix(&r.t(T::MediaByOwner)?, &owner.0, |k, _| crate::codec::ulid_at(k, 16).map(Some))
    }

    /// Calls `present(object_key, size)` for every chunk of every unexpired upload; returns the chunks looked at and
    /// how many were not present.
    pub fn check_media(&self, present: impl Fn(&str, u64) -> bool) -> Result<(u64, u64), StoreError> {
        let now = self.clock().now_ms();
        let r = self.rtx()?;
        let chunks = r.t(T::MediaChunks)?;
        let (mut seen, mut missing) = (0, 0);
        for row in r.t(T::Media)?.iter()? {
            let (k, v) = row?;
            let id = crate::codec::ulid_at(k.value(), 0)?;
            if dec_media(id, v.value())?.0.expires_at <= now {
                continue;
            }
            for c in rscan_prefix(&chunks, &id.0, |k, v| dec_chunk(id, k, v).map(Some))? {
                seen += 1;
                missing += u64::from(!present(&c.object_key, c.size as u64));
            }
        }
        Ok((seen, missing))
    }
}
