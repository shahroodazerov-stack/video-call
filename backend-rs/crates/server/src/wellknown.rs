//! Process-level routes: liveness/readiness probes and the Digital Asset Links document (contract 06 §13.1, §13.4).

use aether_core::http::{Response, full};
use aether_core::router::Router;
use http::StatusCode;
use http::header::{CACHE_CONTROL, CONTENT_TYPE, HeaderValue};
use serde::Serialize;
use std::collections::BTreeMap;
use std::sync::Arc;

/// A named readiness check.
pub type Check = (&'static str, Arc<dyn Fn() -> Result<(), String> + Send + Sync>);

/// Registers `GET /healthz` and `GET /readyz`.
pub fn health_routes(router: &mut Router, checks: Vec<Check>) {
    router.route("GET /healthz", |_, _| async {
        let mut r = Response::new(full(&b"{\"status\":\"ok\"}"[..]));
        r.headers_mut().insert(CONTENT_TYPE, HeaderValue::from_static("application/json"));
        r
    });
    let checks = Arc::new(checks);
    router.route("GET /readyz", move |_, _| {
        let checks = checks.clone();
        async move {
            let mut status = BTreeMap::new();
            let mut code = StatusCode::OK;
            for (name, check) in checks.iter() {
                match check() {
                    Ok(()) => {
                        status.insert(*name, "ok".to_owned());
                    }
                    Err(e) => {
                        status.insert(*name, e);
                        code = StatusCode::SERVICE_UNAVAILABLE;
                    }
                }
            }
            let mut body = serde_json::to_vec(&status).unwrap_or_else(|_| b"{}".to_vec());
            body.push(b'\n');
            let mut r = Response::new(full(body));
            *r.status_mut() = code;
            r.headers_mut().insert(CONTENT_TYPE, HeaderValue::from_static("application/json"));
            r
        }
    });
}

#[derive(Serialize)]
struct Statement<'a> {
    relation: [&'static str; 2],
    target: Target<'a>,
}

#[derive(Serialize)]
struct Target<'a> {
    namespace: &'static str,
    package_name: &'a str,
    sha256_cert_fingerprints: &'a [String],
}

/// Go `NormalizeFingerprint`: hex SHA-256 with optional `:`/space separators → upper-case `AA:BB:…`.
pub fn normalize_fingerprint(fp: &str) -> Result<String, String> {
    let hex: String = fp.trim().chars().filter(|c| *c != ':' && *c != ' ').collect();
    let bytes = (0..hex.len())
        .step_by(2)
        .map(|i| hex.get(i..i + 2).and_then(|h| u8::from_str_radix(h, 16).ok()))
        .collect::<Option<Vec<u8>>>()
        .filter(|b| b.len() == 32 && hex.len() == 64)
        .ok_or_else(|| format!("not a SHA-256 certificate fingerprint: {fp:?}"))?;
    Ok(bytes.iter().map(|b| format!("{b:02X}")).collect::<Vec<_>>().join(":"))
}

/// Builds the assetlinks.json body (one statement per package, each with every fingerprint), or `None` when no
/// app is configured (the route then answers 404 so Android never verifies against an empty list).
pub fn assetlinks_body(packages: &[String], fingerprints: &[String]) -> Result<Option<Vec<u8>>, String> {
    if packages.is_empty() {
        return Ok(None);
    }
    let fps = fingerprints.iter().map(|f| normalize_fingerprint(f)).collect::<Result<Vec<_>, _>>()?;
    let mut statements = Vec::with_capacity(packages.len());
    for p in packages {
        if p.is_empty() || fps.is_empty() {
            return Err(format!("android app {p:?} needs a package name and at least one certificate fingerprint"));
        }
        statements.push(Statement {
            relation: ["delegate_permission/common.handle_all_urls", "delegate_permission/common.get_login_creds"],
            target: Target { namespace: "android_app", package_name: p, sha256_cert_fingerprints: &fps },
        });
    }
    serde_json::to_vec(&statements).map(Some).map_err(|e| e.to_string())
}

/// Registers `GET /.well-known/assetlinks.json`.
pub fn assetlinks_route(router: &mut Router, body: Option<Vec<u8>>) {
    let body = body.map(bytes::Bytes::from);
    router.route("GET /.well-known/assetlinks.json", move |_, _| {
        let body = body.clone();
        async move {
            match body {
                Some(b) => {
                    let mut r = Response::new(full(b));
                    let h = r.headers_mut();
                    h.insert(CONTENT_TYPE, HeaderValue::from_static("application/json"));
                    h.insert(CACHE_CONTROL, HeaderValue::from_static("public, max-age=3600"));
                    r
                }
                None => aether_core::http::text(StatusCode::NOT_FOUND, "404 page not found"),
            }
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn assetlinks_go_vector() {
        let body = assetlinks_body(
            &["com.aether.messenger".into()],
            &["146de983c5730650d8eeb9952f34fc6416a08342e61dbea88a0496b23fcf44e5".into()],
        );
        let want = r#"[{"relation":["delegate_permission/common.handle_all_urls","delegate_permission/common.get_login_creds"],"target":{"namespace":"android_app","package_name":"com.aether.messenger","sha256_cert_fingerprints":["14:6D:E9:83:C5:73:06:50:D8:EE:B9:95:2F:34:FC:64:16:A0:83:42:E6:1D:BE:A8:8A:04:96:B2:3F:CF:44:E5"]}}]"#;
        assert_eq!(body.ok().flatten().map(String::from_utf8), Some(Ok(want.to_owned())));
        assert!(assetlinks_body(&["a".into()], &["abc".into()]).is_err());
        assert_eq!(assetlinks_body(&[], &[]), Ok(None));
    }
}
