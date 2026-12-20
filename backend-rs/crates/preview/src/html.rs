//! An allocation-light port of the `golang.org/x/net/html` v0.65.0 tokenizer (not the tree builder) and of the
//! preview's `parseMeta` that drives it.
//!
//! Only what `parseMeta` observes is materialised: tag names are compared in place, attribute values are decoded
//! only for `property`/`name`/`content` attributes of `<meta>` tags, and text is decoded only for the first
//! `<title>` text. Token boundaries, raw-text elements (`script`, `style`, `title`, `textarea`, `noscript`, …),
//! comment and doctype handling, duplicate-attribute dropping and self-closing detection follow the Go code
//! statement by statement, so every page splits into the same tokens.

use crate::entities::ENTITIES;
use crate::gostr::{clean, lower_trimmed, replace_nul};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum TokenType {
    Error,
    Text,
    StartTag,
    EndTag,
    SelfClosingTag,
    Comment,
    Doctype,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
struct Span {
    start: usize,
    end: usize,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum RawTag {
    Iframe,
    Noembed,
    Noframes,
    Noscript,
    Plaintext,
    Script,
    Style,
    Textarea,
    Title,
    Xmp,
}

impl RawTag {
    fn name(self) -> &'static [u8] {
        match self {
            RawTag::Iframe => b"iframe",
            RawTag::Noembed => b"noembed",
            RawTag::Noframes => b"noframes",
            RawTag::Noscript => b"noscript",
            RawTag::Plaintext => b"plaintext",
            RawTag::Script => b"script",
            RawTag::Style => b"style",
            RawTag::Textarea => b"textarea",
            RawTag::Title => b"title",
            RawTag::Xmp => b"xmp",
        }
    }

    fn from_name(name: &[u8]) -> Option<RawTag> {
        const ALL: [RawTag; 10] = [
            RawTag::Iframe,
            RawTag::Noembed,
            RawTag::Noframes,
            RawTag::Noscript,
            RawTag::Plaintext,
            RawTag::Script,
            RawTag::Style,
            RawTag::Textarea,
            RawTag::Title,
            RawTag::Xmp,
        ];
        ALL.into_iter().find(|t| name.eq_ignore_ascii_case(t.name()))
    }
}

/// Above this many attributes in one tag, duplicate detection switches from a linear scan to a hash set.
const LINEAR_ATTR_LIMIT: usize = 16;

struct Tokenizer<'a> {
    buf: &'a [u8],
    tt: TokenType,
    err: bool,
    raw: Span,
    data: Span,
    pending_attr: [Span; 2],
    attr: Vec<[Span; 2]>,
    attr_names: std::collections::HashSet<Vec<u8>>,
    raw_tag: Option<RawTag>,
    text_is_raw: bool,
    convert_nul: bool,
}

fn is_ws(c: u8) -> bool {
    matches!(c, b' ' | b'\n' | b'\r' | b'\t' | 0x0C)
}

