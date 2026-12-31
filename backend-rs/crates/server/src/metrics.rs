//! `GET /metrics` in the Prometheus text format (`AETHER_METRICS_ADDR`, off by default), on its own plain-HTTP
//! listener so a scraper on the box (or over a VPN) needs no client certificate and no public exposure.
//!
//! Every value is read from counters the services already keep, so a scrape costs a few atomic loads and two small
//! `/proc` reads; nothing is aggregated on the request path.

use crate::backup;
use crate::services::PushWaker;
use aether_store::Store;
use http_body_util::Full;
use hyper::body::{Bytes, Incoming};
use hyper::server::conn::http1;
use hyper::service::service_fn;
use hyper_util::rt::{TokioIo, TokioTimer};
use std::convert::Infallible;
use std::fmt::Write as _;
use std::net::SocketAddr;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant};
use tokio::sync::watch;

/// Connection counters of one listener.
#[derive(Debug, Default)]
pub struct ConnGauge {
    open: AtomicU64,
    accepted: AtomicU64,
    refused: AtomicU64,
    refused_network: AtomicU64,
    handshake_failures: AtomicU64,
}

/// Holds one open connection in the gauge; dropping it closes it.
pub struct Open(Arc<ConnGauge>);

impl Drop for Open {
    fn drop(&mut self) {
        self.0.open.fetch_sub(1, Ordering::Relaxed);
    }
}

impl ConnGauge {
    /// Counts an accepted connection, open until the returned guard drops.
    pub fn open(self: &Arc<Self>) -> Open {
        self.accepted.fetch_add(1, Ordering::Relaxed);
        self.open.fetch_add(1, Ordering::Relaxed);
        Open(self.clone())
    }

    /// Counts a connection turned away at the connection limit.
    pub fn refused(&self) {
        self.refused.fetch_add(1, Ordering::Relaxed);
    }

    /// Counts a connection turned away because its network already held its share.
    pub fn refused_network(&self) {
        self.refused_network.fetch_add(1, Ordering::Relaxed);
    }

    /// Counts a TLS handshake that failed or timed out.
    pub fn handshake_failed(&self) {
        self.handshake_failures.fetch_add(1, Ordering::Relaxed);
    }

    /// Current open connections tracked by this gauge.
    pub fn open_count(&self) -> u64 {
        self.open.load(Ordering::Relaxed)
    }

    /// Total connections accepted since process start.
    pub fn accepted_count(&self) -> u64 {
        self.accepted.load(Ordering::Relaxed)
    }
}

/// Where the numbers come from.
pub struct Sources {
    /// `None` on a TURN-only node.
    pub gateway: Option<Gateway>,
    pub turn: Option<aether_turn::TurnHandle>,
    pub backup: Option<Arc<backup::Status>>,
    /// With a second box (`AETHER_REPLICATION_PEER`).
    pub replication: Option<Replication>,
    /// The TLS certificate being served.
    pub certificate: Option<Arc<crate::tls::Certificate>>,
    /// Laptop standby wake-lock and battery telemetry.
    pub power: Option<Arc<crate::power::PowerStatus>>,
    /// Active peer connections across TCP, QUIC, and Stealth listeners.
    pub peers: Option<Arc<crate::telemetry::PeerRegistry>>,
    /// Active stealth call router (ultra-low-bandwidth voice/video/semantic frames).
    pub stealth_calls: Option<Arc<crate::call_router::EphemeralCallRouter>>,
    pub started: Instant,
}

/// Operator actions wired into the local dashboard HTTP listener.
#[derive(Clone, Default)]
pub struct DashboardControl {
    pub shutdown_tx: Option<watch::Sender<bool>>,
    pub restore_power: Option<Arc<dyn Fn() -> bool + Send + Sync>>,
}

/// This box's side of the pair.
pub enum Replication {
    Active(Arc<crate::replication::Source>),
    Standby(Arc<crate::replication::Progress>),
}

/// The gateway's own counters.
pub struct Gateway {
    pub store: Store,
    pub relay: Arc<aether_relay::Relay>,
    pub push: Arc<PushWaker>,
    pub tcp: Arc<ConnGauge>,
    pub quic: Option<Arc<ConnGauge>>,
}

