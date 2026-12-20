//! The wake-up scheduler: a bounded queue drained by a small fixed pool of worker tasks, with per-device
//! coalescing, retries with jittered exponential backoff, and a callback for endpoints that are gone.
//!
//! Per device (user, device id) the pusher keeps at most one entry, in one of four phases:
//!
//! ```text
//!   wake() ──► Queued ──take──► InFlight ──Delivered/Failed──► Cooling(until = now + window) ──expiry──► (removed)
//!                ▲                 │  └──Retry (≤ max_retries)──► Waiting(due) ──due──► Queued        │
//!                │                 └──EndpointGone──► (removed, on_gone)                               │
//!                └────────────── a wake() merged while InFlight/Cooling ("pending") ◄─────────────────┘
//! ```
//!
//! So the first wake-up goes out at once, every request inside the window is merged, and one trailing wake-up is
//! sent when the window ends if anything was merged after the previous send started (a message that arrived after
//! the device fetched its mailbox still wakes it). Retries and trailing wake-ups also merge further requests.
//!
//! Cost: `wake()` takes one short mutex section (a hash lookup, at most one queue push) and never awaits. Memory
//! is bounded by `queue_capacity` (drop-oldest) and `max_tracked` devices. The workers are `workers` tasks, each
//! running up to `sends_per_worker` sends concurrently (FCM multiplexes them over one HTTP/2 connection); idle
//! workers sleep until the next timer or a new request.

use crate::endpoint::{PushEndpoint, PushKind};
use crate::error::PushError;
use crate::transport::{Outcome, PushTransport};
use aether_core::{Clock, Ulid};
use futures_util::StreamExt;
use futures_util::stream::FuturesUnordered;
use std::cmp::Reverse;
use std::collections::{BinaryHeap, HashMap, VecDeque};
use std::fmt;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Duration;
use tokio::sync::Notify;
use tokio::task::JoinHandle;
use tracing::{debug, info};

/// Called with `(user, device)` when a device's endpoint is permanently gone, so the server can clear it. Runs on a
/// worker task: it must not block or panic (enqueue the store write instead).
pub type OnGone = Box<dyn Fn(Ulid, u8) + Send + Sync>;

/// Scheduler settings.
#[derive(Debug, Clone)]
pub struct PusherConfig {
    /// Wake-ups waiting for a worker; when full the oldest waiting one is dropped (default 4096).
    pub queue_capacity: usize,
    /// Worker tasks (default 2).
    pub workers: usize,
    /// Concurrent sends per worker (default 8).
    pub sends_per_worker: usize,
    /// At most one wake-up per device per window; requests inside it are merged (default 20 s).
    pub coalesce_window: Duration,
    /// Retries after the first attempt for transient failures (default 3).
    pub max_retries: u32,
    /// First retry delay; doubles per retry, with "equal jitter" (half fixed, half random) (default 1 s).
    pub backoff_base: Duration,
    /// Ceiling of the computed backoff (default 60 s).
    pub backoff_max: Duration,
    /// Ceiling applied to a server's `Retry-After` (default 5 min).
    pub max_retry_after: Duration,
    /// Devices tracked at once (queued, in flight, waiting to retry or inside their window); requests for further
    /// devices are dropped and counted (default 65 536).
    pub max_tracked: usize,
    /// Safety bound on one send, on top of the transport's own timeouts (default 30 s); exceeding it is a retry.
    pub send_timeout: Duration,
}

impl Default for PusherConfig {
    fn default() -> Self {
        PusherConfig {
            queue_capacity: 4096,
            workers: 2,
            sends_per_worker: 8,
            coalesce_window: Duration::from_secs(20),
            max_retries: 3,
            backoff_base: Duration::from_secs(1),
            backoff_max: Duration::from_secs(60),
            max_retry_after: Duration::from_secs(300),
            max_tracked: 65_536,
            send_timeout: Duration::from_secs(30),
        }
    }
}

/// The transport for each push kind; a kind without one is counted as `unsupported` and never queued.
#[derive(Clone, Default)]
pub struct Transports {
    /// Firebase Cloud Messaging.
    pub fcm: Option<Arc<dyn PushTransport>>,
    /// UnifiedPush.
    pub unifiedpush: Option<Arc<dyn PushTransport>>,
}

