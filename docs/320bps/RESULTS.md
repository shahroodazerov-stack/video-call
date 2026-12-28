# Software results

Software qualification remains open. The following diagnostic covers one fixed seed on two role assignments. Its results do not count toward a different build's 256-message matrix.

## Paired S320 result

[Run 52374409362](https://github.com/shahroodazerov-stack/video-call/actions/runs/52374409362) used separate Android emulators and a Rust gateway. All 64 messages appeared exactly once in the reopened histories with 64 distinct IDs and 64 matching recipient receipts. All 48 free texts and 16 check-ins met the per-assignment timing limits. The independent recheck compared sender, gateway, recipient, reopen, controller, IP and boundary records. See [archive hashes, timings and byte counts](paired-warm-6c3c8aa.json).

| Rotation | Text median / p95 (s) | Check-in median / worst (s) | Receipt p95 / worst (s) | Offered IP bytes up / down |
|---|---:|---:|---:|---:|
| 0 | 88.781 / 145.470 | 64.844 / 118.207 | 267.078 / 303.645 | 92,709 / 106,220 |
| 4 | 82.311 / 117.866 | 83.207 / 178.191 | 235.653 / 254.947 | 93,613 / 99,137 |

Offered totals include drops and cancellation. The archive breaks down each cause separately. Download the two named artifacts from the linked run, verify their SHA-256 values against the ledger and extract each into its own directory. From a checkout containing the audit command, run

```sh
bash scripts/verify_320.sh audit-pair 6c3c8aa3c2f96d430e3fe59f1477fdbb1eb7b3da s320-warm-0-1 s320-warm-4-1
```

The optional final argument selects a fixed seed by index (0–2). The pair checker grants no credit for other seeds, holdouts, cold start, backlog or release. The integrated qualification checker remains separate. Cold startup and backlog failures are recorded in [STATE](STATE.md).

## Measured

[Baseline run](https://github.com/shahroodazerov-stack/video-call/actions/runs/52143858368) checked out main f44409cc0233ac4a90f25edcc29d91a4929e07ea. The two API 34 emulators completed the original stages, including text with read ticks, voice and video, muted weak-link video, network changes, adding a person, offline arrival, backup, restore, groups, photo and linked history. This control did not use S320. TextFrameWireSizeTest measured 160–190 bytes, median 174, and 407 bytes per five-message burst. Those are frame sizes before IP overhead.

[Candidate core run](https://github.com/shahroodazerov-stack/video-call/actions/runs/52145494940) passed all 23 Rust core tests including progressing and stalled bodies. Gradle verified 79 module edges. Android instrumentation compilation failed because the test used a ULID object instead of the stored sender string. [Correction](https://github.com/shahroodazerov-stack/video-call/commit/1ea4c3710cbf1d1b9803fc5777b36228d79cdcfc) updated the comparison and map key.

[Speech controls](https://github.com/shahroodazerov-stack/video-call/actions/runs/52146322191) passed three Android ABI builds, shared-library checks, host JNI bounds tests and model archive validation. The first run failed in Java source launch mode. The rerun compiled the package first. No model was executed by this test.

Ten seconds of synthetic English at 8 kHz produced 1,000 bytes of 700C, 1,750 of 1300 and 6,736 of Ogg Opus. All three decoded to 80,000 mono PCM samples. Codec 2 counts use raw byte-aligned frames. Opus includes its container. The Android low-rate file adds six bytes before encryption. No listener ratings or delivery claims follow from these counts.

Wall timer calibration emitted both 400-byte packets after 12.5 seconds and both following 1,200-byte packets after 42.5 seconds. Maximum lateness was 3.694 ms. Only the user-space clock was tested. See [run index](runs.json) for raw nanosecond observations, recorded as direction, IP size, due and observed time.

[Kernel calibration](https://github.com/shahroodazerov-stack/video-call/actions/runs/52148879917) passed on Android API 34. Concurrent queues each serialized 400 bytes in 10 seconds and 1,200 in 30 seconds. The four verdicts included 2.5 seconds propagation apiece, with no early releases and maximum lateness 4.405 ms. The isolated loopback probe does not establish route coverage for the app.

[Offline speech](https://github.com/shahroodazerov-stack/video-call/actions/runs/52149988024) ran Vosk 0.3.45 on one synthetic utterance per language with only loopback available. English required five word edits against twelve reference words in 1.299 seconds of recognition. Persian required two against nine in 1.087 seconds. Corrected reference lengths were 49 and 72 UTF-8 bytes. The samples are too small for accuracy estimates. They illustrate why approval is required. These host measurements do not test Android microphone capture or encrypted delivery.

[Regressions](https://github.com/shahroodazerov-stack/video-call/actions/runs/52147205373) recorded 357 Rust passes, three ignored, successful clippy and formatting, Go vet and race tests, and a 193.92-second Go 2G smoke test. Android static checks failed and Robolectric downloads returned HTTP 429. [Retry](https://github.com/shahroodazerov-stack/video-call/actions/runs/52149718016) ran after decomposing mesh routing and pack guards and selecting the canonical Maven Central endpoint.

## Impaired diagnostics

[Attempt 52148505835](https://github.com/shahroodazerov-stack/video-call/actions/runs/52148505835) timed out waiting 600 seconds for item zero. It recorded 935 packet events. [Attempt 52149446403](https://github.com/shahroodazerov-stack/video-call/actions/runs/52149446403) aborted on an unexpected kernel event. Neither contributes a successful observation.

[Attempt 52149899312](https://github.com/shahroodazerov-stack/video-call/actions/runs/52149899312) required a live relay and timed out on the first recipient commit. The independent trace replay accepted 1,498 events. The sender was given the first 32-character English draft at 3,000 ms. No item qualified. The counts below include system resolver traffic. They cannot be attributed solely to the app.

| IP bytes by verdict | Up | Down |
|---|---:|---:|
| Delivered by shaper | 11800 | 9706 |
| Random loss | 3702 | 4166 |
| Blackout | 62376 | 26034 |
| Overflow | 12371 | 3854 |
| Local cancellation | 696 | 0 |

See runs.json for binary and evidence digests. Artifact 17993476972 contains the redacted trace. A successful trace replay only checks the impairment. No message delivery follows from it.

## Paired AOSP diagnostics

Both API 34 debug runs used the Rust release gateway, full DNS accounting, the same workload, seed 32001 and impaired sender A. Neither qualifies. The independent FIFO replay accepted both sets of recorded IP verdicts. The IP byte totals cover the whole partial attempt and include unrelated resolver packets where present.

| Run | Submitted | Exact commit and display | Last failure | Up / down IP bytes released |
|---|---:|---:|---|---:|
| [52154988132](https://github.com/shahroodazerov-stack/video-call/actions/runs/52154988132) | 1 | 0 | First commit timed out | 3212 / 3761 |
| [52155138887](https://github.com/shahroodazerov-stack/video-call/actions/runs/52155138887) | 2 | 1 | Second commit timed out | 9322 / 7438 |

On c09ea52b66c4382ed023ed3aa8ce239c8527c4d1 the 32-code-point English probe was released to the UI at 3000 ms. A local row appeared at 3343 ms. The recipient digest matched at 99696 ms and display at 100295 ms, 97.295 seconds after the send signal. The 32-code-point Persian reply was released at 123000 ms and stored locally by 123353 ms. It missed the 600-second recipient deadline. Both receipt observations and the history check are incomplete. The two runs differ in background traffic and TCP timing. They cannot attribute the observed improvement to a single change. No language-specific cause has been established.

[The full regression workflow](https://github.com/shahroodazerov-stack/video-call/actions/runs/52155432048) passed Android static checks, unit tests, lint and core coverage, Rust and Go on fde1fb8d948447f5ace8a77796723ad50da97f7b. [The module job](https://github.com/shahroodazerov-stack/video-call/actions/runs/52155432011) passed on that revision. The SDK preload verifies the two Android jars and their POMs using SHA-512 before test workers start. The corrected frame-size assertion compares observed transport bytes, including framing.

### Same-process setup

[The next diagnostic](https://github.com/shahroodazerov-stack/video-call/actions/runs/52158287333) used 45742279daff319421027580e0cf77e6ae2719a8. Setup took 17.093 and 14.870 seconds in the two live processes. The English message committed in 28.056 seconds and displayed in 28.660 seconds. The reverse message entered the sender database 382 ms after its send signal, then missed the 600-second commit limit. No receipt or reopened-history credit.

[Replay 52161625278](https://github.com/shahroodazerov-stack/video-call/actions/runs/52161625278) checked the artifact hashes, packet durations and seeded decisions. The 109 upstream and 111 downstream events were all gateway TCP. The shaper released 5485 and 4796 bytes respectively. A 1189-byte packet needs 29.725 seconds of uninterrupted serialization. Several such attempts ended at blackout. These are IP observations and cannot establish which encrypted records reached the application. The timed-out item has infinite latency for acceptance.

### Relay state observation

[Attempt 52161836697](https://github.com/shahroodazerov-stack/video-call/actions/runs/52161836697) had one exact display in 28.339 seconds, then a missing reverse commit after 600 seconds. Two local rows were stored. The impaired app reported Connecting 44.116 seconds after its monitor started. Its peer remained connected. The monitor starts before shaping, so 44.116 seconds is not an impairment-clock offset. No cause follows solely from that transition. The [same revision's module tests](https://github.com/shahroodazerov-stack/video-call/actions/runs/52161836702) passed.

### First bidirectional diagnostic

[Run 52164726867](https://github.com/shahroodazerov-stack/video-call/actions/runs/52164726867) identified a heartbeat closure on the impaired app after 44.449 seconds of monitoring. Its first item displayed in 28.705 seconds. The reverse item timed out.

[Run 52168088522](https://github.com/shahroodazerov-stack/video-call/actions/runs/52168088522) used 1badfaf2c11afa0c35c89ff9e1873a8f078930a0 and a bounded pong timeout behind older pending relay requests. Both synthetic 32-code-point messages reached the expected recipient intact.

| Direction | Local insert | Recipient commit | Recipient display | Receipt |
|---|---:|---:|---:|---:|
| A to B, English | 0.414 s | 28.631 s | 28.940 s | 38.661 s |
| B to A, Persian | 0.368 s | 92.290 s | 92.619 s | Missing at 900 s |

Times to insert, commit and display use the pre-click controller signal. Receipt duration uses the sender clock starting just before the UI click. The checker replayed 321 gateway TCP packets. The shaper released 7739 IP bytes up and 6838 down. Both connections remained in Connected state through the second commit. Neither endpoint completed the reopened-history stage. This is a failed two-item pilot. There is no scored p95. Artifact 18001175657 and its SHA-256 are in runs.json.

[Run 52171997692](https://github.com/shahroodazerov-stack/video-call/actions/runs/52171997692) displayed the English and Persian messages after 28.416 and 99.698 seconds. Only the first sender obtained confirmation (39.349 seconds). A remote close on the impaired endpoint followed 609.152 seconds after monitoring started. Three attempts to serialize 228-byte packets at 281.3, 401.7 and 522.5 seconds encountered the blackout boundary. There is no payload evidence to identify their contents. The independent checker replayed all 257 events. The [module suite](https://github.com/shahroodazerov-stack/video-call/actions/runs/52171997654) passed.

### Return-path investigation

[Run 52175657864](https://github.com/shahroodazerov-stack/video-call/actions/runs/52175657864) recorded three pending outbox rows through repeated retry cycles. [Run 52180003024](https://github.com/shahroodazerov-stack/video-call/actions/runs/52180003024) added a bound of one independently claimable receipt on constrained links. Both messages displayed in 28.307 and 92.715 seconds. The first confirmation took 38.749 seconds. The second did not arrive within 900 seconds. Three items remained pending. The [database test](https://github.com/shahroodazerov-stack/video-call/actions/runs/52180003090) demonstrated parallel receipt progress under a held text transaction. It did not establish remote delivery under loss. The following matrix is a diagnostic comparison on plain Android API 34, with the original qualification thresholds.

## Frozen software matrix on 70f0c10

[Actions 52183261911](https://github.com/shahroodazerov-stack/video-call/actions/runs/52183261911) failed all eight warm assignments. The two emulators used normal message entry, a live relay session and the same compiled binaries. Of 256 assigned items, 17 reached Send and 10 matched the intended display. Seven submissions lacked a recipient commit by 600 seconds. One run stopped before submitting a check-in because the accessibility surface timed out. The controller stopped at the first error, leaving 239 slots unsubmitted. The 246 missing displays count as infinite latency for acceptance. Every warm p95 is infinite. No complete history or confirmation audit was possible. The 10 observed displays were free texts.

| Impaired | Seed | Shown / 32 | Display delays in seconds | First failure (one-based) |
|---|---:|---:|---|---|
| A | 32001 | 2 | 21.523, 96.876 | Await commit 3 |
| A | 32002 | 0 | — | Await commit 1 |
| A | 32003 | 2 | 116.591, 178.101 | Await commit 3 |
| A | 94573067159867 | 0 | — | Await commit 1 |
| B | 32001 | 3 | 23.361, 90.703, 146.869 | Prepare check-in 4 |
| B | 32002 | 3 | 25.340, 135.075, 112.165 | Await commit 4 |
| B | 32003 | 0 | — | Await commit 1 |
| B | 198623409943303 | 0 | — | Await commit 1 |

Replaying the eight trace artifacts checked 1,899 IP packet events against the FIFO, timing, loss and blackout rules. The [ledger](matrix-70f0c10.json) includes artifact digests, per-direction byte totals and assigned outcomes by sender and language. These checks do not prove full route isolation. The original controller collected confirmations only after all sends, so zero confirmation records cannot establish how many receipts reached the app. Later diagnostics preserve sender markers on failure.

### Companion attempts on the same build

The first cold run timed out on the initial item at the 1,200-second pair deadline. Of 565 recorded packets, 280 were DNS. The second cold run ended before that deadline when NFQUEUE rejected a verdict. Its incomplete trace cannot support a latency result. The backlog test saw 333 DNS packets and zero gateway packets before the urgent deadline. The initial harness disrupted the entire emulator's inbound traffic during the outage. The revised diagnostic isolates the app's outage from operating-system validation and still charges resolver traffic during recovery.

### Warm two-item result on 0f22d3c

[Run 52187606049](https://github.com/shahroodazerov-stack/video-call/actions/runs/52187606049) displayed the English text in 28.803 seconds and the Persian reply in 98.307 seconds. Sender status changed to delivered or read in 38.423 and 270.007 seconds as measured by instrumentation. Both histories contained exactly one copy of each item after reopening. The independent replay covered 195 packet events. This pilot used the earlier Android receipt stopwatch. Subsequent builds add controller uncertainty to receipt timing. The sparse TCP option was present, but the pilot alone cannot establish causality. See [pilot data](pilot-0f22d3c.json).

### Follow-up diagnostics

Each row below is a separate two-emulator debug build on seed 32001. All durations are milliseconds. A dash denotes a missing observation. The [individual records](diagnostics-after-70f0c10.json) include artifact hashes and IP service totals where available.

| Actions | Change | Displays | Sender confirmations | Reopened | Outcome |
|---|---|---|---|---|---|
| [52187197179](https://github.com/shahroodazerov-stack/video-call/actions/runs/52187197179) | Abort snapshots | 29038 / 101679 | 38819 / — | Unverified | Second confirmation timeout |
| [52187481616](https://github.com/shahroodazerov-stack/video-call/actions/runs/52187481616) | Bilingual check-ins | 30002 / 94095 | 39601 / — | Unverified | Second confirmation timeout |
| [52187606049](https://github.com/shahroodazerov-stack/video-call/actions/runs/52187606049) | Thin TCP retry hint | 28803 / 98307 | 38423 / 270007 | Both | Diagnostic pass |
| [52187846715](https://github.com/shahroodazerov-stack/video-call/actions/runs/52187846715) | Rust observer | 29662 / 90161 | 39518 / 192703 | Both | Diagnostic pass |
| [52188297507](https://github.com/shahroodazerov-stack/video-call/actions/runs/52188297507) | Google APIs (h2) | 31609 / — | — / — | Unverified | Invalid packet trace |

The independent Rust observer matched both IDs in 52187846715. Mailbox acceptance came 28,584 ms and 700 ms after the respective Send actions. The second message then took another 89,461 ms to display. In 52188297507 both clients negotiated HTTP/2. The kernel rejected a queue verdict before completion, so the recorded packet prefix cannot establish rate compliance. No HTTP/3 claim follows from this run.

## Second frozen software matrix

[Run 52190434479](https://github.com/shahroodazerov-stack/video-call/actions/runs/52190434479) on e3274f2 failed all eight warm assignments. Of 256 assigned items, 21 were submitted. Thirteen displayed correctly before termination and 243 are missing for acceptance. Nine sender receipt markers were recovered on abort. These are partial observations and do not satisfy the confirmation or reopening gate. One holdout lost its kernel queue. Its trace is invalid. Seven other traces replayed. The [ledger](matrix-e3274f2.json) records null mailbox observations where no matching gateway event was captured. A missing marker alone cannot diagnose packet loss.

| Impaired | Seed | Submitted | Displayed | Display delays in seconds |
|---|---:|---:|---:|---|
| A | 32001 | 6 | 5 | 28.700, 100.132, 257.874, 377.301, 68.744 |
| A | 32002 | 4 | 3 | 24.801, 203.026, 427.162 |
| A | 32003 | 3 | 2 | 115.256, 69.465 |
| A | 210502575360407 | 2 | 1 | 36.999 |
| B | 32001 | 2 | 1 | 20.865 |
| B | 32002 | 2 | 1 | 25.651 |
| B | 32003 | 1 | 0 | — |
| B | 258421906249695 | 1 | 0 | — |

The fourth item of the first assignment was a check-in. It reached the Rust mailbox after 420 ms and displayed after 377,301 ms, beyond the check-in p95 ceiling. The sixth reached the mailbox in 257 ms but had no matching recipient commit by the deadline. In the opposite role, seed 32001 showed the first text, then recorded no matching mailbox observation for the reply.

### Cold and backlog outcomes on the same binaries

Both cold assignments exhausted the 1,200-second deadline on the first recipient commit. With A impaired, no matching gateway storage was observed across 714 IP packets (442 gateway TCP and 272 DNS). With B impaired, the gateway stored the first message after 955 ms but the recipient did not commit it. This trace contained 415 packets. Both traces replayed.

The backlog worker queued 21 unique messages and a bulk transfer. The app restarted after 22.911 seconds. After a 302.436-second outage, the urgent item missed 240 seconds and all 21 were still missing at 1,800 seconds. The subsequent healthy download digest timed out. The trace replayed 499 gateway TCP packets. The ledger preserves the observed times, drop counts and binary hashes for all 11 failed assignments.

With B impaired, each warm assignment first reported a heartbeat disconnect between 32.506 and 55.670 seconds after observation started. The receiver can still be using its previous Wi-Fi RTT when it first needs to answer a probe. Later diagnostic builds give one foreground probe a bounded initial window.

### Separate companion diagnostics

- [Bilingual pilot](https://github.com/shahroodazerov-stack/video-call/actions/runs/52193172613) on 5596238 showed the English and Persian check-ins in 30.599 and 94.810 seconds. The two sender confirmations took 40.642 and 193.381 seconds. Both histories matched after reopening. The regenerated [kernel calibration](https://github.com/shahroodazerov-stack/video-call/actions/runs/52193172641) had no early packet in the four-packet probe.
- [Restart diagnostic](https://github.com/shahroodazerov-stack/video-call/actions/runs/52189765139) queued 21 texts including the urgent check-in plus a 300,000-byte upload. The process restarted at 23.575 seconds. The outage lasted 302.374 seconds. All 460 observed packets during recovery were gateway TCP. No expected text appeared by 1,800 seconds and the controller timed out waiting for the downloaded digest after restoring healthy service.
- [Single-radio diagnostic](https://github.com/shahroodazerov-stack/video-call/actions/runs/52193257628) failed provisioning before the workload. See the [redacted companion measurements](companions-e3274f2.json). None of these observations fills a missing matrix slot.

## Later transport diagnostics

The [trial ledger](transport-pilots.json) has per-direction replay totals, revisions and archive digests. Each row used seed 32001 and rotation 0. Both warm trials used WebSocket, matched two gateway identifiers and checked both histories after reopening. They used different builds and neither trace contained DNS, so these observations cannot isolate the effect of portal settings or heartbeat changes.

| GitHub run | Impaired | Change | Display seconds | Receipt seconds |
|---|---|---|---|---|
| [52196773535](https://github.com/shahroodazerov-stack/video-call/actions/runs/52196773535) | A cold | Omit redundant test root from chain | First commit timeout | Missing |
| [52198450123](https://github.com/shahroodazerov-stack/video-call/actions/runs/52198450123) | A cold | Smaller TCP segments on constrained retry | First commit timeout | Missing |
| [52200393845](https://github.com/shahroodazerov-stack/video-call/actions/runs/52200393845) | B warm | OS portal probes disabled before provisioning | 23.421, 93.123 | 29.938, 153.660 |
| [52200831162](https://github.com/shahroodazerov-stack/video-call/actions/runs/52200831162) | B warm | Ordinary system networking and bounded idle probe | 23.566, 101.321 | 82.206, 136.631 |

Both cold trials timed out at the shared 20-minute deadline with no matching mailbox marker. The second trace included 576-byte packets on retry. Transmitting smaller segments alone did not recover the session. Separate [checkpoint measurements](NOTE-CHECKPOINTS.md) describe the voice-note recovery tests. [Full regressions](https://github.com/shahroodazerov-stack/video-call/actions/runs/52200682949) passed at 198714c and [module checks](https://github.com/shahroodazerov-stack/video-call/actions/runs/52201615941) passed at 0f3fcd2. Later builds require separate verification.

### Cold setup and short contacts

[Cold A](https://github.com/shahroodazerov-stack/video-call/actions/runs/52201615959) on 0f3fcd2 timed out on the first commit after 423 gateway TCP packets. The one-flight rustls client compatibility test did not predict Android delivery. [Cold B](https://github.com/shahroodazerov-stack/video-call/actions/runs/52202451271) on 8e5daeb reached the mailbox in 974 ms, but also missed the first commit. Across both clients the disposable gateway observer counted 33 accepted sockets, seven parsed ClientHellos, four extended deadlines, three completed negotiations, two first request headers and 30 handshake failures. The markers carry no endpoint identity.

The [four companion assignments](https://github.com/shahroodazerov-stack/video-call/actions/runs/52203749688) used identical binaries from daccb4f, impaired A, seed 32001 and two assigned items each. See the [per-window measurements](contact-daccb4f.json). IP throughput includes operating-system DNS. The contact counts below are for observed mailbox or recipient commit progress.

| Profile | Start | Result |
|---|---|---|
| Clean320 | Warm | Both displayed in 28.998 and 48.904 seconds. Confirmations took 39.795 and 157.125 seconds. Both reopened. |
| Clean320 | Cold | Invalid trace. Kernel queue closed with no completed duration. No matching commit recorded. |
| Short | Warm | 0 of 2 windows made message progress. Both passed some IP bytes. |
| Short | Cold | 0 of 4 windows made message progress. Only the first two passed any IP bytes. |

Short uses 15 seconds online and 300 seconds offline. A single packet arriving at the start needs 25 ms per IP byte plus 2.5 seconds of propagation. At 500 bytes it reaches the exact blackout boundary and is discarded. At most 499 bytes can arrive in that window even before random loss. A complete 839-byte gateway IP packet seen on Clean320 would require 23.475 seconds including propagation. Neither short run produced enough evidence for a recipient receipt.

### Extended warm diagnostics and passive sensing

The [ledger](transport-pilots.json) includes three later 32-item attempts. Each failed with missing items counted as infinite latency. No attempt reached the final receipt and reopen audit. The rows come from separate builds.

| Run | Impaired | Portal probes | Submitted | Matched displays | First missing commit |
|---|---|---|---:|---:|---:|
| [52202919457](https://github.com/shahroodazerov-stack/video-call/actions/runs/52202919457) | A | Disabled | 7 | 6 | 7 |
| [52203749664](https://github.com/shahroodazerov-stack/video-call/actions/runs/52203749664) | A | Normal | 6 | 5 | 6 |
| [52203619173](https://github.com/shahroodazerov-stack/video-call/actions/runs/52203619173) | B | Normal | 5 | 4 | 5 |

Each impaired session reported a heartbeat failure after 17 to 21 minutes. The first check-in displayed after 191.774, 207.981 and 327.931 seconds respectively, each above the 180-second check-in limit. A [cold retry](https://github.com/shahroodazerov-stack/video-call/actions/runs/52205619669) with no independent registered-session health probe recorded 234 gateway TCP packets and no first mailbox match. Five extended handshakes failed.

[Android offline speech](offline-android.md) passed locally. The [healthy candidate](https://github.com/shahroodazerov-stack/video-call/actions/runs/52208483495) failed the network switch assertion. A fresh picture arrived while the call still reported RECONNECTING. The other side timed out waiting for the unmute. All other reported stages passed.

## Recovery and handover

[Five recovery diagnostics](recovery-d7a67c4.json) ran on d7a67c4. Warm A failed the healthy read precondition before shaping and has no valid latency sample. Warm B showed its first item in 23.357 s, then lost connectivity and missed item two. Neither cold pair recorded a first display. The healthy sender in cold B reached the gateway in 777 ms. The backlog test recorded zero texts at 30 minutes and timed out checking the attachment after restoration. That build did not independently observe download progress.

In the [transport ledger](transport-pilots.json), cold A run 52210040597 saw 213 gateway TCP packets. One negotiation took about 517 s and no scored mailbox event matched. Cold B run 52213285627 reached the gateway in 714 ms but never showed the message. Wi-Fi-only warm B run 52212302332 recorded zero DNS packets and 287 gateway TCP packets. Five of 32 scheduled items displayed in 25.515, 144.762, 68.447, 76.642 and 277.074 seconds. The check-in exceeded its deadline. The relay reconnected around 1,101 s after a wake failure around 911 s, but the sixth display still missed 600 s. Missing items remain infinite. No result here qualifies.

The [controlled comparison](https://github.com/shahroodazerov-stack/video-call/actions/runs/52211673406) passed on the merged base and failed both candidate switch checks. On dc8b53b, active measurements resume for calls, while registered messaging still uses passive timing. The [healthy suite](https://github.com/shahroodazerov-stack/video-call/actions/runs/52214900544) passed including both switches.

## Cold session establishment

[Cold A 52214378221](https://github.com/shahroodazerov-stack/video-call/actions/runs/52214378221) recorded 215 gateway TCP packets with no matching mailbox event. The final handshake completed at 1,104.8 s. [Cold B 52216871183](https://github.com/shahroodazerov-stack/video-call/actions/runs/52216871183) recorded 201 gateway TCP packets and two other packets. Its first item reached the gateway in 491 ms. Across both clients the gateway recorded four completed negotiations including one resumed at 823.5 s. Only the two early connections supplied request headers. Neither assignment displayed the first item by 1,200 s. The [ledger](transport-pilots.json) includes aggregate setup counters. Both runs predate the push withdrawal cache.

## Warm reconnect

[Warm B 52217037102](https://github.com/shahroodazerov-stack/video-call/actions/runs/52217037102) matched six of 32 displays. The slowest observed text took 533.458 s and the slower check-in took 227.902 s. Item seven reached the gateway in 153 ms but timed out before display. The relay reported a heartbeat timeout at 1,318.108 s. A reconnect started at 1,359.733 s, resumed TLS at about 1,581.8 s and reached the gateway WebSocket handler at 1,649.8 s. The first 302-byte downlink packet at that time was randomly lost. Android entered retry at 1,659.736 s. The trial did not reach the final receipt or reopen checks. The next experiment retains bounded per-operation waits and leaves a larger total allowance for the HTTP response.

## Startup traffic

[Cold B 52218772336](https://github.com/shahroodazerov-stack/video-call/actions/runs/52218772336) showed no first-request push marker. The gateway stored item one in 1.424 s. The impaired device did not display it. A delayed handshake completed at 404.9 s but no subsequent HTTP request completed before timeout.

[Cold A 52219081844](https://github.com/shahroodazerov-stack/video-call/actions/runs/52219081844) tested thin-stream retries before connecting. Both upgrades reached the server. No scored mailbox event matched. The trace included 11,400 gateway TCP packets. The uplink offered 250 packets of 288 bytes per second during seconds 46–59, all during a blackout. This is offered traffic, not delivered throughput. The experiment fails the bounded-retry requirement. The cause is not isolated. Remove the pre-connect retry hint and check subsequent traces before considering this resolved.

## Restart and restoration

[Backlog 52216871120](backlog-52216871120.json) retained the pending messages through force-stop and a 302.237 s outage. Zero of 21 messages appeared by the end of S320. After healthy service returned the sender connected and the outbox drained from 21 to zero. All 21 expected text hashes were present at the ten-minute recovery snapshot. There was no photo or digest. This does not verify ordering, reopened history or duplicate-free reception. A later experiment measures the attachment row separately and changes the WorkManager backoff for uploads from exponential to linear with the same 30 s base. Its effect on recovery and prolonged outages requires measurement.

## Offered traffic during blackouts

The first 17 [transport diagnostics](transport-pilots.json) recorded at most six offered uplink packets in any rolling second. Cold A 52219081844 and [warm A 52220322359](https://github.com/shahroodazerov-stack/video-call/actions/runs/52220322359) reached 252 and 255 respectively with the pre-connect retry hint. These counts include packets dropped immediately. The latter test showed five of 32 messages before item six timed out. Both observed check-ins were under 180 s, but missing items keep the p95 infinite. The first disconnect was at 863.627 s, before the burst at 885 s. The burst cannot explain the original disconnect. The hint was removed at 151cd38. Reports include rolling packet and byte maxima, which need not coincide. The impairment limits and delivery deadlines are unchanged.

## First completed cold diagnostic

[Cold B 52223516630](https://github.com/shahroodazerov-stack/video-call/actions/runs/52223516630) on 4a770ac displayed the first item at 734.235 s and the reply at 920.552 s after arming. Send-to-display took 720.415 s and 185.678 s respectively. Sender receipt latencies were 796.083 s and 239.377 s. The observer matched both mailbox ids and both histories reopened correctly. The two clients together recorded two full handshakes with a retry and one resumption. The impaired client connected around 633.831 s. This is a provisioned account test. Its peak of 256 offered uplink packets in one second disqualifies that revision for bounded retries.

[Warm B 52222482338](https://github.com/shahroodazerov-stack/video-call/actions/runs/52222482338) also retained the hint and peaked at 251 uplink packets in one second. Four of 32 displayed. [Warm A 52224587101](https://github.com/shahroodazerov-stack/video-call/actions/runs/52224587101) on 2b6df76 after removal matched both diagnostic messages in 28.646 and 97.278 s. Both receipts and reopened histories passed. The peak was two uplink packets per second and the relay never reconnected. Neither test substitutes for the scored workload.

## Reconnect after retry rollback

[Cold A 52224012833](https://github.com/shahroodazerov-stack/video-call/actions/runs/52224012833) peaked at three uplink packets in one second, connected at 546.069 s on the client clock and disconnected at 1,020.648 s. No matching mailbox event appeared. [Warm B 52226806309](https://github.com/shahroodazerov-stack/video-call/actions/runs/52226806309) was cancelled before duration finalization. The partial trace in the [reconnect ledger](reconnect-pilots.json) is not eligible for rate verification or reuse. The first four displays included a 442.336 s check-in. Gateway events showed a relay read end around 965 s without an idle or write error. The gateway observes both devices together. These events alone cannot attribute the close to an individual device.

[Full regressions](https://github.com/shahroodazerov-stack/video-call/actions/runs/52226806355) and [focused checks](https://github.com/shahroodazerov-stack/video-call/actions/runs/52226806269) passed on 506f1c3. This revision predates the cursor scheduling experiment.

## Attachment recovery

[Backlog 52224608402](backlog-52224608402.json) recorded a 302.060 s outage. After 1,800 seconds on S320 all 21 text items were missing. On healthy restoration the sender finished uploading and recorded the media message as delivered and read. The snapshot 99.437 seconds after healthy restoration contained all 21 text hashes, and the attachment digest matched. The original timeout prevented the final reopen step. Later runs preserve that failure while checking both histories and the relative order of ordinary messages after verified download.

## Cold B after retry rollback

[52228310687](https://github.com/shahroodazerov-stack/video-call/actions/runs/52228310687) recorded four offered uplink packets at peak in one second. The first display took 627.682 s. The reply missed the shared cold deadline. The gateway recorded an idle expiry at about 973.8 s, followed by a client heartbeat timeout. No final receipt or reopened history audit completed.

## Interrupted transport comparison

[Cold A 52228804933](https://github.com/shahroodazerov-stack/video-call/actions/runs/52228804933) failed before the impaired client could page the mailbox. The [Google APIs trial 52232712752](https://github.com/shahroodazerov-stack/video-call/actions/runs/52232712752) negotiated WebSocket on both endpoints. The first item displayed after 31.206 s. The impaired emulator reported a network transition followed by an offline state and the kernel rejected a queue verdict. This incomplete trace is invalid. The subsequent single-radio comparison retains network validation and DNS.

## Recovery history and control traffic

[Backlog 52232164542](backlog-52232164542.json) failed the urgent and ordinary deadlines. All eight observed connections failed in the impaired interval. The sender retained the queue through process death and 302.217 s offline. Within 36.123 s of returning to healthy service the receiver showed all 21 expected texts and verified the attachment digest. After a fresh instrumentation launch on each side, both histories contained each expected text once and the same relative order for the 20 ordinary texts. The urgent item's position was free. The entire run remains failed.

[Cold A 52233984738](https://github.com/shahroodazerov-stack/video-call/actions/runs/52233984738) missed the first mailbox event. Only the healthy side completed negotiation. [Wi-Fi Google APIs 52235591262](https://github.com/shahroodazerov-stack/video-call/actions/runs/52235591262) failed the conversation accessibility precondition before arming, with a system window active. It contributes no transport sample. [Full regressions 52235708879](https://github.com/shahroodazerov-stack/video-call/actions/runs/52235708879) passed on 4672886. [Software checks 52236995770](https://github.com/shahroodazerov-stack/video-call/actions/runs/52236995770) passed on 14f6dfc, including check-in catalog stability, midnight contact time and one-way mailbox deletion assertions.

## Repeated mailbox events

[Warm A 52235708891](https://github.com/shahroodazerov-stack/video-call/actions/runs/52235708891) showed three of 32 messages. The third appeared in 245.186 s. The gateway observed the same third identifier at 442.460, 624.735, 753.757 and 815.841 s. These are four observer events for a single logical message. The fourth recipient commit timed out. No final reopened audit ran. The [trial ledger](reconnect-pilots.json) reports first gateway times and separate event counts.

## Initial connection and confirmation

[Cold A 52238799100](https://github.com/shahroodazerov-stack/video-call/actions/runs/52238799100) connected on the first attempt about 240 s after client startup. Messages displayed at 404.563 s and 569.295 s. The first receipt took 436.774 s. The second timed out, so reopened histories were not verified. [Warm A 52241260378](https://github.com/shahroodazerov-stack/video-call/actions/runs/52241260378) displayed three texts in 29.093, 90.318 and 493.051 s. The observed mailbox count was three. The driver stalled at the new confirmation dialog for the fourth message. This is a failed workload. In subsequent runs the driver checks the preview against the selected words, confirms it, then requires an identical editable draft. The [focused suite](https://github.com/shahroodazerov-stack/video-call/actions/runs/52241260387) passed before this test driver change.

## Short content costs

[Android module JVM test 52249576919](https://github.com/shahroodazerov-stack/video-call/actions/runs/52249576919) used synthetic samples separate from training, a fixed sender timestamp and the deployed chat_v1 dictionary. CPU values are the median of five 1,000-encode batches after 100 warm-ups on the CI JVM, in current-thread nanoseconds per encode. They exclude serialization, decoding, device energy, encryption, packet overhead and network delay. Byte counts include the one-byte codec/version header in both alternatives. Both decoded exactly, including punctuation, Persian, mixed scripts and emoji.

| Sample | UTF-8 | Protobuf | Raw frame | Existing policy | Raw CPU ns | Policy CPU ns |
|---|---:|---:|---:|---:|---:|---:|
| English | 31 | 40 | 41 | 41 | 181 | 451 |
| Persian | 115 | 124 | 125 | 110 | 161 | 25557 |
| Mixed | 74 | 83 | 84 | 79 | 154 | 21711 |
| Repeated | 104 | 113 | 114 | 49 | 152 | 40274 |
| Irregular | 128 | 138 | 139 | 139 | 156 | 11041 |

The repeated sample accounts for 65 of 85 saved bytes. Five examples are too few to choose a new dictionary. Reproduce with `scripts/gradle_retry.sh :core:network:testDebugUnitTest --tests '*CheckInCodecCostTest'` and read CODEC_COST in the JUnit XML report.

## Check-in driver and cold follow-up

[Warm A 52244923594](https://github.com/shahroodazerov-stack/video-call/actions/runs/52244923594) displayed four of 32 items. The reviewed check-in took 136.630 s. The next send missed gateway acceptance and the session expired after inactivity at 1,034.6 s. [Cold A 52245051313](https://github.com/shahroodazerov-stack/video-call/actions/runs/52245051313) showed one message after 512.037 s. The reply reached the gateway in 566 ms but never displayed before the deadline. See [reconnect diagnostics](reconnect-pilots.json).

## Rate comparison on f19f9c7

[Matrix 52255051708](https://github.com/shahroodazerov-stack/video-call/actions/runs/52255051708) used the same binaries for all four warm emulator pairs. A was impaired. Each assignment sent one English message from A and one Persian reply from B. The figures below are per-message milliseconds from Send. Offered IP bytes include drops, retries and packets still in flight. They are separate from charged serialization time. The [ledger](rates-f19f9c7.json) includes SHA-256 artifact digests, profiles, gateway timings, packet verdicts and independently replayed service times.

| Profile | Display A→B / B→A | Receipt A / B | Offered IP bytes up / down | Reopened both |
|---|---:|---:|---:|---|
| Original2G | 4249 / 2135 | 7423 / 2211 | 2897 / 3010 | Yes |
| Severe | 2607 / 2798 | 30935 / 3430 | 3555 / 4157 | Yes |
| Extreme | 7201 / 13827 | 14207 / 20347 | 3678 / 4059 | Yes |
| Experimental | 348863 / missing | missing / missing | 3399 / 11631 | No |

At 32 bit/s the gateway saw both messages, the second in 413 ms. The impaired phone did not display that reply within 600 seconds. The downlink overflow dropped 3902 IP bytes. These are short diagnostics. None contributes to S320. Reproduce by setting mode to `rate-diagnostic` and parent to the current feature tip in the matrix request, then committing the request.

## Open

No candidate meets the software gate. Re-run the entire matrix with new holdouts after transport recovery, verify both reopened histories, and retain all cold, backlog, privacy, companion and release evidence.

## Integrated diagnostics after the paired pass

The [per-run ledger](integrated-trials.json) retains the candidate revision, run identity, artifact hash, replayed IP accounting and available timing data. A missing time is a failure for acceptance. An error during replay invalidates the run even if some data reached the peer.

| GitHub Actions run | Change | Observations |
|---|---|---|
| 52380519808 | Conditional gateway probes | Warm 0 passed with 32 confirmations. Warm 4 displayed 29. Neither cold role finished. Urgent arrived in 217.702 s, 4/20 ordinary texts arrived in time and both histories and media passed after recovery. |
| 52386171741 | Reused TCP probe | All 20 ordinary texts displayed at 1052.919 s. The urgent check-in missed its deadline. Both cold roles failed. |
| 52387732617 | Paced relay writes | Urgent took 873.254 s. No ordinary deliveries within 1800 s. |
| 52392411123 | 480-byte TCP MSS | Cold 0 and 4 displayed 0 and 1 respectively. Urgent took 809.215 s and the attachment check did not finish. |
| 52392772880 | Hybrid TLS startup | Both cold roles and backlog failed. The firewall and NFQUEUE packet counts disagreed. Reject all three. |
| 52389015606 | Third full matrix, earlier TLS implementation | Rotations 1, 2 and 3 displayed 9, 2 and 24 out of 32 respectively. This already rules out qualification. Remaining assignments are separate measurements. |

Both cold traces on c92c589 had extra outbound IP headers. For role 0 the queue saw 132 packets and 35,833 bytes against 120 and 35,353 at the firewall. For role 4 the counts were 130 and 36,458 against 111 and 35,698. The difference is 40 bytes per extra packet. This is consistent with segmentation and does not establish valid boundary accounting. Retain the original equality check.

The opt-in client on c92c589 negotiated X25519MLKEM768 with the host fixture. Release packaging in 52392772917 passed with a 23.25 MB arm64 split APK signed for testing. Its healthy job failed during emulator image installation. The retry in 52398679500 passed packaging and reached the Android tests. Neither packaging result establishes delivery performance.
