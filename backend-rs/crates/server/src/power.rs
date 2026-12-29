//! Laptop standby & power-management supervisor (`AETHER_LAPTOP_STANDBY`).
//!
//! Keeps `aether-server` reachable when running on a laptop with its lid closed, without adding external
//! dependencies:
//!
//! * **Windows (`#[cfg(windows)]`)**: uses process-scoped Win32 `PowerCreateRequest` / `PowerSetRequest`
//!   (`PowerRequestSystemRequired`, plus best-effort `PowerRequestAwayModeRequired` and
//!   `PowerRequestExecutionRequired` for Modern Standby / S0ix) so `powercfg /requests` visibly identifies
//!   `"Aether server active"` and the kernel cleans up automatically even if the process terminates abruptly.
//!   Battery & AC state come from `GetSystemPowerStatus`.
//! * **Linux (`#[cfg(target_os = "linux")]`)**: zero `unsafe`; holds a `systemd-inhibit` lock on
//!   `handle-lid-switch:sleep:idle` via a child `cat` whose piped stdin closes automatically on drop/exit, and
//!   reads `/sys/class/power_supply` and `/sys/class/thermal` when available.
//! * **Battery & thermal safety**: when discharging on battery at or below `AETHER_MIN_BATTERY_PCT` (default 20%,
//!   `0` disables) or near a critical thermal trip point, releases the wake lock immediately and triggers a
//!   graceful server drain (`SERVER_RESTARTING` + `redb` flush) before the OS hibernates or cuts power.
//! * **Forced-suspend recovery**: if the OS suspends the machine anyway (policy override or forced sleep), detects
//!   the wall-clock/monotonic jump on resume, re-asserts the wake lock, trims freed heap, and invokes the wake hook.

use crate::config::LaptopStandbyMode;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicI8, AtomicI16, AtomicU64, Ordering};
use std::time::{Duration, Instant, SystemTime};
use tokio::sync::watch;

/// Extra slack beyond `poll_interval` before treating a tick gap as a forced OS suspend/resume jump.
const SUSPEND_JUMP_GRACE: Duration = Duration::from_secs(15);

/// Power supervisor settings extracted from [`crate::config::Config`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct PowerConfig {
    pub mode: LaptopStandbyMode,
    pub min_battery_pct: u8,
    pub poll_interval: Duration,
}

/// Live power & standby counters exposed on `GET /metrics`.
#[derive(Debug)]
pub struct PowerStatus {
    wake_lock_active: AtomicBool,
    on_ac: AtomicI8,
    battery_pct: AtomicI16,
    suspend_recoveries: AtomicU64,
    battery_shutdowns: AtomicU64,
}

impl Default for PowerStatus {
    fn default() -> Self {
        Self {
            wake_lock_active: AtomicBool::new(false),
            on_ac: AtomicI8::new(-1),
            battery_pct: AtomicI16::new(-1),
            suspend_recoveries: AtomicU64::new(0),
            battery_shutdowns: AtomicU64::new(0),
        }
    }
}

impl PowerStatus {
    /// Whether an OS wake lock / sleep inhibitor is currently held.
    pub fn wake_lock_active(&self) -> bool {
        self.wake_lock_active.load(Ordering::Relaxed)
    }

    /// `1` on AC power, `0` on battery (DC), `-1` unknown.
    pub fn on_ac(&self) -> i8 {
        self.on_ac.load(Ordering::Relaxed)
    }

    /// Battery charge percentage (`0..=100`), or `-1` when absent/unknown.
    pub fn battery_pct(&self) -> i16 {
        self.battery_pct.load(Ordering::Relaxed)
    }

    /// Count of forced OS suspend/resume jumps detected and recovered since startup.
    pub fn suspend_recoveries(&self) -> u64 {
        self.suspend_recoveries.load(Ordering::Relaxed)
    }

    /// Count of graceful shutdowns triggered by the low-battery or thermal guard.
    pub fn battery_shutdowns(&self) -> u64 {
        self.battery_shutdowns.load(Ordering::Relaxed)
    }

    fn apply_snapshot(&self, snap: &PowerSnapshot) {
        let ac = match snap.on_ac {
            Some(true) => 1,
            Some(false) => 0,
            None => -1,
        };
        self.on_ac.store(ac, Ordering::Relaxed);
        let pct = snap.battery_pct.map_or(-1, |p| i16::from(p.min(100)));
        self.battery_pct.store(pct, Ordering::Relaxed);
    }
}

/// Point-in-time hardware power reading.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct PowerSnapshot {
    /// Whether the host reports a system battery (laptop / UPS).
    pub has_battery: bool,
    /// `Some(true)` on AC mains, `Some(false)` discharging on battery, `None` unknown.
    pub on_ac: Option<bool>,
    /// Charge level `0..=100`, if known.
    pub battery_pct: Option<u8>,
    /// `true` when an ACPI thermal zone is within its critical shutdown margin.
    pub thermal_critical: bool,
}

