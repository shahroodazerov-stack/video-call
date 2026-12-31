'use strict';
const { spawn } = require('child_process');
const readline = require('readline');

/** What the app sets in FieldTrials.aetherDefaults, as far as it matters for bandwidth. */
const TRIALS = [
  'WebRTC-Audio-Red-For-Opus/Enabled/',
  'WebRTC-Audio-OpusAvoidNoisePumpingDuringDtx/Enabled/',
  `WebRTC-Bwe-ProbingConfiguration/p1:1,p2:0${process.env.PROBE ?? ''}/`,
  'WebRTC-Audio-NetEqDelayManagerConfig/ms_per_loss_percent:1000,reorder_forget_factor:0.98/',
  'WebRTC-Audio-NetEqNackTrackerConfig/ms_per_loss_percent:1000/',
  'WebRTC-Audio-AlrProbing/Disabled/',
  'WebRTC-Video-MinVideoBitrate/Enabled,br:10kbps/',
].join('');

/** Takes `name value` out of [args]. */
function option(args, name, fallback) {
  const at = args.indexOf(name);
  return at < 0 ? fallback : args.splice(at, 2)[1];
}

/** [ask] passes one line to the app's classes and gives their answer. */
function brain(classpath, args) {
  const child = spawn('java', ['-Xmx128m', '-XX:-UsePerfData', '-cp', classpath, 'com.aether.core.webrtc.testing.WeakLinkBrainKt', ...args],
    { stdio: ['pipe', 'pipe', 'ignore'] });
  const waiting = [];
  readline.createInterface({ input: child.stdout }).on('line', (line) => waiting.shift()(JSON.parse(line)));
  return {
    ask: (numbers) => new Promise((resolve) => {
      waiting.push(resolve);
      child.stdin.write(`${numbers.map((n) => Math.round(Number.isFinite(n) ? n : -1)).join(' ')}\n`);
    }),
    close: () => child.stdin.end(),
  };
}

module.exports = { TRIALS, brain, option };
