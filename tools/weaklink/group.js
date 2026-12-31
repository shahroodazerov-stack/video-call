#!/usr/bin/env node
// Measures a group voice call through a real LiveKit server, with one phone on a slow link. See README.md.
//
//   node tools/weaklink/group.js --chrome <chrome-headless-shell 125> --speech <wav> --client <livekit-client.umd.js> \
//     --server ws://127.0.0.1:7880 --udp 50000 --key devkey --secret <secret> scenario.json
'use strict';
const crypto = require('crypto');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { chromium } = require('playwright');
const { TRIALS, brain, option } = require('./options');
const { Direction, relayTo } = require('./shaper');

const args = process.argv.slice(2);
/** The same as VOICE_START_BPS in LiveKitGroupCall. */
const START_KBPS = 20;

function token(key, secret, room, identity) {
  const encode = (o) => Buffer.from(JSON.stringify(o)).toString('base64url');
  const body = `${encode({ alg: 'HS256', typ: 'JWT' })}.${encode({
    iss: key, sub: identity, nbf: 0, exp: Math.floor(Date.now() / 1000) + 3600, video: { room, roomJoin: true },
  })}`;
  return `${body}.${crypto.createHmac('sha256', secret).update(body).digest('base64url')}`;
}

/** Counts pictures every second: `still` is the longest time without a new one, in seconds. */
async function watch(page, seconds, links, app, log) {
  const all = [await page.evaluate(() => window.groupFrames())];
  const started = performance.now();
  for (let s = 1; s <= seconds; s++) {
    await new Promise((r) => setTimeout(r, Math.max(0, started + s * 1000 - performance.now())));
    let plan;
    if (app) {
      plan = await app.ask([performance.now(), ...await page.evaluate(() => window.groupMetrics())]);
      await page.evaluate((p) => window.groupControl(p), { ...plan, second: s });
    }
    const queued = links.map((l) => Math.max(0, Math.round(l.freeAt - performance.now())));
    all.push({ ...await page.evaluate(() => window.groupFrames()), queued, plan, sample: log && await page.evaluate(() => window.groupSample()) });
  }
  if (log) fs.writeFileSync(log, JSON.stringify(all));
  const summary = (way) => all[0][way].map((_, i) => {
    let gap = 0;
    let still = 0;
    all.slice(1).forEach((now, s) => {
      gap = now[way][i].frames > all[s][way][i].frames ? 0 : gap + 1;
      still = Math.max(still, gap);
    });
    return { fps: +((all.at(-1)[way][i].frames - all[0][way][i].frames) / seconds).toFixed(1), still, height: all.at(-1)[way][i].height };
  });
  return { seenFromSlowPhone: summary('from'), seenOnSlowPhone: summary('to') };
}

/** The slow phone is the first member; `talkers` others talk to it, and it talks to them. */
async function run(browser, scenario, setup) {
  const { voice, video, link, talkers = 1, seconds = 20, warmup = 8, red = false } = scenario;
  const host = Object.values(os.networkInterfaces()).flat().find((i) => i.family === 'IPv4' && !i.internal).address;
  const limits = { kbps: 0, delayMs: 20, loss: 0, queueMs: 1500, ...link };
  const [up, down] = [new Direction(limits, 7), new Direction(limits, 11)];
  const relays = [await relayTo(host, setup.udp, up, down), await relayTo(host, setup.udp, up, down)];
  // With a picture, the slow phone decides like the app.
  const app = setup.classpath && brain(setup.classpath, ['group', scenario.profile ?? 'STANDARD_4G']);
  const page = await browser.newPage();
  page.on('pageerror', (e) => console.error('page:', e.message));
  try {
    await page.goto(setup.server.replace('ws', 'http'));
    await page.addScriptTag({ path: path.join(__dirname, 'page.js') });
    await page.addScriptTag({ path: setup.client });
    const room = crypto.randomUUID();
    const tokens = Array.from({ length: talkers + 1 }, (_, i) => token(setup.key, setup.secret, room, `m${i}`));
    await page.evaluate((c) => window.groupCall(c), {
      app: !!app, tokens, voice, video, red, server: setup.server, audioBase64: setup.speech, ports: relays.map((r) => r.port), udp: setup.udp,
      start: START_KBPS,
    });
    await page.waitForTimeout(warmup * 1000);
    const take = async () => [await page.evaluate(() => window.groupSample()), { ...up.stats }, { ...down.stats }, performance.now()];
    const before = await take();
    const pictures = video || app ? await watch(page, seconds, [up, down], app, setup.log && path.join(setup.log, `${scenario.name.replace(/\W+/g, '-')}.json`))
      : await page.waitForTimeout(seconds * 1000);
    const after = await take();
    const time = (after[3] - before[3]) / 1000;
    const kbps = (i, what) => +(((after[i][what] - before[i][what]) * 8) / 1000 / time).toFixed(1);
    const gaps = (who) => after[0][who].map((now, i) => {
      const then = before[0][who][i];
      return +((now.concealed - then.concealed) / (now.samples - then.samples)).toFixed(3);
    });
    return {
      name: scenario.name, state: after[0].state, upKbps: kbps(1, 'offered'), downKbps: kbps(2, 'offered'),
      droppedUp: after[1].dropped - before[1].dropped, droppedDown: after[2].dropped - before[2].dropped,
      gapsHeardFromSlowPhone: gaps('from'), gapsHeardOnSlowPhone: gaps('to'), ...pictures,
    };
  } finally {
    app?.close();
    await page.close();
    relays.forEach((r) => r.close());
  }
}

(async () => {
  const setup = {
    client: option(args, '--client', process.env.WEAKLINK_LIVEKIT_CLIENT),
    server: option(args, '--server', 'ws://127.0.0.1:7880'),
    udp: Number(option(args, '--udp', '50000')),
    key: option(args, '--key', 'devkey'),
    classpath: option(args, '--classpath', ''),
    log: option(args, '--log', ''),
    secret: option(args, '--secret', process.env.WEAKLINK_LIVEKIT_SECRET),
  };
  const chrome = option(args, '--chrome', process.env.WEAKLINK_CHROME);
  setup.speech = fs.readFileSync(option(args, '--speech', process.env.WEAKLINK_SPEECH)).toString('base64');
  const browser = await chromium.launch({
    executablePath: chrome,
    args: ['--no-sandbox', '--autoplay-policy=no-user-gesture-required', '--disable-features=WebRtcHideLocalIpsWithMdns',
      `--force-fieldtrials=${TRIALS}`],
  });
  try {
    const waiting = args.flatMap((f) => JSON.parse(fs.readFileSync(f, 'utf8')));
    await Promise.all(Array.from({ length: 4 }, async () => {
      for (let next = waiting.shift(); next; next = waiting.shift()) console.log(JSON.stringify(await run(browser, next, setup)));
    }));
  } finally {
    await browser.close();
  }
})();