impl Transports {
    fn get(&self, kind: PushKind) -> Option<&Arc<dyn PushTransport>> {
        match kind {
            PushKind::Fcm => self.fcm.as_ref(),
            PushKind::UnifiedPush => self.unifiedpush.as_ref(),
        }
    }
}

impl fmt::Debug for Transports {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Transports")
            .field("fcm", &self.fcm.is_some())
            .field("unifiedpush", &self.unifiedpush.is_some())
            .finish()
    }
}

/// Counters since start, and the current load.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct PushStats {
    /// `wake()` calls.
    pub requested: u64,
    /// Requests merged into a wake-up that was already queued, in flight, waiting to retry or inside its window.
    pub coalesced: u64,
    /// Wake-ups dropped because the queue or the device table was full.
    pub dropped: u64,
    /// Requests for a push kind with no configured transport.
    pub unsupported: u64,
    /// Send attempts started (first attempts and retries).
    pub attempts: u64,
    /// Wake-ups the push service accepted.
    pub delivered: u64,
    /// Endpoints reported gone (and handed to the callback).
    pub gone: u64,
    /// Retries scheduled.
    pub retried: u64,
    /// Wake-ups abandoned: permanent failures and exhausted retries.
    pub failed: u64,
    /// Current queue depth.
    pub queued: usize,
    /// Devices currently tracked.
    pub tracked: usize,
}

#[derive(Default)]
struct Counters {
    requested: AtomicU64,
    coalesced: AtomicU64,
    dropped: AtomicU64,
    unsupported: AtomicU64,
    attempts: AtomicU64,
    delivered: AtomicU64,
    gone: AtomicU64,
    retried: AtomicU64,
    failed: AtomicU64,
}

fn inc(c: &AtomicU64) {
    c.fetch_add(1, Ordering::Relaxed);
}

fn ms(d: Duration) -> i64 {
    i64::try_from(d.as_millis()).unwrap_or(i64::MAX)
}

/// Normalised configuration in the units the scheduler works with.
struct Limits {
    capacity: usize,
    workers: usize,
    sends_per_worker: usize,
    window_ms: i64,
    max_retries: u32,
    backoff_base_ms: u64,
    backoff_max_ms: u64,
    max_retry_after_ms: i64,
    max_tracked: usize,
    send_timeout: Duration,
    /// No deadline is ever further away than this; one that is (the wall clock stepped back) is treated as due.
    horizon_ms: i64,
}

impl Limits {
    fn new(cfg: &PusherConfig) -> Limits {
        let window_ms = ms(cfg.coalesce_window);
        let backoff_max_ms = u64::try_from(ms(cfg.backoff_max).max(1)).unwrap_or(1);
        let max_retry_after_ms = ms(cfg.max_retry_after);
        let horizon_ms = window_ms
            .max(i64::try_from(backoff_max_ms).unwrap_or(i64::MAX))
            .max(max_retry_after_ms)
            .saturating_add(1000);
        Limits {
            capacity: cfg.queue_capacity.max(1),
            workers: cfg.workers.clamp(1, 64),
            sends_per_worker: cfg.sends_per_worker.clamp(1, 1024),
            window_ms,
            max_retries: cfg.max_retries.min(16),
            backoff_base_ms: u64::try_from(ms(cfg.backoff_base).max(1)).unwrap_or(1),
            backoff_max_ms,
            max_retry_after_ms,
            max_tracked: cfg.max_tracked.max(1),
            send_timeout: cfg.send_timeout,
            horizon_ms,
        }
    }

    /// Delay before retry number `retry` (1-based): `base · 2^(retry-1)` capped at `backoff_max`, of which the
    /// upper half is random ("equal jitter").
    fn backoff_ms(&self, retry: u32) -> i64 {
        let exp = self.backoff_base_ms.saturating_mul(1u64 << retry.saturating_sub(1).min(30));
        let d = exp.min(self.backoff_max_ms);
        let half = d / 2;
        i64::try_from(half + aether_core::rand::below(d - half + 1)).unwrap_or(i64::MAX)
    }
}

