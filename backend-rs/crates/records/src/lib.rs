//! Ordered bytes on one dedicated QUIC connection. Only one coded record in
//! each direction can be outstanding. An ACK releases transport credit only.
//! No plaintext, keys, or identities are retained across connections.
use bytes::{Buf, BufMut, Bytes, BytesMut};
use reed_solomon_erasure::galois_8::ReedSolomon;
use std::{io, time::Duration};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt, DuplexStream},
    sync::watch,
};

pub const ALPN: &[u8] = b"aether-relay-rs/2";
pub const BUFFER: usize = 4096;
const PART: usize = 120;
const MIN: usize = 1;
const MAX: usize = 1200;
const REPAIR: usize = 48;
const INVALID: io::ErrorKind = io::ErrorKind::InvalidData;

fn code(len: usize) -> io::Result<ReedSolomon> {
    if !(MIN..=MAX).contains(&len) {
        return Err(INVALID.into());
    }
    ReedSolomon::new(len.div_ceil(PART), REPAIR).map_err(|_| INVALID.into())
}

fn encode(start: u64, data: &[u8]) -> io::Result<Vec<Bytes>> {
    let rs = code(data.len())?;
    let width = data.len().div_ceil(rs.data_shard_count());
    let mut parts = vec![vec![0; width]; rs.total_shard_count()];
    for (dst, src) in parts.iter_mut().zip(data.chunks(width)) {
        dst[..src.len()].copy_from_slice(src)
    }
    rs.encode(&mut parts).map_err(|_| INVALID)?;
    Ok(parts
        .into_iter()
        .enumerate()
        .map(|(i, p)| {
            let mut b = BytesMut::with_capacity(11 + width);
            b.put_u64(start);
            b.put_u16(data.len() as u16);
            b.put_u8(i as u8);
            b.extend_from_slice(&p);
            b.freeze()
        })
        .collect())
}

struct Record {
    start: u64,
    len: usize,
    rs: ReedSolomon,
    parts: Vec<Option<Vec<u8>>>,
    count: usize,
}
impl Record {
    fn new(start: u64, len: usize) -> io::Result<Self> {
        let rs = code(len)?;
        Ok(Self { start, len, parts: vec![None; rs.total_shard_count()], rs, count: 0 })
    }
    fn insert(&mut self, mut packet: Bytes) -> io::Result<()> {
        if packet.len() < 11 || packet.get_u64() != self.start || usize::from(packet.get_u16()) != self.len {
            return Err(INVALID.into());
        }
        let i = usize::from(packet.get_u8());
        if packet.len() != self.len.div_ceil(self.rs.data_shard_count()) || i >= self.parts.len() {
            return Err(INVALID.into());
        }
        if self.parts[i].is_none() {
            self.parts[i] = Some(packet.to_vec());
            self.count += 1
        }
        Ok(())
    }
    fn ready(&self) -> bool {
        self.count >= self.rs.data_shard_count()
    }
    fn recover(mut self) -> io::Result<Vec<u8>> {
        self.rs.reconstruct_data(&mut self.parts).map_err(|_| INVALID)?;
        let mut data = Vec::with_capacity(self.len + PART);
        for part in self.parts.into_iter().take(self.rs.data_shard_count()) {
            data.extend(part.ok_or(INVALID)?)
        }
        data.truncate(self.len);
        Ok(data)
    }
}
fn advance(offset: u64, n: usize) -> io::Result<u64> {
    offset.checked_add(n as u64).ok_or_else(|| INVALID.into())
}
fn ack(conn: &quinn::Connection, end: u64) -> io::Result<()> {
    conn.send_datagram(Bytes::copy_from_slice(&end.to_be_bytes())).map_err(io::Error::other)
}

/// Use after TLS identity checks, on the only bidirectional stream for this ALPN.
/// The sender never resumes stream writes until the coded range is acknowledged,
/// so a late stream prefix cannot be confused with a subsequent range.
pub async fn pump(
    conn: &quinn::Connection,
    tx: quinn::SendStream,
    rx: quinn::RecvStream,
    app: DuplexStream,
) -> io::Result<()> {
    pump_observed(conn, tx, rx, app, || {}).await
}

