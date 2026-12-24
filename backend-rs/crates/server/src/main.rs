//! `aether-server`: the Aether gateway in one process.
//!
//! Start-up order mirrors the Go gateway (contract 06 §13.6): logging, configuration, storage, routes, TLS, then
//! the listeners; any start-up failure logs `gateway stopped` with the error and exits 1. SIGINT/SIGTERM stop
//! accepting, then drain in-flight requests for at most ten seconds.

mod backup;
mod config;
mod h3;
mod heap;
mod logging;
mod metrics;
mod net;
mod peers;
mod secrets;
mod services;
mod tls;
mod wellknown;

use aether_core::http::{Request, Response};
use aether_core::router::Router;
use std::process::ExitCode;
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::watch;

/// How long in-flight requests may run after a shutdown signal (the Go gateway's deadline).
const DRAIN: Duration = Duration::from_secs(10);

fn main() -> ExitCode {
    let bad_filter = logging::init(&std::env::var("AETHER_LOG").unwrap_or_default());
    if let Some(f) = bad_filter {
        tracing::warn!(filter = %f, "AETHER_LOG not understood; logging at info");
    }
    let mut cfg = match config::load() {
        Ok(c) => c,
        Err(e) => return stopped(&e),
    };
    let args: Vec<String> = std::env::args().skip(1).collect();
    match args.iter().map(String::as_str).collect::<Vec<_>>()[..] {
        [] => {}
        ["restore"] => return restore(&cfg, None),
        ["restore", stamp] => return restore(&cfg, Some(stamp)),
        _ => return stopped(&"usage: aether-server [restore [snapshot]]"),
    }
    // A TURN node keeps no state: nothing it generated would be used, so nothing is written.
    let persisted = if cfg.role == config::Role::Turn { Ok(Vec::new()) } else { secrets::persist_generated(&mut cfg) };
    match persisted {
        Ok(written) if !written.is_empty() => {
            tracing::warn!(vars = ?written, dir = %cfg.data_dir.join("secrets").display(),
                "generated secrets for unset variables and stored them; back this directory up with the database");
        }
        Ok(_) => {}
        Err(e) => return stopped(&e),
    }
    let runtime = match tokio::runtime::Builder::new_multi_thread()
        .worker_threads(cfg.workers)
        .max_blocking_threads(cfg.blocking_threads)
        // Idle blocking threads (file I/O, heap trim) exit quickly instead of holding their stacks.
        .thread_keep_alive(Duration::from_secs(10))
        .thread_name("aether")
        .enable_all()
        .build()
    {
        Ok(rt) => rt,
        Err(e) => return stopped(&e),
    };
    let result = match cfg.role {
        config::Role::Gateway => runtime.block_on(run(cfg)),
        config::Role::Turn => runtime.block_on(run_turn(cfg)),
    };
    // Background tasks (heap trimming, sweepers) are abandoned rather than awaited.
    runtime.shutdown_timeout(Duration::from_millis(200));
    match result {
        Ok(()) => {
            tracing::info!("gateway stopped");
            ExitCode::SUCCESS
        }
        Err(e) => stopped(&e),
    }
}

/// `aether-server restore [snapshot]`: fills an empty `AETHER_DATA_DIR` from `AETHER_BACKUP_DIR`.
fn restore(cfg: &config::Config, stamp: Option<&str>) -> ExitCode {
    let Some(dir) = &cfg.backup_dir else { return stopped(&"restore needs AETHER_BACKUP_DIR") };
    match backup::restore(dir, &cfg.data_dir, stamp) {
        Ok(r) if r.missing == 0 => {
            tracing::info!(snapshot = r.stamp, blobs = r.blobs, media_chunks = r.chunks, "restore: done");
            ExitCode::SUCCESS
        }
        Ok(r) => {
            tracing::error!(
                snapshot = r.stamp,
                blobs = r.blobs,
                media_chunks = r.chunks,
                missing = r.missing,
                "restore: the database is back, but some media is missing from the backup"
            );
            ExitCode::FAILURE
        }
        Err(e) => stopped(&format!("restore: {e}")),
    }
}

fn stopped(err: &dyn std::fmt::Display) -> ExitCode {
    tracing::error!(err = %err, "gateway stopped");
    ExitCode::FAILURE
}

/// The request entry point: the route table.
struct App {
    router: Router,
}

impl net::Handler for App {
    fn handle(&self, req: Request) -> impl std::future::Future<Output = Response> + Send {
        self.router.dispatch(req)
    }
}

