//! Raw protobuf wire helpers.
//!
//! The relay forwards client messages (`EncryptedMessage`, `CallSignal`) by rewriting their serialized bytes
//! instead of decoding and re-encoding them: only the server-stamped fields are replaced, everything else —
//! including fields this build does not know (contract 03 §14 G-19) — reaches the recipients byte for byte, as
//! with Go's `proto.Clone`. It also saves a decode/encode round trip per routed message.

/// Protobuf wire types.
const VARINT: u8 = 0;
const I64: u8 = 1;
const LEN: u8 = 2;
const I32: u8 = 5;

/// Reads a varint at `*pos`.
fn varint(b: &[u8], pos: &mut usize) -> Option<u64> {
    let mut v = 0u64;
    for shift in (0..64).step_by(7) {
        let byte = *b.get(*pos)?;
        *pos += 1;
        v |= u64::from(byte & 0x7f) << shift;
        if byte < 0x80 {
            return Some(v);
        }
    }
    None
}

/// One top-level field: its number, wire type, the whole encoding (tag included) and, for length-delimited
/// fields, the payload.
pub struct Field<'a> {
    pub number: u32,
    pub raw: &'a [u8],
    pub payload: Option<&'a [u8]>,
}

/// Iterates the top-level fields of a message; yields `None` (and stops) on malformed input.
pub fn fields(b: &[u8]) -> impl Iterator<Item = Option<Field<'_>>> {
    let mut pos = 0;
    let mut failed = false;
    std::iter::from_fn(move || {
        if failed || pos >= b.len() {
            return None;
        }
        let start = pos;
        let parsed = (|| {
            let tag = varint(b, &mut pos)?;
            let number = u32::try_from(tag >> 3).ok().filter(|n| *n != 0)?;
            let mut payload = None;
            match (tag & 7) as u8 {
                VARINT => {
                    varint(b, &mut pos)?;
                }
                I64 => pos = pos.checked_add(8).filter(|p| *p <= b.len())?,
                I32 => pos = pos.checked_add(4).filter(|p| *p <= b.len())?,
                LEN => {
                    let n = usize::try_from(varint(b, &mut pos)?).ok()?;
                    let end = pos.checked_add(n).filter(|e| *e <= b.len())?;
                    payload = Some(&b[pos..end]);
                    pos = end;
                }
                _ => return None,
            }
            Some(Field { number, raw: &b[start..pos], payload })
        })();
        if parsed.is_none() {
            failed = true;
        }
        Some(parsed)
    })
}

/// The payload of length-delimited field `number` when it occurs exactly once (protobuf merges repeated
/// occurrences of a message field, which byte forwarding cannot reproduce; callers re-encode in that case).
pub fn single_message(b: &[u8], number: u32) -> Option<&[u8]> {
    let mut found = None;
    for f in fields(b) {
        let f = f?;
        if f.number == number {
            if found.is_some() {
                return None;
            }
            found = Some(f.payload?);
        }
    }
    found
}

/// Copies the fields of `b` except those numbered in `drop` into `out`. False on malformed input.
pub fn copy_without(b: &[u8], drop: &[u32], out: &mut Vec<u8>) -> bool {
    for f in fields(b) {
        let Some(f) = f else { return false };
        if !drop.contains(&f.number) {
            out.extend_from_slice(f.raw);
        }
    }
    true
}

pub fn put_varint(out: &mut Vec<u8>, mut v: u64) {
    while v >= 0x80 {
        out.push((v as u8) | 0x80);
        v >>= 7;
    }
    out.push(v as u8);
}

fn put_tag(out: &mut Vec<u8>, number: u32, wire: u8) {
    put_varint(out, (u64::from(number) << 3) | u64::from(wire));
}

/// Appends a varint field, omitted when zero (proto3 implicit presence, as Go marshals it).
pub fn put_uint(out: &mut Vec<u8>, number: u32, v: u64) {
    if v != 0 {
        put_tag(out, number, VARINT);
        put_varint(out, v);
    }
}

