//! A byte-exact port of the parts of Go's `net/url` (go1.26) the link-preview service relies on: `Parse`,
//! `String`, `ResolveReference`, `Hostname`/`Port`, `RequestURI` and `ParseQuery`.
//!
//! The preview's cache key and its `url` response field are Go's `(*url.URL).String()`, which keeps host case,
//! explicit default ports and (for non-redirected targets) dot segments, and re-escapes only what it must. A
//! WHATWG serializer would change all of these (contract 04 G-P1), so the Go algorithm is reproduced here over raw
//! bytes (percent-decoding can produce invalid UTF-8, which Go carries along unchanged).

use std::net::IpAddr;

/// A URL parse failure (the reason is never shown to clients).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct UrlError;

type Result<T> = std::result::Result<T, UrlError>;

#[derive(Clone, Copy, PartialEq, Eq)]
enum Mode {
    Path,
    Host,
    Zone,
    UserPassword,
    QueryComponent,
    Fragment,
}

/// Go's `shouldEscape` (the generator of `net/url`'s encoding table).
fn should_escape(c: u8, mode: Mode) -> bool {
    if c.is_ascii_alphanumeric() {
        return false;
    }
    if matches!(mode, Mode::Host | Mode::Zone)
        && matches!(
            c,
            b'!' | b'$'
                | b'&'
                | b'\''
                | b'('
                | b')'
                | b'*'
                | b'+'
                | b','
                | b';'
                | b'='
                | b':'
                | b'['
                | b']'
                | b'<'
                | b'>'
                | b'"'
        )
    {
        return false;
    }
    match c {
        b'-' | b'_' | b'.' | b'~' => return false,
        b'$' | b'&' | b'+' | b',' | b'/' | b':' | b';' | b'=' | b'?' | b'@' => match mode {
            Mode::Path => return c == b'?',
            Mode::UserPassword => return c == b'@' || c == b'/' || c == b'?' || c == b':',
            Mode::QueryComponent => return true,
            Mode::Fragment => return false,
            Mode::Host | Mode::Zone => {}
        },
        _ => {}
    }
    !(mode == Mode::Fragment && matches!(c, b'!' | b'(' | b')' | b'*'))
}

fn unhex(c: u8) -> u8 {
    match c {
        b'0'..=b'9' => c - b'0',
        b'a'..=b'f' => c - b'a' + 10,
        b'A'..=b'F' => c - b'A' + 10,
        _ => 0,
    }
}

/// Go's `unescape(s, mode)`.
fn unescape(s: &[u8], mode: Mode) -> Result<Vec<u8>> {
    let mut i = 0;
    while i < s.len() {
        match s[i] {
            b'%' => {
                if i + 2 >= s.len() || !s[i + 1].is_ascii_hexdigit() || !s[i + 2].is_ascii_hexdigit() {
                    return Err(UrlError);
                }
                if mode == Mode::Host && unhex(s[i + 1]) < 8 && &s[i..i + 3] != b"%25" {
                    return Err(UrlError);
                }
                if mode == Mode::Zone {
                    let v = unhex(s[i + 1]) << 4 | unhex(s[i + 2]);
                    if &s[i..i + 3] != b"%25" && v != b' ' && should_escape(v, Mode::Host) {
                        return Err(UrlError);
                    }
                }
                i += 3;
            }
            c => {
                if matches!(mode, Mode::Host | Mode::Zone) && c < 0x80 && should_escape(c, mode) {
                    return Err(UrlError);
                }
                i += 1;
            }
        }
    }
    let mut out = Vec::with_capacity(s.len());
    let mut i = 0;
    while i < s.len() {
        match s[i] {
            b'%' => {
                out.push(unhex(s[i + 1]) << 4 | unhex(s[i + 2]));
                i += 3;
            }
            b'+' if mode == Mode::QueryComponent => {
                out.push(b' ');
                i += 1;
            }
            c => {
                out.push(c);
                i += 1;
            }
        }
    }
    Ok(out)
}

