//! Group calls on a private gateway: runs LiveKit beside the gateway and lets phones reach its signalling through
//! the gateway's own port, behind the access key. LiveKit listens on loopback; the media of a group call travels
//! through the built-in relay like a 1:1 call, so nothing else is opened to the network.
//!
//! LiveKit is not part of this binary: it is taken from `AETHER_LIVEKIT_SERVER`, or from a `livekit` folder beside
//! the executable.

use crate::config::Config;
use aether_core::http::{Request, Response, boxed, empty, status};
use aether_core::router::Router;
use http::{StatusCode, header};
use hyper_util::rt::TokioIo;
use std::net::{IpAddr, Ipv4Addr};
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::Duration;
use tokio::net::TcpStream;

/// The settings the hosted deployment uses, with its weak-link tuning.
const SETTINGS: &str = include_str!("../../../../backend/livekit/livekit.yaml");
const SIGNAL_PORT: u16 = 7880;
/// Where LiveKit takes media (`rtc.port_range_*` in the settings), which the relay has to be allowed to reach.
pub const MEDIA_PORTS: std::ops::RangeInclusive<u16> = 50_000..=50_060;
const RESTART_AFTER: Duration = Duration::from_secs(10);
/// The host name the app gives its own gateway (`PinnedServerTls.HOST`).
const APP_HOST: &str = "gateway.aether.invalid";

/// A LiveKit to run, decided before the services are built so they sign room tokens with its keys.
pub struct Plan {
    program: PathBuf,
    keys: String,
    node_ip: IpAddr,
}

fn program() -> Option<PathBuf> {
    if let Some(named) = std::env::var_os("AETHER_LIVEKIT_SERVER") {
        return Some(PathBuf::from(named)).filter(|p| p.is_file());
    }
    let name = if cfg!(windows) { "livekit-server.exe" } else { "livekit-server" };
    Some(std::env::current_exe().ok()?.parent()?.join("livekit").join(name)).filter(|p| p.is_file())
}

/// Points the gateway at its own LiveKit when it is private, has one to run and was not given another.
pub fn plan(cfg: &mut Config) -> Result<Option<Plan>, String> {
    if !cfg.private || !cfg.livekit_url.is_empty() || !cfg.livekit_api_key.is_empty() || cfg.http_addr.port() == 0 {
        return Ok(None);
    }
    let Some(program) = program() else {
        tracing::info!("no LiveKit beside the gateway: group calls are off");
        return Ok(None);
    };
    let mut random = [0u8; 40];
    graviola::random::fill(&mut random).map_err(|e| format!("livekit keys: {e:?}"))?;
    let encode = |b: &[u8]| base64::Engine::encode(&base64::engine::general_purpose::URL_SAFE_NO_PAD, b);
    cfg.livekit_api_key = format!("lk{}", encode(&random[..8]));
    cfg.livekit_api_secret = encode(&random[8..]);
    cfg.livekit_url = format!("wss://{APP_HOST}:{}", cfg.http_addr.port());
    let keys = format!("{}: {}", cfg.livekit_api_key, cfg.livekit_api_secret);
    Ok(Some(Plan { program, keys, node_ip: crate::connect::relay_ip() }))
}

/// The hosted settings for one machine: no shared store, signalling on loopback only, and no media over TCP, which the
/// relay does not use and which would be one more open port.
fn settings() -> String {
    let mut out = String::new();
    let mut in_redis = false;
    for line in SETTINGS.lines() {
        if !line.starts_with(' ') {
            in_redis = line.starts_with("redis:");
        }
        if !in_redis {
            out.push_str(&line.replace("\"0.0.0.0\"", "\"127.0.0.1\"").replace("tcp_port: 7881", "tcp_port: 0"));
            out.push('\n');
        }
    }
    out
}