impl<'a> Tokenizer<'a> {
    fn new(buf: &'a [u8]) -> Tokenizer<'a> {
        Tokenizer {
            buf,
            tt: TokenType::Error,
            err: false,
            raw: Span::default(),
            data: Span::default(),
            pending_attr: [Span::default(); 2],
            attr: Vec::new(),
            attr_names: std::collections::HashSet::new(),
            raw_tag: None,
            text_is_raw: false,
            convert_nul: false,
        }
    }

    fn read_byte(&mut self) -> u8 {
        if self.raw.end >= self.buf.len() {
            self.err = true;
            return 0;
        }
        let x = self.buf[self.raw.end];
        self.raw.end += 1;
        x
    }

    fn skip_white_space(&mut self) {
        if self.err {
            return;
        }
        loop {
            let c = self.read_byte();
            if self.err {
                return;
            }
            if !is_ws(c) {
                self.raw.end -= 1;
                return;
            }
        }
    }

    fn read_raw_or_rcdata(&mut self) {
        if self.raw_tag == Some(RawTag::Script) {
            self.read_script();
            self.text_is_raw = true;
            self.raw_tag = None;
            return;
        }
        loop {
            let c = self.read_byte();
            if self.err {
                break;
            }
            if c != b'<' {
                continue;
            }
            let c = self.read_byte();
            if self.err {
                break;
            }
            if c != b'/' {
                self.raw.end -= 1;
                continue;
            }
            if self.read_raw_end_tag() || self.err {
                break;
            }
        }
        self.data.end = self.raw.end;
        self.text_is_raw = !matches!(self.raw_tag, Some(RawTag::Textarea | RawTag::Title));
        self.raw_tag = None;
    }

    fn read_raw_end_tag(&mut self) -> bool {
        let name = self.raw_tag.map_or(&b""[..], RawTag::name);
        for &want in name {
            let c = self.read_byte();
            if self.err {
                return false;
            }
            if c != want && c != want - (b'a' - b'A') {
                self.raw.end -= 1;
                return false;
            }
        }
        let c = self.read_byte();
        if self.err {
            return false;
        }
        if is_ws(c) || c == b'/' || c == b'>' {
            self.raw.end -= 3 + name.len();
            return true;
        }
        self.raw.end -= 1;
        false
    }

    fn read_script(&mut self) {
        #[derive(Clone, Copy)]
        enum S {
            Data,
            LessThan,
            EndTagOpen,
            EscapeStart,
            EscapeStartDash,
            Escaped,
            EscapedDash,
            EscapedDashDash,
            EscapedLessThan,
            EscapedEndTagOpen,
            DoubleEscapeStart,
            DoubleEscaped,
            DoubleEscapedDash,
            DoubleEscapedDashDash,
            DoubleEscapedLessThan,
            DoubleEscapeEnd,
        }
        let mut state = S::Data;
        loop {
            state = match state {
                S::Data => {
                    let c = self.read_byte();
                    if self.err {
                        break;
                    }
                    if c == b'<' { S::LessThan } else { S::Data }
                }
                S::LessThan => {
                    let c = self.read_byte();
                    if self.err {
                        break;
                    }
                    match c {
                        b'/' => S::EndTagOpen,
                        b'!' => S::EscapeStart,
                        _ => {
                            self.raw.end -= 1;
                            S::Data
                        }
                    }
                }
                S::EndTagOpen => {
                    if self.read_raw_end_tag() || self.err {
                        break;
                    }
                    S::Data
                }
                S::EscapeStart => {
                    let c = self.read_byte();
                    if self.err {
                        break;
                    }
                    if c == b'-' {
                        S::EscapeStartDash
                    } else {
                        self.raw.end -= 1;
                        S::Data
                    }
                }
                S::EscapeStartDash => {
                    let c = self.read_byte();
                    if self.err {
                        break;
                    }
                    if c == b'-' {
                        S::EscapedDashDash
                    } else {
                        self.raw.end -= 1;
                        S::Data
                    }
                }
                S::Escaped => {
                    let c = self.read_byte();
                    if self.err {
                        break;
                    }
                    match c {
                        b'-' => S::EscapedDash,
                        b'<' => S::EscapedLessThan,
                        _ => S::Escaped,
                    }
                }
                S::EscapedDash => {
                    let c = self.read_byte();
                    if self.err {
                        break;
                    }
                    match c {
                        b'-' => S::EscapedDashDash,
                        b'<' => S::EscapedLessThan,
                        _ => S::Escaped,
                    }
                }
                S::EscapedDashDash => {
                    let c = self.read_byte();
                    if self.err {
                        break;
                    }
                    match c {
                        b'-' => S::EscapedDashDash,
                        b'<' => S::EscapedLessThan,
                        b'>' => S::Data,
                        _ => S::Escaped,
                    }
                }
                S::EscapedLessThan => {
                    let c = self.read_byte();
                    if self.err {
                        break;
                    }
                    if c == b'/' {
                        S::EscapedEndTagOpen
                    } else if c.is_ascii_alphabetic() {
                        S::DoubleEscapeStart
                    } else {
                        self.raw.end -= 1;
                        S::Data
                    }
                }
                S::EscapedEndTagOpen => {
                    if self.read_raw_end_tag() || self.err {
                        break;
                    }
                    S::Escaped
                }
                S::DoubleEscapeStart => {
                    self.raw.end -= 1;
                    let mut next = None;
                    for (&lower, &upper) in b"script".iter().zip(b"SCRIPT") {
                        let c = self.read_byte();
                        if self.err {
                            break;
                        }
                        if c != lower && c != upper {
                            self.raw.end -= 1;
                            next = Some(S::Escaped);
                            break;
                        }
                    }
                    if self.err {
                        break;
                    }
                    match next {
                        Some(s) => s,
                        None => {
                            let c = self.read_byte();
                            if self.err {
                                break;
                            }
                            if is_ws(c) || c == b'/' || c == b'>' {
                                S::DoubleEscaped
                            } else {
                                self.raw.end -= 1;
                                S::Escaped
                            }
                        }
                    }
                }
                S::DoubleEscaped => {
                    let c = self.read_byte();
                    if self.err {
                        break;
                    }
                    match c {
                        b'-' => S::DoubleEscapedDash,
                        b'<' => S::DoubleEscapedLessThan,
                        _ => S::DoubleEscaped,
                    }
                }
                S::DoubleEscapedDash => {
                    let c = self.read_byte();
                    if self.err {
                        break;
                    }
                    match c {
                        b'-' => S::DoubleEscapedDashDash,
                        b'<' => S::DoubleEscapedLessThan,
                        _ => S::DoubleEscaped,
                    }
                }
                S::DoubleEscapedDashDash => {
                    let c = self.read_byte();
                    if self.err {
                        break;
                    }
                    match c {
                        b'-' => S::DoubleEscapedDashDash,
                        b'<' => S::DoubleEscapedLessThan,
                        b'>' => S::Data,
                        _ => S::DoubleEscaped,
                    }
                }
                S::DoubleEscapedLessThan => {
                    let c = self.read_byte();
                    if self.err {
                        break;
                    }
                    if c == b'/' {
                        S::DoubleEscapeEnd
                    } else {
                        self.raw.end -= 1;
                        S::DoubleEscaped
                    }
                }
                S::DoubleEscapeEnd => {
                    if self.read_raw_end_tag() {
                        self.raw.end += b"</script>".len();
                        S::Escaped
                    } else if self.err {
                        break;
                    } else {
                        S::DoubleEscaped
                    }
                }
            };
        }
        self.data.end = self.raw.end;
    }

    fn read_comment(&mut self) {
        self.data.start = self.raw.end;
        let mut dash_count = 0;
        let mut beginning = true;
        loop {
            let c = self.read_byte();
            if self.err {
                self.data.end = self.abrupt_comment_data_end();
                break;
            }
            match c {
                b'-' => {
                    dash_count += 1;
                    continue;
                }
                b'>' if dash_count >= 2 || beginning => {
                    self.data.end = self.raw.end - b"-->".len();
                    break;
                }
                b'!' if dash_count >= 2 => {
                    let c = self.read_byte();
                    if self.err {
                        self.data.end = self.abrupt_comment_data_end();
                        break;
                    } else if c == b'>' {
                        self.data.end = self.raw.end - b"--!>".len();
                        break;
                    } else if c == b'-' {
                        dash_count = 1;
                        beginning = false;
                        continue;
                    }
                }
                _ => {}
            }
            dash_count = 0;
            beginning = false;
        }
        if self.data.end < self.data.start {
            self.data.end = self.data.start;
        }
    }

    fn abrupt_comment_data_end(&self) -> usize {
        let raw = &self.buf[self.raw.start..self.raw.end];
        if raw.len() >= 4 {
            let raw = &raw[4..];
            if raw.ends_with(b"--!") {
                return self.raw.end - 3;
            } else if raw.ends_with(b"--") {
                return self.raw.end - 2;
            } else if raw.ends_with(b"-") {
                return self.raw.end - 1;
            }
        }
        self.raw.end
    }

    fn read_until_close_angle(&mut self) {
        self.data.start = self.raw.end;
        loop {
            let c = self.read_byte();
            if self.err {
                self.data.end = self.raw.end;
                return;
            }
            if c == b'>' {
                self.data.end = self.raw.end - 1;
                return;
            }
        }
    }

    fn read_markup_declaration(&mut self) -> TokenType {
        self.data.start = self.raw.end;
        let mut c = [0u8; 2];
        for i in 0..2 {
            c[i] = self.read_byte();
            if self.err {
                self.data.end = self.raw.end;
                if i == 1 && c[0] == b'>' {
                    self.data.end -= 1;
                }
                return TokenType::Comment;
            }
        }
        if c == *b"--" {
            self.read_comment();
            return TokenType::Comment;
        }
        self.raw.end -= 2;
        if self.read_doctype() {
            return TokenType::Doctype;
        }
        // CDATA sections are only recognised in foreign content (AllowCDATA), which parseMeta never enables.
        self.read_until_close_angle();
        TokenType::Comment
    }

    fn read_doctype(&mut self) -> bool {
        for &want in b"DOCTYPE" {
            let c = self.read_byte();
            if self.err {
                // Go: on io.EOF the tokenizer rewinds and clears the error.
                self.raw.end = self.data.start;
                self.err = false;
                return false;
            }
            if c != want && c != want + (b'a' - b'A') {
                self.raw.end = self.data.start;
                return false;
            }
        }
        self.skip_white_space();
        if self.err {
            self.data.start = self.raw.end;
            self.data.end = self.raw.end;
            return true;
        }
        self.read_until_close_angle();
        true
    }

    fn start_tag_in(&self, names: &[&[u8]]) -> bool {
        let tag = &self.buf[self.data.start..self.data.end];
        names.iter().any(|n| tag.eq_ignore_ascii_case(n))
    }

    fn read_start_tag(&mut self) -> TokenType {
        self.read_tag(true);
        if self.err {
            return TokenType::Error;
        }
        let first = self.buf[self.data.start].to_ascii_lowercase();
        let raw = match first {
            b'i' => self.start_tag_in(&[b"iframe"]),
            b'n' => self.start_tag_in(&[b"noembed", b"noframes", b"noscript"]),
            b'p' => self.start_tag_in(&[b"plaintext"]),
            b's' => self.start_tag_in(&[b"script", b"style"]),
            b't' => self.start_tag_in(&[b"textarea", b"title"]),
            b'x' => self.start_tag_in(&[b"xmp"]),
            _ => false,
        };
        if raw {
            self.raw_tag = RawTag::from_name(&self.buf[self.data.start..self.data.end]);
        }
        let n = self.attr.len();
        if self.buf[self.raw.end - 2] == b'/' && (n == 0 || self.raw.end - 2 != self.attr[n - 1][1].end.wrapping_sub(1))
        {
            return TokenType::SelfClosingTag;
        }
        TokenType::StartTag
    }

    fn attr_seen(&mut self, key: Span) -> bool {
        let name = &self.buf[key.start..key.end];
        if self.attr.len() < LINEAR_ATTR_LIMIT && self.attr_names.is_empty() {
            return self.attr.iter().any(|a| self.buf[a[0].start..a[0].end].eq_ignore_ascii_case(name));
        }
        if self.attr_names.is_empty() {
            for a in &self.attr {
                self.attr_names.insert(self.buf[a[0].start..a[0].end].to_ascii_lowercase());
            }
        }
        !self.attr_names.insert(name.to_ascii_lowercase())
    }

    fn read_tag(&mut self, save_attr: bool) {
        self.attr.clear();
        self.attr_names.clear();
        self.read_tag_name();
        self.skip_white_space();
        if self.err {
            return;
        }
        loop {
            let c = self.read_byte();
            if self.err || c == b'>' {
                break;
            }
            self.raw.end -= 1;
            self.read_tag_attr_key();
            self.read_tag_attr_val();
            let key = self.pending_attr[0];
            if save_attr && key.start != key.end && !self.attr_seen(key) {
                self.attr.push(self.pending_attr);
            }
            self.skip_white_space();
            if self.err {
                break;
            }
        }
    }

    fn read_tag_name(&mut self) {
        self.data.start = self.raw.end - 1;
        loop {
            let c = self.read_byte();
            if self.err {
                self.data.end = self.raw.end;
                return;
            }
            if is_ws(c) {
                self.data.end = self.raw.end - 1;
                return;
            }
            if c == b'/' || c == b'>' {
                self.raw.end -= 1;
                self.data.end = self.raw.end;
                return;
            }
        }
    }

    fn read_tag_attr_key(&mut self) {
        self.pending_attr[0].start = self.raw.end;
        loop {
            let c = self.read_byte();
            if self.err {
                self.pending_attr[0].end = self.raw.end;
                return;
            }
            let stop = match c {
                b'=' => self.pending_attr[0].start + 1 != self.raw.end,
                b'/' | b'>' => true,
                c => is_ws(c),
            };
            if stop {
                self.raw.end -= 1;
                self.pending_attr[0].end = self.raw.end;
                return;
            }
        }
    }

    fn read_tag_attr_val(&mut self) {
        self.pending_attr[1].start = self.raw.end;
        self.pending_attr[1].end = self.raw.end;
        self.skip_white_space();
        if self.err {
            return;
        }
        let c = self.read_byte();
        if self.err {
            return;
        }
        if c == b'/' {
            return;
        }
        if c != b'=' {
            self.raw.end -= 1;
            return;
        }
        self.skip_white_space();
        if self.err {
            return;
        }
        let quote = self.read_byte();
        if self.err {
            return;
        }
        match quote {
            b'>' => {
                self.raw.end -= 1;
            }
            b'\'' | b'"' => {
                self.pending_attr[1].start = self.raw.end;
                loop {
                    let c = self.read_byte();
                    if self.err {
                        self.pending_attr[1].end = self.raw.end;
                        return;
                    }
                    if c == quote {
                        self.pending_attr[1].end = self.raw.end - 1;
                        return;
                    }
                }
            }
            _ => {
                self.pending_attr[1].start = self.raw.end - 1;
                loop {
                    let c = self.read_byte();
                    if self.err {
                        self.pending_attr[1].end = self.raw.end;
                        return;
                    }
                    if is_ws(c) {
                        self.pending_attr[1].end = self.raw.end - 1;
                        return;
                    }
                    if c == b'>' {
                        self.raw.end -= 1;
                        self.pending_attr[1].end = self.raw.end;
                        return;
                    }
                }
            }
        }
    }

    fn next(&mut self) -> TokenType {
        self.raw.start = self.raw.end;
        self.data.start = self.raw.end;
        self.data.end = self.raw.end;
        if self.err {
            self.tt = TokenType::Error;
            return self.tt;
        }
        if let Some(tag) = self.raw_tag {
            if tag == RawTag::Plaintext {
                while !self.err {
                    self.read_byte();
                }
                self.data.end = self.raw.end;
                self.text_is_raw = true;
            } else {
                self.read_raw_or_rcdata();
            }
            if self.data.end > self.data.start {
                self.tt = TokenType::Text;
                self.convert_nul = true;
                return self.tt;
            }
        }
        self.text_is_raw = false;
        self.convert_nul = false;
        loop {
            let c = self.read_byte();
            if self.err {
                break;
            }
            if c != b'<' {
                continue;
            }
            let c = self.read_byte();
            if self.err {
                break;
            }
            let token_type = if c.is_ascii_alphabetic() {
                TokenType::StartTag
            } else if c == b'/' {
                TokenType::EndTag
            } else if c == b'!' || c == b'?' {
                TokenType::Comment
            } else {
                self.raw.end -= 1;
                continue;
            };
            let x = self.raw.end - 2;
            if self.raw.start < x {
                self.raw.end = x;
                self.data.end = x;
                self.tt = TokenType::Text;
                return self.tt;
            }
            match token_type {
                TokenType::StartTag => {
                    self.tt = self.read_start_tag();
                    return self.tt;
                }
                TokenType::EndTag => {
                    let c = self.read_byte();
                    if self.err {
                        break;
                    }
                    if c == b'>' {
                        self.tt = TokenType::Comment;
                        return self.tt;
                    }
                    if c.is_ascii_alphabetic() {
                        self.read_tag(false);
                        self.tt = if self.err { TokenType::Error } else { TokenType::EndTag };
                        return self.tt;
                    }
                    self.raw.end -= 1;
                    self.read_until_close_angle();
                    self.tt = TokenType::Comment;
                    return self.tt;
                }
                _ => {
                    if c == b'!' {
                        self.tt = self.read_markup_declaration();
                        return self.tt;
                    }
                    self.raw.end -= 1;
                    self.read_until_close_angle();
                    self.tt = TokenType::Comment;
                    return self.tt;
                }
            }
        }
        if self.raw.start < self.raw.end {
            self.data.end = self.raw.end;
            self.tt = TokenType::Text;
            return self.tt;
        }
        self.tt = TokenType::Error;
        self.tt
    }

    /// The current tag's name, raw (compare with `eq_ignore_ascii_case`; a NUL inside can never match the ASCII
    /// names `parseMeta` looks for, just as Go's U+FFFD replacement never does).
    fn tag_name(&self) -> &'a [u8] {
        &self.buf[self.data.start..self.data.end]
    }

