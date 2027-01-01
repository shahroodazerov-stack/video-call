// A single password-gated room. D1 stores only ciphertext for messages and media.
const enc = new TextEncoder();
const json = (data, status = 200) => Response.json(data, {status, headers: {
  "Cache-Control":"no-store", "X-Content-Type-Options":"nosniff", "Referrer-Policy":"no-referrer"
}});
const fail = (status, error) => json({error}, status);
const token = s => typeof s === "string" && /^[a-f0-9]{64}$/.test(s);
const id = s => typeof s === "string" && /^[a-f0-9]{24}$/.test(s);
const valid = n => Number.isSafeInteger(n) && n >= 0;
const cipher = (s,max) => typeof s === "string" && s.length <= max && /^[A-Za-z0-9+/]{37,}={0,2}$/.test(s);
async function digest(s) {
  return btoa(String.fromCharCode(...new Uint8Array(await crypto.subtle.digest("SHA-256",enc.encode(s)))));
}
// The laptop runs the room while reachable. With no inbound ports it collects
// authenticated requests over a private outbound connection. Streaming audio
// and video never wait for the laptop or travel via its home uplink.
const pause=ms=>new Promise(resolve=>setTimeout(resolve,ms));
const newID=()=>crypto.randomUUID().replaceAll("-","");
async function route(q,ctx,data) {
  const host=await q("SELECT instance FROM host_link WHERE id=1 AND expires>?",Date.now()).first();
  if(!host) return "cloud";
  const job=newID();
  await q("INSERT INTO host_work VALUES (?,?,?,?,NULL)",job,host.instance,Date.now(),JSON.stringify(data)).run();
  try {
    // Bound the wait even if the home network vanished mid-request.
    for(let n=0;n<12;n++) {
      await pause(n<5?135:245);
      const row=await q("SELECT verdict FROM host_work WHERE id=?",job).first();
      if(!row)break;
      if(row.verdict!==null) return row.verdict ? "laptop" : "denied";
    }
    return "cloud";
  } finally {
    ctx.waitUntil(q("DELETE FROM host_work WHERE id=?",job).run());
  }
}
async function hostRequest(request,env,b,q){
  const key=request.headers.get("X-Room-Host")||"";
  if(!token(key)||!token(env.HOST_KEY)||await digest(key)!==await digest(env.HOST_KEY))return fail(403,"host");
  if(!token(b.instance))return fail(400,"instance");
  const now=Date.now(), inst=b.instance;
  if(b.op==="off"){
    await env.DB.batch([q("DELETE FROM host_link WHERE id=1 AND instance=?",inst),q("DELETE FROM host_work WHERE instance=?",inst)]);
    return json({ok:true});
  }
  if(!["sync","kick"].includes(b.op))return fail(400,"op");
  // One active laptop at a time. Expired leases can be replaced on restart.
  const lease=await q("INSERT INTO host_link(id,instance,expires) VALUES(1,?,?) ON CONFLICT(id) DO UPDATE SET instance=excluded.instance,expires=excluded.expires WHERE instance=? OR expires<=? RETURNING instance",inst,now+16000,inst,now).first();
  if(!lease)return fail(409,"busy");
  if(b.op==="kick"){
    if(!valid(b.id)||!b.id)return fail(400,"id");
    await env.DB.batch([q("UPDATE members SET session=NULL WHERE id=?",b.id),q("DELETE FROM packets WHERE src=? OR dst=?",b.id,b.id)]);
    return json({ok:true});
  }
  const updates=[];
  for(const r of (Array.isArray(b.replies)?b.replies.slice(0,24):[])){
    if(r && typeof r.id==="string" && /^[a-f0-9]{32}$/.test(r.id) && typeof r.allow==="boolean")
      updates.push(q("UPDATE host_work SET verdict=? WHERE id=? AND instance=? AND verdict IS NULL",r.allow?1:0,r.id,inst));
  }
  if(updates.length)await env.DB.batch(updates);
  let work=[];
  for(let i=0;i<(b.quick?1:18);i++){
    if(i)await pause(260);
    const pending=await q("SELECT id,data FROM host_work WHERE instance=? AND verdict IS NULL AND created>? ORDER BY created LIMIT 24",inst,Date.now()-3000).all();
    work=pending.results.map(w=>({id:w.id,...JSON.parse(w.data)}));
    if(work.length)break;
  }
  const t=Date.now();
  const [people,messages,media]=await env.DB.batch([
    q("SELECT id,name,seen,joined,CASE WHEN session IS NOT NULL AND seen>? THEN 1 ELSE 0 END AS online FROM members ORDER BY online DESC,seen DESC",t-45000),
    q("SELECT src,COUNT(*) AS total,SUM(length(body)) AS bytes FROM events WHERE type=0 GROUP BY src"),
    q("SELECT count(DISTINCT cid) AS calls,COUNT(*) AS packets,coalesce(SUM(length(body)),0) AS bytes FROM packets WHERE ts>?",t-6000),
    q("DELETE FROM host_work WHERE created<?",t-15000)
  ]);
  return json({code:env.ROOM_CODE,work,members:people.results,traffic:messages.results,media:media.results[0],now:t});
}