/// Why the power guard requested a graceful server shutdown.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ShutdownReason {
    LowBattery { pct: u8, floor: u8 },
    ThermalCritical,
}

/// RAII OS wake-lock handle; dropping it releases the sleep/standby inhibition.
trait WakeGuard: Send {
    /// Returns `false` if an external inhibitor helper exited unexpectedly.
    fn is_alive(&mut self) -> bool {
        true
    }
}

/// Platform abstraction for power telemetry and sleep inhibition (injectable for deterministic tests).
trait PowerProvider: Send + Sync {
    fn snapshot(&self) -> PowerSnapshot;
    fn acquire_wake_lock(&self) -> Result<Box<dyn WakeGuard>, String>;
}

/// Spawns the laptop standby power supervisor and returns its metrics handle plus a shutdown signal receiver.
///
/// The returned `watch::Receiver<bool>` flips to `true` if low battery or critical temperature requires a clean
/// server drain; the supervisor stops automatically and releases its OS wake lock once `server_stop` flips to `true`.
pub fn spawn(cfg: PowerConfig, server_stop: watch::Receiver<bool>) -> (Arc<PowerStatus>, watch::Receiver<bool>) {
    let on_wake: Arc<dyn Fn() + Send + Sync> = Arc::new(|| {
        drop(tokio::task::spawn_blocking(crate::heap::trim));
    });
    spawn_with_provider(cfg, Arc::new(SystemPowerProvider), server_stop, on_wake)
}

/// Waits until the power guard signals that the server must drain and exit.
pub async fn wait_for_shutdown(rx: &mut watch::Receiver<bool>) {
    if *rx.borrow() {
        return;
    }
    while rx.changed().await.is_ok() {
        if *rx.borrow() {
            return;
        }
    }
    // Channel closed without triggering (e.g. standby mode off or desktop without battery).
    std::future::pending::<()>().await;
}

fn should_shutdown(snap: &PowerSnapshot, min_battery_pct: u8) -> Option<ShutdownReason> {
    if snap.thermal_critical {
        return Some(ShutdownReason::ThermalCritical);
    }
    if min_battery_pct > 0
        && snap.on_ac == Some(false)
        && let Some(pct) = snap.battery_pct
        && pct <= min_battery_pct
    {
        return Some(ShutdownReason::LowBattery { pct, floor: min_battery_pct });
    }
    None
}

fn spawn_with_provider(
    cfg: PowerConfig,
    provider: Arc<dyn PowerProvider>,
    server_stop: watch::Receiver<bool>,
    on_wake: Arc<dyn Fn() + Send + Sync>,
) -> (Arc<PowerStatus>, watch::Receiver<bool>) {
    let status = Arc::new(PowerStatus::default());
    let (power_stop_tx, power_stop_rx) = watch::channel(false);

    if cfg.mode == LaptopStandbyMode::Off {
        tracing::debug!("power: laptop standby guard disabled (AETHER_LAPTOP_STANDBY=off)");
        return (status, power_stop_rx);
    }

    let initial = provider.snapshot();
    status.apply_snapshot(&initial);

    if cfg.mode == LaptopStandbyMode::Auto && !initial.has_battery {
        tracing::debug!("power: no battery detected; laptop standby guard inactive");
        return (status, power_stop_rx);
    }

    let status_task = status.clone();
    tokio::spawn(async move {
        run_supervisor(cfg, provider, status_task, initial, power_stop_tx, server_stop, on_wake).await;
    });

    (status, power_stop_rx)
}

/// Core polling state, separated from Tokio timers so suspend-jump and battery-cutoff logic can be tested
/// deterministically without real sleeping.
struct SupervisorState {
    cfg: PowerConfig,
    provider: Arc<dyn PowerProvider>,
    status: Arc<PowerStatus>,
    guard: Option<Box<dyn WakeGuard>>,
    last_mono: Instant,
    last_wall: SystemTime,
    on_wake: Arc<dyn Fn() + Send + Sync>,
    warned_lock_failure: bool,
}

impl SupervisorState {
    fn new(
        cfg: PowerConfig,
        provider: Arc<dyn PowerProvider>,
        status: Arc<PowerStatus>,
        now_mono: Instant,
        now_wall: SystemTime,
        on_wake: Arc<dyn Fn() + Send + Sync>,
    ) -> Self {
        Self {
            cfg,
            provider,
            status,
            guard: None,
            last_mono: now_mono,
            last_wall: now_wall,
            on_wake,
            warned_lock_failure: false,
        }
    }