struct Out(String);

impl Out {
    fn metric(&mut self, name: &str, kind: &str, help: &str, value: impl std::fmt::Display) {
        let _ = writeln!(self.0, "# HELP {name} {help}\n# TYPE {name} {kind}\n{name} {value}");
    }

    fn labelled(&mut self, name: &str, kind: &str, help: &str, values: &[(&str, u64)]) {
        let _ = writeln!(self.0, "# HELP {name} {help}\n# TYPE {name} {kind}");
        for (label, v) in values {
            let _ = writeln!(self.0, "{name}{{{label}}} {v}");
        }
    }
}

impl Sources {
    /// The exposition text.
    pub fn render(&self) -> String {
        let mut o = Out(String::with_capacity(4096));
        o.metric(
            "aether_uptime_seconds",
            "gauge",
            "Seconds since the gateway started.",
            self.started.elapsed().as_secs(),
        );
        if let Some(expiry) = self.certificate.as_ref().and_then(|c| c.expires_at()) {
            o.metric(
                "aether_tls_certificate_expiry_timestamp_seconds",
                "gauge",
                "Unix time at which the served certificate expires.",
                expiry,
            );
        }
        match &self.replication {
            Some(Replication::Active(s)) => o.metric(
                "aether_replication_followers",
                "gauge",
                "Standbys attached to this active gateway.",
                s.followers.load(Ordering::Relaxed),
            ),
            Some(Replication::Standby(p)) => {
                o.metric(
                    "aether_replication_connected",
                    "gauge",
                    "1 while this standby's copy follows the active gateway.",
                    u8::from(p.connected.load(Ordering::Relaxed)),
                );
                let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH);
                let last = p.last_frame.load(Ordering::Relaxed);
                o.metric(
                    "aether_replication_last_frame_seconds",
                    "gauge",
                    "Seconds since the active gateway last sent anything (a keep-alive comes every 5).",
                    now.map_or(0, |d| d.as_secs() as i64 - last),
                );
            }
            None => {}
        }
        if let Some(p) = process() {
            o.metric("process_resident_memory_bytes", "gauge", "Resident set size.", p.rss_bytes);
            o.metric("process_resident_memory_peak_bytes", "gauge", "Peak resident set size.", p.hwm_bytes);
            o.metric(
                "process_cpu_seconds_total",
                "counter",
                "User and system CPU time.",
                format!("{:.2}", p.cpu_seconds),
            );
            o.metric("process_threads", "gauge", "Operating-system threads.", p.threads);
        }

        if let Some(g) = &self.gateway {
            g.render(&mut o);
        }

        if let Some(t) = &self.turn {
            let t = t.stats();
            o.metric("aether_turn_allocations", "gauge", "Live TURN allocations.", t.allocations);
            o.metric("aether_turn_allocations_total", "counter", "TURN allocations created.", t.allocations_created);
            o.metric("aether_turn_relayed_bytes_total", "counter", "Bytes relayed by TURN.", t.bytes_relayed);
            o.metric("aether_turn_relayed_packets_total", "counter", "Packets relayed by TURN.", t.packets_relayed);
            o.metric("aether_turn_dropped_packets_total", "counter", "Packets TURN dropped.", t.packets_dropped);
            o.metric(
                "aether_turn_auth_failures_total",
                "counter",
                "TURN requests rejected by authentication.",
                t.auth_failures,
            );
        }

        if let Some(b) = &self.backup {
            o.metric(
                "aether_backup_last_success_timestamp_seconds",
                "gauge",
                "Unix time of the last successful backup (0 = none yet).",
                b.last_success.load(Ordering::Relaxed),
            );
            o.metric(
                "aether_backup_last_duration_seconds",
                "gauge",
                "Duration of the last successful backup.",
                format!("{:.3}", b.last_duration_ms.load(Ordering::Relaxed) as f64 / 1000.0),
            );
            o.metric("aether_backup_failures_total", "counter", "Failed backups.", b.failures.load(Ordering::Relaxed));
        }

