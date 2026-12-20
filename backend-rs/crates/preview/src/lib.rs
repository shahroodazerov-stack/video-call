//! The link-preview privacy proxy (Go `internal/linkpreview`, contract 04 §3).
//!
//! `GET /v1/preview?url=…` → `{"url","title","description","site_name","thumb_hash","image_width","image_height"}`.
//! The gateway, not the phone, fetches the page, so the linked site never sees the user's address, cookies or
//! headers. The Open Graph image is reduced to a ~25-byte ThumbHash so the answer fits a 2G link (< 15 KiB).
//! Only public addresses on ports 80/443 are dialled, re-checked after DNS resolution and on every redirect hop.

mod decode;
mod entities;
mod fetch;
mod gostr;
mod gourl;
mod html;
mod mime;
mod netpolicy;
mod thumbhash;

pub use netpolicy::is_public;
pub use thumbhash::{ThumbHashError, thumb_hash};

use aether_core::http::{ApiError, Request, Response, full};
use aether_core::{Authenticator, Clock, Params, Router};
use fetch::{FetchError, Fetcher, Want};
use gourl::GoUrl;
use http::StatusCode;
use http::header::{CACHE_CONTROL, CONTENT_TYPE, HeaderValue};
use std::collections::{HashMap, VecDeque};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::sync::Semaphore;

/// `MaxResponseBytes`: the encoded preview is always shorter.
pub const MAX_RESPONSE_BYTES: usize = 15 << 10;
const MAX_HTML_BYTES: usize = 512 << 10;
const MAX_IMAGE_BYTES: usize = 2 << 20;
const MAX_TITLE_RUNES: usize = 300;
const MAX_DESC_RUNES: usize = 1000;
const MAX_SITE_RUNES: usize = 100;
/// One deadline shared by the page and the image fetch.
pub const FETCH_TIMEOUT: Duration = Duration::from_secs(8);
const CACHE_TTL_MS: i64 = 3600 * 1000;
const CACHE_ENTRIES: usize = 4096;
/// Image decodes run on the blocking pool one at a time: a 40-megapixel JPEG is the largest transient
/// allocation in the gateway, and two at once would double it.
const CONCURRENT_DECODES: usize = 1;

/// Test-only knobs (loopback upstreams, extra ports and trust roots); never set by the server binary.
#[derive(Debug, Default, Clone)]
pub struct TestHooks {
    /// URL-level ports admitted besides 80 and 443.
    pub extra_ports: Vec<u16>,
    /// Dial loopback upstreams (private and other non-public addresses stay blocked).
    pub allow_loopback: bool,
    /// Extra trusted roots for HTTPS upstreams.
    pub extra_roots: Vec<rustls_pki_types::CertificateDer<'static>>,
}

/// The preview response (before the size budget).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
struct Preview {
    url: Vec<u8>,
    title: Vec<u8>,
    description: Vec<u8>,
    site_name: Vec<u8>,
    thumb_hash: Vec<u8>,
    image_width: u32,
    image_height: u32,
}

impl Preview {
    /// Go `json.Marshal(Preview)`: declared field order, `omitempty`, Go string escaping, std base64 bytes.
    fn to_json(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(64 + self.url.len() + self.title.len() + self.description.len());
        out.extend_from_slice(b"{\"url\":");
        gostr::write_json_string(&mut out, &self.url);
        for (name, v) in [("title", &self.title), ("description", &self.description), ("site_name", &self.site_name)] {
            if !v.is_empty() {
                out.extend_from_slice(format!(",\"{name}\":").as_bytes());
                gostr::write_json_string(&mut out, v);
            }
        }
        if !self.thumb_hash.is_empty() {
            out.extend_from_slice(b",\"thumb_hash\":\"");
            out.extend_from_slice(aether_core::b64::encode(&self.thumb_hash).as_bytes());
            out.push(b'"');
        }
        for (name, v) in [("image_width", self.image_width), ("image_height", self.image_height)] {
            if v != 0 {
                out.extend_from_slice(format!(",\"{name}\":{v}").as_bytes());
            }
        }
        out.push(b'}');
        out
    }
}

/// Go `fitBudget`: drop the least useful content until the JSON is under [`MAX_RESPONSE_BYTES`].
fn fit_budget(mut p: Preview) -> Vec<u8> {
    for step in 0..5 {
        match step {
            1 => p.description = gostr::truncate(&p.description, MAX_DESC_RUNES / 4),
            2 => p.description.clear(),
            3 => p.title = gostr::truncate(&p.title, MAX_TITLE_RUNES / 4),
            4 => p.url = gostr::truncate(&p.url, 2048 / 4),
            _ => {}
        }
        let body = p.to_json();
        if body.len() < MAX_RESPONSE_BYTES {
            return body;
        }
    }
    Preview { url: gostr::truncate(&p.url, 256), ..Preview::default() }.to_json()
}

