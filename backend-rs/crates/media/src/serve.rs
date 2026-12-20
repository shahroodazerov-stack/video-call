//! The decision half of Go's `http.ServeContent` (contract 04 §1.12 a–c): conditional requests and byte ranges.

use crate::httpdate;
use http::{HeaderMap, Method};

/// A byte range `[start, start+len)`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Range {
    pub start: u64,
    pub len: u64,
}

/// What to answer.
#[derive(Debug, PartialEq, Eq)]
pub enum Decision {
    NotModified,
    PreconditionFailed,
    /// 416; `true` when the ranges failed to overlap (adds `Content-Range: bytes */size`).
    Unsatisfiable(bool),
    Full,
    Partial(Vec<Range>),
}

#[derive(PartialEq, Eq)]
enum Cond {
    None,
    True,
    False,
}

fn header<'a>(h: &'a HeaderMap, name: &str) -> &'a str {
    h.get(name).and_then(|v| v.to_str().ok()).unwrap_or("")
}

/// Go `scanETag`: the etag (with `W/` and quotes) and the remainder, or None.
fn scan_etag(s: &str) -> Option<(&str, &str)> {
    let s = s.trim_start_matches([' ', '\t', '\r', '\n']);
    let start = if s.starts_with("W/") { 2 } else { 0 };
    let b = s.as_bytes();
    if b.len() - start < 2 || b[start] != b'"' {
        return None;
    }
    for (i, &c) in b.iter().enumerate().skip(start + 1) {
        match c {
            0x21 | 0x23..=0x7e | 0x80..=0xff => {}
            b'"' => return Some((&s[..=i], &s[i + 1..])),
            _ => return None,
        }
    }
    None
}

fn strong_match(a: &str, b: &str) -> bool {
    a == b && !a.is_empty() && a.starts_with('"')
}

fn weak_match(a: &str, b: &str) -> bool {
    a.strip_prefix("W/").unwrap_or(a) == b.strip_prefix("W/").unwrap_or(b)
}

fn check_etags(list: &str, etag: &str, strong: bool) -> Cond {
    let mut s = list.trim();
    if s.is_empty() {
        return Cond::None;
    }
    loop {
        s = s.trim_start_matches([' ', '\t', '\r', '\n']);
        if s.is_empty() {
            return Cond::False;
        }
        if let Some(rest) = s.strip_prefix(',') {
            s = rest;
            continue;
        }
        if let Some(rest) = s.strip_prefix('*') {
            let _ = rest;
            return Cond::True;
        }
        let Some((tag, rest)) = scan_etag(s) else { return Cond::False };
        if if strong { strong_match(tag, etag) } else { weak_match(tag, etag) } {
            return Cond::True;
        }
        s = rest;
    }
}

/// Go `parseRange` (1.26, 200-range limit): Ok(None) = serve the whole object.
fn parse_range(s: &str, size: u64) -> Result<Vec<Range>, bool> {
    let Some(spec) = s.strip_prefix("bytes=") else { return Err(false) };
    if s.matches(',').count() + 1 > 200 {
        return Ok(Vec::new());
    }
    let trim = |x: &str| x.trim_matches([' ', '\t', '\r', '\n']).to_owned();
    let mut out = Vec::new();
    let mut no_overlap = false;
    for ra in spec.split(',') {
        let ra = trim(ra);
        if ra.is_empty() {
            continue;
        }
        let Some((start, end)) = ra.split_once('-') else { return Err(false) };
        let (start, end) = (trim(start), trim(end));
        let size_i = size as i64;
        if start.is_empty() {
            if end.is_empty() || end.starts_with('-') {
                return Err(false);
            }
            let mut i: i64 = end.parse().map_err(|_| false)?;
            if i < 0 {
                return Err(false);
            }
            if i > size_i {
                i = size_i;
            }
            out.push(Range { start: (size_i - i) as u64, len: i as u64 });
        } else {
            let i: i64 = start.parse().map_err(|_| false)?;
            if i < 0 {
                return Err(false);
            }
            if i >= size_i {
                no_overlap = true;
                continue;
            }
            let len = if end.is_empty() {
                size_i - i
            } else {
                let mut e: i64 = end.parse().map_err(|_| false)?;
                if i > e {
                    return Err(false);
                }
                if e >= size_i {
                    e = size_i - 1;
                }
                e - i + 1
            };
            out.push(Range { start: i as u64, len: len as u64 });
        }
    }
    if no_overlap && out.is_empty() {
        return Err(true);
    }
    Ok(out)
}

