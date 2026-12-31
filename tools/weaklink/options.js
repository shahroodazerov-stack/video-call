'use strict';

/** What the app sets in FieldTrials.aetherDefaults, as far as it matters for bandwidth. */
const TRIALS = [
  'WebRTC-Audio-Red-For-Opus/Enabled/',
  'WebRTC-Audio-OpusAvoidNoisePumpingDuringDtx/Enabled/',
  'WebRTC-Bwe-ProbingConfiguration/p1:1,p2:0/',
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

module.exports = { TRIALS, option };
