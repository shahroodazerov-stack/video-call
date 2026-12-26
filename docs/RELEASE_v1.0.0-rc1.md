# Aether v1.0.0-rc1: release report (phase 200)

All 200 phases of [`docs/MASTER_PROMPT.md`](MASTER_PROMPT.md) are implemented, verified and recorded in
[`PHASE_LEDGER.md`](../PHASE_LEDGER.md), one row per phase with its verification command and result. Gaps that are still
open are listed at the end of this report, each with its status. None are hidden.

> **Later work.** This report describes `v1.0.0-rc1`; its sizes, test counts and benchmark figures were measured then.
> [`docs/HANDOFF.md`](HANDOFF.md) has the current state (`main` at `a8b0b3d`), which is **not ready for release**.
> §6 below is brought up to date.

## 1. Build outputs

Produced by the phase-198 regression run (`clean … assembleRelease bundleRelease`):

| Output | Path | Size |
|---|---|---|
| Release APK (R8 full mode, shrunk resources) | `app/build/outputs/apk/release/app-release.apk` | 41.6 MB |
| Play bundle | `app/build/outputs/bundle/release/app-release.aab` | 52.0 MB |
| Debug APK (CI artefact `aether-debug-apk`) | `app/build/outputs/apk/debug/` | — |

- **Signing:** local builds are signed with the debug key.
- **Store signing:** `.github/workflows/release.yml` signs them with the repository secrets. It requires the `AETHER_RELEASE_API_URL` / `AETHER_RELEASE_RP_ID` variables.
- **Endpoint guard:** `checkReleaseEndpoints` refuses any release build whose endpoint is loopback, private, `.local` or non-HTTPS.

## 2. Verification results

| Check | Command | Result |
|---|---|---|
| Full regression (phase 198) | `./gradlew clean ktlintCheck detekt lintRelease testReleaseUnitTest assembleRelease bundleRelease -Paether.releaseApiUrl=… -Paether.releaseRpId=…` | BUILD SUCCESSFUL in 13 m 47 s; 2,124 release unit tests, 0 failures |
| Core line coverage | `./gradlew koverLogCore` (gate: `koverVerifyCore`, in CI) | **86.9 %** of `:core:*` (target ≥ 85 %); only generated code is excluded |
| Backend | `cd backend && go vet ./... && go test -race -count=1 ./...` | 18/18 packages ok |
| Module boundaries | `./gradlew verifyModuleBoundaries` | OK |
| Device tests | `android.yml` → `connectedDebugAndroidTest` on an API 34 emulator | Every module, including `LaunchSmokeTest` (fresh install → onboarding) |
| Docker stack + smoke | `scripts/run_e2e_stack.sh` (`e2e-stack.yml`) | 6/6 stack checks + 10 smoke steps |
| 2G chaos suite | `scripts/run_chaos_suite.sh` (`chaos.yml`); in-process `go test ./internal/chaos` | 10/10 smoke steps through 32 kbps / 800 ms RTT / 25 % loss / blackouts |

## 3. Benchmark metrics

Every figure is linked to the test that produces it in [`LOW_BANDWIDTH_BENCHMARKS.md`](../LOW_BANDWIDTH_BENCHMARKS.md).

| Area | Target | Measured |
|---|---|---|
| Zstd dictionary savings | ≥ 55 % | 56.9 % on 400 held-out bursts; 85.2 % for a 50-message offline backlog over 2G |
| 100-char encrypted frame | < 140 B | 86.8 B/message in a burst. **186–217 B isolated: missed (G8)** |
| Media placeholder | ~25 B | ThumbHash 19 / 23 / 24 B |
| Resume granularity | 64 KB | 65,536 B chunks; 2G chaos run resumed at exactly 65,536 B |
| 2G voice | Opus 6–8 kbps, FEC, RED, DTX | SDP verified: 8 kbps on 2G, 6 kbps floor, 60 ms ptime |
| FTS search over 50k messages | < 15 ms | p50 2.6 ms / p95 9.2 ms (JVM); emulator check in `SqlCipherStressTest` |
| Idle memory | < 120 MB PSS | asserted on the benchmark build in `benchmark.yml` |
| Cold start, scroll, Doze drain | TTID < 350 ms, P95 < 8.33 ms, < 1.5 %/12 h | measured on the CI emulator; not enforced on a physical device (G16) |

## 4. Security audit

- **`scripts/security_audit.py`** (also run in `security.yml`): **0 findings**.
  - **Logs:** 838 files, no raw log calls.
  - **Manifest and network:** cleartext prohibited, backups excluded, and all 18 exported components guarded.
  - **FLAG_SECURE:** applied on 3 sensitive surfaces.
  - **Code:** no insecure TLS, crypto or WebView patterns.
  - **Secrets:** no keystores or tokens in the 1,925 tracked files.
  - **Lint:** 0 security findings.
- **`govulncheck`** reports no reachable vulnerabilities (Go 1.26.12, upgraded dependencies).
- **Release classpath:** contains no LeakCanary, ui-tooling or ui-test-manifest.
- **Cryptography:** covered by RFC known-answer tests and adversarial suites (phases 041–060). Phase 188 fuzzes SQLCipher storage and crash recovery.
- **Account deletion (Play requirement):**
  - **In the app:** a request signed by the device key.
  - **On the web:** a one-time code at `/account/delete`.
  - **Server side:** data is purged, and a tombstone is kept (gap G18, closed).

## 5. Run it locally

Android app (debug, talks to the local docker stack through the emulator host loopback):
```bash
echo sdk.dir=/path/to/android-sdk > local.properties
./gradlew :app:installDebug
```

Backend stack (PostgreSQL 16, Redis 7, MinIO, Coturn, LiveKit and the gateway), then the end-to-end smoke test:
```bash
cd backend && docker compose up -d
```
```bash
scripts/run_e2e_stack.sh
```

Release build for a real server:
```bash
./gradlew :app:bundleRelease -Paether.releaseApiUrl=https://chat.example.com -Paether.releaseRpId=chat.example.com
```

## 6. Known limitations

Details and next steps are in [`docs/HANDOFF.md` §5](HANDOFF.md#5-known-gaps--risks) and [`SECURITY.md`](../SECURITY.md).

| Gap | Summary |
|---|---|
| G8 | An isolated 100-character message is 160–190 B on the wire (target < 140 B). Bursts meet the target. Accepted deviation. |
| G14 | Certificate pins need the operator's real keys. |
| G16 / G17 | Device performance budgets and on-air Opus bitrate are untested on physical devices. |
| G20 / G23 | The speech libraries are 4 KB aligned while the app targets API 36: Google Play is expected to refuse the release. |
| G24 | Video does not reliably return after a weak connection. |
| G25 – G27 | No report entry in stories; crash reports stay on the phone; failover is manual and untested on real servers. |

Closed since rc1: G11 (sealed sender), G12 (push sender, Rust gateway), G13 (key transparency, Rust gateway), G15
(sealed call signalling), G19 (store screenshots).