    fn acquire_lock(&mut self) {
        match self.provider.acquire_wake_lock() {
            Ok(g) => {
                self.guard = Some(g);
                self.status.wake_lock_active.store(true, Ordering::Relaxed);
                self.warned_lock_failure = false;
            }
            Err(e) => {
                self.guard = None;
                self.status.wake_lock_active.store(false, Ordering::Relaxed);
                if !self.warned_lock_failure {
                    self.warned_lock_failure = true;
                    tracing::warn!(error = %e, "power: could not acquire OS sleep/standby wake lock");
                }
            }
        }
    }

    fn release_lock(&mut self) {
        self.guard = None;
        self.status.wake_lock_active.store(false, Ordering::Relaxed);
    }

    /// Evaluates startup snapshot; returns `Some(reason)` if the host is already unsafe to keep awake.
    fn start(&mut self, initial: PowerSnapshot) -> Option<ShutdownReason> {
        self.status.apply_snapshot(&initial);
        if let Some(reason) = should_shutdown(&initial, self.cfg.min_battery_pct) {
            self.release_lock();
            self.status.battery_shutdowns.fetch_add(1, Ordering::Relaxed);
            return Some(reason);
        }
        self.acquire_lock();
        tracing::info!(
            mode = ?self.cfg.mode,
            wake_lock = self.status.wake_lock_active(),
            has_battery = initial.has_battery,
            on_ac = ?initial.on_ac,
            battery_pct = ?initial.battery_pct,
            min_battery_pct = self.cfg.min_battery_pct,
            poll_secs = self.cfg.poll_interval.as_secs(),
            "power: laptop standby supervisor active"
        );
        None
    }

    /// Runs one supervisor step at `(now_mono, now_wall)`. Returns `Some(reason)` when the server must shut down.
    fn step(&mut self, now_mono: Instant, now_wall: SystemTime) -> Option<ShutdownReason> {
        let mono_delta = now_mono.saturating_duration_since(self.last_mono);
        let wall_delta = now_wall.duration_since(self.last_wall).unwrap_or(Duration::ZERO);
        self.last_mono = now_mono;
        self.last_wall = now_wall;

        let jumped = wall_delta.max(mono_delta);
        let jump_threshold = self.cfg.poll_interval.saturating_add(SUSPEND_JUMP_GRACE);
        let suspend_jump = jumped >= jump_threshold;

        let snap = self.provider.snapshot();
        self.status.apply_snapshot(&snap);

        if let Some(reason) = should_shutdown(&snap, self.cfg.min_battery_pct) {
            self.release_lock();
            self.status.battery_shutdowns.fetch_add(1, Ordering::Relaxed);
            return Some(reason);
        }

        if suspend_jump {
            self.status.suspend_recoveries.fetch_add(1, Ordering::Relaxed);
            tracing::warn!(
                jumped_secs = jumped.as_secs(),
                on_ac = ?snap.on_ac,
                battery_pct = ?snap.battery_pct,
                "power: detected forced OS suspend/resume jump; re-asserting wake lock and trimming heap"
            );
            // Re-assert the OS wake lock freshly after a forced sleep cycle.
            self.release_lock();
            self.acquire_lock();
            (self.on_wake)();
        } else if let Some(guard) = self.guard.as_mut()
            && !guard.is_alive()
        {
            self.release_lock();
            if !self.warned_lock_failure {
                self.warned_lock_failure = true;
                tracing::warn!("power: OS sleep inhibitor exited; wake lock inactive");
            }
        }

        None
    }
}

async fn run_supervisor(
    cfg: PowerConfig,
    provider: Arc<dyn PowerProvider>,
    status: Arc<PowerStatus>,
    initial: PowerSnapshot,
    power_stop_tx: watch::Sender<bool>,
    mut server_stop: watch::Receiver<bool>,
    on_wake: Arc<dyn Fn() + Send + Sync>,
) {
    let mut state = SupervisorState::new(cfg, provider, status, Instant::now(), SystemTime::now(), on_wake);

    if let Some(reason) = state.start(initial) {
        log_shutdown(reason);
        let _ = power_stop_tx.send(true);
        return;
    }

    let mut tick = tokio::time::interval(cfg.poll_interval.max(Duration::from_secs(1)));
    tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    tick.tick().await; // consume immediate first tick

    loop {
        tokio::select! {
            _ = tick.tick() => {
                if let Some(reason) = state.step(Instant::now(), SystemTime::now()) {
                    log_shutdown(reason);
                    let _ = power_stop_tx.send(true);
                    break;
                }
            }
            changed = server_stop.changed() => {
                if changed.is_err() || *server_stop.borrow() {
                    break;
                }
            }
        }
    }

    state.release_lock();
}

fn log_shutdown(reason: ShutdownReason) {
    match reason {
        ShutdownReason::LowBattery { pct, floor } => tracing::warn!(
            battery_pct = pct,
            min_battery_pct = floor,
            "power: battery on DC fell to or below floor; releasing wake lock and initiating graceful shutdown"
        ),
        ShutdownReason::ThermalCritical => tracing::warn!(
            "power: thermal zone reached critical threshold; releasing wake lock and initiating graceful shutdown"
        ),
    }
}

