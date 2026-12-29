# Ciphertext upload checkpoints

The [Rust route test](https://github.com/shahroodazerov-stack/video-call/actions/runs/52200492151) passed for a synthetic 5,003-byte object at all four sizes. That job then failed formatting, corrected here. The test requests a signed URL before each PATCH, requires 409 incomplete, and downloads and compares all bytes after the final PATCH. It also checks that only four final blobs remain. The [storage tests](https://github.com/shahroodazerov-stack/video-call/actions/runs/52200249449) reopen the blob store at each prefix and test conflicts and digest rejection.

Only encrypted low-rate notes on a constrained path request v1. The client sends the whole-object SHA-256 and requires explicit negotiation on HEAD. The owner can see the staged prefix. Ordinary tus clients see zero committed bytes until completion. Each PATCH has a part checksum. The server checks the reassembled digest before writing a normal media chunk. The recipient still needs its original authenticated media pointer, manifest and decryption checks. The server has no plaintext key. An older server can receive a regular small PATCH or larger objects wait for a better link.

## Host request comparison

Run `python3 tools/320bps/test_note_cost.py` with CPython 3. The fixture serializes one HEAD and all PATCH requests to a counting sink using HTTP/1.1. Data sizes correspond to 10 and 60 seconds at 100 or 175 bytes/s plus six framing and 16 authentication bytes. The cut column gives the worst added bytes across a single interruption immediately before each possible body byte, followed by one new HEAD and replay from the last completed boundary.

| Object bytes | Part bytes | PATCH count | Request bytes | Largest PATCH | Worst added bytes |
|---:|---:|---:|---:|---:|---:|
| 1022 | 256 | 4 | 2883 | 664 | 894 |
| 1022 | 512 | 2 | 2067 | 918 | 1148 |
| 1022 | 1024 | 1 | 1660 | 1429 | 1659 |
| 1022 | 4096 | 1 | 1660 | 1429 | 1659 |
| 1022 | whole | 1 | 1442 | 1311 | 1441 |
| 1772 | 256 | 7 | 4860 | 665 | 895 |
| 1772 | 512 | 4 | 3635 | 921 | 1151 |
| 1772 | 1024 | 2 | 2819 | 1431 | 1661 |
| 1772 | 4096 | 1 | 2410 | 2179 | 2409 |
| 1772 | whole | 1 | 2192 | 2061 | 2191 |
| 6022 | 256 | 24 | 16063 | 665 | 895 |
| 6022 | 512 | 12 | 11157 | 921 | 1151 |
| 6022 | 1024 | 6 | 8709 | 1434 | 1664 |
| 6022 | 4096 | 2 | 7070 | 4503 | 4733 |
| 6022 | whole | 1 | 6442 | 6311 | 6441 |
| 10522 | 256 | 42 | 27926 | 666 | 896 |
| 10522 | 512 | 21 | 19339 | 921 | 1151 |
| 10522 | 1024 | 11 | 15260 | 1434 | 1664 |
| 10522 | 4096 | 3 | 11980 | 4506 | 4736 |
| 10522 | whole | 1 | 10943 | 10812 | 10942 |

The 512-byte candidate keeps each synthetic PATCH under 1 KiB with fewer headers than 256. It trades extra requests for a shorter wait to yield to queued text. Whole uploads use the fewest bytes without interruption. No claim of an optimum. This excludes session creation, the Android ledger HEAD, credentials, responses, TLS, IP and retransmissions. These are fixture sizes only. Paired Android interruption, playback, mixed versions and intelligibility remain unverified.
