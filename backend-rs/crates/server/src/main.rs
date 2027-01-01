//! `aether-server`: the Aether gateway in one process.
//!
//! Start-up order mirrors the Go gateway (contract 06 §13.6): logging, configuration, storage, routes, TLS, then
//! the listeners; any start-up failure logs `gateway stopped` with the error and exits 1. SIGINT/SIGTERM stop
//! accepting, then drain in-flight requests for at most ten seconds.

mod acme;
mod backup;
mod bridge;
mod call_router;
mod config;
mod connect;
mod dashboard;
mod direct;
mod geoip;
mod h3;
mod heap;
mod internet;
#[cfg(test)]
mod iran_stealth_320bps_e2e;
mod launcher;
mod livekit;
mod logging;
mod metrics;
mod net;
mod peers;
mod power;
mod private;
mod relay_upgrade;
mod replication;
#[cfg(test)]
mod resource_efficiency;
mod seal;
mod secrets;
mod services;
mod telemetry;
mod tls;
mod tor;
#[cfg(test)]
mod ultra_low_calls_e2e;
mod watchdog;
mod wellknown;
mod witness;

use aether_core::http::{Request, Response};
use aether_core::router::Router;
use std::process::ExitCode;
use std::sync::{Arc, OnceLock};
use std::time::Duration;
use tokio::sync::watch;

/// How long in-flight requests may run after a shutdown signal (the Go gateway's deadline).
const DRAIN: Duration = Duration::from_secs(10);