struct SystemPowerProvider;

#[cfg(windows)]
#[allow(unsafe_code)]
mod platform {
    use super::{PowerProvider, PowerSnapshot, SystemPowerProvider, WakeGuard};
    use std::ffi::c_void;

    const POWER_REQUEST_CONTEXT_VERSION: u32 = 0;
    const POWER_REQUEST_CONTEXT_SIMPLE_STRING: u32 = 0x0000_0001;

    const POWER_REQUEST_SYSTEM_REQUIRED: u32 = 1;
    const POWER_REQUEST_AWAY_MODE_REQUIRED: u32 = 2;
    const POWER_REQUEST_EXECUTION_REQUIRED: u32 = 3;

    #[repr(C)]
    #[derive(Clone, Copy)]
    #[allow(dead_code)]
    struct ReasonDetailed {
        localized_reason_module: *mut c_void,
        localized_reason_id: u32,
        reason_string_count: u32,
        reason_strings: *const *const u16,
    }

    #[repr(C)]
    #[allow(dead_code)]
    union ReasonUnion {
        detailed: ReasonDetailed,
        simple_reason_string: *const u16,
    }

    #[repr(C)]
    struct ReasonContext {
        version: u32,
        flags: u32,
        reason: ReasonUnion,
    }

    #[repr(C)]
    #[allow(dead_code)]
    struct SystemPowerStatus {
        ac_line_status: u8,
        battery_flag: u8,
        battery_life_percent: u8,
        system_status_flag: u8,
        battery_life_time: u32,
        battery_full_life_time: u32,
    }

    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn PowerCreateRequest(context: *const ReasonContext) -> *mut c_void;
        fn PowerSetRequest(power_request: *mut c_void, request_type: u32) -> i32;
        fn PowerClearRequest(power_request: *mut c_void, request_type: u32) -> i32;
        fn CloseHandle(h_object: *mut c_void) -> i32;
        fn GetSystemPowerStatus(lp_system_power_status: *mut SystemPowerStatus) -> i32;
    }

    struct WinWakeGuard {
        handle: *mut c_void,
        away_mode: bool,
        execution: bool,
    }

    // SAFETY: Win32 power-request HANDLEs returned by PowerCreateRequest are process-wide kernel object handles
    // (not thread-affine) and may be cleared and closed from any thread in the same process.
    unsafe impl Send for WinWakeGuard {}

    impl WakeGuard for WinWakeGuard {}

    impl Drop for WinWakeGuard {
        fn drop(&mut self) {
            // SAFETY: `self.handle` is a valid non-null, non-INVALID_HANDLE_VALUE handle owned exclusively by this
            // guard, and Drop executes at most once.
            unsafe {
                if self.execution {
                    let _ = PowerClearRequest(self.handle, POWER_REQUEST_EXECUTION_REQUIRED);
                }
                if self.away_mode {
                    let _ = PowerClearRequest(self.handle, POWER_REQUEST_AWAY_MODE_REQUIRED);
                }
                let _ = PowerClearRequest(self.handle, POWER_REQUEST_SYSTEM_REQUIRED);
                let _ = CloseHandle(self.handle);
            }
        }
    }

    impl PowerProvider for SystemPowerProvider {
        fn snapshot(&self) -> PowerSnapshot {
            let mut raw = SystemPowerStatus {
                ac_line_status: 255,
                battery_flag: 255,
                battery_life_percent: 255,
                system_status_flag: 0,
                battery_life_time: u32::MAX,
                battery_full_life_time: u32::MAX,
            };
            // SAFETY: `raw` is a valid aligned out-struct with exact Win32 SYSTEM_POWER_STATUS layout.
            let ok = unsafe { GetSystemPowerStatus(&mut raw) };
            if ok == 0 {
                return PowerSnapshot::default();
            }
            let has_battery = raw.battery_flag != 255 && (raw.battery_flag & 128) == 0;
            let on_ac = match raw.ac_line_status {
                0 => Some(false),
                1 => Some(true),
                _ => None,
            };
            let battery_pct = (raw.battery_life_percent <= 100).then_some(raw.battery_life_percent);
            PowerSnapshot { has_battery, on_ac, battery_pct, thermal_critical: false }
        }

        fn acquire_wake_lock(&self) -> Result<Box<dyn WakeGuard>, String> {
            let reason_utf16: Vec<u16> = "Aether server active".encode_utf16().chain(std::iter::once(0)).collect();
            let ctx = ReasonContext {
                version: POWER_REQUEST_CONTEXT_VERSION,
                flags: POWER_REQUEST_CONTEXT_SIMPLE_STRING,
                reason: ReasonUnion { simple_reason_string: reason_utf16.as_ptr() },
            };
            let invalid = (-1_isize) as *mut c_void;
            // SAFETY: `ctx` points to a NUL-terminated UTF-16 string valid for the entire PowerCreateRequest call;
            // kernel32 copies the string internally.
            let handle = unsafe { PowerCreateRequest(&ctx) };
            if handle.is_null() || handle == invalid {
                return Err("Win32 PowerCreateRequest failed".into());
            }
            // SAFETY: `handle` is a valid power-request kernel handle owned exclusively here.
            let sys_ok = unsafe { PowerSetRequest(handle, POWER_REQUEST_SYSTEM_REQUIRED) } != 0;
            if !sys_ok {
                // SAFETY: Release the newly created handle before returning error.
                unsafe {
                    let _ = CloseHandle(handle);
                }
                return Err("Win32 PowerSetRequest(SystemRequired) failed".into());
            }
            // Best-effort requests: Away Mode may be disabled by Group Policy, and ExecutionRequired is S0ix-only.
            // SAFETY: `handle` is valid and owned here.
            let away_mode = unsafe { PowerSetRequest(handle, POWER_REQUEST_AWAY_MODE_REQUIRED) } != 0;
            // SAFETY: `handle` is valid and owned here.
            let execution = unsafe { PowerSetRequest(handle, POWER_REQUEST_EXECUTION_REQUIRED) } != 0;
            Ok(Box::new(WinWakeGuard { handle, away_mode, execution }))
        }
    }
}

