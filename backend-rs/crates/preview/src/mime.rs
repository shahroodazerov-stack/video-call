//! Go `mime.ParseMediaType` (go1.26), reduced to what the preview needs: the lower-cased media type, or `None`
//! whenever Go returns an error (a malformed parameter list or a duplicated parameter makes the whole
//! `Content-Type` unusable, so the page is "not HTML").

use crate::gostr::go_lower_char;

fn is_token_char(c: u8) -> bool {
    c.is_ascii_alphanumeric()
        || matches!(
            c,
            b'!' | b'#'
                | b'$'
                | b'%'
                | b'&'
                | b'\''
                | b'*'
                | b'+'
                | b'-'
                | b'.'
                | b'^'
                | b'_'
                | b'`'
                | b'{'
                | b'|'
                | b'}'
                | b'~'
        )
}

fn is_tspecial(c: u8) -> bool {
    matches!(c, b'(' | b')' | b'<' | b'>' | b'@' | b',' | b';' | b':' | b'\\' | b'"' | b'/' | b'[' | b']' | b'?' | b'=')
}

fn consume_token(v: &str) -> (&str, &str) {
    let end = v.bytes().position(|c| !is_token_char(c)).unwrap_or(v.len());
    v.split_at(end)
}

fn check_media_type(s: &str) -> bool {
    let (typ, rest) = consume_token(s);
    if typ.is_empty() {
        return false;
    }
    if rest.is_empty() {
        return true;
    }
    let Some(rest) = rest.strip_prefix('/') else { return false };
    let (subtype, rest) = consume_token(rest);
    !subtype.is_empty() && rest.is_empty()
}

/// Returns `(value, rest)`; `None` for the value when Go's `consumeValue` fails (it then returns `("", v)`).
fn consume_value(v: &str) -> (Option<String>, &str) {
    if v.is_empty() {
        return (Some(String::new()), v);
    }
    if !v.starts_with('"') {
        let (tok, rest) = consume_token(v);
        return (Some(tok.to_owned()), rest);
    }
    let b = v.as_bytes();
    let mut buffer = String::new();
    let mut has_escape = false;
    let mut i = 1;
    while i < b.len() {
        let r = b[i];
        if r == b'"' {
            if !has_escape {
                return (Some(v[1..i].to_owned()), &v[i + 1..]);
            }
            return (Some(buffer), &v[i + 1..]);
        }
        if r == b'\\' && i + 1 < b.len() && is_tspecial(b[i + 1]) {
            if !has_escape {
                buffer.push_str(&v[1..i]);
                has_escape = true;
            }
            buffer.push(char::from(b[i + 1]));
            i += 2;
            continue;
        }
        if r == b'\r' || r == b'\n' {
            return (None, v);
        }
        if has_escape {
            // Copy the whole UTF-8 sequence starting here (bytes are copied one by one in Go).
            let len = v[i..].chars().next().map_or(1, char::len_utf8);
            buffer.push_str(&v[i..i + len]);
            i += len;
            continue;
        }
        i += 1;
    }
    (None, v)
}

/// Go `consumeMediaParam`: `Some((key, value, rest))`, or `None` when no parameter could be read.
fn consume_media_param(v: &str) -> Option<(String, String, &str)> {
    let rest = v.trim_start().strip_prefix(';')?;
    let rest = rest.trim_start();
    let (param, rest) = consume_token(rest);
    if param.is_empty() {
        return None;
    }
    let param = param.to_ascii_lowercase();
    let rest = rest.trim_start().strip_prefix('=')?;
    let rest = rest.trim_start();
    let (value, rest2) = consume_value(rest);
    let value = value?;
    if value.is_empty() && rest2.len() == rest.len() {
        return None;
    }
    Some((param, value, rest2))
}

/// Go `mime.ParseMediaType(v)`'s media type, or `None` when it reports an error.
pub(crate) fn media_type(raw: &[u8]) -> Option<String> {
    // Header values are bytes; Go's `strings.ToLower` turns invalid UTF-8 into U+FFFD, which is never a token
    // character, so the lossy view is equivalent for every check below.
    let v = String::from_utf8_lossy(raw);
    let (base, params) = match v.find(';') {
        Some(i) => (&v[..i], &v[i..]),
        None => (&v[..], ""),
    };
    let mediatype: String = base.chars().map(go_lower_char).collect::<String>().trim().to_owned();
    if !check_media_type(&mediatype) {
        return None;
    }
    let mut seen: Vec<(String, String)> = Vec::new();
    let mut rest = params;
    while !rest.is_empty() {
        let trimmed = rest.trim_start();
        if trimmed.is_empty() {
            break;
        }
        match consume_media_param(trimmed) {
            Some((key, value, next)) => {
                if let Some((_, existing)) = seen.iter().find(|(k, _)| *k == key) {
                    if *existing != value {
                        return None;
                    }
                } else {
                    seen.push((key, value));
                }
                rest = next;
            }
            None => {
                if trimmed.trim() == ";" {
                    break;
                }
                return None;
            }
        }
    }
    Some(mediatype)
}

/// The page check: `text/html` or `application/xhtml+xml`.
pub(crate) fn is_html(content_type: &[u8]) -> bool {
    media_type(content_type).is_some_and(|m| m == "text/html" || m == "application/xhtml+xml")
}

/// The image check: any `image/*` type.
pub(crate) fn is_image(content_type: &[u8]) -> bool {
    media_type(content_type).is_some_and(|m| m.starts_with("image/"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn media_types_like_go() {
        assert_eq!(media_type(b"text/html; charset=utf-8").as_deref(), Some("text/html"));
        assert_eq!(media_type(b" TEXT/HTML ").as_deref(), Some("text/html"));
        assert_eq!(media_type(b"text").as_deref(), Some("text"));
        assert_eq!(media_type(b"text/html;charset=UTF-8;").as_deref(), Some("text/html"));
        assert_eq!(media_type(b"text/html; charset=\"utf\\\"8\"").as_deref(), Some("text/html"));
        assert_eq!(media_type(b"text/html; title*=UTF-8''%e2%82%ac").as_deref(), Some("text/html"));
        assert_eq!(media_type(b"text/html; charset=a; charset=a").as_deref(), Some("text/html"));
        assert_eq!(media_type(b"text/html; charset=a; charset=b"), None);
        assert_eq!(media_type(b"text/html; charset"), None);
        assert_eq!(media_type(b"text/html; charset=\"unterminated"), None);
        assert_eq!(media_type(b"text/html x"), None);
        assert_eq!(media_type(b""), None);
        assert_eq!(media_type(b"/html"), None);
        assert_eq!(media_type(b"text/"), None);
        assert_eq!(media_type("\u{130}mage/png".as_bytes()).as_deref(), Some("image/png"));
    }

    #[test]
    fn page_and_image_checks() {
        assert!(is_html(b"text/html; charset=utf-8"));
        assert!(is_html(b"application/xhtml+xml"));
        assert!(!is_html(b"application/zip"));
        assert!(!is_html(b"text/plain"));
        assert!(is_image(b"image/png"));
        assert!(is_image(b"IMAGE/WEBP"));
        assert!(!is_image(b"application/octet-stream"));
    }
}