        if let Some(pw) = &self.power {
            o.metric(
                "aether_power_wake_lock_active",
                "gauge",
                "1 while the OS sleep/standby wake lock is held.",
                u8::from(pw.wake_lock_active()),
            );
            o.metric("aether_power_on_ac", "gauge", "1 on AC power, 0 on battery, -1 when unknown.", pw.on_ac());
            o.metric(
                "aether_power_battery_percent",
                "gauge",
                "Battery charge percentage (0-100), or -1 when absent/unknown.",
                pw.battery_pct(),
            );
            o.metric(
                "aether_power_suspend_recoveries_total",
                "counter",
                "Forced OS suspend/resume jumps detected and recovered.",
                pw.suspend_recoveries(),
            );
            o.metric(
                "aether_power_battery_shutdowns_total",
                "counter",
                "Graceful shutdowns triggered by the low-battery or thermal guard.",
                pw.battery_shutdowns(),
            );
        }
        o.0
    }
}

impl Gateway {
    fn render(&self, o: &mut Out) {
        let gauges =
            [("transport=\"tcp\"", &self.tcp)].into_iter().chain(self.quic.as_ref().map(|q| ("transport=\"quic\"", q)));
        let gauges: Vec<_> = gauges.collect();
        let pick = |f: fn(&ConnGauge) -> &AtomicU64| -> Vec<(&str, u64)> {
            gauges.iter().map(|(l, g)| (*l, f(g).load(Ordering::Relaxed))).collect()
        };
        o.labelled("aether_connections_open", "gauge", "Client connections open.", &pick(|g| &g.open));
        o.labelled(
            "aether_connections_accepted_total",
            "counter",
            "Client connections accepted.",
            &pick(|g| &g.accepted),
        );
        o.labelled(
            "aether_connections_refused_total",
            "counter",
            "Connections refused at the limit.",
            &pick(|g| &g.refused),
        );
        o.labelled(
            "aether_connections_refused_network_total",
            "counter",
            "Connections refused because their network (IPv4 address or IPv6 /64) held AETHER_MAX_CONNECTIONS_PER_NETWORK.",
            &pick(|g| &g.refused_network),
        );
        o.labelled(
            "aether_tls_handshake_failures_total",
            "counter",
            "TLS handshakes that failed or timed out.",
            &pick(|g| &g.handshake_failures),
        );
        o.metric("aether_relay_sessions", "gauge", "Relay sessions running.", self.relay.online());
        o.metric(
            "aether_relay_rate_limited_total",
            "counter",
            "Frames refused because a device's send budget was spent.",
            self.relay.rate_limited(),
        );

        let s = self.store.stats();
        o.metric("aether_store_commits_total", "counter", "Write transactions committed.", s.commits);
        o.metric("aether_store_operations_total", "counter", "Write operations applied.", s.ops);
        o.metric("aether_store_queue_depth", "gauge", "Writes waiting for the writer thread.", s.queue_depth);
        o.metric("aether_store_file_bytes", "gauge", "Database file size.", s.file_bytes);
        o.metric(
            "aether_store_mailbox_full_total",
            "counter",
            "Envelopes refused because the recipient device's mailbox was full.",
            s.mailbox_full,
        );
        o.metric(
            "aether_store_space_low",
            "gauge",
            "1 while free disk space is below AETHER_DB_MIN_FREE_MIB and growing writes are refused.",
            u8::from(self.store.space_low()),
        );
        o.metric(
            "aether_store_poisoned",
            "gauge",
            "1 after a database I/O failure; the gateway restarts itself.",
            u8::from(self.store.poisoned()),
        );

        let p = self.push.stats();
        o.labelled(
            "aether_push_wakeups_total",
            "counter",
            "Push wake-ups by outcome.",
            &[
                ("outcome=\"requested\"", p.requested),
                ("outcome=\"coalesced\"", p.coalesced),
                ("outcome=\"delivered\"", p.delivered),
                ("outcome=\"gone\"", p.gone),
                ("outcome=\"retried\"", p.retried),
                ("outcome=\"failed\"", p.failed),
                ("outcome=\"dropped\"", p.dropped),
                ("outcome=\"unsupported\"", p.unsupported),
            ],
        );
        o.metric("aether_push_queue_depth", "gauge", "Wake-ups queued.", p.queued);
    }
}

