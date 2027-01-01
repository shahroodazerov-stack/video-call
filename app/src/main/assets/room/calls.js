"use strict";
// Peer media uses WebRTC. If ICE cannot establish a working path, keep the
// same call ID and exchange short, encrypted Opus batches over HTTPS.
const lowMode=()=>$("low").checked;
const active=c=>call===c&&!c.ended;
const live=c=>active(c)&&c.accepted;
const say=(c,s)=>{if(active(c))$("callState").textContent=s;};
const quality=(c,s)=>{if(active(c))$("quality").textContent=s;};
let opusLib;
async function loadOpus(){
  if(!opusLib)opusLib=(async()=>{
    const response=await fetch("opusscript_native_wasm.wasm");
    const instance=Module({wasmBinary:new Uint8Array(await response.arrayBuffer())});
    await instance.ready;
    return instance;
  })().catch(e=>{opusLib=null;throw e;});
  return opusLib;
}
function createContext(c){
  try{
    if(!c.ac)c.ac=new (window.AudioContext||window.webkitAudioContext)({latencyHint:"interactive"});
    c.ac.resume().catch(()=>{});
  }catch{}
}
function newCall(p,video,outgoing,cid=randomHex(12)){
  const c=call={p,video,id:cid,outgoing,accepted:false,connected:false,ended:false,opened:Date.now(),speaker:video,
    start:0,local:null,pc:null,remote:new MediaStream(),level:lowMode()?1:2,turn:0,gen:0,lastRestart:0,
    lastMedia:0,lastKeep:0,frames:0,rxBytes:0,txBytes:0,mode:"ring",cam:true,muted:false,front:true};
  $("call").hidden=false;$("call").classList.remove("visual");$("callName").textContent=p.name;
  $("remote").classList.remove("show");$("remote").srcObject=c.remote;$("remote").muted=false;
  $("frame").hidden=true;$("self").hidden=true;$("time").textContent="";
  avatar($("callIcon"),{...p,online:false});$("answer").hidden=outgoing;
  for(const i of ["mute","camera","flip","speaker"]) {$(i).hidden=true;$(i).classList.remove("off");}
  quality(c,"");say(c,outgoing?"در حال تماس…":video?"تماس تصویری ورودی":"تماس صوتی ورودی");
  if(!outgoing&&navigator.vibrate)navigator.vibrate([300,250,300]);
  c.clock=setInterval(()=>tick(c),1000);
  kick();return c;
}
function tick(c){
  if(!active(c))return;
  const now=Date.now();
  if(!c.accepted&&!c.opening&&now-c.opened>47000){stopCall(true,"پاسخی دریافت نشد.");return;}
  if(!c.accepted&&!c.outgoing&&(Math.floor((now-c.opened)/1000)%4===0)&&navigator.vibrate)navigator.vibrate(350);
  if(!c.accepted)return;
  if(c.start){
    const t=Math.floor((now-c.start)/1000);
    $("time").textContent=fa(String(Math.floor(t/60)).padStart(2,"0")+":"+String(t%60).padStart(2,"0"));
  }
  if(c.mode==="direct"&&now-c.lastStats>2900)monitor(c);
  if(c.mode==="relay"&&now-c.lastMedia>5500){
    c.connected=false;say(c,"در حال اتصال دوباره…");
    if(now-c.lastKeep>15000){c.lastKeep=now;sendSignal(c,"check");}
  }
  if(c.outgoing&&c.mode!=="direct"&&now-c.lastRestart>38000)restart(c);
  pumpSignals();
}
function ready(c,mode){
  if(!live(c))return;
  if(!c.start)c.start=Date.now();
  c.connected=true;c.mode=mode;c.lastMedia=Date.now();
  say(c,c.video?"تماس تصویری":"تماس صوتی");
}
const videoRules=front=>({facingMode:{ideal:front?"user":"environment"},width:{ideal:320,max:480},height:{ideal:240,max:360},
    frameRate:{ideal:lowMode()?3:8,max:10}});
