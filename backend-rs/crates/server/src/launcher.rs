//! Double-click Windows laptop launcher, local `aether.env` loader, automatic closed-lid standby
//! PowerShell host setup, and loopback dashboard browser launcher.
//!
//! Zero external crates and zero `unsafe` except the isolated Win32 `ShellExecuteW` call on Windows.

use crate::config::{self, Config, ConfigError};
use std::collections::HashMap;
use std::net::SocketAddr;
use std::path::{Path, PathBuf};

/// Embedded fallback copies of the reversible Windows laptop standby PowerShell scripts so even a
/// standalone `aether-server.exe` copied away from its scripts folder can still configure and
/// restore Windows 11 closed-lid Wi-Fi standby automatically.
#[cfg(windows)]
const EMBEDDED_SETUP_PS1: &str = include_str!("../../../deploy/windows/setup-laptop-server.ps1");
#[cfg(windows)]
const EMBEDDED_RESTORE_PS1: &str = include_str!("../../../deploy/windows/restore-laptop-power.ps1");

/// Launcher CLI flags extracted before subcommand dispatch (`restore`, `promote`).
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct LaunchFlags {
    pub no_host_setup: bool,
    pub no_browser: bool,
    pub remaining_args: Vec<String>,
}

/// Parses `--no-host-setup` and `--no-browser` while preserving positional subcommands.
pub fn parse_flags<I, S>(args: I) -> LaunchFlags
where
    I: IntoIterator<Item = S>,
    S: Into<String>,
{
    let mut flags = LaunchFlags::default();
    for arg in args.into_iter().map(Into::into) {
        match arg.as_str() {
            "--no-host-setup" => flags.no_host_setup = true,
            "--no-browser" => flags.no_browser = true,
            _ => flags.remaining_args.push(arg),
        }
    }
    flags
}

/// Loads `Config` with precedence:
/// 1. Real process environment variables (`std::env::var`).
/// 2. Local `aether.env` located next to the executable (or in the current working directory).
/// 3. On Windows zero-arg double-click (when `AETHER_HTTP_ADDR` is unset), zero-config laptop
///    server defaults (`0.0.0.0:443`, `127.0.0.1:9464`, `AETHER_LAPTOP_STANDBY=on`,
///    `AETHER_PROFILE=micro`, `<exe-dir>\data`, `AETHER_DASHBOARD_OPEN=true`).
pub fn load_config(flags: &LaunchFlags) -> Result<Config, ConfigError> {
    let exe_dir = executable_dir();
    let env_file = find_env_file(exe_dir.as_deref());
    let file_vars = env_file.as_deref().map(parse_env_file).unwrap_or_default();
    if let Some(path) = &env_file {
        tracing::info!(path = %path.display(), keys = file_vars.len(), "loaded local aether.env");
    }
    load_config_with(flags, exe_dir.as_deref(), &file_vars, cfg!(windows), |k| std::env::var(k).unwrap_or_default())
}

fn load_config_with(
    flags: &LaunchFlags,
    exe_dir: Option<&Path>,
    file_vars: &HashMap<String, String>,
    is_windows: bool,
    process_env: impl Fn(&str) -> String,
) -> Result<Config, ConfigError> {
    let has_explicit_http =
        !process_env("AETHER_HTTP_ADDR").is_empty() || file_vars.get("AETHER_HTTP_ADDR").is_some_and(|v| !v.is_empty());
    let double_click_laptop = is_windows && flags.remaining_args.is_empty() && !has_explicit_http;
    let default_data_dir = exe_dir.map(|d| d.join("data")).unwrap_or_else(|| PathBuf::from("data"));
    let default_data_dir_str = default_data_dir.to_string_lossy().into_owned();

    config::load_from(|key| {
        if key == "AETHER_DASHBOARD_OPEN" && flags.no_browser {
            return "false".to_owned();
        }
        let v = process_env(key);
        if !v.is_empty() {
            return v;
        }
        if let Some(v) = file_vars.get(key)
            && !v.is_empty()
        {
            return v.clone();
        }
        if double_click_laptop {
            return match key {
                "AETHER_HTTP_ADDR" => "0.0.0.0:443".to_owned(),
                "AETHER_METRICS_ADDR" => "127.0.0.1:9464".to_owned(),
                "AETHER_LAPTOP_STANDBY" => "on".to_owned(),
                "AETHER_PROFILE" => "micro".to_owned(),
                "AETHER_PRIVATE" => "true".to_owned(),
                "AETHER_DATA_DIR" => default_data_dir_str.clone(),
                "AETHER_DASHBOARD_OPEN" => "true".to_owned(),
                _ => String::new(),
            };
        }
        String::new()
    })
}

