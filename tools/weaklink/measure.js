#!/usr/bin/env node
// Measures what a call costs on the wire, and how it survives a slow link, with the libwebrtc release that the app uses.
//
//   node tools/weaklink/measure.js --chrome <chrome-headless-shell 125> --speech <48 kHz wav> [scenario.json ...]
//
// See README.md.
'use strict';
const fs = require('fs');
const os = require('os');
const path = require('path');
const { chromium } = require('playwright');
const { Shaper } = require('./shaper');

/** What the app sets in FieldTrials.aetherDefaults, as far as it matters for bandwidth. */
const TRIALS = [
  'WebRTC-Audio-Red-For-Opus/Enabled/',
  'WebRTC-Audio-OpusAvoidNoisePumpingDuringDtx/Enabled/',
  'WebRTC-Audio-AlrProbing/Disabled/',
  'WebRTC-Video-MinVideoBitrate/Enabled,br:10kbps/',
].join('');

const args = process.argv.slice(2);
const option = (name, fallback) => {
  const at = args.indexOf(name);
  return at < 0 ? fallback : args.splice(at, 2)[1];
};

async function run(browser, scenario, speech) {
  const { voice, video, link = {}, seconds = 20, warmup = 8 } = scenario;
  const up = { kbps: 0, delayMs: 20, loss: 0, queueMs: 1500, ...link };
  const down = { ...up, ...(scenario.down ?? {}) };
  const host = Object.values(os.networkInterfaces()).flat().find((i) => i.family === 'IPv4' && !i.internal).address;
  const shaper = await Shaper.create(host, up, down);
  const page = await browser.newPage();
  page.on('pageerror', (e) => console.error('page:', e.message));
  try {
    await page.addScriptTag({ path: path.join(__dirname, 'page.js') });
    const ports = { portA: shaper.a.socket.address().port, portB: shaper.b.socket.address().port };
    await page.evaluate((c) => window.call(c), { voice, video, audioBase64: speech, host, ...ports });
    await page.waitForTimeout(warmup * 1000);
    const wire = () => ({ ...shaper.up.stats });
    const before = [await page.evaluate(() => window.sample()), wire(), performance.now()];
    await page.waitForTimeout(seconds * 1000);
    const after = [await page.evaluate(() => window.sample()), wire(), performance.now()];
    const time = (after[2] - before[2]) / 1000;
    const kbps = (bytes) => +((bytes * 8) / 1000 / time).toFixed(1);
    const [sender, receiver] = [0, 1].map((i) => ({ from: before[0][i], to: after[0][i] }));
    return {
      name: scenario.name,
      ice: sender.to.state,
      codec: sender.to.codec,
      offeredKbps: kbps(after[1].offered - before[1].offered),
      carriedKbps: kbps(after[1].bytes - before[1].bytes),
      dropped: +((after[1].dropped - before[1].dropped) / (after[1].packets + after[1].dropped - before[1].packets - before[1].dropped)).toFixed(3),
      voicePps: +((sender.to.packets - sender.from.packets) / time).toFixed(1),
      opusKbps: sender.to.target / 1000,
      concealed: +((receiver.to.concealed - receiver.from.concealed) / (receiver.to.samples - receiver.from.samples)).toFixed(3),
      bufferMs: Math.round(receiver.to.delay * 1000),
      estimateKbps: Math.round((sender.to.estimate ?? 0) / 1000),
      ...(video ? {
        videoCodec: receiver.to.videoCodec,
        fps: +((receiver.to.frames - receiver.from.frames) / time).toFixed(1),
        height: receiver.to.height,
        frozenS: +((receiver.to.freeze - receiver.from.freeze) || 0).toFixed(1),
      } : {}),
    };
  } finally {
    await page.close();
    shaper.close();
  }
}

(async () => {
  const chrome = option('--chrome', process.env.WEAKLINK_CHROME);
  const speech = fs.readFileSync(option('--speech', process.env.WEAKLINK_SPEECH)).toString('base64');
  const trials = option('--trials', '');
  const together = Number(option('--together', '6'));
  const files = args.length ? args : [path.join(__dirname, 'scenarios.json')];
  const browser = await chromium.launch({
    executablePath: chrome,
    args: ['--no-sandbox', '--autoplay-policy=no-user-gesture-required', '--disable-features=WebRtcHideLocalIpsWithMdns',
      `--force-fieldtrials=${TRIALS}${trials}`],
  });
  try {
    const waiting = files.flatMap((f) => JSON.parse(fs.readFileSync(f, 'utf8')));
    await Promise.all(Array.from({ length: together }, async () => {
      for (let next = waiting.shift(); next; next = waiting.shift()) {
        console.log(JSON.stringify(await run(browser, next, speech)));
      }
    }));
  } finally {
    await browser.close();
  }
})();
