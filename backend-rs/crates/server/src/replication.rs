//! A pair of gateways (`docs/REPLICATION.md`): the routes the active one serves to its standby, the standby that follows
//! them, and the roles the two boxes take.
//!
//! The stream is a sequence of frames, `length u32 ‖ kind u8 ‖ body` (the length covers kind and body): secrets and
//! a whole database first when the standby cannot continue from where it stopped, then every change as it commits.

use crate::config::{Config, Replication, Role};
use crate::witness::Answer;
use aether_core::Router;
use aether_core::http::{ApiError, Request, Response, json, query_param, text};
use aether_media::blobs::{BlobError, Blobs};
use aether_media::body;
use aether_push::WebhookClient;
use aether_store::{Change, Feed, Position, REPLICA_LAYOUT, Replica, Store};
use bytes::{Buf, Bytes, BytesMut};
use http::StatusCode;
use http_body_util::BodyExt;
use rustls_pki_types::{CertificateDer, pem::PemObject};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU64, Ordering};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use subtle::ConstantTimeEq;
use tokio::sync::{mpsc, watch};

/// Memory for changes a standby has not read yet.
const FEED_BYTES: usize = 64 << 20;
/// A quiet stream carries a keep-alive this often; a standby gives up on one silent for [`SILENCE`].
const KEEP_ALIVE: Duration = Duration::from_secs(5);
const SILENCE: Duration = Duration::from_secs(20);
/// Pause before a standby connects again.
const RECONNECT: Duration = Duration::from_secs(2);
/// How often an active gateway checks that its peer has not taken over.
const FENCE_EVERY: Duration = Duration::from_secs(15);
// With a witness. The order matters: an active box that has lost contact stops (`ISOLATED`) before its standby is
// willing to ask (`UNPROBED`) and before the witness lets anyone else in (`witness::TTL`).
const RENEW: Duration = Duration::from_millis(if cfg!(test) { 200 } else { 3000 });
const ISOLATED: Duration = Duration::from_millis(if cfg!(test) { 1500 } else { 10_000 });
const UNPROBED: Duration = Duration::from_millis(if cfg!(test) { 2000 } else { 15_000 });
/// A standby takes over by itself only if the active box sent something this recently: an older copy waits for an
/// operator.
const FRESH: Duration = Duration::from_secs(45);
/// Longest wait for an answer about who is active.
const ANSWER: Duration = Duration::from_secs(2);
/// Largest frame (a batch of up to 256 writes, each at most about 1 MiB).
const MAX_FRAME: usize = 512 << 20;

const DB: &str = "aether.redb";

mod kind {
    /// `file name \n contents`
    pub const SECRET: u8 = 1;
    /// Rows of the snapshot.
    pub const ROWS: u8 = 2;
    /// The snapshot is complete; its position.
    pub const SNAPSHOT_END: u8 = 3;
    /// The operations of the next change.
    pub const CHANGE: u8 = 4;
    /// The next change wrote a blob; its key.
    pub const BLOB: u8 = 5;
    /// The next change removed one.
    pub const BLOB_GONE: u8 = 6;
    pub const KEEP_ALIVE: u8 = 7;
    /// The standby continues from the position it asked for.
    pub const RESUMED: u8 = 8;
}

// ---- roles ----

/// What a box is, kept in `<data dir>/role` once it has ever changed.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum State {
    Standby,
    /// Active since the promotion with this term (0 = never promoted).
    Active(u64),
}

/// Reads the box's role: the recorded one, else the configured one.
pub fn state(cfg: &Config) -> Result<State, String> {
    let path = cfg.data_dir.join("role");
    match std::fs::read_to_string(&path) {
        Ok(s) if s.trim() == "standby" => Ok(State::Standby),
        Ok(s) => match s.trim().strip_prefix("active ").and_then(|t| t.parse().ok()) {
            Some(term) => Ok(State::Active(term)),
            None => Err(format!("{}: not understood", path.display())),
        },
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            Ok(if cfg.role == Role::Standby { State::Standby } else { State::Active(0) })
        }
        Err(e) => Err(format!("{}: {e}", path.display())),
    }
}

fn set_state(data_dir: &Path, s: State) -> io::Result<()> {
    let line = match s {
        State::Standby => "standby\n".to_owned(),
        State::Active(term) => format!("active {term}\n"),
    };
    write_private(&data_dir.join("role"), line.as_bytes())
}

/// Turns a box whose peer took over into the standby, keeping its old database aside.
pub fn step_down(data_dir: &Path) -> io::Result<()> {
    let db = data_dir.join(DB);
    if db.exists() {
        std::fs::rename(&db, data_dir.join("aether.redb.diverged"))?;
    }
    set_state(data_dir, State::Standby)
}

/// Writes a file readable by its owner only, atomically.
pub(crate) fn write_private(path: &Path, bytes: &[u8]) -> io::Result<()> {
    use std::io::Write;
    let dir = path.parent().unwrap_or(Path::new("."));
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        std::fs::DirBuilder::new().recursive(true).mode(0o700).create(dir)?;
    }
    #[cfg(not(unix))]
    {
        std::fs::create_dir_all(dir)?;
    }
    let tmp = path.with_extension("tmp");
    let mut opts = std::fs::OpenOptions::new();
    opts.write(true).create(true).truncate(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.mode(0o600);
    }
    {
        let mut f = opts.open(&tmp)?;
        f.write_all(bytes)?;
        f.sync_all()?;
    }
    std::fs::rename(&tmp, path)?;
    #[cfg(unix)]
    {
        std::fs::File::open(dir)?.sync_all()?;
    }
    Ok(())
}

#[derive(Serialize, Deserialize)]
struct Status {
    active: bool,
    term: u64,
}

/// Requests to the other box.
#[derive(Clone)]
pub struct Peer {
    client: WebhookClient,
    origin: String,
    secret: String,
}

impl Peer {
    pub fn new(r: &Replication) -> Result<Peer, String> {
        let roots = match &r.ca {
            None => None,
            Some(path) => {
                let at = |e: String| format!("AETHER_REPLICATION_CA {}: {e}", path.display());
                let pem = std::fs::read(path).map_err(|e| at(e.to_string()))?;
                let mut roots = rustls::RootCertStore::empty();
                for cert in CertificateDer::pem_slice_iter(&pem) {
                    let cert = cert.map_err(|e| at(e.to_string()))?;
                    roots.add(cert).map_err(|e| at(e.to_string()))?;
                }
                Some(Arc::new(roots))
            }
        };
        let client = WebhookClient::with_roots(Duration::from_secs(10), roots).map_err(|e| e.to_string())?;
        Ok(Peer { client, origin: r.peer.clone(), secret: r.secret.clone() })
    }