#[cfg(target_os = "linux")]
mod platform {
    use super::{PowerProvider, PowerSnapshot, SystemPowerProvider, WakeGuard};
    use std::path::Path;
    use std::process::{Child, ChildStdin, Command, Stdio};

    /// Safety margin below ACPI critical thermal trip point (3°C in millidegrees).
    const THERMAL_MARGIN_MC: i64 = 3_000;

    struct LinuxWakeGuard {
        child: Child,
        _stdin: Option<ChildStdin>,
    }

    impl WakeGuard for LinuxWakeGuard {
        fn is_alive(&mut self) -> bool {
            matches!(self.child.try_wait(), Ok(None))
        }
    }

    impl Drop for LinuxWakeGuard {
        fn drop(&mut self) {
            self._stdin = None;
            let _ = self.child.kill();
            let _ = self.child.wait();
        }
    }

    impl PowerProvider for SystemPowerProvider {
        fn snapshot(&self) -> PowerSnapshot {
            let mut snap = read_power_supply(Path::new("/sys/class/power_supply"));
            snap.thermal_critical = read_thermal_critical(Path::new("/sys/class/thermal"));
            snap
        }

        fn acquire_wake_lock(&self) -> Result<Box<dyn WakeGuard>, String> {
            let mut child = Command::new("systemd-inhibit")
                .args([
                    "--what=handle-lid-switch:sleep:idle",
                    "--who=aether-server",
                    "--why=Aether laptop standby server",
                    "--mode=block",
                    "cat",
                ])
                .stdin(Stdio::piped())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .spawn()
                .map_err(|e| format!("systemd-inhibit: {e}"))?;
            let stdin = child.stdin.take();
            Ok(Box::new(LinuxWakeGuard { child, _stdin: stdin }))
        }
    }

    pub(super) fn read_power_supply(root: &Path) -> PowerSnapshot {
        let Ok(entries) = std::fs::read_dir(root) else {
            return PowerSnapshot::default();
        };
        let mut has_battery = false;
        let mut saw_mains = false;
        let mut mains_online = false;
        let mut bat_caps: Vec<u16> = Vec::new();
        let mut bat_discharging = false;
        let mut bat_ac_hint = false;

        for entry in entries.flatten() {
            let dir = entry.path();
            let Ok(kind) = std::fs::read_to_string(dir.join("type")) else { continue };
            match kind.trim() {
                "Battery" => {
                    if let Ok(present) = std::fs::read_to_string(dir.join("present"))
                        && present.trim() == "0"
                    {
                        continue;
                    }
                    has_battery = true;
                    if let Ok(cap) = std::fs::read_to_string(dir.join("capacity"))
                        && let Ok(pct) = cap.trim().parse::<u16>()
                    {
                        bat_caps.push(pct.min(100));
                    }
                    if let Ok(status) = std::fs::read_to_string(dir.join("status")) {
                        match status.trim() {
                            "Discharging" => bat_discharging = true,
                            "Charging" | "Full" | "Not charging" => bat_ac_hint = true,
                            _ => {}
                        }
                    }
                }
                "Mains" | "USB" | "USB_PD" | "USB_C" => {
                    saw_mains = true;
                    if let Ok(online) = std::fs::read_to_string(dir.join("online"))
                        && online.trim() == "1"
                    {
                        mains_online = true;
                    }
                }
                _ => {}
            }
        }

        let on_ac = if saw_mains {
            Some(mains_online)
        } else if bat_discharging {
            Some(false)
        } else if bat_ac_hint {
            Some(true)
        } else {
            None
        };
        let battery_pct = if bat_caps.is_empty() {
            None
        } else {
            let sum: u32 = bat_caps.iter().map(|&c| u32::from(c)).sum();
            Some((sum / bat_caps.len() as u32) as u8)
        };
        PowerSnapshot { has_battery, on_ac, battery_pct, thermal_critical: false }
    }