    /// Go `Text()` for a text token.
    fn text(&self) -> Vec<u8> {
        let mut s = convert_newlines(&self.buf[self.data.start..self.data.end]);
        if self.convert_nul && s.contains(&0) {
            s = replace_nul(&s);
        }
        if !self.text_is_raw {
            s = unescape(&s, false);
        }
        s
    }

    /// Go `TagAttr()`'s value for attribute `i`.
    fn attr_value(&self, i: usize) -> Vec<u8> {
        let span = self.attr[i][1];
        let raw = &self.buf[span.start..span.end];
        let v = if raw.contains(&0) { replace_nul(raw) } else { raw.to_vec() };
        unescape(&convert_newlines(&v), true)
    }

    fn attr_key(&self, i: usize) -> &'a [u8] {
        let span = self.attr[i][0];
        &self.buf[span.start..span.end]
    }
}

/// Go `convertNewlines`: `\r\n` and lone `\r` become `\n`.
fn convert_newlines(s: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(s.len());
    let mut i = 0;
    while i < s.len() {
        if s[i] == b'\r' {
            out.push(b'\n');
            if s.get(i + 1) == Some(&b'\n') {
                i += 1;
            }
        } else {
            out.push(s[i]);
        }
        i += 1;
    }
    out
}

/// Windows-1252 replacements for numeric references 0x80..=0x9F.
const REPLACEMENT_TABLE: [char; 32] = [
    '\u{20AC}', '\u{0081}', '\u{201A}', '\u{0192}', '\u{201E}', '\u{2026}', '\u{2020}', '\u{2021}', '\u{02C6}',
    '\u{2030}', '\u{0160}', '\u{2039}', '\u{0152}', '\u{008D}', '\u{017D}', '\u{008F}', '\u{0090}', '\u{2018}',
    '\u{2019}', '\u{201C}', '\u{201D}', '\u{2022}', '\u{2013}', '\u{2014}', '\u{02DC}', '\u{2122}', '\u{0161}',
    '\u{203A}', '\u{0153}', '\u{009D}', '\u{017E}', '\u{0178}',
];

