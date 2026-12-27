# S320 control

GitHub main f44409cc0233ac4a90f25edcc29d91a4929e07ea (2026-12-27T11:48:31Z), merge of #79. Fresh feature branch via GitHub, no local checkout. No workflow runs returned for this SHA. All rows are inspection only. Historical test reports in PHASE_LEDGER.md and docs/HANDOFF.md are not reruns. No control binary or device timings yet.

| PR | Integrated source or ledger reference | Phases | Required control and candidate regression |
|---|---|---|---|
|[#47](https://github.com/shahroodazerov-stack/video-call/pull/47)|server/net.rs 30 s header timeout, core/http.rs BODY_IDLE 60 s|1–3|a_stalled_body_is_an_error and progressing body|
|[#50](https://github.com/shahroodazerov-stack/video-call/pull/50)|PendingMediaReleaser, ScheduledSendScheduler|3,7|last attachment and due dispatch across crash|
|[#52](https://github.com/shahroodazerov-stack/video-call/pull/52)|netguard.rs, handlers.rs|2,7|recovery and outbound destination policy|
|[#55](https://github.com/shahroodazerov-stack/video-call/pull/55)|PresenceRepository, relay/session.rs|2,3|typing fanout and offline wakeups|
|[#61](https://github.com/shahroodazerov-stack/video-call/pull/61)|PhoneAuthViewModel|2,7|back during signup and committed verification|
|[#73](https://github.com/shahroodazerov-stack/video-call/pull/73)|auth/store|3,7|number change, stale queued destination|
|[#74](https://github.com/shahroodazerov-stack/video-call/pull/74)|BlockList, GroupAddPolicy|3–7|linked block before receipt or group add|
|[#75](https://github.com/shahroodazerov-stack/video-call/pull/75)|LocalOperations, OutboxProcessor|3,7|unsent delete and edit during retry|
|[#76](https://github.com/shahroodazerov-stack/video-call/pull/76)|aether_wire.proto presence fanout 5 and self sync block 8|1–8|wire compatibility and grouped tests above|
|[#77](https://github.com/shahroodazerov-stack/video-call/pull/77)|ChatDao, HistoryTransfer, VoiceNoteRecorderController, ActiveRttProber|2–7|backup limits, unread, preview, long chat, stories, notifications, albums, failed sends, cleanup, foreground probes and linked history|
|[#78](https://github.com/shahroodazerov-stack/video-call/pull/78)|LiveKitGroupCall RGC02 and call controls|2,5,7|mute, camera, routes, rejoin, ring and removed member key exclusion|
|[#79](https://github.com/shahroodazerov-stack/video-call/pull/79)|PHASE_LEDGER.md and docs/HANDOFF.md|8|retain history, exclude standalone patches|
