//! Virtual time QUIC transport screening only. No HTTP, application or acceptance credit.
use bytes::BytesMut;
use quinn_proto::*;
use std::{
    collections::VecDeque,
    net::SocketAddr,
    sync::Arc,
    time::{Duration, Instant},
};
type Millis = u64;
struct Side {
    pending: usize,
    ep: Endpoint,
    remote: SocketAddr,
    session: Option<(ConnectionHandle, Connection)>,
    inbox: VecDeque<(Millis, BytesMut)>,
    free: Millis,
    rng: u64,
    sent: usize,
    received: usize,
    id: Option<StreamId>,
}
const START: u64 = 5000;
impl Side {
    fn new(server: Option<ServerConfig>, port: u16, rng: u64) -> Self {
        Self {
            pending: 0,
            ep: Endpoint::new(Default::default(), server.map(Arc::new), true, None),
            remote: ([127, 0, 0, 1], port).into(),
            session: None,
            inbox: Default::default(),
            free: 0,
            rng,
            sent: 0,
            received: 0,
            id: None,
        }
    }
    // Approximate IPv4 FIFO. Loss is independent of the acceptance harness.
    // The offered count includes random and outage drops and both directions.
    fn route(&mut self, t: u64, b: &[u8]) {
        if t < START {
            self.inbox.push_back((t + 10, b.into()));
            return;
        }
        let n = b.len() + 28;
        self.sent += n;
        let phase = (t - START) % 60000;
        if phase >= 45000 || self.free.saturating_sub(t) + 25 * n as u64 > 4096 * 25 {
            return;
        }
        self.free = (t + 45000 - phase).min(self.free.max(t) + 25 * n as u64);
        self.rng = self.rng.wrapping_mul(6364136223846793005).wrapping_add(1);
        if self.rng >> 62 != 0 && self.free + 2500 < t + 45000 - phase {
            self.inbox.push_back((self.free + 2500, b.into()))
        }
    }
    fn write(&mut self, n: usize) {
        let c = &mut self.session.as_mut().unwrap().1;
        let _stream = *self
            .id
            .get_or_insert_with(|| c.streams().open(Dir::Bi).unwrap());
        self.pending += n;
    }
    fn drive(&mut self, peer: &mut Side, t: u64, epoch: Instant) -> Option<u64> {
        let now = epoch + Duration::from_millis(t);
        let mut buf = Vec::with_capacity(65536);
        while self.inbox.front().is_some_and(|x| x.0 <= t) {
            let (_, b) = self.inbox.pop_front().unwrap();
            match self.ep.handle(now, self.remote, None, None, b, &mut buf) {
                Some(DatagramEvent::NewConnection(i)) => {
                    self.session = Some(self.ep.accept(i, now, &mut buf, None).unwrap())
                }
                Some(DatagramEvent::ConnectionEvent(_, ev)) => {
                    self.session.as_mut()?.1.handle_event(ev)
                }
                _ => {}
            }
        }
        let (handle, c) = self.session.as_mut()?;
        if c.poll_timeout().is_some_and(|x| x <= now) {
            c.handle_timeout(now)
        }
        while let Some(event) = c.poll_endpoint_events() {
            if let Some(e) = self.ep.handle_event(*handle, event) {
                c.handle_event(e)
            }
        }
        while let Some(e) = c.poll() {
            if matches!(e, Event::ConnectionLost { .. }) {
                return None;
            }
        }
        if self.id.is_none() {
            self.id = c.streams().accept(Dir::Bi)
        }
        if let Some(id) = self.id {
            let mut s = c.recv_stream(id);
            if let Ok(mut chunks) = s.read(true) {
                while let Ok(Some(chunk)) = chunks.next(65536) {
                    self.received += chunk.bytes.len()
                }
                let _ = chunks.finalize();
            };
        }
        if self.pending > 0 {
            if let Ok(sent) = c
                .send_stream(self.id.unwrap())
                .write(&vec![0; self.pending])
            {
                self.pending -= sent;
            }
        }
        buf.clear();
        while let Some(tx) = c.poll_transmit(now, 1, &mut buf) {
            peer.route(t, &buf[..tx.size]);
            buf.clear()
        }
        c.poll_timeout()
            .map(|x| (x - epoch).as_nanos().div_ceil(1000000) as u64)
    }
}
fn run(seed: u64, keep: [u64; 2], size: usize, window: u64, reply: usize) -> (Vec<u64>, usize) {
    let id = rcgen::generate_simple_self_signed(vec!["localhost".into()]).unwrap();
    let key = rustls::pki_types::PrivatePkcs8KeyDer::from(id.signing_key.serialize_der());
    let mut roots = rustls::RootCertStore::empty();
    roots.add(id.cert.der().clone()).unwrap();
    let mut server =
        ServerConfig::with_single_cert(vec![id.cert.der().clone()], key.into()).unwrap();
    let mut client = ClientConfig::with_root_certificates(Arc::new(roots)).unwrap();
    let cfg = |k: u64| {
        let mut trans = TransportConfig::default();
        trans
            .max_idle_timeout(Some(Duration::from_secs(300).try_into().unwrap()))
            .mtu_discovery_config(None)
            .send_window(window)
            .keep_alive_interval((k > 0).then_some(Duration::from_secs(k)));
        Arc::new(trans)
    };
    client.transport_config(cfg(keep[0]));
    server.transport_config(cfg(keep[1]));
    let epoch = Instant::now();
    let mut a = Side::new(None, 8000, seed);
    let mut b = Side::new(Some(server), 8001, seed ^ 0x39cbd0aa);
    a.session = Some(a.ep.connect(epoch, client, a.remote, "localhost").unwrap());
    let mut t = 0;
    // Establish the bidirectional stream before applying the impairment.
    let mut next = 300;
    let mut sent = None;
    let mut need = [0; 2];
    let mut times = vec![];
    for _ in 0..200000 {
        let i = times.len() % 2;
        if t == 300 {
            a.write(50);
            need[1] += 50;
            next = 500
        }
        if t == 500 {
            b.write(50);
            need[0] += 50;
            next = START + 3000
        }
        if t >= START && t == next && sent.is_none() {
            if times.is_empty() {
                assert_eq!((a.received, b.received), (50, 50));
            }
            [&mut a, &mut b][i].write(size);
            need[1 - i] += size;
            sent = Some(t);
            next = t + 600000;
        }
        let ta = a.drive(&mut b, t, epoch);
        let tb = b.drive(&mut a, t, epoch);
        if let Some(start) = sent {
            if [&a, &b][1 - i].received >= need[1 - i] {
                times.push(t - start);
                if times.len() == 32 {
                    break;
                }
                // Synthetic return traffic. This does not verify receipts.
                [&mut a, &mut b][1 - i].write(reply);
                need[i] += reply;
                sent = None;
                let offset = [3000, 18000, 35000, 50000][times.len() % 4];
                next = t + 60000 - (t - START + 60000 - offset) % 60000;
            } else if t >= start + 600000 {
                break;
            }
        }
        t = [
            ta,
            tb,
            a.inbox.front().map(|x| x.0),
            b.inbox.front().map(|x| x.0),
            Some(next),
        ]
        .into_iter()
        .flatten()
        .min()
        .unwrap()
        .max(t + 1);
    }
    (times, a.sent + b.sent)
}
fn main() {
    let screen = std::env::args().any(|a| a == "--windows");
    let sizes = if screen { [690, 820] } else { [720, 820] };
    let configs: &[(u64, [u64; 2])] = if screen {
        &[
            (850, [5, 5]),
            (850, [7, 7]),
            (65536, [5, 5]),
            (65536, [7, 7]),
        ]
    } else {
        &[
            (512 << 10, [0, 0]),
            (512 << 10, [5, 0]),
            (512 << 10, [10, 10]),
            (512 << 10, [5, 5]),
            (512 << 10, [4, 4]),
        ]
    };
    for size in sizes {
        for &(window, k) in configs {
            let mut total = vec![];
            let mut full = 0;
            let mut bytes = 0;
            for seed in 1..=16 {
                let (times, n) = run(seed, k, size, window, if screen { 260 } else { 150 });
                bytes += n;
                if times.len() == 32 {
                    full += 1
                }
                total.extend(times);
            }
            total.sort();
            // Do not let early failure make the quantiles look like a passing run.
            if total.is_empty() {
                println!("bytes={size} window={window} keep={k:?} no completed writes");
                continue;
            }
            println!(
                "bytes={size} window={window} keep={k:?} full={full}/16 n={} completed_median_ms={} completed_p95_ms={} offered/completed={}",
                total.len(),
                total[total.len() / 2],
                total[(total.len() * 95).div_ceil(100) - 1],
                bytes / total.len()
            );
        }
    }
}
