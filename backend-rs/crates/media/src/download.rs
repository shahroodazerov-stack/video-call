//! Signed download URLs and ranged downloads (contract 04 §1.10–§1.12).

use crate::blobs::Blobs;
use crate::serve::{Decision, Range, decide};
use crate::signer::UrlError;
use crate::{CHUNK_SIZE, MediaService, body, httpdate};
use aether_core::http::{ApiError, Request, Response, empty, full, json, query_param};
use aether_core::{Params, Ulid};
use aether_store::{MediaChunk, MediaObject, StoreError};
use bytes::Bytes;
use http::header::{self, HeaderValue};
use http::{Method, StatusCode};
use sha2::{Digest, Sha256};
use std::sync::Arc;

fn no_such_media() -> Response {
    ApiError::new(StatusCode::NOT_FOUND, "not_found", "no such media").into_response()
}

fn incomplete() -> Response {
    ApiError::new(StatusCode::CONFLICT, "incomplete", "upload not complete").into_response()
}

fn hv(s: &str) -> HeaderValue {
    HeaderValue::from_str(s).unwrap_or_else(|_| HeaderValue::from_static(""))
}

impl MediaService {
    /// An existing, unexpired object (404 otherwise; lookup failures are 500).
    fn live_media(&self, id: Ulid) -> Result<MediaObject, Response> {
        match self.store.get_media(id) {
            Ok(m) if self.now() <= m.expires_at => Ok(m),
            Ok(_) | Err(StoreError::NotFound) => Err(no_such_media()),
            Err(e) => {
                tracing::warn!(error = %e, "media: lookup failed");
                Err(ApiError::internal().into_response())
            }
        }
    }

