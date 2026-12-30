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

`--trials 'WebRTC-X/Enabled/'` adds field trials to those of the app.

## In a group

    node tools/weaklink/group.js --chrome <chrome-headless-shell> --speech speech.wav --client <livekit-client.umd.js> \
      --server ws://127.0.0.1:7880 --udp <the server's udp_port> --key <key> --secret <secret> scenario.json

A scenario has the same `voice` and `link`, plus `talkers` (how many others speak to the slow phone) and `red`.