fn executable_dir() -> Option<PathBuf> {
    std::env::current_exe().ok()?.parent().map(Path::to_path_buf)
}

fn find_env_file(exe_dir: Option<&Path>) -> Option<PathBuf> {
    if let Some(dir) = exe_dir {
        let candidate = dir.join("aether.env");
        if candidate.is_file() {
            return Some(candidate);
        }
    }
    let cwd_candidate = PathBuf::from("aether.env");
    cwd_candidate.is_file().then_some(cwd_candidate)
}

/// Parses a `KEY=VALUE` `.env` file (ignores blank lines and `#` comments, strips optional quotes).
pub fn parse_env_text(text: &str) -> HashMap<String, String> {
    let mut map = HashMap::new();
    for raw_line in text.lines() {
        let line = raw_line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let line = line.strip_prefix("export ").map_or(line, str::trim_start);
        let Some((k, v)) = line.split_once('=') else {
            continue;
        };
        let key = k.trim();
        if key.is_empty() {
            continue;
        }
        let val = unquote(v.trim());
        map.insert(key.to_owned(), val.to_owned());
    }
    map
}

fn parse_env_file(path: &Path) -> HashMap<String, String> {
    match std::fs::read_to_string(path) {
        Ok(text) => parse_env_text(&text),
        Err(e) => {
            tracing::warn!(path = %path.display(), error = %e, "could not read local aether.env");
            HashMap::new()
        }
    }
}

fn unquote(s: &str) -> &str {
    if s.len() >= 2 && ((s.starts_with('"') && s.ends_with('"')) || (s.starts_with('\'') && s.ends_with('\''))) {
        &s[1..s.len() - 1]
    } else {
        s
    }
}

/// Formats the browser URL for a bound loopback/wildcard dashboard socket address.
pub fn dashboard_url(addr: SocketAddr) -> String {
    let host = match addr.ip() {
        std::net::IpAddr::V4(v4) if v4.is_unspecified() => "127.0.0.1".to_owned(),
        std::net::IpAddr::V6(v6) if v6.is_unspecified() => "[::1]".to_owned(),
        std::net::IpAddr::V6(v6) => format!("[{v6}]"),
        std::net::IpAddr::V4(v4) => v4.to_string(),
    };
    format!("http://{host}:{}/", addr.port())
}

