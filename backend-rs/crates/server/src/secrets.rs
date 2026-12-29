//! Pins secrets that were left unset (and so drawn at random by [`crate::config`]) in `<data_dir>/secrets/`.
//!
//! The Go gateway draws them afresh on every start, which is harmless for its tests but not for a durable store:
//! a new phone pepper orphans every phone hash and discovery entry, a new JWT seed signs every device out, and a new
//! URL key breaks every media link handed out. The first start writes each generated value (standard base64, mode
//! 0600, directory 0700, written to a temporary file and renamed); later starts read it back. A secret set in the
//! environment always wins and is never written to disk.

use crate::config::Config;
use aether_core::b64;
use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};

/// Replaces each generated secret of `cfg` with the persisted value, or persists the generated one.
/// Returns the secrets written for the first time.
pub fn persist_generated(cfg: &mut Config) -> Result<Vec<&'static str>, String> {
    if cfg.generated.is_empty() {
        return Ok(Vec::new());
    }
    let dir = cfg.data_dir.join("secrets");
    create_private_dir(&dir).map_err(|e| format!("secrets: create {}: {e}", dir.display()))?;
    let mut written = Vec::new();
    for name in cfg.generated.clone() {
        let path = dir.join(name.trim_start_matches("AETHER_").to_ascii_lowercase());
        let current: Vec<u8> = match name {
            "AETHER_PHONE_PEPPER" => cfg.phone_pepper.clone(),
            "AETHER_JWT_SEED" => cfg.jwt_seed.to_vec(),
            "AETHER_URL_SIGNING_KEY" => cfg.url_signing_key.clone(),
            "AETHER_SEALED_SENDER_ROOT" => cfg.sealed_sender_root.to_vec(),
            "AETHER_SEALED_SENDER_KEY" => cfg.sealed_sender_key.to_vec(),
            "AETHER_KT_LOG_KEY" => cfg.kt_log_key.to_vec(),
            other => return Err(format!("secrets: no slot for {other}")),
        };
        let value = match read(&path)? {
            Some(v) => v,
            None => {
                write_new(&path, &current).map_err(|e| format!("secrets: write {}: {e}", path.display()))?;
                written.push(name);
                current
            }
        };
        match name {
            "AETHER_PHONE_PEPPER" => cfg.phone_pepper = value,
            "AETHER_JWT_SEED" => cfg.jwt_seed = seed(&value, &path)?,
            "AETHER_SEALED_SENDER_ROOT" => cfg.sealed_sender_root = seed(&value, &path)?,
            "AETHER_SEALED_SENDER_KEY" => cfg.sealed_sender_key = seed(&value, &path)?,
            "AETHER_KT_LOG_KEY" => cfg.kt_log_key = seed(&value, &path)?,
            _ => cfg.url_signing_key = value,
        }
    }
    cfg.generated.clear();
    Ok(written)
}

fn seed(value: &[u8], path: &Path) -> Result<[u8; 32], String> {
    <[u8; 32]>::try_from(value).map_err(|_| format!("secrets: {} must hold 32 bytes", path.display()))
}

fn read(path: &Path) -> Result<Option<Vec<u8>>, String> {
    let text = match fs::read_to_string(path) {
        Ok(t) => t,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(format!("secrets: read {}: {e}", path.display())),
    };
    let v = b64::decode_std(text.trim()).map_err(|e| format!("secrets: {}: {e}", path.display()))?;
    if v.len() < 32 {
        return Err(format!("secrets: {} holds fewer than 32 bytes", path.display()));
    }
    Ok(Some(v))
}

fn write_new(path: &Path, value: &[u8]) -> std::io::Result<()> {
    let tmp: PathBuf = path.with_extension("tmp");
    let _ = fs::remove_file(&tmp);
    {
        let mut f = private_file(&tmp)?;
        f.write_all(b64::encode(value).as_bytes())?;
        f.write_all(b"\n")?;
        f.sync_all()?;
    }
    fs::rename(&tmp, path)?;
    #[cfg(unix)]
    if let Some(parent) = path.parent() {
        fs::File::open(parent)?.sync_all()?;
    }
    Ok(())
}

#[cfg(unix)]
fn private_file(path: &Path) -> std::io::Result<fs::File> {
    use std::os::unix::fs::OpenOptionsExt;
    fs::OpenOptions::new().write(true).create_new(true).mode(0o600).open(path)
}