/// Go's `escape(s, mode)`.
fn escape(s: &[u8], mode: Mode) -> Vec<u8> {
    const UPPER: &[u8; 16] = b"0123456789ABCDEF";
    let mut out = Vec::with_capacity(s.len());
    for &c in s {
        if c == b' ' && mode == Mode::QueryComponent {
            out.push(b'+');
        } else if should_escape(c, mode) {
            out.extend_from_slice(&[b'%', UPPER[usize::from(c >> 4)], UPPER[usize::from(c & 15)]]);
        } else {
            out.push(c);
        }
    }
    out
}

fn valid_encoded(s: &[u8], mode: Mode) -> bool {
    s.iter().all(|&c| {
        matches!(
            c,
            b'!' | b'$'
                | b'&'
                | b'\''
                | b'('
                | b')'
                | b'*'
                | b'+'
                | b','
                | b';'
                | b'='
                | b':'
                | b'@'
                | b'['
                | b']'
                | b'%'
        ) || !should_escape(c, mode)
    })
}

/// `^(:\d*)?$`
fn valid_optional_port(port: &[u8]) -> bool {
    match port.split_first() {
        None => true,
        Some((b':', digits)) => digits.iter().all(u8::is_ascii_digit),
        Some(_) => false,
    }
}

fn valid_userinfo(s: &[u8]) -> bool {
    s.iter().all(|&c| {
        c.is_ascii_alphanumeric()
            || matches!(
                c,
                b'-' | b'.'
                    | b'_'
                    | b':'
                    | b'~'
                    | b'!'
                    | b'$'
                    | b'&'
                    | b'\''
                    | b'('
                    | b')'
                    | b'*'
                    | b'+'
                    | b','
                    | b';'
                    | b'='
                    | b'%'
                    | b'@'
            )
    })
}

fn find(s: &[u8], c: u8) -> Option<usize> {
    s.iter().position(|&b| b == c)
}

fn rfind(s: &[u8], c: u8) -> Option<usize> {
    s.iter().rposition(|&b| b == c)
}

fn find_sub(s: &[u8], sub: &[u8]) -> Option<usize> {
    s.windows(sub.len()).position(|w| w == sub)
}

/// Userinfo of a URL (`user[:password]@`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct Userinfo {
    username: Vec<u8>,
    password: Option<Vec<u8>>,
}

/// A parsed URL with Go's field semantics.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub(crate) struct GoUrl {
    pub scheme: Vec<u8>,
    pub opaque: Vec<u8>,
    pub user: Option<Userinfo>,
    pub host: Vec<u8>,
    pub path: Vec<u8>,
    pub raw_path: Vec<u8>,
    pub omit_host: bool,
    pub force_query: bool,
    pub raw_query: Vec<u8>,
    pub fragment: Vec<u8>,
    pub raw_fragment: Vec<u8>,
}

/// Go `url.Parse`.
pub(crate) fn parse(raw: &[u8]) -> Result<GoUrl> {
    let (u, frag) = match find(raw, b'#') {
        Some(i) => (&raw[..i], &raw[i + 1..]),
        None => (raw, &raw[raw.len()..]),
    };
    let mut url = parse_inner(u)?;
    if !frag.is_empty() {
        url.set_fragment(frag)?;
    }
    Ok(url)
}

fn get_scheme(raw: &[u8]) -> Result<(&[u8], &[u8])> {
    for (i, &c) in raw.iter().enumerate() {
        if c.is_ascii_alphabetic() {
            continue;
        }
        if c.is_ascii_digit() || c == b'+' || c == b'-' || c == b'.' {
            if i == 0 {
                return Ok((&raw[..0], raw));
            }
            continue;
        }
        if c == b':' {
            if i == 0 {
                return Err(UrlError);
            }
            return Ok((&raw[..i], &raw[i + 1..]));
        }
        return Ok((&raw[..0], raw));
    }
    Ok((&raw[..0], raw))
}