fn main() -> ExitCode {
    let bad_filter = logging::init(&std::env::var("AETHER_LOG").unwrap_or_default());
    if let Some(f) = bad_filter {
        tracing::warn!(filter = %f, "AETHER_LOG not understood; logging at info");
    }
    let flags = launcher::parse_flags(std::env::args().skip(1));
    let cfg = match launcher::load_config(&flags) {
        Ok(c) => c,
        Err(e) => return stopped(&e),
    };
    match flags.remaining_args.iter().map(String::as_str).collect::<Vec<_>>()[..] {
        [] => {}
        ["restore"] => return restore(&cfg, None),
        ["restore", stamp] => return restore(&cfg, Some(stamp)),
        ["promote"] => {
            return match replication::promote(&cfg) {
                Ok(term) => {
                    tracing::info!(term, "promote: this box is now the active gateway; move the public address to it");
                    ExitCode::SUCCESS
                }
                Err(e) => stopped(&format!("promote: {e}")),
            };
        }
        _ => return stopped(&"usage: aether-server [--no-host-setup] [--no-browser] [restore [snapshot] | promote]"),
    }
    launcher::ensure_windows_standby_host(flags.no_host_setup, cfg.http_addr.port());
    let runtime = if cfg.single_thread {
        tokio::runtime::Builder::new_current_thread()
            .max_blocking_threads(cfg.blocking_threads)
            .thread_keep_alive(Duration::from_secs(10))
            .thread_name("aether")
            .enable_all()
            .build()
    } else {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(cfg.workers)
            .max_blocking_threads(cfg.blocking_threads)
            // Idle blocking threads (file I/O, heap trim) exit quickly instead of holding their stacks.
            .thread_keep_alive(Duration::from_secs(10))
            .thread_name("aether")
            .enable_all()
            .build()
    };
    let runtime = match runtime {
        Ok(rt) => rt,
        Err(e) => return stopped(&e),
    };
    runtime.spawn(watchdog::run());
    let result = match cfg.role {
        config::Role::Gateway | config::Role::Standby => runtime.block_on(run_pair(cfg)),
        config::Role::Turn => runtime.block_on(run_turn(cfg)),
        config::Role::Witness => runtime.block_on(run_witness(cfg)),
        config::Role::Bridge => runtime.block_on(run_bridge(cfg)),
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
    match backup::restore(dir, &cfg.data_dir, stamp, cfg.backup_key.as_ref()) {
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
    /// Set on a private gateway: the key every request has to carry.
    key: Option<String>,
}

impl net::Handler for App {
    fn handle(&self, req: Request) -> impl std::future::Future<Output = Response> + Send {
        let admitted = self.key.as_deref().is_none_or(|key| private::admits(&req, key));
        let answer = if admitted { Ok(self.router.dispatch(req)) } else { Err(private::decoy(&req)) };
        async move {
            match answer {
                Ok(dispatched) => dispatched.await,
                Err(decoy) => decoy,
            }
        }
    }
}

/// Runs the gateway, first as a standby when that is this box's role.
async fn run_pair(mut cfg: config::Config) -> Result<(), String> {
    // Outbound TLS clients (push, webhooks, replication) use the process-default provider: the same pure-Rust
    // graviola stack.
    let _ = rustls_graviola::default_provider().install_default();
    let peer = cfg.replication.as_ref().map(replication::Peer::new).transpose()?;
    let witness = match &cfg.replication {
        Some(r) => replication::Peer::witness(r)?,
        None => None,
    };
    let mut state = replication::state(&cfg)?;
    if let (replication::State::Active(term), Some(peer)) = (state, &peer) {
        state = match &witness {
            Some(w) => {
                let id = replication::box_id(&cfg.data_dir)?;
                tokio::select! {
                    s = replication::claim_before_start(&cfg, peer, w, &id, term) => s?,
                    () = wait_for_signal() => return Ok(()),
                }
            }
            None => replication::check_before_start(&cfg, peer, term).await?,
        };
    }
    let term = match (state, &peer) {
        (replication::State::Active(term), _) => term,
        (replication::State::Standby, Some(peer)) => match run_standby(&cfg, peer).await? {
            Some(term) => term,
            None => return Ok(()),
        },
        (replication::State::Standby, None) => return Err("a standby needs AETHER_REPLICATION_PEER".into()),
    };
    // Only now: a standby gets the active gateway's secrets instead of making its own.
    let written = secrets::persist_generated(&mut cfg)?;
    if !written.is_empty() {
        tracing::warn!(vars = ?written, dir = %cfg.data_dir.join("secrets").display(),
            "generated secrets for unset variables and stored them; back this directory up with the database");
    }
    let guard = match witness {
        Some(w) => Some((w, replication::box_id(&cfg.data_dir)?)),
        None => None,
    };
    run(cfg, peer, guard, term).await
}

fn power_cfg(cfg: &config::Config) -> power::PowerConfig {
    power::PowerConfig {
        mode: cfg.laptop_standby,
        min_battery_pct: cfg.min_battery_pct,
        poll_interval: cfg.power_poll_interval,
    }
}

/// `AETHER_ROLE=witness`: remembers which gateway may be active, until SIGINT/SIGTERM.
async fn run_witness(cfg: config::Config) -> Result<(), String> {
    let _ = rustls_graviola::default_provider().install_default();
    let Some(repl) = &cfg.replication else {
        return Err("AETHER_ROLE=witness needs AETHER_REPLICATION_SECRET".into());
    };
    let identity =
        tls::Identity::load(cfg.tls_cert.as_deref(), cfg.tls_key.as_deref(), &[]).map_err(|e| e.to_string())?;
    identity.watch();
    let tls = tls::server_config(&identity, &[b"h2", b"http/1.1"]).map_err(|e| e.to_string())?;
    let listener = net::bind(cfg.http_addr).map_err(|e| format!("listen {}: {e}", cfg.http_addr))?;
    let witness = Arc::new(witness::Witness::open(cfg.data_dir.join("lease")).map_err(|e| e.to_string())?);
    let mut router = Router::new();
    witness.routes(&mut router, repl.secret.clone());
    wellknown::health_routes(&mut router, Vec::new());
    let (stop_tx, stop_rx) = watch::channel(false);
    let (_power_status, mut power_stop_rx) = power::spawn(power_cfg(&cfg), stop_rx.clone());
    tracing::info!(addr = %cfg.http_addr, "witness listening");
    let acceptor = tokio_rustls::TlsAcceptor::from(tls);
    let app = Arc::new(App { router, key: None });
    let server = tokio::spawn(net::serve(listener, acceptor, app, net::Limits::default(), stop_rx, DRAIN));
    tokio::select! {
        () = wait_for_signal() => {}
        () = power::wait_for_shutdown(&mut power_stop_rx) => {
            tracing::warn!("witness shutting down: laptop standby power guard triggered");
        }
    }
    let _ = stop_tx.send(true);
    let _ = server.await;
    Ok(())
}

/// Follows the active gateway; `Some(term)` once this box is promoted, `None` when it was stopped.
async fn run_standby(cfg: &config::Config, peer: &replication::Peer) -> Result<Option<u64>, String> {
    let Some(repl) = &cfg.replication else { return Err("a standby needs AETHER_REPLICATION_PEER".into()) };
    let identity =
        tls::Identity::load(cfg.tls_cert.as_deref(), cfg.tls_key.as_deref(), &[]).map_err(|e| e.to_string())?;
    identity.watch();
    let tls = tls::server_config(&identity, &[b"h2", b"http/1.1"]).map_err(|e| e.to_string())?;
    let listener = net::bind(cfg.http_addr).map_err(|e| format!("listen {}: {e}", cfg.http_addr))?;
    let mut router = Router::new();
    let progress = Arc::new(replication::Progress::default());
    replication::standby_routes(&mut router, repl, progress.clone());
    let (stop_tx, stop_rx) = watch::channel(false);
    let (power_status, mut power_stop_rx) = power::spawn(power_cfg(cfg), stop_rx.clone());
    let peers = telemetry::PeerRegistry::new();
    let (dash_stop_tx, mut dash_stop_rx) = watch::channel(false);
    if let Some(addr) = cfg.metrics_addr {
        let sources = metrics::Sources {
            gateway: None,
            turn: None,
            backup: None,
            replication: Some(metrics::Replication::Standby(progress.clone())),
            certificate: Some(identity.certificate()),
            power: Some(power_status),
            peers: Some(peers.clone()),
            stealth_calls: None,
            started: std::time::Instant::now(),
        };
        serve_metrics(addr, sources, dashboard_control(dash_stop_tx), cfg.dashboard_open, stop_rx.clone());
    }
    let acceptor = tokio_rustls::TlsAcceptor::from(tls);
    let app = Arc::new(App { router, key: None });
    let limits = net::Limits { peers: Some(peers), ..net::Limits::default() };
    let server = tokio::spawn(net::serve(listener, acceptor, app, limits, stop_rx, DRAIN));
    tracing::info!(addr = %cfg.http_addr, peer = repl.peer, "standby listening");
    let outcome = tokio::select! {
        r = replication::follow(cfg, peer, &progress) => r.map(Some),
        () = wait_for_signal() => Ok(None),
        () = wait_dashboard_shutdown(&mut dash_stop_rx) => {
            tracing::info!("standby shutting down: requested from local operator dashboard");
            Ok(None)
        }
        () = power::wait_for_shutdown(&mut power_stop_rx) => {
            tracing::warn!("standby shutting down: laptop standby power guard triggered");
            Ok(None)
        }
    };
    let _ = stop_tx.send(true);
    let _ = server.await;
    outcome
}

async fn run(
    mut cfg: config::Config,
    peer: Option<replication::Peer>,
    witness: Option<(replication::Peer, String)>,
    term: u64,
) -> Result<(), String> {
    if !cfg.ignored.is_empty() {
        tracing::warn!(vars = ?cfg.ignored, "ignoring Go gateway service settings: storage is embedded");
    }
    if !cfg.dev_otp.is_empty() {
        tracing::warn!(
            "AETHER_DEV_OTP is set: every phone number verifies with the fixed code; never use in production"
        );
    }

    // Before the services are built: they issue the credentials phones use on it.
    let mut own_relay = private_relay(&mut cfg)?;
    let own_livekit = livekit::plan(&mut cfg)?;
    if let (Some(relay), Some(_)) = (own_relay.as_mut(), own_livekit.as_ref()) {
        relay.local_peer_ports = Some(livekit::MEDIA_PORTS);
    }
    let clock = aether_core::Clock::system();
    let svc = services::build(&cfg, clock.clone())?;
    let _ = watchdog::STORE.set(svc.store.clone());
    match svc.store.kt_backfill().await {
        Ok(0) => {}
        Ok(n) => tracing::info!(identities = n, "key-transparency log: appended identities that predate it"),
        Err(e) => return Err(format!("key-transparency backfill: {e}")),
    }

    let (stop_tx, stop_rx) = watch::channel(false);
    let (dash_stop_tx, mut dash_stop_rx) = watch::channel(false);
    let (power_status, mut power_stop_rx) = power::spawn(power_cfg(&cfg), stop_rx.clone());
    let peers = telemetry::PeerRegistry::new();
    let stealth_calls = call_router::EphemeralCallRouter::new();
    let mut router = Router::new();
    let source = cfg.replication.as_ref().map(|r| {
        let s = replication::Source::new(svc.store.clone(), svc.blobs.clone(), &cfg, r, term, stop_rx.clone());
        s.routes(&mut router);
        s
    });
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
    let key = match cfg.private {
        true => Some(private::load_or_create_key(&cfg.data_dir.join("tls")).map_err(|e| format!("access key: {e}"))?),
        false => None,
    };
    // A private gateway carries calls on its own port: an upgrade request, which like every other request has to
    // carry the key, becomes a TURN connection.
    let own_turn: Arc<OnceLock<aether_turn::TurnHandle>> = Arc::default();
    if cfg.private {
        relay_upgrade::route(&mut router, own_turn.clone(), stop_rx.clone());
        connect::route(&mut router);
        if let Some(plan) = own_livekit {
            livekit::route(&mut router);
            livekit::start(plan, &cfg.data_dir).map_err(|e| format!("livekit: {e}"))?;
        }
    }
    let app = Arc::new(App { router, key: key.clone() });

    let identity =
        tls::Identity::load_or_create(cfg.tls_cert.as_deref(), cfg.tls_key.as_deref(), &cfg.data_dir.join("tls"))
            .map_err(|e| e.to_string())?;
    identity.watch();
    let protocols: &[&[u8]] = if cfg.direct_tls { &[direct::ALPN, b"h2", b"http/1.1"] } else { &[b"h2", b"http/1.1"] };
    // A private gateway can be given a public certificate, whose check arrives on this port.
    let mut protocols = protocols.to_vec();
    if cfg.private {
        protocols.push(tls::ACME_ALPN);
    }
    let tls = tls::server_config(&identity, &protocols).map_err(|e| e.to_string())?;
    let listener = net::bind(cfg.http_addr).map_err(|e| format!("listen {}: {e}", cfg.http_addr))?;
    let port = listener.local_addr().map_err(|e| e.to_string())?.port();
    // Only the self-signed certificate needs pinning; a configured one is validated the ordinary way.
    if cfg.tls_cert.is_none()
        && let Some(pin) = identity.public_key_sha256()
    {
        connect::publish(cfg.http_addr.ip(), port, pin, key);
        // Only a private gateway is ever opened to the internet: otherwise whoever finds it can sign up.
        if cfg.private && !cfg.http_addr.ip().is_loopback() {
            internet::start(port, cfg.data_dir.clone());
            tor::start(port, cfg.data_dir.join("tor"));
            if let Some(issuable) = identity.issuable() {
                acme::start(issuable, cfg.data_dir.join("tls"));
            }
        }
        if let Some(code) = connect::current_code() {
            tracing::info!(%code, "phones connect with this code (also shown as a QR code on the dashboard)");
        }
    }
    // One per-network count for both transports: a host cannot double its share by mixing TCP and QUIC.
    let per_network = peers::PeerLimit::new(cfg.max_connections_per_network);
    let base_net_limits =
        if cfg.profile == config::Profile::Micro { net::Limits::micro() } else { net::Limits::default() };
    let mut limits = net::Limits {
        delayed_hello: cfg.http3 && cfg.h3_contact_probes,
        max_connections: cfg.max_connections,
        per_network: per_network.clone(),
        tls_buffer_limit: cfg.tls_buffer_limit,
        socket_buf_bytes: cfg.socket_buf_bytes,
        peers: Some(peers.clone()),
        ..base_net_limits
    };

    let mut quic_gauge = None;
    let quic = if cfg.http3 {
        let base_h3_limits =
            if cfg.profile == config::Profile::Micro { h3::Limits::micro() } else { h3::Limits::default() };
        let h3_limits = h3::Limits {
            max_connections: cfg.h3_max_connections,
            contact_probes: cfg.h3_contact_probes,
            records: cfg.h3_contact_probes && cfg.direct_tls,
            per_network,
            peers: Some(peers.clone()),
            ..base_h3_limits
        };
        quic_gauge = Some(h3_limits.gauge.clone());
        let crypto = tls::quic_config(&identity, h3_limits.records).map_err(|e| e.to_string())?;
        let addr = std::net::SocketAddr::new(cfg.http_addr.ip(), port);
        let endpoint = h3::bind(addr, crypto, &h3_limits).map_err(|e| format!("listen udp {addr}: {e}"))?;
        // Advertised on every TCP response (Go `AltSvc`), so clients without a QUIC hint upgrade on first contact.
        limits.alt_svc = http::HeaderValue::from_str(&format!("h3=\":{port}\"; ma=2592000")).ok();
        Some(tokio::spawn(h3::serve(endpoint, app.clone(), h3_limits, stop_rx.clone(), DRAIN)))
    } else {
        None
    };
    let turn_server = match own_relay {
        Some(tc) => {
            Some(aether_turn::TurnServer::bind(tc, None, clock.clone()).await.map_err(|e| format!("turn: {e}"))?)
        }
        None => start_turn(&cfg, &identity, clock.clone()).await?,
    };
    if cfg.private
        && let Some(server) = &turn_server
    {
        let _ = own_turn.set(server.handle());
    }
    let turn_handle = turn_server.as_ref().map(|s| s.handle());
    let turn = turn_server.map(|server| tokio::spawn(server.run(stop_rx.clone())));
    let relay = svc.relay.clone();
    let store = svc.store.clone();
    let fatal = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let fatal_set = fatal.clone();
    let fenced = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let fenced_set = fenced.clone();
    let isolated = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let isolated_set = isolated.clone();
    tokio::spawn(async move {
        tokio::select! {
            () = wait_for_signal() => tracing::info!("shutting down"),
            () = wait_dashboard_shutdown(&mut dash_stop_rx) => {
                tracing::info!("shutting down: requested from local operator dashboard");
            }
            () = power::wait_for_shutdown(&mut power_stop_rx) => {
                tracing::warn!("shutting down: laptop standby power guard triggered");
            }
            () = store_poisoned(&store) => {
                // redb refuses every write until the file is reopened; a restart (systemd `Restart=on-failure`)
                // reopens it, repairing if needed, once there is room again.
                tracing::error!("shutting down: the database failed an I/O operation and must be reopened");
                fatal_set.store(true, std::sync::atomic::Ordering::Relaxed);
            }
            lost = async {
                match (peer, witness) {
                    (Some(p), Some((w, id))) => replication::hold(p, w, id, term).await,
                    (Some(p), None) => {
                        replication::fenced(p, term).await;
                        replication::Lost::TakenOver
                    }
                    (None, _) => std::future::pending().await,
                }
            } => match lost {
                replication::Lost::TakenOver => {
                    tracing::error!("shutting down: the peer took over as the active gateway");
                    fenced_set.store(true, std::sync::atomic::Ordering::Relaxed);
                }
                replication::Lost::Isolated => {
                    tracing::error!("shutting down: cut off from both the witness and the standby");
                    isolated_set.store(true, std::sync::atomic::Ordering::Relaxed);
                }
            },
        }
        // Relay sessions close first (1000 "session closed") so in-flight connections drain promptly.
        relay.shutdown();
        let _ = stop_tx.send(true);
    });
    let mut trim_gauges = vec![limits.gauge.clone()];
    if let Some(qg) = &quic_gauge {
        trim_gauges.push(qg.clone());
    }
    tokio::spawn(heap::trim_adaptively(cfg.heap_trim_interval, trim_gauges));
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
        let plan = backup::Plan { dir: dir.clone(), data_dir: cfg.data_dir.clone(), keep: cfg.backup_keep, key: cfg.backup_key };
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
            replication: source.map(metrics::Replication::Active),
            certificate: Some(identity.certificate()),
            power: Some(power_status),
            peers: Some(peers.clone()),
            stealth_calls: Some(stealth_calls.clone()),
            started: std::time::Instant::now(),
        };
        serve_metrics(addr, sources, dashboard_control(dash_stop_tx), cfg.dashboard_open, stop_rx.clone());
    }

    let mut stealth_runtime = if cfg.profile == config::Profile::Micro {
        bridge::StealthRuntimeLimits::micro(cfg.socket_buf_bytes, cfg.stealth_replay_pool_bytes)
    } else {
        bridge::StealthRuntimeLimits {
            socket_buf_bytes: cfg.socket_buf_bytes,
            resumable: bridge::ResumableLimits {
                max_total_replay_bytes: cfg.stealth_replay_pool_bytes,
                ..bridge::ResumableLimits::default()
            },
            peers: None,
            calls: None,
        }
    };
    stealth_runtime.peers = Some(peers);
    stealth_runtime.calls = Some(stealth_calls);
    let stealth = if let Some(addr) = cfg.stealth.listen {
        let stealth_listener = net::bind(addr).map_err(|e| format!("listen stealth {addr}: {e}"))?;
        let sk = aether_stealth::x25519::SecretKey::from_bytes(cfg.stealth.static_secret);
        let pk_b64 = base64::Engine::encode(&base64::engine::general_purpose::URL_SAFE_NO_PAD, sk.public_key().0);
        tracing::info!(%addr, pubkey = %pk_b64, cover = %cfg.stealth.cover_origin, "stealth gateway listener ready");
        let stealth_cfg = bridge::StealthListenerConfig {
            reality: aether_stealth::reality::RealityServerConfig {
                static_secret: sk,
                allowed_short_ids: cfg.stealth.short_ids.clone(),
                allowed_snis: cfg.stealth.cover_snis.clone(),
                cover_origin: cfg.stealth.cover_origin.clone(),
                bucket_padding: cfg.stealth.bucket_padding,
                replay_cache: aether_stealth::reality::ReplayCache::new(),
            },
            cdn_path: cfg.stealth.cdn_path.clone(),
            max_connections: cfg.max_connections,
            per_network: limits.per_network.clone(),
        };
        Some(tokio::spawn(bridge::serve_gateway_stealth_with_limits(
            stealth_listener,
            stealth_cfg,
            app.clone(),
            stealth_runtime,
            stop_rx.clone(),
        )))
    } else {
        None
    };

    let transports = if quic.is_some() { "h3/udp, h2+ws/tcp" } else { "h2+ws/tcp" };
    tracing::info!(
        addr = %cfg.http_addr,
        profile = ?cfg.profile,
        single_thread = cfg.single_thread,
        workers = cfg.workers,
        transports,
        "gateway listening"
    );
    net::serve(listener, tokio_rustls::TlsAcceptor::from(tls), app, limits, stop_rx, DRAIN).await;
    if let Some(s) = stealth {
        let _ = s.await;
    }
    if let Some(q) = quic {
        let _ = q.await;
    }
    if let Some(t) = turn {
        let _ = t.await;
    }
    // Every acknowledged write is made durable before the process exits.
    let closed = svc.store.close().await.map_err(|e| format!("close store: {e}"));
    if fenced.load(std::sync::atomic::Ordering::Relaxed) {
        replication::step_down(&cfg.data_dir).map_err(|e| format!("step down: {e}"))?;
        return Err("the peer took over; exiting so the service manager restarts this box as the standby".into());
    }
    if isolated.load(std::sync::atomic::Ordering::Relaxed) {
        return Err("cut off; exiting, and serving again only once the witness or the standby allows it".into());
    }
    if fatal.load(std::sync::atomic::Ordering::Relaxed) {
        return Err("database I/O failure (disk full?); exiting so the service manager restarts the gateway".into());
    }
    closed
}