    /// The witness, when one is configured: same secret and certificates, another address.
    pub fn witness(r: &Replication) -> Result<Option<Peer>, String> {
        let Some(origin) = &r.witness else { return Ok(None) };
        Ok(Some(Peer { origin: origin.clone(), ..Peer::new(r)? }))
    }

    async fn lease(&self, who: &str, term: u64, force: bool) -> Result<Answer, String> {
        let path = format!("/v1/witness/lease?who={who}&term={term}&force={}", u8::from(force));
        tokio::time::timeout(ANSWER, async {
            let r = self.get(&path).await?;
            if r.status() != StatusCode::OK {
                return Err("AETHER_WITNESS is not a witness".to_owned());
            }
            let bytes = r.into_body().collect().await.map_err(|e| e.to_string())?.to_bytes();
            serde_json::from_slice(&bytes).map_err(|e| e.to_string())
        })
        .await
        .map_err(|_| "the witness did not answer")?
    }

    async fn get(&self, path: &str) -> Result<http::Response<hyper::body::Incoming>, String> {
        let r = self.client.get(&format!("{}{path}", self.origin), &self.secret).await?;
        match r.status() {
            StatusCode::OK | StatusCode::NOT_FOUND => Ok(r),
            StatusCode::UNAUTHORIZED => Err("the peer refused AETHER_REPLICATION_SECRET".into()),
            StatusCode::CONFLICT => Err("the peer runs another version with a different database layout".into()),
            s => Err(format!("the peer answered {s}")),
        }
    }

    async fn status(&self) -> Result<Status, String> {
        let body = self.get("/v1/replication/status").await?.into_body();
        let bytes = tokio::time::timeout(SILENCE, body.collect()).await.map_err(|_| "timed out")?;
        serde_json::from_slice(&bytes.map_err(|e| e.to_string())?.to_bytes()).map_err(|e| e.to_string())
    }

    /// Whether the peer is active with a later promotion than `term`.
    async fn took_over(&self, term: u64) -> bool {
        match self.status().await {
            Ok(s) if s.active && s.term == term => {
                tracing::error!("replication: both boxes are active with the same term; make one the standby");
                false
            }
            Ok(s) => s.active && s.term > term,
            Err(_) => false,
        }
    }
}

/// Before an active gateway opens its database: steps down when the peer has taken over meanwhile.
pub async fn check_before_start(cfg: &Config, peer: &Peer, term: u64) -> Result<State, String> {
    if peer.took_over(term).await {
        tracing::warn!("replication: the peer took over; this box becomes its standby");
        step_down(&cfg.data_dir).map_err(|e| format!("step down: {e}"))?;
        return Ok(State::Standby);
    }
    Ok(State::Active(term))
}

/// While active: resolves once the peer has taken over.
pub async fn fenced(peer: Peer, term: u64) {
    loop {
        tokio::time::sleep(FENCE_EVERY).await;
        if peer.took_over(term).await {
            return;
        }
    }
}

/// This box's name towards the witness, made once. Not a secret, and not copied to the standby.
pub fn box_id(data_dir: &Path) -> Result<String, String> {
    let path = data_dir.join("box_id");
    match std::fs::read_to_string(&path) {
        Ok(s) => Ok(s.trim().to_owned()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            let id: String = aether_core::rand::bytes::<16>().iter().map(|b| format!("{b:02x}")).collect();
            write_private(&path, id.as_bytes()).map_err(|e| e.to_string())?;
            Ok(id)
        }
        Err(e) => Err(format!("{}: {e}", path.display())),
    }
}

/// Before an active gateway with a witness serves anyone: it needs the lease, or a peer that answers as a standby.
pub async fn claim_before_start(
    cfg: &Config,
    peer: &Peer,
    witness: &Peer,
    id: &str,
    term: u64,
) -> Result<State, String> {
    loop {
        let lease = witness.lease(id, term, false).await;
        let status = tokio::time::timeout(ANSWER, peer.status()).await.ok().and_then(Result::ok);
        let replaced = matches!(&status, Some(s) if s.active && s.term > term)
            || matches!(&lease, Ok(a) if !a.granted && a.term > term);
        if replaced {
            tracing::warn!("replication: the peer took over; this box becomes its standby");
            step_down(&cfg.data_dir).map_err(|e| format!("step down: {e}"))?;
            return Ok(State::Standby);
        }
        if matches!(&lease, Ok(a) if a.granted) || matches!(&status, Some(s) if !s.active) {
            return Ok(State::Active(term));
        }
        tracing::warn!("replication: neither the witness nor a standby lets this box be active yet; waiting");
        tokio::time::sleep(RENEW).await;
    }
}

/// Why an active gateway with a witness must stop.
#[derive(Debug, PartialEq, Eq)]
pub enum Lost {
    /// The other box was promoted.
    TakenOver,
    /// Neither the witness nor the standby answers, so the standby may be taking over.
    Isolated,
}

/// While active with a witness: renews the lease and resolves once this box must stop.
pub async fn hold(peer: Peer, witness: Peer, id: String, term: u64) -> Lost {
    let mut contact = tokio::time::Instant::now();
    loop {
        tokio::time::sleep(RENEW).await;
        let asked = tokio::time::Instant::now();
        let (lease, status) =
            tokio::join!(witness.lease(&id, term, false), tokio::time::timeout(ANSWER, peer.status()));
        let status = status.ok().and_then(Result::ok);
        if let Err(e) = &lease {
            tracing::warn!(error = e, "replication: cannot reach the witness; no takeover can happen meanwhile");
        }
        match (&lease, &status) {
            (_, Some(s)) if s.active && s.term > term => return Lost::TakenOver,
            (Ok(a), _) if !a.granted && a.term > term => return Lost::TakenOver,
            _ => {}
        }
        if matches!(&lease, Ok(a) if a.granted) || matches!(&status, Some(s) if !s.active) {
            contact = asked;
        } else if contact.elapsed() >= ISOLATED {
            return Lost::Isolated;
        }
    }
}

// ---- the active side ----

/// What the active gateway serves to its standby.
pub struct Source {
    store: Store,
    feed: Arc<Feed>,
    blobs: Arc<Blobs>,
    secrets: PathBuf,
    token: String,
    term: u64,
    stop: watch::Receiver<bool>,
    /// Standbys attached now.
    pub followers: AtomicU64,
}

