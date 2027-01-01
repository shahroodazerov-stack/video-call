"use strict";
const $ = id => document.getElementById(id);
const svg = name => '<svg aria-hidden="true"><use href="#'+name+'"/></svg>';
let native = null;
window.addEventListener("message",event=>{
  if(native || event.data!=="room-ui" || event.ports.length!==1 || (event.source && event.source!==window))return;
  if(event.origin && event.origin!=="null" && event.origin!==location.origin)return;
  const port=event.ports[0];
  const send=(...args)=>port.postMessage(JSON.stringify(args));
  native={
    state:data=>port.postMessage('["state",'+data+']'),
    notice:msg=>send("notice",msg),
    classic:()=>send("classic"),
    call:(active,video)=>send("call",active,video),
    speaker:active=>send("speaker",active)
  };
  document.documentElement.classList.add("engine");
  $("classic").hidden=false;
  observeNative();
});
const fa = n => String(n).replace(/[0-9]/g,d=>"۰۱۲۳۴۵۶۷۸۹"[d]);
const digits = s => s.replace(/[٠-٩۰-۹]/g,d=>d.charCodeAt(0)&15).replace(/[\s-]/g,"");
const randomHex = n => Array.from(crypto.getRandomValues(new Uint8Array(n)),v=>v.toString(16).padStart(2,"0")).join("");
const b64 = bytes => btoa(String.fromCharCode(...bytes));
const bin = txt => Uint8Array.from(atob(txt),c=>c.charCodeAt(0));
const utf = new TextEncoder(), decode = new TextDecoder();
const read = (k,d) => {try{return JSON.parse(localStorage.getItem(k)) ?? d;}catch{return d;}};
const write = (k,v) => localStorage.setItem(k,JSON.stringify(v));
const wait = ms => new Promise(r=>setTimeout(r,ms));
let profile=read("member",null), device=read("identity",null), keys=new Map();
let people=read("people",[]), chats=read("conversation",[]), pending=read("unsent",[]), unread=read("unread",{}), cursor=read("cursor",0);
let selected=null, timer=0,polling=false,sending=false,tag="", failures=0, online=false, toastTimer, step=0, code="", pass="";
let call=null;
const signalQueue = [];
function toast(msg) {
  if(native){native.notice(msg);return;}
  clearTimeout(toastTimer); $("toast").textContent=msg;$("toast").hidden=false;
  toastTimer=setTimeout(()=>$("toast").hidden=true,4200);
}
function screen(id) {for(const name of ["login","home","chatView"])$(name).hidden=name!==id;}
function member(n){return people.find(p=>p.id===n);}
async function identity(){
  if(device)return device;
  const pair=await crypto.subtle.generateKey({name:"ECDH",namedCurve:"P-256"},true,["deriveKey"]);
  device={secret:randomHex(32),priv:await crypto.subtle.exportKey("jwk",pair.privateKey),
    pub:b64(new Uint8Array(await crypto.subtle.exportKey("raw",pair.publicKey)))};
  write("identity",device);return device;
}
async function pairKey(p){
  if(keys.has(p.pub))return keys.get(p.pub);
  const algo={name:"ECDH",namedCurve:"P-256"};
  const priv=await crypto.subtle.importKey("jwk",device.priv,algo,false,["deriveKey"]);
  const pub=await crypto.subtle.importKey("raw",bin(p.pub),algo,false,[]);
  const key=await crypto.subtle.deriveKey({name:"ECDH",public:pub},priv,{name:"AES-GCM",length:256},false,["encrypt","decrypt"]);
  keys.set(p.pub,key);return key;
}
async function seal(p,aad,plain){
  const iv=crypto.getRandomValues(new Uint8Array(12));
  const buf=await crypto.subtle.encrypt({name:"AES-GCM",iv,additionalData:utf.encode(aad)},await pairKey(p),plain);
  const packet=new Uint8Array(buf.byteLength+12);packet.set(iv);packet.set(new Uint8Array(buf),12);
  return b64(packet);
}
async function openPacket(p,aad,body){
  const bytes=bin(body);
  return new Uint8Array(await crypto.subtle.decrypt({name:"AES-GCM",iv:bytes.slice(0,12),additionalData:utf.encode(aad)},await pairKey(p),bytes.subarray(12)));
}
async function rpc(op,b={},timeout=12500){
  const controller=new AbortController(), deadline=setTimeout(()=>controller.abort(),timeout);
  try{
    const response=await fetch("/r",{method:"POST",cache:"no-store",credentials:"omit",redirect:"error",headers:{"Content-Type":"application/json"},
      body:JSON.stringify({op,t:profile?.t,...b}),signal:controller.signal});
    const data=await response.json();
    if(!response.ok)throw Object.assign(new Error(data.error||"server"),{status:response.status});
    return data;
  }finally{clearTimeout(deadline);}
}
function entry(n){
  step=n;
  screen("login");
  const f=$("input");
  $("stepTitle").textContent=["شمارهٔ سرور","گذرواژه","نام شما"][n];
  $("stepHint").textContent=["شمارهٔ شش‌رقمی سرور را وارد کنید.","گذرواژهٔ سرور "+fa(code)+" را وارد کنید.","این نام برای اعضای سرور دیده می‌شود."][n];
  $("next").textContent=n===2?"ورود به سرور":"ادامه";
  $("startBack").hidden=n===0;$("eyeButton").hidden=n!==1;$("error").textContent="";
  document.querySelectorAll(".steps i").forEach((el,i)=>el.classList.toggle("on",i===n));
  f.className=n===2?"name":"";f.type=n===1?"password":"text";f.inputMode=n===2?"text":"numeric";
  f.setAttribute("aria-label",$("stepTitle").textContent);
  f.dir=n===2?"auto":"ltr";f.maxLength=[6,24,40][n];
  f.placeholder=["۰۰۰۰۰۰","•••••••","نام خود را بنویسید"][n];
  f.value=n===0?code:n===1?"":read("lastName","");if(n) f.focus();
}
$("eyeButton").onclick=()=>{$("input").type=$("input").type==="password"?"text":"password";};
$("startBack").onclick=()=>{pass="";entry(Math.max(0,step-1));};
$("join").onsubmit=async e=>{
  e.preventDefault();if($("next").disabled)return;
  let v=$("input").value.trim();
  if(step===0){
    code=digits(v);
    if(!/^\d{6}$/.test(code)){$("error").textContent="شماره باید شش رقم باشد.";return;}
    return entry(1);
  }
  if(step===1){pass=digits(v);if(!pass)return;return entry(2);}
  if(!v)return;
  $("next").disabled=true;$("next").textContent="در حال پیوستن…";$("error").textContent="";
  try{
    const d=await identity(), t=randomHex(32);
    const user=await rpc("join",{t,code,pass,name:v,pub:d.pub,device:d.secret},20000);
    profile={...user,t,code};pass="";$("input").value="";
    write("member",profile);write("lastName",profile.name);home();kick();
  }catch(err){
    if(err.status===403){pass="";entry(0);$("error").textContent="شماره یا گذرواژه درست نیست.";}
    else $("error").textContent=({taken:"این نام قبلاً انتخاب شده است.",name:"یک نام معتبر بنویسید.",wait:"دو دقیقه دیگر دوباره تلاش کنید.",identity:"شناسهٔ دستگاه نامعتبر است."})[err.message]||"اتصال برقرار نشد. دوباره تلاش کنید.";
  }finally{$("next").disabled=false;$("next").textContent=step===2?"ورود به سرور":"ادامه";}
};
function avatar(el,p){
  el.textContent=Array.from(p.name)[0]||"";
  el.classList.toggle("live",!!p.online);
  const hue=(p.id*43+140)%360;
  el.style.background="hsl("+hue+",38%,23%)";el.style.color="hsl("+hue+",78%,83%)";
}
function home(){
  if(!profile)return;
  selected=null;screen("home");
  $("myName").textContent=profile.name;$("me").textContent=Array.from(profile.name)[0];$("code").textContent=fa(profile.code);
  renderPeople();status();
}
function status(){
  $("status").textContent=online?"متصل · "+fa(people.filter(p=>p.online).length)+" نفر آنلاین":failures?"اتصال دوباره…":"در حال اتصال…";
  $("status").classList.toggle("online",online);
  if(selected) $("peerStatus").textContent=!online?"اتصال دوباره…":selected.online?"آنلاین":"آفلاین";
}
function empty(el,msg){
  const box=document.createElement("div");box.className="empty";box.innerHTML=svg("chat");box.append(msg);el.append(box);
}
function renderPeople(){
  const box=$("members");box.textContent="";
  if(!people.length)empty(box,online?"هنوز عضو دیگری وارد نشده است.":"در حال دریافت فهرست اعضا…");
  const list=[...people].sort((a,b)=>b.online-a.online||a.name.localeCompare(b.name,"fa"));
  for(const p of list){
    const row=document.createElement("div");row.className="person";
    row.innerHTML='<button class="info"><span class="avatar"></span><span class="grow"><h2></h2><small></small></span></button><span class="badge" hidden></span><button class="icon audio" aria-label="تماس صوتی">'+svg("phone")+'</button><button class="icon video" aria-label="تماس تصویری">'+svg("video")+'</button>';
    avatar(row.querySelector(".avatar"),p);row.querySelector("h2").textContent=p.name;
    const last=[...chats,...pending].reverse().find(m=>m.peer===p.id);
    row.querySelector("small").textContent=last?last.text:p.online?"آنلاین":"آفلاین";
    const badge=row.querySelector(".badge");badge.hidden=!unread[p.id];badge.textContent=fa(unread[p.id]||0);
    row.querySelector(".info").onclick=()=>chat(p);
    row.querySelector(".audio").onclick=()=>dial(p,false);row.querySelector(".video").onclick=()=>dial(p,true);
    box.append(row);
  }
}
function chat(p){
  selected=p;screen("chatView");avatar($("peerIcon"),p);$("peerName").textContent=p.name;status();
  unread[p.id]=0;write("unread",unread);
  $("draft").value=read("draft"+p.id,"");renderMessages(true);kick();
}
function renderMessages(force=false){
  if(!selected)return;
  const box=$("messages"), bottom=box.scrollHeight-box.scrollTop-box.clientHeight<90;
  box.textContent="";
  const list=chats.concat(pending.filter(m=>!chats.some(row=>row.nonce===m.nonce))).filter(m=>m.peer===selected.id);
  if(!list.length)empty(box,"اولین پیام را بفرستید.");
  for(const m of list){
    const el=document.createElement("div");el.className="bubble"+(m.mine?"":" other");
    const content=document.createElement("div");content.dir="auto";content.textContent=m.text;
    const time=document.createElement("small");
    time.textContent=new Date(m.ts).toLocaleTimeString("fa-IR",{hour:"2-digit",minute:"2-digit"})+(m.mine?(m.queued?"  ◷":"  ✓"):"");
    el.append(content,time);box.append(el);
  }
  if(force||bottom)box.scrollTop=box.scrollHeight;
}
$("goBack").onclick=home;
$("voice").onclick=()=>dial(selected,false);$("cam").onclick=()=>dial(selected,true);
$("settings").onclick=()=>{$("options").hidden=false;};
$("closeMenu").onclick=()=>{$("options").hidden=true;};
$("classic").hidden=!native;$("classic").onclick=()=>{$("options").hidden=true;native.classic();};
$("low").checked=read("low",false);
$("low").onchange=()=>write("low",$("low").checked);
function resetSession(){
  clearTimeout(timer);profile=null;selected=null;online=false;tag="";pass="";signalQueue.length=0;
  localStorage.removeItem("member");$("options").hidden=true;
  if(call)stopCall(false);entry(0);
}
$("logout").onclick=()=>{rpc("leave").catch(()=>{});resetSession();};
$("draft").oninput=()=>{
  const el=$("draft");el.style.height="auto";el.style.height=Math.min(el.scrollHeight+2,120)+"px";
  if(selected)write("draft"+selected.id,el.value);
};
$("composer").onsubmit=e=>{
  e.preventDefault();const text=$("draft").value.trim();
  if(!selected||!text)return;
  if(pending.length>=100){toast("صف پیام‌ها پر است. منتظر اتصال بمانید.");return;}
  pending.push({peer:selected.id,nonce:randomHex(12),ts:Date.now(),text,mine:true,queued:true});
  write("unsent",pending);$("draft").value="";$("draft").oninput();renderMessages(true);flush();
};
const aad=(from,to,type,nonce)=>[from,to,type,nonce].join("/");
async function post(p,type,nonce,text){
  const body=await seal(p,aad(profile.id,p.id,type,nonce),utf.encode(text));
  return rpc("send",{to:p.id,type,nonce,body},type?7000:16000);
}
async function flush(){
  if(sending||!profile)return;
  sending=true;
  try{
    while(profile&&pending.length){
      const m=pending[0],p=member(m.peer);if(!p)break;
      await post(p,0,m.nonce,m.text);
      if(!chats.some(r=>r.nonce===m.nonce)){chats.push({...m,queued:false});saveChats();}
      pending.shift();write("unsent",pending);renderMessages();renderPeople();
    }
  }catch{online=false;status();}finally{sending=false;}
}
function saveChats(){chats=chats.slice(-400);write("conversation",chats);}
async function receive(e,now){
  const mine=e.src===profile.id,p=member(mine?e.dst:e.src);if(!p)return;
  if(!e.type&&chats.some(m=>m.nonce===e.nonce))return;
  const text=decode.decode(await openPacket(p,aad(e.src,e.dst,e.type,e.nonce),e.body));
  if(e.type===1){
    const s=JSON.parse(text);
    if(s.kind==="ring"&&now-e.ts>40000)return;
    if(s.kind==="ring"&&read("closedCalls",[]).includes(s.cid))return;
    await onSignal(p,s);return;
  }
  chats.push({peer:p.id,nonce:e.nonce,ts:e.ts,text,mine});
  if(!mine&&selected?.id!==p.id){
    unread[p.id]=(unread[p.id]||0)+1;
    if(selected)toast("پیام تازه از "+p.name);
  }
}
function sendSignal(c,kind,extra={}){
  const msg={kind,cid:c.id,...extra};
  signalQueue.push({p:c.p,nonce:randomHex(12),msg,until:Date.now()+(kind==="end"?55000:40000)});
  pumpSignals();
}
let pumping=false;
async function pumpSignals(){
  if(pumping)return;pumping=true;
  try{
    while(signalQueue.length&&profile){
      const item=signalQueue[0];
      if(Date.now()>item.until){signalQueue.shift();continue;}
      try{await post(item.p,1,item.nonce,JSON.stringify(item.msg));}
      catch{break;}
      if(signalQueue[0]===item)signalQueue.shift();
    }
  }finally{pumping=false;}
}
function kick(delay=0){
  if(!profile)return;clearTimeout(timer);timer=setTimeout(poll,delay);
}
async function poll(){
  if(!profile||polling)return;
  polling=true;const auth=profile.t;let again=false;
  try{
    const r=await rpc("poll",{after:cursor,tag},call?8000:16000);
    if(profile?.t!==auth)return;
    const was=online;online=true;failures=0;
    if(r.p){
      people=r.p;tag=r.tag;write("people",people);
      if(selected){selected=member(selected.id)||selected;avatar($("peerIcon"),selected);$("peerName").textContent=selected.name;}
    }
    for(const e of r.e){
      try{await receive(e,r.now);}catch(ex){console.warn("Unable to process room event",ex.name);}
      cursor=Math.max(cursor,e.id);
    }
    if(r.e.length){saveChats();write("cursor",cursor);write("unread",unread);renderMessages();again=r.e.length>=40;}
    if(r.p||r.e.length||!was)renderPeople();
    status();pumpSignals();flush();
  }catch(err){
    if(profile?.t!==auth)return;
    if(err.status===401){resetSession();toast("دوباره وارد سرور شوید.");return;}
    failures++;online=false;status();
  }finally{
    polling=false;
    if(profile)kick(again?10:failures?Math.min(12000,700*Math.pow(1.6,failures)):call?(call.connected?2300:850):selected?1800:document.hidden?8000:3200);
  }
}
window.resumeRoom=()=>{kick();pumpSignals();flush();if(call&&call.recover)call.recover();};
window.addEventListener("online",window.resumeRoom);
window.addEventListener("offline",()=>{online=false;failures++;status();});
document.addEventListener("visibilitychange",()=>{if(!document.hidden)window.resumeRoom();});
window.roomBack=()=>{
  if(call){toast("برای خروج، تماس را پایان دهید.");return true;}
  if(!$("options").hidden){$("options").hidden=true;return true;}
  if(selected){home();return true;}
  if(!profile&&step>0){$("startBack").click();return true;}
  return false;
};
window.addEventListener("DOMContentLoaded",()=>{if(profile&&device){home();kick();}else entry(0);});

