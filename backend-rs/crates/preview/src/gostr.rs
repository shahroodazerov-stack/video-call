//! Go string semantics over raw bytes.
//!
//! Go strings are byte strings that are *usually* UTF-8. The link-preview service handles page bytes and
//! percent-decoded URLs that need not be valid UTF-8, and its observable output (rune-based truncation, the JSON
//! encoding and its size budget) depends on how Go treats invalid sequences: each invalid byte is one rune that
//! decodes to U+FFFD. These helpers reproduce that behaviour exactly.

/// U+FFFD as UTF-8.
const REPLACEMENT: &[u8] = "\u{FFFD}".as_bytes();

/// Decodes the first rune of `b` like Go's `utf8.DecodeRune`: an invalid or truncated sequence yields
/// `(U+FFFD, 1)`; an empty slice yields `(U+FFFD, 0)`.
pub(crate) fn decode_rune(b: &[u8]) -> (char, usize) {
    let Some(&first) = b.first() else {
        return ('\u{FFFD}', 0);
    };
    if first < 0x80 {
        return (char::from(first), 1);
    }
    let len = match first {
        0xC2..=0xDF => 2,
        0xE0..=0xEF => 3,
        0xF0..=0xF4 => 4,
        _ => return ('\u{FFFD}', 1),
    };
    match b.get(..len).map(std::str::from_utf8) {
        Some(Ok(s)) => s.chars().next().map_or(('\u{FFFD}', 1), |c| (c, len)),
        _ => ('\u{FFFD}', 1),
    }
}

/// Go `utf8.RuneCount`: every invalid byte counts as one rune.
pub(crate) fn rune_count(b: &[u8]) -> usize {
    let mut n = 0;
    for chunk in b.utf8_chunks() {
        n += chunk.valid().chars().count() + chunk.invalid().len();
    }
    n
}

/// Go `strings.ToValidUTF8(s, "\uFFFD")`: each *run* of invalid bytes becomes a single U+FFFD.
pub(crate) fn to_valid_utf8(b: &[u8]) -> String {
    let mut out = String::with_capacity(b.len());
    let mut in_invalid_run = false;
    for chunk in b.utf8_chunks() {
        if !chunk.valid().is_empty() {
            out.push_str(chunk.valid());
            in_invalid_run = false;
        }
        if !chunk.invalid().is_empty() && !in_invalid_run {
            out.push('\u{FFFD}');
            in_invalid_run = true;
        }
    }
    out
}

/// The preview's `clean`: `strings.Join(strings.Fields(strings.ToValidUTF8(s, "\uFFFD")), " ")`.
/// `Fields` splits on Unicode White_Space, the same set as [`char::is_whitespace`].
pub(crate) fn clean(b: &[u8]) -> String {
    let valid = to_valid_utf8(b);
    let mut out = String::with_capacity(valid.len());
    for field in valid.split_whitespace() {
        if !out.is_empty() {
            out.push(' ');
        }
        out.push_str(field);
    }
    out
}

/// The preview's `truncate(s, n)`: unchanged when it has at most `n` runes, otherwise the first `n-1` runes
/// (invalid bytes become U+FFFD, as Go's `[]rune` conversion does), `strings.TrimSpace`d, plus `…`.
pub(crate) fn truncate(b: &[u8], max_runes: usize) -> Vec<u8> {
    if rune_count(b) <= max_runes {
        return b.to_vec();
    }
    let keep = max_runes.saturating_sub(1);
    let mut head = String::with_capacity(b.len().min(keep * 4));
    let mut rest = b;
    for _ in 0..keep {
        let (c, size) = decode_rune(rest);
        if size == 0 {
            break;
        }
        head.push(c);
        rest = &rest[size..];
    }
    let mut out = head.trim().as_bytes().to_vec();
    out.extend_from_slice("…".as_bytes());
    out
}

/// Go `unicode.ToLower` for one rune (simple case mapping). Rust's `char::to_lowercase` is the full mapping; it
/// differs only for U+0130, which Go maps to `i`.
pub(crate) fn go_lower_char(c: char) -> char {
    if c.is_ascii() {
        return c.to_ascii_lowercase();
    }
    if c == '\u{130}' {
        return 'i';
    }
    let mut lower = c.to_lowercase();
    match (lower.next(), lower.next()) {
        (Some(l), None) => l,
        _ => c,
    }
}

/// Go `strings.ToLower(strings.TrimSpace(s))` for a byte string (invalid bytes map to U+FFFD, which is how Go's
/// `ToLower` rewrites them).
pub(crate) fn lower_trimmed(b: &[u8]) -> String {
    let text = String::from_utf8_lossy(b);
    text.trim().chars().map(go_lower_char).collect()
}