fn parse_inner(raw: &[u8]) -> Result<GoUrl> {
    if raw.iter().any(|&b| b < b' ' || b == 0x7f) {
        return Err(UrlError);
    }
    let mut url = GoUrl::default();
    if raw == b"*" {
        url.path = b"*".to_vec();
        return Ok(url);
    }
    let (scheme, mut rest) = get_scheme(raw)?;
    url.scheme = scheme.to_ascii_lowercase();
    if rest.last() == Some(&b'?') && rest.iter().filter(|&&b| b == b'?').count() == 1 {
        url.force_query = true;
        rest = &rest[..rest.len() - 1];
    } else if let Some(i) = find(rest, b'?') {
        url.raw_query = rest[i + 1..].to_vec();
        rest = &rest[..i];
    }
    if !rest.starts_with(b"/") {
        if !url.scheme.is_empty() {
            url.opaque = rest.to_vec();
            return Ok(url);
        }
        let segment = find(rest, b'/').map_or(rest, |i| &rest[..i]);
        if segment.contains(&b':') {
            return Err(UrlError);
        }
    }
    if (!url.scheme.is_empty() || !rest.starts_with(b"///")) && rest.starts_with(b"//") {
        let mut authority = &rest[2..];
        rest = &rest[rest.len()..];
        if let Some(i) = find(authority, b'/') {
            rest = &authority[i..];
            authority = &authority[..i];
        }
        let (user, host) = parse_authority(&url.scheme, authority)?;
        url.user = user;
        url.host = host;
    } else if !url.scheme.is_empty() && rest.starts_with(b"/") {
        url.omit_host = true;
    }
    url.set_path(rest)?;
    Ok(url)
}

fn parse_authority(scheme: &[u8], authority: &[u8]) -> Result<(Option<Userinfo>, Vec<u8>)> {
    let at = rfind(authority, b'@');
    let host = parse_host(scheme, at.map_or(authority, |i| &authority[i + 1..]))?;
    let Some(i) = at else {
        return Ok((None, host));
    };
    let userinfo = &authority[..i];
    if !valid_userinfo(userinfo) {
        return Err(UrlError);
    }
    let user = match find(userinfo, b':') {
        None => Userinfo { username: unescape(userinfo, Mode::UserPassword)?, password: None },
        Some(c) => Userinfo {
            username: unescape(&userinfo[..c], Mode::UserPassword)?,
            password: Some(unescape(&userinfo[c + 1..], Mode::UserPassword)?),
        },
    };
    Ok((Some(user), host))
}

/// Go `netip.ParseAddr` acceptance for a bracketed literal: an IPv6 address (optionally with a non-empty zone) or
/// an IPv4 address. Returns whether it is IPv4 (which brackets may not hold).
fn parse_bracketed_addr(s: &[u8]) -> Result<bool> {
    let text = std::str::from_utf8(s).map_err(|_| UrlError)?;
    let (addr, zone) = match text.split_once('%') {
        Some((a, z)) => (a, Some(z)),
        None => (text, None),
    };
    match addr.parse::<IpAddr>() {
        Ok(IpAddr::V4(_)) if zone.is_none() => Ok(true),
        Ok(IpAddr::V6(_)) if zone.is_none_or(|z| !z.is_empty()) => Ok(false),
        _ => Err(UrlError),
    }
}

fn parse_host(scheme: &[u8], host: &[u8]) -> Result<Vec<u8>> {
    match rfind(host, b'[') {
        Some(i) if i > 0 => return Err(UrlError),
        Some(_) => {
            let close = rfind(host, b']').ok_or(UrlError)?;
            let colon_port = &host[close + 1..];
            if !valid_optional_port(colon_port) {
                return Err(UrlError);
            }
            let colon_port = unescape(colon_port, Mode::Host)?;
            let hostname = host.get(1..close).ok_or(UrlError)?;
            let unescaped = match find_sub(hostname, b"%25") {
                Some(z) => {
                    let mut h = unescape(&hostname[..z], Mode::Host)?;
                    h.extend_from_slice(&unescape(&hostname[z..], Mode::Zone)?);
                    h
                }
                None => unescape(hostname, Mode::Host)?,
            };
            if parse_bracketed_addr(&unescaped)? {
                return Err(UrlError);
            }
            let mut out = Vec::with_capacity(unescaped.len() + 2 + colon_port.len());
            out.push(b'[');
            out.extend_from_slice(&unescaped);
            out.push(b']');
            out.extend_from_slice(&colon_port);
            return Ok(out);
        }
        None => {
            if let Some(first) = find(host, b':') {
                // Go 1.26 (`urlstrictcolons`): for http(s) the port starts at the first colon, so a host with
                // several colons is rejected; other schemes split at the last one.
                let lastc = rfind(host, b':').unwrap_or(first);
                let i = if scheme == b"http" || scheme == b"https" { first } else { lastc };
                if !valid_optional_port(&host[i..]) {
                    return Err(UrlError);
                }
            }
        }
    }
    unescape(host, Mode::Host)
}

