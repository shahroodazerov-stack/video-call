// Real client scripts, real Worker and local SQLite. No requests to a published room.
const http = require("node:http");
const { DatabaseSync } = require("node:sqlite");
const { chromium } = require("playwright");
const fs = require("node:fs");
const path = require("node:path");
const assert = require("node:assert/strict");
const { randomBytes, randomInt } = require("node:crypto");
const rate = Number(process.argv[2] || 24);
const video = process.argv[3] !== "voice";
const root = path.resolve(__dirname, "../../app/src/main/assets/room");
const migrations = path.resolve(__dirname, "../server/drizzle");
const sql = new DatabaseSync(":memory:");
for (const file of fs
    .readdirSync(migrations)
    .filter((f) => f.endsWith(".sql"))
    .sort())
    sql.exec(fs.readFileSync(path.join(migrations, file), "utf8"));
class Query {
    constructor(s) {
        this.stmt = sql.prepare(s);
        this.args = [];
    }
    bind(...args) {
        this.args = args;
        return this;
    }
    async run() {
        return this.stmt.run(...this.args);
    }
    async all() {
        return { results: this.stmt.all(...this.args) };
    }
    async first() {
        return this.stmt.get(...this.args) ?? null;
    }
}
const DB = {
    prepare: (s) => new Query(s),
    batch: (queries) => Promise.all(queries.map((q) => q.all())),
};
const env = {
    ROOM_CODE: String(randomInt(100000, 999999)),
    ROOM_PASSWORD: String(randomInt(1000000, 9999999)),
    HOST_KEY: randomBytes(32).toString("hex"),
    DB,
};
const delay = (ms) => new Promise((done) => setTimeout(done, ms));
const conditions = {
    offline: false,
    latency: 500,
    downloadThroughput: rate * 125,
    uploadThroughput: rate * 125,
    connectionType: "cellular2g",
};
const worker = import("../server/worker/index.js");
let host;
const server = http.createServer(async (req, res) => {
    if (req.method !== "POST" || req.url !== "/r") {
        res.writeHead(404);
        res.end();
        return;
    }
    try {
        let body = "";
        for await (const chunk of req) body += chunk;
        const request = new Request(host + "/r", {
            method: "POST",
            body,
            headers: { Origin: host },
        });
        const r = await (
            await worker
        ).default.fetch(request, env, {
            waitUntil(p) {
                p.catch((e) => console.error(e.message));
            },
        });
        res.writeHead(r.status, {
            "Content-Type": "application/json",
            "Cache-Control": "no-store",
        });
        res.end(await r.text());
    } catch (e) {
        console.error(e);
        res.writeHead(500);
        res.end("{}");
    }
});
async function participant(browser, name) {
    const context = await browser.newContext({
        viewport: { width: 390, height: 820 },
        isMobile: true,
        hasTouch: true,
        permissions: ["camera", "microphone"],
        locale: "fa-IR",
    });
    await context.addInitScript(() => {
        // Reproduce a network on which no peer path is available.
        window.RTCPeerConnection = class {
            constructor() {
                throw new Error("No direct path");
            }
        };
    });
    const page = await context.newPage();
    page.on("pageerror", (e) => console.error(e.message));
    await page.route(host + "/app/*", async (route) => {
        const f = path.basename(new URL(route.request().url()).pathname);
        const mime = {
            js: "application/javascript",
            wasm: "application/wasm",
            css: "text/css",
            html: "text/html",
        }[f.split(".").pop()];
        if (!mime || !fs.existsSync(path.join(root, f))) return route.abort();
        await route.fulfill({
            path: path.join(root, f),
            contentType: mime,
            headers: {
                "Content-Security-Policy":
                    "default-src 'none'; script-src 'self' 'wasm-unsafe-eval'; style-src 'self' 'unsafe-inline'; img-src 'self' blob: data:; media-src 'self' blob:; connect-src 'self'; object-src 'none'; frame-src 'none'; base-uri 'none'; form-action 'none'",
            },
        });
    });
    await page.goto(host + "/app/index.html");
    await page.evaluate(() => {
        const { port1, port2 } = new MessageChannel();
        window.received = port1;
        port1.onmessage = ({ data }) => {
            const [kind, value] = JSON.parse(data);
            if (kind === "state") window.observed = value;
            if (kind === "call") window.activeCall = value;
        };
        window.postMessage("room-ui", location.origin, [port2]);
    });
    const net = await context.newCDPSession(page);
    await net.send("Network.enable");
    await net.send("Network.emulateNetworkConditions", conditions);
    await page.waitForFunction(() => window.observed?.ready);
    for (const [step, value] of [
        env.ROOM_CODE,
        env.ROOM_PASSWORD,
        name,
    ].entries()) {
        await page.waitForFunction((index) => observed.step === index, step);
        await page.evaluate((s) => window.act("join", s), value);
    }
    await page.waitForFunction(() => observed.id > 0);
    return { page, net, id: await page.evaluate(() => observed.id) };
}
async function stats(p) {
    return p.page.evaluate(() => ({
        frames: call?.frames,
        picture: !!call?.gotImage,
        connected: !!call?.connected,
        cid: call?.id,
    }));
}
async function run() {
    const browser = await chromium.launch({
        executablePath: process.env.CHROMIUM || undefined,
        headless: true,
        args: [
            "--use-fake-device-for-media-stream",
            "--use-fake-ui-for-media-stream",
            "--autoplay-policy=no-user-gesture-required",
        ],
    });
    try {
        await new Promise((done) => server.listen(0, "127.0.0.1", done));
        host = "http://127.0.0.1:" + server.address().port;
        const a = await participant(browser, "یک"),
            b = await participant(browser, "دو");
        const both = [a, b];
        for (const [i, p] of both.entries()) {
            const peer = both[1 - i].id;
            await p.page.waitForFunction((id) => !!member(id), peer);
            await p.page.evaluate((id) => {
                window.act("chat", String(id));
                window.act("low", "");
            }, peer);
        }
        await a.page.evaluate(() => window.act("send", "سلام"));
        await b.page.waitForFunction(() =>
            observed.messages?.some((m) => m.text === "سلام"),
        );
        assert(
            !sql
                .prepare("SELECT body FROM events WHERE type=0")
                .get()
                .body.includes("سلام"),
        );
        await a.page.evaluate(
            (kind) => window.act(kind, ""),
            video ? "cam" : "voice",
        );
        await b.page.waitForFunction(() => observed.call?.incoming);
        await b.page.evaluate(() => window.act("answer", ""));
        await Promise.all(
            both.map((p) => p.page.waitForFunction(() => call?.connected)),
        );
        await delay(14000);
        const before = await Promise.all(both.map(stats));
        console.log("Connected at", rate, "kbps per direction, 500 ms", before);
        assert(
            before.every(
                (c) => c.frames > 30 && c.connected && (!video || c.picture),
            ),
        );
        assert.equal(before[0].cid, before[1].cid);
        await a.net.send("Network.emulateNetworkConditions", {
            ...conditions,
            offline: true,
        });
        await delay(7600);
        await a.net.send("Network.emulateNetworkConditions", conditions);
        await delay(11000);
        const after = await Promise.all(both.map(stats));
        console.log("After 7.6 seconds offline", after);
        assert(
            after.every(
                (c, i) =>
                    c.connected &&
                    c.cid === before[i].cid &&
                    c.frames > before[i].frames,
            ),
        );
        await a.page.evaluate(() => window.act("hang", ""));
        await b.page.waitForFunction(() => !call);
        console.log("PASS. Text, relayed call, recovery, hangup.");
    } finally {
        await browser.close();
        server.closeAllConnections();
        server.close();
        sql.close();
    }
}
run().catch((e) => {
    console.error(e);
    process.exitCode = 1;
});
