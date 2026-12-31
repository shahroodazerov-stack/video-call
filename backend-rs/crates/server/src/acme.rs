//! An ordinary, publicly trusted certificate for the home's bare address, from Let's Encrypt (RFC 8555, IP
//! identifiers per RFC 8738, proven with TLS-ALPN-01 on the gateway's own port). Off until the operator turns it
//! on: a public certificate is written to public logs, so the address becomes searchable.
//!
//! It is signed over the gateway's existing key, so phones that pinned that key keep connecting. These
//! certificates last under a week; they are renewed unattended while the router keeps the port open.

use crate::internet;
use crate::tls::{Certificate, Issuable};
use instant_acme::{
    Account, AccountCredentials, ChallengeType, Identifier, NewAccount, NewOrder, OrderStatus, RetryPolicy,
};
use serde::Serialize;
use std::net::IpAddr;
use std::path::{Path, PathBuf};
use std::sync::{Arc, OnceLock, PoisonError, RwLock};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::sync::watch;

const DIRECTORY: &str = "https://acme-v02.api.letsencrypt.org/directory";
/// The only profile that issues for IP addresses.
const PROFILE: &str = "shortlived";
/// Renew with this much validity left: room for several failed attempts.
const RENEW_WHEN_LEFT: i64 = 3 * 86_400;
/// How often the address and the expiry are looked at.
const CHECK_EVERY: Duration = Duration::from_secs(60);
/// Pause after a failed order: the authority allows only a few failures per hour.
const RETRY_AFTER: Duration = Duration::from_secs(2 * 3600);

/// What the dashboard shows.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Status {
    #[default]
    Off,
    /// Turned on, but the router has not opened the port, so the authority could not reach the laptop.
    NeedsInternet,
    Working,
    Active,
    Failed,
}

static SWITCH: OnceLock<watch::Sender<bool>> = OnceLock::new();
static STATUS: RwLock<Status> = RwLock::new(Status::Off);

pub fn status() -> Status {
    *STATUS.read().unwrap_or_else(PoisonError::into_inner)
}

fn set_status(status: Status) {
    *STATUS.write().unwrap_or_else(PoisonError::into_inner) = status;
}

/// Turns the public certificate on or off; `false` when this process cannot have one.
pub fn switch(on: bool) -> bool {
    SWITCH.get().is_some_and(|s| s.send(on).is_ok())
}

/// Starts following the switch, on as it was left. Files live in `dir`.
pub fn start(issuable: Issuable, dir: PathBuf) {
    let remembered = dir.join("public-certificate-enabled");
    let (tx, rx) = watch::channel(remembered.exists());
    if SWITCH.set(tx).is_ok() {
        tokio::spawn(follow(issuable, dir, remembered, rx));
    }
}

async fn follow(issuable: Issuable, dir: PathBuf, remembered: PathBuf, mut rx: watch::Receiver<bool>) {
    // The address the certificate in use was issued for.
    let mut serving: Option<IpAddr> = None;
    let mut failed_at: Option<tokio::time::Instant> = None;
    loop {
        let on = *rx.borrow_and_update();
        let saved = if on { std::fs::write(&remembered, b"") } else { std::fs::remove_file(&remembered) };
        if let Err(e) = saved
            && e.kind() != std::io::ErrorKind::NotFound
        {
            tracing::warn!(error = %e, "could not remember the certificate setting");
        }
        if !on {
            if serving.take().is_some() {
                issuable.restore();
            }
            failed_at = None;
            set_status(Status::Off);
        } else if let internet::Status::Open(ip) = internet::status() {
            let ip = IpAddr::V4(ip);
            if serving != Some(ip)
                && let Some(saved) = load(&issuable, &dir, ip)
            {
                issuable.certificate.replace(saved);
                serving = Some(ip);
            }
            let fresh = serving == Some(ip) && seconds_left(&issuable.certificate) > RENEW_WHEN_LEFT;
            if fresh {
                set_status(Status::Active);
            } else if failed_at.is_none_or(|at| at.elapsed() >= RETRY_AFTER) {
                set_status(Status::Working);
                match renew(&issuable, &dir, ip, DIRECTORY, None).await {
                    Ok(()) => {
                        tracing::info!("public certificate issued");
                        serving = Some(ip);
                        failed_at = None;
                        set_status(Status::Active);
                    }
                    Err(e) => {
                        tracing::warn!(error = %e, "could not get the public certificate");
                        failed_at = Some(tokio::time::Instant::now());
                        set_status(Status::Failed);
                    }
                }
            }
        } else {
            set_status(Status::NeedsInternet);
        }
        tokio::select! {
            changed = rx.changed() => {
                if changed.is_err() {
                    return;
                }
                failed_at = None;
            }
            () = tokio::time::sleep(CHECK_EVERY) => {}
        }
    }
}

fn seconds_left(certificate: &Certificate) -> i64 {
    let now = SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_secs());
    certificate.expires_at().map_or(0, |end| end.saturating_sub(i64::try_from(now).unwrap_or(i64::MAX)))
}

fn chain_file(dir: &Path, ip: IpAddr) -> PathBuf {
    // ':' cannot appear in a Windows file name.
    dir.join(format!("public-{}.pem", ip.to_string().replace(':', "_")))
}

