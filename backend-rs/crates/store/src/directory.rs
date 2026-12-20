//! `DirectoryStore`: @usernames and the contact-discovery index.

use crate::codec::{Dec, Enc, arr_at, key, ulid_at};
use crate::error::{Corrupt, OpErr, StoreError, fail};
use crate::model::DiscoveryEntry;
use crate::model::limits::{DISCOVERY_TAG_BYTES, MAX_DISCOVERY_BUCKET};
use crate::store::{Store, rget, rscan_prefix};
use crate::tables::T;
use crate::writer::W;
use aether_core::Ulid;

/// PG `CHECK (username ~ '^[a-z][a-z0-9_]{2,31}$')`.
pub fn valid_username(name: &str) -> bool {
    let b = name.as_bytes();
    (3..=32).contains(&b.len())
        && b[0].is_ascii_lowercase()
        && b[1..].iter().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || *c == b'_')
}

fn enc_username(claimed_at: i64, name: &str) -> Vec<u8> {
    Enc::new(8 + name.len()).i64(claimed_at).raw(name.as_bytes()).done()
}

fn dec_username(b: &[u8]) -> Result<String, Corrupt> {
    let mut d = Dec::new(b, "username")?;
    d.i64()?;
    String::from_utf8(d.rest().to_vec()).map_err(|_| Corrupt("username"))
}

fn enc_discovery(bucket: u16, tag: &[u8]) -> Vec<u8> {
    Enc::new(2 + 32).u16(bucket).raw(tag).done()
}

fn dec_discovery(b: &[u8]) -> Result<(u16, [u8; 32]), Corrupt> {
    let mut d = Dec::new(b, "discovery")?;
    Ok((d.u16()?, d.arr()?))
}

fn bucket_key(bucket: u16, user: &Ulid) -> [u8; 18] {
    key(&[&bucket.to_be_bytes(), &user.0])
}

/// Removes `user`'s discovery entry (and its index entries); returns its tag.
fn remove_discovery(w: &mut W<'_>, user: &Ulid) -> Result<Option<[u8; 32]>, OpErr> {
    let Some((bucket, tag)) = w.take_with(T::Discovery, &user.0, dec_discovery)? else {
        return Ok(None);
    };
    w.del(T::DiscoveryByBucket, &bucket_key(bucket, user))?;
    if w.get_with(T::DiscoveryByTag, &tag, |v| ulid_at(v, 0))? == Some(*user) {
        w.del(T::DiscoveryByTag, &tag)?;
    }
    Ok(Some(tag))
}

/// Deletes the username and the discovery entry of a deleted account.
pub(crate) fn delete_user_rows(w: &mut W<'_>, user: &Ulid) -> Result<(), OpErr> {
    if let Some(name) = w.take_with(T::Usernames, &user.0, dec_username)? {
        w.del(T::UsernamesByName, name.as_bytes())?;
    }
    remove_discovery(w, user)?;
    Ok(())
}

fn set_username_op(w: &mut W<'_>, user: Ulid, name: &str) -> Result<(), OpErr> {
    if !w.has(T::Users, &user.0)? {
        return fail(StoreError::NotFound);
    }
    let old = w.get_with(T::Usernames, &user.0, dec_username)?;
    if name.is_empty() {
        if let Some(old) = old {
            w.del(T::Usernames, &user.0)?;
            w.del(T::UsernamesByName, old.as_bytes())?;
        }
        return Ok(());
    }
    if !valid_username(name) {
        return fail(StoreError::invalid("username must match ^[a-z][a-z0-9_]{2,31}$"));
    }
    if let Some(holder) = w.get_with(T::UsernamesByName, name.as_bytes(), |v| ulid_at(v, 0))?
        && holder != user
    {
        return fail(StoreError::Conflict);
    }
    if let Some(old) = old.filter(|o| o != name) {
        w.del(T::UsernamesByName, old.as_bytes())?;
    }
    let rec = enc_username(w.now, name);
    w.put(T::Usernames, &user.0, &rec)?;
    w.put(T::UsernamesByName, name.as_bytes(), &user.0)
}