/// Report only a new, validated symbol on this authenticated connection.
/// This callback never releases credit or acknowledges application data.
pub async fn pump_observed(
    conn: &quinn::Connection,
    mut tx: quinn::SendStream,
    mut rx: quinn::RecvStream,
    app: DuplexStream,
    mut on_symbol: impl FnMut(),
) -> io::Result<()> {
    let (mut from, mut to) = tokio::io::split(app);
    let (report, mut confirmed) = watch::channel(0u64);
    let send = async {
        let mut offset = 0;
        let mut buf = [0; MAX];
        loop {
            let mut n = from.read(&mut buf).await?;
            if n == 0 {
                return Ok(());
            }
            let delayed = conn.rtt() >= Duration::from_secs(1);
            // Coalesce adjacent controls to avoid multiple stream gaps. A short
            // isolated reply should not block the next record waiting for its
            // own round trip. Keep accepting all legal v2 symbol lengths.
            if delayed && n < 320 {
                let deadline = tokio::time::Instant::now() + Duration::from_millis(600);
                while n < 320 {
                    match tokio::time::timeout_at(deadline, from.read(&mut buf[n..])).await {
                        Ok(Ok(0)) | Err(_) => break,
                        Ok(Ok(more)) => n += more,
                        Ok(Err(e)) => return Err(e),
                    }
                }
            }
            let end = advance(offset, n)?;
            if !delayed || n < 320 {
                tx.write_all(&buf[..n]).await?;
            } else {
                let parts = encode(offset, &buf[..n])?;
                let repair = async {
                    for p in parts.iter().cycle() {
                        // Leave capacity for reverse acknowledgements and control. Do not
                        // enqueue a train of repair symbols behind stalled congestion control.
                        while conn.datagram_send_buffer_space() < BUFFER - 128 {
                            tokio::time::sleep(Duration::from_millis(400)).await;
                        }
                        conn.send_datagram_wait(p.clone()).await.map_err(io::Error::other)?;
                        tokio::time::sleep(Duration::from_millis((p.len() as u64 + 61) * 34)).await;
                    }
                    Err::<(), io::Error>(INVALID.into())
                };
                tokio::select! {
                r=repair=>return r,
                _=tokio::time::sleep(Duration::from_secs(420))=>return Err(io::ErrorKind::TimedOut.into()),
                result=confirmed.wait_for(|last|*last>=end)=>{
                if *result.map_err(|_|INVALID)?!=end{return Err(INVALID.into())}
                }
                }
            }
            offset = end;
        }
    };
    let recv = async {
        let mut offset = 0;
        let mut pending: Option<Record> = None;
        let mut buf = [0; 8192];
        loop {
            tokio::select! {
            result=rx.read(&mut buf)=>{
            let Some(n)=result? else{return Ok(())};
            offset=advance(offset,n)?;
            if pending.as_ref().is_some_and(|p|offset>p.start){return Err(INVALID.into())}
            to.write_all(&buf[..n]).await?;
            }
            result=conn.read_datagram()=>{
            let packet=result.map_err(io::Error::other)?;
            let mut h=packet.as_ref();
            if h.len()<8{return Err(INVALID.into())}
            let start=h.get_u64();
            if h.is_empty(){report.send_if_modified(|v|{if *v<start{*v=start;true}else{false}});continue}
            if h.len()<3{return Err(INVALID.into())}
            let n=usize::from(h.get_u16());
            if !(MIN..=MAX).contains(&n){return Err(INVALID.into())}
            let end=advance(start,n)?;
            if end<=offset {ack(conn,end)?;continue}
            if start<offset{return Err(INVALID.into())}
            if pending.is_none(){pending=Some(Record::new(start,n)?)}
            let record=pending.as_mut().ok_or(INVALID)?;
            let prior=record.count;
            record.insert(packet)?;
            if record.count>prior && prior<record.rs.data_shard_count(){on_symbol();}
            }
            }
            if pending.as_ref().is_some_and(|p| p.start == offset && p.ready()) {
                let data = pending.take().ok_or(INVALID)?.recover()?;
                to.write_all(&data).await?;
                offset = advance(offset, data.len())?;
                ack(conn, offset)?;
            }
        }
    };
    tokio::select! {r=send=>r,r=recv=>r}
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;
    #[test]
    fn recover_without_originals() {
        for n in [MIN, 5, 119, 120, 121, 319, 320, 634, 747, 820, MAX] {
            let data: Vec<_> = (0..n).map(|i| i as u8).collect();
            let parts = encode(123, &data).unwrap();
            let mut r = Record::new(123, n).unwrap();
            for p in parts.into_iter().rev().take(n.div_ceil(PART)) {
                r.insert(p.clone()).unwrap();
                r.insert(p).unwrap();
            }
            assert_eq!(r.recover().unwrap(), data);
        }
    }
    #[test]
    fn reject_wrong_ranges_and_duplicates_do_not_fill_holes() {
        let p = encode(42, &[1; 500]).unwrap();
        let mut r = Record::new(42, 500).unwrap();
        for _ in 0..10 {
            r.insert(p[0].clone()).unwrap()
        }
        assert_eq!(r.count, 1);
        assert!(!r.ready());
        assert!(r.insert(p[1].slice(..12)).is_err());
        assert!(Record::new(41, 500).unwrap().insert(p[1].clone()).is_err());
        assert!(Record::new(42, 501).unwrap().insert(p[1].clone()).is_err());
        assert!(Record::new(0, 0).is_err());
        assert!(Record::new(0, MAX + 1).is_err());
        assert!(advance(u64::MAX, 1).is_err());
    }
}