pub(crate) fn authorized(req: &Request, token: &str) -> Result<(), Response> {
    let given = aether_core::http::bearer_token(req.headers(), req.uri());
    if given.as_bytes().ct_eq(token.as_bytes()).into() {
        Ok(())
    } else {
        Err(ApiError::unauthorized_token().into_response())
    }
}

fn frame(kind: u8, parts: &[&[u8]]) -> Bytes {
    let n = 1 + parts.iter().map(|p| p.len()).sum::<usize>();
    let mut out = Vec::with_capacity(4 + n);
    out.extend_from_slice(&(n as u32).to_be_bytes());
    out.push(kind);
    parts.iter().for_each(|p| out.extend_from_slice(p));
    out.into()
}

fn enc_pos(p: Position) -> [u8; 16] {
    ((u128::from(p.epoch) << 64) | u128::from(p.seq)).to_be_bytes()
}

fn dec_pos(b: &[u8]) -> Result<Position, String> {
    let v = u128::from_be_bytes(b.try_into().map_err(|_| "bad position")?);
    Ok(Position { epoch: (v >> 64) as u64, seq: v as u64 })
}

impl Source {
    /// Starts recording changes of `store` and `blobs`.
    pub fn new(
        store: Store,
        blobs: Arc<Blobs>,
        cfg: &Config,
        r: &Replication,
        term: u64,
        stop: watch::Receiver<bool>,
    ) -> Arc<Source> {
        let feed = store.feed(FEED_BYTES);
        let f = feed.clone();
        blobs.on_change(Box::new(move |key, removed| f.push(Change::Blob { key, removed })));
        let secrets = cfg.data_dir.join("secrets");
        let followers = AtomicU64::new(0);
        Arc::new(Source { store, feed, blobs, secrets, token: r.secret.clone(), term, stop, followers })
    }

    fn stream(self: &Arc<Self>, req: &Request) -> Response {
        let q = |name| query_param(req.uri(), name).and_then(|v| v.parse::<u64>().ok()).unwrap_or(0);
        if q("layout") != u64::from(REPLICA_LAYOUT) {
            return ApiError::new(StatusCode::CONFLICT, "conflict", "different database layout").into_response();
        }
        let (tx, body) = body::channel();
        let (me, from) = (self.clone(), Position { epoch: q("epoch"), seq: q("seq") });
        tokio::spawn(async move {
            me.followers.fetch_add(1, Ordering::Relaxed);
            tracing::info!("replication: standby attached");
            let ended = me.clone().feed_follower(tx, from).await;
            me.followers.fetch_sub(1, Ordering::Relaxed);
            tracing::warn!(reason = ended, "replication: standby detached");
        });
        Response::new(body)
    }

    /// Feeds one standby until it leaves or falls behind; returns why it ended.
    async fn feed_follower(self: Arc<Self>, tx: body::Sender, from: Position) -> &'static str {
        const LEFT: &str = "the connection closed";
        let mut wake = self.feed.watch();
        let mut pos = if self.feed.after(from).is_ok() {
            if tx.send(Ok(frame(kind::RESUMED, &[]))).await.is_err() {
                return LEFT;
            }
            from
        } else {
            let (me, out) = (self.clone(), tx.clone());
            let (done, dumped) = tokio::sync::oneshot::channel();
            // Its own thread: a slow standby must not hold one of the few file-I/O threads.
            std::thread::spawn(move || {
                let _ = done.send(me.dump(&out));
            });
            match dumped.await {
                Ok(Ok(Some(pos))) => pos,
                Ok(Ok(None)) => return LEFT,
                Ok(Err(e)) => {
                    tracing::error!(error = %e, "replication: copying the database failed");
                    return "copying the database failed";
                }
                Err(_) => return "copying the database failed",
            }
        };
        loop {
            let next = match self.feed.after(pos) {
                Err(()) => return "it fell too far behind",
                Ok(Some(c)) => {
                    pos.seq += 1;
                    match &c {
                        Change::Rows(ops) => frame(kind::CHANGE, &[ops]),
                        Change::Blob { key, removed: false } => frame(kind::BLOB, &[key.as_bytes()]),
                        Change::Blob { key, removed: true } => frame(kind::BLOB_GONE, &[key.as_bytes()]),
                    }
                }
                Ok(None) => {
                    // While shutting down, stay until the last requests have written what they had to.
                    let stopping = *self.stop.borrow();
                    let quiet = if stopping { Duration::from_secs(1) } else { KEEP_ALIVE };
                    let mut stop = self.stop.clone();
                    tokio::select! {
                        _ = wake.changed() => continue,
                        _ = stop.wait_for(|s| *s), if !stopping => continue,
                        () = tokio::time::sleep(quiet) => {}
                    }
                    if stopping {
                        return "the gateway stopped";
                    }
                    frame(kind::KEEP_ALIVE, &[])
                }
            };
            if tx.send(Ok(next)).await.is_err() {
                return LEFT;
            }
        }
    }

    fn dump(&self, tx: &body::Sender) -> Result<Option<Position>, String> {
        if self.secrets.is_dir() {
            for entry in std::fs::read_dir(&self.secrets).map_err(|e| e.to_string())? {
                let entry = entry.map_err(|e| e.to_string())?;
                let name = entry.file_name();
                // Only finished files: a crash can leave a `.tmp` behind.
                if name.as_encoded_bytes().contains(&b'.') {
                    continue;
                }
                let value = std::fs::read(entry.path()).map_err(|e| e.to_string())?;
                let f = frame(kind::SECRET, &[name.as_encoded_bytes(), b"\n", &value]);
                if tx.blocking_send(Ok(f)).is_err() {
                    return Ok(None);
                }
            }
        }
        let pos = self
            .store
            .dump(&self.feed, |rows| tx.blocking_send(Ok(frame(kind::ROWS, &[&rows]))).is_ok())
            .map_err(|e| e.to_string())?;
        Ok(pos.filter(|p| tx.blocking_send(Ok(frame(kind::SNAPSHOT_END, &[&enc_pos(*p)]))).is_ok()))
    }

    fn blob_list(self: &Arc<Self>) -> Response {
        let (tx, body) = body::channel();
        let me = self.clone();
        std::thread::spawn(move || {
            let mut page = String::new();
            let walked = walk(me.blobs.root(), &mut |key, m| {
                page.push_str(&format!("{} {} {key}\n", m.len(), mtime_ms(m)));
                page.len() < 64 << 10 || tx.blocking_send(Ok(std::mem::take(&mut page).into())).is_ok()
            });
            // The final line tells a complete list from a cut one.
            let _ = tx.blocking_send(match walked {
                Ok(()) => Ok(format!("{page}.\n").into()),
                Err(e) => Err(e.into()),
            });
        });
        Response::new(body)
    }

    async fn blob(self: Arc<Self>, key: String) -> Response {
        let read = aether_media::blobs::blocking(move || {
            let path = self.blobs.path(&key)?;
            let modified = mtime_ms(&std::fs::metadata(&path).map_err(|e| match e.kind() {
                io::ErrorKind::NotFound => BlobError::NotFound,
                _ => BlobError::Io(e),
            })?);
            Ok((Blobs::read_capped(&path, aether_media::MAX_BACKUP_OBJECT)?, modified))
        });
        match read.await {
            Ok((bytes, modified)) => {
                let mut r = Response::new(aether_core::http::full(bytes));
                r.headers_mut().insert("x-aether-modified", modified.into());
                r
            }
            Err(BlobError::NotFound | BlobError::InvalidKey) => ApiError::not_found().into_response(),
            Err(e) => {
                tracing::error!(error = %e, "replication: reading a blob failed");
                ApiError::internal().into_response()
            }
        }
    }

    /// Registers the replication routes.
    pub fn routes(self: &Arc<Self>, r: &mut Router) {
        status_route(r, self.token.clone(), Status { active: true, term: self.term });
        macro_rules! route {
            ($pattern:literal, |$s:ident, $req:ident, $params:ident| $answer:expr) => {{
                let me = self.clone();
                r.route($pattern, move |$req, $params| {
                    let $s = me.clone();
                    async move {
                        if let Err(refused) = authorized(&$req, &$s.token) {
                            return refused;
                        }
                        $answer
                    }
                });
            }};
        }
        route!("GET /v1/replication/stream", |s, req, _params| s.stream(&req));
        route!("GET /v1/replication/blobs", |s, req, _params| s.blob_list());
        route!("GET /v1/replication/blob/{key...}", |s, req, params| s.blob(params.get("key").to_owned()).await);
    }
}

