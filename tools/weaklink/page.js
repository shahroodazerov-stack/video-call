// Runs inside the browser: two peers in one page that send each other speech and, when asked, a moving picture.
/* global RTCPeerConnection, RTCRtpScriptTransform */
'use strict';

/** The bytes that end-to-end encryption adds to every frame: IV, tag, trailer and the clear header byte. */
const SEALED_BYTES = 30;

function rewriteAudio(sdp, want) {
  // The same edits as core/webrtc SdpMunger, for one audio section.
  const lines = sdp.split('\r\n');
  const from = lines.findIndex((l) => l.startsWith('m=audio'));
  let to = lines.findIndex((l, i) => i > from && l.startsWith('m='));
  if (to < 0) to = lines.length - 1;
  let audio = lines.slice(from, to);
  const pt = (codec) => audio.map((l) => l.match(new RegExp(`^a=rtpmap:(\\d+) ${codec}/48000`))).find(Boolean)[1];
  const opus = pt('opus');
  const red = pt('red');
  const fmtp = `a=fmtp:${opus} minptime=10;useinbandfec=1;usedtx=1;cbr=0;maxaveragebitrate=${want.average};` +
    `maxplaybackrate=${want.playback};stereo=0;sprop-stereo=0${want.start ? `;x-google-start-bitrate=${want.start}` : ''}`;
  audio = audio.filter((l) => !l.startsWith(`a=fmtp:${opus} `) && !l.startsWith('a=ptime') && !l.startsWith('a=maxptime'));
  if (!audio.includes(`a=rtcp-fb:${opus} nack`)) audio.push(`a=rtcp-fb:${opus} nack`);
  audio.push(fmtp, `a=ptime:${want.ptime}`, `a=maxptime:${Math.max(want.ptime, 60)}`);
  const m = audio[0].split(' ');
  const first = want.red ? [red, opus] : [opus];
  audio[0] = [...m.slice(0, 3), ...first, ...m.slice(3).filter((p) => !first.includes(p))].join(' ');
  // The app sets this on the connection (PeerConnection.setBitrate), which a page cannot do. It has to be the same in every section, and
  // only at the start: said again, WebRTC forgets what it has measured.
  const rest = lines.slice(to).flatMap((l) => {
    const vp8 = want.start && l.match(/^a=rtpmap:(\d+) VP8/);
    return vp8 ? [l, `a=fmtp:${vp8[1]} x-google-start-bitrate=${want.start}`] : [l];
  });
  return [...lines.slice(0, from), ...audio, ...rest].join('\r\n');
}

function preferVideo(pc, codec) {
  const all = RTCRtpSender.getCapabilities('video').codecs;
  const wanted = all.filter((c) => c.mimeType.toUpperCase() === `VIDEO/${codec}`);
  const rest = all.filter((c) => c.mimeType.toUpperCase() !== `VIDEO/${codec}`);
  pc.getTransceivers().filter((t) => t.sender.track?.kind === 'video' || t.receiver.track?.kind === 'video')
    .forEach((t) => t.setCodecPreferences([...wanted, ...rest]));
}

function seal(sender) {
  const { readable, writable } = sender.createEncodedStreams();
  readable.pipeThrough(new TransformStream({
    transform(frame, controller) {
      const sealed = new Uint8Array(frame.data.byteLength + SEALED_BYTES);
      sealed.set(new Uint8Array(frame.data));
      frame.data = sealed.buffer;
      controller.enqueue(frame);
    },
  })).pipeTo(writable);
}

function open(receiver) {
  const { readable, writable } = receiver.createEncodedStreams();
  readable.pipeThrough(new TransformStream({
    transform(frame, controller) {
      frame.data = frame.data.slice(0, Math.max(0, frame.data.byteLength - SEALED_BYTES));
      controller.enqueue(frame);
    },
  })).pipeTo(writable);
}

