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
async function handle(request,env,ctx) {
  const u = new URL(request.url);
  if (request.method==="GET" && u.pathname==="/health") {
    const ok = !!(env.ROOM_CODE && env.ROOM_PASSWORD && await env.DB.prepare("SELECT 1 FROM members LIMIT 0").all());
    return json({ok,version:1},ok?200:503);
  }
  if (request.method==="GET" && u.pathname==="/") return new Response("پیام‌رسان • سرور تماس", {headers:{"Content-Type":"text/plain; charset=utf-8"}});
  if (request.method!=="POST" || u.pathname!=="/r") return fail(404,"missing");
  const origin=request.headers.get("Origin");
  if (origin && origin!==u.origin) return fail(403,"origin");
  if (Number(request.headers.get("Content-Length"))>40000) return fail(413,"size");
  let b;
  try {const raw=await request.text(); if(raw.length>40000) return fail(413,"size"); b=JSON.parse(raw)} catch {return fail(400,"json")}
  if (!b || !token(b.t)) return fail(401,"auth");
  const db=env.DB, q=(s,...args)=>args.length?db.prepare(s).bind(...args):db.prepare(s);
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
    await q("INSERT OR IGNORE INTO members(name,device,pub,session,seen) VALUES(?,?,?,?,?)",name,dev,b.pub,session,now).run();
    const me=await q("UPDATE members SET name=?,session=?,seen=? WHERE device=? AND pub=? RETURNING id,name",name,session,now,dev,b.pub).first();
    if(!me)return fail(409,"taken");
    ctx.waitUntil(q("DELETE FROM limits WHERE until_ms<=?",now).run());
    return json(me);
  }
  const me=await q("SELECT id,seen FROM members WHERE session=?",session).first();
  if(!me)return fail(401,"auth");
  const src=me.id, dst=b.to;
  if(b.op==="leave"){
    await q("UPDATE members SET seen=0,session=NULL WHERE id=?",src).run();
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
      q("SELECT id,name,pub,CASE WHEN seen>? THEN 1 ELSE 0 END AS online FROM members WHERE id<>? ORDER BY id",now-45000,src)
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
    await q("INSERT OR IGNORE INTO events(src,dst,type,nonce,body,ts) VALUES(?,?,?,?,?,?)",src,dst,b.type,b.nonce,b.body,now).run();
    return json({ok:true});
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