#[derive(Default)]
struct Cache {
    entries: HashMap<Vec<u8>, (Preview, i64)>,
    /// Insertion order (FIFO eviction; a refresh does not move a key).
    order: VecDeque<Vec<u8>>,
}

/// The proxy.
pub struct PreviewService {
    authn: Authenticator,
    clock: Clock,
    fetcher: Fetcher,
    extra_ports: Vec<u16>,
    cache: Mutex<Cache>,
    decodes: Arc<Semaphore>,
}

impl PreviewService {
    /// The production proxy.
    pub fn new(authn: Authenticator, clock: Clock) -> Result<Arc<Self>, String> {
        Self::with_hooks(authn, clock, TestHooks::default())
    }

    /// A proxy with test hooks (loopback upstreams); production code uses [`PreviewService::new`].
    pub fn with_hooks(authn: Authenticator, clock: Clock, hooks: TestHooks) -> Result<Arc<Self>, String> {
        let policy = netpolicy::Policy { extra_ports: hooks.extra_ports.clone(), allow_loopback: hooks.allow_loopback };
        let fetcher = Fetcher::new(policy, &hooks.extra_roots).map_err(|e| format!("preview tls: {e}"))?;
        Ok(Arc::new(PreviewService {
            authn,
            clock,
            fetcher,
            extra_ports: hooks.extra_ports,
            cache: Mutex::new(Cache::default()),
            decodes: Arc::new(Semaphore::new(CONCURRENT_DECODES)),
        }))
    }

    async fn preview(self: Arc<Self>, req: Request, _: Params) -> Response {
        if let Err(e) = self.authn.require(&req) {
            return e.into_response();
        }
        let raw = fetch::query_url(req.uri().query().unwrap_or("").as_bytes());
        let target = match netpolicy::validate(&raw, &self.extra_ports) {
            Ok(u) => u,
            Err(e) => return ApiError::new(StatusCode::BAD_REQUEST, "BAD_URL", e.0).into_response(),
        };
        let key = target.to_bytes();
        if let Some(p) = self.lookup(&key) {
            return respond(p);
        }
        let deadline = tokio::time::Instant::now() + FETCH_TIMEOUT;
        match self.fetch(&target, deadline).await {
            Ok(p) => {
                self.store(key, p.clone());
                respond(p)
            }
            Err(FetchError::Blocked) => ApiError::new(
                StatusCode::UNPROCESSABLE_ENTITY,
                "BLOCKED_DESTINATION",
                "destination is not a public web address",
            )
            .into_response(),
            Err(FetchError::WrongType) => {
                ApiError::new(StatusCode::UNPROCESSABLE_ENTITY, "NOT_HTML", "the link does not point to a web page")
                    .into_response()
            }
            Err(e) => {
                tracing::debug!(err = ?e, "preview: upstream failed");
                ApiError::new(StatusCode::BAD_GATEWAY, "UPSTREAM", "the page could not be fetched").into_response()
            }
        }
    }

    /// Go `fetch`: the page, its metadata, then (best effort) the image's ThumbHash.
    async fn fetch(&self, target: &GoUrl, deadline: tokio::time::Instant) -> Result<Preview, FetchError> {
        let page_want = Want {
            accept: "text/html,application/xhtml+xml",
            limit: MAX_HTML_BYTES,
            type_ok: mime::is_html,
            truncate: true,
        };
        let page = self.fetcher.get(target, &page_want, deadline).await?;
        let meta = html::parse_meta(&page.body);
        drop(page.body);
        let base = page.final_url;
        let site_name = if meta.og_site_name.is_empty() {
            base.hostname().strip_prefix(b"www.").unwrap_or(base.hostname()).to_vec()
        } else {
            meta.og_site_name.as_bytes().to_vec()
        };
        let mut p = Preview {
            url: base.to_bytes(),
            title: gostr::truncate(meta.title().as_bytes(), MAX_TITLE_RUNES),
            description: gostr::truncate(meta.description().as_bytes(), MAX_DESC_RUNES),
            site_name: gostr::truncate(&site_name, MAX_SITE_RUNES),
            ..Preview::default()
        };
        if let Some(canonical) = self.resolve(&base, meta.og_url.as_bytes()) {
            p.url = canonical.to_bytes();
        }
        if let Some(image) = self.resolve(&base, meta.image().as_bytes()) {
            // A broken or oversized image only costs the thumbnail, never the preview.
            let want = Want { accept: "image/*", limit: MAX_IMAGE_BYTES, type_ok: mime::is_image, truncate: false };
            if let Ok(img) = self.fetcher.get(&image, &want, deadline).await
                && let Some(thumb) = self.thumb(img.body, deadline).await
            {
                p.thumb_hash = thumb.hash;
                p.image_width = thumb.width;
                p.image_height = thumb.height;
            }
        }
        Ok(p)
    }