/// `AETHER_ROLE=bridge`: replaceable stealth edge node (REALITY TLS 1.3 + CDN WebSocket fronting)
/// forwarding authenticated tunnels to the hidden origin gateway or a second foreign bridge hop.
async fn run_bridge(cfg: config::Config) -> Result<(), String> {
    let Some(up) = cfg.bridge_upstream else {
        return Err("AETHER_ROLE=bridge needs AETHER_BRIDGE_UPSTREAM_ADDR".into());
    };
    let addr = cfg.stealth.listen.unwrap_or(cfg.http_addr);
    let listener = net::bind(addr).map_err(|e| format!("listen bridge {addr}: {e}"))?;
    let sk = aether_stealth::x25519::SecretKey::from_bytes(cfg.stealth.static_secret);
    let pk_b64 = base64::Engine::encode(&base64::engine::general_purpose::URL_SAFE_NO_PAD, sk.public_key().0);
    let stealth_cfg = bridge::StealthListenerConfig {
        reality: aether_stealth::reality::RealityServerConfig {
            static_secret: sk,
            allowed_short_ids: cfg.stealth.short_ids.clone(),
            allowed_snis: cfg.stealth.cover_snis.clone(),
            cover_origin: cfg.stealth.cover_origin.clone(),
            bucket_padding: cfg.stealth.bucket_padding,
            replay_cache: aether_stealth::reality::ReplayCache::new(),
        },
        cdn_path: cfg.stealth.cdn_path.clone(),
        max_connections: cfg.max_connections,
        per_network: peers::PeerLimit::new(cfg.max_connections_per_network),
    };
    let hop = bridge::BridgeHopTarget {
        addr: up.addr.clone(),
        client_cfg: aether_stealth::reality::RealityClientConfig {
            cover_sni: up.cover_sni,
            bridge_public_key: aether_stealth::x25519::PublicKey(up.pubkey),
            short_id: up.short_id,
            flags: aether_stealth::reality::FLAG_BUCKET_PADDING,
            resume_hint: [0; 6],
            bucket_padding: cfg.stealth.bucket_padding,
        },
    };
    let (stop_tx, stop_rx) = watch::channel(false);
    let (dash_stop_tx, mut dash_stop_rx) = watch::channel(false);
    let (power_status, mut power_stop_rx) = power::spawn(
        power::PowerConfig {
            mode: cfg.laptop_standby,
            min_battery_pct: cfg.min_battery_pct,
            poll_interval: cfg.power_poll_interval,
        },
        stop_rx.clone(),
    );
    let peers = telemetry::PeerRegistry::new();
    if let Some(m_addr) = cfg.metrics_addr {
        let sources = metrics::Sources {
            gateway: None,
            turn: None,
            backup: None,
            replication: None,
            certificate: None,
            power: Some(power_status),
            peers: Some(peers.clone()),
            stealth_calls: None,
            started: std::time::Instant::now(),
        };
        serve_metrics(m_addr, sources, dashboard_control(dash_stop_tx), cfg.dashboard_open, stop_rx.clone());
    }
    tokio::spawn(async move {
        tokio::select! {
            () = wait_for_signal() => tracing::info!("bridge shutting down"),
            () = wait_dashboard_shutdown(&mut dash_stop_rx) => {
                tracing::info!("bridge shutting down: requested from local operator dashboard");
            }
            () = power::wait_for_shutdown(&mut power_stop_rx) => {
                tracing::warn!("bridge shutting down: laptop standby power guard triggered");
            }
        }
        let _ = stop_tx.send(true);
    });
    let mut runtime_limits = bridge::StealthRuntimeLimits::micro(cfg.socket_buf_bytes, cfg.stealth_replay_pool_bytes);
    runtime_limits.peers = Some(peers);
    tokio::spawn(heap::trim_adaptively(cfg.heap_trim_interval, Vec::new()));
    tracing::info!(
        %addr,
        profile = ?cfg.profile,
        single_thread = cfg.single_thread,
        pubkey = %pk_b64,
        cover = %cfg.stealth.cover_origin,
        upstream = %up.addr,
        "stealth bridge listening"
    );
    bridge::serve_edge_bridge_with_limits(listener, stealth_cfg, hop, runtime_limits, stop_rx).await;
    Ok(())
}