/// All entities without a trailing semicolon are at most this long.
const LONGEST_ENTITY_WITHOUT_SEMICOLON: usize = 6;

fn lookup_entity(name: &[u8]) -> Option<(u32, u32)> {
    ENTITIES.binary_search_by(|(n, _, _)| n.as_bytes().cmp(name)).ok().map(|i| (ENTITIES[i].1, ENTITIES[i].2))
}

/// Go `unescapeEntity`: decodes the reference at the start of `s` (which begins with `&`), returning the runes
/// and the number of bytes consumed. `('&', 0, 1)` means "not a reference".
fn unescape_entity(s: &[u8], attribute: bool) -> (char, char, usize) {
    const NOT: (char, char, usize) = ('&', '\0', 1);
    let mut i = 1;
    if s.len() <= 1 {
        return NOT;
    }
    if s[i] == b'#' {
        if s.len() <= 2 {
            return NOT;
        }
        i += 1;
        let mut hex = false;
        if s[i] == b'x' || s[i] == b'X' {
            hex = true;
            i += 1;
        }
        let i0 = i;
        let mut x: u32 = 0;
        while i < s.len() {
            let c = s[i];
            let d = if hex {
                match c {
                    b'0'..=b'9' => u32::from(c - b'0'),
                    b'a'..=b'f' => u32::from(c - b'a') + 10,
                    b'A'..=b'F' => u32::from(c - b'A') + 10,
                    _ => break,
                }
            } else {
                match c {
                    b'0'..=b'9' => u32::from(c - b'0'),
                    _ => break,
                }
            };
            if x <= 0x10FFFF {
                x = x * if hex { 16 } else { 10 } + d;
            }
            i += 1;
        }
        if i == i0 {
            return NOT;
        }
        if s.get(i) == Some(&b';') {
            i += 1;
        }
        let c = if (0x80..=0x9F).contains(&x) {
            REPLACEMENT_TABLE[(x - 0x80) as usize]
        } else if x == 0 || (0xD800..=0xDFFF).contains(&x) || x > 0x10FFFF {
            '\u{FFFD}'
        } else {
            char::from_u32(x).unwrap_or('\u{FFFD}')
        };
        return (c, '\0', i);
    }
    while i < s.len() {
        let c = s[i];
        i += 1;
        if c.is_ascii_alphanumeric() {
            continue;
        }
        if c != b';' {
            i -= 1;
        }
        break;
    }
    let name = &s[1..i];
    if name.is_empty() {
        return NOT;
    }
    if attribute && name[name.len() - 1] != b';' && s.get(i) == Some(&b'=') {
        return NOT;
    }
    if let Some((a, b)) = lookup_entity(name) {
        let a = char::from_u32(a).unwrap_or('\u{FFFD}');
        let b = char::from_u32(b).unwrap_or('\0');
        return (a, b, i);
    }
    if !attribute {
        let max_len = (name.len() - 1).min(LONGEST_ENTITY_WITHOUT_SEMICOLON);
        for j in (2..=max_len).rev() {
            if let Some((a, 0)) = lookup_entity(&name[..j]) {
                return (char::from_u32(a).unwrap_or('\u{FFFD}'), '\0', j + 1);
            }
        }
    }
    NOT
}