fn status_route(r: &mut Router, token: String, status: Status) {
    let shared = Arc::new((token, status));
    r.route("GET /v1/replication/status", move |req, _| {
        let s = shared.clone();
        async move { authorized(&req, &s.0).map_or_else(|refused| refused, |()| json(StatusCode::OK, &s.1)) }
    });
}

fn mtime_ms(m: &std::fs::Metadata) -> u64 {
    m.modified().ok().and_then(|t| t.duration_since(UNIX_EPOCH).ok()).map_or(0, |d| d.as_millis() as u64)
}

/// Visits every finished blob below `root` as `(key, metadata)`; `visit` returns `false` to stop.
fn walk(root: &Path, visit: &mut dyn FnMut(&str, &std::fs::Metadata) -> bool) -> io::Result<()> {
    fn dir(at: &Path, prefix: &str, visit: &mut dyn FnMut(&str, &std::fs::Metadata) -> bool) -> io::Result<bool> {
        let entries = match std::fs::read_dir(at) {
            Ok(e) => e,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(true),
            Err(e) => return Err(e),
        };
        for entry in entries {
            let entry = entry?;
            let Ok(name) = entry.file_name().into_string() else { continue };
            if name.starts_with(".tmp-") {
                continue;
            }
            let key = if prefix.is_empty() { name } else { format!("{prefix}/{name}") };
            // Deleted since the directory was listed.
            let Ok(meta) = entry.metadata() else { continue };
            let more = if meta.is_dir() { dir(&entry.path(), &key, visit)? } else { visit(&key, &meta) };
            if !more {
                return Ok(false);
            }
        }
        Ok(true)
    }
    dir(root, "", visit).map(|_| ())
}

// ---- the standby ----

/// How the standby is doing, for `/metrics`.
#[derive(Default)]
pub struct Progress {
    pub connected: AtomicBool,
    /// Unix seconds of the last frame (0 = none yet).
    pub last_frame: AtomicI64,
    /// Unix milliseconds when the active gateway last asked for this box's status.
    pub probed: AtomicI64,
}

fn unix_now() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_secs())
}

/// Registers what a standby answers.
pub fn standby_routes(r: &mut Router, repl: &Replication, progress: Arc<Progress>) {
    let token = repl.secret.clone();
    r.route("GET /v1/replication/status", move |req, _| {
        let (token, progress) = (token.clone(), progress.clone());
        async move {
            authorized(&req, &token).map_or_else(
                |refused| refused,
                |()| {
                    progress.probed.store(unix_ms(), Ordering::Relaxed);
                    json(StatusCode::OK, &Status { active: false, term: 0 })
                },
            )
        }
    });
    r.route("GET /healthz", |_, _| async { text(StatusCode::OK, "standby") });
    r.route("GET /readyz", |_, _| async { text(StatusCode::SERVICE_UNAVAILABLE, "standby") });
}

fn unix_ms() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_millis() as i64)
}

/// Resolves with the new term once the witness lets this standby replace a silent active gateway.
async fn elected(witness: &Peer, id: &str, db: &Path, progress: &Progress, term_seen: &AtomicU64) -> u64 {
    loop {
        tokio::time::sleep(RENEW).await;
        let fresh = unix_now() as i64 - progress.last_frame.load(Ordering::Relaxed) <= FRESH.as_secs() as i64;
        let probed = unix_ms() - progress.probed.load(Ordering::Relaxed) < UNPROBED.as_millis() as i64;
        if progress.connected.load(Ordering::Relaxed) || !fresh || probed || !db.exists() {
            continue;
        }
        let term = unix_now().max(term_seen.load(Ordering::Relaxed) + 1);
        match witness.lease(id, term, false).await {
            Ok(a) if a.granted => return term,
            Ok(_) => tracing::warn!("replication: the witness still hears the active gateway"),
            Err(e) => tracing::warn!(error = e, "replication: cannot reach the witness"),
        }
    }
}