struct Process {
    rss_bytes: u64,
    hwm_bytes: u64,
    threads: u64,
    cpu_seconds: f64,
}

/// Current process resident memory in bytes (Linux `/proc/self/status`, or `0` elsewhere).
pub fn resident_memory_bytes() -> u64 {
    process().map_or(0, |p| p.rss_bytes)
}

/// `/proc/self/status` and `/proc/self/stat` (Linux; `None` elsewhere).
fn process() -> Option<Process> {
    let status = std::fs::read_to_string("/proc/self/status").ok()?;
    let field = |name: &str| -> Option<u64> {
        status.lines().find_map(|l| l.strip_prefix(name)).and_then(|v| v.split_whitespace().next()?.parse().ok())
    };
    let stat = std::fs::read_to_string("/proc/self/stat").ok()?;
    // Fields after the parenthesised command name; utime and stime are the 14th and 15th, in USER_HZ (100) ticks.
    let rest = &stat[stat.rfind(')')? + 2..];
    let mut f = rest.split_whitespace().skip(11);
    let ticks = f.next()?.parse::<u64>().ok()? + f.next()?.parse::<u64>().ok()?;
    Some(Process {
        rss_bytes: field("VmRSS:")? * 1024,
        hwm_bytes: field("VmHWM:")? * 1024,
        threads: field("Threads:")?,
        cpu_seconds: ticks as f64 / 100.0,
    })
}

fn generate_action_token() -> String {
    let mut bytes = [0u8; 16];
    let _ = graviola::random::fill(&mut bytes);
    let mut hex = String::with_capacity(32);
    for b in bytes {
        let _ = write!(hex, "{b:02x}");
    }
    hex
}

fn token_matches(req: &hyper::Request<Incoming>, expected: &str) -> bool {
    use subtle::ConstantTimeEq as _;
    req.headers()
        .get("x-aether-token")
        .and_then(|v| v.to_str().ok())
        .is_some_and(|got| got.as_bytes().ct_eq(expected.as_bytes()).into())
}