/// Go `unescape(b, attribute)`: decodes character references.
fn unescape(b: &[u8], attribute: bool) -> Vec<u8> {
    let Some(first) = b.iter().position(|&c| c == b'&') else {
        return b.to_vec();
    };
    let mut out = Vec::with_capacity(b.len());
    out.extend_from_slice(&b[..first]);
    let mut src = first;
    let mut tmp = [0u8; 4];
    while src < b.len() {
        if b[src] != b'&' {
            out.push(b[src]);
            src += 1;
            continue;
        }
        let (r1, r2, len) = unescape_entity(&b[src..], attribute);
        if len == 1 && r1 == '&' {
            out.push(b'&');
            src += 1;
            continue;
        }
        out.extend_from_slice(r1.encode_utf8(&mut tmp).as_bytes());
        if r2 != '\0' {
            out.extend_from_slice(r2.encode_utf8(&mut tmp).as_bytes());
        }
        src += len;
    }
    out
}

/// Metadata read from a page head, before URL resolution.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub(crate) struct RawMeta {
    pub og_title: String,
    pub og_description: String,
    pub og_site_name: String,
    pub og_image: String,
    pub og_url: String,
    pub tw_title: String,
    pub tw_description: String,
    pub tw_image: String,
    pub description: String,
    pub html_title: String,
}