/// Go `splitHostPort` (used by `Hostname`/`Port`).
fn split_host_port(host_port: &[u8]) -> (&[u8], &[u8]) {
    let mut host = host_port;
    let mut port: &[u8] = &[];
    if let Some(colon) = rfind(host, b':')
        && valid_optional_port(&host[colon..])
    {
        port = &host[colon + 1..];
        host = &host[..colon];
    }
    if host.len() >= 2 && host.starts_with(b"[") && host.ends_with(b"]") {
        host = &host[1..host.len() - 1];
    }
    (host, port)
}

/// Go `resolvePath`.
fn resolve_path(base: &[u8], reference: &[u8]) -> Vec<u8> {
    let full: Vec<u8> = if reference.is_empty() {
        base.to_vec()
    } else if reference[0] != b'/' {
        let i = rfind(base, b'/').map_or(0, |i| i + 1);
        let mut f = base[..i].to_vec();
        f.extend_from_slice(reference);
        f
    } else {
        reference.to_vec()
    };
    if full.is_empty() {
        return Vec::new();
    }
    let mut dst: Vec<u8> = Vec::with_capacity(full.len() + 1);
    dst.push(b'/');
    let mut first = true;
    let mut last_elem: &[u8];
    let mut remaining: &[u8] = &full;
    loop {
        let (elem, rest, found) = match find(remaining, b'/') {
            Some(i) => (&remaining[..i], &remaining[i + 1..], true),
            None => (remaining, &remaining[remaining.len()..], false),
        };
        last_elem = elem;
        remaining = rest;
        match elem {
            b"." => first = false,
            b".." => {
                match rfind(&dst[1..], b'/') {
                    Some(i) => dst.truncate(i + 1),
                    None => dst.truncate(1),
                }
                first = dst.len() == 1;
            }
            _ => {
                if !first {
                    dst.push(b'/');
                }
                dst.extend_from_slice(elem);
                first = false;
            }
        }
        if !found {
            break;
        }
    }
    if last_elem == b"." || last_elem == b".." {
        dst.push(b'/');
    }
    if dst.len() > 1 && dst[1] == b'/' {
        dst.remove(0);
    }
    dst
}

impl GoUrl {
    fn set_path(&mut self, p: &[u8]) -> Result<()> {
        let path = unescape(p, Mode::Path)?;
        self.raw_path = if escape(&path, Mode::Path) == p { Vec::new() } else { p.to_vec() };
        self.path = path;
        Ok(())
    }

    fn set_fragment(&mut self, f: &[u8]) -> Result<()> {
        let frag = unescape(f, Mode::Fragment)?;
        self.raw_fragment = if escape(&frag, Mode::Fragment) == f { Vec::new() } else { f.to_vec() };
        self.fragment = frag;
        Ok(())
    }

    /// Clears the fragment (`u.Fragment = ""`; Go leaves `RawFragment`, which is inert without `Fragment`).
    pub(crate) fn clear_fragment(&mut self) {
        self.fragment.clear();
    }

    /// Go `EscapedPath`.
    pub(crate) fn escaped_path(&self) -> Vec<u8> {
        if !self.raw_path.is_empty()
            && valid_encoded(&self.raw_path, Mode::Path)
            && unescape(&self.raw_path, Mode::Path).is_ok_and(|p| p == self.path)
        {
            return self.raw_path.clone();
        }
        if self.path == b"*" {
            return b"*".to_vec();
        }
        escape(&self.path, Mode::Path)
    }