    pub(super) fn read_thermal_critical(root: &Path) -> bool {
        let Ok(entries) = std::fs::read_dir(root) else {
            return false;
        };
        for entry in entries.flatten() {
            let name = entry.file_name();
            if !name.to_string_lossy().starts_with("thermal_zone") {
                continue;
            }
            let dir = entry.path();
            let Ok(temp_s) = std::fs::read_to_string(dir.join("temp")) else { continue };
            let Ok(temp_mc) = temp_s.trim().parse::<i64>() else { continue };
            if temp_mc <= 0 || temp_mc > 150_000 {
                continue;
            }
            let Ok(files) = std::fs::read_dir(&dir) else { continue };
            for f in files.flatten() {
                let fname = f.file_name();
                let fname = fname.to_string_lossy();
                let Some(idx) = fname.strip_prefix("trip_point_").and_then(|s| s.strip_suffix("_type")) else {
                    continue;
                };
                let Ok(kind) = std::fs::read_to_string(f.path()) else { continue };
                if kind.trim() != "critical" {
                    continue;
                }
                let Ok(crit_s) = std::fs::read_to_string(dir.join(format!("trip_point_{idx}_temp"))) else {
                    continue;
                };
                if let Ok(crit_mc) = crit_s.trim().parse::<i64>()
                    && (60_000..=130_000).contains(&crit_mc)
                    && temp_mc >= crit_mc.saturating_sub(THERMAL_MARGIN_MC)
                {
                    return true;
                }
            }
        }
        false
    }
}

#[cfg(not(any(windows, target_os = "linux")))]
mod platform {
    use super::{PowerProvider, PowerSnapshot, SystemPowerProvider, WakeGuard};

    impl PowerProvider for SystemPowerProvider {
        fn snapshot(&self) -> PowerSnapshot {
            PowerSnapshot::default()
        }

        fn acquire_wake_lock(&self) -> Result<Box<dyn WakeGuard>, String> {
            Err("OS wake lock is not implemented on this platform".into())
        }
    }
}

#[cfg(test)]
mod tests {
    #![allow(clippy::unwrap_used)]

    use super::*;
    use std::sync::Mutex;
    use std::sync::atomic::AtomicUsize;

    struct MockGuard {
        active_locks: Arc<AtomicUsize>,
        alive: Arc<AtomicBool>,
    }

    impl WakeGuard for MockGuard {
        fn is_alive(&mut self) -> bool {
            self.alive.load(Ordering::Relaxed)
        }
    }

    impl Drop for MockGuard {
        fn drop(&mut self) {
            self.active_locks.fetch_sub(1, Ordering::Relaxed);
        }
    }

    struct MockProvider {
        snap: Mutex<PowerSnapshot>,
        active_locks: Arc<AtomicUsize>,
        acquire_count: Arc<AtomicUsize>,
        alive: Arc<AtomicBool>,
    }

    impl MockProvider {
        fn new(initial: PowerSnapshot) -> Self {
            Self {
                snap: Mutex::new(initial),
                active_locks: Arc::new(AtomicUsize::new(0)),
                acquire_count: Arc::new(AtomicUsize::new(0)),
                alive: Arc::new(AtomicBool::new(true)),
            }
        }

        fn set(&self, snap: PowerSnapshot) {
            *self.snap.lock().unwrap() = snap;
        }
    }

    impl PowerProvider for MockProvider {
        fn snapshot(&self) -> PowerSnapshot {
            *self.snap.lock().unwrap()
        }

        fn acquire_wake_lock(&self) -> Result<Box<dyn WakeGuard>, String> {
            self.active_locks.fetch_add(1, Ordering::Relaxed);
            self.acquire_count.fetch_add(1, Ordering::Relaxed);
            Ok(Box::new(MockGuard { active_locks: self.active_locks.clone(), alive: self.alive.clone() }))
        }
    }

