//! Android JNI client for Aether's dual-mode stealth transport (REALITY TLS 1.3 + CDN WS)
//! with blackout stream resumption, unauthenticated sealed-sender submission, and tunneled HTTP.

use aether_stealth::cdn::{cdn_client_connect, CdnClientConfig, DEFAULT_COVER_PATH};
use aether_stealth::descriptor::{BridgeDescriptor, BridgeMode};
use aether_stealth::mux::{
    MuxFrame, MuxKind, ResumeBuffer, TunneledHttpRequest, TunneledHttpResponse,
};
use aether_stealth::reality::{
    client_handshake, now_unix_s, RealityClientConfig, StealthRecordStream, FLAG_BUCKET_PADDING,
    FLAG_COMPACT_WIRE,
};
use aether_stealth::tune_slow_tcp;
use aether_stealth::x25519::PublicKey;
use bytes::{Bytes, BytesMut};
use jni::objects::{JByteArray, JObject, JString, JValue};
use jni::sys::{jboolean, jint, jlong};
use jni::JNIEnv;
use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::{Mutex, OnceLock};
use std::time::Duration;
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::net::TcpStream;
use tokio::sync::{mpsc, oneshot};

type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;

enum Command {
    Relay(Bytes),
    UnauthSealed {
        req_id: u16,
        access_key: Vec<u8>,
        body: Bytes,
    },
    Http(TunneledHttpRequest),
}

struct Handle {
    tx: mpsc::Sender<Command>,
    _cancel: oneshot::Sender<()>,
}

fn sessions() -> &'static Mutex<HashMap<i64, Handle>> {
    static MAP: OnceLock<Mutex<HashMap<i64, Handle>>> = OnceLock::new();
    MAP.get_or_init(Default::default)
}

struct Guard(i64);
impl Drop for Guard {
    fn drop(&mut self) {
        if let Ok(mut m) = sessions().lock() {
            m.remove(&self.0);
        }
    }
}

pub(crate) trait StealthCallback {
    fn on_ready(&mut self, session_id: &[u8; 16], resumed: bool) -> Result<()>;
    fn on_relay_frame(&mut self, seq: u32, data: &[u8]) -> Result<()>;
    fn on_sealed_resp(&mut self, req_id: u16, status: u16) -> Result<()>;
    fn on_http_resp(&mut self, resp: &TunneledHttpResponse) -> Result<()>;
}

struct JniCallback<'a, 'b> {
    env: &'b mut JNIEnv<'a>,
    obj: JObject<'a>,
}

impl StealthCallback for JniCallback<'_, '_> {
    fn on_ready(&mut self, session_id: &[u8; 16], resumed: bool) -> Result<()> {
        let sid = self
            .env
            .auto_local(self.env.byte_array_from_slice(session_id)?);
        let ok = self
            .env
            .call_method(
                &self.obj,
                "onReady",
                "([BZ)Z",
                &[JValue::Object(&sid), JValue::Bool(resumed.into())],
            )?
            .z()?;
        if !ok {
            return Err("cancelled".into());
        }
        Ok(())
    }

    fn on_relay_frame(&mut self, seq: u32, data: &[u8]) -> Result<()> {
        let arr = self.env.auto_local(self.env.byte_array_from_slice(data)?);
        let ok = self
            .env
            .call_method(
                &self.obj,
                "onRelayFrame",
                "(I[B)Z",
                &[JValue::Int(seq as jint), JValue::Object(&arr)],
            )?
            .z()?;
        if !ok {
            return Err("closed".into());
        }
        Ok(())
    }

    fn on_sealed_resp(&mut self, req_id: u16, status: u16) -> Result<()> {
        self.env.call_method(
            &self.obj,
            "onSealedResponse",
            "(II)V",
            &[
                JValue::Int(i32::from(req_id)),
                JValue::Int(i32::from(status)),
            ],
        )?;
        Ok(())
    }