async fn handle_request(
    req: hyper::Request<Incoming>,
    sources: &Sources,
    control: &DashboardControl,
    token: &str,
) -> hyper::Response<Full<Bytes>> {
    use http_body_util::{BodyExt as _, Limited};

    let method = req.method().clone();
    let path = req.uri().path().to_owned();
    let build = match (method, path.as_str()) {
        (http::Method::GET, "/metrics") => hyper::Response::builder()
            .header(http::header::CONTENT_TYPE, "text/plain; version=0.0.4; charset=utf-8")
            .body(Full::new(Bytes::from(sources.render()))),
        (http::Method::GET, "/" | "/dashboard") => hyper::Response::builder()
            .header(http::header::CONTENT_TYPE, "text/html; charset=utf-8")
            .header(http::header::CACHE_CONTROL, "no-store")
            .body(Full::new(Bytes::from(crate::dashboard::render_html(token)))),
        (http::Method::GET, "/api/dashboard") => {
            let snap = crate::dashboard::build_snapshot(sources);
            match serde_json::to_vec(&snap) {
                Ok(body) => hyper::Response::builder()
                    .header(http::header::CONTENT_TYPE, "application/json; charset=utf-8")
                    .header(http::header::CACHE_CONTROL, "no-store")
                    .body(Full::new(Bytes::from(body))),
                Err(_) => hyper::Response::builder()
                    .status(http::StatusCode::INTERNAL_SERVER_ERROR)
                    .body(Full::new(Bytes::new())),
            }
        }
        (http::Method::POST, "/api/kick") => {
            if !token_matches(&req, token) {
                hyper::Response::builder().status(http::StatusCode::FORBIDDEN).body(Full::new(Bytes::new()))
            } else {
                let collected = Limited::new(req.into_body(), 4096).collect().await.ok().map(|b| b.to_bytes());
                let parsed = collected.and_then(|b| serde_json::from_slice::<crate::dashboard::KickRequest>(&b).ok());
                let status = match parsed {
                    Some(k) if crate::dashboard::handle_kick(sources, &k) => http::StatusCode::OK,
                    Some(_) => http::StatusCode::NOT_FOUND,
                    None => http::StatusCode::BAD_REQUEST,
                };
                hyper::Response::builder().status(status).body(Full::new(Bytes::new()))
            }
        }
        (http::Method::POST, "/api/restore-power") => {
            if !token_matches(&req, token) {
                hyper::Response::builder().status(http::StatusCode::FORBIDDEN).body(Full::new(Bytes::new()))
            } else if let Some(restore) = &control.restore_power {
                let ok = restore();
                let status = if ok { http::StatusCode::OK } else { http::StatusCode::NOT_IMPLEMENTED };
                hyper::Response::builder().status(status).body(Full::new(Bytes::new()))
            } else {
                hyper::Response::builder().status(http::StatusCode::NOT_IMPLEMENTED).body(Full::new(Bytes::new()))
            }
        }
        (http::Method::POST, "/api/internet") => {
            if !token_matches(&req, token) {
                hyper::Response::builder().status(http::StatusCode::FORBIDDEN).body(Full::new(Bytes::new()))
            } else {
                let collected = Limited::new(req.into_body(), 256).collect().await.ok().map(|b| b.to_bytes());
                let wanted =
                    collected.and_then(|b| serde_json::from_slice::<serde_json::Value>(&b).ok()?["on"].as_bool());
                let status = match wanted {
                    Some(on) if crate::internet::switch(on) => http::StatusCode::OK,
                    Some(_) => http::StatusCode::NOT_IMPLEMENTED,
                    None => http::StatusCode::BAD_REQUEST,
                };
                hyper::Response::builder().status(status).body(Full::new(Bytes::new()))
            }
        }
        (http::Method::POST, "/api/public-certificate") => {
            if !token_matches(&req, token) {
                hyper::Response::builder().status(http::StatusCode::FORBIDDEN).body(Full::new(Bytes::new()))
            } else {
                let collected = Limited::new(req.into_body(), 256).collect().await.ok().map(|b| b.to_bytes());
                let wanted =
                    collected.and_then(|b| serde_json::from_slice::<serde_json::Value>(&b).ok()?["on"].as_bool());
                let status = match wanted {
                    Some(on) if crate::acme::switch(on) => http::StatusCode::OK,
                    Some(_) => http::StatusCode::NOT_IMPLEMENTED,
                    None => http::StatusCode::BAD_REQUEST,
                };
                hyper::Response::builder().status(status).body(Full::new(Bytes::new()))
            }
        }
        (http::Method::POST, "/api/tor") => {
            if !token_matches(&req, token) {
                hyper::Response::builder().status(http::StatusCode::FORBIDDEN).body(Full::new(Bytes::new()))
            } else {
                let collected = Limited::new(req.into_body(), 256).collect().await.ok().map(|b| b.to_bytes());
                let wanted =
                    collected.and_then(|b| serde_json::from_slice::<serde_json::Value>(&b).ok()?["on"].as_bool());
                let status = match wanted {
                    Some(on) if crate::tor::switch(on) => http::StatusCode::OK,
                    Some(_) => http::StatusCode::NOT_IMPLEMENTED,
                    None => http::StatusCode::BAD_REQUEST,
                };
                hyper::Response::builder().status(status).body(Full::new(Bytes::new()))
            }
        }
        (http::Method::POST, "/api/shutdown") => {
            if !token_matches(&req, token) {
                hyper::Response::builder().status(http::StatusCode::FORBIDDEN).body(Full::new(Bytes::new()))
            } else if let Some(tx) = &control.shutdown_tx {
                let _ = tx.send(true);
                hyper::Response::builder().status(http::StatusCode::OK).body(Full::new(Bytes::new()))
            } else {
                hyper::Response::builder().status(http::StatusCode::NOT_IMPLEMENTED).body(Full::new(Bytes::new()))
            }
        }
        _ => hyper::Response::builder().status(http::StatusCode::NOT_FOUND).body(Full::new(Bytes::new())),
    };
    build.unwrap_or_default()
}