#[cfg(not(unix))]
fn private_file(path: &Path) -> std::io::Result<fs::File> {
    fs::OpenOptions::new().write(true).create_new(true).open(path)
}

#[cfg(unix)]
fn create_private_dir(dir: &Path) -> std::io::Result<()> {
    use std::os::unix::fs::{DirBuilderExt, PermissionsExt};
    fs::DirBuilder::new().recursive(true).mode(0o700).create(dir)?;
    // An existing directory keeps its owner's choice unless it is readable by others.
    let mode = fs::metadata(dir)?.permissions().mode();
    if mode & 0o077 != 0 {
        fs::set_permissions(dir, fs::Permissions::from_mode(0o700))?;
    }
    Ok(())
}

#[cfg(not(unix))]
fn create_private_dir(dir: &Path) -> std::io::Result<()> {
    fs::create_dir_all(dir)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cfg(dir: &Path, vars: &[(&str, &str)]) -> Config {
        let data = dir.to_string_lossy().into_owned();
        crate::config::load_from(|k| {
            if k == "AETHER_DATA_DIR" {
                return data.clone();
            }
            vars.iter().find(|(n, _)| *n == k).map(|(_, v)| (*v).to_owned()).unwrap_or_default()
        })
        .unwrap()
    }

    #[test]
    fn generated_secrets_survive_a_restart() {
        let dir = tempfile::tempdir().unwrap();
        let mut first = cfg(dir.path(), &[]);
        let written = persist_generated(&mut first).unwrap();
        assert_eq!(
            written,
            [
                "AETHER_PHONE_PEPPER",
                "AETHER_JWT_SEED",
                "AETHER_URL_SIGNING_KEY",
                "AETHER_SEALED_SENDER_ROOT",
                "AETHER_SEALED_SENDER_KEY",
                "AETHER_KT_LOG_KEY"
            ]
        );

        let mut second = cfg(dir.path(), &[]);
        assert_ne!(second.phone_pepper, first.phone_pepper, "config alone draws fresh values");
        assert!(persist_generated(&mut second).unwrap().is_empty());
        assert_eq!(second.phone_pepper, first.phone_pepper);
        assert_eq!(second.jwt_seed, first.jwt_seed);
        assert_eq!(second.url_signing_key, first.url_signing_key);
        assert_eq!(second.sealed_sender_root, first.sealed_sender_root, "clients pin the trust root");
        assert_eq!(second.sealed_sender_key, first.sealed_sender_key);
        assert_eq!(second.kt_log_key, first.kt_log_key, "clients pin the log key");

        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let secrets = dir.path().join("secrets");
            assert_eq!(fs::metadata(&secrets).unwrap().permissions().mode() & 0o777, 0o700);
            let file = fs::metadata(secrets.join("phone_pepper")).unwrap();
            assert_eq!(file.permissions().mode() & 0o777, 0o600);
        }
    }

    #[test]
    fn configured_secrets_are_never_written() {
        let dir = tempfile::tempdir().unwrap();
        let pepper = b64::encode(&[7u8; 32]);
        let mut c = cfg(dir.path(), &[("AETHER_PHONE_PEPPER", &pepper)]);
        let written = persist_generated(&mut c).unwrap();
        assert_eq!(
            written,
            [
                "AETHER_JWT_SEED",
                "AETHER_URL_SIGNING_KEY",
                "AETHER_SEALED_SENDER_ROOT",
                "AETHER_SEALED_SENDER_KEY",
                "AETHER_KT_LOG_KEY"
            ]
        );
        assert_eq!(c.phone_pepper, vec![7u8; 32]);
        assert!(!dir.path().join("secrets/phone_pepper").exists());
    }

    #[test]
    fn a_corrupt_secret_file_stops_start_up() {
        let dir = tempfile::tempdir().unwrap();
        fs::create_dir_all(dir.path().join("secrets")).unwrap();
        fs::write(dir.path().join("secrets/jwt_seed"), "c2hvcnQ=\n").unwrap();
        let mut c = cfg(dir.path(), &[]);
        assert!(persist_generated(&mut c).unwrap_err().contains("fewer than 32 bytes"));
    }
}