    fn on_http_resp(&mut self, resp: &TunneledHttpResponse) -> Result<()> {
        let headers_json = serde_json::to_string(&resp.headers)?;
        let h_str = self.env.auto_local(self.env.new_string(headers_json)?);
        let body = self
            .env
            .auto_local(self.env.byte_array_from_slice(&resp.body)?);
        self.env.call_method(
            &self.obj,
            "onHttpResponse",
            "(IILjava/lang/String;[B)V",
            &[
                JValue::Int(i32::from(resp.req_id)),
                JValue::Int(i32::from(resp.status)),
                JValue::Object(&h_str),
                JValue::Object(&body),
            ],
        )?;
        Ok(())
    }
}

async fn run_stealth_loop<S: AsyncRead + AsyncWrite + Unpin>(
    mut stream: StealthRecordStream<S>,
    bearer: Option<String>,
    resume_session: Option<([u8; 16], u32)>,
    mut commands: mpsc::Receiver<Command>,
    cb: &mut impl StealthCallback,
) -> Result<i32> {
    let mut resume_buf = ResumeBuffer::new();
    let mut active_session_id = stream.session_id;
    let mut resumed = false;

    if let Some((old_id, last_rx)) = resume_session {
        let req = MuxFrame::resume_req(old_id, last_rx);
        stream.send_frame(&req.encode()?).await?;
        if let Some(raw) = stream.recv_frame().await? {
            let resp = MuxFrame::decode(raw)?;
            if resp.kind == MuxKind::ResumeResp {
                let (ok, _) = resp.parse_resume_resp()?;
                if ok {
                    active_session_id = old_id;
                    resumed = true;
                }
            }
        }
    }

    if !resumed {
        if let Some(token) = bearer {
            let auth = format!("Bearer {token}");
            let open = MuxFrame {
                kind: MuxKind::RelayOpen,
                seq: 0,
                ack: 0,
                payload: Bytes::from(auth.into_bytes()),
            };
            stream.send_frame(&open.encode()?).await?;
            let raw = stream
                .recv_frame()
                .await?
                .ok_or("eof waiting RelayOpenResp")?;
            let resp = MuxFrame::decode(raw)?;
            if resp.kind != MuxKind::RelayOpenResp || resp.payload.len() < 2 {
                return Err("bad RelayOpenResp".into());
            }
            let status = u16::from_be_bytes([resp.payload[0], resp.payload[1]]);
            if status != 200 {
                return Ok(i32::from(status));
            }
            if resp.payload.len() >= 18 {
                active_session_id.copy_from_slice(&resp.payload[2..18]);
            }
        }
    }

    cb.on_ready(&active_session_id, resumed)?;

    loop {
        tokio::select! {
            cmd = commands.recv() => {
                let Some(cmd) = cmd else { break };
                match cmd {
                    Command::Relay(data) => {
                        let (seq, ack) = resume_buf.record_outbound(data.clone());
                        let f = MuxFrame { kind: MuxKind::RelayData, seq, ack, payload: data };
                        stream.send_frame(&f.encode()?).await?;
                    }
                    Command::UnauthSealed { req_id, access_key, body } => {
                        if access_key.len() > 255 {
                            return Err("access key too long".into());
                        }
                        let mut p = BytesMut::with_capacity(3 + access_key.len() + body.len());
                        p.extend_from_slice(&req_id.to_be_bytes());
                        p.extend_from_slice(&[access_key.len() as u8]);
                        p.extend_from_slice(&access_key);
                        p.extend_from_slice(&body);
                        let f = MuxFrame {
                            kind: MuxKind::UnauthSealedReq,
                            seq: 0,
                            ack: resume_buf.last_rx_seq(),
                            payload: p.freeze(),
                        };
                        stream.send_frame(&f.encode()?).await?;
                    }
                    Command::Http(hreq) => {
                        let f = MuxFrame {
                            kind: MuxKind::HttpReq,
                            seq: 0,
                            ack: resume_buf.last_rx_seq(),
                            payload: hreq.encode()?,
                        };
                        stream.send_frame(&f.encode()?).await?;
                    }
                }
            }
            inbound = stream.recv_frame() => {
                let Some(raw) = inbound? else { break };
                let f = MuxFrame::decode(raw)?;
                if f.ack > 0 {
                    resume_buf.acknowledge(f.ack);
                }
                match f.kind {
                    MuxKind::RelayData => {
                        if resume_buf.accept_inbound(f.seq) {
                            cb.on_relay_frame(f.seq, &f.payload)?;
                        }
                    }
                    MuxKind::UnauthSealedResp if f.payload.len() >= 4 => {
                        let req_id = u16::from_be_bytes([f.payload[0], f.payload[1]]);
                        let status = u16::from_be_bytes([f.payload[2], f.payload[3]]);
                        cb.on_sealed_resp(req_id, status)?;
                    }
                    MuxKind::HttpResp => {
                        let hresp = TunneledHttpResponse::decode(f.payload)?;
                        cb.on_http_resp(&hresp)?;
                    }
                    MuxKind::Ping => {
                        let pong = MuxFrame {
                            kind: MuxKind::Pong,
                            seq: 0,
                            ack: resume_buf.last_rx_seq(),
                            payload: f.payload,
                        };
                        stream.send_frame(&pong.encode()?).await?;
                    }
                    _ => {}
                }
            }
        }
    }
    Ok(0)
}

