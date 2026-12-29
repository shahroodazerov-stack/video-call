# aether-server

A single-binary, wire-compatible Rust replacement for the Go gateway in `../backend`, built to carry a whole Aether
deployment on one HP EliteDesk 705 G4 SFF (Ryzen 5 PRO 2400G, 4 cores / 8 threads, 16 GB). Storage (redb), the
message bus, blob storage, push wake-ups, the link-preview proxy and the STUN/TURN relay are all in-process: no PostgreSQL, Redis, MinIO or
coturn to run beside it. Engineering rules are in [`CONVENTIONS.md`](CONVENTIONS.md); the wire contract it honours is
[`docs/contract/`](docs/contract).

## Build

```bash
scripts/build-elitedesk.sh
```

That is `cargo build --release` with `-C target-cpu=znver1` (AVX2, BMI2, ADX, AES-NI, SHA-NI on Zen 1). The binary is
about 10.5 MB and links dynamically only to glibc (libc, libm, libgcc_s). Use a plain `cargo build --release` for other CPUs.

Before committing: `cargo fmt --all && cargo clippy --workspace --all-targets -- -D warnings && cargo test --workspace`.

The release profile aborts on panic, so a parser that panics on hostile bytes would take the whole gateway down. Every
hand-written parser that sees client or network input (relay frame codec, WebSocket reader, raw protobuf rewriter,
STUN/TURN, CBOR and WebAuthn, HTTP dates, `Range` and `Upload-Checksum`, OPRF points, router paths, phone numbers,
base64, ULIDs, tokens, and the preview's HTML, URL, UTF-8 and image decoders) has a fuzz-style test that feeds it
thousands of random inputs and mutations of valid ones, with fixed seeds so failures reproduce (`aether_core::fuzz`).

## Install (systemd)

```bash
install -m 0755 target/release/aether-server /usr/local/bin/
install -m 0644 deploy/aether-server.service /etc/systemd/system/
install -m 0644 deploy/sysctl.d/90-aether.conf /etc/sysctl.d/ && sysctl --system
groupadd --system aether-tls
install -m 0755 deploy/certbot-deploy-hook.sh /etc/letsencrypt/renewal-hooks/deploy/aether
certbot certonly --standalone --key-type ecdsa --reuse-key -d chat.example.com
RENEWED_LINEAGE=/etc/letsencrypt/live/chat.example.com /etc/letsencrypt/renewal-hooks/deploy/aether
install -d -m 0700 /etc/aether && install -m 0600 deploy/aether.env.example /etc/aether/aether.env   # then edit it
systemctl daemon-reload && systemctl enable --now aether-server
```

The unit runs as a dynamic user in a read-only sandbox, pins the runtime to two physical cores, caps memory at
4 GiB and keeps state in `/var/lib/aether`.

### Certificates

The unit's dynamic user cannot read `/etc/letsencrypt`, so `deploy/certbot-deploy-hook.sh` copies each renewed
certificate to `/var/lib/aether-tls`, readable by the `aether-tls` group. The gateway reads the files again every
minute and new handshakes use the new certificate; nothing restarts and calls stay up. A pair that does not load is
logged (`tls: cannot reload the certificate`) and the old one stays in use, so watch the expiry alert. `--reuse-key`
keeps the public key, which apps that pin it depend on.

### Checking that it is up

`GET /healthz` answers while the process serves requests; `GET /readyz` also fails when the database writer is backed
up. Probe `/readyz` from **another machine** (an uptime service or Prometheus' blackbox exporter): the alerts below
read the metrics listener, which keeps answering if the public port is firewalled or the address is wrong.

### Ports

| Port | Protocol | Purpose |
|---|---|---|
| `AETHER_HTTP_ADDR` (default 8443) | TCP | HTTPS: REST, WebSocket relay, HTTP/2 relay stream |
| same port | UDP | HTTP/3 (QUIC); off with `AETHER_HTTP3=false` |
| `AETHER_TURN_LISTEN` (e.g. 3478) | UDP + TCP | STUN/TURN |
| `AETHER_TURN_TLS_LISTEN` (e.g. 5349) | TCP | TURN over TLS |
| `AETHER_TURN_RELAY_PORTS` (default 49160–49200) | UDP | TURN relay allocations |

### Configuration

Every `AETHER_*` variable the Go gateway reads is accepted with the same meaning (`AETHER_DATABASE_URL`,
`AETHER_REDIS_*` and `AETHER_S3_*` are ignored with a warning: storage is embedded). The ones that matter in
production:

| Variable | Notes |
|---|---|
| `AETHER_PUBLIC_URL` | External base URL used in media and upload links. |
| `AETHER_WEBAUTHN_RP_ID`, `AETHER_WEBAUTHN_ORIGINS` | Passkey relying party (origins default to `https://<rp id>`). |
| `AETHER_TLS_CERT`, `AETHER_TLS_KEY` | PEM files. Without them a self-signed development certificate is generated. Use an ECDSA P-256 certificate (`certbot --key-type ecdsa`): an RSA-2048 signature costs about 13× the CPU (3.6 k vs 48 k signatures/s per core), which limits full handshakes after a restart; the server logs a warning for an RSA key. |
| `AETHER_PHONE_PEPPER`, `AETHER_JWT_SEED`, `AETHER_URL_SIGNING_KEY` | Standard base64, ≥ 32 bytes (the seed exactly 32). Left unset, they are generated once and stored in `<data dir>/secrets/` (0600); see *Backups*. |
| `AETHER_SEALED_SENDER_ROOT`, `AETHER_SEALED_SENDER_KEY` | Ed25519 seeds (standard base64, exactly 32 bytes) for sealed-sender certificates: the trust root clients pin on first use, and the server key it certifies. Generated and stored like the secrets above when unset. Never change the root once clients exist. |
| `AETHER_SEALED_SENDER_KEY_ID` | Id of the server key (default 1); bump it with a new `AETHER_SEALED_SENDER_KEY` to rotate. |
| `AETHER_KT_LOG_KEY` | Ed25519 seed (standard base64, 32 bytes) that signs key-transparency log heads. Generated and stored like the secrets above when unset. Clients pin its public key on first use, so never change it once clients exist. |
| `AETHER_OTP_WEBHOOK_URL`, `AETHER_OTP_WEBHOOK_SECRET` | SMS gateway for one-time codes. Never set `AETHER_DEV_OTP` in production. The URL must be `https`, or `http` to a loopback address for a sender on the same box. |
| `AETHER_REPORT_WEBHOOK_URL`, `AETHER_REPORT_WEBHOOK_SECRET` | The moderation service that receives user reports, and the secret (standard base64, ≥ 32 bytes) both sides sign with; the same secret lets that service suspend and reinstate accounts ([contract 09](docs/contract/09-reports-call-links-moderation.md)). Without the URL, reports stay queued in the database and a warning is logged at start. |
| `AETHER_FCM_CREDENTIALS` | Service-account JSON for FCM wake-ups (UnifiedPush works without it). |
| `AETHER_TURN_LISTEN`, `AETHER_TURN_SECRET`, `AETHER_TURN_EXTERNAL_IP`, `AETHER_TURN_URIS` | Built-in TURN. `AETHER_TURN_URIS` may name several hosts (see [Scaling out](#scaling-out)); each user is handed the URIs of two of them. |
| `AETHER_ROLE` | `gateway` (default) or `turn`: a TURN-only node for extra call-media capacity (see [Scaling out](#scaling-out)); or `standby`: a live copy of another gateway, ready to take over; or `witness`: the tie-breaker for automatic takeover ([docs/REPLICATION.md](docs/REPLICATION.md)). |
| `AETHER_WITNESS` | The witness box of a pair that takes over by itself (on both gateways). |
| `AETHER_REPLICATION_PEER`, `AETHER_REPLICATION_SECRET`, `AETHER_REPLICATION_CA` | The other box of an active/standby pair, the secret both share (standard base64, ≥ 32 bytes; it opens the whole database) and, optionally, the certificate to trust. Set on both boxes. |
| `AETHER_LIVEKIT_URL`, `AETHER_LIVEKIT_API_KEY`, `AETHER_LIVEKIT_API_SECRET` | Group calls and call links through a LiveKit SFU. |
| `AETHER_ANDROID_PACKAGES`, `AETHER_ANDROID_CERT_SHA256` | Digital Asset Links for passkeys. |

Gateway-only knobs:

| Variable | Default | Notes |
|---|---|---|
| `AETHER_DATA_DIR` | `./data` | Database (`aether.redb`), blobs, generated secrets. |
| `AETHER_PROFILE` | `standard` | Set `micro` for ultra-lean 64–256 MiB edge/VPS boxes: selects a single-thread `current_thread` Tokio runtime (`AETHER_WORKERS=1`, `AETHER_BLOCKING_THREADS=2`), `2 MiB` `redb` cache, `AETHER_HTTP3=false`, `8 KiB` per-connection TLS buffer caps, `16 KiB` socket buffers, `256 KiB` global stealth replay pool, and `15 s` adaptive `malloc_trim`. `AETHER_ROLE=bridge` also defaults to single-thread `current_thread` mode. |
| `AETHER_WORKERS` | 2 (1 in `micro` / `bridge`) | Async worker threads. Raise together with the unit's `CPUAffinity`. |
| `AETHER_BLOCKING_THREADS` | 4 (2 in `micro`) | File-I/O pool ceiling; idle threads exit after 10 s. |
| `AETHER_DB_CACHE_MB` | 32 (2 in `micro`) | Storage page cache. |
| `AETHER_TLS_BUFFER_LIMIT_KB` | 0 / rustls default (8 in `micro`) | Per-connection `rustls` send/recv buffer cap in KiB (`0` leaves rustls's default untouched). |
| `AETHER_SOCKET_BUF_KB` | 0 / OS default (16 in `micro`) | Per-socket `SO_SNDBUF`/`SO_RCVBUF` cap in KiB when non-zero. |
| `AETHER_STEALTH_REPLAY_POOL_KB` | 16384 (256 in `micro`) | Global ceiling in KiB across all hibernated stealth `ResumableStore` sessions. |
| `AETHER_DB_DURABILITY` | `immediate` | `eventual` batches fsyncs: ~15 % less CPU per message, but a power cut can lose the last second of acknowledged writes. |
| `AETHER_MAX_CONNECTIONS` | 100000 | Per listener (TCP and QUIC). |
| `AETHER_H3_MAX_CONNECTIONS` | 40000 (at most `AETHER_MAX_CONNECTIONS`) | QUIC connections. An idle QUIC session costs about 4× a WebSocket one (46 vs 11 KiB, see *Measured cost*); past the cap new QUIC handshakes are refused and phones fall back to the WebSocket at once (and stay on it on that network for 5 min). 40 000 QUIC plus 100 000 WebSocket sessions is about 2.9 GiB, inside the unit's `MemoryHigh=3G`. |
| `AETHER_MAX_CONNECTIONS_PER_NETWORK` | 4096 | Connections one network (an IPv4 address or an IPv6 /64) may hold over TCP and QUIC together, so one host cannot take every slot; room for a large carrier NAT. TCP is checked at accept, QUIC once the handshake has proven the source address (a spoofed Initial cannot spend a victim's share). Excess TCP connections are closed at once, QUIC ones with `H3_EXCESSIVE_LOAD`; counted in `aether_connections_refused_network_total`. Loopback is exempt; 0 disables. |
| `AETHER_HTTP3` | `true` | Serve HTTP/3 on UDP and advertise it with `Alt-Svc`. |
| `AETHER_BACKUP_DIR` | (off) | Online backups (see *Backups*). |
| `AETHER_BACKUP_KEY` | (off) | 32 bytes of base64 (`openssl rand -base64 32`): encrypts the database and secrets in each backup. |
| `AETHER_BACKUP_INTERVAL` | `24h` | Time between backups (Go duration, at least `1m`). |
| `AETHER_BACKUP_KEEP` | 7 | Snapshots kept. |
| `AETHER_RELAY_SEND_BURST`, `AETHER_RELAY_SEND_RATE` | 2048, 64/s | Per-device relay send budget (token bucket). A send costs one plus one per fan-out recipient; peer receipts, presence, prekey requests and call signals cost one (server-delivery acks are free). Over budget the frame gets `RATE_LIMITED` with `retry_after_ms` (presence is dropped instead), and reconnecting does not refill it. |
| `AETHER_RESTART_RECONNECT_SPREAD_SECS` | 30 (0–600) | On shutdown every live session gets `SERVER_RESTARTING` with this window as `retry_after_ms` and a WebSocket close 1012; phones wait a random delay within it before reconnecting, so a restart does not bring every handshake back in the same second. |
| `AETHER_MAILBOX_MAX_ENVELOPES`, `AETHER_MAILBOX_MAX_MIB` | 50 000, 64 MiB | Per-device offline mailbox quota. Copies past it are not stored; if every recipient device is full the send gets `MAILBOX_FULL` with a 60 s `retry_after_ms`, so the sender's outbox keeps the message and retries it (other traffic is not slowed). Together with the send budget this bounds what one account can write to disk. Refusals: `aether_store_mailbox_full_total`. |
| `AETHER_DB_MIN_FREE_MIB` | 256 | Free space kept on the data directory's file system. Below it, registrations, sends, uploads and backups are refused (HTTP 503 `storage_full` with `Retry-After: 60`, relay `MAILBOX_FULL`) while reads, deliveries, acknowledgements and deletions keep working; writes resume within a second of space being freed. 0 disables the check. |
| `AETHER_DB_COMPACT_MIN_FREE_MIB` | 64 | redb reuses freed pages but never shrinks its file, so a drained burst of offline messages would leave the file at its high-water mark. At startup, if at least this many MiB of the file are free pages and they are a quarter of it, the store is compacted before the listeners open (pages moved to the front, the tail truncated; logged as `store: compacted` with the bytes reclaimed and the time taken). A failed compaction is logged and the server starts with the file as it was. 0 never compacts. |
| `AETHER_SMS_PER_NETWORK_HOURLY`, `AETHER_SMS_HOURLY` | 10, 1000 | SMS spend limits for verification codes sent through `AETHER_OTP_WEBHOOK_URL`: per client network (IPv4 address or IPv6 /64) and for the whole gateway, per hour (token buckets). Over a limit `phone/start` answers 429 `rate_limited` with `Retry-After`; nothing is sent. Loopback peers (a reverse proxy on the same host) count only against the gateway limit. The per-number 30 s limit still applies. |
| `AETHER_PREKEY_FETCH_PER_TARGET_HOURLY`, `AETHER_PREKEY_FETCH_HOURLY` | 20, 600 | Pre-key bundle fetches (`GET /v1/keys/{user}/{device}`) an account may make per hour of one other user, and of anyone (token buckets). Every fetch consumes a one-time pre-key, so without the cap one account could drain a user's supply and push every new session onto the signed pre-key. Over a limit the fetch answers 429 `rate_limited` with `Retry-After`, consumes nothing, and the app waits that long before asking again. Fetching one's own devices is free. |
| `AETHER_MEDIA_QUOTA_MIB`, `AETHER_BACKUP_QUOTA_MIB` | 4096, 2048 | Per-account storage quotas: declared bytes of unexpired media uploads (uploads expire after 30 days, and an hourly pass deletes the expired ones and their chunk files, logged as `media: removed expired uploads`) and bytes of backup objects (a replaced object's old size does not count; `DELETE /v1/backup/objects/{name}` frees space, and the app deletes the chunks and manifests of all but its two newest backup generations after each backup). Past either, the upload or `PUT` gets 413 `quota_exceeded` before anything is kept. 0 disables either. With the mailbox quota and `AETHER_DB_MIN_FREE_MIB`, no single account can fill the disk. History-transfer chunks are also capped at 1 GiB per account (they expire after 24 h); past it the chunk `PUT` gets 413 `quota_exceeded`. |
| `AETHER_METRICS_ADDR` | (off) | Plain-HTTP `GET /metrics` (Prometheus text), e.g. `127.0.0.1:9464`. No authentication: keep it on loopback or a VPN. |
| `AETHER_LAPTOP_STANDBY` | `auto` | `auto` \| `on` \| `off`. Holds an OS sleep/standby wake lock (Win32 `PowerCreateRequest` / `PowerSetRequest` on Windows; `systemd-inhibit` on Linux) and monitors battery/thermals across every role. In `auto` mode it activates only when a system battery is detected (inert on desktops and VPS nodes). |
| `AETHER_MIN_BATTERY_PCT` | `20` (0–95) | When discharging on battery at or below this charge percentage, releases the wake lock immediately, sends `SERVER_RESTARTING` to clients, flushes `redb`, and exits cleanly (`0`) before hibernation/power loss. `0` disables automatic battery shutdown. |
| `AETHER_POWER_POLL_SECS` | `15` (5–300) | Battery, thermal, and forced-suspend clock-jump polling interval in seconds. |
| `AETHER_LOG` | `info` | A level, or per-crate filters such as `warn,aether_relay=debug`. |

## Running on a laptop (Windows 10/11 & Linux closed-lid standby)

`aether-server` builds and runs natively on **Windows 10/11** (`aether-server.exe`) as well as Linux, and includes a built-in laptop standby supervisor (`crates/server/src/power.rs`) with zero extra dependencies:

- **Windows 10/11 host kit ([`deploy/windows/README.md`](deploy/windows/README.md)):** Windows enforces its lid-close power policy before app wake requests, so run [`deploy/windows/setup-laptop-server.ps1`](deploy/windows/setup-laptop-server.ps1) once from an Administrator PowerShell. It saves your current power plan, activates a dedicated `"Aether Laptop Server"` scheme (Lid Close = Do Nothing, Sleep/Hibernate = Never, Modern Standby network connectivity = Enabled, Wi-Fi Max Performance, NIC power-off disabled, Max CPU 80% AC / 60% DC for safe closed-lid thermals), and optionally installs a hidden boot Scheduled Task (`-InstallTask`) and firewall rules (`-OpenFirewall`). Undo everything in one command with [`deploy/windows/restore-laptop-power.ps1`](deploy/windows/restore-laptop-power.ps1).
- **Runtime protection (all roles):** While running on a laptop, `aether-server` acquires a process-scoped Win32 wake request (`"Aether server active"` in `powercfg /requests`) or Linux `systemd-inhibit` lock, gracefully drains and flushes `redb` when battery on DC reaches `AETHER_MIN_BATTERY_PCT` (or on critical Linux thermal trips), and recovers from forced OS suspend jumps by re-asserting the wake lock and trimming freed heap.

## Scaling out

One box carries the messaging core (see [Measured cost](#measured-cost) for its session and message capacity). What
outgrows a box first is call media: a relayed one-to-one video call moves about 2 × 1.5 Mbit/s through TURN, so a
1 Gbit/s uplink tops out near 300 relayed calls while the same box can hold hundreds of thousands of idle messaging
sessions. TURN is therefore the part that scales horizontally:

- On each extra box run the same binary with `AETHER_ROLE=turn`, `AETHER_TURN_LISTEN`, `AETHER_TURN_EXTERNAL_IP`,
  `AETHER_TURN_RELAY_PORTS` (and optionally `AETHER_TURN_TLS_LISTEN` with a certificate) and the gateway's
  `AETHER_TURN_SECRET`. It opens no database, writes nothing to disk and serves no HTTP; `AETHER_METRICS_ADDR` still
  exposes its `aether_turn_*` counters and process figures. Credentials are TURN REST (HMAC of an expiry and the
  user id), so any node with the secret verifies them without talking to the gateway. `deploy/aether-turn.service`
  is the unit for such a box (read-only sandbox, 1 GiB memory cap, no state directory, every core available).
- List every node's URIs in the gateway's `AETHER_TURN_URIS`. A WebRTC client allocates on every TURN server it is
  given, so instead of the whole list each user gets the URIs of two hosts chosen by rendezvous hashing on the user
  id (`aether_turn::pick`): a primary and a fallback, the same on every request, and adding a node moves only the
  users who now rank it in their top two (2/5 of them when a fifth node joins). Load spreads evenly across nodes
  (`each_user_gets_two_hosts_and_load_spreads_evenly`). With one or two hosts every user gets the whole list.
- Group calls already leave the box: `AETHER_LIVEKIT_URL` points at an SFU that scales on its own.

## Backups

Everything lives in `AETHER_DATA_DIR`: `aether.redb`, `blobs/` and `secrets/` belong together (without the phone
pepper every account's phone lookup and contact discovery entry is unreadable; without the JWT seed every device must
sign in again).

Set `AETHER_BACKUP_DIR` and the gateway backs itself up while it keeps serving. Every `AETHER_BACKUP_INTERVAL`
(default `24h`, first run five minutes after start-up) it writes `snapshots/<UTC stamp>/aether.redb`, a consistent copy
of the database taken from one read snapshot (writers are never blocked; the copy is also compacted), and
`snapshots/<UTC stamp>/secrets/`. It mirrors `blobs/` incrementally into `blobs/`, copying only new or replaced
objects, and moves objects the live store has deleted into `trash/<UTC stamp>/` until no kept snapshot can reference
them. It keeps the newest `AETHER_BACKUP_KEEP` snapshots (default 7). A half-written snapshot is never listed and is
removed by the next run. Put the directory on a second disk: the unit already provides `/var/lib/aether-backup`, so
mount the disk at `/var/lib/private/aether-backup` and set `AETHER_BACKUP_DIR=/var/lib/aether-backup`.

Set `AETHER_BACKUP_KEY` when the backups leave the machine. The database and secrets are then sealed
(XChaCha20-Poly1305) before they reach the backup disk; blobs are already encrypted by the phones. **Keep a copy of the
key away from the server: without it such a backup cannot be restored.**

To restore, stop the service, move whatever is left of the old data directory away, and run

```bash
AETHER_DATA_DIR=/var/lib/private/aether AETHER_BACKUP_DIR=/var/lib/private/aether-backup aether-server restore
```

as root, with the service's other `AETHER_*` settings loaded, then start the service. It takes the newest snapshot, or
the one named (`aether-server restore 20261227T175501Z`), brings back its secrets and every blob it needs (including
ones only the trash still holds), and then checks that every media chunk the database names is there. It exits 1 and
says how many are missing otherwise. It never writes over an existing database. Secrets set through the environment are
not in the backup: keep `/etc/aether/aether.env` somewhere safe as well.

**Practise it.** The same command pointed at a scratch `AETHER_DATA_DIR` is the drill: it touches neither the service
nor the backup. Run it monthly and after changing the backup disk. What a restore loses is everything since the
snapshot, so lower `AETHER_BACKUP_INTERVAL` if a day is too much. On every push
`a_lost_gateway_comes_back_from_its_backup` loses a gateway and checks that the restored one serves the same tokens,
media, download links, queued messages, call links and suspensions.

## Standby

A backup loses what came after it; a standby normally loses less than a second. A second box with `AETHER_ROLE=standby`
follows every commit and blob of the first, and `aether-server promote` makes it the active gateway (or, with a
third witness box, it takes over by itself). The box it replaced
steps down by itself when it returns. Set-up, limits and the takeover steps: [docs/REPLICATION.md](docs/REPLICATION.md).

## Metrics

With `AETHER_METRICS_ADDR` set, `GET /metrics` serves, from counters the services already keep (a scrape is a few
atomic loads and two `/proc` reads):

- the process: RSS, peak RSS, CPU seconds and threads;
- the expiry time of the served TLS certificate;
- connections per transport (open, accepted, refused at the limit, failed TLS handshakes), running relay sessions and
  frames refused by the send budget;
- storage: commits, operations, writer queue depth, file size, envelopes refused by the mailbox quota, low-space and
  I/O-failure flags;
- push wake-ups by outcome and queue depth;
- TURN allocations, relayed bytes and packets, drops, authentication failures;
- backups: time and duration of the last success, failures;
- replication: standbys attached (active box), connected and seconds since the last frame (standby);
- laptop standby power guard: `aether_power_wake_lock_active`, `aether_power_on_ac`, `aether_power_battery_percent`,
  `aether_power_suspend_recoveries_total`, and `aether_power_battery_shutdowns_total`.

`deploy/prometheus-alerts.yml` holds ready rules; the units also set `WatchdogSec`, so a hung gateway restarts by
itself.

Worth alerting on:
- `aether_tls_certificate_expiry_timestamp_seconds` less than two weeks away (renewal is broken);
- `aether_store_queue_depth` staying above a few thousand (disk too slow; `/readyz` fails at 50 000);
- `time() - aether_backup_last_success_timestamp_seconds` above twice the interval;
- `process_resident_memory_bytes` nearing the unit's `MemoryHigh`;
- `aether_store_space_low` = 1 (free the disk or grow it: new accounts, sends and uploads are being refused).

If the disk fills anyway (reserve set to 0, or another process filling it), redb refuses every write after the first
failed one until the file is reopened. The gateway notices within a second, shuts down cleanly and exits 1;
`Restart=on-failure` brings it back, and the restart repairs the file once there is room. Measured on a 3 MiB tmpfs:
exit 1 on exhaustion, then a clean reopen (repair, then `mailbox_seq` resumed) and normal traffic after growing it.

## Measured cost

`backend/cmd/loadgen` registers N accounts, holds one idle relay session per account, then has 100 of them each send
200 messages of 256 random bytes to another account while every receiver acknowledges. Reproduce with:

```bash
cd ../backend && go run ./cmd/loadgen -url https://127.0.0.1:8443 -otp 123456 -insecure-loopback-tls \
  -accounts 2000 -transport ws -pid "$(pgrep aether-server)"
```

On a 4-vCPU Xeon (2.3 GHz) container, release build without `target-cpu`, 2 workers, `immediate` durability:

| | WebSocket over TLS/TCP | HTTP/3 stream over QUIC | Go gateway (WebSocket) |
|---|---|---|---|
| Process RSS at start | 10 MiB | 10 MiB | — |
| Memory per idle relay session | 11.0 KiB | 46.0 KiB | 217 KiB |
| 2000 sessions, peak RSS | 45 MiB | 117 MiB | 776 MiB |
| CPU per relayed message (stored, delivered, acknowledged) | 47–61 µs | 61–90 µs | 248 µs |
| End-to-end throughput, 100 senders | 18–21 k msg/s | 12–17 k msg/s | — |

What that means for the EliteDesk (16 GB, the unit's 4 GiB memory ceiling, two pinned cores): about 380 000 idle
WebSocket phones or 90 000 idle QUIC phones fit in memory, and two Zen 1 cores should relay roughly 10 000–15 000
messages a second (extrapolated from the container; re-run loadgen on the box to confirm).

Larger runs on the same container (4 shared cores, load generator included; 200 senders, 100,000 messages, none lost):

| | WebSocket | HTTP/3 |
|---|---|---|
| Idle sessions held | 10,000 at 11.5 KiB | 10,000 at 47.4 KiB |
| Throughput | 18.7 k msg/s | 12.5 k msg/s |
| Send to deliver, p50 / p99 | 91 / 131 ms | 131 / 283 ms |
| CPU per message | 64 µs | 100 µs |

A standby attached to the gateway costs little: with 1,000 sessions and 50 senders, 13.9 k msg/s against 14.4 k alone,
p99 44 ms against 41 ms (standby and load generator on the same container).

Five runs back to back against one process (500,000 messages, 5,000 accounts): throughput stayed at 17.7–19.4 k msg/s,
resident memory peaked at 39 MiB and the database stopped growing at 8 MiB.

Where the QUIC session's extra 35 KiB goes: not the flow-control windows or stream limits. Halving the stream and
connection windows, cutting the stream limit to 4, and swapping CUBIC for NewReno each moved the per-session figure
by under 1 KiB at 2000 sessions; turning MTU discovery off saved 1.7 KiB, which is not worth 17 % more packets on
attachment uploads. The cost is the connection's fixed state. A valgrind massif profile of 400 idle QUIC sessions
(rework R041) splits it per session into: quinn's endpoint-to-connection event channel 6.7 KiB (one tokio block of 32
events, internal to quinn), quinn's connection state 6.8 KiB, the HTTP/3 connection and request tasks 5.9 KiB,
rustls's handshake buffer that quinn keeps for key updates 2.4 KiB, the transmit buffer 2.4 KiB, packet keys 2.3 KiB,
the TLS session 1.4 KiB and sent-packet tracking 1.2 KiB. The relay session task itself is 0.8 KiB since its handlers
are boxed (2.7 KiB inlined), and its live-delivery channel block 0.3 KiB since deliveries travel as `Arc`s (1.5 KiB
as values). CPU figures vary by about 20 % between runs on the shared container; ranges show the spread. Of an idle
WebSocket session's 11 KiB, 4 KiB is rustls's TLS read buffer, which its buffered API keeps while a connection waits
for data, and 1.8 KiB the AES-GCM key state of both directions. The Android client tries QUIC first and falls back to WebSocket when QUIC is slow, blocked or refused, so
`AETHER_H3_MAX_CONNECTIONS` bounds the expensive sessions and the rest of the fleet lands on the cheap ones. Messages larger than a few hundred bytes are dominated by disk bandwidth, not CPU: ciphertext is detected
as incompressible and skips zstd.