type Key = (Ulid, u8);

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Phase {
    /// In the ready queue.
    Queued,
    /// A worker is sending.
    InFlight,
    /// Waiting for a retry timer.
    Waiting,
    /// Inside the coalescing window after an attempt; a timer ends it.
    Cooling,
}

struct Entry {
    /// The newest endpoint the server reported for the device.
    endpoint: PushEndpoint,
    /// Identifies the entry's single live queue slot or timer; anything carrying an older ticket is stale.
    ticket: u64,
    phase: Phase,
    /// Retries spent in the current cycle.
    retries: u32,
    /// A request was merged after the current/last send started: a trailing wake-up is owed.
    pending: bool,
}

struct Job {
    key: Key,
    endpoint: PushEndpoint,
    ticket: u64,
}

#[derive(Default)]
struct State {
    devices: HashMap<Key, Entry>,
    queue: VecDeque<(Key, u64)>,
    timers: BinaryHeap<Reverse<(i64, Key, u64)>>,
    next_ticket: u64,
}

enum TimerAction {
    Requeue,
    Expire,
    Stale,
}

impl State {
    fn ticket(&mut self) -> u64 {
        self.next_ticket += 1;
        self.next_ticket
    }

    /// Appends to the ready queue, dropping the oldest live entries while it is full.
    fn push_queue(&mut self, key: Key, ticket: u64, lim: &Limits, c: &Counters) {
        while self.queue.len() >= lim.capacity {
            let Some((old, old_ticket)) = self.queue.pop_front() else { break };
            let live = self.devices.get(&old).is_some_and(|e| e.ticket == old_ticket && e.phase == Phase::Queued);
            if live {
                self.devices.remove(&old);
                inc(&c.dropped);
            }
        }
        self.queue.push_back((key, ticket));
    }

    /// Puts an existing entry back in the ready queue.
    fn requeue(&mut self, key: Key, lim: &Limits, c: &Counters) {
        let ticket = self.ticket();
        if let Some(e) = self.devices.get_mut(&key) {
            e.phase = Phase::Queued;
            e.ticket = ticket;
            self.push_queue(key, ticket, lim, c);
        }
    }

    /// Starts a timer for an existing entry in `phase`.
    fn arm(&mut self, key: Key, phase: Phase, due: i64) {
        let ticket = self.ticket();
        if let Some(e) = self.devices.get_mut(&key) {
            e.phase = phase;
            e.ticket = ticket;
            self.timers.push(Reverse((due, key, ticket)));
        }
    }

    /// Records a request; returns whether a worker should be woken.
    fn request(&mut self, key: Key, endpoint: PushEndpoint, lim: &Limits, c: &Counters) -> bool {
        if let Some(e) = self.devices.get_mut(&key) {
            inc(&c.coalesced);
            if e.endpoint != endpoint {
                e.endpoint = endpoint;
            }
            if matches!(e.phase, Phase::InFlight | Phase::Cooling) {
                e.pending = true;
            }
            return false;
        }
        if self.devices.len() >= lim.max_tracked {
            inc(&c.dropped);
            return false;
        }
        let ticket = self.ticket();
        self.devices.insert(key, Entry { endpoint, ticket, phase: Phase::Queued, retries: 0, pending: false });
        self.push_queue(key, ticket, lim, c);
        true
    }

    /// Forgets a device (it connected and will fetch on its own).
    fn cancel(&mut self, key: Key) -> bool {
        self.devices.remove(&key).is_some()
    }

    /// Handles every timer that is due at `now`.
    fn fire_timers(&mut self, now: i64, lim: &Limits, c: &Counters) {
        while let Some(&Reverse((due, key, ticket))) = self.timers.peek() {
            if due > now && due - now <= lim.horizon_ms {
                break;
            }
            self.timers.pop();
            let action = match self.devices.get_mut(&key) {
                Some(e) if e.ticket == ticket => match e.phase {
                    Phase::Waiting => TimerAction::Requeue,
                    Phase::Cooling if e.pending => {
                        e.pending = false;
                        e.retries = 0;
                        TimerAction::Requeue
                    }
                    Phase::Cooling => TimerAction::Expire,
                    Phase::Queued | Phase::InFlight => TimerAction::Stale,
                },
                _ => TimerAction::Stale,
            };
            match action {
                TimerAction::Requeue => self.requeue(key, lim, c),
                TimerAction::Expire => {
                    self.devices.remove(&key);
                }
                TimerAction::Stale => {}
            }
        }
    }