/// Keeps LiveKit running for as long as the gateway does.
pub fn start(plan: Plan, data_dir: &Path) -> std::io::Result<()> {
    std::fs::create_dir_all(data_dir)?;
    let file = data_dir.join("livekit.yaml");
    std::fs::write(&file, settings())?;
    tokio::spawn(async move {
        loop {
            let child = tokio::process::Command::new(&plan.program)
                .arg("--config")
                .arg(&file)
                .arg("--node-ip")
                .arg(plan.node_ip.to_string())
                .env("LIVEKIT_KEYS", &plan.keys)
                .stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .kill_on_drop(true)
                .spawn();
            match child {
                Ok(mut running) => match running.wait().await {
                    Ok(exit) => tracing::warn!(%exit, "LiveKit stopped; starting it again"),
                    Err(e) => tracing::warn!(error = %e, "lost LiveKit; starting it again"),
                },
                Err(e) => tracing::warn!(error = %e, "could not start LiveKit"),
            }
            tokio::time::sleep(RESTART_AFTER).await;
        }
    });
    Ok(())
}

/// The two paths a LiveKit client uses.
pub fn route(router: &mut Router) {
    for path in ["GET /rtc", "GET /rtc/validate"] {
        router.route(path, |req: Request, _| forward(req, SIGNAL_PORT));
    }
}

/// Passes a request to LiveKit and, when it upgrades to a WebSocket, joins the two connections.
async fn forward(mut req: Request, port: u16) -> Response {
    let Ok(stream) = TcpStream::connect((Ipv4Addr::LOCALHOST, port)).await else {
        return status(StatusCode::BAD_GATEWAY);
    };
    let Ok((mut sender, connection)) = hyper::client::conn::http1::handshake(TokioIo::new(stream)).await else {
        return status(StatusCode::BAD_GATEWAY);
    };
    tokio::spawn(connection.with_upgrades());
    let from_phone = hyper::upgrade::on(&mut req);
    let mut out = http::Request::new(empty());
    *out.uri_mut() = match req.uri().path_and_query().map(|p| p.as_str().parse()) {
        Some(Ok(uri)) => uri,
        _ => return status(StatusCode::BAD_REQUEST),
    };
    for (name, value) in req.headers() {
        // The access key is the gateway's business only.
        if name != header::COOKIE {
            out.headers_mut().append(name, value.clone());
        }
    }
    // HTTP/2 names the host elsewhere, and LiveKit insists on the header.
    out.headers_mut().entry(header::HOST).or_insert(header::HeaderValue::from_static("localhost"));
    let Ok(mut answer) = sender.send_request(out).await else {
        return status(StatusCode::BAD_GATEWAY);
    };
    if answer.status() != StatusCode::SWITCHING_PROTOCOLS {
        let (parts, body) = answer.into_parts();
        return Response::from_parts(parts, boxed(body));
    }
    let from_livekit = hyper::upgrade::on(&mut answer);
    tokio::spawn(async move {
        if let (Ok(phone), Ok(livekit)) = tokio::join!(from_phone, from_livekit) {
            // Ends when either side closes; there is nothing to do about how it ended.
            let _ = tokio::io::copy_bidirectional(&mut TokioIo::new(phone), &mut TokioIo::new(livekit)).await;
        }
    });
    let (parts, _) = answer.into_parts();
    Response::from_parts(parts, empty())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn one_machine_needs_no_shared_store_and_listens_on_loopback() {
        let text = settings();
        assert!(!text.contains("redis"), "{text}");
        assert!(text.contains("tcp_port: 0"), "{text}");
        assert!(text.contains("\"127.0.0.1\"") && !text.contains("0.0.0.0"));
        assert!(text.contains("probe_min_bps: 40000") && text.contains("\nroom:"));
        assert!(text.contains(&format!("port_range_start: {}", MEDIA_PORTS.start())));
        assert!(text.contains(&format!("port_range_end: {}", MEDIA_PORTS.end())));
    }
}