    fn escaped_fragment(&self) -> Vec<u8> {
        if !self.raw_fragment.is_empty()
            && valid_encoded(&self.raw_fragment, Mode::Fragment)
            && unescape(&self.raw_fragment, Mode::Fragment).is_ok_and(|f| f == self.fragment)
        {
            return self.raw_fragment.clone();
        }
        escape(&self.fragment, Mode::Fragment)
    }

    /// Whether userinfo is present (even empty, as in `http://@host/`).
    pub(crate) fn has_user(&self) -> bool {
        self.user.is_some()
    }

    /// Go `(*URL).String()`.
    pub(crate) fn to_bytes(&self) -> Vec<u8> {
        let mut buf: Vec<u8> = Vec::with_capacity(
            self.scheme.len() + self.host.len() + self.path.len() + self.raw_query.len() + self.fragment.len() + 16,
        );
        if !self.scheme.is_empty() {
            buf.extend_from_slice(&self.scheme);
            buf.push(b':');
        }
        if !self.opaque.is_empty() {
            buf.extend_from_slice(&self.opaque);
        } else {
            if (!self.scheme.is_empty() || !self.host.is_empty() || self.user.is_some())
                && !(self.omit_host && self.host.is_empty() && self.user.is_none())
            {
                {
                    if !self.host.is_empty() || !self.path.is_empty() || self.user.is_some() {
                        buf.extend_from_slice(b"//");
                    }
                    if let Some(ui) = &self.user {
                        buf.extend_from_slice(&escape(&ui.username, Mode::UserPassword));
                        if let Some(pw) = &ui.password {
                            buf.push(b':');
                            buf.extend_from_slice(&escape(pw, Mode::UserPassword));
                        }
                        buf.push(b'@');
                    }
                    if !self.host.is_empty() {
                        buf.extend_from_slice(&escape(&self.host, Mode::Host));
                    }
                }
            }
            let path = self.escaped_path();
            if !path.is_empty() && path[0] != b'/' && !self.host.is_empty() {
                buf.push(b'/');
            }
            if buf.is_empty() {
                let segment = find(&path, b'/').map_or(&path[..], |i| &path[..i]);
                if segment.contains(&b':') {
                    buf.extend_from_slice(b"./");
                }
            }
            buf.extend_from_slice(&path);
        }
        if self.force_query || !self.raw_query.is_empty() {
            buf.push(b'?');
            buf.extend_from_slice(&self.raw_query);
        }
        if !self.fragment.is_empty() {
            buf.push(b'#');
            buf.extend_from_slice(&self.escaped_fragment());
        }
        buf
    }

    /// Go `Hostname()`.
    pub(crate) fn hostname(&self) -> &[u8] {
        split_host_port(&self.host).0
    }

    /// Go `Port()`.
    pub(crate) fn port(&self) -> &[u8] {
        split_host_port(&self.host).1
    }

    /// Go `ResolveReference` (`base.ResolveReference(ref)`).
    pub(crate) fn resolve_reference(&self, reference: &GoUrl) -> GoUrl {
        let mut url = reference.clone();
        if reference.scheme.is_empty() {
            url.scheme = self.scheme.clone();
        }
        if !reference.scheme.is_empty() || !reference.host.is_empty() || reference.user.is_some() {
            // Errors cannot happen: the input is an escaped path.
            let _ = url.set_path(&resolve_path(&reference.escaped_path(), b""));
            return url;
        }
        if !reference.opaque.is_empty() {
            url.user = None;
            url.host.clear();
            url.path.clear();
            return url;
        }
        if reference.path.is_empty() && !reference.force_query && reference.raw_query.is_empty() {
            url.raw_query = self.raw_query.clone();
            if reference.fragment.is_empty() {
                url.fragment = self.fragment.clone();
                url.raw_fragment = self.raw_fragment.clone();
            }
        }
        if reference.path.is_empty() && !self.opaque.is_empty() {
            url.opaque = self.opaque.clone();
            url.user = None;
            url.host.clear();
            url.path.clear();
            return url;
        }
        url.host = self.host.clone();
        url.user = self.user.clone();
        let _ = url.set_path(&resolve_path(&self.escaped_path(), &reference.escaped_path()));
        url
    }

