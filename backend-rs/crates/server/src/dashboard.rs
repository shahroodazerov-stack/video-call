//! Embedded Pure-Persian RTL live operator dashboard served on the loopback metrics/dashboard port.
//!
//! Zero external CDN assets, zero third-party requests by default:
//! - `GET /` serves the self-contained Pure-Persian RTL dashboard page with a per-process CSRF action token.
//! - `GET /api/dashboard` returns live JSON stats (connected people, exact peer IPs & offline GeoIP, text message
//!   volumes, RX/TX traffic, voice & video call stats, laptop battery & closed-lid standby state).
//! - `POST /api/kick`, `POST /api/restore-power`, and `POST /api/shutdown` require the matching `X-Aether-Token`
//!   header so untrusted browser tabs cannot trigger operator controls.

use crate::geoip;
use crate::metrics::Sources;
use aether_core::Ulid;
use serde::{Deserialize, Serialize};
use std::net::IpAddr;
use std::sync::atomic::Ordering;
use std::time::{SystemTime, UNIX_EPOCH};

#[derive(Serialize)]
pub struct DashboardSnapshot {
    pub connect_code: Option<String>,
    pub connect_qr_svg: Option<String>,
    pub internet: crate::internet::Status,
    pub public_certificate: crate::acme::Status,
    pub tor: crate::tor::Status,
    pub listen_port: Option<u16>,
    pub uptime_secs: u64,
    pub now_secs: i64,
    pub connected_total: usize,
    pub relay_online: usize,
    pub tcp_open: u64,
    pub tcp_accepted: u64,
    pub quic_open: u64,
    pub quic_accepted: u64,
    pub messages_sent: u64,
    pub messages_delivered: u64,
    pub messages_queued: u64,
    pub message_bytes: u64,
    pub bytes_rx: u64,
    pub bytes_tx: u64,
    pub calls_voice_started: u64,
    pub calls_video_started: u64,
    pub calls_signals_total: u64,
    pub stealth_active_calls: usize,
    pub stealth_active_participants: usize,
    pub stealth_calls_started: u64,
    pub stealth_voice_frames: u64,
    pub stealth_video_frames: u64,
    pub stealth_semantic_frames: u64,
    pub stealth_call_bytes: u64,
    pub turn_allocations: u64,
    pub turn_relayed_bytes: u64,
    pub turn_relayed_packets: u64,
    pub store_file_bytes: u64,
    pub store_commits: u64,
    pub wake_lock_active: bool,
    pub on_ac: i8,
    pub battery_pct: i16,
    pub suspend_recoveries: u64,
    pub battery_shutdowns: u64,
    pub rss_bytes: u64,
    pub sessions: Vec<DashboardSession>,
    pub peers: Vec<DashboardPeer>,
}

#[derive(Serialize)]
pub struct DashboardSession {
    pub user_id: String,
    pub device_id: u8,
    pub peer_ip: String,
    pub peer_port: u16,
    pub location: &'static str,
    pub is_public: bool,
    pub transport: &'static str,
    pub connected_secs: u64,
    pub bytes_rx: u64,
    pub bytes_tx: u64,
    pub messages_sent: u64,
}

#[derive(Serialize)]
pub struct DashboardPeer {
    pub conn_id: u64,
    pub peer_ip: String,
    pub peer_port: u16,
    pub location: &'static str,
    pub is_public: bool,
    pub transport: &'static str,
    pub connected_secs: u64,
    pub bytes_rx: u64,
    pub bytes_tx: u64,
}

#[derive(Deserialize)]
pub struct KickRequest {
    pub conn_id: Option<u64>,
    pub user_id: Option<String>,
    pub device_id: Option<u8>,
}