async fn run(cfg: config::Config) -> Result<(), String> {
    if !cfg.ignored.is_empty() {
        tracing::warn!(vars = ?cfg.ignored, "ignoring Go gateway service settings: storage is embedded");
    }
    if !cfg.dev_otp.is_empty() {
        tracing::warn!(
            "AETHER_DEV_OTP is set: every phone number verifies with the fixed code; never use in production"
        );
    }

    // Outbound TLS clients (push, webhooks) use the process-default provider: the same pure-Rust graviola stack.
    let _ = rustls_graviola::default_provider().install_default();
    let clock = aether_core::Clock::system();
    let svc = services::build(&cfg, clock.clone())?;
    match svc.store.kt_backfill().await {
        Ok(0) => {}
        Ok(n) => tracing::info!(identities = n, "key-transparency log: appended identities that predate it"),
        Err(e) => return Err(format!("key-transparency backfill: {e}")),
    }

    let mut router = Router::new();
    let store = svc.store.clone();
    let db_check: wellknown::Check = (
        "store",
        Arc::new(move || match store.stats().queue_depth {
            d if d > 50_000 => Err(format!("write queue backed up ({d})")),
            _ => Ok(()),
        }),
    );
    wellknown::health_routes(&mut router, vec![db_check]);
    svc.routes(&mut router);
    let assetlinks = wellknown::assetlinks_body(&cfg.android_packages, &cfg.android_cert_sha256)?;
    wellknown::assetlinks_route(&mut router, assetlinks);
    let app = Arc::new(App { router });

    let identity =
        tls::Identity::load(cfg.tls_cert.as_deref(), cfg.tls_key.as_deref(), &[]).map_err(|e| e.to_string())?;
    let tls = tls::server_config(&identity, &[b"h2", b"http/1.1"]).map_err(|e| e.to_string())?;
    let listener = net::bind(cfg.http_addr).map_err(|e| format!("listen {}: {e}", cfg.http_addr))?;
    let port = listener.local_addr().map_err(|e| e.to_string())?.port();
    // One per-network count for both transports: a host cannot double its share by mixing TCP and QUIC.
    let per_network = peers::PeerLimit::new(cfg.max_connections_per_network);
    let mut limits = net::Limits {
        max_connections: cfg.max_connections,
        per_network: per_network.clone(),
        ..net::Limits::default()
    };

    let (stop_tx, stop_rx) = watch::channel(false);
    let mut quic_gauge = None;
    let quic = if cfg.http3 {
        let h3_limits = h3::Limits { max_connections: cfg.h3_max_connections, per_network, ..h3::Limits::default() };
        quic_gauge = Some(h3_limits.gauge.clone());
        let crypto = tls::quic_config(&identity).map_err(|e| e.to_string())?;
        let addr = std::net::SocketAddr::new(cfg.http_addr.ip(), port);
        let endpoint = h3::bind(addr, crypto, &h3_limits).map_err(|e| format!("listen udp {addr}: {e}"))?;
        // Advertised on every TCP response (Go `AltSvc`), so clients without a QUIC hint upgrade on first contact.
        limits.alt_svc = http::HeaderValue::from_str(&format!("h3=\":{port}\"; ma=2592000")).ok();
        Some(tokio::spawn(h3::serve(endpoint, app.clone(), h3_limits, stop_rx.clone(), DRAIN)))
    } else {
        None
    };
    let turn_server = start_turn(&cfg, &identity, clock.clone()).await?;
    let turn_handle = turn_server.as_ref().map(|s| s.handle());
    let turn = turn_server.map(|server| tokio::spawn(server.run(stop_rx.clone())));
    let relay = svc.relay.clone();
    let store = svc.store.clone();
    let fatal = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let fatal_set = fatal.clone();
    tokio::spawn(async move {
        tokio::select! {
            () = wait_for_signal() => tracing::info!("shutting down"),
            () = store_poisoned(&store) => {
                // redb refuses every write until the file is reopened; a restart (systemd `Restart=on-failure`)
                // reopens it, repairing if needed, once there is room again.
                tracing::error!("shutting down: the database failed an I/O operation and must be reopened");
                fatal_set.store(true, std::sync::atomic::Ordering::Relaxed);
            }
        }
        // Relay sessions close first (1000 "session closed") so in-flight connections drain promptly.
        relay.shutdown();
        let _ = stop_tx.send(true);
    });
    tokio::spawn(heap::trim_periodically());
    if let (false, Some(secret)) = (cfg.report_webhook_url.is_empty(), cfg.report_webhook_secret.clone()) {
        let client = aether_push::WebhookClient::new(Duration::from_secs(10)).map_err(|e| format!("reports: {e}"))?;
        let url = cfg.report_webhook_url.clone();
        tokio::spawn(services::deliver_reports(svc.store.clone(), clock.clone(), client, url, secret));
    } else {
        tracing::warn!("AETHER_REPORT_WEBHOOK_URL is not set: user reports are stored but nobody receives them");
    }
    tokio::spawn(services::sweep_periodically(svc.store.clone(), clock, Duration::from_secs(60)));
    // Expired uploads are no longer served; their chunk files go hourly so the disk only holds the last 30 days.
    tokio::spawn(svc.media.clone().reap_periodically(Duration::from_secs(3600)));
    let backup_status = cfg.backup_dir.as_ref().map(|dir| {
        let plan = backup::Plan { dir: dir.clone(), data_dir: cfg.data_dir.clone(), keep: cfg.backup_keep };
        tracing::info!(dir = %dir.display(), every_s = cfg.backup_interval.as_secs(), keep = cfg.backup_keep, "backups on");
        let status = Arc::new(backup::Status::default());
        tokio::spawn(backup::run_periodically(svc.store.clone(), plan, cfg.backup_interval, status.clone()));
        status
    });
    if let Some(addr) = cfg.metrics_addr {
        let gateway = metrics::Gateway {
            store: svc.store.clone(),
            relay: svc.relay.clone(),
            push: svc.push.clone(),
            tcp: limits.gauge.clone(),
            quic: quic_gauge,
        };
        let sources = metrics::Sources {
            gateway: Some(gateway),
            turn: turn_handle,
            backup: backup_status,
            started: std::time::Instant::now(),
        };
        serve_metrics(addr, sources, stop_rx.clone());
    }

    let transports = if quic.is_some() { "h3/udp, h2+ws/tcp" } else { "h2+ws/tcp" };
    tracing::info!(addr = %cfg.http_addr, workers = cfg.workers, transports, "gateway listening");
    net::serve(listener, tokio_rustls::TlsAcceptor::from(tls), app, limits, stop_rx, DRAIN).await;
    if let Some(q) = quic {
        let _ = q.await;
    }
    if let Some(t) = turn {
        let _ = t.await;
    }
    // Every acknowledged write is made durable before the process exits.
    let closed = svc.store.close().await.map_err(|e| format!("close store: {e}"));
    if fatal.load(std::sync::atomic::Ordering::Relaxed) {
        return Err("database I/O failure (disk full?); exiting so the service manager restarts the gateway".into());
    }
    closed
}

