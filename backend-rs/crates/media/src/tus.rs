//! tus 1.0.0 upload endpoints (contract 04 §1.4–§1.9).

use crate::blobs;
use crate::checkpoint::{self, Step};
use crate::{CHUNK_SIZE, MAX_UPLOAD_SIZE, MediaService, RETENTION_MS, httpdate, random_id};
use aether_core::http::{ApiError, Request, Response, empty};
use aether_core::{Params, Ulid};
use aether_store::{MediaChunk, MediaObject, StoreError};
use http::header::{CACHE_CONTROL, CONTENT_TYPE, HeaderValue, LOCATION};
use http::{HeaderMap, StatusCode};
use sha2::{Digest, Sha256};
use std::sync::Arc;

const TUS_VERSION: &str = "1.0.0";
const OFFSET_OCTETS: &str = "application/offset+octet-stream";

fn hv(s: &str) -> HeaderValue {
    HeaderValue::from_str(s).unwrap_or_else(|_| HeaderValue::from_static(""))
}

fn tus_headers(h: &mut HeaderMap) {
    h.insert("tus-resumable", HeaderValue::from_static(TUS_VERSION));
    h.insert(CACHE_CONTROL, HeaderValue::from_static("no-store"));
}

fn upload_headers(h: &mut HeaderMap, m: &MediaObject) {
    tus_headers(h);
    h.insert("upload-offset", HeaderValue::from(m.received));
    h.insert("upload-length", HeaderValue::from(m.total_size));
    h.insert("upload-expires", hv(&httpdate::format(m.expires_at.div_euclid(1000))));
}

fn tus_error(status: u16, code: &'static str, message: impl Into<std::borrow::Cow<'static, str>>) -> Response {
    let mut r =
        ApiError::new(StatusCode::from_u16(status).unwrap_or(StatusCode::BAD_REQUEST), code, message).into_response();
    tus_headers(r.headers_mut());
    r
}

fn storage_full() -> Response {
    let mut r = ApiError::storage_full().into_response();
    tus_headers(r.headers_mut());
    r
}

fn with_upload(mut r: Response, m: &MediaObject) -> Response {
    upload_headers(r.headers_mut(), m);
    r
}

fn status(code: StatusCode) -> Response {
    let mut r = Response::new(empty());
    *r.status_mut() = code;
    r
}

fn check_tus(req: &Request) -> Result<(), Response> {
    if req.headers().get("tus-resumable").is_some_and(|v| v.as_bytes() == TUS_VERSION.as_bytes()) {
        return Ok(());
    }
    let mut r = tus_error(412, "tus_version", "Tus-Resumable: 1.0.0 required");
    r.headers_mut().insert("tus-version", HeaderValue::from_static(TUS_VERSION));
    Err(r)
}

fn header<'a>(req: &'a Request, name: &str) -> &'a str {
    req.headers().get(name).and_then(|v| v.to_str().ok()).unwrap_or("")
}

/// `Upload-Checksum: sha256 <std base64>` → the 32-byte digest.
fn parse_checksum(v: &str) -> Option<[u8; 32]> {
    let (alg, value) = v.trim().split_once(' ')?;
    if !alg.eq_ignore_ascii_case("sha256") {
        return None;
    }
    let cleaned: String = value.trim().chars().filter(|c| *c != '\r' && *c != '\n').collect();
    aether_core::b64::decode_std(&cleaned).ok()?.try_into().ok()
}

fn checkpoint_headers(response: &mut Response, position: usize) {
    let h = response.headers_mut();
    h.insert("aether-checkpoint", HeaderValue::from_static(checkpoint::VERSION));
    h.insert("aether-prefix", HeaderValue::from(position as u64));
}

fn chunk_key(id: &Ulid, index: i64) -> String {
    format!("media/{id}/{index}")
}

impl MediaService {
    pub(crate) async fn tus_options(self: Arc<Self>, _req: Request, _p: Params) -> Response {
        let mut r = status(StatusCode::NO_CONTENT);
        let h = r.headers_mut();
        tus_headers(h);
        h.insert("aether-chunk-size", HeaderValue::from_static("65536"));
        h.insert("tus-checksum-algorithm", HeaderValue::from_static("sha256"));
        h.insert("tus-extension", HeaderValue::from_static("creation,checksum,termination,expiration"));
        h.insert("tus-max-size", HeaderValue::from_static("2147483648"));
        h.insert("tus-version", HeaderValue::from_static(TUS_VERSION));
        r
    }

