# Number-based room

When the existing account has Maximum Privacy enabled, the launcher opens that account without creating a WebView or starting the room engine. The numbered room uses direct network connections and is unavailable while that setting is on.

The main launcher is RoomActivity. RoomUi calls the existing AuthPage, AuthTextField, AetherPage, BubblePool, ChatRow, AetherMessageBubble, PersonBubble, CallControlButton and HangUpButton. The account link opens the previous MainActivity. Their servers and identities are independent. The new room does not import old contacts or conversations.

The signed local assets under app/src/main/assets/room supply the media and networking engine. The Android UI receives presentation data through a WebMessagePort scoped to the bundled room page. Only same-origin POST /r may reach the network through the WebView. WebRTC may connect peers directly and contact STUN servers. If peer media cannot connect, the same call can exchange encrypted Opus speech and small WebP images via HTTPS. Open the room on both devices for incoming calls. A foreground service helps active calls survive screen-off. Recovery after an app kill or total network loss is not guaranteed.

## Deployment

The deployed Worker uses a D1 binding named DB. Apply drizzle/0000_room.sql and then drizzle/0001_laptop.sql once each. Set ROOM_CODE, ROOM_PASSWORD and HOST_KEY as server secrets. Do not put them in the APK or in Git. The Worker exposes GET /health, POST /r and a private POST /host endpoint. For a replacement deployment, change HOST in RoomEngine.java to the HTTPS origin's hostname. The previous gateway protocol is independent from this Worker. The standard main app builds with the repository's Gradle release instructions and release signing environment variables.

The shared passcode admits any holder. A device key prevents taking an existing display name from another installation. Text and relayed call packets are encrypted by the clients using Web Crypto. The server can see names, membership, routing metadata, public keys and activity. This room does not implement the original gateway's identity verification or ratchet protocol. Keep device data protected. Clearing app data loses the local key and the ability to reclaim the same name.

The OpusScript 0.1.1 module contains static bindings generated for the packaged libopus WebAssembly file. Both licenses are included next to the module. No codec download is required during a call.

## Windows host

This room uses a laptop and an HTTPS service together. The server executable runs the local admission and routing logic, session management and Persian dashboard. It connects outward to the gateway. The gateway authenticates the room number and password, maintains the saved directory and encrypted message store, and carries any relayed audio or video. Computers behind a home router need no inbound firewall rules or IP registration.

The laptop sends an authenticated heartbeat and reads pending joins, encrypted messages and call setup requests. It accepts or rejects the requests and routes traffic only between known member IDs. Packets for an active call travel directly between phones when possible or over HTTPS without an extra hop through the laptop. A missed laptop response falls back to hosted processing after a short timeout. Public room access requires a reachable gateway even with the laptop on. Closing the host does not shut down the hosted room.

### Run

1. Keep the personalized EXE private. It includes the room administrator key. Share only the signed APK.
2. Double-click the EXE on 64-bit Windows 10 or 11. Close any older server on port 9464 first. The dashboard opens in the default browser at http://127.0.0.1:9464/ and is accessible only on that computer. Opening the EXE again reopens the dashboard.
3. Check the connection indicator and the laptop power card before closing the lid. Keep the laptop plugged in, on a hard surface and well ventilated. The temporary plan also applies on battery and can drain it. Never run it closed inside a bag. Actual sleep or hibernation suspends the host.
4. The dashboard displays names, last login, recent presence, stored message counts, recent relay traffic, app memory and power status. Direct calls do not appear in relay statistics. Presence expires after 45 seconds. Disconnect ends a session on the gateway. A user with the password can log in again. Direct calls may continue until the client next checks its login.
5. The entry pause applies while the host processes admissions. Hosted fallback can accept people with the password when the laptop is unreachable. To block an exposed password permanently, change ROOM_PASSWORD at the gateway and revoke existing sessions.
6. Closing the browser leaves the server running. Use the restore button to return to the previous power plan while serving. Use the red safe shutdown button to stop the Windows process and request restoration.

### Power behavior

Windows PowerShell is started automatically from its system directory. The embedded power.ps1 makes a temporary clone of the current plan and records both GUIDs under %LOCALAPPDATA%\Payamresan\power.json. The script changes lid, idle sleep and idle hibernation settings on the clone for mains power and battery. It leaves display timeouts and critical battery protections alone. The EXE also holds a Windows system-awake request. PowerShell waits for the parent process to exit and attempts to restore the previous plan. On a crash affecting both processes, start the EXE again to recover the saved plan, then use safe shutdown.

If the power card reports failure, keep the lid open. Check Windows power policy and the current plan in Control Panel. In a managed environment policy or firmware can override these settings. No firewall rule, boot task, permanent Windows service or PowerShell policy change is installed.

### Rebuild

From room/windows, use a recent Go toolchain with no external modules. Set a random 32-byte lower-case hex value as the gateway HOST_KEY. Put the same 64 characters in local/host.key before a personalized build, or supply PAYAM_HOST_KEY at runtime for an unpersonalized build. The local key file is excluded from version control. Only files intended for the EXE belong under local/. Change the gateway constant in host.go and the HOST constant in RoomEngine.java together if the gateway moves.

```sh
go test ./...
go vet ./...
CGO_ENABLED=0 GOOS=windows GOARCH=amd64 go build -trimpath -ldflags="-s -w -H=windowsgui" -o Payamresan-Server.exe .
```

A private build contains the key and must not be published in a public repository. If lost or shared, rotate HOST_KEY and rebuild. The dashboard uses the original backend-rs/crates/server/src/dashboard.rs HTML and styles adapted to the numbered room. This Windows executable is independent of the old Rust protocol. The Android package needs a current Android System WebView. For an in-place update the app signing certificate must match the installed app.

## Reproduce the tests

Run `go test ./...` from room/windows for admission, routing, dashboard access and control tests. Run the remaining checks from room/tests with Node 24 and a local Chromium installation. Use `npm ci` followed by `CHROMIUM=/path/to/chromium npm test`. For voice alone, run `CHROMIUM=/path/to/chromium npm run voice`. The tests use two local peers, synthetic audio and camera frames, and an in-memory SQLite version of the gateway. They do not connect to the live room. The relay test applies a symmetric Chromium throughput limit, 500 ms of latency and a 7.6-second network outage. It checks that both endpoints resume in the same call. This does not measure intelligibility or prove that any particular carrier can reach the gateway.

On Linux with Python 3 and PowerShell Core in PATH, `python3 power.py` runs the embedded PowerShell against an isolated stand-in for powercfg. It tests normal restoration, an interrupted parent process, access denial, a user selecting another power plan and recovery from an earlier interrupted session. Verify the final lid behavior separately on the target laptop.