/// Ensures Windows 10/11 closed-lid Wi-Fi standby settings are applied on first double-click launch.
///
/// Checks `powercfg /getactivescheme` first; if the reversible `"Aether Laptop Server"` scheme is
/// already active, does nothing (no UAC prompt). Otherwise invokes `setup-laptop-server.ps1` with
/// a one-time UAC elevation prompt to disable lid-close sleep, keep Wi-Fi/NIC active in Modern
/// Standby, cap CPU thermals, and open the server port in Windows Defender Firewall.
#[cfg(windows)]
pub fn ensure_windows_standby_host(no_host_setup: bool, listen_port: u16) {
    if no_host_setup || env_truthy("AETHER_NO_HOST_SETUP") {
        tracing::info!("skipping automatic Windows laptop standby setup (disabled by flag/env)");
        return;
    }
    if is_aether_power_scheme_active() {
        tracing::info!("Windows power scheme 'Aether Laptop Server' is already active");
        return;
    }
    let Some(script) = materialize_script("setup-laptop-server.ps1", EMBEDDED_SETUP_PS1) else {
        tracing::warn!("could not locate or stage setup-laptop-server.ps1 for automatic standby setup");
        return;
    };
    tracing::info!(
        script = %script.display(),
        port = listen_port,
        "configuring Windows 11 closed-lid Wi-Fi standby via elevated PowerShell (one-time UAC prompt)"
    );
    let ps_script = script.to_string_lossy().replace('\'', "''");
    let arg_list = format!(
        "-NoProfile -ExecutionPolicy Bypass -File \"{ps_script}\" -OpenFirewall -TcpPorts @({listen_port}) -UdpPorts @({listen_port})"
    );
    let cmd =
        format!("Start-Process powershell.exe -Verb RunAs -Wait -ArgumentList '{}'", arg_list.replace('\'', "''"));
    match std::process::Command::new("powershell.exe")
        .args(["-NoProfile", "-WindowStyle", "Hidden", "-Command", &cmd])
        .status()
    {
        Ok(s) if s.success() => {
            tracing::info!("Windows laptop closed-lid standby configuration finished");
        }
        Ok(s) => {
            tracing::warn!(
                code = ?s.code(),
                "Windows standby setup exited non-zero (UAC declined?); server will still run with Win32 wake lock"
            );
        }
        Err(e) => {
            tracing::warn!(error = %e, "could not launch elevated setup-laptop-server.ps1");
        }
    }
}

#[cfg(not(windows))]
pub fn ensure_windows_standby_host(_no_host_setup: bool, _listen_port: u16) {}

/// Restores the Windows laptop's original power plan via `restore-laptop-power.ps1` (called from
/// the local Persian dashboard's "بازگردانی تنظیمات برق لپ‌تاپ" button).
#[cfg(windows)]
pub fn restore_laptop_power() -> bool {
    let Some(script) = materialize_script("restore-laptop-power.ps1", EMBEDDED_RESTORE_PS1) else {
        return false;
    };
    let ps_script = script.to_string_lossy().replace('\'', "''");
    let arg_list = format!("-NoProfile -ExecutionPolicy Bypass -File \"{ps_script}\"");
    let cmd = format!("Start-Process powershell.exe -Verb RunAs -ArgumentList '{}'", arg_list.replace('\'', "''"));
    std::process::Command::new("powershell.exe")
        .args(["-NoProfile", "-WindowStyle", "Hidden", "-Command", &cmd])
        .spawn()
        .is_ok()
}

#[cfg(not(windows))]
pub fn restore_laptop_power() -> bool {
    false
}

/// Opens the local Persian operator dashboard in the default Windows browser once the listener binds.
#[cfg(windows)]
pub fn open_dashboard_browser(addr: SocketAddr) {
    use std::ffi::OsStr;
    use std::os::windows::ffi::OsStrExt;

    let url = dashboard_url(addr);
    tracing::info!(%url, "opening local operator dashboard in browser");
    let op: Vec<u16> = OsStr::new("open").encode_wide().chain(Some(0)).collect();
    let target: Vec<u16> = OsStr::new(&url).encode_wide().chain(Some(0)).collect();
    #[allow(unsafe_code)]
    unsafe {
        #[link(name = "shell32")]
        unsafe extern "system" {
            fn ShellExecuteW(
                hwnd: *mut core::ffi::c_void,
                operation: *const u16,
                file: *const u16,
                parameters: *const u16,
                directory: *const u16,
                show_cmd: i32,
            ) -> isize;
        }
        const SW_SHOWNORMAL: i32 = 1;
        let _ = ShellExecuteW(
            std::ptr::null_mut(),
            op.as_ptr(),
            target.as_ptr(),
            std::ptr::null(),
            std::ptr::null(),
            SW_SHOWNORMAL,
        );
    }
}