/// Follows the active gateway until `aether-server promote`, or the witness, lets this box take over; returns the new
/// term.
pub async fn follow(cfg: &Config, peer: &Peer, progress: &Progress) -> Result<u64, String> {
    let db = cfg.data_dir.join(DB);
    let at = |e: io::Error| format!("{}: {e}", cfg.data_dir.display());
    if db.exists() && Replica::open(&db).and_then(|r| r.position()).map_err(|e| e.to_string())?.is_none() {
        return Err(format!(
            "{} is a gateway's database, not a copy: a standby needs its own data directory",
            db.display()
        ));
    }
    let asked = cfg.data_dir.join("promote");
    remove(&asked).map_err(at)?;
    set_state(&cfg.data_dir, State::Standby).map_err(at)?;
    let witness = match &cfg.replication {
        Some(r) => Peer::witness(r)?,
        None => None,
    };
    let id = box_id(&cfg.data_dir)?;
    let term_seen = AtomicU64::new(0);
    let sessions = async {
        loop {
            match peer.status().await {
                Ok(s) if s.active => {
                    term_seen.fetch_max(s.term, Ordering::Relaxed);
                    let e = session(cfg, peer, progress).await;
                    progress.connected.store(false, Ordering::Relaxed);
                    tracing::warn!(error = e.err().unwrap_or_default(), "replication: disconnected");
                }
                Ok(_) => tracing::warn!("replication: the peer is a standby too; promote one of them"),
                Err(e) => tracing::warn!(error = e, "replication: the active gateway does not answer"),
            }
            tokio::time::sleep(RECONNECT).await;
        }
    };
    let promoted = async {
        loop {
            tokio::time::sleep(Duration::from_millis(500)).await;
            if !asked.exists() {
                continue;
            }
            // The request stays while the takeover runs: `promote` reads its disappearance, with the role unchanged,
            // as a refusal, and opening the copy can take seconds on Windows.
            if db.exists() {
                return unix_now().max(term_seen.load(Ordering::Relaxed) + 1);
            }
            let _ = remove(&asked);
            tracing::error!("replication: cannot take over, the first copy has not finished");
        }
    };
    let automatic = async {
        match &witness {
            Some(w) => elected(w, &id, &db, progress, &term_seen).await,
            None => std::future::pending().await,
        }
    };
    let (term, by_operator) = tokio::select! {
        () = sessions => return Err("replication: stopped following".into()),
        term = promoted => (term, true),
        term = automatic => (term, false),
    };
    // An operator's word outranks a lease the old box may still hold.
    if let (true, Some(w)) = (by_operator, &witness)
        && let Err(e) = w.lease(&id, term, true).await
    {
        tracing::warn!(error = e, "replication: cannot tell the witness about this promotion");
    }
    // A write still running on another thread keeps the file open a moment longer.
    for _ in 0..50 {
        match Replica::open(&db) {
            Ok(_) => break,
            Err(_) => tokio::time::sleep(Duration::from_millis(100)).await,
        }
    }
    remove(&cfg.data_dir.join("aether.redb.sync")).map_err(at)?;
    set_state(&cfg.data_dir, State::Active(term)).map_err(at)?;
    remove(&asked).map_err(at)?;
    tracing::warn!(term, "replication: taking over as the active gateway");
    Ok(term)
}

fn remove(path: &Path) -> io::Result<()> {
    match std::fs::remove_file(path) {
        Err(e) if e.kind() != io::ErrorKind::NotFound => Err(e),
        _ => Ok(()),
    }
}

/// Runs blocking database or file work.
async fn blocking<T: Send + 'static>(f: impl FnOnce() -> Result<T, String> + Send + 'static) -> Result<T, String> {
    tokio::task::spawn_blocking(f).await.map_err(|e| e.to_string())?
}

/// One connection to the active gateway. Only returns on failure.
async fn session(cfg: &Config, peer: &Peer, progress: &Progress) -> Result<(), String> {
    let (db, side) = (cfg.data_dir.join(DB), cfg.data_dir.join("aether.redb.sync"));
    let mut replica = None;
    let mut pos = Position::default();
    if db.exists() {
        let r = Arc::new(Replica::open(&db).map_err(|e| e.to_string())?);
        pos = r.position().map_err(|e| e.to_string())?.unwrap_or_default();
        replica = Some(r);
    }
    let path = format!("/v1/replication/stream?layout={REPLICA_LAYOUT}&epoch={}&seq={}", pos.epoch, pos.seq);
    let mut frames = Frames { body: peer.get(&path).await?.into_body(), buf: BytesMut::new() };
    // Blob events queue up behind the comparison of the complete lists, which starts after the stream does: whatever
    // changes from here on is in the stream.
    let (events, queue) = mpsc::unbounded_channel();
    let blobs = tokio::spawn(sync_blobs(cfg.data_dir.join("blobs"), peer.clone(), queue));
    let _stop = AbortOnDrop(blobs.abort_handle());
    let mut dump: Option<Arc<Replica>> = None;
    loop {
        let (kind, body) = frames.next().await?;
        progress.last_frame.store(unix_now() as i64, Ordering::Relaxed);
        if blobs.is_finished() {
            return Err("copying blobs failed".into());
        }
        match kind {
            kind::KEEP_ALIVE => {}
            kind::RESUMED => {
                progress.connected.store(true, Ordering::Relaxed);
                tracing::info!("replication: continuing where it stopped");
            }
            kind::SECRET => {
                let at = body.iter().position(|b| *b == b'\n').ok_or("malformed secret")?;
                let name = std::str::from_utf8(&body[..at]).map_err(|_| "malformed secret")?;
                if !name.bytes().all(|b| b.is_ascii_lowercase() || b == b'_') || name.is_empty() {
                    return Err("malformed secret name".into());
                }
                write_private(&cfg.data_dir.join("secrets").join(name), &body[at + 1..]).map_err(|e| e.to_string())?;
            }
            kind::ROWS => {
                let r = match &dump {
                    Some(r) => r.clone(),
                    None => {
                        tracing::info!("replication: copying the whole database");
                        remove(&side).map_err(|e| e.to_string())?;
                        dump.insert(Arc::new(Replica::open(&side).map_err(|e| e.to_string())?)).clone()
                    }
                };
                blocking(move || r.apply(&body, None).map_err(|e| e.to_string())).await?;
            }
            kind::SNAPSHOT_END => {
                pos = dec_pos(&body)?;
                let r = dump.take().ok_or("a snapshot without rows")?;
                let (db, side) = (db.clone(), side.clone());
                drop(replica.take());
                replica = Some(
                    blocking(move || {
                        r.apply(&[], Some(pos)).map_err(|e| e.to_string())?;
                        #[cfg(windows)]
                        {
                            // Windows forbids renaming a file with an open handle.
                            drop(r);
                            std::fs::rename(&side, &db).map_err(|e| e.to_string())?;
                            Ok(Arc::new(Replica::open(&db).map_err(|e| e.to_string())?))
                        }
                        #[cfg(not(windows))]
                        {
                            // The open file follows its rename.
                            std::fs::rename(&side, &db).map_err(|e| e.to_string())?;
                            Ok(r)
                        }
                    })
                    .await?,
                );
                progress.connected.store(true, Ordering::Relaxed);
                tracing::info!("replication: the copy is complete");
            }
            kind::CHANGE => {
                pos.seq += 1;
                let r = replica.clone().ok_or("a change before the snapshot")?;
                blocking(move || r.apply(&body, Some(pos)).map_err(|e| e.to_string())).await?;
            }
            kind::BLOB | kind::BLOB_GONE => {
                // The stored position moves with the next rows; blobs seen twice are fetched twice.
                pos.seq += 1;
                let key = String::from_utf8(body.to_vec()).map_err(|_| "malformed blob key")?;
                let _ = events.send((key, kind == kind::BLOB_GONE));
            }
            _ => return Err("unknown frame: the boxes run different versions".into()),
        }
    }
}

