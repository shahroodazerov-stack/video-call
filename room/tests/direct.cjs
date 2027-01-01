const w = require("@roamhq/wrtc"),
    vm = require("node:vm"),
    fs = require("node:fs"),
    assert = require("node:assert/strict");
const src = fs.readFileSync(
    require("node:path").resolve(
        __dirname,
        "../../app/src/main/assets/room/calls.js",
    ),
    "utf8",
);
if (!w.RTCSessionDescription.prototype.toJSON)
    w.RTCSessionDescription.prototype.toJSON = function () {
        return { type: this.type, sdp: this.sdp };
    };
if (!w.RTCIceCandidate.prototype.toJSON)
    w.RTCIceCandidate.prototype.toJSON = function () {
        return {
            candidate: this.candidate,
            sdpMid: this.sdpMid,
            sdpMLineIndex: this.sdpMLineIndex,
        };
    };
const wait = (n) => new Promise((done) => setTimeout(done, n));
const ctxs = [];
const sources = [],
    timers = [];
function participant(id) {
    const elements = {};
    const audio = new w.nonstandard.RTCAudioSource(),
        video = new w.nonstandard.RTCVideoSource();
    const stream = new w.MediaStream([
        audio.createTrack(),
        video.createTrack(),
    ]);
    sources.push(stream);
    const $ = (name) =>
        elements[name] ??
        (elements[name] = {
            hidden: false,
            checked: true,
            classList: { add() {}, remove() {}, toggle() {} },
            play: async () => {},
            style: {},
            removeAttribute() {},
        });
    const pcm = new Int16Array(480);
    timers.push(
        setInterval(() => {
            for (let i = 0; i < pcm.length; i++)
                pcm[i] = Math.floor(200 * Math.random());
            audio.onData({
                samples: pcm,
                sampleRate: 48000,
                bitsPerSample: 16,
                channelCount: 1,
                numberOfFrames: 480,
            });
        }, 10),
    );
    const data = Buffer.alloc((160 * 120 * 3) / 2, 127);
    let frame = 0;
    timers.push(
        setInterval(() => {
            data.fill(40 + (frame++ % 160), 0, 160 * 120);
            video.onFrame({ width: 160, height: 120, data });
        }, 150),
    );
    const context = vm.createContext({
        $,
        RTCPeerConnection: class extends w.RTCPeerConnection {
            constructor(c) {
                super({ ...c, iceServers: [] });
            }
        },
        MediaStream: w.MediaStream,
        console,
        window: { addEventListener() {} },
        navigator: { mediaDevices: { getUserMedia: async () => stream } },
        native: null,
        call: null,
        fa: String,
        wait,
        setTimeout,
        setInterval,
        clearTimeout,
        clearInterval,
        avatar() {},
        kick() {},
        pumpSignals() {},
        randomHex: () => require("crypto").randomBytes(12).toString("hex"),
        toast: console.log,
        write() {},
        read: () => [],
        profile: { id },
        signalQueue: [],
        sendSignal(c, kind, extra = {}) {
            setTimeout(() => {
                ctxs[1 - id]
                    .onSignal(
                        { id, name: "A", online: true },
                        { cid: c.id, kind, ...extra },
                    )
                    .catch((e) => console.error("signal", e.message));
            }, 5);
        },
        fetch: () => {
            throw new Error("Unexpected relay");
        },
    });
    vm.runInContext(src, context);
    ctxs.push(context);
    context.answer = () => elements.answer.onclick();
    return context;
}
(async () => {
    const a = participant(0),
        b = participant(1);
    await a.dial({ id: 1, name: "B", online: true }, true);
    await wait(100);
    assert(b.call);
    await b.answer();
    await wait(4500);
    for (const c of ctxs) {
        const pc = c.call.pc;
        console.log(
            "mode",
            c.call.mode,
            "ICE",
            pc.iceConnectionState,
            "camera",
            c.call.remote.getVideoTracks().length,
        );
        const stats = await pc.getStats(),
            inbound = [...stats.values()].filter(
                (s) => s.type === "inbound-rtp",
            );
        console.log(
            inbound.map((s) => ({
                kind: s.kind,
                mediaType: s.mediaType,
                packets: s.packetsReceived,
                bytes: s.bytesReceived,
                frames: s.framesDecoded,
            })),
        );
        assert.equal(c.call.mode, "direct");
        assert(
            inbound.length >= 2 && inbound.every((s) => s.packetsReceived > 0),
        );
        assert(inbound.some((s) => s.framesDecoded > 0));
    }
    console.log(
        "PASS. Both local peers received audio packets and decoded video frames.",
    );
})()
    .catch((e) => {
        console.error(e);
        process.exitCode = 1;
    })
    .finally(async () => {
        for (const t of timers) clearInterval(t);
        for (const ctx of ctxs) {
            if (ctx.call) ctx.stopCall(false);
        }
        for (const media of sources)
            for (const track of media.getTracks()) track.stop();
        await wait(200);
        process.exit(process.exitCode || 0);
    });