fn first_non_empty<'s>(v: &[&'s str]) -> &'s str {
    v.iter().copied().find(|s| !s.is_empty()).unwrap_or("")
}

impl RawMeta {
    /// `firstNonEmpty(og:title, twitter:title, <title>)`.
    pub(crate) fn title(&self) -> &str {
        first_non_empty(&[&self.og_title, &self.tw_title, &self.html_title])
    }

    /// `firstNonEmpty(og:description, twitter:description, description)`.
    pub(crate) fn description(&self) -> &str {
        first_non_empty(&[&self.og_description, &self.tw_description, &self.description])
    }

    /// `firstNonEmpty(og:image*, twitter:image)`.
    pub(crate) fn image(&self) -> &str {
        first_non_empty(&[&self.og_image, &self.tw_image])
    }
}

/// The preview's `parseMeta` loop: reads `<title>` and `<meta>` until `<body>`, `</head>` or the end.
pub(crate) fn parse_meta(page: &[u8]) -> RawMeta {
    let mut m = RawMeta::default();
    let mut z = Tokenizer::new(page);
    let mut in_title = false;
    loop {
        let tt = z.next();
        match tt {
            TokenType::Error => return m,
            TokenType::StartTag | TokenType::SelfClosingTag => {
                let name = z.tag_name();
                if name.eq_ignore_ascii_case(b"title") {
                    in_title = tt == TokenType::StartTag;
                } else if name.eq_ignore_ascii_case(b"body") {
                    return m;
                } else if name.eq_ignore_ascii_case(b"meta") && !z.attr.is_empty() {
                    read_meta(&z, &mut m);
                }
            }
            TokenType::Text => {
                if in_title && m.html_title.is_empty() {
                    m.html_title = clean(&z.text());
                }
            }
            TokenType::EndTag => {
                let name = z.tag_name();
                if name.eq_ignore_ascii_case(b"title") {
                    in_title = false;
                } else if name.eq_ignore_ascii_case(b"head") {
                    return m;
                }
            }
            TokenType::Comment | TokenType::Doctype => {}
        }
    }
}

