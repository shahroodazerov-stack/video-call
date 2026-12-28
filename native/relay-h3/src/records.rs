use super::{Listener, Result};
use bytes::Bytes;
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    sync::mpsc,
};

pub(super) async fn exchange(
    conn: quinn::Connection,
    auth: &[u8],
    mut outbound: mpsc::Receiver<Bytes>,
    listener: &mut impl Listener,
) -> Result<i32> {
    if !(8..=4096).contains(&auth.len()) {
        return Err("authorization length".into());
    }
    let (mut tx, mut rx) = conn.open_bi().await?;
    let mut header = Vec::with_capacity(2 + auth.len());
    header.extend_from_slice(&(auth.len() as u16).to_be_bytes());
    header.extend_from_slice(auth);
    tx.write_all(&header).await?;
    drop(header);
    let status = http::StatusCode::from_u16(rx.read_u16().await?)?;
    if status != http::StatusCode::OK {
        return Ok(status.as_u16().into());
    }
    listener.direct_ready()?;
    let (app, link) = tokio::io::duplex(8192);
    let (mut read, mut write) = tokio::io::split(app);
    let send = async {
        while let Some(frame) = outbound.recv().await {
            write.write_all(&frame).await?;
        }
        Ok::<(), std::io::Error>(())
    };
    // Coalesce progress under load. Keep JNI calls in the receiving task.
    let (activity, mut events) = mpsc::channel(1);
    let progress = || {
        let _ = activity.try_send(());
    };
    let receive = async {
        let mut buf = [0u8; 8192];
        loop {
            let n = tokio::select! {
                n = read.read(&mut buf) => n?,
                Some(()) = events.recv() => {
                    listener.symbol()?;
                    continue;
                }
            };
            if n == 0 {
                return Ok::<(), Box<dyn std::error::Error>>(());
            }
            listener.receive(&buf[..n])?;
        }
    };
    tokio::pin!(receive);
    tokio::select! {
    r=aether_records::pump_observed(&conn,tx,rx,link,progress)=>{ r?; receive.await?; },
    r=send=>r?,
    r=&mut receive=>r?,
    }
    Ok(0)
}
