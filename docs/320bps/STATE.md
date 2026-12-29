# S320 software run

**In progress.** The operator changed scope to software only. No physical device gate. Use two separate Android emulators and the real Rust gateway. No complete qualifying matrix. The first three frozen software matrices failed. Never count a shorter diagnostic as a scored run.

## Third full matrix

[Run 52389015606](https://github.com/shahroodazerov-stack/video-call/actions/runs/52389015606) on 692fdfd failed. The same build displayed 170/256 assigned warm items. Six assignments stopped early, leaving 6 timed-out and 80 unsubmitted items. All 86 count as missing. Only rotations 5 and 6 confirmed all 32 items and both histories. See [the per-run observations](integrated-trials.json).

| Rotation | Displayed / assigned | Text p95 (s) | Check-in p95 (s) |
|---|---:|---:|---:|
| 0 | 30/32 | 249.604 | ∞ |
| 1 | 9/32 | ∞ | ∞ |
| 2 | 2/32 | ∞ | ∞ |
| 3 (holdout) | 24/32 | ∞ | ∞ |
| 4 | 23/32 | ∞ | ∞ |
| 5 | 32/32 | 235.999 | 179.351 |
| 6 | 32/32 | 151.487 | 137.012 |
| 7 (holdout) | 18/32 | ∞ | ∞ |

Cold 0 and 4 used full P-384 transport handshakes with provisioned identities. Both messages displayed by 703.170 and 645.402 seconds with final confirmations by 878.052 and 683.069 seconds. Both histories reopened. The urgent check-in missed its 240-second deadline at 399.473 seconds. Four ordinary items arrived by 1120.102 seconds and the other sixteen by 1538.600 seconds. Both histories and the attachment digest passed on recovery. No companion evidence is transferable across builds.

Later individual reruns on d34b580 (rotation 2) and f4ddca8 (rotation 1) passed with 32 confirmations each. Both runs failed rotation 4. The healthy and R8 retry in 52398679500 succeeded. [Matrix four](https://github.com/shahroodazerov-stack/video-call/actions/runs/52413974566) on 3abe2bb changes both QUIC congestion control and slow TCP startup.

## First paired warm pass on one seed

[Run 52374409362](https://github.com/shahroodazerov-stack/video-call/actions/runs/52374409362) at 6c3c8aa, seed 32001. Both rotations used identical APK, harness, gateway and adapter hashes. Each produced exactly 32 distinct mailbox IDs across 32 mailbox events, 32 confirmed receipts, successful history reopens and matching IP boundary evidence. Both negotiated the ordered records transport. The [paired evidence](paired-warm-6c3c8aa.json) includes per-item delays, byte totals, artifact digests and binary hashes.

| Rotation | Free text p95 (s) | Check-in p95 (s) | Max display (s) | Max receipt (s) |
|---|---:|---:|---:|---:|
| 0 | 145.470 | 118.207 | 201.064 | 303.645 |
| 4 | 117.866 | 178.191 | 178.191 | 254.947 |

The cold and offline assignments did not run on this pair. The integrated build has separate provenance. Run 52375757547 at d1256aa observed the urgent item after 215.811 seconds. None of its ordinary messages met the 1800-second limit and recovery timed out waiting for the download. Run 52370885980 at 5cb40d4 verified the attachment and history after recovery but missed urgent delivery. These outcomes cannot be combined.

## Scope and controls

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
| 5 | Bounded JNI, optional debug native build, voice review and protected document playback | [Short playback after cache and restart](note-bec892a.json) passed. Mid-transfer recovery and human intelligibility remain open. |
| 6 | Voice recording review can use installed Vosk models to create editable text | [Corrected drafts delivered](offline-android.md#reviewed-delivery). Recording UI coverage, model installation and human quality remain open |
| 7 | Explicit Nearby code confirmation, peer checks and durable outbox retry | Software handoff and revocation tested. Full offline reconciliation and impaired backlog remain open |
| 8 | Workload generator, independent observation and negative audit tests | Rendered and reopened message evidence, full trace audit and all eight runs plus companion checks |

## First complete warm history, December 28

[Run 52340616131](https://github.com/shahroodazerov-stack/video-call/actions/runs/52340616131), e9f52d1, HTTP/3 role A. All 32 submissions matched visible messages and receipts. Both histories reopened. The trace and counters reconciled. Text p95 was 173.270 s, worst 178.590 s. Receipt p95 was 454.858 s, worst 617.508 s. The check-in at zero-based index 20 arrived in 182.224 s after a blackout drop and two random losses. This missed 180 s, so **the run failed**. The paired role B showed only 3/32 before losing its QUIC session. No pooling. See [role A evidence](first-complete-warm.json).

## December 28 checkpoint at 17:34 UTC

[Warm results](warm-trials.json) and [restart results](restart-trials.json) include artifact hashes, individual observations and dropped traffic. No qualifying assignment yet.

* 7cc4059 showed 29/32 exact IDs on **each** role over HTTP/3. Both stopped at the Persian chooser before submission 30. A had one 259.964 s text and B had check-ins at 180.127 and 216.318 s. Aborted observations do not count as final receipts. 5d26f3e passed the short bilingual pilot, including both reopened histories.
* 9737cb6 direct TCP on warm links showed 2/32 and 5/32. The 8cd11b9 ordered record runs negotiated WebSocket fallback after the Android authorization callback rejected the QUIC mode. Their 5/32 and 6/32 are WebSocket observations only. 41ff5ab corrects readiness and fails that diagnostic at startup on fallback.
* 0bc911a direct TLS cold B met timings, with anomalous TCP retry traffic. A lacked final receipt evidence. 4a0d450 passed A only. 0b886b4 B had both messages and receipts, but the final charged receipt exceeded trace duration by 120.035 ms. The score remains failed. 5d26f3e keeps the shaper running through the charged observation. No thresholds changed.
* 0bc911a backlog showed the urgent check-in at 251.865 s and 8/20 texts within 30 minutes. During blackouts the kernel offered over 29 MB of repeated uplink traffic. This predated backlog boundary counters. 4a0d450 showed the urgent item at 522.685 s and one group of four texts at 759.495 s. It later recovered all 21 messages but no attachment digest. Only progress and IP logs support this incomplete attempt. Android thin-stream retries were removed in 00e7a9c. 0d5dac4 groups compatible retryable rows while preserving ordinary identifiers and leaving the urgent item separate.
* A concurrent query-log iteration failed in the Android history plan test. 73db803 switched its test-only recorder to snapshot iteration. 84065b2 addresses the outbox loop Detekt finding. Check the latest full regression before release.

## December 28 checkpoint at 16:48 UTC

See the [stream trial ledger](stream-trials.json). All timings below are from software diagnostics on two separate emulators with real Android clients and the Rust gateway. Branch through e3770fe, base f44409c. No whole-matrix pass.

**Cold pair.** [Run 52329392216](https://github.com/shahroodazerov-stack/video-call/actions/runs/52329392216) on a613abd passed both cold roles with identical gateway, app, test and adapter hashes. With established identities and durable sessions, each role used two full TLS negotiations and two WebSocket upgrades. No transport resumption was observed. This is a debug native build, with conventional TLS provider limitations described below. Replaying the packet lists independently reproduced the FIFO charges and random losses, and both kernel counts matched. The summary confirms both histories reopened on each assignment. Times are seconds from impairment activation.

| Impaired role | First visible | Reply visible | Last sender confirmation | Mailbox events |
|---|---:|---:|---:|---:|
| A | 735.089 | 996.224 | 1455.466 | 4 |
| B | 379.103 | 498.217 | 583.667 | 2 |

A had extra relay events. Two unique visible IDs matched on both roles. This run does not demonstrate registration, token expiry, or a release configuration. It preceded the experimental TLS preface. Earlier WebSocket-only d13782b showed one message per role, with urgent backlog 283.239 s and 0/20 ordinary by deadline. 8dbf3d6 showed zero and one respectively, with 0/21 on backlog. Both eventually recovered all 21 items and the digest. On 2a3ad69 urgent took 436.201 s with no ordinary items by deadline. These remain failures.

The same a613abd build lost the urgent deadline and all 20 ordinary deadlines under backlog. The trace recorded 302.294 seconds offline. The first authenticated socket reached the gateway, then went idle during retries. All 21 messages, both histories and the media digest were verified after restoration. See the separate [ordered recovery experiment](ORDERED-RECORDS.md) for the warm path.

The two-item check-in pilot [52336993226](https://github.com/shahroodazerov-stack/video-call/actions/runs/52336993226) ran with the bilingual chooser on 6929b20. Both IDs matched, both histories reopened and packet counters reconciled. Display delays were 86.679 s and 146.069 s. Receipt delays were 194.954 s and 197.216 s. The pilot cannot certify all eight check-ins in an assignment.

**Warm.** 077ec5e A displayed 24/32 and matched the next commit but did not observe its bubble. [daeb9ec](https://github.com/shahroodazerov-stack/video-call/actions/runs/52320742599) A displayed 29/32 over one HTTP/3 session per client, then timed out choosing a Persian check-in. Both A traces reconciled. Three unobserved deliveries on daeb9ec imply infinite p95 across the full set. Its slowest completed text took 411.878 s and a check-in took 241.780 s. Neither build passed role B warmup. Changes after these runs sequence setup, follow new rows at the live edge and pair the two languages in the check-in catalog. The two subsequent two-message smoke tests passed, including receipts and reopen. They cannot replace the eight warm trials.

Use `bash scripts/verify_320.sh quick`, `cd native/relay-h3 && cargo test --locked --all-features` and the pinned GitHub workflows. For a fresh comparison commit a qualification request with the exact current parent. Use warm-diagnostic, quinn and contact_probes for H3. The restart-diagnostic with native_ws is debug-only. See [direct TLS](DIRECT-TLS.md) for ALPN and rollback. 7b01706 corrected a Compose import order issue in several earlier builds. Recheck CI on any integrated candidate. Pending gates include warm latency, all receipts, non-duplicated reopened histories, impaired backlog and full companion evidence.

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

The 7d39d31 outbox change distinguishes batches with the same endpoints and different interior IDs. Read deduplication now also runs on the fast peer. See the backlog and follow-up warm results below. Reproduce a note pilot with the paired workflow on its exact revision and S320_NOTE_CACHE=1. The cache test completes retrieval before the process stop. Do not represent that as partial transfer recovery.

## Receipt observer and voice results

[6c12f94](https://github.com/shahroodazerov-stack/video-call/actions/runs/52271175726) failed at 328.091 s before a completed receiver download. See [HTTP negotiation attempt](note-6c12f94.json). [bec892a](https://github.com/shahroodazerov-stack/video-call/actions/runs/52272126476) carried the already uploaded encrypted chunk inside a protected message. Its [software trace](note-bec892a.json) passed independent S320 IP replay, seed 32001 with B impaired. The synthetic English note was 262 bytes before media encryption. At 35.287 s the app had its row, at 35.299 s it had matching downloaded bytes. Force-stop occurred at 35.397 s. The relaunched app found the item at 40.502 s and finished verified playback at 42.997 s (20175 PCM samples, 2480 ms player time). This trial ended before the first outage, with no random loss on packets that finished propagation. It is a warm short-note diagnostic only. Caching completed before restart.

0c75dea fixes delayed receipt collection. See [observer v2](DESIGN.md#controller-receipt-observer-v2). 28 quick checks and [emulator loopback calibration 52272875386](https://github.com/shahroodazerov-stack/video-call/actions/runs/52272875386) passed. [Warm A 52272875453](https://github.com/shahroodazerov-stack/video-call/actions/runs/52272875453) retains the WebSocket route on AOSP. 39482cd retains priority for one eligible check-in retry. [Warm A 52275168012](https://github.com/shahroodazerov-stack/video-call/actions/runs/52275168012) on b976ecd adds the system stream provider. Compare measured protocols before attributing performance. No old timing evidence qualifies under the new observer. [Software checks on 891d195](https://github.com/shahroodazerov-stack/video-call/actions/runs/52270073848) passed.

[Warm A 52266832244](https://github.com/shahroodazerov-stack/video-call/actions/runs/52266832244) on 0049ed4 delivered eight of 32 before the ninth missed gateway acceptance. Six sender receipt markers were recovered on abort. They are diagnostics only. Two check-ins displayed in 115.629 and 287.432 seconds. A reconnect resumed TLS. The last successful client data before the stall was a 98-byte packet at about 1598 s. A 719-byte attempt at 1664 s and two 873-byte attempts at 1785 and 1906 s hit outages, followed by a failed setup. See [all assigned slots and IP replay](flow-pilots.json). This run used the old receipt controller, so no retrospective receipt credit applies.

[Backlog 52269349422](https://github.com/shahroodazerov-stack/video-call/actions/runs/52269349422) on d81291f passed restart and pending-state checks over a 302.405 s outage. None of 21 texts arrived by the 1800 s deadline. The only observed TLS negotiation completed at 210 s and never produced a relay upgrade. A second connection was offered during setup. The trace does not identify its owner. Healthy recovery matched all 21 texts and attachment digest after 109.462 s. Both histories reopened. See the [failed backlog record](backlog-52269349422.json).

[Warm A 52272875453](https://github.com/shahroodazerov-stack/video-call/actions/runs/52272875453) on 0c75dea displayed three texts in 26.811, 88.807 and 62.000 s. The fourth reached the gateway after 436 ms but the check-in did not display in time. The same third ID appeared at the gateway at 259, 442 and 513 s. See [denominators](flow-pilots.json). Neither the older timing bug nor the observer change explains this delivery failure.

[Healthy and packaging 52274242465](https://github.com/shahroodazerov-stack/video-call/actions/runs/52274242465) passed on 02036b4. The release arm64 APK was 21.64 MB with a documentation endpoint and debug signing. That APK was not used in the paired runs. [Android, Rust and Go 52271176004](https://github.com/shahroodazerov-stack/video-call/actions/runs/52271176004) passed on 6c12f94. [Checks 52273536076](https://github.com/shahroodazerov-stack/video-call/actions/runs/52273536076) built and passed module tests, then failed a complexity check in InboundContent. 2972ef2 separated the conditions.

## Native HTTP/3 investigation

[Reversed platform run 52275784365](https://github.com/shahroodazerov-stack/video-call/actions/runs/52275784365) negotiated h2 on both clients. B saw the first message in 24.572 s. The reply never reached the gateway. Both system-provider runs failed and stayed on TCP. 6a51c7d also failed Android static analysis on the same six-part condition, fixed in 2972ef2.

[Native relay notes and host tests](../../native/relay-h3/README.md) describe 17bca7a. The local Rust handshake and full-duplex tests and two Java bridge executions passed, including the independent aioquic fixture. The runner built the Android x86_64 library. [Paired experiment 52279652695](https://github.com/shahroodazerov-stack/video-call/actions/runs/52279652695) must still establish actual protocol and performance. The ordinary route remains the default.

An optional transport field of quinn in qualification-request.json builds this library into the Android candidate before freezing binaries. This does not change the assignments. The attempt log now reports the impaired client's negotiated warm protocol separately from actual delivered UDP and TCP packet counts. A reported h3 stream plus delivered gateway UDP in each direction is supporting evidence. It does not prove every datagram belongs to that connection.

[WebSocket 52278996026](https://github.com/shahroodazerov-stack/video-call/actions/runs/52278996026) reached 2/32 with displays at 78.484 and 21.851 seconds. The third send never reached the mailbox. The client left Connected after a missed heartbeat. The first two return observations were available on abort only.

[Native 52279652695](https://github.com/shahroodazerov-stack/video-call/actions/runs/52279652695) passed native assembly and APK comparison but both app processes crashed in s1_text. No scored packets. e924d9a changes the client provider and adds CPU feature and redacted crash category reporting. The initial [Android checks](https://github.com/shahroodazerov-stack/video-call/actions/runs/52279652607) passed, which cannot establish runtime stability.

Use transport quinn and boolean contact_probes true in the matrix request to opt into bilateral keep-alives on the dedicated private gateway. This remains a cost experiment. See [simulated loss recovery](../../native/relay-h3/README.md) for incomplete sequences, tails, idle cost and limitations. [Rust regression job](https://github.com/shahroodazerov-stack/video-call/actions/runs/52282761683/job/161686823912) passed the idle-peer test, workspace tests, Clippy and formatting. [Kernel calibration](https://github.com/shahroodazerov-stack/video-call/actions/runs/52283042690) passed. Current paired scoring also requires independent packet and byte counters.

## First confirmed native exchange

[17ea93d](https://github.com/shahroodazerov-stack/video-call/actions/runs/52282569866) reproduced the original preflight process crashes. In [52284089584](https://github.com/shahroodazerov-stack/video-call/actions/runs/52284089584) and [52284399746](https://github.com/shahroodazerov-stack/video-call/actions/runs/52284399746), both guests lacked ADX, AVX2 and BMI2. The CPU-portable builds got through setup. Both reported WebSocket, with 4/32 and 10/32 shown. The latter's 431 packets matched 36,296 up and 47,430 down in the kernel. Neither qualifies. The former also carried idle UDP traffic, motivating dedicated session replacement.

[4a7b179, run 52290170155](https://github.com/shahroodazerov-stack/video-call/actions/runs/52290170155) gave the optional client up to 12 seconds before racing a second handshake. Explicit errors can still fall back immediately. Initial and current warm protocols were h3 for both apps. Both reported accepted. Impaired A used 210 gateway UDP and 12 other packets including drops. The 93 up and 129 down events matched 9,422 and 10,474 IP bytes at the kernel. No timed gateway TCP. Displays at 35.975 and 87.143 s, sender indications at 146.604 and 155.683 s. Both reopened. Three mailbox events for two items. This was **two probes only**, before the dedicated-session cleanup. It is not a 32-item pass. [32857fc gateway tests](https://github.com/shahroodazerov-stack/video-call/actions/runs/52290549077/job/161712769689) passed both idle and replacement tests.

## Extended native diagnostics

See the [native matrix ledger](native-matrix.json) for attempt IDs, artifact digests, per-item timings, packet-loss classifications, counter snapshots and build digests. Diagnostics from different builds cannot be combined for qualification.

| Build and run | Warm | Cold | Backlog |
|---|---|---|---|
| [e07a8aa](https://github.com/shahroodazerov-stack/video-call/actions/runs/52289268221) | Not assigned | No displays in either role | Urgent 344.632 s, 1/20 ordinary in time |
| [d658685](https://github.com/shahroodazerov-stack/video-call/actions/runs/52294194700) | h3 on all four instances. A 10/32, B 8/32 | No displays in either role | Urgent 277.751 s, 0/20 ordinary in time |
| [8176dda](https://github.com/shahroodazerov-stack/video-call/actions/runs/52297506764) | Not assigned | Passive startup check missed overlapping flights, neither role displayed a message | Urgent 337.998 s, 0/20 ordinary in time |

All three backlogs eventually matched 21 items, the attachment digest and both histories after healthy service returned. They failed the impaired deadlines. All eight completed warm/cold packet lists reconciled with their kernel counters. Neither warm session passed. Both left h3 on a heartbeat timeout. A’s tenth display alone took 521.665 seconds. The full denominator has infinite p95 for both classes on each run. The last six receipt observations on B and eight on A were collected on abort, with no complete reopened history. The sender-visible receipt gate stays open.

[767efd2 healthy and release](https://github.com/shahroodazerov-stack/video-call/actions/runs/52294455958) passed the real Android call and recovery workflow. The test-signed R8 release retained the two JNI classes, exact x86_64 and arm64-v8a .so files, and the original three application ABIs. ARM64 weighed 22.93 MB with the optional H3 client. The 16 KB page alignment check covered 20 libraries. The 32-bit ARM variant still uses the platform path. No signing or publication with production credentials.

### December 28 follow-up

| Candidate | Software result |
|---|---|
| [b8795cf](https://github.com/shahroodazerov-stack/video-call/actions/runs/52300076829) | Cold A 0/2, B 1/2. B failed packet reconciliation (117 vs 118 packets and 29,162 vs 29,202 bytes). No credit. Backlog 0/21 before restoration, then 21 matches, digest and both histories. |
| [3f3d41d](https://github.com/shahroodazerov-stack/video-call/actions/runs/52301044768) | Warm A 9/32, B 5/32. Reconciled IP observations. Insufficient for either latency or completion. A sent 13 envelopes for ten submissions. An expired local wait can leave a write in the QUIC stream. |

The restart experiment on d8290f9 uses a debug-only native WebSocket with a conventional TLS 1.3 provider for comparison. The provider reports a deprecation warning for lack of post-quantum algorithms. Never use this diagnostic as release evidence. QUIC retains its existing hybrid configuration.

The idle experiment on 03c2383 and the first reply budget on 252aa97 have separate warm assignments. On 077ec5e the dedicated client and gateway limit outstanding QUIC stream data on high RTT writes. Run `cd native/relay-h3 && cargo run --locked --example contact -- --windows` to screen this choice. One run at 820 bytes with a synthetic 260-byte return and five-second probes completed 15 of 16 simulated sequences with 850 bytes of send credit versus 1 of 16 at 65536. Completed-item p95 was 266.975 seconds with limited credit. Outcomes vary between executions. This lab uses fixed windows, approximate queues and no app. It cannot prove delivery. On e0edde6 a long failed native scarce TLS attempt returns to relay backoff before another transport attempt. A quick refusal can still fall back. No passing certification or change to the frozen contract.

### Dedicated stream and restart evidence through 15:10 UTC

The [contact ledger](contact-diagnostics.json) records artifacts and latency arrays separately for each build. Runs are diagnostics only. Never pool them. The merged base remains f44409c. No software certification.

| Run | Observations |
|---|---|
| [52307918602](https://github.com/shahroodazerov-stack/video-call/actions/runs/52307918602) | Debug-only native WebSocket on slow fallback. Neither cold role displayed a message. Backlog urgent 325.589 seconds, ordinary 1/20 in time, then all 21, attachment digest and reopened histories after restoration. |
| [52309605381](https://github.com/shahroodazerov-stack/video-call/actions/runs/52309605381) | 03c2383 warm A 3/32, B 12/32. B had a verdict 3.177 ms after cutoff on a packet due 0.622 ms before it. Independent replay rejected it despite matching packet totals. |
| [52311804579](https://github.com/shahroodazerov-stack/video-call/actions/runs/52311804579) | 252aa97 warm A 3/32, B 1/32. Both independent packet counts failed. |
| [52312602673](https://github.com/shahroodazerov-stack/video-call/actions/runs/52312602673) | 077ec5e warm B never passed unshaped read receipt setup. No impairment credit. |
| [52314809227](https://github.com/shahroodazerov-stack/video-call/actions/runs/52314809227) | 2a3ad69 cold A 0/2, B 1/2 in 807.744 s. A missing stage name stopped mailbox observation. No trustworthy full setup attribution. Fixed the observer on ef1ee70. |
| [52316607070](https://github.com/shahroodazerov-stack/video-call/actions/runs/52316607070) | 874f843f, two displays 36.414 and 41.958 s. |
| [52317506659](https://github.com/shahroodazerov-stack/video-call/actions/runs/52317506659) | e6fefa9, two displays 326.414 and 155.755 s. First exceeded the free-text p95 threshold. |
| [52319026242](https://github.com/shahroodazerov-stack/video-call/actions/runs/52319026242) | 562e9cb, two displays 35.785 and 40.613 s, receipts 99.860 and 99.771 s. |

All three short runs used h3, matched IDs, confirmed receipts, reopened histories and reconciled kernel counts. Each had more mailbox events than submitted messages. The newest test includes clock-based packet waits. Reproduction uses `bash scripts/verify_320.sh quick` (34 checks), the paired emulator workflow and the same matrix request on each original parent. Calibration passed on runs 52316607122, 52317506791 and 52319026343. None of these changes relaxes the verifier.

Android checks on 2a3ad69 and e6fefa9 failed a new overlap test. Its fixture deferred the initial receipt and never exercised accepted-read expiry. de22954 selects immediate submission and checks the drain before advancing time. daeb9ec tests a longer first wait even when pre-send observations are healthy. d13782b isolates debug-only WebSocket startup across restart. Qualification remains blocked by incomplete delivery, timing, independent trace and companion gates.

## Receipt and startup investigation

[Diagnostic ledger](latest-software.json) includes source archive hashes, replayed IP counts, boundary status, measured displays and receipts. For incomplete runs the receipt snapshots collected during teardown have no scoring credit. Missing values are failures for qualification. Different commits are separate experiments.

* 52347149772 negotiated the ordered record protocol on both peers. The two assignments displayed 18 and 13 messages. Sender-side instrumentation failed the 900-second recipient receipt assertion before the other endpoint timed out waiting for the next commit. Inspect the first absent receipt at zero-based indices 13 and 8 respectively. Neither reached history verification.
* 52353538503 used the direct TLS comparison on 56c38f3. Both cold roles displayed both messages within 1200 seconds. Rotation 4 confirmed both receipts by 644.976 seconds and reopened. Rotation 0 displayed the reply at 1183.176 seconds but missed the reply receipt at the 1500-second cutoff. The uplink trace includes repeated TCP spans more than 120 seconds apart.
* 52348713908 missed the entire impaired backlog. 52349531329 displayed the urgent item at 398.901 seconds, missed ordinary delivery and timed out on post-recovery download. Neither qualifies.
* Changes awaiting paired evidence include bounded merging of compatible ACKs, delivery preference with read aging, independent delivery during a blocked read, and checking for a measured TCP RTT after authentication. Keep debug conventional TLS measurements separate from release evidence.

## Both warm directions completed on the same APK

[Run 52358601611](https://github.com/shahroodazerov-stack/video-call/actions/runs/52358601611) on 55eb298 negotiated aether-relay-rs/1 on both ends. Both assignments matched the app boundary, replayed the IP trace, showed all 32 messages, confirmed all 32 recipient receipts and reopened both histories. The [diagnostic ledger](latest-software.json) lists the archives and SHA-256 digests under paced-warm0 and paced-warm4. Each rotation used one fixed seed. This is a failed diagnostic pair.

| Rotation | Text p95 (s) | Check-in p95 (s) | Worst display (s) | Worst receipt (s) | Result |
|---|---:|---:|---:|---:|---|
| 0 | 187.015 | 114.140 | 219.886 | 310.717 | All warm diagnostic checks passed |
| 4 | 168.887 | 184.221 | 184.221 | 361.839 | Check-in p95 failed |

In rotation 4 the check-in at index 13 was submitted at 1415.000 s. The gateway saw the same mailbox ID at 1230.820 and 1523.389 s, before the new check-in arrived at 1598 s. The earlier submission at 1158 s had a confirmed recipient receipt at 1403.838 s, after the 240 s initial reply window. The subsequent build uses the existing 270 s upper bound on dedicated sends. This changes retry scheduling only. The 180 s check-in and 900 s recipient thresholds remain unchanged.

Other diagnostics on previous builds showed 32 and 4 messages in run 52356215786 and 32 and 20 in 52357689894. Neither pair passed. Restart trials 52352607510, 52353538503, 52358464522 and 52360116652 did not meet the urgent and backlog deadlines. The latter two also missed the post-recovery download deadline. Host and Android checks passed on 7b13aef, 15444df and c34b1a1.

## Additional diagnostics

The optional rate-diagnostic request runs two alternating texts on each of Original2G, Severe, Extreme and Experimental with an independent replay of their serialization, propagation, loss and outage settings. This is characterization only. The contact-diagnostic request covers Short and Clean320, each warm and cold. The full mode retains its eleven assignments. The separate healthy regression suite uses an unrestricted link.

## Reproduce

Use `bash scripts/verify_320.sh quick` for host checks. For a new matrix, set the parent in `tools/320bps/qualification-request.json` to the exact current branch tip and commit that request on the candidate. Each worker checks the build hashes before drawing seeds. Never combine assignments from different revisions. The software workflow requires disposable emulators and a private test gateway. No deployment or merge is part of these tests.