async function handle(request,env,ctx) {
  const u = new URL(request.url);
  if (request.method==="GET" && u.pathname==="/health") {
    const ok = !!(env.ROOM_CODE && env.ROOM_PASSWORD && await env.DB.prepare("SELECT 1 FROM members LIMIT 0").all());
    const link=await env.DB.prepare("SELECT 1 FROM host_link WHERE expires>?").bind(Date.now()).first();
    return json({ok,version:2,host:link?"laptop":"cloud"},ok?200:503);
  }
  if (request.method==="GET" && u.pathname==="/") return new Response("پیام‌رسان • سرور تماس", {headers:{"Content-Type":"text/plain; charset=utf-8"}});
  if (request.method!=="POST" || !["/r","/host"].includes(u.pathname)) return fail(404,"missing");
  const origin=request.headers.get("Origin");
  if (origin && origin!==u.origin) return fail(403,"origin");
  if (Number(request.headers.get("Content-Length"))>40000) return fail(413,"size");
  let b;
  try {const raw=await request.text(); if(raw.length>40000) return fail(413,"size"); b=JSON.parse(raw)} catch {return fail(400,"json")}
  const db=env.DB, q=(s,...args)=>args.length?db.prepare(s).bind(...args):db.prepare(s);
  if(u.pathname==="/host" && b) return hostRequest(request,env,b,q);
  if (!b || !token(b.t)) return fail(401,"auth");
  const now=Date.now(), session=await digest(b.t);
  if (b.op==="join") {
    const ip=await digest((request.headers.get("CF-Connecting-IP")||"unavailable")+"#"+env.ROOM_PASSWORD);
    const attempts=await q("SELECT n FROM limits WHERE ip=? AND until_ms>?",ip,now).first();
    if(attempts?.n>=10) return fail(429,"wait");
    if(!env.ROOM_CODE || !env.ROOM_PASSWORD || b.code!==env.ROOM_CODE || b.pass!==env.ROOM_PASSWORD){
      await q("INSERT INTO limits VALUES(?,1,?) ON CONFLICT(ip) DO UPDATE SET n=CASE WHEN until_ms<=? THEN 1 ELSE n+1 END,until_ms=CASE WHEN until_ms<=? THEN excluded.until_ms ELSE until_ms END",ip,now+120000,now,now).run();
      return fail(403,"credentials");
    }
    if (!token(b.device)||typeof b.name!=="string"||typeof b.pub!=="string"||!/^B[A-Za-z0-9+/]{86}=$/.test(b.pub)) return fail(400,"identity");
    const name=b.name.normalize("NFKC").replace(/[\u0000-\u001f\u007f-\u009f\u200b\u200e\u200f\u202a-\u202e\u2066-\u2069]/g,"").trim().replace(/\s+/g," ");
    if(!name||name.length>40||!/[\p{L}\p{N}]/u.test(name))return fail(400,"name");
    const dev=await digest(b.device);
    const existing=await q("SELECT id,device,pub FROM members WHERE name=? OR pub=? OR device=?",name,b.pub,dev).all();
    if(existing.results.some(r=>r.device!==dev || r.pub!==b.pub)) return fail(409,"taken");
    const via=await route(q,ctx,{kind:"join",name});
    if(via==="denied")return fail(423,"closed");
    await q("INSERT OR IGNORE INTO members(name,device,pub,session,seen) VALUES(?,?,?,?,?)",name,dev,b.pub,session,now).run();
    const me=await q("UPDATE members SET name=?,session=?,seen=?,joined=? WHERE device=? AND pub=? RETURNING id,name",name,session,now,now,dev,b.pub).first();
    if(!me)return fail(409,"taken");
    ctx.waitUntil(q("DELETE FROM limits WHERE until_ms<=?",now).run());
    return json({...me,via});
  }
  const me=await q("SELECT id,seen FROM members WHERE session=?",session).first();
  if(!me)return fail(401,"auth");
  const src=me.id, dst=b.to;
  if(b.op==="leave"){
    await q("UPDATE members SET seen=?,session=NULL WHERE id=? AND session=?",now,src,session).run();
    return json({ok:true});
  }
  if(b.op==="remove"){
    if(!token(b.device))return fail(403,"auth");
    const dev=await digest(b.device);
    if(!await q("SELECT id FROM members WHERE id=? AND device=?",src,dev).first())return fail(403,"auth");
    await db.batch([q("DELETE FROM events WHERE src=? OR dst=?",src,src),q("DELETE FROM packets WHERE src=? OR dst=?",src,src),q("DELETE FROM members WHERE id=?",src)]);
    return json({ok:true});
  }
  if(b.op==="poll"){
    if(!valid(b.after))return fail(400,"cursor");
    const queries=[
      q("SELECT id,src,dst,type,nonce,body,ts FROM events WHERE id>? AND (dst=? OR (src=? AND type=0)) AND (type=0 OR ts>?) ORDER BY id LIMIT 40",b.after,src,src,now-60000),
      q("SELECT id,name,pub,CASE WHEN session IS NOT NULL AND seen>? THEN 1 ELSE 0 END AS online FROM members WHERE id<>? ORDER BY id",now-45000,src)
    ];
    if(me.seen<now-14000) queries.push(q("UPDATE members SET seen=? WHERE id=?",now,src));
    const [events,people]=await db.batch(queries);
    const tag=(await digest(JSON.stringify(people.results))).slice(0,12);
    if(me.seen<now-14000)ctx.waitUntil(db.batch([q("DELETE FROM events WHERE type=1 AND ts<?",now-65000),q("DELETE FROM packets WHERE ts<?",now-12000)]));
    return json({e:events.results,...(b.tag===tag?{}:{p:people.results,tag}),now});
  }
  if(!valid(dst)||!dst||dst===src)return fail(400,"peer");
  if(b.op==="send"){
    if(![0,1].includes(b.type)||!id(b.nonce)||!cipher(b.body,b.type?31000:12500))return fail(400,"message");
    if(!await q("SELECT id FROM members WHERE id=?",dst).first())return fail(404,"peer");
    const via=await route(q,ctx,{kind:b.type?"signal":"text",src,dst,nonce:b.nonce,body:b.body});
    if(via==="denied")return fail(403,"route");
    await q("INSERT OR IGNORE INTO events(src,dst,type,nonce,body,ts) SELECT id,?,?,?,?,? FROM members WHERE id=? AND session=? AND EXISTS(SELECT 1 FROM members WHERE id=?)",dst,b.type,b.nonce,b.body,now,src,session,dst).run();
    return json({ok:true,via});
  }
  if(b.op==="media"){
    if(!id(b.cid)||!valid(b.seq)||!valid(b.after)||!cipher(b.body,18000))return fail(400,"media");
    const [,,frames]=await db.batch([
      q("INSERT OR IGNORE INTO packets VALUES(?,?,?,?,?,?)",src,dst,b.cid,b.seq,b.body,now),
      q("DELETE FROM packets WHERE src=? AND dst=? AND cid=? AND seq<=?",src,dst,b.cid,b.seq-8),
      q("SELECT seq,body FROM packets WHERE src=? AND dst=? AND cid=? AND seq>? AND ts>? ORDER BY seq DESC LIMIT 5",dst,src,b.cid,b.after,now-4500)
    ]);
    return json(frames.results.reverse());
  }
  if(b.op==="clear" && id(b.cid)){
    await q("DELETE FROM packets WHERE cid=? AND ((src=? AND dst=?) OR (src=? AND dst=?))",b.cid,src,dst,dst,src).run();
    return json({ok:true});
  }
  return fail(400,"request");
}
export default {async fetch(request,env,ctx) {
  try {return await handle(request,env,ctx)} catch {return fail(500,"server")}
}};
