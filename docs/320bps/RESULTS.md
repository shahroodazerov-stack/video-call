# Software results

No software certification. Of the 256 required observations, zero are qualified. Delivery rate, p95, IP bytes per delivered item, receipt latency and recovery remain unknown.

## Measured

[Baseline run](https://github.com/shahroodazerov-stack/video-call/actions/runs/52143858368) checked out main f44409cc0233ac4a90f25edcc29d91a4929e07ea. The two API 34 emulators completed the original stages, including text with read ticks, voice and video, muted weak-link video, network changes, adding a person, offline arrival, backup, restore, groups, photo and linked history. This control did not use S320. TextFrameWireSizeTest measured 160–190 bytes, median 174, and 407 bytes per five-message burst. Those are frame sizes before IP overhead.

[Candidate core run](https://github.com/shahroodazerov-stack/video-call/actions/runs/52145494940) passed all 23 Rust core tests including progressing and stalled bodies. Gradle verified 79 module edges. Android instrumentation compilation failed because the test used a ULID object instead of the stored sender string. [Correction](https://github.com/shahroodazerov-stack/video-call/commit/1ea4c3710cbf1d1b9803fc5777b36228d79cdcfc) updated the comparison and map key.

[Speech controls](https://github.com/shahroodazerov-stack/video-call/actions/runs/52146322191) passed three Android ABI builds, shared-library checks, host JNI bounds tests and model archive validation. The first run failed in Java source launch mode. The rerun compiled the package first. No model was executed by this test.

Ten seconds of synthetic English at 8 kHz produced 1,000 bytes of 700C, 1,750 of 1300 and 6,736 of Ogg Opus. All three decoded to 80,000 mono PCM samples. Codec 2 counts use raw byte-aligned frames. Opus includes its container. The Android low-rate file adds six bytes before encryption. No listener ratings or delivery claims follow from these counts.

Wall timer calibration emitted both 400-byte packets after 12.5 seconds and both following 1,200-byte packets after 42.5 seconds. Maximum lateness was 3.694 ms. Only the user-space clock was tested. See [run index](runs.json) for raw nanosecond observations, recorded as direction, IP size, due and observed time.

## Open

The diagnostic has to prove that the emulator kernel supports the adapter, routes all IP traffic through it, and delivers real UI messages. Timer self-tests cannot qualify the route. The same revision must then pass the complete matrix, companion runs and release checks. Keep every failed run in the index.
