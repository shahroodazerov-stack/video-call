//! The encrypted backup object store (contract 04 §2): one opaque namespace per account. Objects are stored,
//! checked, read, listed and deleted; clients delete the chunks and manifests of retired backup generations.

use crate::blobs::{self, BlobError, Blobs};
use crate::{MAX_BACKUP_OBJECT, MediaService, body};
use aether_core::http::{ApiError, Request, Response, empty, json, query_param};
use aether_core::{Params, Principal, Ulid};
use bytes::Bytes;
use http::StatusCode;
use http::header::{CACHE_CONTROL, CONTENT_TYPE, HeaderValue};
use http_body_util::BodyExt;
use std::io::{Read, Write};
use std::path::PathBuf;
use std::sync::Arc;

const MAX_LIST: usize = 100_000;
const MAX_NAME: usize = 256;

/// `^[a-z0-9]+(/[A-Za-z0-9._-]+)*$`, at most 256 bytes, no `..`.
pub(crate) fn valid_name(name: &str) -> bool {
    if name.len() > MAX_NAME || name.contains("..") {
        return false;
    }
    let mut segs = name.split('/');
    let first = segs.next().unwrap_or("");
    if first.is_empty() || !first.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit()) {
        return false;
    }
    segs.all(|s| !s.is_empty() && s.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-')))
}

fn bare(status: StatusCode) -> Response {
    let mut r = Response::new(empty());
    *r.status_mut() = status;
    r
}

fn invalid_name() -> Response {
    ApiError::invalid("invalid object name").into_response()
}

fn internal(msg: &'static str) -> Response {
    ApiError::new(StatusCode::INTERNAL_SERVER_ERROR, "internal", msg).into_response()
}

impl MediaService {
    fn object_path(&self, p: &Principal, name: &str) -> Option<PathBuf> {
        valid_name(name).then(|| Blobs::backup_path(&self.blobs.namespace_dir(&p.user_id.to_string()), name))
    }

    pub(crate) async fn backup_put(self: Arc<Self>, req: Request, params: Params) -> Response {
        let p = match self.principal(&req) {
            Ok(p) => p,
            Err(r) => return r,
        };
        let Some(path) = self.object_path(&p, params.get("name")) else { return invalid_name() };
        if self.store.space_low() {
            return ApiError::storage_full().into_response();
        }
        let too_large = || ApiError::new(StatusCode::PAYLOAD_TOO_LARGE, "too_large", "object exceeds the size limit");
        let over_quota =
            || ApiError::new(StatusCode::PAYLOAD_TOO_LARGE, "quota_exceeded", "the account's backup quota is used up");
        // Room left under the account's quota; the object being replaced frees its current size.
        let quota = self.backup_quota.load(std::sync::atomic::Ordering::Relaxed);
        let room = if quota == 0 {
            u64::MAX
        } else {
            let ns = self.blobs.namespace_dir(&p.user_id.to_string());
            let old = path.clone();
            let used = blobs::blocking(move || {
                let replaced = std::fs::metadata(&old).map(|m| m.len()).unwrap_or(0);
                Blobs::namespace_bytes(&ns).map(|n| n.saturating_sub(replaced))
            })
            .await;
            match used {
                Ok(used) if used >= quota => return over_quota().into_response(),
                Ok(used) => quota - used,
                Err(_) => return internal("store object"),
            }
        };
        // Stream to a temporary file: memory stays at one body frame whatever the object size.
        let blobs = self.blobs.clone();
        let target = path.clone();
        let Ok((file, tmp)) = blobs::blocking(move || blobs.create_tmp(&target)).await else {
            return internal("store object");
        };
        let mut file = Some(file);
        let mut body = req.into_body();
        let mut written = 0u64;
        let mut failed = None;
        while let Some(frame) = body.frame().await {
            let Ok(data) = frame.map(|f| f.into_data().unwrap_or_default()) else {
                failed = Some(too_large().into_response());
                break;
            };
            written += data.len() as u64;
            if written > MAX_BACKUP_OBJECT {
                failed = Some(too_large().into_response());
                break;
            }
            if written > room {
                failed = Some(over_quota().into_response());
                break;
            }
            let Some(mut f) = file.take() else { break };
            let res = tokio::task::spawn_blocking(move || f.write_all(&data).map(|()| f)).await;
            match res {
                Ok(Ok(f)) => file = Some(f),
                _ => {
                    failed = Some(internal("store object"));
                    break;
                }
            }
        }
        let blobs = self.blobs.clone();
        if let Some(r) = failed {
            drop(file);
            let _ = blobs::blocking(move || blobs.remove_all(&[tmp])).await;
            return r;
        }
        let Some(file) = file else { return internal("store object") };
        match blobs::blocking(move || blobs.commit(file, &tmp, &path)).await {
            Ok(()) => bare(StatusCode::NO_CONTENT),
            Err(_) => internal("store object"),
        }
    }

    pub(crate) async fn backup_head(self: Arc<Self>, req: Request, params: Params) -> Response {
        let p = match self.principal(&req) {
            Ok(p) => p,
            Err(r) => return r,
        };
        let Some(path) = self.object_path(&p, params.get("name")) else { return invalid_name() };
        match tokio::fs::metadata(&path).await {
            Ok(m) if m.is_file() => bare(StatusCode::OK),
            Ok(_) => bare(StatusCode::NOT_FOUND),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => bare(StatusCode::NOT_FOUND),
            Err(_) => bare(StatusCode::INTERNAL_SERVER_ERROR),
        }
    }

