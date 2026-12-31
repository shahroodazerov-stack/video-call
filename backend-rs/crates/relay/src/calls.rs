//! 1:1 call signalling routed through the relay (contract 03 §11, Go `calls.Signaler`).

use crate::session::{Fail, error_frame, frame, with_mailbox_id};
use crate::{Relay, pb};
use aether_core::{Principal, Ulid};
use aether_proto::Message;
use aether_proto::wire::{self, call_signal, server_error::Code, server_frame};
use bytes::Bytes;

const MAX_CALL_ID: usize = 64;
const REASON_DECLINED: i32 = 3;
const REASON_ANSWERED_ELSEWHERE: i32 = 6;
/// How long call set-up is worth delivering. The callee rings for 45 s; an offer that reaches a phone later than this
/// would ring for a caller who has given up (the stored hangup then tells it about the missed call).
const SETUP_TTL_MS: i64 = 60_000;

const BAD_SIGNAL: (Code, &str) = (Code::BadFrame, "calls: malformed call signal");
const UNKNOWN_CALLEE: (Code, &str) = (Code::UnknownRecipient, "calls: unknown callee or device");
const TURN_UNAVAILABLE: (Code, &str) = (Code::Internal, "calls: TURN is not configured");

/// Handles one `CallSignal`; `raw` is its serialized form when available (forwarded with the sender restamped).
pub(crate) async fn handle(
    relay: &Relay,
    p: Principal,
    sig: wire::CallSignal,
    raw: Option<&[u8]>,
    seq: u32,
) -> Result<Vec<Vec<u8>>, Fail> {
    let err = |(code, msg): (Code, &str)| Ok(vec![error_frame(code, msg, seq)]);
    if sig.call_id.is_empty() || sig.call_id.len() > MAX_CALL_ID {
        return err(BAD_SIGNAL);
    }
    if matches!(sig.payload, Some(call_signal::Payload::TurnRequest(_))) {
        if !relay.turn.enabled() {
            return err(TURN_UNAVAILABLE);
        }
        let ttl = relay.turn.ttl.as_secs();
        let expiry = relay.clock.now_secs() + ttl as i64;
        let (username, password) =
            aether_turn::auth::rest_credentials(&relay.turn.secret, &p.user_id.to_string(), expiry);
        let creds = wire::TurnCredentials {
            username,
            password,
            ttl_s: ttl as u32,
            uris: aether_turn::pick::uris_for(
                &relay.turn.uris,
                p.user_id.as_bytes(),
                aether_turn::pick::HOSTS_PER_USER,
            ),
        };
        let reply = wire::CallSignal {
            call_id: sig.call_id,
            payload: Some(call_signal::Payload::TurnCredentials(creds)),
            ..Default::default()
        };
        return Ok(vec![frame(server_frame::Body::Call(reply))]);
    }
    if sig.to_user.len() != 16 {
        return err(BAD_SIGNAL);
    }
    let to = Ulid(sig.to_user[..].try_into().map_err(|_| Fail::Internal("to_user".into()))?);
    let all = relay.devices_of(to, 0, None)?;
    let mut targets: Vec<u8> = if sig.to_device == 0 {
        if !matches!(sig.payload, Some(call_signal::Payload::Offer(_) | call_signal::Payload::Hangup(_))) {
            return err(BAD_SIGNAL);
        }
        all
    } else {
        all.into_iter().filter(|&d| u32::from(d) == sig.to_device).collect()
    };
    if to == p.user_id {
        targets.retain(|&d| d != p.device_id);
    }
    if targets.is_empty() {
        return err(UNKNOWN_CALLEE);
    }
    let setup_expires = relay.clock.now_ms() + SETUP_TTL_MS;
    relay.count_call_signal();
    // (mailbox id, expiry). Set-up is stored for a minute: that is what wakes a sleeping phone to ring, and what a
    // phone that changes networks mid-call catches up on.
    let (msg_id, expires_at) = match &sig.payload {
        Some(call_signal::Payload::Offer(o)) if !o.sdp.is_empty() || !o.sealed.is_empty() => {
            relay.count_call_offer(o.video);
            (Ulid::new(), setup_expires)
        }
        Some(call_signal::Payload::Answer(a)) if !a.sdp.is_empty() || !a.sealed.is_empty() => {
            (Ulid::new(), setup_expires)
        }
        Some(call_signal::Payload::Ice(i)) if !i.candidates.is_empty() || !i.sealed.is_empty() => {
            (Ulid::new(), setup_expires)
        }
        Some(call_signal::Payload::IceRestart(r)) if !r.sdp.is_empty() || !r.sealed.is_empty() => {
            (Ulid::new(), setup_expires)
        }
        Some(call_signal::Payload::Ringing(_)) => (Ulid([0; 16]), 0),
        // Kept as long as any message, so a device that was off for days can still record the missed call.
        Some(call_signal::Payload::Hangup(_)) => (Ulid::new(), 0),
        _ => return err(BAD_SIGNAL),
    };
    // A sleeping phone's connection can look alive for a while. Ringing cannot wait for the unanswered-delivery
    // timeout, so an offer pushes those devices at once; offline ones are woken by the route below.
    let online: Vec<u8> = if matches!(sig.payload, Some(call_signal::Payload::Offer(_))) {
        targets.iter().copied().filter(|&d| relay.bus.is_online(to, d)).collect()
    } else {
        Vec::new()
    };
    // What the other devices of whoever sent this are told, so that they stop ringing.
    let stop = match &sig.payload {
        Some(call_signal::Payload::Answer(_)) => Some(REASON_ANSWERED_ELSEWHERE),
        Some(call_signal::Payload::Hangup(h)) if h.reason == REASON_DECLINED && to != p.user_id => {
            Some(REASON_DECLINED)
        }
        _ => None,
    };
    let call_id = sig.call_id.clone();
    let out = call_frame(raw, sig, p, msg_id);
    relay.route(to, &targets, msg_id, out, 0, expires_at).await?;
    relay.wake(to, &online);
    if let Some(reason) = stop {
        // Stop this user's other devices from ringing, including one the stored offer is still waking.
        let mine = relay.devices_of(p.user_id, 0, Some(p))?;
        if !mine.is_empty() {
            let hangup = wire::CallSignal {
                call_id,
                from_user: Bytes::copy_from_slice(&p.user_id.0),
                from_device: u32::from(p.device_id),
                to_user: Bytes::copy_from_slice(&p.user_id.0),
                to_device: 0,
                payload: Some(call_signal::Payload::Hangup(call_signal::HangupDetail { reason })),
            };
            let id = Ulid::new();
            let f = Bytes::from(with_mailbox_id(frame(server_frame::Body::Call(hangup)), id));
            relay.route(p.user_id, &mine, id, f, 0, setup_expires).await?;
        }
    }
    Ok(vec![Vec::new()])
}

/// `ServerFrame{call: sig', mailbox_id}` with `from_user`/`from_device` restamped to the sender; `id` is zero for a
/// frame that is not stored.
fn call_frame(raw: Option<&[u8]>, sig: wire::CallSignal, p: Principal, id: Ulid) -> Bytes {
    let mut inner = Vec::with_capacity(raw.map_or(0, <[u8]>::len) + 24);
    if !raw.is_some_and(|r| pb::copy_without(r, &[2, 3], &mut inner)) {
        inner.clear();
        wire::CallSignal { from_user: Bytes::new(), from_device: 0, ..sig }.encode(&mut inner).ok();
    }
    pb::put_bytes(&mut inner, 2, &p.user_id.0);
    pb::put_uint(&mut inner, 3, u64::from(p.device_id));
    let mut out = Vec::with_capacity(inner.len() + 24);
    pb::put_len(&mut out, 5, inner.len());
    out.extend_from_slice(&inner);
    Bytes::from(if id.is_zero() { out } else { with_mailbox_id(out, id) })
}