/// `AETHER_ROLE=turn`: the STUN/TURN relay alone, until SIGINT/SIGTERM.
async fn run_turn(cfg: config::Config) -> Result<(), String> {
    let identity =
        tls::Identity::load(cfg.tls_cert.as_deref(), cfg.tls_key.as_deref(), &[]).map_err(|e| e.to_string())?;
    identity.watch();
    let Some(server) = start_turn(&cfg, &identity, aether_core::Clock::system()).await? else {
        return Err("AETHER_ROLE=turn needs AETHER_TURN_LISTEN".into());
    };
    let server_certificate = identity.certificate();
    let (stop_tx, stop_rx) = watch::channel(false);
    let (dash_stop_tx, mut dash_stop_rx) = watch::channel(false);
    let (power_status, mut power_stop_rx) = power::spawn(power_cfg(&cfg), stop_rx.clone());
    if let Some(addr) = cfg.metrics_addr {
        let sources = metrics::Sources {
            gateway: None,
            turn: Some(server.handle()),
            backup: None,
            replication: None,
            certificate: Some(server_certificate),
            power: Some(power_status),
            peers: None,
            stealth_calls: None,
            started: std::time::Instant::now(),
        };
        serve_metrics(addr, sources, dashboard_control(dash_stop_tx), cfg.dashboard_open, stop_rx.clone());
    }
    tokio::spawn(heap::trim_periodically());
    tokio::spawn(async move {
        tokio::select! {
            () = wait_for_signal() => tracing::info!("shutting down"),
            () = wait_dashboard_shutdown(&mut dash_stop_rx) => {
                tracing::info!("turn shutting down: requested from local operator dashboard");
            }
            () = power::wait_for_shutdown(&mut power_stop_rx) => {
                tracing::warn!("turn shutting down: laptop standby power guard triggered");
            }
        }
        let _ = stop_tx.send(true);
    });
    tracing::info!(listen = ?cfg.turn_listen, tls = ?cfg.turn_tls_listen, workers = cfg.workers, "turn node listening");
    server.run(stop_rx).await;
    Ok(())
}