    pub(crate) async fn tus_create(self: Arc<Self>, req: Request, _p: Params) -> Response {
        let p = match self.principal(&req) {
            Ok(p) => p,
            Err(r) => return r,
        };
        if let Err(r) = check_tus(&req) {
            return r;
        }
        if !header(&req, "upload-defer-length").is_empty() {
            return tus_error(400, "defer_unsupported", "Upload-Length is required");
        }
        let size = match header(&req, "upload-length").parse::<i64>() {
            Ok(n) if n > 0 => n,
            _ => return tus_error(400, "bad_length", "Upload-Length must be a positive integer"),
        };
        if size > MAX_UPLOAD_SIZE {
            return tus_error(413, "too_large", "Upload-Length exceeds Tus-Max-Size");
        }
        let now = self.now();
        let m = MediaObject {
            id: random_id(now),
            owner_id: p.user_id,
            total_size: size,
            chunk_size: CHUNK_SIZE as i32,
            chunk_count: ((size + CHUNK_SIZE as i64 - 1) / CHUNK_SIZE as i64) as i32,
            received: 0,
            completed_at: 0,
            created_at: now,
            expires_at: now + RETENTION_MS,
        };
        if let Err(e) = self.store.create_media(m).await {
            if e == StoreError::Full {
                return storage_full();
            }
            if e == StoreError::QuotaExceeded {
                return tus_error(
                    413,
                    "quota_exceeded",
                    "the account's media quota is used up; older uploads expire after 30 days",
                );
            }
            tracing::warn!(error = %e, "media: create upload failed");
            return tus_error(500, "internal", "internal error");
        }
        let mut r = status(StatusCode::CREATED);
        let h = r.headers_mut();
        tus_headers(h);
        h.insert(LOCATION, hv(&format!("{}/v1/media/uploads/{}", self.public_url, m.id)));
        h.insert("upload-offset", HeaderValue::from_static("0"));
        h.insert("upload-expires", hv(&httpdate::format(m.expires_at.div_euclid(1000))));
        h.insert(http::header::CONTENT_LENGTH, HeaderValue::from_static("0"));
        r
    }

    /// The caller's upload `id`, or the 404/410 answer.
    fn owned(&self, id: &str, owner: Ulid) -> Result<MediaObject, Response> {
        let not_found = || tus_error(404, "not_found", "no such upload");
        let id = Ulid::parse(id).map_err(|_| not_found())?;
        let m = match self.store.get_media(id) {
            Ok(m) if m.owner_id == owner => m,
            Ok(_) | Err(StoreError::NotFound) => return Err(not_found()),
            Err(e) => {
                tracing::warn!(error = %e, "media: lookup failed");
                return Err(tus_error(500, "internal", "internal error"));
            }
        };
        if self.now() > m.expires_at {
            return Err(tus_error(410, "expired", "upload expired"));
        }
        Ok(m)
    }

    pub(crate) async fn tus_head(self: Arc<Self>, req: Request, params: Params) -> Response {
        let p = match self.principal(&req) {
            Ok(p) => p,
            Err(r) => return r,
        };
        if let Err(r) = check_tus(&req) {
            return r;
        }
        let m = match self.owned(params.get("id"), p.user_id) {
            Ok(m) => m,
            Err(r) => return r,
        };
        let mut response = with_upload(status(StatusCode::OK), &m);
        if header(&req, "aether-checkpoint") == checkpoint::VERSION
            && m.received == 0
            && m.total_size <= CHUNK_SIZE as i64
        {
            let Some(digest) = parse_checksum(header(&req, "aether-object-checksum")) else {
                return tus_error(400, "object_checksum", "missing object digest");
            };
            let blobs = self.blobs.clone();
            let result = blobs::blocking(move || checkpoint::position(&blobs, m.id, &digest)).await;
            let Ok(position) = result else {
                return tus_error(503, "storage", "checkpoint unavailable");
            };
            checkpoint_headers(&mut response, position);
        }
        response
    }