#[cfg(not(windows))]
pub fn open_dashboard_browser(addr: SocketAddr) {
    let url = dashboard_url(addr);
    tracing::info!(%url, "operator dashboard ready");
}

#[cfg(windows)]
fn env_truthy(name: &str) -> bool {
    matches!(std::env::var(name).unwrap_or_default().trim().to_ascii_lowercase().as_str(), "1" | "true" | "yes" | "on")
}

#[cfg(windows)]
fn is_aether_power_scheme_active() -> bool {
    let Ok(out) = std::process::Command::new("powercfg").arg("/getactivescheme").output() else {
        return false;
    };
    let text = String::from_utf8_lossy(&out.stdout).to_ascii_lowercase();
    text.contains("aether laptop server")
}

#[cfg(windows)]
fn materialize_script(filename: &str, embedded: &str) -> Option<PathBuf> {
    if let Some(dir) = executable_dir() {
        let local = dir.join(filename);
        if local.is_file() {
            return Some(local);
        }
        if std::fs::write(&local, embedded).is_ok() {
            return Some(local);
        }
    }
    let tmp = std::env::temp_dir().join(format!("aether-{filename}"));
    std::fs::write(&tmp, embedded).ok()?;
    Some(tmp)
}

#[cfg(test)]
mod tests {
    #![allow(clippy::unwrap_used)]

    use super::*;

    #[test]
    fn parses_launcher_flags_preserving_subcommands() {
        let f = parse_flags(["--no-host-setup", "restore", "2026-01-01", "--no-browser"]);
        assert!(f.no_host_setup);
        assert!(f.no_browser);
        assert_eq!(f.remaining_args, vec!["restore", "2026-01-01"]);
    }

    #[test]
    fn parses_env_file_comments_exports_and_quotes() {
        let vars = parse_env_text(
            "# comment\n\nAETHER_PROFILE=micro\nexport AETHER_HTTP_ADDR=\"0.0.0.0:8443\"\nAETHER_PUBLIC_URL='https://chat.local'\n",
        );
        assert_eq!(vars.get("AETHER_PROFILE").map(String::as_str), Some("micro"));
        assert_eq!(vars.get("AETHER_HTTP_ADDR").map(String::as_str), Some("0.0.0.0:8443"));
        assert_eq!(vars.get("AETHER_PUBLIC_URL").map(String::as_str), Some("https://chat.local"));
    }

    #[test]
    fn windows_double_click_applies_zero_config_laptop_defaults() {
        let flags = LaunchFlags::default();
        let dir = PathBuf::from("/tmp/aether-win");
        let cfg = load_config_with(&flags, Some(&dir), &HashMap::new(), true, |_| String::new()).unwrap();
        assert_eq!(cfg.http_addr, "0.0.0.0:443".parse().unwrap());
        assert_eq!(cfg.metrics_addr, Some("127.0.0.1:9464".parse().unwrap()));
        assert_eq!(cfg.laptop_standby, config::LaptopStandbyMode::On);
        assert_eq!(cfg.profile, config::Profile::Micro);
        assert!(cfg.private);
        assert!(cfg.dashboard_open);
        assert_eq!(cfg.data_dir, dir.join("data"));
    }

    #[test]
    fn no_browser_flag_suppresses_dashboard_auto_open() {
        let flags = LaunchFlags { no_browser: true, ..LaunchFlags::default() };
        let cfg = load_config_with(&flags, None, &HashMap::new(), true, |_| String::new()).unwrap();
        assert!(!cfg.dashboard_open);
    }

    #[test]
    fn formats_dashboard_urls_for_wildcard_and_loopback() {
        assert_eq!(dashboard_url("0.0.0.0:9464".parse().unwrap()), "http://127.0.0.1:9464/");
        assert_eq!(dashboard_url("127.0.0.1:9464".parse().unwrap()), "http://127.0.0.1:9464/");
        assert_eq!(dashboard_url("[::]:9464".parse().unwrap()), "http://[::1]:9464/");
    }
}