    /// The next job, or else the earliest timer deadline.
    fn take(&mut self, now: i64, lim: &Limits, c: &Counters) -> Result<Job, Option<i64>> {
        self.fire_timers(now, lim, c);
        while let Some((key, ticket)) = self.queue.pop_front() {
            let Some(e) = self.devices.get_mut(&key) else { continue };
            if e.ticket != ticket || e.phase != Phase::Queued {
                continue;
            }
            e.phase = Phase::InFlight;
            e.pending = false;
            return Ok(Job { key, endpoint: e.endpoint.clone(), ticket });
        }
        Err(self.timers.peek().map(|Reverse((due, _, _))| *due))
    }

    /// Applies a send's outcome; returns whether the endpoint-gone callback must run.
    fn complete(&mut self, job: &Job, outcome: Outcome, now: i64, lim: &Limits, c: &Counters) -> bool {
        let Some(e) = self.devices.get_mut(&job.key) else { return false };
        if e.ticket != job.ticket || e.phase != Phase::InFlight {
            return false;
        }
        let cool_until = now.saturating_add(lim.window_ms);
        match outcome {
            Outcome::Delivered => {
                inc(&c.delivered);
                e.retries = 0;
                self.arm(job.key, Phase::Cooling, cool_until);
                false
            }
            Outcome::Failed => {
                inc(&c.failed);
                e.retries = 0;
                self.arm(job.key, Phase::Cooling, cool_until);
                false
            }
            Outcome::EndpointGone if e.endpoint != job.endpoint => {
                // The device registered a new address while the old one was being tried: use the new one now.
                e.retries = 0;
                self.requeue(job.key, lim, c);
                false
            }
            Outcome::EndpointGone => {
                inc(&c.gone);
                self.devices.remove(&job.key);
                true
            }
            Outcome::Retry { after } if e.retries < lim.max_retries => {
                e.retries += 1;
                e.pending = false;
                let delay = match after {
                    Some(a) => ms(a).min(lim.max_retry_after_ms),
                    None => lim.backoff_ms(e.retries),
                };
                inc(&c.retried);
                self.arm(job.key, Phase::Waiting, now.saturating_add(delay));
                false
            }
            Outcome::Retry { .. } => {
                inc(&c.failed);
                e.retries = 0;
                self.arm(job.key, Phase::Cooling, cool_until);
                false
            }
        }
    }
}

struct Shared {
    lim: Limits,
    transports: Transports,
    on_gone: OnGone,
    clock: Clock,
    state: Mutex<State>,
    notify: Notify,
    counters: Counters,
}

impl Shared {
    fn state(&self) -> MutexGuard<'_, State> {
        // No code path panics while holding the lock; recover the data rather than propagate a poison.
        self.state.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    fn finish(&self, job: Job, outcome: Outcome) {
        let now = self.clock.now_ms();
        let gone = self.state().complete(&job, outcome, now, &self.lim, &self.counters);
        let (user, device) = job.key;
        match outcome {
            Outcome::Delivered => debug!(%user, device, "wake-up delivered"),
            Outcome::EndpointGone if gone => {
                info!(%user, device, kind = %job.endpoint.kind, "push endpoint gone");
                (self.on_gone)(user, device);
            }
            other => debug!(%user, device, outcome = ?other, "wake-up not delivered"),
        }
    }
}

async fn attempt(shared: Arc<Shared>, job: Job) -> (Job, Outcome) {
    let outcome = match shared.transports.get(job.endpoint.kind) {
        Some(t) => tokio::time::timeout(shared.lim.send_timeout, t.send(&job.endpoint))
            .await
            .unwrap_or(Outcome::Retry { after: None }),
        None => Outcome::Failed,
    };
    (job, outcome)
}

async fn sleep_for(d: Option<Duration>) {
    match d {
        Some(d) => tokio::time::sleep(d).await,
        None => std::future::pending().await,
    }
}