fn dashboard_control(shutdown_tx: watch::Sender<bool>) -> metrics::DashboardControl {
    metrics::DashboardControl {
        shutdown_tx: Some(shutdown_tx),
        restore_power: Some(Arc::new(launcher::restore_laptop_power)),
    }
}

async fn wait_dashboard_shutdown(rx: &mut watch::Receiver<bool>) {
    loop {
        if *rx.borrow() {
            return;
        }
        if rx.changed().await.is_err() {
            std::future::pending::<()>().await;
        }
    }
}

fn serve_metrics(
    addr: std::net::SocketAddr,
    sources: metrics::Sources,
    control: metrics::DashboardControl,
    open_browser: bool,
    stop: watch::Receiver<bool>,
) {
    let on_bound: Option<Box<dyn FnOnce(std::net::SocketAddr) + Send>> = open_browser
        .then(|| Box::new(launcher::open_dashboard_browser) as Box<dyn FnOnce(std::net::SocketAddr) + Send>);
    tokio::spawn(async move {
        if let Err(e) = metrics::serve_with_control(addr, Arc::new(sources), control, on_bound, stop).await {
            tracing::error!(%addr, error = %e, "metrics/dashboard listener failed");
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
/// A private gateway without a relay of its own configured relays calls on the port it already serves: no TURN
/// port is opened, and nothing but TLS crosses the network. Phones build the addresses from their connection code,
/// so the advertised URI only marks the relay as present.
fn private_relay(cfg: &mut config::Config) -> Result<Option<aether_turn::TurnConfig>, String> {
    if !cfg.private || cfg.turn_listen.is_some() {
        return Ok(None);
    }
    let mut secret = [0u8; 32];
    graviola::random::fill(&mut secret).map_err(|e| format!("turn secret: {e:?}"))?;
    cfg.turn_secret = base64::Engine::encode(&base64::engine::general_purpose::URL_SAFE_NO_PAD, secret);
    cfg.turn_uris = vec!["turns:gateway:443?transport=tcp".to_owned()];
    // Both ends of a call are relayed here, so the relay addresses only ever talk to each other.
    let ip = connect::relay_ip();
    let mut relay = aether_turn::TurnConfig::new(cfg.turn_realm.clone(), cfg.turn_secret.as_bytes().to_vec(), ip);
    relay.allow_peers = vec![(ip, if ip.is_ipv4() { 32 } else { 128 })];
    relay.relay_ports = cfg.turn_relay_ports.clone();
    // Phones come in through the gateway's port only; a STUN server answering on 3478 would name this box.
    relay.listen_udp = None;
    relay.listen_tcp = None;
    Ok(Some(relay))
}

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

#[cfg(unix)]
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

#[cfg(windows)]
async fn wait_for_signal() {
    use tokio::signal::windows::{ctrl_break, ctrl_c, ctrl_close, ctrl_shutdown};
    match (ctrl_c(), ctrl_break(), ctrl_close(), ctrl_shutdown()) {
        (Ok(mut c), Ok(mut brk), Ok(mut close), Ok(mut shutdown)) => {
            tokio::select! {
                _ = c.recv() => {}
                _ = brk.recv() => {}
                _ = close.recv() => {}
                _ = shutdown.recv() => {}
            }
        }
        _ => {
            let _ = tokio::signal::ctrl_c().await;
        }
    }
}

#[cfg(not(any(unix, windows)))]
async fn wait_for_signal() {
    let _ = tokio::signal::ctrl_c().await;
}
