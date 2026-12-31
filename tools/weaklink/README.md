# weaklink

Measures what a call costs on the wire and how it survives a slow link, without phones. Two headless Chrome 125 pages
(libwebrtc branch 6422, the release that the app ships) call each other, or join a real LiveKit room, through a small UDP
shaper in Node that limits rate, delays, queues and drops packets. Sizes count IP and UDP headers. The 30 bytes that frame
encryption adds to each frame are emulated between two phones, and are **not** in the group numbers.

What it is not: a phone, a radio, or the app itself. It shows what the settings do, not what a certain phone does on a certain
network. The app's own code is covered by the unit tests and by `scripts/run_two_phones.sh`.

## Between two phones

    npx @puppeteer/browsers install chrome-headless-shell@125.0.6422.141
    espeak-ng -w speech.wav "Any long text, spoken without pauses"   # resample to 48 kHz
    node tools/weaklink/measure.js --chrome <chrome-headless-shell> --speech speech.wav [scenario.json ...]

Without a file it runs `scenarios.json`, all levels of voice and the two smallest pictures, in about a minute. `playwright`
has to be resolvable. One JSON line per scenario:

| Field | Meaning |
|---|---|
| `offeredKbps`, `carriedKbps` | what the slow phone sent, and what the link let through |
| `dropped` | share of packets lost, to the queue or at random |
| `concealed` | share of the voice that the other phone had to make up: above 3 to 5 % it is heard |
| `fps`, `height`, `frozenS` | the picture that arrived |

`--trials 'WebRTC-X/Enabled/'` adds field trials to those of the app (`options.js`).

## Long calls that adjust themselves

    node tools/weaklink/long.js --chrome <chrome-headless-shell> --speech speech.wav --classpath <classes> --minutes 20 --log <dir>

Here nothing is fixed: once a second the numbers of both peers go to the app's own `VoiceTuner`, `AudioFirstDegradationFsm` and
`VideoLadder` (through `WeakLinkBrain` in the tests of `:core:webrtc`), and what they decide is applied as `WebRtcPeerSession`
does it. The classpath is `core/webrtc/build/tmp/kotlin-classes/debug`, `.../debugUnitTest` and the Kotlin standard library,
after `./gradlew :core:webrtc:compileDebugUnitTestKotlin`. The calls of `long.json` run at the same time, so the computer needs
cores to spare. For each side of a call:

| Field | Meaning |
|---|---|
| `madeUpFirst20s`, `madeUp` | percent of the voice that was made up in the first 20 seconds, and after them |
| `badSeconds` | seconds after the first 20 in which more than a tenth was made up |
| `notConnected` | seconds in which the connection was gone |
| `levels`, `red`, `videoSwitches`, `sizes` | how often the voice, its repetition, the picture as a whole and its size changed |
| `longestStillS`, `fps` | the longest time without a new picture, and the pictures per second |

The seconds of an `outage` and the 10 after it are left out, except in `notConnected`. `--log` keeps every second as JSON.

## In a group

    node tools/weaklink/group.js --chrome <chrome-headless-shell> --speech speech.wav --client <livekit-client.umd.js> \
      --server ws://127.0.0.1:7880 --udp <the server's udp_port> --key <key> --secret <secret> scenario.json

A scenario has the same `voice` and `link`, plus `talkers` (how many others speak to the slow phone) and `red`.

With `"video": {"max": 28000, "fps": 7, "adjusts": true}` everybody has a camera, and with `--classpath` (see above) the app's own
`GroupVoice` decides every second for the slow phone, as `LiveKitGroupCall` does it. Start the server with the settings of
`backend/livekit/livekit.yaml`. `--log <dir>` keeps every second as JSON.

| Field | Meaning |
|---|---|
| `upKbps`, `downKbps`, `droppedUp`, `droppedDown` | what the slow link carried, and the packets it lost |
| `gapsHeardFromSlowPhone`, `gapsHeardOnSlowPhone` | share of each voice that was made up |
| `seenFromSlowPhone`, `seenOnSlowPhone` | pictures per second, the longest time without one, and the last height |

The slow phone shows whoever speaks, so with several people the pictures of one of them stop while another is shown. Run one long call at
a time: a computer that is short of cores pauses the pages, and that looks like a bad link in all calls in the same second.
