//! `NormalizeUsername` (contract 05 §6.1).

const RESERVED: [&str; 12] = [
    "aether",
    "admin",
    "administrator",
    "support",
    "help",
    "security",
    "official",
    "staff",
    "system",
    "root",
    "moderator",
    "team",
];

/// Trims Unicode whitespace, strips one leading `@`, lower-cases per rune like Go's `unicode.ToLower` (Rust's
/// mapping except `İ` → `i`), then validates `^[a-z][a-z0-9]*(?:_[a-z0-9]+)*$`, 3–32 runes, not reserved.
pub fn normalize(raw: &str) -> Option<String> {
    let s = raw.trim();
    let s = s.strip_prefix('@').unwrap_or(s);
    let mut name = String::with_capacity(s.len());
    for c in s.chars() {
        if c == '\u{130}' {
            name.push('i');
        } else {
            name.extend(c.to_lowercase());
        }
    }
    let b = name.as_bytes();
    let count = name.chars().count();
    if !(3..=32).contains(&count) || !b[0].is_ascii_lowercase() || b.last() == Some(&b'_') {
        return None;
    }
    if !b.iter().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || *c == b'_') || name.contains("__") {
        return None;
    }
    if RESERVED.contains(&name.as_str()) {
        return None;
    }
    Some(name)
}

#[cfg(test)]
mod tests {
    use super::normalize;

    #[test]
    fn go_table() {
        for (raw, want) in [
            ("@Ada_Lovelace", "ada_lovelace"),
            (" grace7 ", "grace7"),
            ("abc", "abc"),
            ("\u{a0}ada\u{a0}", "ada"),
            ("ada\u{2028}", "ada"),
            (" @ada ", "ada"),
            ("\u{130}da", "ida"),
            ("\u{212a}elvin", "kelvin"),
        ] {
            assert_eq!(normalize(raw).as_deref(), Some(want), "{raw:?}");
        }
        assert_eq!(normalize(&"a".repeat(32)).as_deref(), Some("a".repeat(32).as_str()));
        for bad in [
            "ab",
            "7ada",
            "ada__l",
            "ada_",
            "ada-l",
            "ädä",
            "admin",
            "Admin",
            "@admin",
            "a234567890123456789012345678901234",
            "@ ada",
            "@@ada",
            "_ab",
            "a1_",
            "a\0b",
        ] {
            assert_eq!(normalize(bad), None, "{bad:?}");
        }
        assert_eq!(normalize(&"a".repeat(33)), None);
    }
}