async fn worker(shared: Arc<Shared>) {
    let mut inflight = FuturesUnordered::new();
    loop {
        let mut wait = None;
        while inflight.len() < shared.lim.sends_per_worker {
            let now = shared.clock.now_ms();
            let taken = shared.state().take(now, &shared.lim, &shared.counters);
            match taken {
                Ok(job) => {
                    inc(&shared.counters.attempts);
                    inflight.push(attempt(shared.clone(), job));
                }
                Err(due) => {
                    wait = due.map(|due| {
                        let left = due.saturating_sub(now).clamp(0, shared.lim.horizon_ms);
                        Duration::from_millis(u64::try_from(left).unwrap_or(0))
                    });
                    break;
                }
            }
        }
        let room = inflight.len() < shared.lim.sends_per_worker;
        tokio::select! {
            Some((job, outcome)) = inflight.next(), if !inflight.is_empty() => shared.finish(job, outcome),
            () = shared.notify.notified(), if room => {}
            () = sleep_for(wait), if room && wait.is_some() => {}
        }
    }
}

/// The wake-up scheduler. Dropping it stops the workers (in-flight sends are abandoned).
pub struct Pusher {
    shared: Arc<Shared>,
    workers: Vec<JoinHandle<()>>,
}

impl fmt::Debug for Pusher {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Pusher")
            .field("transports", &self.shared.transports)
            .field("workers", &self.workers.len())
            .field("stats", &self.stats())
            .finish()
    }
}

impl Pusher {
    /// Starts the worker tasks on the current Tokio runtime.
    pub fn new(cfg: PusherConfig, transports: Transports, on_gone: OnGone, clock: Clock) -> Result<Pusher, PushError> {
        let runtime = tokio::runtime::Handle::try_current().map_err(|_| PushError::NoRuntime)?;
        let lim = Limits::new(&cfg);
        let shared = Arc::new(Shared {
            lim,
            transports,
            on_gone,
            clock,
            state: Mutex::new(State::default()),
            notify: Notify::new(),
            counters: Counters::default(),
        });
        let workers = (0..shared.lim.workers).map(|_| runtime.spawn(worker(shared.clone()))).collect();
        Ok(Pusher { shared, workers })
    }

    /// Requests a wake-up for `(user, device)` at `endpoint`. Never blocks and never awaits the network: the request
    /// is queued, merged into one already pending for the device, or dropped (and counted) under overload.
    pub fn wake(&self, user: Ulid, device: u8, endpoint: PushEndpoint) {
        let s = &self.shared;
        inc(&s.counters.requested);
        if s.transports.get(endpoint.kind).is_none() {
            inc(&s.counters.unsupported);
            return;
        }
        let queued = s.state().request((user, device), endpoint, &s.lim, &s.counters);
        if queued {
            s.notify.notify_one();
        }
    }

    /// Forgets any queued, retrying or deferred wake-up for the device (call when it connects: it fetches on its own).
    /// A send already in flight completes, but its outcome is ignored.
    pub fn cancel(&self, user: Ulid, device: u8) {
        self.shared.state().cancel((user, device));
    }

    /// Counters and current load.
    pub fn stats(&self) -> PushStats {
        let c = &self.shared.counters;
        let (queued, tracked) = {
            let st = self.shared.state();
            (st.queue.len(), st.devices.len())
        };
        PushStats {
            requested: c.requested.load(Ordering::Relaxed),
            coalesced: c.coalesced.load(Ordering::Relaxed),
            dropped: c.dropped.load(Ordering::Relaxed),
            unsupported: c.unsupported.load(Ordering::Relaxed),
            attempts: c.attempts.load(Ordering::Relaxed),
            delivered: c.delivered.load(Ordering::Relaxed),
            gone: c.gone.load(Ordering::Relaxed),
            retried: c.retried.load(Ordering::Relaxed),
            failed: c.failed.load(Ordering::Relaxed),
            queued,
            tracked,
        }
    }

    /// Makes idle workers re-check their timers now. The workers wake on their own when a deadline passes; this is
    /// for a manually driven [`Clock`] (tests) or after the wall clock was stepped.
    pub fn run_due(&self) {
        self.shared.notify.notify_waiters();
        self.shared.notify.notify_one();
    }
}