async fn connect_and_run(
    addr: SocketAddr,
    desc: BridgeDescriptor,
    bearer: Option<String>,
    resume_session: Option<([u8; 16], u32)>,
    commands: mpsc::Receiver<Command>,
    cb: &mut impl StealthCallback,
) -> Result<i32> {
    let tcp = tokio::time::timeout(Duration::from_secs(90), TcpStream::connect(addr)).await??;
    tune_slow_tcp(&tcp, false);

    let mut resume_hint = [0u8; 6];
    if let Some((sid, _)) = resume_session {
        resume_hint.copy_from_slice(&sid[..6]);
    }
    let reality_cfg = RealityClientConfig {
        cover_sni: desc.cover_sni.clone(),
        bridge_public_key: PublicKey(desc.pubkey_bytes()?),
        short_id: desc.short_id_bytes()?,
        flags: FLAG_COMPACT_WIRE | FLAG_BUCKET_PADDING,
        resume_hint,
        bucket_padding: true,
    };

    match desc.mode {
        BridgeMode::Reality => {
            let stream = client_handshake(tcp, &reality_cfg, now_unix_s()).await?;
            run_stealth_loop(stream, bearer, resume_session, commands, cb).await
        }
        BridgeMode::CdnWs => {
            let cdn_cfg = CdnClientConfig {
                host_header: desc.host_header.unwrap_or_else(|| desc.cover_sni.clone()),
                cover_path: desc
                    .cover_path
                    .unwrap_or_else(|| DEFAULT_COVER_PATH.to_owned()),
                inner: reality_cfg,
            };
            let stream = cdn_client_connect(tcp, &cdn_cfg, now_unix_s()).await?;
            run_stealth_loop(stream, bearer, resume_session, commands, cb).await
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_aether_core_network_transport_StealthBridge_connect<'a>(
    mut env: JNIEnv<'a>,
    _: JObject<'a>,
    id: jlong,
    descriptor_uri: JString<'a>,
    resolved_addr: JString<'a>,
    bearer_token: JString<'a>,
    resume_session_id: JByteArray<'a>,
    last_rx_seq: jint,
    callback: JObject<'a>,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| -> Result<i32> {
        let uri: String = env.get_string(&descriptor_uri)?.into();
        let addr: SocketAddr = String::from(env.get_string(&resolved_addr)?).parse()?;
        let bearer: String = env.get_string(&bearer_token)?.into();
        let bearer_opt = if bearer.is_empty() {
            None
        } else {
            Some(bearer)
        };
        let desc = BridgeDescriptor::from_uri(&uri, now_unix_s())?;
        let resume = if !resume_session_id.is_null() {
            let raw = env.convert_byte_array(&resume_session_id)?;
            if raw.len() == 16 {
                let mut sid = [0u8; 16];
                sid.copy_from_slice(&raw);
                Some((sid, last_rx_seq.max(0) as u32))
            } else {
                None
            }
        } else {
            None
        };

        let (tx, rx) = mpsc::channel(32);
        let (cancel, stopped) = oneshot::channel();
        {
            let mut map = sessions().lock().map_err(|_| "lock")?;
            if map.len() >= 8 || map.contains_key(&id) {
                return Err("busy".into());
            }
            map.insert(
                id,
                Handle {
                    tx,
                    _cancel: cancel,
                },
            );
        }
        let _guard = Guard(id);
        let mut cb = JniCallback {
            env: &mut env,
            obj: callback,
        };
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()?;
        let run = connect_and_run(addr, desc, bearer_opt, resume, rx, &mut cb);
        rt.block_on(async {
            tokio::select! { biased; _ = stopped => Ok(0), r = run => r }
        })
    }))
    .ok()
    .and_then(std::result::Result::ok)
    .unwrap_or(-1)
}