    pub(crate) async fn sign_url(self: Arc<Self>, req: Request, params: Params) -> Response {
        if let Err(r) = self.principal(&req) {
            return r;
        }
        let Ok(id) = Ulid::parse(params.get("id")) else { return no_such_media() };
        let m = match self.live_media(id) {
            Ok(m) => m,
            Err(r) => return r,
        };
        if m.completed_at == 0 {
            return incomplete();
        }
        let (exp, sig) = self.signer.sign(&id, self.now());
        // Opt-in, single-chunk only. Reuse signed GET validation and the exact
        // same integrity-checked stream. Do not forward bearer or range headers.
        let inline = req.headers().get("aether-object").is_some_and(|v| v == "inline-v1");
        if inline && (1..=1024).contains(&m.total_size) && m.chunk_count == 1 {
            let path = format!("/v1/media/{id}?exp={exp}&sig={sig}");
            let Ok(get) = http::Request::builder().method(Method::GET).uri(path).body(full(Vec::new())) else {
                return ApiError::internal().into_response();
            };
            let mut response = self.download(get, params).await;
            if response.status() == StatusCode::OK {
                let headers = response.headers_mut();
                headers.insert("aether-object", HeaderValue::from_static("inline-v1"));
                headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("private, no-store, no-transform"));
            }
            return response;
        }
        #[derive(serde::Serialize)]
        struct SignedUrl {
            url: String,
            expires_at: i64,
        }
        let url = format!("{}/v1/media/{id}?exp={exp}&sig={sig}", self.public_url);
        json(StatusCode::OK, &SignedUrl { url, expires_at: exp })
    }

    pub(crate) async fn download(self: Arc<Self>, req: Request, params: Params) -> Response {
        let Ok(id) = Ulid::parse(params.get("id")) else { return no_such_media() };
        let uri = req.uri();
        let exp = query_param(uri, "exp").unwrap_or_default();
        let sig = query_param(uri, "sig").unwrap_or_default();
        match self.signer.verify(&id, &exp, &sig, self.now().div_euclid(1000)) {
            Ok(()) => {}
            Err(UrlError::Expired) => {
                return ApiError::new(StatusCode::GONE, "expired", "download URL expired").into_response();
            }
            Err(UrlError::Signature) => {
                return ApiError::new(StatusCode::FORBIDDEN, "bad_signature", "invalid download URL").into_response();
            }
        }
        let m = match self.live_media(id) {
            Ok(m) => m,
            Err(r) => return r,
        };
        if m.completed_at == 0 {
            return incomplete();
        }
        let chunks = match self.store.chunks(id) {
            Ok(c) => c,
            Err(_) => return ApiError::internal().into_response(),
        };
        if chunks.len() != m.chunk_count as usize || chunks.iter().enumerate().any(|(i, c)| c.index as usize != i) {
            tracing::error!(media = %id, "media object inconsistent");
            return ApiError::internal().into_response();
        }
        self.serve_object(req.method(), req.headers(), &m, chunks)
    }

    fn serve_object(&self, method: &Method, h: &http::HeaderMap, m: &MediaObject, chunks: Vec<MediaChunk>) -> Response {
        let mut manifest = Sha256::new();
        for c in &chunks {
            manifest.update(&c.sha256);
        }
        let manifest: [u8; 32] = manifest.finalize().into();
        let mut etag = String::with_capacity(34);
        etag.push('"');
        aether_core::hex::push(&mut etag, &manifest[..16]);
        etag.push('"');
        let modified = m.completed_at.div_euclid(1000);
        let size = m.total_size as u64;
        let mut headers = http::HeaderMap::new();
        headers.insert(header::CONTENT_TYPE, HeaderValue::from_static("application/octet-stream"));
        headers.insert(header::ETAG, hv(&etag));
        headers.insert("aether-chunk-size", HeaderValue::from_static("65536"));
        headers.insert("aether-chunk-manifest-sha256", hv(&aether_core::b64::encode(&manifest)));
        headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("private, max-age=0, no-transform"));
        headers.insert(header::LAST_MODIFIED, hv(&httpdate::format(modified)));
        let respond = |status: StatusCode, body, mut headers: http::HeaderMap| {
            let mut r = Response::new(body);
            *r.status_mut() = status;
            std::mem::swap(r.headers_mut(), &mut headers);
            r
        };
        let head = *method == Method::HEAD;
        match decide(method, h, size, &etag, modified) {
            Decision::NotModified => {
                for k in [header::CONTENT_TYPE, header::CONTENT_LENGTH, header::CONTENT_ENCODING, header::LAST_MODIFIED]
                {
                    headers.remove(k);
                }
                respond(StatusCode::NOT_MODIFIED, empty(), headers)
            }
            Decision::PreconditionFailed => {
                headers.insert(header::CONTENT_LENGTH, HeaderValue::from_static("0"));
                respond(StatusCode::PRECONDITION_FAILED, empty(), headers)
            }
            Decision::Unsatisfiable(no_overlap) => {
                for k in [header::CACHE_CONTROL, header::ETAG, header::LAST_MODIFIED] {
                    headers.remove(k);
                }
                headers.insert(header::CONTENT_TYPE, HeaderValue::from_static("text/plain; charset=utf-8"));
                headers.insert("x-content-type-options", HeaderValue::from_static("nosniff"));
                let msg = if no_overlap {
                    headers.insert(header::CONTENT_RANGE, hv(&format!("bytes */{size}")));
                    "invalid range: failed to overlap\n"
                } else {
                    "invalid range\n"
                };
                respond(StatusCode::RANGE_NOT_SATISFIABLE, full(msg), headers)
            }
            Decision::Full => {
                headers.insert(header::ACCEPT_RANGES, HeaderValue::from_static("bytes"));
                headers.insert(header::CONTENT_LENGTH, HeaderValue::from(size));
                let body =
                    if head { empty() } else { self.stream(chunks, vec![Piece::Range(Range { start: 0, len: size })]) };
                respond(StatusCode::OK, body, headers)
            }
            Decision::Partial(ranges) if ranges.len() == 1 => {
                let r = ranges[0];
                headers.insert(header::ACCEPT_RANGES, HeaderValue::from_static("bytes"));
                headers.insert(header::CONTENT_RANGE, hv(&content_range(r, size)));
                headers.insert(header::CONTENT_LENGTH, HeaderValue::from(r.len));
                let body = if head { empty() } else { self.stream(chunks, vec![Piece::Range(r)]) };
                respond(StatusCode::PARTIAL_CONTENT, body, headers)
            }
            Decision::Partial(ranges) => {
                let boundary = aether_core::hex::encode(&aether_core::rand::bytes::<30>());
                let mut pieces = Vec::with_capacity(ranges.len() * 2 + 1);
                let mut total = 0u64;
                for (i, r) in ranges.iter().enumerate() {
                    let lead = if i == 0 { "" } else { "\r\n" };
                    let part = format!(
                        "{lead}--{boundary}\r\nContent-Range: {}\r\nContent-Type: application/octet-stream\r\n\r\n",
                        content_range(*r, size)
                    );
                    total += part.len() as u64 + r.len;
                    pieces.push(Piece::Literal(Bytes::from(part)));
                    pieces.push(Piece::Range(*r));
                }
                let end = format!("\r\n--{boundary}--\r\n");
                total += end.len() as u64;
                pieces.push(Piece::Literal(Bytes::from(end)));
                headers.insert(header::ACCEPT_RANGES, HeaderValue::from_static("bytes"));
                headers.insert(header::CONTENT_TYPE, hv(&format!("multipart/byteranges; boundary={boundary}")));
                headers.insert(header::CONTENT_LENGTH, HeaderValue::from(total));
                let body = if head { empty() } else { self.stream(chunks, pieces) };
                respond(StatusCode::PARTIAL_CONTENT, body, headers)
            }
        }
    }

    /// Streams `pieces`, reading and re-verifying each needed chunk; an unreadable or altered chunk aborts the body.
    fn stream(&self, chunks: Vec<MediaChunk>, pieces: Vec<Piece>) -> aether_core::http::Body {
        let (tx, body) = body::channel();
        let blobs = self.blobs.clone();
        tokio::spawn(async move {
            for piece in pieces {
                let r = match piece {
                    Piece::Literal(b) => {
                        if tx.send(Ok(b)).await.is_err() {
                            return;
                        }
                        continue;
                    }
                    Piece::Range(r) => r,
                };
                let mut pos = r.start;
                let end = r.start + r.len;
                while pos < end {
                    let i = (pos / CHUNK_SIZE as u64) as usize;
                    let Some(c) = chunks.get(i) else { return };
                    let data = match read_chunk(&blobs, c).await {
                        Ok(d) => d,
                        Err(e) => {
                            tracing::error!(key = %c.object_key, error = %e, "media: chunk unreadable during download");
                            let _ = tx.send(Err(e.into())).await;
                            return;
                        }
                    };
                    let base = i as u64 * CHUNK_SIZE as u64;
                    let from = (pos - base) as usize;
                    let to = ((end - base) as usize).min(data.len());
                    let slice = data.slice(from..to);
                    pos += slice.len() as u64;
                    if tx.send(Ok(slice)).await.is_err() {
                        return;
                    }
                }
            }
        });
        body
    }
}

enum Piece {
    Literal(Bytes),
    Range(Range),
}

fn content_range(r: Range, size: u64) -> String {
    format!("bytes {}-{}/{size}", r.start, (r.start + r.len).wrapping_sub(1))
}

async fn read_chunk(blobs: &Arc<Blobs>, c: &MediaChunk) -> Result<Bytes, String> {
    let path = blobs.path(&c.object_key).map_err(|e| e.to_string())?;
    let data = crate::blobs::blocking(move || Blobs::read_capped(&path, CHUNK_SIZE as u64))
        .await
        .map_err(|e| e.to_string())?;
    if data.len() != c.size as usize || Sha256::digest(&data)[..] != c.sha256[..] {
        return Err("chunk integrity check failed".into());
    }
    Ok(Bytes::from(data))
}
