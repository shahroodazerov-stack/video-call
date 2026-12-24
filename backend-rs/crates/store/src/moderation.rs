//! User reports waiting for the moderation service, and the suspensions it orders.

use crate::codec::{Dec, Enc};
use crate::error::{Corrupt, OpErr, StoreError, fail};
use crate::store::{Store, rget, rscan};
use crate::tables::T;
use crate::writer::W;
use aether_core::Ulid;

/// A report not yet handed over.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct QueuedReport {
    pub id: Ulid,
    pub reporter: Ulid,
    pub received_at: i64,
    /// The webhook's JSON body.
    pub body: Vec<u8>,
}

fn dec_report(id: Ulid, b: &[u8]) -> Result<QueuedReport, Corrupt> {
    let mut d = Dec::new(b, "report")?;
    Ok(QueuedReport { id, reporter: d.ulid()?, received_at: d.i64()?, body: d.rest().to_vec() })
}

/// The last moderation action on an account.
struct Action {
    suspended: bool,
    /// End of the suspension; 0 = until reinstated.
    until: i64,
    issued_at: i64,
}

fn enc_action(a: &Action) -> Vec<u8> {
    Enc::new(17).u8(a.suspended.into()).i64(a.until).i64(a.issued_at).done()
}

fn dec_action(b: &[u8]) -> Result<Action, Corrupt> {
    let mut d = Dec::new(b, "suspension")?;
    Ok(Action { suspended: d.u8()? != 0, until: d.i64()?, issued_at: d.i64()? })
}

/// Deleting an account must not lift its suspension: it waits under the number's hash for the next registration.
pub(crate) fn carry_to_phone(w: &mut W<'_>, user: &Ulid, phone_hash: Option<&[u8]>) -> Result<(), OpErr> {
    if let Some(a) = w.take_with(T::Suspensions, &user.0, dec_action)?
        && a.suspended
        && let Some(p) = phone_hash
    {
        w.put(T::Suspensions, p, &enc_action(&a))?;
    }
    Ok(())
}

/// Applies a suspension left by a deleted account to the new account of the same number.
pub(crate) fn carry_to_user(w: &mut W<'_>, phone_hash: &[u8], user: &Ulid) -> Result<(), OpErr> {
    if let Some(a) = w.take_with(T::Suspensions, phone_hash, dec_action)? {
        w.put(T::Suspensions, &user.0, &enc_action(&a))?;
    }
    Ok(())
}

impl Store {
    /// Queues a report for the moderation service and returns when it was received (the first time, on a retry).
    /// `NotFound` when `reported` has no account; `Conflict` when another account used the id.
    pub async fn queue_report(&self, r: QueuedReport, reported: Ulid) -> Result<i64, StoreError> {
        self.room()?;
        self.write(move |w| {
            if let Some(old) = w.get_with(T::Reports, &r.id.0, |v| dec_report(r.id, v))? {
                return if old.reporter == r.reporter { Ok(old.received_at) } else { fail(StoreError::Conflict) };
            }
            if !w.has(T::Users, &reported.0)? {
                return fail(StoreError::NotFound);
            }
            let rec = Enc::new(24 + r.body.len()).raw(&r.reporter.0).i64(r.received_at).raw(&r.body).done();
            w.put(T::Reports, &r.id.0, &rec)?;
            Ok(r.received_at)
        })
        .await
    }

    /// The first queued report with an id above `after`.
    pub fn next_report(&self, after: Option<Ulid>) -> Result<Option<QueuedReport>, StoreError> {
        let lo = after.and_then(|a| crate::writer::successor(&a.0)).unwrap_or_default();
        let t = self.rtx()?.t(T::Reports)?;
        let found = rscan(&t, &lo, None, 1, |k, v| dec_report(crate::codec::ulid_at(k, 0)?, v).map(Some))?;
        Ok(found.into_iter().next())
    }

    /// Forgets a report that was handed over.
    pub async fn delete_report(&self, id: Ulid) -> Result<(), StoreError> {
        self.write(move |w| w.del(T::Reports, &id.0).map(|_| ())).await
    }

    /// Suspends the account until `until` (0 = until reinstated), or reinstates it with `None`. `NotFound` for an
    /// unknown user; `Conflict` unless `issued_at` is later than the last action's.
    pub async fn set_suspension(&self, user: Ulid, until: Option<i64>, issued_at: i64) -> Result<(), StoreError> {
        self.write(move |w| {
            if !w.has(T::Users, &user.0)? {
                return fail(StoreError::NotFound);
            }
            if w.get_with(T::Suspensions, &user.0, dec_action)?.is_some_and(|a| issued_at <= a.issued_at) {
                return fail(StoreError::Conflict);
            }
            let a = Action { suspended: until.is_some(), until: until.unwrap_or(0), issued_at };
            w.put(T::Suspensions, &user.0, &enc_action(&a))
        })
        .await
    }

    /// Whether the account is suspended now.
    pub fn suspended(&self, user: &Ulid) -> Result<bool, StoreError> {
        let a = rget(&self.rtx()?.t(T::Suspensions)?, &user.0, dec_action)?;
        Ok(a.is_some_and(|a| a.suspended && (a.until == 0 || self.clock().now_ms() < a.until)))
    }
}