#[no_mangle]
pub extern "system" fn Java_com_aether_core_network_transport_StealthBridge_write(
    env: JNIEnv,
    _: JObject,
    id: jlong,
    data: JByteArray,
) -> jboolean {
    let Ok(bytes) = env.convert_byte_array(data) else {
        return 0;
    };
    let Ok(map) = sessions().lock() else {
        return 0;
    };
    map.get(&id)
        .is_some_and(|h| h.tx.try_send(Command::Relay(Bytes::from(bytes))).is_ok())
        .into()
}

#[no_mangle]
pub extern "system" fn Java_com_aether_core_network_transport_StealthBridge_sendUnauthSealed(
    env: JNIEnv,
    _: JObject,
    id: jlong,
    req_id: jint,
    access_key: JByteArray,
    envelope: JByteArray,
) -> jboolean {
    let Ok(key) = env.convert_byte_array(access_key) else {
        return 0;
    };
    let Ok(body) = env.convert_byte_array(envelope) else {
        return 0;
    };
    let Ok(map) = sessions().lock() else {
        return 0;
    };
    map.get(&id)
        .is_some_and(|h| {
            h.tx.try_send(Command::UnauthSealed {
                req_id: req_id as u16,
                access_key: key,
                body: Bytes::from(body),
            })
            .is_ok()
        })
        .into()
}

#[no_mangle]
pub extern "system" fn Java_com_aether_core_network_transport_StealthBridge_httpRequest<'a>(
    mut env: JNIEnv<'a>,
    _: JObject<'a>,
    id: jlong,
    req_id: jint,
    method: JString<'a>,
    path: JString<'a>,
    headers_json: JString<'a>,
    body: JByteArray<'a>,
) -> jboolean {
    let Ok(method): std::result::Result<String, _> = env.get_string(&method).map(Into::into) else {
        return 0;
    };
    let Ok(path): std::result::Result<String, _> = env.get_string(&path).map(Into::into) else {
        return 0;
    };
    let Ok(hjson): std::result::Result<String, _> = env.get_string(&headers_json).map(Into::into)
    else {
        return 0;
    };
    let Ok(headers): std::result::Result<Vec<(String, String)>, _> = serde_json::from_str(&hjson)
    else {
        return 0;
    };
    let body_bytes = if body.is_null() {
        Vec::new()
    } else {
        match env.convert_byte_array(body) {
            Ok(b) => b,
            Err(_) => return 0,
        }
    };
    let Ok(map) = sessions().lock() else {
        return 0;
    };
    map.get(&id)
        .is_some_and(|h| {
            h.tx.try_send(Command::Http(TunneledHttpRequest {
                req_id: req_id as u16,
                method,
                path,
                headers,
                body: Bytes::from(body_bytes),
            }))
            .is_ok()
        })
        .into()
}

#[no_mangle]
pub extern "system" fn Java_com_aether_core_network_transport_StealthBridge_stop(
    _: JNIEnv,
    _: JObject,
    id: jlong,
) {
    if let Ok(mut map) = sessions().lock() {
        map.remove(&id);
    }
}