fn set_discovery_op(w: &mut W<'_>, user: Ulid, bucket: i32, tag: &[u8]) -> Result<(), OpErr> {
    if !w.has(T::Users, &user.0)? {
        return fail(StoreError::NotFound);
    }
    let Some(bucket) = u16::try_from(bucket).ok().filter(|b| i32::from(*b) <= MAX_DISCOVERY_BUCKET) else {
        return fail(StoreError::invalid("bucket must be 0..=65535"));
    };
    let Ok(tag) = <[u8; 32]>::try_from(tag) else {
        return fail(StoreError::invalid("discovery tag must be 32 bytes"));
    };
    debug_assert_eq!(tag.len(), DISCOVERY_TAG_BYTES);
    // The number moved: another account's entry with the same tag goes.
    if let Some(holder) = w.get_with(T::DiscoveryByTag, &tag, |v| ulid_at(v, 0))?
        && holder != user
    {
        remove_discovery(w, &holder)?;
    }
    remove_discovery(w, &user)?;
    w.put(T::Discovery, &user.0, &enc_discovery(bucket, &tag))?;
    w.put(T::DiscoveryByTag, &tag, &user.0)?;
    w.put(T::DiscoveryByBucket, &bucket_key(bucket, &user), &tag)
}

impl Store {
    /// Claims `username` (already normalised) for the account, replacing (and releasing) its previous one; `""`
    /// releases it. `NotFound` for an unknown user; `Conflict` when another account holds the name;
    /// `InvalidInput` unless it matches `^[a-z][a-z0-9_]{2,31}$`.
    pub async fn set_username(&self, user_id: Ulid, username: &str) -> Result<(), StoreError> {
        let name = username.to_owned();
        self.write(move |w| set_username_op(w, user_id, &name)).await
    }

    /// The account's username, `""` when it has none. `NotFound` for an unknown user.
    pub fn username(&self, user_id: Ulid) -> Result<String, StoreError> {
        let r = self.rtx()?;
        if rget(&r.t(T::Users)?, &user_id.0, |_| Ok(()))?.is_none() {
            return Err(StoreError::NotFound);
        }
        Ok(rget(&r.t(T::Usernames)?, &user_id.0, dec_username)?.unwrap_or_default())
    }

    /// The account holding a (normalised) username.
    pub fn user_by_username(&self, username: &str) -> Result<Ulid, StoreError> {
        let r = self.rtx()?;
        rget(&r.t(T::UsernamesByName)?, username.as_bytes(), |v| ulid_at(v, 0))?.ok_or(StoreError::NotFound)
    }

    /// Records the account's discovery bucket and tag, replacing its previous entry and any other account's entry
    /// with the same tag. `NotFound` for an unknown user; `InvalidInput` for a bucket outside 0..=65535 or a tag
    /// that is not 32 bytes.
    pub async fn set_discovery(&self, user_id: Ulid, bucket: i32, tag: &[u8]) -> Result<(), StoreError> {
        self.room()?;
        let tag = tag.to_vec();
        self.write(move |w| set_discovery_op(w, user_id, bucket, &tag)).await
    }

    /// Every entry in the given buckets, ordered by user id. Empty input → empty.
    pub fn discovery_entries(&self, buckets: &[i32]) -> Result<Vec<DiscoveryEntry>, StoreError> {
        let mut bs: Vec<u16> = buckets.iter().filter_map(|b| u16::try_from(*b).ok()).collect();
        if bs.is_empty() {
            return Ok(Vec::new());
        }
        bs.sort_unstable();
        bs.dedup();
        let r = self.rtx()?;
        let t = r.t(T::DiscoveryByBucket)?;
        let mut out = Vec::new();
        for b in bs {
            out.extend(rscan_prefix(&t, &b.to_be_bytes(), |k, v| {
                Ok(Some(DiscoveryEntry {
                    user_id: ulid_at(k, 2)?,
                    bucket: i32::from(b),
                    tag: arr_at::<32>(v, 0)?.to_vec(),
                }))
            })?);
        }
        out.sort_unstable_by_key(|e| e.user_id);
        Ok(out)
    }
}