/// Appends `s` as a JSON string exactly as Go's `encoding/json` encodes it (HTML-safe escaping, `\u2028`/`\u2029`
/// escaped, every invalid UTF-8 byte replaced by `\ufffd`).
pub(crate) fn write_json_string(out: &mut Vec<u8>, s: &[u8]) {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    out.push(b'"');
    let mut i = 0;
    let mut start = 0;
    while i < s.len() {
        let b = s[i];
        if b < 0x80 {
            let safe = b >= 0x20 && b != b'"' && b != b'\\' && b != b'<' && b != b'>' && b != b'&';
            if safe {
                i += 1;
                continue;
            }
            out.extend_from_slice(&s[start..i]);
            match b {
                b'\\' | b'"' => out.extend_from_slice(&[b'\\', b]),
                0x08 => out.extend_from_slice(b"\\b"),
                0x0C => out.extend_from_slice(b"\\f"),
                b'\n' => out.extend_from_slice(b"\\n"),
                b'\r' => out.extend_from_slice(b"\\r"),
                b'\t' => out.extend_from_slice(b"\\t"),
                _ => out.extend_from_slice(&[
                    b'\\',
                    b'u',
                    b'0',
                    b'0',
                    HEX[usize::from(b >> 4)],
                    HEX[usize::from(b & 0xF)],
                ]),
            }
            i += 1;
            start = i;
            continue;
        }
        let (c, size) = decode_rune(&s[i..]);
        if c == '\u{FFFD}' && size == 1 {
            out.extend_from_slice(&s[start..i]);
            out.extend_from_slice(b"\\ufffd");
            i += 1;
            start = i;
            continue;
        }
        if c == '\u{2028}' || c == '\u{2029}' {
            out.extend_from_slice(&s[start..i]);
            out.extend_from_slice(if c == '\u{2028}' { b"\\u2028" } else { b"\\u2029" });
            i += size;
            start = i;
            continue;
        }
        i += size;
    }
    out.extend_from_slice(&s[start..]);
    out.push(b'"');
}

/// Replaces every NUL byte with U+FFFD (the tokenizer's `bytes.ReplaceAll(s, "\x00", "\uFFFD")`).
pub(crate) fn replace_nul(b: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(b.len());
    for &c in b {
        if c == 0 {
            out.extend_from_slice(REPLACEMENT);
        } else {
            out.push(c);
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn json(s: &[u8]) -> String {
        let mut out = Vec::new();
        write_json_string(&mut out, s);
        String::from_utf8(out).unwrap_or_default()
    }

    #[test]
    fn json_escaping_matches_go() {
        assert_eq!(json(b"a\"b\\c"), r#""a\"b\\c""#);
        assert_eq!(json(b"\x08\x0c\n\r\t\x01\x1f"), r#""\b\f\n\r\t\u0001\u001f""#);
        assert_eq!(json(b"<>&"), r#""\u003c\u003e\u0026""#);
        assert_eq!(json("\u{2028}\u{2029}".as_bytes()), r#""\u2028\u2029""#);
        assert_eq!(json("\u{7f}é…".as_bytes()), "\"\u{7f}é…\"");
        assert_eq!(json(b"a\xffb\xe2\x82"), r#""a\ufffdb\ufffd\ufffd""#);
    }

    #[test]
    fn clean_collapses_invalid_runs_and_whitespace() {
        assert_eq!(clean(b"  The   Real Title "), "The Real Title");
        assert_eq!(clean(b"a\xff\xfe\xfdb"), "a\u{FFFD}b");
        assert_eq!(clean(b"a\xffx\xfeb"), "a\u{FFFD}x\u{FFFD}b");
        assert_eq!(clean("x\u{a0}y\u{2028}z\u{85}w".as_bytes()), "x y z w");
        // A surrogate encoding is three invalid bytes in Go: one run, one replacement.
        assert_eq!(clean(b"a\xed\xa0\x80b"), "a\u{FFFD}b");
    }

    #[test]
    fn truncate_matches_go() {
        assert_eq!(truncate(b"hello world", 7), "hello…".as_bytes());
        assert_eq!(truncate(b"abc  def", 6), "abc…".as_bytes());
        assert_eq!(truncate(b"short", 5), b"short");
        assert_eq!(truncate("ééé".as_bytes(), 2), "é…".as_bytes());
        // Invalid bytes count as one rune each and become U+FFFD when cut.
        assert_eq!(truncate(b"\xff\xff\xff", 3), b"\xff\xff\xff");
        assert_eq!(truncate(b"\xff\xff\xff\xff", 3), "\u{FFFD}\u{FFFD}…".as_bytes());
    }

    #[test]
    fn rune_decoding() {
        assert_eq!(decode_rune(b""), ('\u{FFFD}', 0));
        assert_eq!(decode_rune("é".as_bytes()), ('é', 2));
        assert_eq!(decode_rune(b"\xc3"), ('\u{FFFD}', 1));
        assert_eq!(decode_rune(b"\xed\xa0\x80"), ('\u{FFFD}', 1));
        assert_eq!(rune_count(b"a\xe2\x82"), 3);
        assert_eq!(lower_trimmed(" OG:Tİtle\t".as_bytes()), "og:title");
        assert_eq!(replace_nul(b"a\0b"), "a\u{FFFD}b".as_bytes());
    }

    #[test]
    fn hostile_bytes_never_panic_and_stay_valid_utf8() {
        let mut rng = aether_core::fuzz::Rng::new(0x57);
        let seed = "héllo wörld \u{1F600} \u{FFFD}".as_bytes();
        rng.exercise(&[seed], 20_000, 40, |b| {
            let _ = (decode_rune(b), rune_count(b), lower_trimmed(b), clean(b), to_valid_utf8(b));
            for max in [0, 1, 5, 100] {
                let t = truncate(b, max);
                assert!(t == b || rune_count(&t) <= max.max(1), "{b:?} → {t:?}");
            }
            let mut json = Vec::new();
            write_json_string(&mut json, b);
            assert!(serde_json::from_slice::<String>(&json).is_ok(), "{json:?}");
            let _ = replace_nul(b);
        });
    }
}