    #[tokio::test]
    async fn auto_mode_stays_inert_on_desktop_without_battery() {
        let provider = Arc::new(MockProvider::new(PowerSnapshot {
            has_battery: false,
            on_ac: Some(true),
            battery_pct: None,
            thermal_critical: false,
        }));
        let (_stop_tx, stop_rx) = watch::channel(false);
        let cfg =
            PowerConfig { mode: LaptopStandbyMode::Auto, min_battery_pct: 20, poll_interval: Duration::from_secs(15) };
        let (status, power_rx) = spawn_with_provider(cfg, provider.clone(), stop_rx, Arc::new(|| {}));
        assert!(!status.wake_lock_active());
        assert_eq!(status.on_ac(), 1);
        assert_eq!(status.battery_pct(), -1);
        assert_eq!(provider.acquire_count.load(Ordering::Relaxed), 0);
        assert!(!*power_rx.borrow());
    }

    #[tokio::test]
    async fn off_mode_never_acquires_wake_lock_even_on_laptop() {
        let provider = Arc::new(MockProvider::new(PowerSnapshot {
            has_battery: true,
            on_ac: Some(false),
            battery_pct: Some(5),
            thermal_critical: true,
        }));
        let (_stop_tx, stop_rx) = watch::channel(false);
        let cfg =
            PowerConfig { mode: LaptopStandbyMode::Off, min_battery_pct: 20, poll_interval: Duration::from_secs(15) };
        let (status, power_rx) = spawn_with_provider(cfg, provider.clone(), stop_rx, Arc::new(|| {}));
        assert!(!status.wake_lock_active());
        assert_eq!(provider.acquire_count.load(Ordering::Relaxed), 0);
        assert!(!*power_rx.borrow());
    }

    #[tokio::test]
    async fn auto_mode_acquires_on_laptop_and_releases_on_server_stop() {
        let provider = Arc::new(MockProvider::new(PowerSnapshot {
            has_battery: true,
            on_ac: Some(true),
            battery_pct: Some(92),
            thermal_critical: false,
        }));
        let (stop_tx, stop_rx) = watch::channel(false);
        let cfg =
            PowerConfig { mode: LaptopStandbyMode::Auto, min_battery_pct: 20, poll_interval: Duration::from_secs(15) };
        let (status, power_rx) = spawn_with_provider(cfg, provider.clone(), stop_rx, Arc::new(|| {}));
        tokio::time::sleep(Duration::from_millis(30)).await;
        assert!(status.wake_lock_active());
        assert_eq!(provider.active_locks.load(Ordering::Relaxed), 1);
        assert_eq!(status.on_ac(), 1);
        assert_eq!(status.battery_pct(), 92);
        assert!(!*power_rx.borrow());

        let _ = stop_tx.send(true);
        tokio::time::sleep(Duration::from_millis(30)).await;
        assert!(!status.wake_lock_active());
        assert_eq!(provider.active_locks.load(Ordering::Relaxed), 0);
    }

    #[test]
    fn dc_low_battery_releases_lock_and_triggers_shutdown_but_ac_is_exempt() {
        let provider = Arc::new(MockProvider::new(PowerSnapshot {
            has_battery: true,
            on_ac: Some(true),
            battery_pct: Some(12), // low charge, but plugged into AC -> keep running!
            thermal_critical: false,
        }));
        let status = Arc::new(PowerStatus::default());
        let cfg =
            PowerConfig { mode: LaptopStandbyMode::On, min_battery_pct: 20, poll_interval: Duration::from_secs(15) };
        let t0 = Instant::now();
        let w0 = SystemTime::now();
        let mut sup = SupervisorState::new(cfg, provider.clone(), status.clone(), t0, w0, Arc::new(|| {}));

        assert_eq!(sup.start(provider.snapshot()), None);
        assert!(status.wake_lock_active());
        assert_eq!(provider.active_locks.load(Ordering::Relaxed), 1);

        // Unplug AC at 25% -> still above floor.
        provider.set(PowerSnapshot {
            has_battery: true,
            on_ac: Some(false),
            battery_pct: Some(25),
            thermal_critical: false,
        });
        assert_eq!(sup.step(t0 + Duration::from_secs(15), w0 + Duration::from_secs(15)), None);
        assert!(status.wake_lock_active());
        assert_eq!(status.on_ac(), 0);
        assert_eq!(status.battery_pct(), 25);

        // Drop to 20% on DC -> release wake lock immediately and request graceful shutdown!
        provider.set(PowerSnapshot {
            has_battery: true,
            on_ac: Some(false),
            battery_pct: Some(20),
            thermal_critical: false,
        });
        assert_eq!(
            sup.step(t0 + Duration::from_secs(30), w0 + Duration::from_secs(30)),
            Some(ShutdownReason::LowBattery { pct: 20, floor: 20 })
        );
        assert!(!status.wake_lock_active());
        assert_eq!(provider.active_locks.load(Ordering::Relaxed), 0);
        assert_eq!(status.battery_shutdowns(), 1);
    }