/** A talking-head stand-in: a face-sized blob that moves over a textured, still background. */
function picture(width, height, fps) {
  const canvas = Object.assign(document.createElement('canvas'), { width, height });
  const g = canvas.getContext('2d');
  const back = Object.assign(document.createElement('canvas'), { width, height });
  const b = back.getContext('2d');
  for (let i = 0; i < 400; i++) {
    b.fillStyle = `hsl(${(i * 37) % 360} 30% ${20 + (i % 50)}%)`;
    b.fillRect((i * 97) % width, (i * 53) % height, width / 12, height / 12);
  }
  let n = 0;
  setInterval(() => {
    n++;
    g.drawImage(back, 0, 0);
    const x = width / 2 + Math.sin(n / 15) * width * 0.05;
    const y = height / 2 + Math.cos(n / 22) * height * 0.03;
    g.fillStyle = '#c89678';
    g.beginPath();
    g.ellipse(x, y, height * 0.22, height * 0.32, 0, 0, 7);
    g.fill();
    g.fillStyle = '#301010';
    g.beginPath();
    g.ellipse(x, y + height * 0.14, height * 0.08, height * 0.04 * Math.abs(Math.sin(n / 3)) + 1, 0, 0, 7);
    g.fill();
    g.fillRect(x - height * 0.1, y - height * 0.08, height * 0.04, height * 0.03);
    g.fillRect(x + height * 0.06, y - height * 0.08, height * 0.04, height * 0.03);
  }, 1000 / fps);
  return canvas.captureStream(fps).getVideoTracks()[0];
}

async function speech(context, base64) {
  const bytes = Uint8Array.from(atob(base64), (c) => c.charCodeAt(0));
  const source = new AudioBufferSourceNode(context, { buffer: await context.decodeAudioData(bytes.buffer), loop: true });
  const out = context.createMediaStreamDestination();
  source.connect(out);
  source.start();
  return out.stream.getAudioTracks()[0];
}

async function describe(from, to, setup) {
  const clean = (sdp) => sdp.split('\r\n').filter((l) => !l.startsWith('a=candidate')).join('\r\n');
  // What a peer receives is shaped by what the other one asks for in its description.
  const offer = await from.pc.createOffer({ iceRestart: false });
  const offered = rewriteAudio(offer.sdp, from.wants);
  await from.pc.setLocalDescription({ type: 'offer', sdp: offered });
  await to.pc.setRemoteDescription({ type: 'offer', sdp: clean(offered) });
  if (setup) setup();
  const answer = await to.pc.createAnswer();
  const answered = rewriteAudio(answer.sdp, to.wants);
  await to.pc.setLocalDescription({ type: 'answer', sdp: answered });
  await from.pc.setRemoteDescription({ type: 'answer', sdp: clean(answered) });
  return offered.length;
}

window.call = async ({ voice, video, audioBase64, host, portA, portB }) => {
  const context = new AudioContext();
  const peers = [];
  for (const port of [portA, portB]) {
    const pc = new RTCPeerConnection({ encodedInsertableStreams: true, bundlePolicy: 'max-bundle' });
    pc.ontrack = (e) => {
      open(e.receiver);
      const el = document.createElement(e.track.kind);
      el.srcObject = new MediaStream([e.track]);
      el.autoplay = true;
      el.muted = e.track.kind === 'video';
      document.body.append(el);
    };
    const audio = pc.addTrack(await speech(context, audioBase64));
    seal(audio);
    let picturer = null;
    if (video) {
      picturer = pc.addTrack(picture(video.width, video.height, video.fps));
      seal(picturer);
    }
    peers.push({ pc, audio, video: picturer, wants: voice, port, height: video?.height });
  }
  const [a, b] = peers;
  if (video?.codec) preferVideo(a.pc, video.codec);
  await describe(a, b, () => video?.codec && preferVideo(b.pc, video.codec));
  const candidate = (port) => ({
    candidate: `candidate:1 1 udp 2130706431 ${host} ${port} typ host generation 0`, sdpMid: '0', sdpMLineIndex: 0,
  });
  await a.pc.addIceCandidate(candidate(portA));
  await b.pc.addIceCandidate(candidate(portB));
  for (const p of peers) {
    const parameters = p.audio.getParameters();
    Object.assign(parameters.encodings[0], {
      maxBitrate: voice.max, priority: 'high', networkPriority: 'high', adaptivePtime: voice.adaptive,
    });
    await p.audio.setParameters(parameters);
    if (p.video) {
      const v = p.video.getParameters();
      Object.assign(v.encodings[0], { maxBitrate: video.max, maxFramerate: video.fps, scaleResolutionDownBy: video.scale ?? 1 });
      v.degradationPreference = 'balanced';
      await p.video.setParameters(v);
    }
  }
  window.peers = peers;
};

