//! HTTP dates (Go `http.TimeFormat` output; `http.ParseTime` input: IMF-fixdate, RFC 850 and ANSI C asctime).

const DAYS: [&str; 7] = ["Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed"];
const LONG_DAYS: [&str; 7] = ["Thursday", "Friday", "Saturday", "Sunday", "Monday", "Tuesday", "Wednesday"];
const MONTHS: [&str; 12] = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];

/// (year, month 1..=12, day) of a day count since 1970-01-01 (Howard Hinnant's civil_from_days).
fn civil(days: i64) -> (i64, u32, u32) {
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    (yoe + era * 400 + i64::from(m <= 2), m, d)
}

fn days_from_civil(y: i64, m: u32, d: u32) -> i64 {
    let y = if m <= 2 { y - 1 } else { y };
    let era = y.div_euclid(400);
    let yoe = y.rem_euclid(400);
    let m = i64::from(m);
    let doy = (153 * (if m > 2 { m - 3 } else { m + 9 }) + 2) / 5 + i64::from(d) - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

/// `Mon, 02 Jan 2006 15:04:05 GMT` for Unix seconds.
pub fn format(secs: i64) -> String {
    let days = secs.div_euclid(86_400);
    let rem = secs.rem_euclid(86_400);
    let (y, m, d) = civil(days);
    format!(
        "{}, {d:02} {} {y:04} {:02}:{:02}:{:02} GMT",
        DAYS[days.rem_euclid(7) as usize],
        MONTHS[(m - 1) as usize],
        rem / 3600,
        rem / 60 % 60,
        rem % 60
    )
}

fn num(s: &str, digits: usize) -> Option<u32> {
    (s.len() == digits && s.bytes().all(|b| b.is_ascii_digit())).then(|| s.parse().ok()).flatten()
}

fn hms(s: &str) -> Option<i64> {
    let mut it = s.split(':');
    let (h, m, sec) = (num(it.next()?, 2)?, num(it.next()?, 2)?, num(it.next()?, 2)?);
    if it.next().is_some() || h > 23 || m > 59 || sec > 59 {
        return None;
    }
    Some(i64::from(h * 3600 + m * 60 + sec))
}

fn month(s: &str) -> Option<u32> {
    MONTHS.iter().position(|m| *m == s).map(|i| i as u32 + 1)
}

fn valid(y: i64, m: u32, d: u32) -> bool {
    let leap = (y % 4 == 0 && y % 100 != 0) || y % 400 == 0;
    let max = match m {
        2 if leap => 29,
        2 => 28,
        4 | 6 | 9 | 11 => 30,
        _ => 31,
    };
    (1..=max).contains(&d)
}

fn at(y: i64, m: u32, d: u32, t: i64) -> Option<i64> {
    valid(y, m, d).then(|| days_from_civil(y, m, d) * 86_400 + t)
}

/// Parses an HTTP date to Unix seconds (the weekday name is checked for form only, as Go does).
pub fn parse(s: &str) -> Option<i64> {
    // HTTP dates are ASCII; refusing anything else up front also keeps the fixed-offset slicing below on char
    // boundaries.
    if !s.is_ascii() {
        return None;
    }
    // IMF-fixdate: "Sun, 06 Nov 1994 08:49:37 GMT"
    if let Some((wd, rest)) = s.split_once(", ") {
        let p: Vec<&str> = rest.split(' ').collect();
        if DAYS.contains(&wd) && p.len() == 5 && p[4] == "GMT" {
            return at(i64::from(num(p[2], 4)?), month(p[1])?, num(p[0], 2)?, hms(p[3])?);
        }
        // RFC 850: "Sunday, 06-Nov-94 08:49:37 GMT"
        if LONG_DAYS.contains(&wd) && p.len() == 3 && p[2] == "GMT" {
            let dm: Vec<&str> = p[0].split('-').collect();
            if dm.len() != 3 {
                return None;
            }
            let yy = i64::from(num(dm[2], 2)?);
            // Go's two-digit year pivot: 69..99 → 19xx, 00..68 → 20xx.
            let y = if yy >= 69 { 1900 + yy } else { 2000 + yy };
            return at(y, month(dm[1])?, num(dm[0], 2)?, hms(p[1])?);
        }
        return None;
    }
    // ANSI C: "Sun Nov  6 08:49:37 1994"
    let b = s.as_bytes();
    if b.len() == 24 && DAYS.contains(&&s[..3]) && b[3] == b' ' && b[7] == b' ' && b[10] == b' ' && b[19] == b' ' {
        let day = s[8..10].trim_start();
        let d: u32 = if day.len() == 1 { num(day, 1)? } else { num(day, 2)? };
        return at(i64::from(num(&s[20..24], 4)?), month(&s[4..7])?, d, hms(&s[11..19])?);
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn formats_and_parses() {
        assert_eq!(format(1_800_000_000 + 30 * 86_400), "Sun, 14 Feb 2027 08:00:00 GMT");
        assert_eq!(format(0), "Thu, 01 Jan 1970 00:00:00 GMT");
        assert_eq!(format(784_111_777), "Sun, 06 Nov 1994 08:49:37 GMT");
        for s in ["Sun, 06 Nov 1994 08:49:37 GMT", "Sunday, 06-Nov-94 08:49:37 GMT", "Sun Nov  6 08:49:37 1994"] {
            assert_eq!(parse(s), Some(784_111_777), "{s}");
        }
        for bad in ["", "Sun, 06 Nov 1994 08:49:37 UTC", "Sun, 31 Feb 1994 08:49:37 GMT", "yesterday"] {
            assert_eq!(parse(bad), None, "{bad}");
        }
        for secs in [0, 951_782_400, 1_800_000_000, 4_102_444_800] {
            assert_eq!(parse(&format(secs)), Some(secs));
        }
    }
}
