# S320 software run

**In progress.** The operator changed scope to software only. No physical device gate. Use two separate Android emulators and the real Rust gateway. Zero qualifying runs. Both frozen software matrices failed. Never count a shorter diagnostic as a scored run.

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
| 5 | Bounded JNI, optional debug native build, voice review and protected document playback | Paired delivery and playback, impaired checkpoint recovery, license packaging and quality |
| 6 | Voice recording review can use installed Vosk models to create editable text | [Corrected drafts delivered](offline-android.md#reviewed-delivery). Recording UI coverage, model installation and human quality remain open |
| 7 | Explicit Nearby code confirmation, peer checks and durable outbox retry | Software handoff and revocation tested. Full offline reconciliation and impaired backlog remain open |
| 8 | Workload generator, independent observation and negative audit tests | Rendered and reopened message evidence, full trace audit and all eight runs plus companion checks |

## Current experiment

[Matrix 52183261911](https://github.com/shahroodazerov-stack/video-call/actions/runs/52183261911) used the same debug APK, test APK, queue adapter and release-mode Rust binary across two API 34 AOSP emulators. All eight warm assignments failed. See [the recorded attempts](matrix-70f0c10.json) and [results](RESULTS.md). Preserve the failures when evaluating later revisions.

- [Receipt diagnostics](https://github.com/shahroodazerov-stack/video-call/actions/runs/52187197179) retain the sender's observed receipt markers on abort without awarding credit.
- [Bilingual check-in pilot](https://github.com/shahroodazerov-stack/video-call/actions/runs/52187481616) targets the attachment menu, review and send controls. The two-item pilot is excluded from the regular workload.
- [TCP comparison](https://github.com/shahroodazerov-stack/video-call/actions/runs/52187606049) requests Linux thin-stream linear timeouts on constrained relay sockets. Check retransmission costs before retaining this option.
- [Independent relay observation](https://github.com/shahroodazerov-stack/video-call/actions/runs/52187846715) enables the optional software-observer Cargo feature on an isolated Linux runner. The Rust gateway sends only a mailbox envelope identifier to a private local Unix datagram socket after direct mailbox storage. The observer timestamps and hashes that identifier. A gateway observation cannot stand in for a recipient confirmation.
- [Google APIs comparison](https://github.com/shahroodazerov-stack/video-call/actions/runs/52188297507) records the negotiated protocol, including fallback from Cronet. A connector name alone is insufficient to establish HTTP/3.

## Later runs

Two warm pilots passed on seed 32001, including a two-message pilot with independent gateway correlation. See [results](RESULTS.md) for the failed check-in confirmation and invalid HTTP/2 attempt.

The gateway regression job [52190042536](https://github.com/shahroodazerov-stack/video-call/actions/runs/52190042536) passed the bounded TLS tests. The first request still has its original deadline. Only a complete, delayed ClientHello can use an additional final-flight window. At most eight sockets per listener can use it, and each still holds its normal connection and network admission permits.

The [second full matrix](https://github.com/shahroodazerov-stack/video-call/actions/runs/52190434479) is pinned to e3274f2b5fa1592e9f8ac8e322d6ac8a021c9b7e. The [isolated backlog diagnostic](https://github.com/shahroodazerov-stack/video-call/actions/runs/52189765139) uses a different revision. Later tus offset validation, due receipt lookup and measured reply budgets require a new candidate before qualification.

The second matrix failed all eight warm assignments. The [ledger](matrix-e3274f2.json) preserves the assignment and partial mailbox measurements. A separate bilingual pilot passed. The isolated backlog retry recorded no matching display within the deadline. In [regressions 52190042536](https://github.com/shahroodazerov-stack/video-call/actions/runs/52190042536), Android, Go and Rust passed at 2382bcb. The later [module checks](https://github.com/shahroodazerov-stack/video-call/actions/runs/52191045320) passed at ddc3842. Neither result covers subsequent revisions.

Both cold assignments and the backlog worker also failed on the second matrix. The ledger now covers every assignment. The [short-chain cold pilot](https://github.com/shahroodazerov-stack/video-call/actions/runs/52196773535) on bd94e82 recorded 443 gateway TCP packets and no matching gateway storage by the pair deadline.

[Checkpoint tests](NOTE-CHECKPOINTS.md) cover opt-in staging and request costs. [Software checks](https://github.com/shahroodazerov-stack/video-call/actions/runs/52200393810) passed on 46d63d9 including Android client interruption tests. [Gateway tests](https://github.com/shahroodazerov-stack/video-call/actions/runs/52200682949) passed on 198714c including four authenticated range sizes. No impaired playback result yet.

The [latest diagnostic ledger](RESULTS.md#later-transport-diagnostics) includes both successful two-item warm B runs, failed cold starts and [short contacts](contact-daccb4f.json). Companion runs have distinct profile identifiers. A qualification bundle requires matching profile and assignment data at arming and completion. The [software checks](https://github.com/shahroodazerov-stack/video-call/actions/runs/52203749658) passed on daccb4f, including the per-device Nearby limits and duplicate reconciliation fixture. That fixture uses an in-memory bearer and plaintext test opener. It cannot establish Android radio or production encryption behavior.

The [control](https://github.com/shahroodazerov-stack/video-call/actions/runs/52211673406) passed on main. Candidate 095f6c0 failed handover on both emulators. Restoring active path measurements during calls fixed the observed regression in the [healthy candidate suite](https://github.com/shahroodazerov-stack/video-call/actions/runs/52214900544) on dc8b53b. Repeat on any final candidate. All five [recovery assignments](recovery-d7a67c4.json) failed on d7a67c4. The [retry investigation](RESULTS.md#offered-traffic-during-blackouts) rejected pre-connect linear retries. After removal cold A 52224012833 failed with peak 3 packets/s, warm A 52224587101 passed two messages without reconnect and warm B 52226806309 was cancelled. See the [reconnect ledger](reconnect-pilots.json). Cold B 52223516630 and warm B 52222482338 were queued on older builds. Compare the [restart trace](backlog-52216871120.json) with [52224608402](https://github.com/shahroodazerov-stack/video-call/actions/runs/52224608402). The latter measures the attachment row and uses linear WorkManager backoff. The healthy handover pass predates these changes.

## Current recovery evidence

[52232164542](backlog-52232164542.json) passed post-restoration attachment digest, history order and exactly-once checks after missing all impaired deadlines. Reproduce with the backlog diagnostic request. [Results](RESULTS.md#recovery-history-and-control-traffic) lists regression builds. The current TCP experiment checks a socket that was still connecting four seconds into startup and only retains the extended setup budget if that same socket connected. Compare the clean and impaired paths. No certification claim.

## December transport and media follow-up

[Cold A 52250043698](https://github.com/shahroodazerov-stack/video-call/actions/runs/52250043698) on de24814 failed. The test stored one outgoing text locally. No matching gateway mailbox entry, recipient display or confirmation appeared during the 20-minute interval. The gateway logged a WebSocket upgrade at the impaired side before that session expired at 542.814 s. Across all attempts, 22,237 downlink bytes were dropped at blackouts. Independent schedule replay accepted the trace. See [packet totals and assignment](reconnect-pilots.json). The extra progress-sensitive heartbeat interval alone was insufficient.

[Software checks 52251303359](https://github.com/shahroodazerov-stack/video-call/actions/runs/52251303359) passed on ef63fa2. [Calibration 52254379658](https://github.com/shahroodazerov-stack/video-call/actions/runs/52254379658) passed after adding flow and repeated-range ordinals. The speech review and experimental voice delivery workflows are outside the text qualification matrix. In 2eac510 the cold invocation also started forwarding the assigned rotation instead of always passing zero. The current cold B rotation 4 selects the same initial English/Persian pair as rotation 0. Earlier metadata still describes the actual invoked rotation.

[Healthy candidate 52251303246](https://github.com/shahroodazerov-stack/video-call/actions/runs/52251303246) passed on ef63fa2 with the initial WebSocket segment bound, including the handover, group, backup, photo and device stages. This predates the revised outbox concurrency. The [offline speech repeat](offline-android.md#repeat-on-369d60b) also passed with nonzero recognition errors in all four samples.

[Warm A 52251303459](https://github.com/shahroodazerov-stack/video-call/actions/runs/52251303459) showed six of 32 messages. The two check-ins took 232.356 s and 183.950 s. No seventh mailbox event before timeout. The packet ledger includes all 239 DNS packets. They first appeared in minute 29, after the first missed check-in deadline. The session ended during the seventh send. Sender states were only read during failure handling. See the [reconnect ledger](reconnect-pilots.json).

[Experimental note 52255467375](https://github.com/shahroodazerov-stack/video-call/actions/runs/52255467375) failed. The impaired receiver observed the attachment row after 27.511 s, was force-stopped at 27.550 s and found the row after relaunch at 31.513 s. The download hit a 20 s connection timeout. There is no verified media digest, playback or complete trace duration. The private diagnostic upload has SHA-256 59965174fd186e27bb58508b5e2757838665b3be63a7c74ee016f625ba51930d. Later drivers signal replay failure to the controller before exiting so it can finish packet accounting.

[Cold B 52254379615](https://github.com/shahroodazerov-stack/video-call/actions/runs/52254379615) displayed one item in 477.792 s, with a sender indication after 658.223 s sampled on failure. The second missed the gateway. [Warm B 52254748547](https://github.com/shahroodazerov-stack/video-call/actions/runs/52254748547) displayed one of 32 in 23.672 s. At 142 s the gateway observed a peer receipt and two presence messages from the impaired session. No second message arrived. Multiple repeats of the same 576-byte TCP span and a later lost 222-byte packet preceded the idle disconnect. Both failed. See the [reconnect ledger](reconnect-pilots.json).

The [Go, Rust and Android suite](https://github.com/shahroodazerov-stack/video-call/actions/runs/52254748549) passed on a53ed3c. [Focused software checks](https://github.com/shahroodazerov-stack/video-call/actions/runs/52255686320) passed on 45805db with independent text and receipt claims. Both precede the certificate cache and nearby changes.

[Software checks 52259897456](https://github.com/shahroodazerov-stack/video-call/actions/runs/52259897456) passed on 2d4680c, including the device-bound certificate restart tests, timeout policy, and two real session fixtures using an in-memory Nearby transport. Confirmed trust was withdrawn in each fixture. No radio test is claimed. [Voice retry 52258624959](https://github.com/shahroodazerov-stack/video-call/actions/runs/52258624959) found the note metadata at 28.110 s and reopened it at 32.435 s but the HTTP/2 SETTINGS preface failed. No full trace duration or verified playback.

[Warm A 52258679295](https://github.com/shahroodazerov-stack/video-call/actions/runs/52258679295) displayed five messages. The sixth reached the gateway in 519 ms and missed the impaired recipient deadline. Both check-ins exceeded 180 seconds. The packet accounting and denominators are in [flow diagnostics](flow-pilots.json). A same-sized repeat during sync suggests additional downlink cost. The frame observer records lengths, not delivery IDs, so it cannot by itself prove the exact identity of a repeated frame.

[Note 52262489379](https://github.com/shahroodazerov-stack/video-call/actions/runs/52262489379) reopened the attachment row at 31.945 s and failed while establishing TLS at 99.920 s. Delivery of playable audio remains unverified. Full [IP replay totals](note-fc2931f.json) include cancelled packets. [Software checks 52262489439](https://github.com/shahroodazerov-stack/video-call/actions/runs/52262489439) passed for fc2931f with early stall detection, read filtering and the isolated media retry.

[Cold A 52259084098](https://github.com/shahroodazerov-stack/video-call/actions/runs/52259084098) on 0a27218 logged three WebSocket upgrades and no other request category during the scored interval. The first transfer took 1100.246 s from Send to display. The reply reached the gateway in 628 ms but missed display by the common deadline. [Warm B 52260961677](https://github.com/shahroodazerov-stack/video-call/actions/runs/52260961677) on 2933fd4 displayed five items, including both check-ins in under 128 s. The sixth missed gateway acceptance. From 641 through 943 s six copies of one 202-byte uplink range were dropped, once at random and five times at blackout. See [flow diagnostics](flow-pilots.json). [Software checks 52265857875](https://github.com/shahroodazerov-stack/video-call/actions/runs/52265857875) passed on 7b0a733 with the separate useful reply counter.

[Warm note 52266590315](https://github.com/shahroodazerov-stack/video-call/actions/runs/52266590315) on fe3b83b failed before restart. The note row appeared in 27.652 s. Connections accepted at 33.015 and 68.893 s failed at 63.016 and 308.894 s. Playback remained unverified at 327.504 s. See the [setup and IP ledger](note-fe3b83b.json). The [small object experiments](INLINE.md) first reduce the retrieval round trips in 6c12f94, then reuse the encrypted chunk inside a single protected message in bec892a.

[Android offline run 52270073896](https://github.com/shahroodazerov-stack/video-call/actions/runs/52270073896) on 891d195 passed the debug APK notice, license and source comparisons and disconnected emulator test. The [host tests](https://github.com/shahroodazerov-stack/video-call/actions/runs/52270074036) passed. This is software evidence only. Human speech quality is unknown. [Software checks 52266832357](https://github.com/shahroodazerov-stack/video-call/actions/runs/52266832357) passed on 0049ed4.

The 7d39d31 outbox change distinguishes batches with the same endpoints and different interior IDs. Read deduplication now also runs on the fast peer. Open runs include warm A 52266832244, backlog 52269349422 and paired media 52271175726 and 52272126476. Retrieve the matching immutable artifacts before scoring. Reproduce a note pilot with the paired workflow on its exact revision and S320_NOTE_CACHE=1. The cache test completes retrieval before the process stop. Do not represent that as partial transfer recovery.

## Additional diagnostics

The optional rate-diagnostic request runs two alternating texts on each of Original2G, Severe, Extreme and Experimental with an independent replay of their serialization, propagation, loss and outage settings. This is characterization only. The contact-diagnostic request covers Short and Clean320, each warm and cold. The full mode retains its eleven assignments. The separate healthy regression suite uses an unrestricted link.

## Reproduce

Use `bash scripts/verify_320.sh quick` for host checks. For a new matrix, set the parent in `tools/320bps/qualification-request.json` to the exact current branch tip and commit that request on the candidate. Each worker checks the build hashes before drawing seeds. Never combine assignments from different revisions. The software workflow requires disposable emulators and a private test gateway. No deployment or merge is part of these tests.
