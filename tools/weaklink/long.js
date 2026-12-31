#!/usr/bin/env node
// Long calls in which the app's own classes decide every second how to send, like in the app. See README.md.
//
//   node tools/weaklink/long.js --chrome <..> --speech <..> --classpath <core/webrtc test classes> --minutes 10 [scenario.json]
'use strict';
const { spawn } = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');
const readline = require('readline');
const { chromium } = require('playwright');
const { TRIALS, option } = require('./options');
const { Shaper } = require('./shaper');

/** [ask] passes one line to the app's classes and gives their answer. */
function brain(classpath, profile, video) {
  const child = spawn('java', ['-Xmx128m', '-XX:-UsePerfData', '-cp', classpath, 'com.aether.core.webrtc.testing.WeakLinkBrainKt', profile, String(video)],
    { stdio: ['pipe', 'pipe', 'ignore'] });
  const waiting = [];
  readline.createInterface({ input: child.stdout }).on('line', (line) => waiting.shift()(JSON.parse(line)));
  return {
    ask: (numbers) => new Promise((resolve) => {
      waiting.push(resolve);
      child.stdin.write(`${numbers.map((n) => Math.round(n ?? -1)).join(' ')}\n`);
    }),
    close: () => child.stdin.end(),
  };
}

async function run(browser, scenario, { speech, classpath, minutes, log }) {
  const { name, link, profile = 'STANDARD_4G', video = false, outages = [] } = scenario;
  const host = Object.values(os.networkInterfaces()).flat().find((i) => i.family === 'IPv4' && !i.internal).address;
  const rule = { kbps: 0, delayMs: 20, loss: 0, queueMs: 1500, ...link };
  const shaper = await Shaper.create(host, { ...rule }, { ...rule });
  const app = brain(classpath, profile, video);
  const page = await browser.newPage();
  page.on('pageerror', (e) => console.error('page:', e.message));
  await page.addScriptTag({ path: path.join(__dirname, 'page.js') });
  const first = await app.ask([0, 0, -1, -1, 0, 0, 0, 0, 0, 0]);
  await page.evaluate((c) => window.call(c), {
    voice: { ...first, adaptive: false, start: 20 },
    video: video ? { codec: 'VP8', width: 640, height: 360, fps: 15, max: first.videoMax, scale: 360 / first.height } : null,
    audioBase64: speech, host, portA: shaper.a.socket.address().port, portB: shaper.b.socket.address().port,
  });
  const seconds = [];
  const started = performance.now();
  let before = await page.evaluate(() => window.sample());
  for (let s = 1; s <= minutes * 60; s++) {
    await new Promise((r) => setTimeout(r, Math.max(0, started + s * 1000 - performance.now())));
    const down = outages.some((o) => s >= o.at && s < o.at + o.seconds);
    shaper.up.link.down = down;
    shaper.down.link.down = down;
    const now = await page.evaluate(() => window.sample());
    const plans = [];
    for (const i of [0, 1]) {
      const n = now[i];
      const connected = n.state === 'connected' || n.state === 'completed';
      const plan = await app.ask([i, performance.now(), n.estimate, n.rtt == null ? -1 : n.rtt * 1000, n.lost, n.sent, n.missed, n.received,
        n.audioBytes, n.bytesSent]);
      plans.push(plan);
      if (connected) await page.evaluate(([at, p]) => window.control(at, p), [i, plan]);
    }
    seconds.push([0, 1].map((i) => {
      const [from, to, other] = [before[i], now[i], plans[1 - i]];
      return {
        s, state: to.state, made: (to.concealed - from.concealed) / Math.max(1, to.samples - from.samples), samples: to.samples - from.samples,
        concealed: to.concealed - from.concealed, frames: (to.frames ?? 0) - (from.frames ?? 0), buffer: to.delay,
        resent: now[1 - i].resent, level: other.level, red: other.red, video: other.video, height: other.height, estimate: now[1 - i].estimate, rtt: to.rtt,
        queueMs: Math.max(0, Math.round((i ? shaper.up : shaper.down).freeAt - performance.now())), offered: (i ? shaper.up : shaper.down).stats.offered, outage: outages.some((o) => s >= o.at && s < o.at + o.seconds + 10),
      };
    }));
    before = now;
  }
  app.close();
  await page.close();
  shaper.close();
  if (log) fs.writeFileSync(path.join(log, `${name.replace(/\W+/g, '-')}.json`), JSON.stringify(seconds));
  return { name, minutes, ...Object.fromEntries(['heardByA', 'heardByB'].map((who, i) => [who, summary(seconds.map((x) => x[i]), video)])) };
}

function summary(all, video) {
  const steady = all.filter((x) => x.s > 20 && !x.outage);
  const sum = (list, f) => list.reduce((t, x) => t + f(x), 0);
  const share = (list) => +(sum(list, (x) => x.concealed) / Math.max(1, sum(list, (x) => x.samples)) * 100).toFixed(2);
  const changes = (f) => all.slice(1).filter((x, i) => f(x) !== f(all[i])).length;
  let gap = 0;
  let longest = 0;
  for (const x of steady) {
    gap = x.frames ? 0 : gap + 1;
    longest = Math.max(longest, gap);
  }
  return {
    madeUpFirst20s: share(all.filter((x) => x.s <= 20)),
    madeUp: share(steady),
    badSeconds: steady.filter((x) => x.made > 0.1).length,
    notConnected: all.filter((x) => !['connected', 'completed'].includes(x.state)).length,
    levels: changes((x) => x.level),
    red: changes((x) => x.red),
    ...(video ? {
      videoSwitches: changes((x) => x.video), sizes: changes((x) => x.height), longestStillS: longest,
      fps: +(sum(steady, (x) => x.frames) / steady.length).toFixed(1),
    } : {}),
  };
}

(async () => {
  const args = process.argv.slice(2);
  const chrome = option(args, '--chrome', process.env.WEAKLINK_CHROME);
  const setup = {
    speech: fs.readFileSync(option(args, '--speech', process.env.WEAKLINK_SPEECH)).toString('base64'),
    classpath: option(args, '--classpath', process.env.WEAKLINK_CLASSPATH),
    minutes: Number(option(args, '--minutes', '10')),
    log: option(args, '--log', ''),
  };
  const files = args.length ? args : [path.join(__dirname, 'long.json')];
  const browser = await chromium.launch({
    executablePath: chrome,
    args: ['--no-sandbox', '--autoplay-policy=no-user-gesture-required', '--disable-features=WebRtcHideLocalIpsWithMdns',
      '--disable-background-timer-throttling', '--disable-renderer-backgrounding', `--force-fieldtrials=${TRIALS}`],
  });
  try {
    const all = files.flatMap((f) => JSON.parse(fs.readFileSync(f, 'utf8')));
    await Promise.all(all.map(async (scenario) => console.log(JSON.stringify(await run(browser, scenario, setup)))));
  } finally {
    await browser.close();
  }
})();