fn read_meta(z: &Tokenizer<'_>, m: &mut RawMeta) {
    let mut key = String::new();
    let mut content = String::new();
    for i in 0..z.attr.len() {
        let k = z.attr_key(i);
        if k.eq_ignore_ascii_case(b"property") || k.eq_ignore_ascii_case(b"name") {
            key = lower_trimmed(&z.attr_value(i));
        } else if k.eq_ignore_ascii_case(b"content") {
            content = clean(&z.attr_value(i));
        }
    }
    match key.as_str() {
        "og:title" => m.og_title = content,
        "og:description" => m.og_description = content,
        "og:site_name" => m.og_site_name = content,
        "og:image" | "og:image:url" | "og:image:secure_url" => {
            if m.og_image.is_empty() {
                m.og_image = content;
            }
        }
        "og:url" => m.og_url = content,
        "twitter:title" => m.tw_title = content,
        "twitter:description" => m.tw_description = content,
        "twitter:image" => m.tw_image = content,
        "description" => m.description = content,
        _ => {}
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tokens(page: &str) -> Vec<(TokenType, String)> {
        let mut z = Tokenizer::new(page.as_bytes());
        let mut out = Vec::new();
        loop {
            let tt = z.next();
            if tt == TokenType::Error {
                return out;
            }
            let data = match tt {
                TokenType::Text => String::from_utf8_lossy(&z.text()).into_owned(),
                _ => String::from_utf8_lossy(z.tag_name()).into_owned(),
            };
            out.push((tt, data));
        }
    }

    #[test]
    fn unescapes_like_go() {
        let u = |s: &str, attr: bool| String::from_utf8_lossy(&unescape(s.as_bytes(), attr)).into_owned();
        assert_eq!(u("a &amp; b &lt;&gt; &quot;", false), "a & b <> \"");
        assert_eq!(u("&#65;&#x42;&#X43;&#0;&#x80;&#xD800;&#1114112;", false), "ABC\u{FFFD}€\u{FFFD}\u{FFFD}");
        assert_eq!(u("&copy2023 &notit; &ampx;", false), "©2023 ¬it; &x;");
        assert_eq!(u("?a=1&copy=2&amp;b", true), "?a=1&copy=2&b");
        assert_eq!(u("&copyx", true), "&copyx");
        assert_eq!(u("&nvlt; &NotEqualTilde;", false), "<\u{20D2} \u{2242}\u{338}");
        assert_eq!(u("& &; &#; &#x;", false), "& &; &#; &#x;");
    }

    #[test]
    fn tokenizer_boundaries() {
        let t = tokens("<p>a<b>c</b>&amp;<!-- x --><!DOCTYPE html><title>T &amp; x</title><script>a</b>b</script>");
        let kinds: Vec<TokenType> = t.iter().map(|(k, _)| *k).collect();
        assert_eq!(
            kinds,
            vec![
                TokenType::StartTag,
                TokenType::Text,
                TokenType::StartTag,
                TokenType::Text,
                TokenType::EndTag,
                TokenType::Text,
                TokenType::Comment,
                TokenType::Doctype,
                TokenType::StartTag,
                TokenType::Text,
                TokenType::EndTag,
                TokenType::StartTag,
                TokenType::Text,
                TokenType::EndTag,
            ]
        );
        assert_eq!(t[9].1, "T & x");
        assert_eq!(t[12].1, "a</b>b");
    }

    #[test]
    fn self_closing_and_duplicate_attributes() {
        let mut z = Tokenizer::new(b"<a href=foo/><b x=1 X=2/><title/>");
        assert_eq!(z.next(), TokenType::StartTag);
        assert_eq!(z.next(), TokenType::SelfClosingTag);
        assert_eq!(z.attr.len(), 1);
        assert_eq!(z.attr_value(0), b"1");
        assert_eq!(z.next(), TokenType::SelfClosingTag);
        assert_eq!(z.tag_name(), b"title");
        let many: String = (0..40).map(|i| format!(" a{i}=1")).collect::<String>() + " a3=2 A39=3";
        let page = format!("<meta{many}>");
        let mut z = Tokenizer::new(page.as_bytes());
        assert_eq!(z.next(), TokenType::StartTag);
        assert_eq!(z.attr.len(), 40);
    }

    #[test]
    fn meta_rules() {
        let page = r#"<html><head><title>  Fallback   title </title>
            <meta property="og:title" content="first"><meta property="og:title" content="">
            <meta name="twitter:title" content='tw "t"'>
            <noscript><meta property="og:description" content="hidden"></noscript>
            <META NAME="Twitter:Description" CONTENT="visible &amp; decoded">
            <meta property="og:image" content=""><meta property="og:image:secure_url" content="/a.png#x">
            <meta property="og:image" content="/b.png">
            <meta property="og:url" content="/canon?a=1&amp;b=2#frag">
            <meta property="og:site_name" name="description" content="both">
            </head><body><meta property="og:title" content="after body">"#;
        let m = parse_meta(page.as_bytes());
        assert_eq!(m.html_title, "Fallback title");
        assert_eq!(m.title(), "tw \"t\"");
        assert_eq!(m.description(), "visible & decoded");
        assert_eq!(m.image(), "/a.png#x");
        assert_eq!(m.og_url, "/canon?a=1&b=2#frag");
        assert_eq!(m.description, "both");
        assert_eq!(m.og_site_name, "");
    }

    #[test]
    fn scanning_without_head_or_body_reaches_the_end() {
        let m = parse_meta(b"<p>text</p><meta property=og:title content=late>");
        assert_eq!(m.og_title, "late");
        let m = parse_meta(b"<title>a</title><title>b</title>");
        assert_eq!(m.html_title, "a");
        let m = parse_meta(b"<title>   </title><title>b</title>");
        assert_eq!(m.html_title, "b");
        let m = parse_meta(b"<title/>x</title><meta name=description content=d>");
        assert_eq!((m.html_title.as_str(), m.description.as_str()), ("", "d"));
        let m = parse_meta(b"<title>a\r\nb\0c");
        assert_eq!(m.html_title, "a b\u{FFFD}c");
    }

    #[test]
    fn hostile_pages_never_panic() {
        let page = br#"<!DOCTYPE html><html><head><title>A &amp; B &#x1F600; &notin; &NotEqualTilde;</title>
<meta property="og:title" content='x "y"'><meta name=description content=d&lt;>
<meta property="og:image" content="/i.png?a=1&amp;b=2"><script>if (a<b) {}</script><!-- c --></head>
<body><svg><title>no</title></svg><textarea><meta property="og:title" content="no"></textarea></body></html>"#;
        let mut rng = aether_core::fuzz::Rng::new(0x47);
        rng.exercise(&[page], 6000, 300, |b| {
            let m = parse_meta(b);
            let _ = (m.title(), m.description(), m.image());
        });
        let alphabet = b"<>/!-=\"' &#;xatmeiltlgoph0123456789\n";
        for _ in 0..3000 {
            let n = rng.below(120);
            let _ = parse_meta(&rng.text(n, alphabet));
        }
    }
}
