//! Call links: a random token that opens one group-call room for 90 days.

use crate::codec::{Dec, Enc, arr_at, key, ts};
use crate::error::{Corrupt, OpErr, StoreError, fail};
use crate::store::{Store, rget, rscan_prefix};
use crate::tables::T;
use crate::writer::W;
use aether_core::Ulid;

/// Lifetime of a link.
pub const CALL_LINK_TTL_MS: i64 = 90 * 24 * 3600 * 1000;
/// Live links one account may hold.
pub const MAX_CALL_LINKS: usize = 100;

/// A call link.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CallLink {
    pub token: [u8; 16],
    pub creator: Ulid,
    /// The LiveKit room behind the link.
    pub room: Ulid,
    pub video: bool,
    pub created_at: i64,
    pub expires_at: i64,
}

fn enc_link(l: &CallLink) -> Vec<u8> {
    Enc::new(49).raw(&l.creator.0).raw(&l.room.0).u8(l.video.into()).i64(l.created_at).i64(l.expires_at).done()
}

fn dec_link(token: [u8; 16], b: &[u8]) -> Result<CallLink, Corrupt> {
    let mut d = Dec::new(b, "call link")?;
    Ok(CallLink {
        token,
        creator: d.ulid()?,
        room: d.ulid()?,
        video: d.u8()? != 0,
        created_at: d.i64()?,
        expires_at: d.i64()?,
    })
}

fn user_key(l: &CallLink) -> [u8; 40] {
    key(&[&l.creator.0, &ts(l.created_at), &l.token])
}

fn remove(w: &mut W<'_>, l: &CallLink) -> Result<(), OpErr> {
    w.del(T::CallLinks, &l.token)?;
    w.del(T::CallLinksByUser, &user_key(l))?;
    Ok(())
}

/// Deletes the links of a deleted account.
pub(crate) fn delete_user_rows(w: &mut W<'_>, user: &Ulid) -> Result<(), OpErr> {
    for token in w.scan_prefix(T::CallLinksByUser, &user.0, |k, _| arr_at::<16>(k, 24).map(Some))? {
        w.del(T::CallLinks, &token)?;
    }
    w.purge_prefix(T::CallLinksByUser, &user.0)
}

impl Store {
    /// Creates a link, dropping the creator's expired ones. `QuotaExceeded` past [`MAX_CALL_LINKS`] live links.
    pub async fn create_call_link(&self, creator: Ulid, token: [u8; 16], video: bool) -> Result<CallLink, StoreError> {
        self.room()?;
        self.write(move |w| {
            let mut live = 0;
            for t in w.scan_prefix(T::CallLinksByUser, &creator.0, |k, _| arr_at::<16>(k, 24).map(Some))? {
                match w.get_with(T::CallLinks, &t, |v| dec_link(t, v))? {
                    Some(l) if l.expires_at <= w.now => remove(w, &l)?,
                    _ => live += 1,
                }
            }
            if live >= MAX_CALL_LINKS {
                return fail(StoreError::QuotaExceeded);
            }
            let (created_at, expires_at) = (w.now, w.now + CALL_LINK_TTL_MS);
            let l = CallLink { token, creator, room: Ulid::new(), video, created_at, expires_at };
            w.put(T::CallLinks, &token, &enc_link(&l))?;
            w.put(T::CallLinksByUser, &user_key(&l), &[])?;
            Ok(l)
        })
        .await
    }

    /// A live link; `NotFound` when unknown or expired.
    pub fn call_link(&self, token: &[u8; 16]) -> Result<CallLink, StoreError> {
        rget(&self.rtx()?.t(T::CallLinks)?, token, |v| dec_link(*token, v))?
            .filter(|l| self.clock().now_ms() < l.expires_at)
            .ok_or(StoreError::NotFound)
    }

    /// The account's live links, newest first.
    pub fn call_links(&self, creator: Ulid) -> Result<Vec<CallLink>, StoreError> {
        let r = self.rtx()?;
        let links = r.t(T::CallLinks)?;
        let tokens = rscan_prefix(&r.t(T::CallLinksByUser)?, &creator.0, |k, _| arr_at::<16>(k, 24).map(Some))?;
        let now = self.clock().now_ms();
        let mut out = Vec::with_capacity(tokens.len());
        for t in tokens.iter().rev() {
            out.extend(rget(&links, t, |v| dec_link(*t, v))?.filter(|l| now < l.expires_at));
        }
        Ok(out)
    }

    /// Deletes a link; `NotFound` unless `creator` made it.
    pub async fn delete_call_link(&self, creator: Ulid, token: [u8; 16]) -> Result<(), StoreError> {
        self.write(move |w| match w.get_with(T::CallLinks, &token, |v| dec_link(token, v))? {
            Some(l) if l.creator == creator => remove(w, &l),
            _ => fail(StoreError::NotFound),
        })
        .await
    }
}
