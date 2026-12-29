//! Optional Android HTTP/3 and stealth TCP/443 relay. No protocol framing or credentials are persisted.
#[cfg(feature = "records")]
mod records;
pub mod stealth;
#[cfg(feature = "native-ws")]
mod ws;
use bytes::{Buf, Bytes};
use http::{header, Request};
use jni::{
    objects::{JByteArray, JObject, JObjectArray, JString, JValue},
    sys::{jboolean, jint, jlong},
    JNIEnv,
};
use rustls::pki_types::CertificateDer;
use std::{
    collections::HashMap,
    net::SocketAddr,
    sync::{Arc, Mutex, OnceLock},
    time::Duration,
};
use tokio::sync::{mpsc, oneshot};

type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;
const MAX_WIRE: usize = (256 << 10) + 4;
struct Handle {
    tx: mpsc::Sender<Bytes>,
    // Dropping the handle interrupts even a blocked connect, read or write.
    _cancel: oneshot::Sender<()>,
}
fn active() -> &'static Mutex<HashMap<i64, Handle>> {
    static MAP: OnceLock<Mutex<HashMap<i64, Handle>>> = OnceLock::new();
    MAP.get_or_init(Default::default)
}
struct Registration(i64);
impl Drop for Registration {
    fn drop(&mut self) {
        if let Ok(mut map) = active().lock() {
            map.remove(&self.0);
        }
    }
}

