//! Opt-in checkpoints for one encrypted storage chunk. A prefix never gets a media row.
use crate::CHUNK_SIZE;
use crate::blobs::{BlobError, Blobs};
use aether_core::Ulid;
use sha2::{Digest, Sha256};
use std::path::Path;

pub(crate) const VERSION: &str = "v1";
pub(crate) const MAX_PART: usize = 4096;
const MIN_PART: usize = 256;
const TAG: usize = 32;

pub(crate) fn key(id: Ulid) -> String {
    format!("media/{id}/prefix-v1")
}

pub(crate) enum Step {
    Pending(usize),
    Complete(Vec<u8>),
    Conflict,
    Corrupt,
    Invalid,
}

fn read(path: &Path, digest: &[u8; TAG]) -> Result<Vec<u8>, BlobError> {
    match Blobs::read_capped(path, (TAG + CHUNK_SIZE) as u64) {
        Ok(bytes) if bytes.starts_with(digest) => Ok(bytes[TAG..].to_vec()),
        Ok(_) | Err(BlobError::NotFound) => Ok(Vec::new()),
        Err(e) => Err(e),
    }
}

pub(crate) fn position(blobs: &Blobs, id: Ulid, digest: &[u8; TAG]) -> Result<usize, BlobError> {
    Ok(read(&blobs.path(&key(id))?, digest)?.len())
}

/// Called under the upload's PATCH lock after authenticating the owner and checking this part.
pub(crate) fn stage(
    blobs: &Blobs,
    id: Ulid,
    digest: &[u8; TAG],
    total: usize,
    offset: usize,
    part: &[u8],
) -> Result<Step, BlobError> {
    if total > CHUNK_SIZE || offset >= total || part.is_empty() || part.len() > MAX_PART || part.len() > total - offset
    {
        return Ok(Step::Invalid);
    }
    let path = blobs.path(&key(id))?;
    let mut prefix = read(&path, digest)?;
    if prefix.len() != offset {
        return Ok(Step::Conflict);
    }
    prefix.extend_from_slice(part);
    if prefix.len() == total {
        let actual: [u8; TAG] = Sha256::digest(&prefix).into();
        if actual != *digest {
            blobs.remove_all(&[path])?;
            return Ok(Step::Corrupt);
        }
        return Ok(Step::Complete(prefix));
    }
    if part.len() < MIN_PART {
        return Ok(Step::Invalid);
    }
    let bytes = [&digest[..], &prefix].concat();
    blobs.write_atomic(&path, &bytes)?;
    Ok(Step::Pending(prefix.len()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn resume_after_reopen_and_replay() {
        let data = vec![42; 5003];
        let digest: [u8; TAG] = Sha256::digest(&data).into();
        for size in [256, 512, 1024, 4096] {
            let tmp = tempfile::tempdir().unwrap();
            let id = Ulid::new();
            let mut end = 0;
            for part in data.chunks(size) {
                let blobs = Blobs::open(tmp.path(), true).unwrap();
                assert_eq!(position(&blobs, id, &digest).unwrap(), end);
                let result = stage(&blobs, id, &digest, data.len(), end, part).unwrap();
                if end + part.len() == data.len() {
                    assert!(matches!(result, Step::Complete(bytes) if bytes == data));
                } else {
                    assert!(matches!(result, Step::Pending(n) if n == end + part.len()));
                    let replay = stage(&blobs, id, &digest, data.len(), end, part).unwrap();
                    assert!(matches!(replay, Step::Conflict));
                }
                end += part.len();
            }
        }
    }

    #[test]
    fn rejects_holes_short_writes_and_mixed_content() {
        let tmp = tempfile::tempdir().unwrap();
        let blobs = Blobs::open(tmp.path(), true).unwrap();
        let id = Ulid::new();
        let put = |n, bytes: &[u8]| stage(&blobs, id, &[1; TAG], 512, n, bytes).unwrap();
        assert!(matches!(put(256, &[1; 256]), Step::Conflict));
        assert!(matches!(put(0, &[1]), Step::Invalid));
        assert!(matches!(put(0, &[1; 256]), Step::Pending(256)));
        assert_eq!(position(&blobs, id, &[2; TAG]).unwrap(), 0);
        assert!(matches!(put(256, &[2; 256]), Step::Corrupt));
        assert_eq!(position(&blobs, id, &[1; TAG]).unwrap(), 0);
    }
}