/// `AETHER_ROLE=turn`: the STUN/TURN relay alone, until SIGINT/SIGTERM.
async fn run_turn(cfg: config::Config) -> Result<(), String> {
    let identity =
        tls::Identity::load(cfg.tls_cert.as_deref(), cfg.tls_key.as_deref(), &[]).map_err(|e| e.to_string())?;
    let Some(server) = start_turn(&cfg, &identity, aether_core::Clock::system()).await? else {
        return Err("AETHER_ROLE=turn needs AETHER_TURN_LISTEN".into());
    };
    let (stop_tx, stop_rx) = watch::channel(false);
    if let Some(addr) = cfg.metrics_addr {
        let sources = metrics::Sources {
            gateway: None,
            turn: Some(server.handle()),
            backup: None,
            started: std::time::Instant::now(),
        };
        serve_metrics(addr, sources, stop_rx.clone());
    }
    tokio::spawn(heap::trim_periodically());
    tokio::spawn(async move {
        wait_for_signal().await;
        tracing::info!("shutting down");
        let _ = stop_tx.send(true);
    });
    tracing::info!(listen = ?cfg.turn_listen, tls = ?cfg.turn_tls_listen, workers = cfg.workers, "turn node listening");
    server.run(stop_rx).await;
    Ok(())
}

fn serve_metrics(addr: std::net::SocketAddr, sources: metrics::Sources, stop: watch::Receiver<bool>) {
    tokio::spawn(async move {
        if let Err(e) = metrics::serve(addr, Arc::new(sources), stop).await {
            tracing::error!(%addr, error = %e, "metrics listener failed");
        }
    });
}

/// Resolves once the store reports that it needs a reopen.
async fn store_poisoned(store: &aether_store::Store) {
    let mut tick = tokio::time::interval(Duration::from_secs(1));
    tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    loop {
        tick.tick().await;
        if store.poisoned() {
            return;
        }
    }
}

/// Binds the built-in STUN/TURN relay when `AETHER_TURN_LISTEN` is set (it replaces a separate coturn).
async fn start_turn(
    cfg: &config::Config,
    identity: &tls::Identity,
    clock: aether_core::Clock,
) -> Result<Option<aether_turn::TurnServer>, String> {
    let Some(listen) = cfg.turn_listen else { return Ok(None) };
    let relay_ip = match cfg.turn_external_ip {
        Some(ip) => ip,
        None if !listen.ip().is_unspecified() => listen.ip(),
        None => return Err("AETHER_TURN_EXTERNAL_IP is required when AETHER_TURN_LISTEN binds all interfaces".into()),
    };
    let mut tc = aether_turn::TurnConfig::new(cfg.turn_realm.clone(), cfg.turn_secret.as_bytes().to_vec(), relay_ip);
    tc.listen_udp = Some(listen);
    tc.listen_tcp = Some(listen);
    tc.relay_ports = cfg.turn_relay_ports.clone();
    let tls = match cfg.turn_tls_listen {
        Some(addr) => {
            let config = tls::server_config(identity, &[]).map_err(|e| format!("turn tls: {e}"))?;
            Some((addr, config))
        }
        None => None,
    };
    aether_turn::TurnServer::bind(tc, tls, clock).await.map(Some).map_err(|e| format!("turn: {e}"))
}

async fn wait_for_signal() {
    use tokio::signal::unix::{SignalKind, signal};
    match (signal(SignalKind::terminate()), signal(SignalKind::interrupt())) {
        (Ok(mut term), Ok(mut int)) => {
            tokio::select! {
                _ = term.recv() => {}
                _ = int.recv() => {}
            }
        }
        _ => {
            let _ = tokio::signal::ctrl_c().await;
        }
    }
}
