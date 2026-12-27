# S320 software run

**In progress.** The operator changed scope to software only. No physical device gate. Use two separate Android emulators and the real Rust gateway. No scored runs completed. Never count a shorter diagnostic as a scored run.

- [Baseline](BASELINE.md) on f44409cc0233ac4a90f25edcc29d91a4929e07ea. The GitHub push event filter subsequently found successful Aether CI 52103951204. Pinned paired control workflow run 52143858368 builds that exact base.
- Frozen contract SHA-256 834095651d62ae2ceffaedcbc403836bd2ecc6a22a4b4ac5fd403be6bb00ed97. Source brief SHA-256 2214515bdab8a2af9b24e7d17492df55911601bec7e9d37ad25e017487559044. Private path and run index stay outside Git.
- GitHub plugin branch feature/aether-320bps. No local Git checkout. Read branch tip, this file and Actions runs with event push before resuming.
- [Run index](runs.json) records the failed attempts and superseded builds. The baseline control passed. Android kernel calibration used two UDP loopback sockets. That test alone cannot establish end-to-end isolation.

| Phase | Changes in branch | Open evidence |
|---|---|---|
| 1 | Control matrix, IP FIFO, per-direction loss, wall timer and emulator queue adapter | End-to-end attribution and control at S320 |
| 2 | Relay acknowledgements, stale estimates, constrained TLS-first selection and optional session text priority | Directional budgets, cold handshakes, path changes and retry measurements |
| 3 | One outbox claim on scarce links, bounded scheduler and pending receipt accounting | Unseen texts and receipt latency under loss, restart and competition |
| 4 | Attachment sheet offers six bilingual check-ins as timestamped editable text | Urgent priority under competition, localization review, expiry and measured delivery |
| 5 | Bounded JNI, optional debug native build, voice review and protected document playback | Android playback tests, resumable ranges, license packaging and quality |
| 6 | Voice recording review can use installed Vosk models to create editable text | Android offline recognition and correction after synthetic host tests |
| 7 | Explicit Nearby code confirmation, peer checks and durable outbox retry | Revocation, offline handoff, reconciliation and backlog suite |
| 8 | Workload generator, independent observation and negative audit tests | Rendered and reopened message evidence, full trace audit and all eight runs plus companion checks |

[The first matched UI delivery](RESULTS.md) took 97.295 seconds. The reverse probe failed. The warm pilot on 45742279daff319421027580e0cf77e6ae2719a8 measures setup in the same process so the real in-memory sender certificates are present. Run 52158287333 displayed one item in 28.660 seconds and missed the reverse deadline. Run 52161836697 on 4d491f76edf00c7d80ef65292eb6e05c1f71e7c1 adds relay state events and adjusts idle probing on constrained routes.

The heartbeat pilot displayed the first item in 28.339 seconds and failed the reverse deadline. The next probe on b8743530ec3f19f8e6cbeaed7503d225f44ff8c6 records fixed close categories. Inspect Actions 52164726711 and 52164726867.

The sender diagnostic identified a heartbeat close. [The revised pilot](RESULTS.md) displayed both English and Persian but lacked the return confirmation. Test the bounded progress extension on 0a3e8bbee3b611e1b94eee7ec61c63ce652d8f61 in 52171997692.

The progress window kept the session open longer, but the second receipt was still missing. The next diagnostic records outbox depths and suppresses transient presence on measured constrained links. See Actions 52175657889 and 52175657864 for bc16eea933d3d9e0b48c1d6775d94e12f0fa88e9.

## Resume

Run `bash scripts/verify_320.sh quick`, then inspect the latest run IDs in runs.json with GitHub Actions. Fix the first failing stage and retain the failure summary. The paired workflow uses disposable CI emulators only. Keep diagnostic and qualification artifacts separate. Roll back by switching to the recorded main in a separate checkout. No deployment, merge, server configuration, schema or wire tag changes.