    /// Go `(*URL).Parse(ref)`: parses `reference` and resolves it against `self`.
    pub(crate) fn join(&self, reference: &[u8]) -> Result<GoUrl> {
        Ok(self.resolve_reference(&parse(reference)?))
    }

    /// Go `RequestURI()`.
    pub(crate) fn request_uri(&self) -> Vec<u8> {
        let mut result = if self.opaque.is_empty() {
            let p = self.escaped_path();
            if p.is_empty() { b"/".to_vec() } else { p }
        } else if self.opaque.starts_with(b"//") {
            let mut r = self.scheme.clone();
            r.push(b':');
            r.extend_from_slice(&self.opaque);
            r
        } else {
            self.opaque.clone()
        };
        if self.force_query || !self.raw_query.is_empty() {
            result.push(b'?');
            result.extend_from_slice(&self.raw_query);
        }
        result
    }

    /// `net/http`'s `removeEmptyPort` applied by `NewRequest`: drops a trailing `:` after the host.
    pub(crate) fn remove_empty_port(&mut self) {
        let last_colon = rfind(&self.host, b':');
        let last_bracket = rfind(&self.host, b']');
        let has_port = match (last_colon, last_bracket) {
            (Some(c), Some(b)) => c > b,
            (Some(_), None) => true,
            _ => false,
        };
        if has_port && self.host.last() == Some(&b':') {
            self.host.pop();
        }
    }
}