/* global LivekitClient */
const connection = (room, which) => {
  const transport = room.engine.pcManager[which];
  return transport._pc ?? transport.pc;
};

/** The same as LiveKitVoice in the app: packet length is only read from the server's description. */
async function retune(room, voice) {
  const pc = connection(room, 'publisher');
  const said = pc.currentRemoteDescription.sdp;
  const redFirst = said.match(/m=audio \S+ \S+ (\d+)/)[1] === said.match(/a=rtpmap:(\d+) red/)?.[1];
  await pc.setLocalDescription(await pc.createOffer());
  await pc.setRemoteDescription({ type: 'answer', sdp: rewriteAudio(said, { ...voice, red: redFirst }) });
  const sender = pc.getSenders().find((s) => s.track?.kind === 'audio');
  const parameters = sender.getParameters();
  parameters.encodings[0].maxBitrate = voice.max;
  await sender.setParameters(parameters);
}

window.groupCall = async ({ tokens, voice, red, server, audioBase64, ports, udp }) => {
  const context = new AudioContext();
  // Only the first member, whose connections are made first, goes over the slow link.
  const add = RTCPeerConnection.prototype.addIceCandidate;
  const slow = new Map();
  RTCPeerConnection.prototype.addIceCandidate = function through(candidate, ...rest) {
    if (window.slowPhoneJoins && !slow.has(this) && slow.size < ports.length) slow.set(this, ports[slow.size]);
    const port = slow.get(this);
    if (!port || !candidate?.candidate) return add.call(this, candidate, ...rest);
    if (!candidate.candidate.includes(' udp ')) return Promise.resolve();
    const text = candidate.candidate.replace(` ${udp} typ`, ` ${port} typ`);
    return add.call(this, { ...(candidate.toJSON?.() ?? candidate), candidate: text }, ...rest);
  };
  // The server must not learn another way to the slow phone than through its link.
  const { createOffer, createAnswer } = RTCPeerConnection.prototype;
  const hidden = (create) => async function hide(...options) {
    const made = await create.apply(this, options);
    return window.slowPhoneJoins || slow.has(this)
      ? { type: made.type, sdp: made.sdp.split('\r\n').filter((l) => !l.startsWith('a=candidate')).join('\r\n') } : made;
  };
  RTCPeerConnection.prototype.createOffer = hidden(createOffer);
  RTCPeerConnection.prototype.createAnswer = hidden(createAnswer);
  const { set, get } = Object.getOwnPropertyDescriptor(RTCPeerConnection.prototype, 'onicecandidate');
  Object.defineProperty(RTCPeerConnection.prototype, 'onicecandidate', {
    configurable: true,
    get,
    set(handler) {
      set.call(this, window.slowPhoneJoins ? null : handler);
    },
  });
  const { setRemoteDescription } = RTCPeerConnection.prototype;
  RTCPeerConnection.prototype.setRemoteDescription = function through(said) {
    if (window.slowPhoneJoins && !slow.has(this) && slow.size < ports.length) slow.set(this, ports[slow.size]);
    const port = slow.get(this);
    if (!port) return setRemoteDescription.call(this, said);
    const sdp = said.sdp.split('\r\n').filter((l) => !/^a=candidate.* tcp /.test(l)).join('\r\n').replaceAll(` ${udp} typ`, ` ${port} typ`);
    return setRemoteDescription.call(this, { type: said.type, sdp });
  };
  window.rooms = [];
  for (const token of tokens) {
    window.slowPhoneJoins = window.rooms.length === 0;
    const room = new LivekitClient.Room();
    room.on('trackSubscribed', (track) => document.body.append(track.attach()));
    await room.connect(server, token);
    await room.localParticipant.publishTrack(await speech(context, audioBase64), {
      red, dtx: true, audioPreset: { maxBitrate: voice?.max ?? 48000 }, source: 'microphone',
    });
    window.rooms.push(room);
    // LiveKit publishes with packets of 20 ms, which already is too much for a slow link: the app is as quick.
    for (let tries = 0; voice && tries < 50; tries++) {
      await new Promise((r) => setTimeout(r, 100));
      const pc = connection(room, 'publisher');
      if (pc.signalingState !== 'stable' || !pc.currentRemoteDescription) continue;
      await retune(room, voice);
      break;
    }
  }
  await new Promise((r) => setTimeout(r, 1500));
};