/// Appends a bytes/message field, omitted when empty unless `always`.
pub fn put_bytes(out: &mut Vec<u8>, number: u32, v: &[u8]) {
    if !v.is_empty() {
        put_len(out, number, v.len());
        out.extend_from_slice(v);
    }
}

/// Appends the tag and length of a length-delimited field whose `len` payload bytes follow.
pub fn put_len(out: &mut Vec<u8>, number: u32, len: usize) {
    put_tag(out, number, LEN);
    put_varint(out, len as u64);
}

/// Bytes `put_varint` writes for `v`.
pub fn varint_len(v: u64) -> usize {
    (64 - (v | 1).leading_zeros() as usize).div_ceil(7)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn varints_round_trip() {
        for v in [0u64, 1, 127, 128, 300, 16_383, 16_384, u64::from(u32::MAX), u64::MAX] {
            let mut b = Vec::new();
            put_varint(&mut b, v);
            assert_eq!(b.len(), varint_len(v));
            let mut pos = 0;
            assert_eq!(varint(&b, &mut pos), Some(v));
            assert_eq!(pos, b.len());
        }
    }

    #[test]
    fn rewrite_keeps_unknown_fields() {
        // field 1 bytes "ab", field 3 varint 7, unknown field 99 bytes "z", field 8 varint 5
        let mut msg = Vec::new();
        put_bytes(&mut msg, 1, b"ab");
        put_uint(&mut msg, 3, 7);
        put_bytes(&mut msg, 99, b"z");
        put_uint(&mut msg, 8, 5);
        let mut out = Vec::new();
        assert!(copy_without(&msg, &[3, 8], &mut out));
        let mut want = Vec::new();
        put_bytes(&mut want, 1, b"ab");
        put_bytes(&mut want, 99, b"z");
        assert_eq!(out, want);
    }

    #[test]
    fn single_message_rejects_repeats_and_garbage() {
        let mut m = Vec::new();
        put_bytes(&mut m, 2, b"x");
        assert_eq!(single_message(&m, 2), Some(&b"x"[..]));
        put_bytes(&mut m, 2, b"y");
        assert_eq!(single_message(&m, 2), None);
        assert_eq!(single_message(&[0x12, 0x05, 0x01], 2), None);
        assert!(!copy_without(&[0x0b], &[], &mut Vec::new()), "group wire types are refused");
    }

    #[test]
    fn hostile_messages_never_panic_and_rewrites_match_a_decode() {
        use aether_proto::Message;
        use aether_proto::wire::EncryptedMessage;
        let valid = EncryptedMessage {
            id: vec![1; 16].into(),
            sender_user: vec![2; 16].into(),
            sender_device: 3,
            recipient: vec![4; 16].into(),
            recipient_device: 2,
            r#type: 1,
            ciphertext: vec![9; 300].into(),
            server_ts: u64::MAX,
            deliver_at: 1 << 40,
            flags: 1,
            fanout_recipients: vec![5; 32].into(),
            ..EncryptedMessage::default()
        }
        .encode_to_vec();
        let mut rng = aether_core::fuzz::Rng::new(0x9b);
        rng.exercise(&[&valid], 20_000, 64, |b| {
            let mut out = Vec::new();
            let ok = copy_without(b, &[2, 3, 8], &mut out);
            let _ = single_message(b, 7);
            assert!(out.len() <= b.len());
            if !ok {
                return;
            }
            // A walk that succeeded kept whole fields: the rewrite walks cleanly too, without the dropped ones.
            assert!(fields(&out).all(|f| f.is_some_and(|f| ![2, 3, 8].contains(&f.number))));
            // Where prost accepts the input, it reads the rewrite as the same message minus the stamped fields.
            if let Ok(mut m) = EncryptedMessage::decode(b) {
                m.sender_user = Default::default();
                m.sender_device = 0;
                m.server_ts = 0;
                assert_eq!(EncryptedMessage::decode(&out[..]).ok(), Some(m));
            }
        });
    }
}