trait Listener {
    fn authorize(&mut self, chain: &[CertificateDer<'static>]) -> Result<Vec<u8>>;
    fn ready(&mut self) -> Result<()>;
    #[cfg(any(feature = "records", feature = "native-ws"))]
    fn direct_ready(&mut self) -> Result<()> {
        self.ready()
    }
    #[cfg(feature = "records")]
    fn symbol(&mut self) -> Result<()> {
        Ok(())
    }
    fn receive(&mut self, bytes: &[u8]) -> Result<()>;
}

async fn relay(
    addr: SocketAddr,
    url: http::Uri,
    roots: rustls::RootCertStore,
    mut outbound: mpsc::Receiver<Bytes>,
    listener: &mut impl Listener,
) -> Result<i32> {
    if url.scheme_str() != Some("https")
        || !matches!(
            url.path(),
            "/v1/relay/stream" | "/v1/relay/ws" | "/v1/relay/auto"
        )
        || url.authority().is_none_or(|a| a.as_str().contains('@'))
        || url.query().is_some()
        || url.port_u16().unwrap_or(443) != addr.port()
    {
        return Err("invalid relay endpoint".into());
    }
    if matches!(url.path(), "/v1/relay/ws" | "/v1/relay/auto") {
        #[cfg(not(feature = "native-ws"))]
        return Err("websocket feature disabled".into());
        #[cfg(feature = "native-ws")]
        return ws::connect(addr, url, roots, outbound, listener).await;
    }
    let host = url.host().ok_or("no host")?.trim_matches(['[', ']']);
    let crypto = Arc::new(rustls::crypto::CryptoProvider {
        cipher_suites: vec![
            rustls::crypto::ring::cipher_suite::TLS13_AES_128_GCM_SHA256,
            rustls::crypto::ring::cipher_suite::TLS13_AES_256_GCM_SHA384,
            rustls::crypto::ring::cipher_suite::TLS13_CHACHA20_POLY1305_SHA256,
        ],
        ..rustls::crypto::aws_lc_rs::default_provider()
    });
    let mut tls = rustls::ClientConfig::builder_with_provider(crypto)
        .with_protocol_versions(&[&rustls::version::TLS13])?
        .with_root_certificates(roots)
        .with_no_client_auth();
    tls.alpn_protocols = vec![b"h3".to_vec()];
    #[cfg(feature = "records")]
    tls.alpn_protocols.insert(0, aether_records::ALPN.to_vec());
    let config = quinn::crypto::rustls::QuicClientConfig::try_from(tls)?;
    let mut config = quinn::ClientConfig::new(Arc::new(config));
    let mut transport = quinn::TransportConfig::default();
    #[cfg(feature = "contact-probes")]
    transport.keep_alive_interval(Some(Duration::from_secs(if cfg!(feature = "records") {
        7
    } else {
        4
    })));
    #[cfg(feature = "records")]
    transport
        .congestion_controller_factory(Arc::new(quinn::congestion::BbrConfig::default()))
        .datagram_receive_buffer_size(Some(aether_records::BUFFER))
        .datagram_send_buffer_size(aether_records::BUFFER);
    transport
        .max_idle_timeout(Some(Duration::from_secs(300).try_into()?))
        .mtu_discovery_config(None)
        .max_concurrent_bidi_streams(0u8.into())
        .max_concurrent_uni_streams(4u8.into())
        .receive_window((512u32 << 10).into())
        .send_window(512 << 10);
    config.transport_config(Arc::new(transport));
    let bind = if addr.is_ipv4() {
        "0.0.0.0:0"
    } else {
        "[::]:0"
    };
    let ep = quinn::Endpoint::client(bind.parse()?)?;
    let conn = ep.connect_with(config, addr, host)?.await?;
    let chain = conn
        .peer_identity()
        .ok_or("missing identity")?
        .downcast::<Vec<CertificateDer<'static>>>()
        .map_err(|_| "missing certificates")?;
    let mut authorization = header::HeaderValue::from_bytes(&listener.authorize(&chain)?)?;
    if !authorization.as_bytes().starts_with(b"Bearer ") {
        return Err("no authorization".into());
    }
    authorization.set_sensitive(true);
    #[cfg(feature = "records")]
    if conn
        .handshake_data()
        .and_then(|h| h.downcast::<quinn::crypto::rustls::HandshakeData>().ok())
        .and_then(|h| h.protocol)
        .as_deref()
        == Some(aether_records::ALPN)
    {
        return records::exchange(conn, authorization.as_bytes(), outbound, listener).await;
    }
    #[cfg(feature = "contact-probes")]
    let path = conn.clone();
    let (mut driver, mut requests) = h3::client::new(h3_quinn::Connection::new(conn)).await?;
    let _driver =
        tokio::spawn(async move { std::future::poll_fn(|cx| driver.poll_close(cx)).await });
    let req = Request::post(url)
        .header("aether-relay-mode", "dedicated-v1")
        .header(header::CONTENT_TYPE, "application/vnd.aether.frames")
        .header(header::AUTHORIZATION, authorization)
        .body(())?;
    let mut stream = requests.send_request(req).await?;
    let status = stream.recv_response().await?.status();
    if status != http::StatusCode::OK {
        return Ok(status.as_u16().into());
    }
    listener.ready()?;
    let (mut writer, mut reader) = stream.split();
    let send = async {
        while let Some(frame) = outbound.recv().await {
            // Bound outstanding stream data, including retransmissions queued by Quinn.
            // Re-evaluate on each write so a recovered path gets its normal window back.
            #[cfg(feature = "contact-probes")]
            path.set_send_window(if path.rtt() >= Duration::from_secs(1) {
                850
            } else {
                512 << 10
            });
            writer.send_data(frame).await?;
        }
        Ok::<_, Box<dyn std::error::Error>>(())
    };
    let receive = async {
        while let Some(mut chunk) = reader.recv_data().await? {
            while chunk.has_remaining() {
                let n = chunk.remaining().min(32768);
                listener.receive(&chunk.copy_to_bytes(n))?;
            }
        }
        Ok::<_, Box<dyn std::error::Error>>(())
    };
    tokio::select! { r=send => r?, r=receive => r? }
    Ok(0)
}

struct Android<'a, 'b> {
    env: &'b mut JNIEnv<'a>,
    callback: JObject<'a>,
}
impl Listener for Android<'_, '_> {
    fn authorize(&mut self, chain: &[CertificateDer<'static>]) -> Result<Vec<u8>> {
        if !(1..=16).contains(&chain.len()) {
            return Err("chain length".into());
        }
        let certs = self
            .env
            .new_object_array(chain.len() as i32, "[B", JObject::null())?;
        for (i, der) in chain.iter().enumerate() {
            let bytes = self
                .env
                .auto_local(self.env.byte_array_from_slice(der.as_ref())?);
            self.env.set_object_array_element(&certs, i as i32, bytes)?;
        }
        let result = self
            .env
            .call_method(
                &self.callback,
                "authorize",
                "([[B)[B",
                &[JValue::Object(&certs)],
            )?
            .l()?;
        Ok(self.env.convert_byte_array(JByteArray::from(result))?)
    }
    fn ready(&mut self) -> Result<()> {
        if !self
            .env
            .call_method(&self.callback, "ready", "()Z", &[])?
            .z()?
        {
            return Err("cancelled".into());
        }
        Ok(())
    }
    #[cfg(any(feature = "records", feature = "native-ws"))]
    fn direct_ready(&mut self) -> Result<()> {
        if !self
            .env
            .call_method(&self.callback, "directReady", "()Z", &[])?
            .z()?
        {
            return Err("cancelled".into());
        }
        Ok(())
    }
    #[cfg(feature = "records")]
    fn symbol(&mut self) -> Result<()> {
        self.env.call_method(&self.callback, "symbol", "()V", &[])?;
        Ok(())
    }
    fn receive(&mut self, data: &[u8]) -> Result<()> {
        let b = self.env.auto_local(self.env.byte_array_from_slice(data)?);
        if !self
            .env
            .call_method(&self.callback, "receive", "([B)Z", &[JValue::Object(&b)])?
            .z()?
        {
            return Err("receiver closed".into());
        }
        Ok(())
    }
}

#[no_mangle]
pub extern "system" fn Java_com_aether_core_network_transport_QuinnBridge_run<'a>(
    mut env: JNIEnv<'a>,
    _: JObject<'a>,
    id: jlong,
    url: JString<'a>,
    remote: JString<'a>,
    anchors: JObjectArray<'a>,
    callback: JObject<'a>,
) -> jint {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| -> Result<i32> {
        let url: String = env.get_string(&url)?.into();
        let addr: String = env.get_string(&remote)?.into();
        let mut roots = rustls::RootCertStore::empty();
        for i in 0..env.get_array_length(&anchors)? {
            let element = env.get_object_array_element(&anchors, i)?;
            let bytes = env.auto_local(JByteArray::from(element));
            let cert = env.convert_byte_array(&*bytes)?;
            let _ = roots.add(CertificateDer::from(cert));
        }
        if roots.is_empty() {
            return Err("no Android roots".into());
        }
        let (tx, rx) = mpsc::channel(8);
        let (cancel, stopped) = oneshot::channel();
        {
            let mut map = active().lock().map_err(|_| "lock")?;
            if map.len() >= 4 || map.contains_key(&id) {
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
        let _guard = Registration(id);
        if !env.call_method(&callback, "active", "()Z", &[])?.z()? {
            return Ok(0);
        }
        let mut listener = Android {
            env: &mut env,
            callback,
        };
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()?;
        let connection = relay(addr.parse()?, url.parse()?, roots, rx, &mut listener);
        rt.block_on(async {
            tokio::select! { biased; _=stopped=>Ok(0), r=connection=>r }
        })
    }))
    .ok()
    .and_then(std::result::Result::ok)
    .unwrap_or(-1)
}

#[cfg(all(feature = "native-ws", any(target_os = "android", target_os = "linux")))]
#[no_mangle]
pub extern "system" fn Java_com_aether_core_network_transport_QuinnBridge_writeState(
    _: JNIEnv,
    _: JObject,
    fd: jint,
) -> jint {
    if fd < 0 {
        return -1;
    }
    // SAFETY: the Android caller holds its own duplicate descriptor open
    // through this synchronous call. Neither retain it nor take ownership.
    ws::platform_write_state(unsafe { std::os::fd::BorrowedFd::borrow_raw(fd) })
}

#[no_mangle]
pub extern "system" fn Java_com_aether_core_network_transport_QuinnBridge_stop(
    _: JNIEnv,
    _: JObject,
    id: jlong,
) {
    if let Ok(mut map) = active().lock() {
        map.remove(&id);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_aether_core_network_transport_QuinnBridge_write(
    env: JNIEnv,
    _: JObject,
    id: jlong,
    data: JByteArray,
) -> jboolean {
    let Ok(bytes) = env.convert_byte_array(data) else {
        return 0;
    };
    if bytes.len() > MAX_WIRE {
        return 0;
    }
    let Ok(map) = active().lock() else { return 0 };
    map.get(&id)
        .is_some_and(|h| h.tx.try_send(Bytes::from(bytes)).is_ok())
        .into()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicBool, Ordering};

    struct Probe {
        #[cfg(feature = "records")]
        symbols: usize,
        called: Arc<AtomicBool>,
        data: Vec<u8>,
        ready: bool,
        allow: bool,
    }
    impl Listener for Probe {
        #[cfg(feature = "records")]
        fn symbol(&mut self) -> Result<()> {
            self.symbols += 1;
            Ok(())
        }
        fn authorize(&mut self, certs: &[CertificateDer<'static>]) -> Result<Vec<u8>> {
            assert!(!certs.is_empty());
            self.called.store(true, Ordering::SeqCst);
            if !self.allow {
                return Err("local policy".into());
            }
            Ok(b"Bearer fixture".to_vec())
        }
        fn ready(&mut self) -> Result<()> {
            self.ready = true;
            Ok(())
        }
        fn receive(&mut self, data: &[u8]) -> Result<()> {
            assert!(self.ready);
            self.data.extend_from_slice(data);
            Ok(())
        }
    }

    #[tokio::test(flavor = "current_thread")]
    async fn authenticated_stream_and_rejections() {
        let id = rcgen::generate_simple_self_signed(vec!["localhost".to_owned()]).unwrap();
        let leaf = id.cert.der().clone();
        let key = rustls::pki_types::PrivatePkcs8KeyDer::from(id.signing_key.serialize_der());
        let provider = Arc::new(rustls::crypto::CryptoProvider {
            cipher_suites: vec![rustls::crypto::ring::cipher_suite::TLS13_AES_128_GCM_SHA256],
            ..rustls::crypto::aws_lc_rs::default_provider()
        });
        let mut cfg = rustls::ServerConfig::builder_with_provider(provider)
            .with_protocol_versions(&[&rustls::version::TLS13])
            .unwrap()
            .with_no_client_auth()
            .with_single_cert(vec![leaf.clone()], key.into())
            .unwrap();
        cfg.alpn_protocols = vec![b"h3".to_vec()];
        let server = quinn::ServerConfig::with_crypto(Arc::new(
            quinn::crypto::rustls::QuicServerConfig::try_from(cfg).unwrap(),
        ));
        let ep = quinn::Endpoint::server(server, "127.0.0.1:0".parse().unwrap()).unwrap();
        let addr = ep.local_addr().unwrap();
        let mut roots = rustls::RootCertStore::empty();
        roots.add(leaf).unwrap();
        let (sent, mut observed) = mpsc::channel(2);
        tokio::spawn(async move {
            while let Some(incoming) = ep.accept().await {
                let sent = sent.clone();
                tokio::spawn(async move {
                    let Ok(conn) = incoming.await else { return };
                    let Ok(mut h) =
                        h3::server::Connection::<_, Bytes>::new(h3_quinn::Connection::new(conn))
                            .await
                    else {
                        return;
                    };
                    let Ok(Some(req)) = h.accept().await else {
                        return;
                    };
                    let (req, mut s) = req.resolve_request().await.unwrap();
                    assert_eq!(req.method(), http::Method::POST);
                    assert_eq!(req.headers()["aether-relay-mode"], "dedicated-v1");
                    assert_eq!(req.headers()[header::AUTHORIZATION], "Bearer fixture");
                    sent.send(()).await.unwrap();
                    s.send_response(http::Response::new(())).await.unwrap();
                    let mut chunk = s.recv_data().await.unwrap().unwrap();
                    s.send_data(chunk.copy_to_bytes(chunk.remaining()))
                        .await
                        .unwrap();
                    s.finish().await.unwrap();
                    let _ = h.accept().await;
                });
            }
        });
        for (host, allow) in [
            ("other.invalid", true),
            ("localhost", false),
            ("localhost", true),
        ] {
            let url = format!("https://{host}:{}/v1/relay/stream", addr.port())
                .parse()
                .unwrap();
            let mut p = Probe {
                #[cfg(feature = "records")]
                symbols: 0,
                called: Default::default(),
                ready: false,
                data: vec![],
                allow,
            };
            let (tx, rx) = mpsc::channel(1);
            tx.send(Bytes::from_static(b"test")).await.unwrap();
            let result = tokio::time::timeout(
                Duration::from_secs(10),
                relay(addr, url, roots.clone(), rx, &mut p),
            )
            .await
            .unwrap();
            assert_eq!(p.called.load(Ordering::SeqCst), host == "localhost");
            if host == "localhost" && allow {
                result.unwrap();
                assert_eq!(p.data, b"test");
                assert!(observed.try_recv().is_ok());
            } else {
                assert!(result.is_err());
                assert!(!p.ready);
                assert!(observed.try_recv().is_err());
            }
        }
    }
    #[cfg(feature = "native-ws")]
    #[tokio::test(flavor = "current_thread")]
    async fn fast_probe_closes_before_sending_any_bytes() {
        use tokio::io::AsyncReadExt;
        let tcp = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = tcp.local_addr().unwrap();
        let mut probe = Probe {
            #[cfg(feature = "records")]
            symbols: 0,
            called: Arc::new(AtomicBool::new(false)),
            data: Vec::new(),
            ready: false,
            allow: false,
        };
        let (_tx, rx) = mpsc::channel(1);
        let url = format!("https://localhost:{}/v1/relay/auto", addr.port());
        let code = relay(
            addr,
            url.parse().unwrap(),
            rustls::RootCertStore::empty(),
            rx,
            &mut probe,
        )
        .await
        .unwrap();
        assert_eq!(code, -2);
        assert!(!probe.called.load(Ordering::SeqCst));
        let (mut peer, _) = tcp.accept().await.unwrap();
        assert_eq!(peer.read(&mut [0; 1]).await.unwrap(), 0);
    }

    #[cfg(feature = "native-ws")]
    #[tokio::test(flavor = "current_thread")]
    async fn direct_tls_ws_verifies_before_upgrade_and_keeps_binary_framing() {
        use futures_util::{SinkExt, StreamExt};
        use tokio_tungstenite::tungstenite::{
            handshake::server::{Request, Response},
            Message,
        };
        let id = rcgen::generate_simple_self_signed(vec!["localhost".to_owned()]).unwrap();
        let leaf = id.cert.der().clone();
        let key = rustls::pki_types::PrivatePkcs8KeyDer::from(id.signing_key.serialize_der());
        let mut config = rustls::ServerConfig::builder_with_provider(Arc::new(
            rustls_graviola::default_provider(),
        ))
        .with_protocol_versions(&[&rustls::version::TLS13])
        .unwrap()
        .with_no_client_auth()
        .with_single_cert(vec![leaf.clone()], key.into())
        .unwrap();
        config.alpn_protocols = vec![b"http/1.1".to_vec()];
        let mut roots = rustls::RootCertStore::empty();
        roots.add(leaf).unwrap();
        let accept = tokio_rustls::TlsAcceptor::from(Arc::new(config));
        let tcp = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = tcp.local_addr().unwrap();
        let server = tokio::spawn(async move {
            let (client, _) = tcp.accept().await.unwrap();
            assert!(accept.accept(client).await.is_err());
            let (client, _) = tcp.accept().await.unwrap();
            let client = accept.accept(client).await.unwrap();
            assert!(tokio_tungstenite::accept_async(client).await.is_err());
            let (client, _) = tcp.accept().await.unwrap();
            let client = accept.accept(client).await.unwrap();
            assert_eq!(
                client
                    .get_ref()
                    .1
                    .negotiated_key_exchange_group()
                    .unwrap()
                    .name(),
                rustls::NamedGroup::X25519MLKEM768
            );
            assert_eq!(
                client.get_ref().1.handshake_kind(),
                Some(rustls::HandshakeKind::Full)
            );
            let mut socket = tokio_tungstenite::accept_hdr_async(
                client,
                |r: &Request, mut response: Response| {
                    assert_eq!(r.uri().path(), "/v1/relay/ws");
                    assert_eq!(r.headers()[header::AUTHORIZATION], "Bearer fixture");
                    assert_eq!(
                        r.headers()[header::SEC_WEBSOCKET_PROTOCOL],
                        "aether.relay.v1"
                    );
                    response.headers_mut().insert(
                        header::SEC_WEBSOCKET_PROTOCOL,
                        "aether.relay.v1".parse().unwrap(),
                    );
                    Ok(response)
                },
            )
            .await
            .unwrap();
            let msg = socket.next().await.unwrap().unwrap();
            assert_eq!(msg, Message::binary(vec![1, 2, 3]));
            socket.send(msg).await.unwrap();
            socket.close(None).await.unwrap();
        });
        for (host, allow) in [
            ("other.invalid", true),
            ("localhost", false),
            ("localhost", true),
        ] {
            let url = format!("https://{host}:{}/v1/relay/ws", addr.port())
                .parse()
                .unwrap();
            let mut p = Probe {
                #[cfg(feature = "records")]
                symbols: 0,
                called: Default::default(),
                ready: false,
                data: vec![],
                allow,
            };
            let (tx, rx) = mpsc::channel(1);
            tx.send(Bytes::from_static(&[1, 2, 3])).await.unwrap();
            let result = tokio::time::timeout(
                Duration::from_secs(10),
                relay(addr, url, roots.clone(), rx, &mut p),
            )
            .await
            .unwrap();
            assert_eq!(p.called.load(Ordering::SeqCst), host == "localhost");
            if host == "localhost" && allow {
                server.await.unwrap();
                assert_eq!(result.unwrap(), 0);
                assert_eq!(p.data, [1, 2, 3]);
                break;
            }
            assert!(result.is_err() && !p.ready);
        }
    }

    #[cfg(feature = "records")]
    #[tokio::test]
    async fn records_wait_for_stream_prefix_and_ack_duplicates_once_delivered() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};

        let id = rcgen::generate_simple_self_signed(vec!["localhost".to_owned()]).unwrap();
        let leaf = id.cert.der().clone();
        let key = rustls::pki_types::PrivatePkcs8KeyDer::from(id.signing_key.serialize_der());
        let provider = Arc::new(rustls::crypto::CryptoProvider {
            cipher_suites: vec![rustls::crypto::ring::cipher_suite::TLS13_AES_128_GCM_SHA256],
            ..rustls::crypto::aws_lc_rs::default_provider()
        });
        let mut cfg = rustls::ServerConfig::builder_with_provider(provider)
            .with_protocol_versions(&[&rustls::version::TLS13])
            .unwrap()
            .with_no_client_auth()
            .with_single_cert(vec![leaf.clone()], key.into())
            .unwrap();
        cfg.alpn_protocols = vec![aether_records::ALPN.to_vec()];
        let server = quinn::ServerConfig::with_crypto(Arc::new(
            quinn::crypto::rustls::QuicServerConfig::try_from(cfg).unwrap(),
        ));
        let ep = quinn::Endpoint::server(server, "127.0.0.1:0".parse().unwrap()).unwrap();
        let addr = ep.local_addr().unwrap();
        let mut roots = rustls::RootCertStore::empty();
        roots.add(leaf).unwrap();

        let server = tokio::spawn(async move {
            let conn = ep.accept().await.unwrap().await.unwrap();
            let (mut tx, mut rx) = conn.accept_bi().await.unwrap();
            let mut auth = vec![0; usize::from(rx.read_u16().await.unwrap())];
            rx.read_exact(&mut auth).await.unwrap();
            assert_eq!(auth, b"Bearer fixture");
            tx.write_u16(200).await.unwrap();
            let mut sent = [0; 4];
            rx.read_exact(&mut sent).await.unwrap();
            assert_eq!(&sent, b"test");
            // Systematic shards, sent out of order before the stream prefix.
            let part = |i: u8| {
                let mut b = Vec::from(3u64.to_be_bytes());
                b.extend_from_slice(&360u16.to_be_bytes());
                b.push(i);
                b.extend_from_slice(&[i; 120]);
                Bytes::from(b)
            };
            for i in [2, 1, 1, 0] {
                conn.send_datagram(part(i)).unwrap();
            }
            assert!(
                tokio::time::timeout(Duration::from_millis(100), conn.read_datagram())
                    .await
                    .is_err()
            );
            tx.write_all(b"one").await.unwrap();
            assert_eq!(
                conn.read_datagram().await.unwrap().as_ref(),
                &363u64.to_be_bytes()
            );
            conn.send_datagram(part(0)).unwrap();
            assert_eq!(
                conn.read_datagram().await.unwrap().as_ref(),
                &363u64.to_be_bytes()
            );
            tx.write_all(b"end").await.unwrap();
            tx.finish().unwrap();
            let _ = conn.closed().await;
        });
        let url = format!("https://localhost:{}/v1/relay/stream", addr.port())
            .parse()
            .unwrap();
        let mut listener = Probe {
            #[cfg(feature = "records")]
            symbols: 0,
            called: Default::default(),
            ready: false,
            data: vec![],
            allow: true,
        };
        let (tx, rx) = mpsc::channel(1);
        tx.send(Bytes::from_static(b"test")).await.unwrap();
        tokio::time::timeout(
            Duration::from_secs(5),
            relay(addr, url, roots, rx, &mut listener),
        )
        .await
        .unwrap()
        .unwrap();
        let mut expected = b"one".to_vec();
        for i in 0..3 {
            expected.extend_from_slice(&[i; 120]);
        }
        expected.extend_from_slice(b"end");
        assert_eq!(listener.data, expected);
        assert!((1..=3).contains(&listener.symbols));
        server.await.unwrap();
    }

    #[cfg(feature = "records")]
    #[tokio::test]
    #[ignore = "wall-clock loopback with delayed UDP and erasures"]
    async fn sparse_record_repair() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};

        let id = rcgen::generate_simple_self_signed(vec!["localhost".to_owned()]).unwrap();
        let leaf = id.cert.der().clone();
        let key = rustls::pki_types::PrivatePkcs8KeyDer::from(id.signing_key.serialize_der());
        let provider = Arc::new(rustls::crypto::CryptoProvider {
            cipher_suites: vec![rustls::crypto::ring::cipher_suite::TLS13_AES_128_GCM_SHA256],
            ..rustls::crypto::aws_lc_rs::default_provider()
        });
        let mut cfg = rustls::ServerConfig::builder_with_provider(provider)
            .with_protocol_versions(&[&rustls::version::TLS13])
            .unwrap()
            .with_no_client_auth()
            .with_single_cert(vec![leaf.clone()], key.into())
            .unwrap();
        cfg.alpn_protocols = vec![aether_records::ALPN.to_vec()];
        let server = quinn::ServerConfig::with_crypto(Arc::new(
            quinn::crypto::rustls::QuicServerConfig::try_from(cfg).unwrap(),
        ));
        let ep = quinn::Endpoint::server(server, "127.0.0.1:0".parse().unwrap()).unwrap();
        let addr = ep.local_addr().unwrap();
        let mut roots = rustls::RootCertStore::empty();
        roots.add(leaf).unwrap();

        let proxy = Arc::new(tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap());
        let via = proxy.local_addr().unwrap();
        tokio::spawn(async move {
            let mut client = None;
            let mut buf = [0; 4096];
            loop {
                let (n, source) = proxy.recv_from(&mut buf).await.unwrap();
                if source == addr {
                    let data = buf[..n].to_vec();
                    let peer = client.unwrap();
                    let socket = proxy.clone();
                    tokio::spawn(async move {
                        tokio::time::sleep(Duration::from_millis(1250)).await;
                        socket.send_to(&data, peer).await.unwrap();
                    });
                } else {
                    client = Some(source);
                    proxy.send_to(&buf[..n], addr).await.unwrap();
                }
            }
        });
        let server = tokio::spawn(async move {
            let conn = ep.accept().await.unwrap().await.unwrap();
            let (mut tx, mut rx) = conn.accept_bi().await.unwrap();
            let mut auth = vec![0; usize::from(rx.read_u16().await.unwrap())];
            rx.read_exact(&mut auth).await.unwrap();
            assert_eq!(auth, b"Bearer fixture");
            tx.write_u16(200).await.unwrap();
            let (app, link) = tokio::io::duplex(8192);
            let pump = aether_records::pump(&conn, tx, rx, link);
            let observe = async {
                let mut app = app;
                let mut body = [0; 360];
                app.read_exact(&mut body).await.unwrap();
                assert_eq!(body, [7; 360]);
                app.write_all(b"confirmed").await.unwrap();
                tokio::time::sleep(Duration::from_secs(4)).await;
            };
            // Discard the first systematic symbol to require actual parity.
            let first = conn.read_datagram().await.unwrap();
            assert_eq!(first[10], 0);
            tokio::select! {r=pump=>panic!("early termination: {r:?}"),_=observe=>{}}
        });
        let url = format!("https://localhost:{}/v1/relay/stream", via.port())
            .parse()
            .unwrap();
        let mut listener = Probe {
            #[cfg(feature = "records")]
            symbols: 0,
            called: Default::default(),
            ready: false,
            data: vec![],
            allow: true,
        };
        let (tx, rx) = mpsc::channel(1);
        tx.send(Bytes::from(vec![7; 360])).await.unwrap();
        let _ = tokio::time::timeout(
            Duration::from_secs(60),
            relay(via, url, roots, rx, &mut listener),
        )
        .await
        .unwrap();
        server.await.unwrap();
        assert_eq!(listener.data, b"confirmed");
    }
}
