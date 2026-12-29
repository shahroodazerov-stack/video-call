# Running `aether-server` on a Windows 10/11 Laptop (Closed-Lid Standby Mode)

This kit lets you use a Windows 10 or Windows 11 laptop as a quiet, always-on Aether server (`gateway`, `bridge`, `turn`, `standby`, or `witness`) that **stays online when you close the lid**, protects the battery and database during power outages, and **reverts cleanly in one command**.

## How the two layers work together

1. **Built-in runtime power guard (`aether-server.exe`)** — zero external dependencies:
   - Automatically activates whenever a system battery is present (`AETHER_LAPTOP_STANDBY=auto`, default; set `on` to force or `off` to disable; inert on desktops and VPS nodes).
   - Holds a process-scoped Win32 power request (`PowerCreateRequest` / `PowerSetRequest`: `SystemRequired`, plus best-effort `AwayModeRequired` for S3 laptops and `ExecutionRequired` for Modern Standby / S0ix) labeled `"Aether server active"` in `powercfg /requests`. Because it is kernel-handle-scoped, Windows automatically releases it when `aether-server.exe` exits or crashes.
   - Polls AC/battery status via `GetSystemPowerStatus` every `AETHER_POWER_POLL_SECS` (default `15` s). If the laptop is unplugged and battery charge drops to or below `AETHER_MIN_BATTERY_PCT` (default `20`%, set `0` to disable), the server releases its wake lock immediately, sends `SERVER_RESTARTING` (WebSocket close `1012`) to connected clients, flushes `redb` durably, and exits cleanly (`0`) before Windows hibernates or cuts power.
   - Detects forced OS suspend/resume clock jumps, logs a recovery warning, trims freed heap, re-asserts the wake lock, and increments `aether_power_suspend_recoveries_total`.
2. **Reversible Windows host power plan (`setup-laptop-server.ps1`)**:
   - Windows enforces the **Lid Close Action** in Power Options *before* application wake requests take effect. `setup-laptop-server.ps1` saves your current power plan GUID to `C:\ProgramData\Aether\previous-power-plan.txt`, clones a dedicated `"Aether Laptop Server"` scheme, sets **Lid Close = Do Nothing** (AC & DC), **Sleep/Hibernate = Never**, **Display Off = 60 s**, **Modern Standby Network Connectivity = Enabled**, **Wi-Fi Power Saving = Maximum Performance**, disables physical NIC power-off, and caps **Max Processor State** at **80% AC / 60% DC** so closed-lid thermals stay cool and quiet.

---

## 1. Build `aether-server.exe` natively on Windows

Install [Rust 1.90+](https://rustup.rs/) with the MSVC toolchain (`x86_64-pc-windows-msvc`), then build:

```powershell
cd backend-rs
cargo build --release --locked -p aether-server
```

Copy the resulting `target\release\aether-server.exe` to `C:\ProgramData\Aether\bin\aether-server.exe` (or run it from anywhere with `start-aether.ps1`).

## 2. Create `C:\ProgramData\Aether\aether.env`

Start from [`../aether.env.example`](../aether.env.example). For a quiet, ultra-lean closed-lid laptop server (e.g. a stealth bridge or small origin gateway), `AETHER_PROFILE=micro` keeps RAM and CPU usage tiny:

```ini
AETHER_PROFILE=micro
AETHER_DATA_DIR=C:\ProgramData\Aether\data
AETHER_HTTP_ADDR=0.0.0.0:443
AETHER_PUBLIC_URL=https://chat.example.com
AETHER_METRICS_ADDR=127.0.0.1:9464

# Built-in laptop standby supervisor (defaults shown)
AETHER_LAPTOP_STANDBY=auto
AETHER_MIN_BATTERY_PCT=20
AETHER_POWER_POLL_SECS=15
```

## 3. Configure the Windows laptop host (Admin PowerShell)

**Option A — Power plan only (run `aether-server.exe` yourself):**

```powershell
.\setup-laptop-server.ps1
.\start-aether.ps1 -BinaryPath C:\ProgramData\Aether\bin\aether-server.exe -EnvFile C:\ProgramData\Aether\aether.env
```

**Option B — Full unattended setup (Power plan + NTFS ACL lockdown + boot Scheduled Task + Firewall):**

```powershell
.\setup-laptop-server.ps1 -InstallTask -OpenFirewall -MaxCpuAc 80 -MaxCpuDc 60
Start-ScheduledTask -TaskName AetherServer
```

> **Closed-lid airflow tip:** Keep the laptop on a hard surface with its rear/side exhaust vents unobstructed. If your laptop runs warm, lower the CPU cap (for example `-MaxCpuAc 65 -MaxCpuDc 50`) and set `AETHER_PROFILE=micro`.

## 4. Verify it stays online with the lid closed

While `aether-server.exe` is running, open an **Administrator PowerShell** and check:

```powershell
powercfg /getactivescheme
powercfg /requests
```

You should see `Aether Laptop Server` as the active scheme and `"Aether server active"` listed under `SYSTEM:` (and `AWAYMODE:` / `EXECUTION:` where supported by firmware).

If `AETHER_METRICS_ADDR=127.0.0.1:9464` is enabled, verify live power metrics:

```powershell
Invoke-RestMethod http://127.0.0.1:9464/metrics | Select-String "aether_power_"
```

Exposed metrics:
- `aether_power_wake_lock_active` (`1` while held, `0` otherwise)
- `aether_power_on_ac` (`1` AC, `0` battery, `-1` unknown)
- `aether_power_battery_percent` (`0`–`100`, or `-1` when absent/unknown)
- `aether_power_suspend_recoveries_total`
- `aether_power_battery_shutdowns_total`

## 5. Using WSL2 instead of native Windows?

Native `aether-server.exe` is strongly recommended on Windows laptops because it gets direct Win32 wake-lock + battery telemetry and avoids Hyper-V virtual NIC/NAT forwarding overhead. If you prefer running the Linux binary inside WSL2, you **must still run `.\setup-laptop-server.ps1` on the Windows host** (WSL2 guests cannot override the Windows lid-close action), and forward inbound ports from Windows to WSL2 via `netsh interface portproxy`.

## 6. Undo everything in one command

Restore your original Windows power plan and NIC power settings:

```powershell
.\restore-laptop-power.ps1
```

To also remove the `AetherServer` Scheduled Task and Windows Firewall rules:

```powershell
.\restore-laptop-power.ps1 -RemoveAll
```
