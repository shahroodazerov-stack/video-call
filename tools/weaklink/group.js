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
const { Direction, relayTo } = require('./shaper');

const args = process.argv.slice(2);
const option = (name, fallback) => {
  const at = args.indexOf(name);
  return at < 0 ? fallback : args.splice(at, 2)[1];
};

function token(key, secret, room, identity) {
  const encode = (o) => Buffer.from(JSON.stringify(o)).toString('base64url');
  const body = `${encode({ alg: 'HS256', typ: 'JWT' })}.${encode({
    iss: key, sub: identity, nbf: 0, exp: Math.floor(Date.now() / 1000) + 3600, video: { room, roomJoin: true },
  })}`;
  return `${body}.${crypto.createHmac('sha256', secret).update(body).digest('base64url')}`;
}

/** The slow phone is the first member; `talkers` others talk to it, and it talks to them. */
async function run(browser, scenario, setup) {
  const { voice, link, talkers = 1, seconds = 20, warmup = 8, red = false } = scenario;
  const host = Object.values(os.networkInterfaces()).flat().find((i) => i.family === 'IPv4' && !i.internal).address;
  const limits = { kbps: 0, delayMs: 20, loss: 0, queueMs: 1500, ...link };
  const [up, down] = [new Direction(limits, 7), new Direction(limits, 11)];
  const relays = [await relayTo(host, setup.udp, up, down), await relayTo(host, setup.udp, up, down)];
  const page = await browser.newPage();
  page.on('pageerror', (e) => console.error('page:', e.message));
  try {
    await page.goto(setup.server.replace('ws', 'http'));
    await page.addScriptTag({ path: path.join(__dirname, 'page.js') });
    await page.addScriptTag({ path: setup.client });
    const room = crypto.randomUUID();
    const tokens = Array.from({ length: talkers + 1 }, (_, i) => token(setup.key, setup.secret, room, `m${i}`));
    await page.evaluate((c) => window.groupCall(c), {
      tokens, voice, red, server: setup.server, audioBase64: setup.speech, ports: relays.map((r) => r.port), udp: setup.udp,
    });
    await page.waitForTimeout(warmup * 1000);
    const take = async () => [await page.evaluate(() => window.groupSample()), { ...up.stats }, { ...down.stats }, performance.now()];
    const before = await take();
    await page.waitForTimeout(seconds * 1000);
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
      gapsHeardFromSlowPhone: gaps('from'), gapsHeardOnSlowPhone: gaps('to'),
    };
  } finally {
    await page.close();
    relays.forEach((r) => r.close());
  }
}

(async () => {
  const setup = {
    client: option('--client', process.env.WEAKLINK_LIVEKIT_CLIENT),
    server: option('--server', 'ws://127.0.0.1:7880'),
    udp: Number(option('--udp', '50000')),
    key: option('--key', 'devkey'),
    secret: option('--secret', process.env.WEAKLINK_LIVEKIT_SECRET),
  };
  const chrome = option('--chrome', process.env.WEAKLINK_CHROME);
  setup.speech = fs.readFileSync(option('--speech', process.env.WEAKLINK_SPEECH)).toString('base64');
  const browser = await chromium.launch({
    executablePath: chrome,
    args: ['--no-sandbox', '--autoplay-policy=no-user-gesture-required', '--disable-features=WebRtcHideLocalIpsWithMdns',
      '--force-fieldtrials=WebRTC-Audio-Red-For-Opus/Enabled/WebRTC-Audio-AlrProbing/Disabled/'],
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