// The native Compose screens consume only the room's presentation state.
// Secrets, private keys and call negotiation never cross this boundary.
function observeNative(){
  let lastState="",scheduled=false;
  const clockLabel=ts=>new Date(ts).toLocaleTimeString("fa-IR",{hour:"2-digit",minute:"2-digit"});
  const publish=()=>{
    scheduled=false;
    const state={ready:true,step,id:profile?.id||0,initial:step===1?"":$("input").value,hint:$("stepHint").textContent,
      busy:$("next").disabled,error:$("error").textContent,low:$("low").checked};
    if(call){
      state.call={name:call.p.name,id:call.p.id,incoming:!call.outgoing&&!call.accepted&&!call.opening,
        status:$("callState").textContent,time:$("time").textContent,quality:$("quality").textContent,
        visual:$("call").classList.contains("visual"),video:call.video,speaker:call.speaker,cam:call.cam,muted:call.muted};
    }else if(profile){
      state.name=profile.name;state.code=fa(profile.code);state.status=$("status").textContent;
      const history=chats.concat(pending.filter(m=>!chats.some(k=>k.nonce===m.nonce)));
      if(selected){
        state.peer={id:selected.id,name:selected.name,online:selected.online};state.peerStatus=$("peerStatus").textContent;
        state.messages=history.filter(m=>m.peer===selected.id).map(m=>({...m,time:clockLabel(m.ts)}));
        state.draft=$("draft").value;
      }else{
        const latest=new Map(history.map(m=>[m.peer,m]));
        state.p=people.map(p=>{
          const m=latest.get(p.id);
          return {id:p.id,name:p.name,online:p.online,unread:unread[p.id]||0,last:m?.text?.slice(0,110)||"",time:m?clockLabel(m.ts):""};
        });
      }
    }
    const data=JSON.stringify(state);
    if(data!==lastState){lastState=data;native.state(data);}
  };
  const changed=()=>{if(!scheduled){scheduled=true;queueMicrotask(publish);}};
  new MutationObserver(changed).observe(document.querySelector("main"),{subtree:true,childList:true,attributes:true,attributeFilter:["hidden","class","disabled"]});
  window.act=(kind,value)=>{
    if(kind==="join"){$("input").value=value;$("join").onsubmit({preventDefault(){}});}
    else if(kind==="chat"){const p=member(Number(value));if(p)chat(p);}
    else if(kind==="send"){$("draft").value=value;$("composer").onsubmit({preventDefault(){}});}
    else if(["startBack","goBack","voice","cam","answer","hang","speaker","mute","camera","flip","classic","logout","low"].includes(kind))$(kind).click();
    changed();
  };
  changed();
}