/// Decides the response for a GET/HEAD of an object of `size` bytes with strong `etag` (quoted) last modified at
/// `modified` (Unix seconds).
pub fn decide(method: &Method, h: &HeaderMap, size: u64, etag: &str, modified: i64) -> Decision {
    let get_or_head = *method == Method::GET || *method == Method::HEAD;
    let mut c = check_etags(header(h, "if-match"), etag, true);
    if c == Cond::None {
        let ius = header(h, "if-unmodified-since");
        if !ius.is_empty() {
            if let Some(t) = httpdate::parse(ius) {
                c = if modified <= t { Cond::True } else { Cond::False };
            }
        }
    }
    if c == Cond::False {
        return Decision::PreconditionFailed;
    }
    match check_etags(header(h, "if-none-match"), etag, false) {
        Cond::True => {
            return if get_or_head { Decision::NotModified } else { Decision::PreconditionFailed };
        }
        Cond::None if get_or_head => {
            let ims = header(h, "if-modified-since");
            if let Some(t) = (!ims.is_empty()).then(|| httpdate::parse(ims)).flatten() {
                if modified <= t {
                    return Decision::NotModified;
                }
            }
        }
        _ => {}
    }
    let mut range = header(h, "range");
    if !range.is_empty() && get_or_head {
        let ir = header(h, "if-range");
        if !ir.is_empty() {
            let ok = match scan_etag(ir) {
                Some((tag, _)) => strong_match(tag, etag),
                None => httpdate::parse(ir) == Some(modified),
            };
            if !ok {
                range = "";
            }
        }
    }
    if range.is_empty() {
        return Decision::Full;
    }
    match parse_range(range, size) {
        Err(no_overlap) => Decision::Unsatisfiable(no_overlap),
        Ok(r) if r.is_empty() || r.iter().map(|r| r.len).sum::<u64>() > size => Decision::Full,
        Ok(r) => Decision::Partial(r),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use http::HeaderValue;

    const SIZE: u64 = 65_636;
    const ETAG: &str = "\"d0b665b32ff7a0e590c5911fa6a69061\"";
    const MOD: i64 = 1_800_000_000 + 15 * 86_400;

    fn d(pairs: &[(&'static str, &str)]) -> Decision {
        let mut h = HeaderMap::new();
        for (k, v) in pairs {
            h.insert(*k, HeaderValue::from_str(v).unwrap());
        }
        decide(&Method::GET, &h, SIZE, ETAG, MOD)
    }

    fn one(start: u64, len: u64) -> Decision {
        Decision::Partial(vec![Range { start, len }])
    }

    #[test]
    fn ranges_match_go() {
        assert_eq!(d(&[]), Decision::Full);
        assert_eq!(d(&[("range", "bytes=65530-65545")]), one(65_530, 16));
        assert_eq!(d(&[("range", "bytes=65600-")]), one(65_600, 36));
        assert_eq!(d(&[("range", "bytes=65600-99999999")]), one(65_600, 36));
        assert_eq!(d(&[("range", "bytes=99999-")]), Decision::Unsatisfiable(true));
        assert_eq!(d(&[("range", "bytes=10-5")]), Decision::Unsatisfiable(false));
        assert_eq!(d(&[("range", "items=0-5")]), Decision::Unsatisfiable(false));
        assert_eq!(d(&[("range", "bytes=-0")]), one(SIZE, 0));
        assert_eq!(d(&[("range", "bytes=-50")]), one(SIZE - 50, 50));
        assert_eq!(d(&[("range", "bytes=0-65635,0-10")]), Decision::Full);
        assert_eq!(d(&[("range", "bytes=+0-1")]), one(0, 2));
        assert_eq!(
            d(&[("range", "bytes=0-1, 10-11")]),
            Decision::Partial(vec![Range { start: 0, len: 2 }, Range { start: 10, len: 2 }])
        );
        let many = format!("bytes={}", vec!["0-0"; 201].join(","));
        assert_eq!(d(&[("range", &many)]), Decision::Full, "over 200 ranges are ignored");
    }

    #[test]
    fn preconditions_match_go() {
        let date = httpdate::format(MOD);
        let earlier = httpdate::format(MOD - 1);
        assert_eq!(d(&[("if-none-match", ETAG)]), Decision::NotModified);
        assert_eq!(d(&[("if-none-match", &format!("W/{ETAG}"))]), Decision::NotModified);
        assert_eq!(d(&[("if-none-match", "*")]), Decision::NotModified);
        assert_eq!(d(&[("if-none-match", "\"other\"")]), Decision::Full);
        assert_eq!(d(&[("if-match", "\"other\", \"x\"")]), Decision::PreconditionFailed);
        assert_eq!(d(&[("if-match", &format!("W/{ETAG}"))]), Decision::PreconditionFailed, "weak never matches");
        assert_eq!(d(&[("if-match", &format!("\"a\", {ETAG}"))]), Decision::Full);
        assert_eq!(d(&[("if-unmodified-since", &earlier)]), Decision::PreconditionFailed);
        assert_eq!(d(&[("if-unmodified-since", "garbage")]), Decision::Full);
        assert_eq!(d(&[("if-modified-since", &date)]), Decision::NotModified);
        assert_eq!(d(&[("if-modified-since", &earlier)]), Decision::Full);
        assert_eq!(d(&[("range", "bytes=0-1"), ("if-range", ETAG)]), one(0, 2));
        assert_eq!(d(&[("range", "bytes=0-1"), ("if-range", "\"stale\"")]), Decision::Full);
        assert_eq!(d(&[("range", "bytes=0-1"), ("if-range", &date)]), one(0, 2));
        assert_eq!(d(&[("range", "bytes=0-1"), ("if-range", &earlier)]), Decision::Full);
    }

    #[test]
    fn hostile_conditional_and_range_headers_never_panic() {
        let seeds: [&[u8]; 6] = [
            b"bytes=0-99, 200-, -500",
            b"bytes=9223372036854775806-9223372036854775807",
            b"bytes=-9223372036854775807",
            b"\"d0b665b32ff7a0e590c5911fa6a69061\", W/\"x\"",
            b"Sun, 06 Nov 1994 08:49:37 GMT",
            b"Sunday, 06-Nov-94 08:49:37 GMT",
        ];
        let names = ["range", "if-range", "if-match", "if-none-match", "if-modified-since", "if-unmodified-since"];
        let mut rng = aether_core::fuzz::Rng::new(0x5e);
        rng.exercise(&seeds, 20_000, 48, |b| {
            let s = String::from_utf8_lossy(b);
            for size in [0, 1, SIZE] {
                if let Ok(ranges) = parse_range(&s, size) {
                    assert!(ranges.iter().all(|r| r.start.checked_add(r.len).is_some_and(|end| end <= size)));
                }
            }
            let _ = crate::httpdate::parse(&s);
            if let Ok(v) = HeaderValue::from_str(&s) {
                let mut h = HeaderMap::new();
                h.insert(names[b.len() % names.len()], v.clone());
                h.insert("range", v);
                let _ = decide(&Method::GET, &h, SIZE, ETAG, MOD);
            }
        });
    }
}