    async fn thumb(&self, data: Vec<u8>, deadline: tokio::time::Instant) -> Option<decode::Thumb> {
        let permit = tokio::time::timeout_at(deadline, self.decodes.clone().acquire_owned()).await.ok()?.ok()?;
        let task = tokio::task::spawn_blocking(move || {
            let _permit = permit;
            decode::decode_thumb(&data)
        });
        tokio::time::timeout_at(deadline, task).await.ok()?.ok()?.ok()
    }

    /// Go `resolve`: relative reference against the final URL, http(s) only, no userinfo, allowed port.
    fn resolve(&self, base: &GoUrl, reference: &[u8]) -> Option<GoUrl> {
        if reference.is_empty() {
            return None;
        }
        let mut u = base.join(reference).ok()?;
        if (u.scheme != b"http" && u.scheme != b"https") || u.has_user() {
            return None;
        }
        if !netpolicy::port_allowed(u.port(), &self.extra_ports) {
            return None;
        }
        u.clear_fragment();
        Some(u)
    }

    fn lookup(&self, key: &[u8]) -> Option<Preview> {
        let cache = self.cache.lock().ok()?;
        let (p, expires) = cache.entries.get(key)?;
        (self.clock.now_ms() <= *expires).then(|| p.clone())
    }

    fn store(&self, key: Vec<u8>, p: Preview) {
        let Ok(mut cache) = self.cache.lock() else { return };
        let expires = self.clock.now_ms().saturating_add(CACHE_TTL_MS);
        if cache.entries.insert(key.clone(), (p, expires)).is_none() {
            cache.order.push_back(key);
        }
        while cache.order.len() > CACHE_ENTRIES {
            if let Some(old) = cache.order.pop_front() {
                cache.entries.remove(&old);
            }
        }
    }
}

fn respond(p: Preview) -> Response {
    let mut r = Response::new(full(fit_budget(p)));
    let h = r.headers_mut();
    h.insert(CONTENT_TYPE, HeaderValue::from_static("application/json"));
    h.insert(CACHE_CONTROL, HeaderValue::from_static("private, max-age=3600"));
    r
}

/// Registers `GET /v1/preview` (HEAD is answered by the router).
pub fn routes(svc: &Arc<PreviewService>, r: &mut Router) {
    let s = svc.clone();
    r.route("GET /v1/preview", move |req, params| s.clone().preview(req, params));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn json_is_go_shaped_and_omits_empty_fields() {
        let p = Preview {
            url: b"http://h/canon?a=1&b=2".to_vec(),
            title: b"T".to_vec(),
            thumb_hash: vec![1, 2, 3],
            image_width: 320,
            image_height: 160,
            ..Preview::default()
        };
        assert_eq!(
            String::from_utf8(p.to_json()).unwrap(),
            r#"{"url":"http://h/canon?a=1\u0026b=2","title":"T","thumb_hash":"AQID","image_width":320,"image_height":160}"#
        );
        assert_eq!(Preview { url: b"u".to_vec(), ..Preview::default() }.to_json(), br#"{"url":"u"}"#);
    }

    #[test]
    fn budget_drops_fields_in_go_order() {
        // Contract §3.9 capture: 20 000-char URL + 300 `<` title + 1 000 `&` description → 982 bytes.
        let p = Preview {
            url: format!("http://h/{}", "a".repeat(20_000)).into_bytes(),
            title: "<".repeat(300).into_bytes(),
            description: "&".repeat(1000).into_bytes(),
            ..Preview::default()
        };
        let body = fit_budget(p);
        assert_eq!(body.len(), 982);
        let s = String::from_utf8(body).unwrap();
        assert!(!s.contains("description"));
        let v: serde_json::Value = serde_json::from_str(&s).unwrap();
        assert_eq!(v["title"].as_str().unwrap().chars().count(), 75);
        assert_eq!(v["url"].as_str().unwrap().chars().count(), 512);
    }
}