pub fn build_snapshot(sources: &Sources) -> DashboardSnapshot {
    let now_secs = SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_secs() as i64);

    let (
        relay_online,
        tcp_open,
        tcp_accepted,
        quic_open,
        quic_accepted,
        messages_sent,
        messages_delivered,
        messages_queued,
        message_bytes,
        relay_rx,
        relay_tx,
        calls_voice_started,
        calls_video_started,
        calls_signals_total,
        store_file_bytes,
        store_commits,
        sessions,
    ) = if let Some(g) = &sources.gateway {
        let rs = g.relay.stats();
        let st = g.store.stats();
        let sess: Vec<DashboardSession> = g
            .relay
            .active_sessions()
            .into_iter()
            .map(|s| {
                let origin = s
                    .peer_ip
                    .parse::<IpAddr>()
                    .map(geoip::lookup)
                    .unwrap_or(geoip::IpOrigin { label: "نامشخص", is_public: false });
                let connected_secs = now_secs.saturating_sub(s.connected_at_secs).max(0) as u64;
                DashboardSession {
                    user_id: s.user_id,
                    device_id: s.device_id,
                    peer_ip: s.peer_ip,
                    peer_port: s.peer_port,
                    location: origin.label,
                    is_public: origin.is_public,
                    transport: s.transport,
                    connected_secs,
                    bytes_rx: s.bytes_rx,
                    bytes_tx: s.bytes_tx,
                    messages_sent: s.messages_sent,
                }
            })
            .collect();
        (
            rs.online,
            g.tcp.open_count(),
            g.tcp.accepted_count(),
            g.quic.as_ref().map_or(0, |q| q.open_count()),
            g.quic.as_ref().map_or(0, |q| q.accepted_count()),
            rs.messages_sent,
            rs.messages_delivered,
            rs.messages_queued,
            rs.message_bytes,
            rs.bytes_rx,
            rs.bytes_tx,
            rs.voice_calls_started,
            rs.video_calls_started,
            rs.call_signals_total,
            st.file_bytes,
            st.commits,
            sess,
        )
    } else {
        (0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, Vec::new())
    };

    let (peers, peer_rx, peer_tx) = if let Some(reg) = &sources.peers {
        let (rx, tx) = reg.total_bytes();
        let list: Vec<DashboardPeer> = reg
            .snapshot()
            .into_iter()
            .map(|p| {
                let origin = p
                    .peer_ip
                    .parse::<IpAddr>()
                    .map(geoip::lookup)
                    .unwrap_or(geoip::IpOrigin { label: "نامشخص", is_public: false });
                let connected_secs = now_secs.saturating_sub(p.connected_at_secs).max(0) as u64;
                DashboardPeer {
                    conn_id: p.id,
                    peer_ip: p.peer_ip,
                    peer_port: p.peer_port,
                    location: origin.label,
                    is_public: origin.is_public,
                    transport: p.transport,
                    connected_secs,
                    bytes_rx: p.bytes_rx,
                    bytes_tx: p.bytes_tx,
                }
            })
            .collect();
        (list, rx, tx)
    } else {
        (Vec::new(), 0, 0)
    };

    let sc = sources.stealth_calls.as_ref().map(|c| c.snapshot()).unwrap_or_default();
    let (turn_allocations, turn_relayed_bytes, turn_relayed_packets) = sources
        .turn
        .as_ref()
        .map(|t| {
            let s = t.stats();
            (s.allocations, s.bytes_relayed, s.packets_relayed)
        })
        .unwrap_or((0, 0, 0));

    let (wake_lock_active, on_ac, battery_pct, suspend_recoveries, battery_shutdowns) = sources
        .power
        .as_ref()
        .map(|pw| {
            (pw.wake_lock_active(), pw.on_ac(), pw.battery_pct(), pw.suspend_recoveries(), pw.battery_shutdowns())
        })
        .unwrap_or((false, -1, -1, 0, 0));

    let rss_bytes = crate::metrics::resident_memory_bytes();
    let connected_total = peers.len().max(relay_online).max((tcp_open + quic_open) as usize);
    let bytes_rx = relay_rx.saturating_add(peer_rx);
    let bytes_tx = relay_tx.saturating_add(peer_tx).saturating_add(turn_relayed_bytes).saturating_add(sc.routed_bytes);

    let _ = Ordering::Relaxed;
    let connect_code = crate::connect::current_code();
    let connect_qr_svg = connect_code.as_deref().and_then(crate::connect::qr_svg);

    DashboardSnapshot {
        connect_code,
        connect_qr_svg,
        internet: crate::internet::status(),
        public_certificate: crate::acme::status(),
        tor: crate::tor::status(),
        listen_port: crate::connect::port(),
        uptime_secs: sources.started.elapsed().as_secs(),
        now_secs,
        connected_total,
        relay_online,
        tcp_open,
        tcp_accepted,
        quic_open,
        quic_accepted,
        messages_sent,
        messages_delivered,
        messages_queued,
        message_bytes,
        bytes_rx,
        bytes_tx,
        calls_voice_started,
        calls_video_started,
        calls_signals_total,
        stealth_active_calls: sc.active_calls,
        stealth_active_participants: sc.active_participants,
        stealth_calls_started: sc.calls_started,
        stealth_voice_frames: sc.voice_frames,
        stealth_video_frames: sc.video_frames,
        stealth_semantic_frames: sc.semantic_frames,
        stealth_call_bytes: sc.routed_bytes,
        turn_allocations,
        turn_relayed_bytes,
        turn_relayed_packets,
        store_file_bytes,
        store_commits,
        wake_lock_active,
        on_ac,
        battery_pct,
        suspend_recoveries,
        battery_shutdowns,
        rss_bytes,
        sessions,
        peers,
    }
}