/// Serves `GET /metrics` and the live operator dashboard (`GET /`) on `addr` until `shutdown` flips to true.
#[allow(dead_code)]
pub async fn serve(addr: SocketAddr, sources: Arc<Sources>, shutdown: watch::Receiver<bool>) -> std::io::Result<()> {
    serve_with_control(addr, sources, DashboardControl::default(), None, shutdown).await
}

/// Serves `/metrics` and the live Pure-Persian operator dashboard with operator action callbacks.
pub async fn serve_with_control(
    addr: SocketAddr,
    sources: Arc<Sources>,
    control: DashboardControl,
    on_bound: Option<Box<dyn FnOnce(SocketAddr) + Send>>,
    mut shutdown: watch::Receiver<bool>,
) -> std::io::Result<()> {
    let listener = tokio::net::TcpListener::bind(addr).await?;
    let local_addr = listener.local_addr()?;
    if !addr.ip().is_loopback() {
        tracing::warn!(%addr, "metrics/dashboard listen on a non-loopback address: firewall it, it has no user auth");
    }
    tracing::info!(addr = %local_addr, "metrics & operator dashboard listening");
    if let Some(cb) = on_bound {
        cb(local_addr);
    }
    let action_token: Arc<str> = generate_action_token().into();
    let control = Arc::new(control);
    loop {
        let (tcp, _) = tokio::select! {
            r = listener.accept() => match r {
                Ok(v) => v,
                Err(_) => {
                    tokio::time::sleep(Duration::from_millis(50)).await;
                    continue;
                }
            },
            _ = shutdown.changed() => return Ok(()),
        };
        let sources = sources.clone();
        let control = control.clone();
        let action_token = action_token.clone();
        tokio::spawn(async move {
            let service = service_fn(move |req: hyper::Request<Incoming>| {
                let sources = sources.clone();
                let control = control.clone();
                let action_token = action_token.clone();
                async move { Ok::<_, Infallible>(handle_request(req, &sources, &control, &action_token).await) }
            });
            let conn = http1::Builder::new()
                .timer(TokioTimer::new())
                .header_read_timeout(Duration::from_secs(10))
                .serve_connection(TokioIo::new(tcp), service);
            let _ = tokio::time::timeout(Duration::from_secs(30), conn).await;
        });
    }
}

#[cfg(test)]
mod tests {
    #![allow(clippy::unwrap_used)]

    use super::*;

    #[test]
    fn gauges_track_open_connections() {
        let g = Arc::new(ConnGauge::default());
        let a = g.open();
        let b = g.open();
        g.refused();
        g.refused_network();
        drop(a);
        assert_eq!(g.open.load(Ordering::Relaxed), 1);
        assert_eq!(g.accepted.load(Ordering::Relaxed), 2);
        assert_eq!(g.refused.load(Ordering::Relaxed), 1);
        assert_eq!(g.refused_network.load(Ordering::Relaxed), 1);
        drop(b);
        assert_eq!(g.open.load(Ordering::Relaxed), 0);
    }

    #[test]
    fn process_figures_come_from_proc() {
        if cfg!(target_os = "linux") {
            let p = process().unwrap();
            assert!(p.rss_bytes > 0 && p.hwm_bytes >= p.rss_bytes && p.threads >= 1 && p.cpu_seconds >= 0.0);
        }
    }

    #[test]
    fn power_metrics_render_cleanly() {
        let power = Arc::new(crate::power::PowerStatus::default());
        let sources = Sources {
            gateway: None,
            turn: None,
            backup: None,
            replication: None,
            certificate: None,
            power: Some(power),
            peers: None,
            stealth_calls: None,
            started: Instant::now(),
        };
        let text = sources.render();
        assert!(text.contains("aether_power_wake_lock_active 0\n"));
        assert!(text.contains("aether_power_on_ac -1\n"));
        assert!(text.contains("aether_power_battery_percent -1\n"));
        assert!(text.contains("aether_power_suspend_recoveries_total 0\n"));
        assert!(text.contains("aether_power_battery_shutdowns_total 0\n"));
    }
}