    pub(crate) async fn tus_patch(self: Arc<Self>, req: Request, params: Params) -> Response {
        let p = match self.principal(&req) {
            Ok(p) => p,
            Err(r) => return r,
        };
        if let Err(r) = check_tus(&req) {
            return r;
        }
        let ct = header(&req, CONTENT_TYPE.as_str());
        if ct.split(';').next().unwrap_or("").trim() != OFFSET_OCTETS {
            return tus_error(415, "content_type", "Content-Type must be application/offset+octet-stream");
        }
        let Ok(id) = Ulid::parse(params.get("id")) else {
            return tus_error(404, "not_found", "no such upload");
        };
        let _guard = self.patch_lock(&id).lock().await;
        let m = match self.owned(params.get("id"), p.user_id) {
            Ok(m) => m,
            Err(r) => return r,
        };
        let offset = match header(&req, "upload-offset").parse::<i64>() {
            Ok(o) if o >= 0 => o,
            _ => return tus_error(400, "bad_offset", "Upload-Offset required"),
        };
        if offset != m.received {
            let r = tus_error(409, "offset_mismatch", "Upload-Offset does not match the stored offset");
            return with_upload(r, &m);
        }
        if m.completed_at != 0 {
            return with_upload(tus_error(409, "complete", "upload already complete"), &m);
        }
        let Some(want) = parse_checksum(header(&req, "upload-checksum")) else {
            return tus_error(400, "checksum_required", "Upload-Checksum: sha256 <base64> required for every chunk");
        };
        let expected = (m.total_size - offset).min(CHUNK_SIZE as i64) as usize;
        let range = if req.headers().contains_key("aether-checkpoint") {
            if header(&req, "aether-checkpoint") != checkpoint::VERSION
                || offset != 0
                || m.total_size > CHUNK_SIZE as i64
            {
                return tus_error(400, "checkpoint", "unsupported checkpoint mode");
            }
            let Some(digest) = parse_checksum(header(&req, "aether-object-checksum")) else {
                return tus_error(400, "object_checksum", "missing object digest");
            };
            let Ok(start) = header(&req, "aether-prefix").parse::<usize>() else {
                return tus_error(400, "prefix", "missing prefix");
            };
            Some((digest, start))
        } else {
            None
        };
        let bound = if range.is_some() { checkpoint::MAX_PART } else { CHUNK_SIZE };
        let mut body = match read_limited(req.into_body(), bound + 1).await {
            Ok(b) => b,
            Err(()) => return tus_error(400, "read", "could not read chunk"),
        };
        if range.is_none() && body.len() != expected {
            return tus_error(400, "chunk_size", format!("each PATCH carries exactly one chunk of {expected} bytes"));
        }
        let mut digest: [u8; 32] = Sha256::digest(&body).into();
        if !bool::from(subtle::ConstantTimeEq::ct_eq(&digest[..], &want[..])) {
            return tus_error(460, "checksum_mismatch", "chunk SHA-256 does not match Upload-Checksum");
        }
        // The blobs share the database's disk: stop before writing the chunk file, not after.
        if self.store.space_low() {
            return storage_full();
        }
        if let Some((full, start)) = range {
            let blobs = self.blobs.clone();
            let step = blobs::blocking(move || checkpoint::stage(&blobs, id, &full, expected, start, &body)).await;
            match step {
                Ok(Step::Pending(position)) => {
                    let mut response = with_upload(status(StatusCode::NO_CONTENT), &m);
                    checkpoint_headers(&mut response, position);
                    return response;
                }
                Ok(Step::Complete(bytes)) => {
                    body = bytes;
                    digest = full;
                }
                Ok(Step::Conflict) => return tus_error(409, "prefix", "recheck checkpoint"),
                Ok(Step::Invalid) => return tus_error(400, "range", "invalid checkpoint range"),
                Ok(Step::Corrupt) => return tus_error(460, "object_checksum", "object digest mismatch"),
                Err(_) => return tus_error(503, "storage", "checkpoint unavailable"),
            }
        }
        let index = offset / CHUNK_SIZE as i64;
        let key = chunk_key(&m.id, index);
        let path = match self.blobs.path(&key) {
            Ok(p) => p,
            Err(_) => return tus_error(500, "internal", "internal error"),
        };
        let blobs = self.blobs.clone();
        if let Err(e) = blobs::blocking(move || blobs.write_atomic(&path, &body)).await {
            tracing::warn!(error = %e, "media: chunk write failed");
            return tus_error(503, "storage", "chunk storage unavailable");
        }
        let chunk = MediaChunk {
            media_id: m.id,
            index: index as i32,
            size: expected as i32,
            sha256: digest.to_vec(),
            object_key: key,
        };
        match self.store.put_chunk(chunk, self.now()).await {
            Ok(updated) => {
                if updated.total_size <= CHUNK_SIZE as i64 {
                    let blobs = self.blobs.clone();
                    let _ = blobs::blocking(move || blobs.remove_all(&[blobs.path(&checkpoint::key(id))?])).await;
                }
                with_upload(status(StatusCode::NO_CONTENT), &updated)
            }
            Err(StoreError::Conflict) => {
                tus_error(409, "chunk_conflict", "chunk already stored with a different digest")
            }
            Err(StoreError::Full) => storage_full(),
            Err(e) => {
                tracing::warn!(error = %e, "media: record chunk failed");
                tus_error(500, "internal", "internal error")
            }
        }
    }

