//! The tie-breaker for automatic takeover (`docs/REPLICATION.md`): a third box that remembers which gateway may be
//! active. The holder renews a lease; another box gets it only after [`TTL`] without a renewal.

use crate::replication::{authorized, write_private};
use aether_core::Router;
use aether_core::http::{ApiError, json, query_param};
use http::StatusCode;
use serde::{Deserialize, Serialize};
use std::io;
use std::path::PathBuf;
use std::sync::{Arc, Mutex, PoisonError};
use std::time::{Duration, Instant};

/// Longer than an active box keeps serving without contact, so it has stopped before anyone else is let in.
pub const TTL: Duration = Duration::from_secs(if cfg!(test) { 3 } else { 20 });

#[derive(Debug, Serialize, Deserialize, PartialEq, Eq)]
pub struct Answer {
    pub granted: bool,
    /// The holder's term.
    pub term: u64,
}

pub struct Witness {
    /// `holder term`, so a restart does not let a second box in.
    file: PathBuf,
    holder: Mutex<Option<(String, u64, Instant)>>,
}

impl Witness {
    pub fn open(file: PathBuf) -> io::Result<Witness> {
        let holder = match std::fs::read_to_string(&file) {
            // Count the remembered holder as just renewed.
            Ok(s) => match s.trim().split_once(' ').and_then(|(h, t)| Some((h, t.parse().ok()?))) {
                Some((h, t)) => Some((h.to_owned(), t, Instant::now())),
                None => return Err(io::Error::new(io::ErrorKind::InvalidData, "lease file not understood")),
            },
            Err(e) if e.kind() == io::ErrorKind::NotFound => None,
            Err(e) => return Err(e),
        };
        Ok(Witness { file, holder: Mutex::new(holder) })
    }

    /// `force` is an operator's `promote`: it takes the lease from a live holder, with a later term only.
    pub fn ask(&self, who: &str, term: u64, force: bool, now: Instant) -> io::Result<Answer> {
        let mut holder = self.holder.lock().unwrap_or_else(PoisonError::into_inner);
        let (granted, changed) = match &*holder {
            None => (true, true),
            Some((h, t, _)) if h == who => (term >= *t, term > *t),
            Some((_, t, renewed)) => {
                let free = term > *t && (force || now.duration_since(*renewed) >= TTL);
                (free, free)
            }
        };
        if changed {
            write_private(&self.file, format!("{who} {term}\n").as_bytes())?;
        }
        if granted {
            *holder = Some((who.to_owned(), term, now));
        }
        Ok(Answer { granted, term: holder.as_ref().map_or(0, |h| h.1) })
    }

    pub fn routes(self: &Arc<Self>, r: &mut Router, token: String) {
        let me = self.clone();
        r.route("GET /v1/witness/lease", move |req, _| {
            let (me, token) = (me.clone(), token.clone());
            async move {
                if let Err(refused) = authorized(&req, &token) {
                    return refused;
                }
                let q = |name| query_param(req.uri(), name);
                let (Some(who), Some(term)) = (q("who"), q("term").and_then(|t| t.parse::<u64>().ok())) else {
                    return ApiError::not_found().into_response();
                };
                if who.is_empty() || who.len() > 64 || !who.bytes().all(|b| b.is_ascii_hexdigit()) {
                    return ApiError::not_found().into_response();
                }
                let force = q("force").is_some_and(|f| f == "1");
                match me.ask(&who, term, force, Instant::now()) {
                    Ok(a) => json(StatusCode::OK, &a),
                    Err(e) => {
                        tracing::error!(error = %e, "witness: cannot record the lease");
                        ApiError::internal().into_response()
                    }
                }
            }
        });
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn one_holder_at_a_time() {
        let tmp = tempfile::tempdir().unwrap();
        let file = tmp.path().join("lease");
        let w = Witness::open(file.clone()).unwrap();
        let t0 = Instant::now();
        let ask = |who, term, force, at| w.ask(who, term, force, at).unwrap().granted;
        assert!(ask("aa", 0, false, t0), "the first to ask");
        assert!(ask("aa", 0, false, t0 + TTL), "renewal");
        assert!(!ask("bb", 5, false, t0 + TTL + TTL / 2), "the holder is alive");
        assert!(!ask("bb", 0, false, t0 + TTL * 3), "an old term never takes over");
        assert!(ask("bb", 5, false, t0 + TTL * 2), "the holder went silent");
        assert!(!ask("aa", 0, false, t0 + TTL * 2), "the old holder is out");
        assert!(ask("aa", 6, true, t0 + TTL * 2), "an operator's promotion");

        let again = Witness::open(file).unwrap();
        assert!(!again.ask("bb", 9, false, Instant::now()).unwrap().granted, "remembered across a restart");
    }
}