async function capture(c){
  c.opening=true;createContext(c);
  const audio={channelCount:{ideal:1},echoCancellation:true,autoGainControl:true,noiseSuppression:true};
  let stream;
  try{
    try{stream=await navigator.mediaDevices.getUserMedia({audio,video:c.video?videoRules(true):false});}
    catch(err){
      if(!c.video)throw err;
      stream=await navigator.mediaDevices.getUserMedia({audio,video:false});c.cam=false;toast("دوربین در دسترس نیست. صدا برقرار می‌شود.");
    }
    if(!active(c)){stream.getTracks().forEach(t=>t.stop());return false;}
    c.local=stream;
    const hasCam=stream.getVideoTracks().length>0;
    c.cam=hasCam;
    $("self").srcObject=stream;$("self").hidden=!hasCam;
    $("mute").hidden=false;$("speaker").hidden=!native;$("speaker").classList.toggle("off",c.speaker);
    $("camera").hidden=!hasCam;$("flip").hidden=!hasCam;
    native?.call(true,hasCam);
    return true;
  }catch(err){
    if(active(c))stopCall(!c.outgoing,"اجازهٔ میکروفون را در تنظیمات برنامه بررسی کنید.");
    return false;
  }finally{c.opening=false;}
}
async function dial(p,video){
  if(call||!p)return;
  const c=newCall(p,video,true);
  if(await capture(c)){
    if(!active(c))return;
    sendSignal(c,"ring",{video});
    say(c,p.online?"در حال زنگ زدن…":"در انتظار پاسخ…");kick();
  }
}
$("answer").onclick=async()=>{
  const c=call;if(!c||c.outgoing||c.opening)return;
  $("answer").hidden=true;say(c,"در حال اتصال…");
  if(await capture(c)){
    if(!active(c))return;
    begin(c);sendSignal(c,"accept");kick();
  }
};
function begin(c){
  c.accepted=true;c.mode="joining";c.lastRestart=Date.now();c.lastMedia=Date.now();
  c.recover=()=>{c.ac?.resume().catch(()=>{});if(!live(c))return;
    if(c.mode!=="direct"){startRelay(c);if(c.outgoing&&Date.now()-c.lastRestart>6000)restart(c);}
  };
  say(c,"در حال برقراری تماس…");
  c.fallback=setTimeout(()=>{if(live(c)&&c.mode!=="direct")startRelay(c);},6200);
}
async function onSignal(p,s){
  if(!s||typeof s.cid!=="string"||!/^[a-f0-9]{24}$/.test(s.cid))return;
  if(s.kind==="ring"){
    if(call){if(call.id!==s.cid)sendSignal({p,id:s.cid},"busy");return;}
    newCall(p,!!s.video,false,s.cid);return;
  }
  const c=call;
  if(!c||c.id!==s.cid||c.p.id!==p.id){
    if(s.kind==="check")sendSignal({p,id:s.cid},"end");
    return;
  }
  switch(s.kind){
    case "end":case "busy":stopCall(false,s.kind==="busy"?"مخاطب در تماس است.":"تماس پایان یافت.");break;
    case "accept":
      if(c.outgoing&&!c.accepted&&c.local){begin(c);restart(c);}
      break;
    case "offer":
      if(live(c)&&!c.outgoing&&s.gen>=c.gen){c.gen=s.gen;negotiate(c,s.desc);}
      break;
    case "answer":
      if(live(c)&&c.outgoing&&c.pc&&s.gen===c.gen&&c.pc.signalingState==="have-local-offer"){
        try{await c.pc.setRemoteDescription(s.desc);await drainIce(c);}
        catch{startRelay(c);}
      }
      break;
    case "ice":
      if(live(c)&&s.gen===c.gen&&c.pc){
        if(!c.pc.remoteDescription)c.candidates.push(s.candidate);
        else await c.pc.addIceCandidate(s.candidate).catch(()=>{});
      }
      break;
    case "relay":if(live(c)&&c.mode!=="direct")startRelay(c,false);break;
    case "recover":if(live(c)&&c.outgoing&&Date.now()-c.lastRestart>6000)restart(c);break;
    case "camera":c.remotePaused=!s.on;showRemote(c);break;
    case "check":if(live(c))sendSignal(c,"alive",{route:c.mode});break;
    case "alive":if(live(c)&&s.route==="direct"&&c.mode==="relay"&&c.outgoing)restart(c);break;
  }
}
function showRemote(c){
  if(!active(c))return;
  const direct=c.mode==="direct"&&c.video&&!c.remotePaused&&c.remote.getVideoTracks().some(t=>t.readyState==="live"&&!t.muted);
  const via=c.mode==="relay"&&c.video&&!c.remotePaused&&c.gotImage;
  $("frame").hidden=!via;$("remote").classList.toggle("show",direct);
  $("call").classList.toggle("visual",!!(direct||via));
}
function tune(sdp){
  const opus=sdp.match(/a=rtpmap:(\d+) opus\/48000/i);
  if(!opus)return sdp;
  const payload=opus[1];
  const line=new RegExp("a=fmtp:"+payload+" ([^\\r\\n]+)");
  const params="minptime=20;useinbandfec=1;usedtx=1;stereo=0;sprop-stereo=0;maxaveragebitrate="+(lowMode()?7000:12000);
  if(line.test(sdp))sdp=sdp.replace(line,"a=fmtp:"+payload+" "+params);
  else sdp=sdp.replace(/(a=rtpmap:\d+ opus\/48000[^\r\n]*)/i,"$1\r\na=fmtp:"+payload+" "+params);
  if(!/a=ptime:/.test(sdp))sdp=sdp.replace(/(m=audio[^\r\n]+\r\n(?:c=[^\r\n]+\r\n)?)/,"$1a=ptime:60\r\n");
  return sdp;
}
async function drainIce(c){
  const pc=c.pc;
  for(const candidate of c.candidates.splice(0))await pc.addIceCandidate(candidate).catch(()=>{});
}
function restart(c){
  if(!live(c)||!c.outgoing||c.negotiating)return;
  c.gen++;c.lastRestart=Date.now();negotiate(c,null);
}
async function negotiate(c,offer){
  if(!live(c))return;
  c.negotiating=true;
  const gen=c.gen;
  let pc;
  try{
    if(c.pc){c.pc.onconnectionstatechange=null;c.pc.close();}
    c.remote=new MediaStream();$("remote").srcObject=c.remote;
    c.candidates=[];
    pc=c.pc=new RTCPeerConnection({iceServers:[
      {urls:"stun:stun.cloudflare.com:3478"},{urls:"stun:stun.l.google.com:19302"}
    ],bundlePolicy:"max-bundle"});
    const current=()=>live(c)&&c.pc===pc;
    let sent=false;
    pc.onicecandidate=e=>{if(current()&&sent&&e.candidate)sendSignal(c,"ice",{gen,candidate:e.candidate.toJSON()});};
    pc.ontrack=e=>{
      if(!current())return;
      c.remote.addTrack(e.track);
      e.track.onunmute=e.track.onmute=()=>showRemote(c);
      $("remote").play().catch(()=>{});showRemote(c);
    };
    function changed(){
      if(!current())return;
      const state=pc.connectionState||pc.iceConnectionState;
      if(state==="connected"||state==="completed"){
        stopRelay(c);c.lastStats=0;c.previous=null;ready(c,"direct");
        $("remote").muted=false;$("remote").play().catch(()=>{});
        showRemote(c);applyRate(c,c.level);clearTimeout(c.fallback);
      }else if(state==="failed"||state==="disconnected"){
        c.connected=false;say(c,"در حال اتصال دوباره…");startRelay(c);
        if(!c.outgoing)sendSignal(c,"recover");
        else if(Date.now()-c.lastRestart>7500)restart(c);
      }
    }
    pc.onconnectionstatechange=changed;pc.oniceconnectionstatechange=changed;
    c.senders=c.local.getTracks().map(track=>pc.addTrack(track,c.local));
    if(offer){await pc.setRemoteDescription(offer);await drainIce(c);}
    if(!current())return;
    const desc=offer?await pc.createAnswer():await pc.createOffer();
    desc.sdp=tune(desc.sdp);
    await pc.setLocalDescription(desc);
    if(pc.iceGatheringState!=="complete"){
      await Promise.race([wait(1400),new Promise(resolve=>{pc.onicegatheringstatechange=()=>{if(pc.iceGatheringState==="complete")resolve();};})]);
    }
    if(!current())return;
    sendSignal(c,offer?"answer":"offer",{gen,desc:pc.localDescription.toJSON()});sent=true;
    applyRate(c,c.level);
  }catch(e){
    if(live(c)&&c.gen===gen){console.warn("Using relay",e.name);startRelay(c);}
  }finally{if(c.gen===gen)c.negotiating=false;}
}
async function applyRate(c,level){
  if(!live(c))return;
  c.level=level;
  const fps=[1,3,6,9][level],bps=[10000,30000,72000,145000][level];
  for(const s of c.senders||[]){
    const v=s.track?.kind==="video";
    if(!s.track)continue;
    try{
      const p=s.getParameters();if(!p.encodings?.length)continue;
      for(const e of p.encodings){
        e.maxBitrate=v?bps:lowMode()||level===0?7000:12000;
        if(v){e.active=level>0;e.maxFramerate=fps;e.scaleResolutionDownBy=[3,2,1.5,1][level];}
      }
      if(v)p.degradationPreference="maintain-framerate";
      await s.setParameters(p);
    }catch{}
    if(v&&c.mode==="direct"){
      s.track.enabled=c.cam&&level>0;
      if(c.sentVideo!==(c.cam&&level>0)){c.sentVideo=c.cam&&level>0;sendSignal(c,"camera",{on:c.sentVideo});}
    }
  }
  if(c.mode==="direct")quality(c,!c.video?"صدای کم‌مصرف":!level?"تصویر مکث کرد تا صدا بماند":level===1?"تصویر کم‌مصرف":"کیفیت خودکار");
}
async function monitor(c){
  c.lastStats=Date.now();
  const pc=c.pc;if(!pc||!live(c))return;
  try{
    const reports=await pc.getStats();
    if(c.pc!==pc||c.mode!=="direct")return;
    let rtt=0,loss=0,available=Infinity,received=0;
    reports.forEach(s=>{
      if(s.type==="candidate-pair"&&s.state==="succeeded"&&(s.nominated||s.selected)){
        rtt=Math.max(rtt,s.currentRoundTripTime||0);
        available=s.availableOutgoingBitrate??Infinity;received+=s.bytesReceived||0;
      }
      if(s.type==="remote-inbound-rtp"){loss=Math.max(loss,s.fractionLost||0);rtt=Math.max(rtt,s.roundTripTime||0);}
    });
    if(received>0&&c.previous===received){
      if(++c.stalls>=3){c.stalls=0;startRelay(c);if(c.outgoing)restart(c);else sendSignal(c,"recover");return;}
    }else c.stalls=0;
    c.previous=received;
    const target=rtt>1.3||loss>.18||available<30000?0:rtt>.55||loss>.07||available<85000||lowMode()?1:rtt>.25||available<175000?2:3;
    if(target<c.level){c.good=0;applyRate(c,target);}
    else if(target>c.level){c.good=(c.good||0)+1;if(c.good>=3){c.good=0;applyRate(c,c.level+1);}}
    else c.good=0;
  }catch{}
}
// The OpusScript wrapper models every PCM byte as an unsigned 16-bit slot.
// Audio is captured in mono, downsampled to 8 kHz, then encoded in 60 ms frames.
class Speech {
  constructor(m,c){
    this.m=m;this.c=c;this.h=new m.OpusScriptHandler(8000,1,2048);
    this.h._encoder_ctl(4002,lowMode()?6000:7600);
    this.h._encoder_ctl(4016,1);this.h._encoder_ctl(4010,5);
    this.pcm=m._malloc(2304);this.op=m._malloc(1500);
    this.slab=new Uint16Array(m.HEAPU8.buffer,this.pcm,960);
    this.samples=new Int16Array(480);this.fill=0;this.phase=0;this.sum=0;this.count=0;
    this.frames=[];this.playAt=0;
    const ac=c.ac;
    this.source=ac.createMediaStreamSource(c.local);
    this.processor=ac.createScriptProcessor(2048,1,1);
    this.processor.onaudioprocess=e=>this.input(e.inputBuffer.getChannelData(0),ac.sampleRate);
    this.source.connect(this.processor);this.processor.connect(ac.destination);
  }
  input(x,rate){
    for(let i=0;i<x.length;i++){
      this.sum+=x[i];this.count++;this.phase+=8000;
      if(this.phase<rate)continue;
      this.phase-=rate;
      const a=this.c.muted?0:this.sum/this.count;
      this.sum=0;this.count=0;this.samples[this.fill++]=Math.max(-32768,Math.min(32767,a*32767));
      if(this.fill!==480)continue;
      this.fill=0;
      this.slab.set(new Uint8Array(this.samples.buffer));
      const size=this.h._encode(this.pcm,960,this.op,480);
      if(size>0&&size<256)this.frames.push(this.m.HEAPU8.slice(this.op,this.op+size));
      if(this.frames.length>24)this.frames.shift();
    }
  }
  play(packets){
    const ac=this.c.ac,pcm=[];
    for(const packet of packets){
      if(!packet.length||packet.length>255)continue;
      this.m.HEAPU8.set(packet,this.op);
      const n=this.h._decode(this.op,packet.length,this.pcm);
      if(n<=0||n>480)continue;
      const data=new Int16Array(Uint8Array.from(this.slab.subarray(0,n*2)).buffer);
      for(const x of data)pcm.push(x/32768);
    }
    if(!pcm.length)return;
    const buf=ac.createBuffer(1,pcm.length,8000);buf.getChannelData(0).set(pcm);
    const src=ac.createBufferSource();src.buffer=buf;src.connect(ac.destination);
    if(this.playAt<ac.currentTime)this.playAt=ac.currentTime+.12;
    if(this.playAt>ac.currentTime+1.8)return;
    if(this.playAt>ac.currentTime+.8)src.playbackRate.value=1.06;
    src.start(this.playAt);this.playAt+=buf.duration/src.playbackRate.value;
    this.c.frames+=packets.length;
  }
  close(){
    this.source.disconnect();this.processor.onaudioprocess=null;this.processor.disconnect();
    this.m.OpusScriptHandler.destroy_handler(this.h);this.m._free(this.op);this.m._free(this.pcm);
  }
}
function snapshot(c){
  const camera=$("self"),now=Date.now();
  if(!c.cam||!c.video||!camera.videoWidth||!c.camAvailable||now-c.lastShot<(lowMode()?2400:c.delay>550?1650:720))return null;
  if(c.delay>1300)return null;
  c.lastShot=now;
  const canvas=c.canvas||(c.canvas=document.createElement("canvas"));
  const scale=(lowMode()||c.delay>550?92:144)/Math.max(camera.videoWidth,camera.videoHeight);
  canvas.width=Math.round(camera.videoWidth*scale);canvas.height=Math.round(camera.videoHeight*scale);
  const ctx=canvas.getContext("2d");ctx.drawImage(camera,0,0,canvas.width,canvas.height);
  const txt=canvas.toDataURL("image/webp",.28);
  if(txt.length>7500||!txt.startsWith("data:image/webp"))return null;
  return bin(txt.split(",")[1]);
}
async function startRelay(c,notify=true){
  if(!live(c)||c.relay)return;
  const r=c.relay={};
  c.mode="relay";c.lastShot=0;c.delay=360;c.camAvailable=!!c.local.getVideoTracks().length;
  if(c.camAvailable)c.local.getVideoTracks()[0].enabled=c.cam;
  $("remote").muted=true;showRemote(c);
  if(notify)sendSignal(c,"relay");
  if(c.video)sendSignal(c,"camera",{on:c.cam});
  quality(c,"مسیر پشتیبان · اولویت با صدا");
  try{
    const m=await loadOpus();
    if(!live(c)||c.relay!==r)return;
    createContext(c);r.speech=new Speech(m,c);
    c.seq=c.seq||0;c.received=c.received||0;
    relayLoop(c,r);
  }catch(err){
    console.warn("Audio codec unavailable",err.name,err.message);
    if(active(c)&&c.relay===r){
      stopRelay(c);say(c,"در حال تلاش دوباره…");
      c.fallback=setTimeout(()=>{if(live(c)&&c.mode!=="direct")startRelay(c);},3500);
    }
  }
}
function stopRelay(c){
  if(c.relay){c.relay.speech?.close();c.relay=null;}
  c.gotImage=false;
}
async function relayLoop(c,r){
  const valid=()=>live(c)&&c.relay===r;
  while(valid()){
    const interval=lowMode()?540:Math.min(780,Math.max(300,c.delay*.9));
    await wait(Math.max(25,interval-(Date.now()-(r.last||Date.now()))));
    if(!valid())break;
    r.last=Date.now();
    try{
      const audio=r.speech.frames.splice(0),pic=snapshot(c);
      const data=new Uint8Array(1+audio.reduce((n,a)=>n+a.length+1,0)+(pic?.length||0));
      data[0]=audio.length;let offset=1;
      for(const frame of audio){data[offset++]=frame.length;data.set(frame,offset);offset+=frame.length;}
      if(pic)data.set(pic,offset);
      const seq=++c.seq;
      const body=await seal(c.p,"media/"+c.id+"/"+profile.id+"/"+seq,data);
      if(!valid())break;
      const frames=await rpc("media",{to:c.p.id,cid:c.id,seq,after:c.received,body},5200);
      if(!valid())break;
      c.txBytes+=body.length;
      c.delay=.7*c.delay+.3*(Date.now()-r.last);
      for(const f of frames){
        if(f.seq<=c.received)continue;
        const buf=await openPacket(c.p,"media/"+c.id+"/"+c.p.id+"/"+f.seq,f.body);
        if(!valid())break;
        c.received=f.seq;c.rxBytes+=f.body.length;
        const audio=[];let at=1;
        if(buf[0]>24)continue;
        for(let i=0;i<buf[0];i++){const n=buf[at++];if(!n||at+n>buf.length)throw Error("packet");audio.push(buf.slice(at,at+n));at+=n;}
        r.speech.play(audio);
        if(at<buf.length&&c.video){
          $("frame").src="data:image/webp;base64,"+b64(buf.subarray(at));c.gotImage=true;showRemote(c);
        }
        ready(c,"relay");quality(c,c.video&&c.delay>1300?"تصویر مکث کرد تا صدا بماند":"مسیر پشتیبان · صدای کم‌مصرف");
      }
    }catch(err){if(valid()){c.delay=Math.min(2400,c.delay+300);await wait(200);}}
  }
}
function stopCall(tell=true,msg=""){
  const c=call;if(!c)return;
  c.ended=true;call=null;clearInterval(c.clock);clearTimeout(c.fallback);
  navigator.vibrate?.(0);
  write("closedCalls",[...read("closedCalls",[]),c.id].slice(-24));
  for(let i=signalQueue.length-1;i>=0;i--)if(signalQueue[i].msg.cid===c.id)signalQueue.splice(i,1);
  if(tell&&profile)sendSignal(c,"end");
  if(profile&&c.seq)rpc("clear",{cid:c.id,to:c.p.id}).catch(()=>{});
  stopRelay(c);c.pc?.close();c.local?.getTracks().forEach(t=>t.stop());c.ac?.close().catch(()=>{});
  $("self").srcObject=null;$("remote").srcObject=null;$("frame").removeAttribute("src");
  $("call").hidden=true;native?.call(false,false);
  if(msg)toast(msg);kick();
}
$("hang").onclick=()=>stopCall();
$("mute").onclick=()=>{
  if(!call?.local)return;call.muted=!call.muted;
  call.local.getAudioTracks().forEach(t=>t.enabled=!call.muted);$("mute").classList.toggle("off",call.muted);
};
$("speaker").onclick=()=>{if(call){call.speaker=!call.speaker;native?.speaker(call.speaker);$("speaker").classList.toggle("off",call.speaker);}};
$("camera").onclick=()=>{
  const c=call;if(!c?.local)return;c.cam=!c.cam;
  const on=c.cam&&(c.mode!=="direct"||c.level>0);
  c.local.getVideoTracks().forEach(t=>t.enabled=on);$("camera").classList.toggle("off",!c.cam);$("self").hidden=!c.cam;
  c.sentVideo=on;sendSignal(c,"camera",{on});
};
$("flip").onclick=async()=>{
  const c=call;if(!c?.local||!c.cam)return;
  const old=c.local.getVideoTracks()[0];if(!old)return;
  try{
    const stream=await navigator.mediaDevices.getUserMedia({video:videoRules(!c.front)});
    const next=stream.getVideoTracks()[0];
    if(!active(c)){next.stop();return;}
    const sender=c.senders?.find(s=>s.track===old);
    if(sender)await sender.replaceTrack(next);
    c.local.removeTrack(old);c.local.addTrack(next);old.stop();c.front=!c.front;
    $("self").srcObject=c.local;$("self").style.transform=c.front?"scaleX(-1)":"none";
  }catch{toast("تعویض دوربین ممکن نیست.");}
};
window.addEventListener("pagehide",()=>{if(call)stopCall();});