/// Handles `POST /api/kick` for either a network connection id or an authenticated `(user_id, device_id)`.
pub fn handle_kick(sources: &Sources, req: &KickRequest) -> bool {
    let mut kicked = false;
    if let (Some(id), Some(peers)) = (req.conn_id, &sources.peers) {
        kicked |= peers.kick(id);
    }
    if let (Some(uid), Some(dev), Some(gw)) = (&req.user_id, req.device_id, &sources.gateway)
        && let Ok(user) = Ulid::parse(uid)
    {
        kicked |= gw.relay.kick_session(user, dev);
    }
    kicked
}

/// Renders the self-contained Pure-Persian RTL operator dashboard HTML with embedded session CSRF token.
pub fn render_html(action_token: &str) -> String {
    DASHBOARD_HTML.replace("__ACTION_TOKEN__", action_token)
}

const DASHBOARD_HTML: &str = r#"<!doctype html>
<html lang="fa" dir="rtl">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>داشبورد زنده سرور پیام‌رسان</title>
<style>
:root{--bg:#0b0f14;--card:#131a22;--line:#22303e;--ink:#eef3f8;--muted:#93a4b7;--acc:#38bdf8;--ok:#22c55e;--warn:#f59e0b;--bad:#ef4444}
*{box-sizing:border-box}
body{margin:0;font-family:Vazirmatn,Tahoma,system-ui,sans-serif;background:var(--bg);color:var(--ink);line-height:1.6}
.wrap{max-width:1220px;margin:0 auto;padding:20px}
header{display:flex;flex-wrap:wrap;gap:12px;align-items:center;justify-content:space-between;border-bottom:1px solid var(--line);padding-bottom:16px;margin-bottom:20px}
h1{margin:0;font-size:1.45rem;font-weight:700}
.sub{color:var(--muted);font-size:.9rem;margin-top:2px}
.actions{display:flex;flex-wrap:wrap;gap:8px;align-items:center}
button{border:1px solid var(--line);background:#1b2531;color:var(--ink);padding:8px 14px;border-radius:10px;font-family:inherit;font-size:.86rem;cursor:pointer;transition:.15s}
button:hover{border-color:var(--acc)}
button.danger{background:#3b151a;border-color:#7f1d1d;color:#fecaca}
button.danger:hover{border-color:var(--bad)}
button.warn{background:#34260e;border-color:#78350f;color:#fde68a}
.badge{display:inline-flex;align-items:center;gap:6px;padding:5px 11px;border-radius:999px;font-size:.82rem;background:#15202b;border:1px solid var(--line)}
.dot{width:9px;height:9px;border-radius:50%;background:var(--ok)}
.dot.warn{background:var(--warn)}
.dot.bad{background:var(--bad)}
.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(220px,1fr));gap:14px;margin-bottom:18px}
.card{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:15px}
.label{color:var(--muted);font-size:.84rem;margin-bottom:6px}
.val{font-size:1.55rem;font-weight:700;color:var(--ink)}
.small{font-size:.82rem;color:var(--muted);margin-top:4px}
.section{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:16px;margin-bottom:18px}
.section-head{display:flex;flex-wrap:wrap;justify-content:space-between;align-items:center;gap:10px;margin-bottom:12px}
h2{margin:0;font-size:1.08rem}
table{width:100%;border-collapse:collapse;font-size:.88rem}
th,td{padding:10px 8px;border-bottom:1px solid var(--line);text-align:right;vertical-align:middle}
th{color:var(--muted);font-weight:600}
.mono{direction:ltr;unicode-bidi:bidi-override;font-family:ui-monospace,Consolas,monospace;font-size:.84rem}
.toggle{display:inline-flex;align-items:center;gap:8px;font-size:.84rem;color:var(--muted);cursor:pointer}
.empty{text-align:center;color:var(--muted);padding:18px}
.connect{display:flex;flex-wrap:wrap;gap:18px;align-items:center}
.connect>div:last-child{flex:1;min-width:240px}
#connectQr svg{width:240px;height:240px;display:block;border-radius:10px}
.code{word-break:break-all;user-select:all;margin:8px 0;padding:8px;border:1px dashed var(--line);border-radius:8px}
.internet{display:flex;flex-wrap:wrap;gap:12px;align-items:center;justify-content:space-between;margin-top:14px;border-top:1px solid var(--line);padding-top:12px}
.internet>div{flex:1;min-width:240px}
.notice{background:#34260e;border:1px solid var(--warn);color:#fde68a;border-radius:10px;padding:10px 12px;margin-bottom:12px}
.toast{position:fixed;bottom:20px;left:20px;background:#162230;border:1px solid var(--acc);padding:10px 16px;border-radius:10px;display:none;z-index:99}
</style>
</head>
<body>
<div class="wrap">
  <header>
    <div>
      <h1>داشبورد زنده سرور پیام‌رسان</h1>
      <div class="sub" id="statusLine">در حال دریافت اطلاعات زنده...</div>
    </div>
    <div class="actions">
      <span class="badge"><span class="dot" id="lockDot"></span><span id="lockText">قفل بیداری</span></span>
      <span class="badge" id="batBadge">باتری: نامشخص</span>
      <button class="warn" id="btnRestore">بازگردانی تنظیمات برق لپ‌تاپ</button>
      <button class="danger" id="btnShutdown">خاموشی امن سرور</button>
    </div>
  </header>

  <div class="grid">
    <div class="card">
      <div class="label">افراد و اتصال‌های برقرار</div>
      <div class="val" id="mConnected">۰</div>
      <div class="small" id="mConnectedSub">نشست‌های پیام‌رسان: ۰</div>
    </div>
    <div class="card">
      <div class="label">پیام‌های متنی ارسال‌شده</div>
      <div class="val" id="mMsgs">۰</div>
      <div class="small" id="mMsgsSub">تحویل زنده: ۰ | در صف آفلاین: ۰</div>
    </div>
    <div class="card">
      <div class="label">حجم ترافیک دریافتی و ارسالی</div>
      <div class="val" id="mTraffic">۰ بایت</div>
      <div class="small" id="mTrafficSub">دریافت: ۰ | ارسال: ۰</div>
    </div>
    <div class="card">
      <div class="label">تماس‌های صوتی و تصویری</div>
      <div class="val" id="mCalls">۰</div>
      <div class="small" id="mCallsSub">صوتی: ۰ | تصویری: ۰ | پنهان فعال: ۰</div>
    </div>
  </div>

  <div class="grid">
    <div class="card">
      <div class="label">حجم پیام‌های رمزگذاری‌شده</div>
      <div class="val" id="mMsgVol">۰ بایت</div>
      <div class="small" id="mDbSub">پایگاه داده: ۰ بایت</div>
    </div>
    <div class="card">
      <div class="label">بسته‌های تماس پنهان و رله</div>
      <div class="val" id="mCallVol">۰ بایت</div>
      <div class="small" id="mCallBreakdown">صوتی: ۰ | تصویری: ۰ | گفتار معنایی: ۰</div>
    </div>
    <div class="card">
      <div class="label">مدت روشن‌بودن و حافظه</div>
      <div class="val" id="mUptime">۰ ثانیه</div>
      <div class="small" id="mMemSub">حافظه مصرفی: نامشخص</div>
    </div>
    <div class="card">
      <div class="label">پایداری لپ‌تاپ در حالت بسته</div>
      <div class="val" id="mRecoveries">۰ بازیابی</div>
      <div class="small" id="mPowerSub">خاموشی محافظ باتری: ۰</div>
    </div>
  </div>

  <div class="section" id="connectBox" hidden>
    <div class="section-head">
      <h2>اتصال گوشی‌ها به این لپ‌تاپ</h2>
    </div>
    <div class="notice">هشدار: این اتصال هنوز پنهان‌سازی نشده و سامانه‌های فیلترینگ می‌توانند آن را تشخیص دهند. فعلاً کد را به کسی در ایران ندهید.</div>
    <div class="connect">
      <div id="connectQr"></div>
      <div>
        <div>گوشی و لپ‌تاپ را به یک وای‌فای وصل کنید. در برنامه، «اتصال به سرور خودم» را بزنید و این تصویر را اسکن کنید.</div>
        <div class="small">اگر دوربین کار نکرد، این کد را برای گوشی بفرستید و در همان صفحه بچسبانید:</div>
        <div class="mono code" id="connectCode"></div>
        <button id="btnCopy">رونوشت کد</button>
      </div>
    </div>
    <div class="internet">
      <div id="internetText"></div>
      <button id="btnInternet"></button>
    </div>
    <div class="internet">
      <div id="certificateText"></div>
      <button id="btnCertificate"></button>
    </div>
    <div class="internet">
      <div id="torText"></div>
      <button id="btnTor"></button>
    </div>
  </div>

  <div class="section">
    <div class="section-head">
      <h2>کاربران و نشست‌های متصل</h2>
      <label class="toggle">
        <input type="checkbox" id="chkGeo">
        <span>دریافت شهر و ارائه‌دهنده دقیق از مرورگر (اختیاری)</span>
      </label>
    </div>
    <table>
      <thead>
        <tr>
          <th>نشانی اینترنتی</th>
          <th>موقعیت / شبکه</th>
          <th>بستر ارتباطی</th>
          <th>شناسه نشست</th>
          <th>مدت اتصال</th>
          <th>پیام‌ها</th>
          <th>دریافت / ارسال</th>
          <th>عملیات</th>
        </tr>
      </thead>
      <tbody id="sessBody"><tr><td colspan="8" class="empty">هنوز کاربری متصل نیست</td></tr></tbody>
    </table>
  </div>

  <div class="section">
    <div class="section-head">
      <h2>اتصال‌های شبکه فعال</h2>
    </div>
    <table>
      <thead>
        <tr>
          <th>شماره</th>
          <th>نشانی اینترنتی</th>
          <th>موقعیت / شبکه</th>
          <th>بستر</th>
          <th>مدت اتصال</th>
          <th>دریافت / ارسال</th>
          <th>عملیات</th>
        </tr>
      </thead>
      <tbody id="peerBody"><tr><td colspan="7" class="empty">اتصال فعالی ثبت نشده است</td></tr></tbody>
    </table>
  </div>
</div>
<div class="toast" id="toast"></div>
<script>
const TOKEN = "__ACTION_TOKEN__";
const FA = ["۰","۱","۲","۳","۴","۵","۶","۷","۸","۹"];
const fa = n => String(n).replace(/\d/g, d => FA[d]);
const geoCache = new Map();

function fmtBytes(b) {
  if (b < 1024) return fa(b) + " بایت";
  if (b < 1048576) return fa((b/1024).toFixed(1)) + " کیلوبایت";
  if (b < 1073741824) return fa((b/1048576).toFixed(2)) + " مگابایت";
  return fa((b/1073741824).toFixed(2)) + " گیگابایت";
}

function fmtDur(s) {
  if (s < 60) return fa(s) + " ثانیه";
  if (s < 3600) return fa(Math.floor(s/60)) + " دقیقه و " + fa(s%60) + " ثانیه";
  const h = Math.floor(s/3600), m = Math.floor((s%3600)/60);
  return fa(h) + " ساعت و " + fa(m) + " دقیقه";
}

function trLabel(t) {
  if (t === "ws") return "وب‌سوکت";
  if (t === "stream") return "جریان پایدار";
  if (t === "quic") return "ارتباط سریع";
  if (t === "stealth") return "تونل پنهان";
  if (t === "tcp") return "ارتباط رمزنگاری‌شده";
  return "شبکه";
}

function toast(msg) {
  const el = document.getElementById("toast");
  el.textContent = msg;
  el.style.display = "block";
  setTimeout(() => { el.style.display = "none"; }, 3500);
}

async function resolveCity(ip) {
  if (geoCache.has(ip)) return geoCache.get(ip);
  geoCache.set(ip, null);
  try {
    const r = await fetch("https://ipwho.is/" + encodeURIComponent(ip));
    const j = await r.json();
    if (j && j.success) {
      const parts = [j.country, j.city, j.connection && j.connection.isp].filter(Boolean);
      const label = parts.join(" — ");
      geoCache.set(ip, label);
      return label;
    }
  } catch (_) {}
  return null;
}

async function postAction(path, body) {
  const res = await fetch(path, {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Aether-Token": TOKEN },
    body: JSON.stringify(body || {})
  });
  return res.ok;
}

async function kick(payload) {
  const ok = await postAction("/api/kick", payload);
  toast(ok ? "نشست با موفقیت قطع شد" : "نشست مورد نظر یافت نشد");
  refresh();
}

document.getElementById("btnRestore").onclick = async () => {
  if (!confirm("تنظیمات برق لپ‌تاپ به حالت اولیه ویندوز بازگردانده شود؟")) return;
  const ok = await postAction("/api/restore-power", {});
  toast(ok ? "درخواست بازگردانی تنظیمات برق ارسال شد" : "بازگردانی فقط روی ویندوز در دسترس است");
};

document.getElementById("btnShutdown").onclick = async () => {
  if (!confirm("سرور به صورت ایمن متوقف و پایگاه داده ذخیره شود؟")) return;
  const ok = await postAction("/api/shutdown", {});
  toast(ok ? "سرور در حال خاموشی ایمن است..." : "خطا در ارسال فرمان خاموشی");
};

document.getElementById("btnCopy").onclick = async () => {
  await navigator.clipboard.writeText(document.getElementById("connectCode").textContent);
  toast("کد رونوشت شد");
};

let internetOn = false;

function showInternet(s, port) {
  internetOn = s.state !== "off";
  const texts = {
    off: "فقط گوشی‌های همین وای‌فای می‌توانند وصل شوند.",
    working: "در حال تنظیم مودم...",
    open: "از بیرون خانه هم می‌توان وصل شد. کد بالا نشانی خانه شما را دارد؛ آن را فقط به کسانی بدهید که به آن‌ها اعتماد دارید.",
    no_upnp: "مودم خودکار تنظیم نشد. در صفحه تنظیمات مودم، درگاه " + fa(port) + " را به این لپ‌تاپ بفرستید یا تنظیم خودکار درگاه را روشن کنید.",
    not_public: "شرکت اینترنت شما نشانی مستقیم نداده است. از آن‌ها نشانی اینترنتی عمومی بخواهید.",
    refused: "مودم اجازه نداد. تنظیم خودکار درگاه را در مودم بررسی کنید."
  };
  document.getElementById("internetText").textContent = texts[s.state];
  document.getElementById("btnInternet").textContent = internetOn ? "بستن دسترسی از اینترنت" : "اجازه اتصال از اینترنت";
}

document.getElementById("btnInternet").onclick = async () => {
  if (!internetOn && !confirm("این اتصال هنوز پنهان‌سازی نشده است. لپ‌تاپ شما از اینترنت دیده می‌شود و هر کسی که کد را داشته باشد نشانی خانه شما را می‌بیند. ادامه می‌دهید؟")) return;
  const ok = await postAction("/api/internet", { on: !internetOn });
  if (!ok) toast("خطا در تغییر تنظیم");
};

let certificateOn = false;
const certificateRisk = "نشانی اینترنتی خانه شما در فهرست عمومی گواهی‌ها ثبت می‌شود و هر کسی می‌تواند آن را ببیند؛ خاموش کردن هم آن را پاک نمی‌کند. گواهی برای نشانی بدون نام کمیاب است و خودش می‌تواند توجه فیلترینگ را جلب کند.";

function showCertificate(state) {
  certificateOn = state !== "off";
  const texts = {
    off: "گواهی عمومی خاموش است. گوشی‌ها با گواهی خود این لپ‌تاپ وصل می‌شوند.",
    needs_internet: "برای گرفتن گواهی، اول باید اتصال از اینترنت باز باشد.",
    working: "در حال گرفتن گواهی...",
    active: "گواهی عمومی فعال است و خودکار تمدید می‌شود.",
    failed: "گواهی گرفته نشد. چند ساعت دیگر دوباره تلاش می‌شود."
  };
  document.getElementById("certificateText").textContent = texts[state];
  document.getElementById("btnCertificate").textContent = certificateOn ? "خاموش کردن گواهی عمومی" : "گرفتن گواهی عمومی رایگان";
}

document.getElementById("btnCertificate").onclick = async () => {
  if (!certificateOn && !confirm(certificateRisk + " با ادامه، شرایط استفاده صادرکننده رایگان گواهی را می‌پذیرید. ادامه می‌دهید؟")) return;
  const ok = await postAction("/api/public-certificate", { on: !certificateOn });
  if (!ok) toast("خطا در تغییر تنظیم");
};

let torOn = false;

function showTor(state) {
  torOn = state !== "off";
  const texts = {
    off: "راه پیام‌ها از شبکه تور خاموش است.",
    missing: "برنامه تور کنار سرور پیدا نشد.",
    starting: "تور در حال راه‌اندازی است...",
    running: "تور روشن است. گوشی‌هایی که کد اتصال تازه را داشته باشند پیام‌ها را از تور می‌فرستند. گوشی برای رسیدن به تور از پل استفاده می‌کند. این کار هنوز در ایران آزمایش نشده است؛ اگر پیام‌ها نرسیدند، این کلید را خاموش کنید.",
    failed: "تور متوقف شد. یک دقیقه دیگر دوباره تلاش می‌شود."
  };
  document.getElementById("torText").textContent = texts[state];
  document.getElementById("btnTor").textContent = torOn ? "خاموش کردن تور" : "روشن کردن تور";
}

document.getElementById("btnTor").onclick = async () => {
  const ok = await postAction("/api/tor", { on: !torOn });
  if (!ok) toast("خطا در تغییر تنظیم");
};

async function refresh() {
  try {
    const r = await fetch("/api/dashboard", { cache: "no-store" });
    const d = await r.json();
    document.getElementById("statusLine").textContent = "سرور فعال است — به‌روزرسانی خودکار هر ۲ ثانیه";
    document.getElementById("mConnected").textContent = fa(d.connected_total);
    document.getElementById("mConnectedSub").textContent =
      "نشست پیام‌رسان: " + fa(d.relay_online) + " | ارتباط عادی: " + fa(d.tcp_open) + " | ارتباط سریع: " + fa(d.quic_open);
    document.getElementById("mMsgs").textContent = fa(d.messages_sent);
    document.getElementById("mMsgsSub").textContent =
      "تحویل زنده: " + fa(d.messages_delivered) + " | صف آفلاین: " + fa(d.messages_queued);
    document.getElementById("mTraffic").textContent = fmtBytes(d.bytes_rx + d.bytes_tx);
    document.getElementById("mTrafficSub").textContent =
      "دریافت: " + fmtBytes(d.bytes_rx) + " | ارسال: " + fmtBytes(d.bytes_tx);
    document.getElementById("connectBox").hidden = !d.connect_code;
    if (d.connect_code && document.getElementById("connectCode").textContent !== d.connect_code) {
      document.getElementById("connectCode").textContent = d.connect_code;
      document.getElementById("connectQr").innerHTML = d.connect_qr_svg || "";
    }
    showInternet(d.internet, d.listen_port);
    showCertificate(d.public_certificate);
    showTor(d.tor);
    const totalCalls = d.calls_voice_started + d.calls_video_started + d.stealth_calls_started;
    document.getElementById("mCalls").textContent = fa(totalCalls);
    document.getElementById("mCallsSub").textContent =
      "صوتی: " + fa(d.calls_voice_started) + " | تصویری: " + fa(d.calls_video_started) +
      " | پنهان فعال: " + fa(d.stealth_active_calls) + " (" + fa(d.stealth_active_participants) + " نفر)";
    document.getElementById("mMsgVol").textContent = fmtBytes(d.message_bytes);
    document.getElementById("mDbSub").textContent =
      "حجم پایگاه داده: " + fmtBytes(d.store_file_bytes) + " | تراکنش‌ها: " + fa(d.store_commits);
    document.getElementById("mCallVol").textContent = fmtBytes(d.turn_relayed_bytes + d.stealth_call_bytes);
    document.getElementById("mCallBreakdown").textContent =
      "بسته صوتی: " + fa(d.stealth_voice_frames) + " | تصویری: " + fa(d.stealth_video_frames) +
      " | معنایی: " + fa(d.stealth_semantic_frames) + " | رله فعال: " + fa(d.turn_allocations);
    document.getElementById("mUptime").textContent = fmtDur(d.uptime_secs);
    document.getElementById("mMemSub").textContent =
      d.rss_bytes > 0 ? ("حافظه مصرفی: " + fmtBytes(d.rss_bytes)) : "حافظه مصرفی: پایدار";
    document.getElementById("mRecoveries").textContent = fa(d.suspend_recoveries) + " بازیابی";
    document.getElementById("mPowerSub").textContent = "خاموشی محافظ باتری: " + fa(d.battery_shutdowns);

    const dot = document.getElementById("lockDot");
    dot.className = d.wake_lock_active ? "dot" : "dot warn";
    document.getElementById("lockText").textContent =
      d.wake_lock_active ? "قفل بیداری فعال (درب بسته آنلاین)" : "قفل بیداری غیرفعال";
    const acTxt = d.on_ac === 1 ? "متصل به برق" : (d.on_ac === 0 ? "روی باتری" : "برق شهری");
    const pctTxt = d.battery_pct >= 0 ? (fa(d.battery_pct) + "٪ — " + acTxt) : acTxt;
    document.getElementById("batBadge").textContent = "باتری: " + pctTxt;

    const enrich = document.getElementById("chkGeo").checked;

    const sb = document.getElementById("sessBody");
    if (!d.sessions.length) {
      sb.innerHTML = '<tr><td colspan="8" class="empty">هنوز کاربری به نشست پیام‌رسان متصل نیست</td></tr>';
    } else {
      sb.innerHTML = "";
      for (const s of d.sessions) {
        let loc = s.location;
        if (enrich && s.is_public) {
          const extra = geoCache.get(s.peer_ip);
          if (extra) loc = extra; else resolveCity(s.peer_ip);
        }
        const tr = document.createElement("tr");
        tr.innerHTML =
          '<td class="mono">' + s.peer_ip + ":" + s.peer_port + "</td>" +
          "<td>" + loc + "</td>" +
          "<td>" + trLabel(s.transport) + "</td>" +
          '<td class="mono">' + s.user_id.slice(0, 10) + "… / " + fa(s.device_id) + "</td>" +
          "<td>" + fmtDur(s.connected_secs) + "</td>" +
          "<td>" + fa(s.messages_sent) + "</td>" +
          "<td>" + fmtBytes(s.bytes_rx) + " / " + fmtBytes(s.bytes_tx) + "</td>" +
          "<td></td>";
        const btn = document.createElement("button");
        btn.className = "danger";
        btn.textContent = "قطع نشست";
        btn.onclick = () => kick({ user_id: s.user_id, device_id: s.device_id });
        tr.lastChild.appendChild(btn);
        sb.appendChild(tr);
      }
    }

    const pb = document.getElementById("peerBody");
    if (!d.peers.length) {
      pb.innerHTML = '<tr><td colspan="7" class="empty">اتصال شبکه فعالی ثبت نشده است</td></tr>';
    } else {
      pb.innerHTML = "";
      for (const p of d.peers) {
        let loc = p.location;
        if (enrich && p.is_public) {
          const extra = geoCache.get(p.peer_ip);
          if (extra) loc = extra; else resolveCity(p.peer_ip);
        }
        const tr = document.createElement("tr");
        tr.innerHTML =
          "<td>" + fa(p.conn_id) + "</td>" +
          '<td class="mono">' + p.peer_ip + ":" + p.peer_port + "</td>" +
          "<td>" + loc + "</td>" +
          "<td>" + trLabel(p.transport) + "</td>" +
          "<td>" + fmtDur(p.connected_secs) + "</td>" +
          "<td>" + fmtBytes(p.bytes_rx) + " / " + fmtBytes(p.bytes_tx) + "</td>" +
          "<td></td>";
        const btn = document.createElement("button");
        btn.className = "danger";
        btn.textContent = "قطع اتصال";
        btn.onclick = () => kick({ conn_id: p.conn_id });
        tr.lastChild.appendChild(btn);
        pb.appendChild(tr);
      }
    }
  } catch (_) {
    document.getElementById("statusLine").textContent = "ارتباط با سرور قطع شد";
  }
}
refresh();
setInterval(refresh, 2000);
</script>
</body>
</html>
"#;

#[cfg(test)]
mod tests {
    #![allow(clippy::unwrap_used)]

    use super::*;
    use std::sync::Arc;
    use std::time::Instant;

    #[test]
    fn renders_persian_dashboard_and_snapshot_json() {
        let peers = crate::telemetry::PeerRegistry::new();
        let _h = peers.register("5.112.10.20:44123".parse().unwrap(), "tcp");
        let sources = Sources {
            gateway: None,
            turn: None,
            backup: None,
            replication: None,
            certificate: None,
            power: Some(Arc::new(crate::power::PowerStatus::default())),
            peers: Some(peers),
            stealth_calls: Some(crate::call_router::EphemeralCallRouter::new()),
            started: Instant::now(),
        };
        let snap = build_snapshot(&sources);
        assert_eq!(snap.connected_total, 1);
        assert_eq!(snap.peers.len(), 1);
        assert!(snap.peers[0].location.contains("ایران"));
        let json = serde_json::to_string(&snap).unwrap();
        assert!(json.contains("5.112.10.20"));
        let html = render_html("demo-token");
        assert!(html.contains("داشبورد زنده سرور پیام‌رسان"));
        assert!(html.contains("demo-token"));
    }
}
