//! Encryption of the parts of a backup that the gateway can read: the database and its secrets
//! (`AETHER_BACKUP_KEY`). Blobs are already sealed by the phones and are copied as they are.
//!
//! A sealed file is chunks of `nonce ‖ ciphertext ‖ tag` (XChaCha20-Poly1305). Each chunk authenticates the file's
//! name, its index and whether it is the last, so chunks cannot be moved, dropped or swapped between files.

use graviola::aead::XChaCha20Poly1305;
use std::fs::{File, OpenOptions};
use std::io::{self, Read, Write};
use std::path::Path;

const CHUNK: usize = 1 << 20;
const NONCE: usize = 24;
const TAG: usize = 16;

fn aad(name: &str, index: u64, last: bool) -> Vec<u8> {
    [name.as_bytes(), &[0], &index.to_be_bytes(), &[u8::from(last)]].concat()
}

/// Fills `buf` as far as the file goes.
fn fill(from: &mut File, buf: &mut [u8]) -> io::Result<usize> {
    let mut n = 0;
    while n < buf.len() {
        match from.read(&mut buf[n..])? {
            0 => break,
            more => n += more,
        }
    }
    Ok(n)
}

fn create(path: &Path) -> io::Result<File> {
    let mut opts = OpenOptions::new();
    opts.write(true).create(true).truncate(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.mode(0o600);
    }
    opts.open(path)
}

/// Writes `from` to `to`, sealed under `name`.
pub fn seal(key: &[u8; 32], name: &str, from: &Path, to: &Path) -> io::Result<()> {
    let cipher = XChaCha20Poly1305::new(*key);
    let (mut input, mut out) = (File::open(from)?, create(to)?);
    let mut buf = vec![0; CHUNK];
    let size = input.metadata()?.len();
    let mut done = 0;
    for index in 0.. {
        let n = fill(&mut input, &mut buf)?;
        done += n as u64;
        let last = done >= size;
        let nonce = aether_core::rand::bytes::<NONCE>();
        let mut tag = [0; TAG];
        cipher.encrypt(&nonce, &aad(name, index, last), &mut buf[..n], &mut tag);
        out.write_all(&nonce)?;
        out.write_all(&buf[..n])?;
        out.write_all(&tag)?;
        if last {
            break;
        }
    }
    out.sync_all()
}

/// The reverse of [`seal`]; fails on another key, another name or any change to the file.
pub fn open(key: &[u8; 32], name: &str, from: &Path, to: &Path) -> io::Result<()> {
    let cipher = XChaCha20Poly1305::new(*key);
    let bad = || io::Error::other(format!("{name}: wrong AETHER_BACKUP_KEY, or the backup is damaged"));
    let (mut input, mut out) = (File::open(from)?, create(to)?);
    let mut left = input.metadata()?.len();
    let mut buf = vec![0; NONCE + CHUNK + TAG];
    for index in 0.. {
        let n = fill(&mut input, &mut buf)?;
        left = left.saturating_sub(n as u64);
        if n < NONCE + TAG {
            return Err(bad());
        }
        let (nonce, rest) = buf[..n].split_at_mut(NONCE);
        let (text, tag) = rest.split_at_mut(n - NONCE - TAG);
        let nonce: [u8; NONCE] = (&*nonce).try_into().map_err(|_| bad())?;
        cipher.decrypt(&nonce, &aad(name, index, left == 0), text, tag).map_err(|_| bad())?;
        out.write_all(text)?;
        if left == 0 {
            break;
        }
    }
    out.sync_all()
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn opens_only_what_was_sealed() {
        let tmp = tempfile::tempdir().unwrap();
        let (plain, sealed, out) = (tmp.path().join("p"), tmp.path().join("s"), tmp.path().join("o"));
        for size in [0, 5, CHUNK, 2 * CHUNK + 3] {
            let bytes: Vec<u8> = (0..size).map(|i| i as u8).collect();
            std::fs::write(&plain, &bytes).unwrap();
            seal(&[1; 32], "db", &plain, &sealed).unwrap();
            open(&[1; 32], "db", &sealed, &out).unwrap();
            assert_eq!(std::fs::read(&out).unwrap(), bytes, "{size}");
        }
        assert!(open(&[2; 32], "db", &sealed, &out).is_err(), "another key");
        assert!(open(&[1; 32], "other", &sealed, &out).is_err(), "another name");
        let whole = std::fs::read(&sealed).unwrap();
        let chunk = NONCE + CHUNK + TAG;
        for cut in [0, 10, chunk, 2 * chunk, whole.len() - 1] {
            std::fs::write(&sealed, &whole[..cut]).unwrap();
            assert!(open(&[1; 32], "db", &sealed, &out).is_err(), "cut at {cut}");
        }
        let mut flipped = whole;
        flipped[chunk + 100] ^= 1;
        std::fs::write(&sealed, flipped).unwrap();
        assert!(open(&[1; 32], "db", &sealed, &out).is_err(), "changed");
    }
}
