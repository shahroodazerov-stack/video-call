# Running `aether-server` on a Windows 10/11 Laptop (Closed-Lid Standby Mode)

This kit lets you turn any Windows 10 or Windows 11 laptop into a quiet, always-on Aether server (`gateway`, `bridge`, `turn`, `standby`, or `witness`) that **starts with a double-click**, **stays online over Wi-Fi when you close the lid**, opens a **live Pure-Persian operator dashboard**, protects the battery and database during power outages, and **reverts cleanly in one click or one command**.

## Quick start (double-click — no terminal required)

1. Download **[`aether-windows-server.zip`](https://github.com/shahroodazerov-stack/video-call/releases/latest/download/aether-windows-server.zip)** and unzip it to any folder on your Windows 10/11 laptop.
2. **Double-click `aether-server.exe`** in the unzipped folder.
3. On first launch, `aether-server.exe` automatically:
   - Loads `aether.env` from the same folder (or applies built-in zero-config laptop defaults: `AETHER_PROFILE=micro`, `AETHER_HTTP_ADDR=0.0.0.0:443`, `AETHER_METRICS_ADDR=127.0.0.1:9464`, `AETHER_LAPTOP_STANDBY=on`, `AETHER_DATA_DIR=.\data`).
   - Checks whether the `"Aether Laptop Server"` Windows power plan is active; if not, elevates `setup-laptop-server.ps1` once via Windows UAC so closing the lid never sleeps the laptop or disconnects Wi-Fi (set `AETHER_AUTO_SETUP_WINDOWS=off` to skip).
   - Starts the encrypted server + Win32 closed-lid wake lock (`PowerSetRequest`) and opens the **live Pure-Persian operator dashboard** in your default browser at **`http://127.0.0.1:9464/`** (set `AETHER_DASHBOARD_OPEN=false` to keep it headless).

### Live Pure-Persian operator dashboard (`http://127.0.0.1:9464/`)

Bound strictly to loopback (`127.0.0.1`) so it is only reachable on your laptop itself, the built-in dashboard streams live telemetry every 2 seconds (and stays zero-cost when closed):

- **Connected clients & origins:** active user count, active connections, exact peer IP address & port, transport (`WebSocket` / `HTTP/3` / `Stealth`), connection duration, offline country lookup (plus an optional **OFF-by-default** browser-side city/ISP lookup toggle).
- **Messaging & encrypted traffic:** total messages sent/received, encrypted message volume (bytes), live RX/TX bandwidth rate and cumulative traffic, and peak concurrent connections.
- **Voice, video & stealth calls:** active 1:1 / group / stealth calls, per-call codec/mode and media byte volume, plus TURN relay allocations and relayed traffic.
- **Laptop power & health:** uptime, resident RAM, active power scheme, AC/battery percentage, wake-lock status, and suspend recovery counter.
- **One-click controls** (CSRF-protected with a random per-boot `X-Aether-Token`): disconnect a single client, **restore your original Windows power plan** (`restore-laptop-power.ps1`), or perform a **safe `redb`-flushed shutdown**.

---

## Connect phones

**The connection is not disguised yet:** a filtering system can detect it. Do not give the code to anyone in Iran for now.

Group calls work out of the box: the `livekit` folder in the download is started by the server and reached through
the same port. Keep the folder beside `aether-server.exe`.

The `tor` folder in the download lets the dashboard publish the server on the Tor network too. It is off until you turn it on, and the phone app does not use that route yet.

The dashboard shows a QR code. In the app, tap «اتصال به سرور خودم» on the first screen and scan it. On the same Wi-Fi this is all it takes.

For phones outside your home, press «اجازه اتصال از اینترنت» on the dashboard. It asks your router to forward port 443 (TCP and UDP) and adds your public address to the code; scan the new code. Only a phone with the code can sign up or use the server (`AETHER_PRIVATE=true`); anyone else sees an ordinary web page. Anyone who has the code can see your home address and join, so share it only with people you trust. If the router cannot be set up automatically, or your provider gives no public address, the dashboard says so.

---

## How the two standby layers work together

1. **Built-in runtime power guard (`aether-server.exe`)** — zero external dependencies:
   - Automatically activates whenever a system battery is present (`AETHER_LAPTOP_STANDBY=auto`, default; `aether.env.laptop` sets `on`; set `off` to disable; inert on desktops and VPS nodes).
   - Holds a process-scoped Win32 power request (`PowerCreateRequest` / `PowerSetRequest`: `SystemRequired`, plus best-effort `AwayModeRequired` for S3 laptops and `ExecutionRequired` for Modern Standby / S0ix) labeled `"Aether server active"` in `powercfg /requests`. Because it is kernel-handle-scoped, Windows automatically releases it when `aether-server.exe` exits or crashes.
   - Polls AC/battery status via `GetSystemPowerStatus` every `AETHER_POWER_POLL_SECS` (default `15` s). If the laptop is unplugged and battery charge drops to or below `AETHER_MIN_BATTERY_PCT` (default `20`%, set `0` to disable), the server releases its wake lock immediately, sends `SERVER_RESTARTING` (WebSocket close `1012`) to connected clients, flushes `redb` durably, and exits cleanly (`0`) before Windows hibernates or cuts power.
   - Detects forced OS suspend/resume clock jumps, logs a recovery warning, trims freed heap, re-asserts the wake lock, and increments `aether_power_suspend_recoveries_total`.
2. **Reversible Windows host power plan (`setup-laptop-server.ps1`)**:
   - Windows enforces the **Lid Close Action** in Power Options *before* application wake requests take effect. `setup-laptop-server.ps1` saves your current power plan GUID to `C:\ProgramData\Aether\previous-power-plan.txt`, clones a dedicated `"Aether Laptop Server"` scheme, sets **Lid Close = Do Nothing** (AC & DC), **Sleep/Hibernate = Never**, **Display Off = 60 s**, **Modern Standby Network Connectivity = Enabled**, **Wi-Fi Power Saving = Maximum Performance**, disables physical NIC power-off, and caps **Max Processor State** at **80% AC / 60% DC** so closed-lid thermals stay cool and quiet.

---

## 1. Build `aether-server.exe` from source (optional)

If you prefer compiling locally instead of downloading `aether-windows-server.zip`, install [Rust 1.90+](https://rustup.rs/) with the MSVC toolchain (`x86_64-pc-windows-msvc`), then build:

```powershell
cd backend-rs
cargo build --release --locked -p aether-server
```

Copy `target\release\aether-server.exe` next to `aether.env.laptop` (renamed to `aether.env`), `setup-laptop-server.ps1`, and `restore-laptop-power.ps1`, then double-click `aether-server.exe` — or place it in `C:\ProgramData\Aether\bin\aether-server.exe` for unattended service mode below.

## 2. Customize `aether.env` (optional)

Passcode sign-up is off until you set `AETHER_JOIN_PASSCODE` in `aether.env` and restart the server. Without it, and without an SMS service, people can still create a phone-less account from the app. Accounts that already exist keep signing in.

Start from [`aether.env.laptop`](aether.env.laptop) (bundled as `aether.env` in the release zip) or [`../aether.env.example`](../aether.env.example). For a quiet, ultra-lean closed-lid laptop server (e.g. a stealth bridge or small origin gateway), `AETHER_PROFILE=micro` keeps RAM and CPU usage tiny:

```ini
AETHER_PROFILE=micro
AETHER_DATA_DIR=.\data
AETHER_HTTP_ADDR=0.0.0.0:443
AETHER_METRICS_ADDR=127.0.0.1:9464
AETHER_DASHBOARD_OPEN=true

# Built-in laptop standby supervisor (defaults shown)
AETHER_LAPTOP_STANDBY=on
AETHER_MIN_BATTERY_PCT=20
AETHER_POWER_POLL_SECS=15
```

## 3. Manual / unattended Windows host setup (Admin PowerShell)

**Option A — Power plan only (run `aether-server.exe` manually):**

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