/// Go `url.ParseQuery(raw).Get(key)`: the first value of `key`, or "" (malformed pairs are skipped; more than
/// 10 000 parameters yields an empty result).
pub(crate) fn query_get(raw_query: &[u8], key: &[u8]) -> Vec<u8> {
    if raw_query.iter().filter(|&&b| b == b'&').count() + 1 > 10_000 {
        return Vec::new();
    }
    for pair in raw_query.split(|&b| b == b'&') {
        if pair.is_empty() || pair.contains(&b';') {
            continue;
        }
        let (k, v) = match find(pair, b'=') {
            Some(i) => (&pair[..i], &pair[i + 1..]),
            None => (pair, &pair[pair.len()..]),
        };
        let Ok(k) = unescape(k, Mode::QueryComponent) else { continue };
        let Ok(v) = unescape(v, Mode::QueryComponent) else { continue };
        if k == key {
            return v;
        }
    }
    Vec::new()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn s(raw: &str) -> String {
        parse(raw.as_bytes())
            .map(|u| String::from_utf8_lossy(&u.to_bytes()).into_owned())
            .unwrap_or_else(|_| "ERR".into())
    }

    #[test]
    fn string_round_trips_like_go() {
        assert_eq!(s("http://Example.COM"), "http://Example.COM");
        assert_eq!(s("http://example.com:443/a/../b?x=1#f"), "http://example.com:443/a/../b?x=1#f");
        assert_eq!(s("https://example.com:/p"), "https://example.com:/p");
        assert_eq!(s("http://example.com/a b"), "http://example.com/a%20b");
        assert_eq!(s("http://example.com/%7E"), "http://example.com/%7E");
        assert_eq!(s("http://example.com/~"), "http://example.com/~");
        assert_eq!(s("http://example.com/a%2fb"), "http://example.com/a%2fb");
        assert_eq!(s("http://example.com/é"), "http://example.com/%C3%A9");
        assert_eq!(s("http://b%C3%BCcher.de/"), "http://b%C3%BCcher.de/");
        assert_eq!(s("http://[::1]:80/x?"), "http://[::1]:80/x?");
        assert_eq!(s("http://user:p%40ss@h/"), "http://user:p%40ss@h/");
        assert_eq!(s("http://@h/"), "http://@h/");
        assert_eq!(s("http:opaque"), "http:opaque");
        assert_eq!(s("http:///p"), "http:///p");
        assert_eq!(s("javascript:alert(1)"), "javascript:alert(1)");
        assert_eq!(s("HTTP://h/#a%20b"), "http://h/#a%20b");
        for bad in ["http://a b/", "http://h:x/", "http://a:1:2/", "http://[1.2.3.4]/", "http://h/%zz", ":x", "a:b/c"] {
            assert_eq!(s(bad), if bad == "a:b/c" { "a:b/c" } else { "ERR" }, "{bad}");
        }
        assert_eq!(s("http://h/\x7f"), "ERR");
        assert_eq!(s("//h/p"), "//h/p");
    }

    #[test]
    fn host_and_port() {
        let u = parse(b"http://[fe80::1%25en0]:8080/").unwrap_or_default();
        assert_eq!(u.hostname(), b"fe80::1%en0");
        assert_eq!(u.port(), b"8080");
        let u = parse(b"https://example.com:/p").unwrap_or_default();
        assert_eq!((u.hostname(), u.port()), (&b"example.com"[..], &b""[..]));
        assert!(parse(b"http://@host/").is_ok_and(|u| u.has_user()));
    }

    #[test]
    fn resolve_like_go() {
        let base = parse(b"http://h:1/a/b/c?q=1#frag").unwrap_or_default();
        let r = |x: &str| String::from_utf8_lossy(&base.join(x.as_bytes()).unwrap_or_default().to_bytes()).into_owned();
        assert_eq!(r("/canon?a=1&b=2#x"), "http://h:1/canon?a=1&b=2#x");
        assert_eq!(r("d"), "http://h:1/a/b/d");
        assert_eq!(r("../d"), "http://h:1/a/d");
        assert_eq!(r("../../../../d"), "http://h:1/d");
        assert_eq!(r("./"), "http://h:1/a/b/");
        assert_eq!(r(".."), "http://h:1/a/");
        assert_eq!(r(""), "http://h:1/a/b/c?q=1#frag");
        assert_eq!(r("#g"), "http://h:1/a/b/c?q=1#g");
        assert_eq!(r("?y"), "http://h:1/a/b/c?y");
        assert_eq!(r("//other/x/../y"), "http://other/y");
        assert_eq!(r("https://x/a/./b/../c"), "https://x/a/c");
        assert_eq!(r("http:foo"), "http:foo");
        assert_eq!(r("a.png#x"), "http://h:1/a/b/a.png#x");
    }

    #[test]
    fn request_uri_and_empty_port() {
        let mut u = parse(b"http://h:/a%20b?x=1 2").unwrap_or_default();
        u.remove_empty_port();
        assert_eq!(u.host, b"h");
        assert_eq!(u.request_uri(), b"/a%20b?x=1 2");
        let mut v = parse(b"http://[::1]:").unwrap_or_default();
        v.remove_empty_port();
        assert_eq!(v.host, b"[::1]");
        assert_eq!(v.request_uri(), b"/");
    }

    #[test]
    fn query_semantics() {
        assert_eq!(query_get(b"url=http%3A%2F%2Fa+b", b"url"), b"http://a b");
        assert_eq!(query_get(b"x=1&url=a&url=b", b"url"), b"a");
        assert_eq!(query_get(b"url=a;b&url=c", b"url"), b"c");
        assert_eq!(query_get(b"url=%zz&url=d", b"url"), b"d");
        assert_eq!(query_get(b"url", b"url"), b"");
        assert_eq!(query_get(b"url=%FF", b"url"), b"\xff");
        let many = "a&".repeat(10_000) + "url=x";
        assert_eq!(query_get(many.as_bytes(), b"url"), b"");
    }

    #[test]
    fn hostile_urls_never_panic() {
        let seeds: [&[u8]; 5] = [
            b"https://user:pw@example.com:8443/a/./b/../c%20d?q=1&r=%zz#frag",
            b"http://[::1%25eth0]:80/x",
            b"//host/path",
            b"../../a?b#c",
            b"mailto:someone@example.com",
        ];
        let base = parse(b"https://example.com/dir/page.html?x=1").unwrap();
        let mut rng = aether_core::fuzz::Rng::new(0x41);
        rng.exercise(&seeds, 20_000, 60, |b| {
            if let Ok(mut u) = parse(b) {
                let _ = (u.to_bytes(), u.escaped_path(), u.request_uri(), u.hostname(), u.port(), u.has_user());
                let _ = base.resolve_reference(&u);
                u.remove_empty_port();
                u.clear_fragment();
            }
            let _ = base.join(b);
            let _ = query_get(b, b"q");
        });
    }
}