    pub(crate) async fn backup_get(self: Arc<Self>, req: Request, params: Params) -> Response {
        let p = match self.principal(&req) {
            Ok(p) => p,
            Err(r) => return r,
        };
        let Some(path) = self.object_path(&p, params.get("name")) else { return invalid_name() };
        let opened = blobs::blocking(move || {
            let f = std::fs::File::open(&path).map_err(|e| {
                if e.kind() == std::io::ErrorKind::NotFound { BlobError::NotFound } else { BlobError::Io(e) }
            })?;
            let len = f.metadata()?.len();
            if !f.metadata()?.is_file() {
                return Err(BlobError::NotFound);
            }
            if len > MAX_BACKUP_OBJECT {
                return Err(BlobError::TooLarge);
            }
            Ok((f, len))
        })
        .await;
        let (file, len) = match opened {
            Ok(v) => v,
            Err(BlobError::NotFound) => return ApiError::not_found().into_response(),
            Err(_) => return internal("read object"),
        };
        let (tx, body) = body::channel();
        tokio::spawn(async move {
            let mut file = Some(file);
            loop {
                let Some(mut f) = file.take() else { return };
                let res = tokio::task::spawn_blocking(move || {
                    let mut buf = vec![0u8; 64 << 10];
                    let n = f.read(&mut buf)?;
                    buf.truncate(n);
                    Ok::<_, std::io::Error>((f, buf))
                })
                .await;
                match res {
                    Ok(Ok((_, buf))) if buf.is_empty() => return,
                    Ok(Ok((f, buf))) => {
                        if tx.send(Ok(Bytes::from(buf))).await.is_err() {
                            return;
                        }
                        file = Some(f);
                    }
                    _ => {
                        let _ = tx.send(Err("backup read failed".into())).await;
                        return;
                    }
                }
            }
        });
        let mut r = Response::new(body);
        let h = r.headers_mut();
        h.insert(CONTENT_TYPE, HeaderValue::from_static("application/octet-stream"));
        h.insert(CACHE_CONTROL, HeaderValue::from_static("no-store"));
        if let Ok(v) = HeaderValue::from_str(&len.to_string()) {
            h.insert(http::header::CONTENT_LENGTH, v);
        }
        r
    }

    /// Deletes one object (idempotent: a missing object is 204 too), so a client can retire old backup generations
    /// and stay under its quota.
    pub(crate) async fn backup_delete(self: Arc<Self>, req: Request, params: Params) -> Response {
        let p = match self.principal(&req) {
            Ok(p) => p,
            Err(r) => return r,
        };
        let Some(path) = self.object_path(&p, params.get("name")) else { return invalid_name() };
        let blobs = self.blobs.clone();
        match blobs::blocking(move || blobs.remove_all(&[path])).await {
            Ok(()) => bare(StatusCode::NO_CONTENT),
            Err(_) => internal("delete object"),
        }
    }

    pub(crate) async fn backup_list(self: Arc<Self>, req: Request, _params: Params) -> Response {
        let p = match self.principal(&req) {
            Ok(p) => p,
            Err(r) => return r,
        };
        let prefix = query_param(req.uri(), "prefix").unwrap_or_default().into_owned();
        if prefix.contains("..") || prefix.len() > MAX_NAME {
            return ApiError::invalid("invalid prefix").into_response();
        }
        let ns = self.blobs.namespace_dir(&p.user_id.to_string());
        match blobs::blocking(move || Blobs::list_backup(&ns, &prefix, MAX_LIST)).await {
            Ok(names) => {
                #[derive(serde::Serialize)]
                struct List {
                    names: Vec<String>,
                }
                json(StatusCode::OK, &List { names })
            }
            Err(_) => internal("list objects"),
        }
    }

    /// Deletes the account's whole namespace; returns the number of objects removed.
    pub(crate) async fn purge_backup(&self, user: Ulid) -> Result<u64, String> {
        let ns = self.blobs.namespace_dir(&user.to_string());
        let blobs = self.blobs.clone();
        blobs::blocking(move || {
            let names = Blobs::list_backup(&ns, "", usize::MAX)?;
            let n = names.len() as u64;
            match std::fs::remove_dir_all(&ns) {
                Ok(()) => {}
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
                Err(e) => return Err(e.into()),
            }
            let _ = blobs.remove_all(&[]);
            Ok(n)
        })
        .await
        .map_err(|e| e.to_string())
    }
}

#[cfg(test)]
mod tests {
    use super::valid_name;

    #[test]
    fn names_follow_the_go_regex() {
        for ok in ["latest", "chunk/ab12", "chunk/AB.c_d-e", "manifest/2026/01", &"a".repeat(256)] {
            assert!(valid_name(ok), "{ok}");
        }
        for bad in ["Chunk/AB", "chunk/", "chunk/a b", "chunk/a..b", "", &"a".repeat(257), "chunk//x", "/x"] {
            assert!(!valid_name(bad), "{bad}");
        }
    }
}