struct AbortOnDrop(tokio::task::AbortHandle);
impl Drop for AbortOnDrop {
    fn drop(&mut self) {
        self.0.abort();
    }
}

struct Frames {
    body: hyper::body::Incoming,
    buf: BytesMut,
}

impl Frames {
    async fn next(&mut self) -> Result<(u8, Bytes), String> {
        loop {
            if let Some(head) = self.buf.first_chunk::<4>() {
                let n = u32::from_be_bytes(*head) as usize;
                if n == 0 || n > MAX_FRAME {
                    return Err("malformed frame".into());
                }
                if self.buf.len() >= 4 + n {
                    self.buf.advance(4);
                    let mut f = self.buf.split_to(n).freeze();
                    return Ok((f.get_u8(), f));
                }
            }
            match tokio::time::timeout(SILENCE, self.body.frame()).await {
                Err(_) => return Err("the stream went silent".into()),
                Ok(None) => return Err("the stream ended".into()),
                Ok(Some(Err(e))) => return Err(e.to_string()),
                Ok(Some(Ok(f))) => self.buf.extend_from_slice(&f.into_data().unwrap_or_default()),
            }
        }
    }
}

/// Makes the local blobs equal to the active gateway's, then applies each change; ends only on failure.
async fn sync_blobs(root: PathBuf, peer: Peer, mut events: mpsc::UnboundedReceiver<(String, bool)>) {
    let r: Result<(), String> = async {
        let blobs = Arc::new(Blobs::open(&root, true).map_err(|e| e.to_string())?);
        let mut have = {
            let root = root.clone();
            blocking(move || {
                let mut have = HashMap::new();
                walk(&root, &mut |key, m| {
                    have.insert(key.to_owned(), (m.len(), mtime_ms(m)));
                    true
                })
                .map_err(|e| e.to_string())?;
                Ok(have)
            })
            .await?
        };
        let list = peer.get("/v1/replication/blobs").await?.into_body().collect().await.map_err(|e| e.to_string())?;
        let list = String::from_utf8(list.to_bytes().to_vec()).map_err(|_| "malformed blob list")?;
        let list = list.strip_suffix(".\n").ok_or("the blob list was cut short")?;
        let mut copied = 0u64;
        for line in list.lines() {
            let mut f = line.splitn(3, ' ');
            let (Some(size), Some(modified), Some(key)) = (f.next(), f.next(), f.next()) else {
                return Err("malformed blob list".into());
            };
            let theirs = (size.parse().unwrap_or(u64::MAX), modified.parse().unwrap_or(0));
            if have.remove(key) != Some(theirs) {
                fetch(&blobs, &peer, key).await?;
                copied += 1;
            }
        }
        let extra: Vec<PathBuf> = have.keys().filter_map(|k| blobs.path(k).ok()).collect();
        let (b, removed) = (blobs.clone(), extra.len());
        blocking(move || b.remove_all(&extra).map_err(|e| e.to_string())).await?;
        tracing::info!(copied, removed, "replication: blobs compared");
        while let Some((key, gone)) = events.recv().await {
            if !gone {
                fetch(&blobs, &peer, &key).await?;
                continue;
            }
            let path = blobs.path(key.trim_end_matches('/')).map_err(|e| e.to_string())?;
            let b = blobs.clone();
            blocking(move || {
                let r = if key.ends_with('/') { b.remove_namespace(&path) } else { b.remove_all(&[path]) };
                r.map_err(|e| e.to_string())
            })
            .await?;
        }
        Ok(())
    }
    .await;
    if let Err(e) = r {
        tracing::error!(error = e, "replication: copying blobs failed");
    }
}

/// Copies one blob; one that is gone already is skipped (its removal follows in the stream).
async fn fetch(blobs: &Arc<Blobs>, peer: &Peer, key: &str) -> Result<(), String> {
    let path = blobs.path(key).map_err(|e| e.to_string())?;
    let r = peer.get(&format!("/v1/replication/blob/{key}")).await?;
    if r.status() == StatusCode::NOT_FOUND {
        return Ok(());
    }
    let modified = r.headers().get("x-aether-modified").and_then(|v| v.to_str().ok()?.parse().ok()).unwrap_or(0);
    let bytes = tokio::time::timeout(Duration::from_secs(60), r.into_body().collect())
        .await
        .map_err(|_| "a blob took over a minute")?
        .map_err(|e| e.to_string())?
        .to_bytes();
    let blobs = blobs.clone();
    blocking(move || {
        blobs.write_atomic(&path, &bytes).map_err(|e| e.to_string())?;
        let f = std::fs::OpenOptions::new().write(true).open(&path).map_err(|e| e.to_string())?;
        f.set_modified(UNIX_EPOCH + Duration::from_millis(modified)).map_err(|e| e.to_string())
    })
    .await
}

