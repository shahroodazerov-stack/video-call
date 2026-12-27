# S320 software run

**In progress.** The operator changed scope to software only. No physical device gate. Use two separate Android emulators and the real Rust gateway. No scored runs completed. Never count a shorter diagnostic as a scored run.

- [Baseline](BASELINE.md) on f44409cc0233ac4a90f25edcc29d91a4929e07ea. The GitHub push event filter subsequently found successful Aether CI 52103951204. Pinned paired control workflow run 52143858368 builds that exact base.
- Frozen contract SHA-256 834095651d62ae2ceffaedcbc403836bd2ecc6a22a4b4ac5fd403be6bb00ed97. Source brief SHA-256 2214515bdab8a2af9b24e7d17492df55911601bec7e9d37ad25e017487559044. Private path and run index stay outside Git.
- GitHub plugin branch feature/aether-320bps. No local Git checkout. Read branch tip, this file and Actions runs with event push before resuming.
- Diagnostic revision 2760cfed54534873f6bfdb5d5906a3e18513dec8, paired run 52145197600. Next software build 8ba2a0ba35f1e1f3ef986a43ee3ef1da2c194205, run 52145494940. Earlier intermediate builds may be superseded by concurrency cancellation. No cancelled job counts.

| Phase | Changes in branch | Open evidence |
|---|---|---|
| 1 | Control matrix, IP FIFO, per-direction loss, wall timer and emulator queue adapter | Isolated calibration, end-to-end attribution and control at S320 |
| 2 | Relay acknowledgements, stale estimates, constrained TLS-first selection | Directional budgets, cold handshakes, path changes and retry measurements |
| 3 | Outbox claim limited to one row on scarce links | Unseen texts and receipt latency under loss, restart and competition |
| 4 | Attachment sheet offers six bilingual check-ins as timestamped editable text | Urgent priority, localization review, expiry and measured delivery |
| 5 | Bounded JNI and optional debug native build | Android playback, media integration, resumable ranges, license packaging and quality |
| 6 | Voice recording review can use installed Vosk models to create editable text | Verified Persian pack absent, device offline recognition and correction |
| 7 | Explicit Nearby code confirmation, peer checks and durable outbox retry | Revocation, offline handoff, reconciliation and backlog suite |
| 8 | Workload generator, independent observation and negative audit tests | Rendering, reopening, full trace audit and all eight runs plus companion checks |

## Resume

Run `bash scripts/verify_320.sh quick`, then inspect the three run IDs above with GitHub Actions. Fix the first failing stage and retain the failure summary. The paired workflow uses disposable CI emulators only. Keep diagnostic and qualification artifacts separate. Roll back by switching to the recorded main in a separate checkout. No deployment, merge, server configuration, schema or wire tag changes.