/// The certificate saved for `ip`, when there is one that still pairs with the key.
fn load(issuable: &Issuable, dir: &Path, ip: IpAddr) -> Option<Arc<rustls::sign::CertifiedKey>> {
    let pem = std::fs::read(chain_file(dir, ip)).ok()?;
    issuable.pair(&pem).map_err(|e| tracing::warn!(error = %e, "ignoring the saved certificate")).ok()
}

/// The authority's account, created once and remembered.
async fn account(dir: &Path, directory: &str, root: Option<&Path>) -> Result<Account, String> {
    let builder = || match root {
        Some(root) => Account::builder_with_root(root),
        None => Account::builder(),
    };
    let file = dir.join("acme-account.json");
    if let Ok(saved) = std::fs::read(&file)
        && let Ok(credentials) = serde_json::from_slice::<AccountCredentials>(&saved)
    {
        return builder().map_err(text)?.from_credentials(credentials).await.map_err(text);
    }
    // The dashboard asks the operator to accept the authority's terms before turning this on.
    let new = NewAccount { contact: &[], terms_of_service_agreed: true, only_return_existing: false };
    let (account, credentials) =
        builder().map_err(text)?.create(&new, directory.to_owned(), None).await.map_err(text)?;
    crate::tls::write_private(&file, &serde_json::to_vec(&credentials).map_err(text)?).map_err(text)?;
    Ok(account)
}

/// Orders a certificate for `ip`, answers the challenge on the gateway's own port and switches to the result.
async fn renew(
    issuable: &Issuable,
    dir: &Path,
    ip: IpAddr,
    directory: &str,
    root: Option<&Path>,
) -> Result<(), String> {
    let account = account(dir, directory, root).await?;
    let identifiers = [Identifier::Ip(ip)];
    let mut order = account.new_order(&NewOrder::new(&identifiers).profile(PROFILE)).await.map_err(text)?;
    let outcome = async {
        let mut authorizations = order.authorizations();
        while let Some(authorization) = authorizations.next().await {
            let mut authorization = authorization.map_err(text)?;
            if authorization.status == instant_acme::AuthorizationStatus::Valid {
                continue;
            }
            let mut challenge =
                authorization.challenge(ChallengeType::TlsAlpn01).ok_or("the authority offered no usable challenge")?;
            let digest = challenge.key_authorization().digest().as_ref().to_vec();
            issuable.answer(ip, &digest).map_err(text)?;
            challenge.set_ready().await.map_err(text)?;
        }
        let status = order.poll_ready(&RetryPolicy::default()).await.map_err(text)?;
        if status != OrderStatus::Ready {
            return Err(format!("the authority could not reach this laptop (order {status:?})"));
        }
        order.finalize_csr(&issuable.signing_request(ip).map_err(text)?).await.map_err(text)?;
        order.poll_certificate(&RetryPolicy::default()).await.map_err(text)
    }
    .await;
    issuable.certificate.clear_challenge();
    let chain = outcome?;
    let certified = issuable.pair(chain.as_bytes()).map_err(text)?;
    std::fs::write(chain_file(dir, ip), chain).map_err(text)?;
    issuable.certificate.replace(certified);
    Ok(())
}

fn text(error: impl std::fmt::Display) -> String {
    error.to_string()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::tls::Identity;

    /// Against a local Pebble authority (`scripts` in the PR description); needs its directory URL and root.
    #[tokio::test]
    #[ignore = "needs a running Pebble ACME server"]
    async fn pebble_issues_for_an_address_and_the_pin_holds() {
        let directory = std::env::var("PEBBLE_DIRECTORY").expect("PEBBLE_DIRECTORY");
        let root = PathBuf::from(std::env::var("PEBBLE_ROOT").expect("PEBBLE_ROOT"));
        let dir = tempfile::tempdir().expect("tempdir");
        let identity = Identity::load_or_create(None, None, dir.path()).expect("identity");
        let pin = identity.public_key_sha256();
        let issuable = identity.issuable().expect("own key");
        let config = crate::tls::server_config(&identity, &[b"h2", crate::tls::ACME_ALPN]).expect("config");
        let listener = tokio::net::TcpListener::bind("127.0.0.1:5001").await.expect("bind");
        let acceptor = tokio_rustls::TlsAcceptor::from(config);
        tokio::spawn(async move {
            while let Ok((stream, _)) = listener.accept().await {
                let acceptor = acceptor.clone();
                tokio::spawn(async move { drop(acceptor.accept(stream).await) });
            }
        });
        let ip: IpAddr = "127.0.0.1".parse().expect("ip");
        renew(&issuable, dir.path(), ip, &directory, Some(&root)).await.expect("issued");
        assert_eq!(identity.public_key_sha256(), pin, "same key");
        assert!(load(&issuable, dir.path(), ip).is_some());
        let left = seconds_left(&identity.certificate());
        assert!(left > 0 && left < 8 * 86_400, "{left}");
        // The saved account is reused.
        renew(&issuable, dir.path(), ip, &directory, Some(&root)).await.expect("renewed");
        issuable.restore();
        assert!(seconds_left(&identity.certificate()) > 365 * 86_400);
    }
}