window.groupSample = async () => {
  const heard = async (room) => [...(await connection(room, 'subscriber').getStats()).values()]
    .filter((r) => r.type === 'inbound-rtp' && r.kind === 'audio')
    .map((r) => ({ id: r.trackIdentifier, samples: r.totalSamplesReceived, concealed: r.concealedSamples - r.silentConcealedSamples }));
  const slow = window.rooms[0].localParticipant.identity;
  const from = [];
  for (const room of window.rooms.slice(1)) {
    const sid = room.remoteParticipants.get(slow).getTrackPublication('microphone').track.mediaStreamTrack.id;
    from.push((await heard(room)).find((h) => h.id === sid));
  }
  return { state: window.rooms[0].state, from, to: await heard(window.rooms[0]) };
};

/** What WebRtcPeerSession does with a new plan: the same description again with our wishes in it, without telling anyone. */
window.control = async (i, plan) => {
  const { pc, audio, video, sent = {}, height } = window.peers[i];
  if (pc.signalingState !== 'stable') return;
  if (sent.level !== plan.level || sent.red !== plan.red) {
    const setup = (sdp) => sdp.match(/a=setup:(\w+)/)[1];
    const answered = pc.currentLocalDescription.type === 'answer'
      ? setup(pc.currentLocalDescription.sdp) : (setup(pc.currentRemoteDescription.sdp) === 'active' ? 'passive' : 'active');
    const said = rewriteAudio(pc.currentRemoteDescription.sdp, plan)
      .replace(/a=setup:\w+/g, `a=setup:${answered === 'active' ? 'passive' : 'active'}`);
    await pc.setLocalDescription(await pc.createOffer());
    await pc.setRemoteDescription({ type: 'answer', sdp: said });
    const parameters = audio.getParameters();
    parameters.encodings[0].maxBitrate = plan.max;
    await audio.setParameters(parameters);
  }
  if (video && (sent.video !== plan.video || sent.height !== plan.height || sent.videoMax !== plan.videoMax)) {
    const parameters = video.getParameters();
    Object.assign(parameters.encodings[0], {
      active: plan.video, maxBitrate: plan.videoMax, maxFramerate: plan.fps, scaleResolutionDownBy: Math.max(1, height / plan.height),
    });
    await video.setParameters(parameters);
  }
  window.peers[i].sent = plan;
};

window.sample = async () => {
  const result = [];
  for (const p of window.peers) {
    const report = [...(await p.pc.getStats()).values()];
    const one = (type, kind) => report.find((r) => r.type === type && (!kind || r.kind === kind)) ?? {};
    const pair = report.find((r) => r.type === 'candidate-pair' && r.nominated) ?? {};
    const heard = one('inbound-rtp', 'audio');
    const seen = one('inbound-rtp', 'video');
    const spoken = one('outbound-rtp', 'audio');
    result.push({
      state: p.pc.iceConnectionState,
      estimate: pair.availableOutgoingBitrate,
      rtt: pair.currentRoundTripTime,
      codec: report.find((r) => r.id === spoken.codecId)?.mimeType,
      target: spoken.targetBitrate,
      asked: spoken.nackCount,
      resent: spoken.retransmittedPacketsSent,
      packets: spoken.packetsSent,
      audioBytes: spoken.bytesSent,
      sent: spoken.packetsSent + (one('outbound-rtp', 'video').packetsSent ?? 0),
      bytesSent: spoken.bytesSent + (one('outbound-rtp', 'video').bytesSent ?? 0),
      lost: report.filter((r) => r.type === 'remote-inbound-rtp').reduce((sum, r) => sum + Math.max(0, r.packetsLost), 0),
      received: heard.packetsReceived + (seen.packetsReceived ?? 0),
      missed: Math.max(0, heard.packetsLost ?? 0) + Math.max(0, seen.packetsLost ?? 0),
      samples: heard.totalSamplesReceived,
      concealed: (heard.concealedSamples ?? 0) - (heard.silentConcealedSamples ?? 0),
      delay: heard.jitterBufferDelay / heard.jitterBufferEmittedCount,
      frames: seen.framesDecoded,
      height: seen.frameHeight,
      freeze: seen.totalFreezesDuration,
      videoCodec: report.find((r) => r.id === one('outbound-rtp', 'video').codecId)?.mimeType,
    });
  }
  return result;
};
