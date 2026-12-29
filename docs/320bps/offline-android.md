# Android offline voice and transcription

[Run 52209923132](https://github.com/shahroodazerov-stack/video-call/actions/runs/52209923132) passed at 1dca398a89b41c5d95019e738ff289fa718a180a on a disposable API 34 x86_64 emulator. The workflow preloaded checksum-verified models and synthetic Ogg fixtures. It disabled Wi-Fi and cellular and enabled airplane mode. The instrumented process checked for no active network before processing and after each recognition. No personal recordings were used.

The app encoded and decoded both modes on each clip, rejected truncated input and waited for the production AudioTrack playback head to reach the end. The debug-only codec was built from pinned upstream source. LOW uses 700C and HIGH uses 1300. Sizes are complete local encoded files before media encryption. Samples are mono at 8 kHz. CPU is process-wide elapsed CPU time, wall and play durations use the monotonic clock. PSS is a process snapshot after recognition, not a peak or a model allocation.

```text
en-quiet LOW bytes=446 samples=35047 cpuMs=279 wallMs=183 playMs=4347
en-quiet HIGH bytes=776 samples=35047 cpuMs=103 wallMs=132 playMs=4439
en-quiet ASR ref=12 words=11 edits=5 cpuMs=1551 wallMs=1566 pssKiB=427234
en-noise LOW bytes=446 samples=34894 cpuMs=89 wallMs=111 playMs=4389
en-noise HIGH bytes=776 samples=34894 cpuMs=88 wallMs=121 playMs=4388
en-noise ASR ref=12 words=10 edits=5 cpuMs=1494 wallMs=1536 pssKiB=430683
fa-quiet LOW bytes=514 samples=40386 cpuMs=111 wallMs=146 playMs=5095
fa-quiet HIGH bytes=895 samples=40386 cpuMs=127 wallMs=159 playMs=5095
fa-quiet ASR ref=9 words=8 edits=2 cpuMs=1577 wallMs=1578 pssKiB=484693
fa-noise LOW bytes=510 samples=40267 cpuMs=81 wallMs=103 playMs=5093
fa-noise HIGH bytes=888 samples=40267 cpuMs=103 wallMs=132 playMs=5043
fa-noise ASR ref=9 words=9 edits=5 cpuMs=1293 wallMs=1346 pssKiB=492750
```

Word edit counts use whitespace tokenization and the synthetic reference. English had five edits in 12 words in each variant. Persian had two edits in nine words in quiet and five in nine with noise. The noise variant also changed the synthetic voice. These four samples cannot isolate a noise effect or predict human intelligibility. The transcript must remain editable and require review.

This establishes local operation only. The run did not demonstrate network delivery, audible quality, human understanding, production model installation, battery impact, release licensing or correction through the composer.

## Repeat on 369d60b

[Offline Android 52254014731](https://github.com/shahroodazerov-stack/video-call/actions/runs/52254014731) passed on the disposable API 34 emulator. Word-level edit distance was 5/12 for English quiet, 7/12 for English with the alternate voice and noise, 2/9 for Persian quiet and 4/9 for Persian with the alternate voice and noise. ASR wall times in that order were 1288, 1245, 1212 and 879 ms. The app process reported 428266 to 491242 KiB PSS at sampling. These are samples, not peak model memory. Retain both runs. Recognition varied across repetitions.

## Reviewed delivery

[Paired diagnostic 52254014722](https://github.com/shahroodazerov-stack/video-call/actions/runs/52254014722) on 369d60b used two Android emulators, synthetic quiet clips and the Rust gateway. Each sender transcribed locally with no active network, using a pinned model. The test took that nonempty hypothesis into the chat composer, replaced it with a predetermined correction and sent only the corrected text. The controller checked the approved draft before Send and checked the recipient independently. This covers an automated edit, not a person's review of meaning or the entire recording UI.

| Sender | Language | Gateway ms | Exact display ms | Sender confirmation ms |
|---|---|---:|---:|---:|
| Impaired A | English | 26225 | 28020 | 38747 |
| Healthy B | Persian | 378 | 93300 | 198893 |

Two corrections, two matching mailbox IDs, two exact displays, two confirmations and two reopened histories passed. Independent S320 replay counted 42 uplink and 65 downlink packets. The [diagnostic ledger](reconnect-pilots.json) records the artifact digest and verdict totals. These two fixed synthetic corrections cannot count toward the randomized 32-message workload.