    pub(crate) async fn tus_delete(self: Arc<Self>, req: Request, params: Params) -> Response {
        let p = match self.principal(&req) {
            Ok(p) => p,
            Err(r) => return r,
        };
        if let Err(r) = check_tus(&req) {
            return r;
        }
        let m = match self.owned(params.get("id"), p.user_id) {
            Ok(m) => m,
            Err(r) => return r,
        };
        let _guard = self.patch_lock(&m.id).lock().await;
        let chunks = match self.store.chunks(m.id) {
            Ok(c) => c,
            Err(StoreError::NotFound) => Vec::new(),
            Err(_) => return tus_error(500, "internal", "internal error"),
        };
        let mut paths: Vec<_> = chunks.iter().filter_map(|c| self.blobs.path(&c.object_key).ok()).collect();
        if let Ok(path) = self.blobs.path(&checkpoint::key(m.id)) {
            paths.push(path);
        }
        let blobs = self.blobs.clone();
        if blobs::blocking(move || blobs.remove_all(&paths)).await.is_err() {
            return tus_error(503, "storage", "chunk storage unavailable");
        }
        match self.store.delete_media(m.id).await {
            Ok(()) | Err(StoreError::NotFound) => {}
            Err(_) => return tus_error(500, "internal", "internal error"),
        }
        let mut r = status(StatusCode::NO_CONTENT);
        tus_headers(r.headers_mut());
        r
    }
}

/// Reads a request body, stopping once more than `limit` bytes arrived (the caller then sees a size mismatch).
pub(crate) async fn read_limited(mut body: aether_core::http::Body, limit: usize) -> Result<Vec<u8>, ()> {
    let mut out = Vec::new();
    while let Some(frame) = aether_core::http::next_frame(&mut body).await {
        let frame = frame.map_err(|_| ())?;
        if let Ok(data) = frame.into_data() {
            let room = limit.saturating_sub(out.len());
            out.extend_from_slice(&data[..data.len().min(room)]);
            if out.len() >= limit {
                break;
            }
        }
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::parse_checksum;

    #[test]
    fn checksum_header_rules() {
        let b64 = "S2QNhas7ow/QLJ/J20qJKPQWMirScCLqWKZaruaKTfI=";
        assert!(parse_checksum(&format!("sha256 {b64}")).is_some());
        assert!(parse_checksum(&format!("  SHA256   {b64} ")).is_some());
        assert!(parse_checksum(&format!("sha256\t{b64}")).is_none(), "tab is not a separator");
        assert!(parse_checksum(&format!("md5 {b64}")).is_none());
        assert!(parse_checksum(&format!("sha256 {}", b64.trim_end_matches('='))).is_none(), "padding required");
        assert!(parse_checksum("sha256 AAAA").is_none(), "32 bytes required");
        assert!(parse_checksum("").is_none());
    }

    #[test]
    fn hostile_checksum_headers_never_panic() {
        let mut rng = aether_core::fuzz::Rng::new(0x75);
        let good = b"sha256 47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU=";
        rng.exercise(&[good], 10_000, 80, |b| {
            if let Some(d) = parse_checksum(&String::from_utf8_lossy(b)) {
                assert_eq!(d.len(), 32);
            }
        });
    }
}