/// `aether-server promote`: asks the standby running on this data directory to take over and waits for it.
pub fn promote(cfg: &Config) -> Result<u64, String> {
    if state(cfg)? != State::Standby {
        return Err("this box is not a standby".into());
    }
    let asked = cfg.data_dir.join("promote");
    std::fs::write(&asked, b"").map_err(|e| format!("{}: {e}", asked.display()))?;
    for _ in 0..60 {
        std::thread::sleep(Duration::from_millis(500));
        if let State::Active(term) = state(cfg)? {
            return Ok(term);
        }
        if !asked.exists() {
            // Taken, but refused: give the role file one more look, then report.
            std::thread::sleep(Duration::from_secs(1));
            return match state(cfg)? {
                State::Active(term) => Ok(term),
                State::Standby => Err("the standby refused: its first copy has not finished (see its log)".into()),
            };
        }
    }
    let _ = remove(&asked);
    Err("no standby is running on this data directory".into())
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;
    use aether_core::{Clock, Ulid};
    use aether_store::{Device, Envelope, Registration, StoreOptions, User};

    struct App(Router);
    impl crate::net::Handler for App {
        fn handle(&self, req: Request) -> impl Future<Output = Response> + Send {
            self.0.dispatch(req)
        }
    }

    fn rows(store: &Store) -> Vec<u8> {
        let mut all = Vec::new();
        store
            .dump(&store.feed(1), |b| {
                all.extend_from_slice(&b);
                true
            })
            .unwrap();
        all
    }

    async fn eventually(what: &str, mut f: impl FnMut() -> bool) {
        for _ in 0..200 {
            if f() {
                return;
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        panic!("{what} did not happen");
    }

    /// A standby copies what was there before it came, follows what comes after, survives a dropped connection and,
    /// once promoted, holds everything; the old active box then learns that it was replaced.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_standby_takes_over_with_everything() {
        let _ = rustls_graviola::default_provider().install_default();
        let tmp = tempfile::tempdir().unwrap();
        let (a, b) = (tmp.path().join("a"), tmp.path().join("b"));
        let identity = crate::tls::Identity::load(None, None, &[]).unwrap();
        let cert_file = tmp.path().join("cert.pem");
        let der = aether_core::b64::encode(&identity.certificate().leaf());
        std::fs::write(
            &cert_file,
            format!(
                "-----BEGIN CERTIFICATE-----
{der}
-----END CERTIFICATE-----
"
            ),
        )
        .unwrap();
        let listener = crate::net::bind("127.0.0.1:0".parse().unwrap()).unwrap();
        let origin = format!("https://{}", listener.local_addr().unwrap());
        let cfg = |dir: &Path, role: &str, secret: u8| {
            crate::config::load_from(|k| match k {
                "AETHER_DATA_DIR" => dir.to_string_lossy().into_owned(),
                "AETHER_ROLE" => role.into(),
                "AETHER_REPLICATION_PEER" => origin.clone(),
                "AETHER_REPLICATION_SECRET" => aether_core::b64::encode(&[secret; 32]),
                "AETHER_REPLICATION_CA" => cert_file.to_string_lossy().into_owned(),
                "AETHER_DB_MIN_FREE_MIB" => "0".into(),
                _ => String::new(),
            })
            .unwrap()
        };

        // The active box, with an account, a queued message and a blob from before the standby exists.
        let mut cfg_a = cfg(&a, "gateway", 1);
        crate::secrets::persist_generated(&mut cfg_a).unwrap();
        let svc = crate::services::build(&cfg_a, Clock::system()).unwrap();
        let user = User { id: Ulid([1; 16]), phone_hash: Some(vec![1; 32]), ..Default::default() };
        let primary = Device { auth_key: vec![1; 32], registration_id: 1, ..Default::default() };
        let reg = Registration { user, identity_key: vec![1; 32], identity_agreement: None, primary };
        svc.store.register(reg).await.unwrap();
        let mail = |id: u8| Envelope {
            user_id: Ulid([1; 16]),
            device_id: 1,
            message_id: Ulid([id; 16]),
            payload: Bytes::from(vec![id; 200]),
            ..Default::default()
        };
        svc.store.enqueue(vec![mail(1)]).await.unwrap();
        let ns = svc.blobs.namespace_dir("U");
        svc.blobs.write_atomic(&ns.join("before"), b"old").unwrap();
        svc.blobs.write_atomic(&ns.join("doomed"), b"x").unwrap();

        let (stop, stopped) = watch::channel(false);
        let source = Source::new(
            svc.store.clone(),
            svc.blobs.clone(),
            &cfg_a,
            cfg_a.replication.as_ref().unwrap(),
            0,
            stopped.clone(),
        );
        let mut router = Router::new();
        source.routes(&mut router);
        let tls = tokio_rustls::TlsAcceptor::from(crate::tls::server_config(&identity, &[b"http/1.1"]).unwrap());
        let limits = crate::net::Limits::default();
        tokio::spawn(crate::net::serve(listener, tls, Arc::new(App(router)), limits, stopped, Duration::from_secs(1)));

        let wrong = cfg(&b, "standby", 2);
        let refused = Peer::new(wrong.replication.as_ref().unwrap()).unwrap().status().await;
        assert!(refused.err().unwrap().contains("refused"), "another secret opens nothing");

        let cfg_b = cfg(&b, "standby", 1);
        let peer = Peer::new(cfg_b.replication.as_ref().unwrap()).unwrap();
        assert_eq!(state(&cfg_b), Ok(State::Standby));
        let follower = |cfg: Config, peer: Peer| {
            let progress = Arc::new(Progress::default());
            let p = progress.clone();
            (tokio::spawn(async move { follow(&cfg, &peer, &p).await }), progress)
        };
        let (first, progress) = follower(cfg_b.clone(), peer.clone());
        eventually("the first copy", || progress.connected.load(Ordering::Relaxed)).await;
        svc.store.enqueue(vec![mail(2)]).await.unwrap();
        svc.blobs.write_atomic(&ns.join("after"), b"new").unwrap();
        eventually("a followed blob", || b.join("blobs/backup/U/after").exists()).await;
        assert_eq!(std::fs::read(b.join("blobs/backup/U/before")).unwrap(), b"old");

        // Away for a moment: what changed meanwhile arrives after it is back, without another whole copy.
        first.abort();
        let _ = first.await;
        eventually("the detach", || source.followers.load(Ordering::Relaxed) == 0).await;
        svc.store.enqueue(vec![mail(3)]).await.unwrap();
        svc.store.ack(Ulid([1; 16]), 1, &[Ulid([1; 16])]).await.unwrap();
        svc.blobs.remove_all(&[ns.join("doomed")]).unwrap();
        svc.blobs.write_atomic(&ns.join("before"), b"replaced").unwrap();
        let (second, progress) = follower(cfg_b.clone(), peer.clone());
        eventually("coming back", || progress.connected.load(Ordering::Relaxed)).await;
        eventually("the missed blob", || {
            std::fs::read(b.join("blobs/backup/U/before")).unwrap() == b"replaced"
                && !b.join("blobs/backup/U/doomed").exists()
        })
        .await;
        svc.store.enqueue(vec![mail(4)]).await.unwrap();
        svc.blobs.remove_namespace(&ns).unwrap();
        eventually("the removed namespace", || !b.join("blobs/backup/U").exists()).await;

        let (promoting, cfg_p) = (cfg_b.clone(), cfg_b.clone());
        let asked = tokio::task::spawn_blocking(move || promote(&promoting)).await.unwrap().unwrap();
        assert_eq!(second.await.unwrap(), Ok(asked));
        assert_eq!(state(&cfg_p), Ok(State::Active(asked)));
        assert_eq!(
            std::fs::read(a.join("secrets/jwt_seed")).unwrap(),
            std::fs::read(b.join("secrets/jwt_seed")).unwrap()
        );
        let copy = Store::open(&b.join(DB), StoreOptions::default(), Clock::system()).unwrap();
        let pending = copy.pending(Ulid([1; 16]), 1, 0, Clock::system().now_ms(), 10).unwrap();
        assert_eq!(pending.iter().map(|m| m.payload[0]).collect::<Vec<_>>(), [2, 3, 4]);
        // Row for row the same, but for the standby's own position.
        let (theirs, ours) = (rows(&svc.store), rows(&copy));
        assert_eq!(ours.len(), theirs.len() + 2 + 4 + "replica_pos".len() + 4 + 16);

        // Fencing, seen from a box that a peer with a later term replaced (here the peer is `a`, term 0).
        assert!(!peer.took_over(5).await, "an earlier term never wins");
        step_down(&b).unwrap();
        assert_eq!(state(&cfg_p), Ok(State::Standby));
        assert!(b.join("aether.redb.diverged").exists() && !b.join(DB).exists());
        let _ = stop.send(true);

        // A gateway's own database is never overwritten by a standby.
        let mut own = cfg(&a, "standby", 1);
        own.role = Role::Standby;
        drop((svc, source));
        assert!(follow(&own, &peer, &Progress::default()).await.is_err());
    }

    /// With a witness, a standby takes over once the active gateway is silent, not before, and the old box stops.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_witness_lets_the_standby_replace_a_dead_gateway() {
        let _ = rustls_graviola::default_provider().install_default();
        let tmp = tempfile::tempdir().unwrap();
        let (a, b) = (tmp.path().join("a"), tmp.path().join("b"));
        let identity = crate::tls::Identity::load(None, None, &[]).unwrap();
        let cert_file = tmp.path().join("cert.pem");
        let der = aether_core::b64::encode(&identity.certificate().leaf());
        std::fs::write(&cert_file, format!("-----BEGIN CERTIFICATE-----\n{der}\n-----END CERTIFICATE-----\n")).unwrap();
        let tls = tokio_rustls::TlsAcceptor::from(crate::tls::server_config(&identity, &[b"http/1.1"]).unwrap());
        let listen = |router: Router| {
            let listener = crate::net::bind("127.0.0.1:0".parse().unwrap()).unwrap();
            let origin = format!("https://{}", listener.local_addr().unwrap());
            let (stop, stopped) = watch::channel(false);
            let limits = crate::net::Limits::default();
            let serve =
                crate::net::serve(listener, tls.clone(), Arc::new(App(router)), limits, stopped, Duration::ZERO);
            (origin, stop, tokio::spawn(serve))
        };

        let secret = aether_core::b64::encode(&[7; 32]);
        let mut router = Router::new();
        Arc::new(crate::witness::Witness::open(tmp.path().join("lease")).unwrap()).routes(&mut router, secret.clone());
        let (witness_url, _w, _) = listen(router);
        let cfg = |dir: &Path, role: &str, peer: &str| {
            crate::config::load_from(|k| match k {
                "AETHER_DATA_DIR" => dir.to_string_lossy().into_owned(),
                "AETHER_ROLE" => role.into(),
                "AETHER_REPLICATION_PEER" => peer.into(),
                "AETHER_REPLICATION_SECRET" => secret.clone(),
                "AETHER_REPLICATION_CA" => cert_file.to_string_lossy().into_owned(),
                "AETHER_WITNESS" => witness_url.clone(),
                "AETHER_DB_MIN_FREE_MIB" => "0".into(),
                _ => String::new(),
            })
            .unwrap()
        };

        // The standby's address comes first so that the active box can be told it.
        let progress = Arc::new(Progress::default());
        let mut cfg_b = cfg(&b, "standby", "https://127.0.0.1:1");
        let mut router = Router::new();
        standby_routes(&mut router, cfg_b.replication.as_ref().unwrap(), progress.clone());
        let (b_url, _b, _) = listen(router);
        let mut cfg_a = cfg(&a, "gateway", &b_url);
        crate::secrets::persist_generated(&mut cfg_a).unwrap();
        let svc = crate::services::build(&cfg_a, Clock::system()).unwrap();

        let (stop, stopped) = watch::channel(false);
        let repl = cfg_a.replication.as_ref().unwrap();
        let source = Source::new(svc.store.clone(), svc.blobs.clone(), &cfg_a, repl, 0, stopped.clone());
        let mut router = Router::new();
        source.routes(&mut router);
        let listener = crate::net::bind("127.0.0.1:0".parse().unwrap()).unwrap();
        cfg_b.replication.as_mut().unwrap().peer = format!("https://{}", listener.local_addr().unwrap());
        let limits = crate::net::Limits::default();
        let server = tokio::spawn(crate::net::serve(
            listener,
            tls.clone(),
            Arc::new(App(router)),
            limits,
            stopped,
            Duration::ZERO,
        ));

        let (peer_a, witness_a) = (Peer::new(repl).unwrap(), Peer::witness(repl).unwrap().unwrap());
        let id_a = box_id(&a).unwrap();
        let claimed = claim_before_start(&cfg_a, &peer_a, &witness_a, &id_a, 0).await.unwrap();
        assert_eq!(claimed, State::Active(0));
        let holding = tokio::spawn(hold(peer_a.clone(), witness_a.clone(), id_a.clone(), 0));

        let peer_b = Peer::new(cfg_b.replication.as_ref().unwrap()).unwrap();
        let (cfg_f, p) = (cfg_b.clone(), progress.clone());
        let follower = tokio::spawn(async move { follow(&cfg_f, &peer_b, &p).await });
        eventually("the copy", || progress.connected.load(Ordering::Relaxed)).await;
        tokio::time::sleep(crate::witness::TTL).await;
        assert!(!follower.is_finished() && !holding.is_finished(), "nothing changes while the active box is well");

        // The active box dies.
        holding.abort();
        let died = std::time::Instant::now();
        let _ = stop.send(true);
        server.await.unwrap();
        let term = follower.await.unwrap().unwrap();
        assert!(died.elapsed() >= crate::witness::TTL - RENEW, "not before its lease ran out");
        assert_eq!(state(&cfg_b), Ok(State::Active(term)));

        // It comes back, and may not serve: the witness names the other box.
        let lost = hold(peer_a, witness_a.clone(), id_a.clone(), 0).await;
        assert_eq!(lost, Lost::TakenOver);
        let back = claim_before_start(&cfg_a, &Peer::new(repl).unwrap(), &witness_a, &id_a, 0).await.unwrap();
        assert_eq!(back, State::Standby);
    }
}