    #[test]
    fn thermal_critical_triggers_graceful_shutdown_and_releases_lock() {
        let provider = Arc::new(MockProvider::new(PowerSnapshot {
            has_battery: true,
            on_ac: Some(true),
            battery_pct: Some(100),
            thermal_critical: false,
        }));
        let status = Arc::new(PowerStatus::default());
        let cfg = PowerConfig {
            mode: LaptopStandbyMode::On,
            min_battery_pct: 0, // battery floor disabled, thermal guard still active
            poll_interval: Duration::from_secs(15),
        };
        let t0 = Instant::now();
        let w0 = SystemTime::now();
        let mut sup = SupervisorState::new(cfg, provider.clone(), status.clone(), t0, w0, Arc::new(|| {}));
        assert_eq!(sup.start(provider.snapshot()), None);

        provider.set(PowerSnapshot {
            has_battery: true,
            on_ac: Some(true),
            battery_pct: Some(100),
            thermal_critical: true,
        });
        assert_eq!(
            sup.step(t0 + Duration::from_secs(15), w0 + Duration::from_secs(15)),
            Some(ShutdownReason::ThermalCritical)
        );
        assert!(!status.wake_lock_active());
        assert_eq!(provider.active_locks.load(Ordering::Relaxed), 0);
        assert_eq!(status.battery_shutdowns(), 1);
    }

    #[test]
    fn forced_suspend_clock_jump_reasserts_wake_lock_and_runs_recovery_hook() {
        let provider = Arc::new(MockProvider::new(PowerSnapshot {
            has_battery: true,
            on_ac: Some(true),
            battery_pct: Some(85),
            thermal_critical: false,
        }));
        let status = Arc::new(PowerStatus::default());
        let woke = Arc::new(AtomicUsize::new(0));
        let woke_hook = woke.clone();
        let cfg =
            PowerConfig { mode: LaptopStandbyMode::Auto, min_battery_pct: 20, poll_interval: Duration::from_secs(15) };
        let t0 = Instant::now();
        let w0 = SystemTime::now();
        let mut sup = SupervisorState::new(
            cfg,
            provider.clone(),
            status.clone(),
            t0,
            w0,
            Arc::new(move || {
                woke_hook.fetch_add(1, Ordering::Relaxed);
            }),
        );
        assert_eq!(sup.start(provider.snapshot()), None);
        assert_eq!(provider.acquire_count.load(Ordering::Relaxed), 1);

        // Simulate Linux S3 sleep: Instant paused (+15s), wall clock jumped by 5 minutes (+300s).
        assert_eq!(sup.step(t0 + Duration::from_secs(15), w0 + Duration::from_secs(300)), None);
        assert_eq!(status.suspend_recoveries(), 1);
        assert_eq!(woke.load(Ordering::Relaxed), 1);
        assert_eq!(provider.acquire_count.load(Ordering::Relaxed), 2, "wake lock must be freshly re-asserted");
        assert_eq!(provider.active_locks.load(Ordering::Relaxed), 1, "old wake lock must be dropped cleanly");
        assert!(status.wake_lock_active());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn linux_sysfs_power_and_thermal_parsers() {
        let tmp = tempfile::tempdir().unwrap();
        let ps = tmp.path().join("power_supply");
        std::fs::create_dir_all(ps.join("BAT0")).unwrap();
        std::fs::write(ps.join("BAT0/type"), "Battery\n").unwrap();
        std::fs::write(ps.join("BAT0/present"), "1\n").unwrap();
        std::fs::write(ps.join("BAT0/capacity"), "67\n").unwrap();
        std::fs::write(ps.join("BAT0/status"), "Discharging\n").unwrap();
        std::fs::create_dir_all(ps.join("AC")).unwrap();
        std::fs::write(ps.join("AC/type"), "Mains\n").unwrap();
        std::fs::write(ps.join("AC/online"), "0\n").unwrap();

        let snap = platform::read_power_supply(&ps);
        assert!(snap.has_battery);
        assert_eq!(snap.on_ac, Some(false));
        assert_eq!(snap.battery_pct, Some(67));

        let th = tmp.path().join("thermal");
        std::fs::create_dir_all(th.join("thermal_zone0")).unwrap();
        std::fs::write(th.join("thermal_zone0/temp"), "92000\n").unwrap();
        std::fs::write(th.join("thermal_zone0/trip_point_0_type"), "critical\n").unwrap();
        std::fs::write(th.join("thermal_zone0/trip_point_0_temp"), "100000\n").unwrap();
        assert!(!platform::read_thermal_critical(&th));

        std::fs::write(th.join("thermal_zone0/temp"), "97500\n").unwrap();
        assert!(platform::read_thermal_critical(&th));
    }

    #[cfg(windows)]
    #[test]
    fn windows_power_provider_queries_and_releases_cleanly() {
        let provider = SystemPowerProvider;
        let _snap = provider.snapshot();
        if let Ok(guard) = provider.acquire_wake_lock() {
            drop(guard);
        }
    }
}