impl Drop for Pusher {
    fn drop(&mut self) {
        for w in &self.workers {
            w.abort();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn lim(cfg: PusherConfig) -> Limits {
        Limits::new(&cfg)
    }

    fn key(n: u8) -> Key {
        (Ulid([n; 16]), n)
    }

    fn ep(s: &str) -> PushEndpoint {
        PushEndpoint::fcm(s)
    }

    fn take(st: &mut State, now: i64, l: &Limits, c: &Counters) -> Option<Job> {
        st.take(now, l, c).ok()
    }

    fn load(a: &AtomicU64) -> u64 {
        a.load(Ordering::Relaxed)
    }

    #[test]
    fn leading_send_then_one_trailing_send_per_window() {
        let l = lim(PusherConfig::default());
        let c = Counters::default();
        let mut st = State::default();
        assert!(st.request(key(1), ep("a"), &l, &c));
        assert!(!st.request(key(1), ep("a"), &l, &c), "merged while queued");
        let job = take(&mut st, 0, &l, &c);
        assert!(job.is_some());
        let Some(job) = job else { return };
        assert!(take(&mut st, 0, &l, &c).is_none(), "one send per device");
        assert!(!st.request(key(1), ep("a"), &l, &c), "merged while in flight");
        assert!(!st.complete(&job, Outcome::Delivered, 100, &l, &c));
        assert!(!st.request(key(1), ep("a"), &l, &c), "merged while cooling");
        assert_eq!(st.take(5_000, &l, &c).err(), Some(Some(20_100)), "next deadline is the window end");
        let trailing = take(&mut st, 20_100, &l, &c);
        assert!(trailing.is_some(), "one trailing send at the window end");
        let Some(trailing) = trailing else { return };
        st.complete(&trailing, Outcome::Delivered, 20_200, &l, &c);
        assert!(take(&mut st, 40_200, &l, &c).is_none(), "nothing merged after the trailing send started");
        assert!(st.devices.is_empty(), "the entry expires with its window");
        assert_eq!(load(&c.coalesced), 3);
        assert_eq!(load(&c.delivered), 2);
    }

    #[test]
    fn newest_endpoint_wins_and_gone_needs_the_same_address() {
        let l = lim(PusherConfig::default());
        let c = Counters::default();
        let mut st = State::default();
        st.request(key(1), ep("old"), &l, &c);
        let Some(job) = take(&mut st, 0, &l, &c) else { return };
        st.request(key(1), ep("new"), &l, &c);
        assert!(!st.complete(&job, Outcome::EndpointGone, 1, &l, &c), "the device moved on: no callback");
        let retry = take(&mut st, 1, &l, &c);
        assert_eq!(retry.as_ref().map(|j| j.endpoint.address.as_str()), Some("new"));
        let Some(retry) = retry else { return };
        assert!(st.complete(&retry, Outcome::EndpointGone, 2, &l, &c));
        assert!(st.devices.is_empty());
        assert_eq!(load(&c.gone), 1);
    }

    #[test]
    fn retries_back_off_then_give_up() {
        let l = lim(PusherConfig { backoff_base: Duration::from_millis(100), ..PusherConfig::default() });
        let c = Counters::default();
        let mut st = State::default();
        st.request(key(1), ep("a"), &l, &c);
        let mut now = 0;
        for retry in 1..=3u32 {
            let Some(job) = take(&mut st, now, &l, &c) else { panic!("attempt {retry} missing") };
            st.complete(&job, Outcome::Retry { after: None }, now, &l, &c);
            let due = st.take(now, &l, &c).err().flatten().unwrap_or(-1);
            let full = 100i64 << (retry - 1);
            assert!(due - now >= full / 2 && due - now <= full, "retry {retry}: {} ms", due - now);
            now = due;
        }
        let Some(last) = take(&mut st, now, &l, &c) else { panic!("fourth attempt missing") };
        st.complete(&last, Outcome::Retry { after: None }, now, &l, &c);
        assert_eq!(load(&c.retried), 3);
        assert_eq!(load(&c.failed), 1);
        assert!(take(&mut st, now + 1, &l, &c).is_none(), "abandoned until the window ends");
    }

    #[test]
    fn retry_after_is_honoured_and_clamped() {
        let l = lim(PusherConfig { max_retry_after: Duration::from_secs(60), ..PusherConfig::default() });
        let c = Counters::default();
        let mut st = State::default();
        st.request(key(1), ep("a"), &l, &c);
        let Some(job) = take(&mut st, 0, &l, &c) else { return };
        st.complete(&job, Outcome::Retry { after: Some(Duration::from_secs(7)) }, 0, &l, &c);
        assert_eq!(st.take(0, &l, &c).err(), Some(Some(7_000)));
        let Some(job) = take(&mut st, 7_000, &l, &c) else { panic!("retry missing") };
        st.complete(&job, Outcome::Retry { after: Some(Duration::from_secs(3600)) }, 7_000, &l, &c);
        assert_eq!(st.take(7_000, &l, &c).err(), Some(Some(67_000)));
    }

    #[test]
    fn full_queue_drops_the_oldest() {
        let l = lim(PusherConfig { queue_capacity: 2, ..PusherConfig::default() });
        let c = Counters::default();
        let mut st = State::default();
        for n in 1..=5 {
            st.request(key(n), ep("a"), &l, &c);
        }
        assert_eq!(load(&c.dropped), 3);
        assert_eq!(st.queue.len(), 2);
        assert_eq!(st.devices.len(), 2);
        let order: Vec<u8> = std::iter::from_fn(|| take(&mut st, 0, &l, &c).map(|j| j.key.1)).collect();
        assert_eq!(order, vec![4, 5]);
    }

    #[test]
    fn cancelled_entries_free_their_slot_without_counting_a_drop() {
        let l = lim(PusherConfig { queue_capacity: 1, ..PusherConfig::default() });
        let c = Counters::default();
        let mut st = State::default();
        st.request(key(1), ep("a"), &l, &c);
        assert!(st.cancel(key(1)));
        st.request(key(2), ep("a"), &l, &c);
        assert_eq!(load(&c.dropped), 0);
        assert_eq!(take(&mut st, 0, &l, &c).map(|j| j.key.1), Some(2));
        assert!(!st.cancel(key(9)));
    }

    #[test]
    fn device_table_is_bounded() {
        let l = lim(PusherConfig { max_tracked: 2, ..PusherConfig::default() });
        let c = Counters::default();
        let mut st = State::default();
        for n in 1..=3 {
            st.request(key(n), ep("a"), &l, &c);
        }
        assert_eq!(st.devices.len(), 2);
        assert_eq!(load(&c.dropped), 1);
    }

    #[test]
    fn a_clock_stepped_back_does_not_strand_timers() {
        let l = lim(PusherConfig::default());
        let c = Counters::default();
        let mut st = State::default();
        st.request(key(1), ep("a"), &l, &c);
        let Some(job) = take(&mut st, 1_000_000, &l, &c) else { return };
        st.complete(&job, Outcome::Delivered, 1_000_000, &l, &c);
        st.request(key(1), ep("a"), &l, &c);
        // The wall clock jumps back an hour: the 20 s window must not turn into an hour.
        assert!(take(&mut st, 1_000_000 - 3_600_000, &l, &c).is_some());
    }

    #[test]
    fn backoff_is_bounded_and_jittered() {
        let l = lim(PusherConfig {
            backoff_base: Duration::from_secs(1),
            backoff_max: Duration::from_secs(4),
            ..PusherConfig::default()
        });
        for retry in 1..=10 {
            let full = (1000i64 << (retry - 1).min(2)).min(4000);
            for _ in 0..50 {
                let d = l.backoff_ms(retry);
                assert!(d >= full / 2 && d <= full, "retry {retry}: {d}");
            }
        }
        let distinct: std::collections::HashSet<i64> = (0..50).map(|_| l.backoff_ms(3)).collect();
        assert!(distinct.len() > 1, "jitter");
    }

    #[test]
    fn new_outside_a_runtime_is_an_error_not_a_panic() {
        let r = Pusher::new(PusherConfig::default(), Transports::default(), Box::new(|_, _| {}), Clock::system());
        assert!(matches!(r, Err(PushError::NoRuntime)));
    }
}
