//! Offline IP-to-region/country lookup in Pure Persian (zero external dependencies, zero outbound network leaks).
//!
//! Classifies loopback, private LAN, carrier-grade NAT, major Iranian ISPs/mobile carriers, and major RIR/country
//! IPv4/IPv6 ranges locally inside the server process.

use std::net::{IpAddr, Ipv4Addr};

/// Offline geographic/network classification for a peer IP address.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct IpOrigin {
    pub label: &'static str,
    pub is_public: bool,
}

/// Classifies `ip` completely offline without ever sending client IPs to any third-party service.
pub fn lookup(ip: IpAddr) -> IpOrigin {
    match ip {
        IpAddr::V4(v4) => lookup_v4(v4),
        IpAddr::V6(v6) => {
            if let Some(mapped) = v6.to_ipv4_mapped() {
                return lookup_v4(mapped);
            }
            if v6.is_loopback() {
                return IpOrigin { label: "دستگاه محلی", is_public: false };
            }
            let seg0 = v6.segments()[0];
            if (seg0 & 0xfe00) == 0xfc00 || (seg0 & 0xffc0) == 0xfe80 {
                return IpOrigin { label: "شبکه محلی", is_public: false };
            }
            // Regional IPv6 allocations (IANA RIR prefixes)
            match seg0 {
                0x2a00..=0x2a0f => IpOrigin { label: "اروپا و خاورمیانه", is_public: true },
                0x2600..=0x262f => IpOrigin { label: "آمریکای شمالی", is_public: true },
                0x2400..=0x240f => IpOrigin { label: "آسیا و اقیانوسیه", is_public: true },
                0x2800..=0x280f => IpOrigin { label: "آمریکای لاتین", is_public: true },
                0x2c00..=0x2c0f => IpOrigin { label: "آفریقا", is_public: true },
                _ => IpOrigin { label: "شبکه جهانی", is_public: true },
            }
        }
    }
}

fn lookup_v4(ip: Ipv4Addr) -> IpOrigin {
    let o = ip.octets();
    if ip.is_loopback() {
        return IpOrigin { label: "دستگاه محلی", is_public: false };
    }
    if ip.is_private() || ip.is_link_local() {
        return IpOrigin { label: "شبکه محلی", is_public: false };
    }
    // RFC 6598 Carrier-Grade NAT (100.64.0.0/10)
    if o[0] == 100 && (64..=127).contains(&o[1]) {
        return IpOrigin { label: "شبکه مشترک مخابراتی", is_public: false };
    }
    if ip.is_unspecified() || ip.is_broadcast() || ip.is_multicast() {
        return IpOrigin { label: "نشانی ویژه", is_public: false };
    }

    let u = u32::from(ip);
    for &(net, mask, label) in PREFIX_TABLE {
        if (u & mask) == net {
            return IpOrigin { label, is_public: true };
        }
    }

    // Broad IANA /8 RIR fallback when a specific country/carrier prefix isn't in the compact table
    let region = match o[0] {
        2
        | 5
        | 31
        | 37
        | 46
        | 62
        | 77..=95
        | 109
        | 141
        | 145
        | 151
        | 176
        | 178
        | 185
        | 188
        | 193..=195
        | 212..=213
        | 217 => "اروپا و خاورمیانه",
        1
        | 14
        | 27
        | 36
        | 39
        | 42
        | 43
        | 49
        | 58..=61
        | 101
        | 103
        | 106
        | 110..=126
        | 150
        | 153
        | 175
        | 180
        | 182..=183
        | 202..=203
        | 210..=211
        | 218..=223 => "آسیا و اقیانوسیه",
        41 | 102 | 105 | 154 | 196..=197 => "آفریقا",
        177 | 179 | 181 | 186..=187 | 189..=191 | 200..=201 => "آمریکای لاتین",
        _ => "آمریکای شمالی",
    };
    IpOrigin { label: region, is_public: true }
}

const fn cidr(a: u8, b: u8, c: u8, d: u8, bits: u32, label: &'static str) -> (u32, u32, &'static str) {
    let mask = if bits == 0 { 0 } else { !0u32 << (32 - bits) };
    let ip = ((a as u32) << 24) | ((b as u32) << 16) | ((c as u32) << 8) | (d as u32);
    (ip & mask, mask, label)
}

/// Compact offline CIDR prefixes (Iranian carriers/ISPs + common global/European server & mobile prefixes).
const PREFIX_TABLE: &[(u32, u32, &str)] = &[
    // Iran — major mobile & fixed ISPs (RIPE NCC)
    cidr(2, 144, 0, 0, 14, "ایران — مخابرات"),
    cidr(2, 176, 0, 0, 13, "ایران — همراه اول"),
    cidr(2, 184, 0, 0, 13, "ایران — شبکه خانگی"),
    cidr(5, 22, 0, 0, 15, "ایران — شبکه خانگی"),
    cidr(5, 52, 0, 0, 16, "ایران — رایتل"),
    cidr(5, 74, 0, 0, 15, "ایران — مخابرات"),
    cidr(5, 106, 0, 0, 16, "ایران — ایرانسل"),
    cidr(5, 112, 0, 0, 12, "ایران — همراه اول"),
    cidr(5, 120, 0, 0, 13, "ایران — ایرانسل"),
    cidr(5, 134, 192, 0, 18, "ایران — پارس‌آنلاین"),
    cidr(5, 160, 0, 0, 16, "ایران — آسیاتک"),
    cidr(5, 190, 0, 0, 16, "ایران — ایرانسل"),
    cidr(5, 200, 0, 0, 15, "ایران — شاتل"),
    cidr(5, 208, 0, 0, 14, "ایران — همراه اول"),
    cidr(5, 212, 0, 0, 14, "ایران — مخابرات"),
    cidr(5, 216, 0, 0, 13, "ایران — همراه اول"),
    cidr(5, 232, 0, 0, 13, "ایران — مخابرات"),
    cidr(31, 2, 128, 0, 17, "ایران — شبکه خانگی"),
    cidr(31, 56, 0, 0, 14, "ایران — شاتل"),
    cidr(37, 98, 0, 0, 16, "ایران — شبکه خانگی"),
    cidr(37, 129, 0, 0, 16, "ایران — رایتل"),
    cidr(37, 156, 0, 0, 15, "ایران — مخابرات"),
    cidr(37, 254, 0, 0, 15, "ایران — پارس‌آنلاین"),
    cidr(46, 209, 0, 0, 16, "ایران — شاتل"),
    cidr(46, 224, 0, 0, 15, "ایران — مخابرات"),
    cidr(46, 245, 0, 0, 16, "ایران — شبکه خانگی"),
    cidr(78, 38, 0, 0, 15, "ایران — مخابرات"),
    cidr(79, 127, 0, 0, 16, "ایران — آسیاتک"),
    cidr(80, 191, 0, 0, 16, "ایران — مخابرات"),
    cidr(81, 31, 160, 0, 20, "ایران — افرانت"),
    cidr(85, 133, 128, 0, 17, "ایران — شاتل"),
    cidr(85, 185, 0, 0, 16, "ایران — مخابرات"),
    cidr(86, 55, 0, 0, 16, "ایران — شبکه خانگی"),
    cidr(89, 165, 0, 0, 16, "ایران — پارس‌آنلاین"),
    cidr(89, 196, 0, 0, 14, "ایران — ایرانسل"),
    cidr(91, 98, 0, 0, 15, "ایران — پارس‌آنلاین"),
    cidr(91, 133, 128, 0, 17, "ایران — آسیاتک"),
    cidr(92, 114, 16, 0, 20, "ایران — ایرانسل"),
    cidr(94, 182, 0, 0, 15, "ایران — شاتل"),
    cidr(95, 38, 0, 0, 16, "ایران — مخابرات"),
    cidr(151, 232, 0, 0, 13, "ایران — همراه اول"),
    cidr(151, 240, 0, 0, 13, "ایران — شاتل و مخابرات"),
    cidr(164, 215, 0, 0, 16, "ایران — ایرانسل"),
    cidr(176, 102, 128, 0, 17, "ایران — آسیاتک"),
    cidr(178, 131, 0, 0, 16, "ایران — شبکه خانگی"),
    cidr(185, 143, 232, 0, 22, "ایران — ابر آروان"),
    cidr(188, 158, 0, 0, 15, "ایران — مخابرات"),
    cidr(188, 208, 0, 0, 13, "ایران — ایرانسل"),
    cidr(188, 229, 0, 0, 16, "ایران — شبکه خانگی"),
    cidr(192, 15, 0, 0, 16, "ایران — شبکه خانگی"),
    cidr(217, 218, 0, 0, 15, "ایران — مخابرات"),
    // Common European / regional / global networks
    cidr(1, 1, 1, 0, 24, "شبکه ابری جهانی"),
    cidr(8, 8, 0, 0, 16, "ایالات متحده"),
    cidr(13, 0, 0, 0, 8, "ایالات متحده"),
    cidr(18, 0, 0, 0, 8, "ایالات متحده"),
    cidr(23, 0, 0, 0, 8, "آمریکای شمالی"),
    cidr(24, 0, 0, 0, 8, "کانادا و آمریکا"),
    cidr(34, 0, 0, 0, 8, "ایالات متحده"),
    cidr(35, 0, 0, 0, 8, "ایالات متحده"),
    cidr(44, 0, 0, 0, 8, "ایالات متحده"),
    cidr(45, 0, 0, 0, 8, "آمریکای شمالی"),
    cidr(52, 0, 0, 0, 8, "ایالات متحده"),
    cidr(54, 0, 0, 0, 8, "ایالات متحده"),
    cidr(64, 0, 0, 0, 6, "آمریکای شمالی"),
    cidr(70, 0, 0, 0, 7, "آمریکای شمالی"),
    cidr(76, 0, 0, 0, 8, "آمریکای شمالی"),
    cidr(99, 0, 0, 0, 8, "کانادا و آمریکا"),
    cidr(104, 16, 0, 0, 12, "شبکه ابری جهانی"),
    cidr(138, 201, 0, 0, 16, "آلمان"),
    cidr(142, 0, 0, 0, 8, "کانادا و آمریکا"),
    cidr(159, 69, 0, 0, 16, "آلمان"),
    cidr(162, 158, 0, 0, 15, "شبکه ابری جهانی"),
    cidr(172, 64, 0, 0, 13, "شبکه ابری جهانی"),
    cidr(188, 40, 0, 0, 16, "آلمان"),
    cidr(195, 201, 0, 0, 16, "آلمان"),
    cidr(213, 133, 96, 0, 19, "آلمان"),
    cidr(5, 9, 0, 0, 16, "آلمان"),
    cidr(49, 12, 0, 0, 14, "آلمان"),
    cidr(88, 198, 0, 0, 16, "آلمان"),
    cidr(144, 76, 0, 0, 16, "آلمان"),
    cidr(148, 251, 0, 0, 16, "آلمان"),
    cidr(176, 9, 0, 0, 16, "آلمان"),
    cidr(95, 216, 0, 0, 15, "فنلاند"),
    cidr(65, 108, 0, 0, 15, "فنلاند"),
    cidr(135, 181, 0, 0, 16, "فنلاند"),
    cidr(51, 15, 0, 0, 16, "فرانسه"),
    cidr(51, 38, 0, 0, 16, "فرانسه"),
    cidr(145, 239, 0, 0, 16, "فرانسه"),
    cidr(185, 107, 0, 0, 16, "هلند"),
    cidr(94, 142, 0, 0, 16, "هلند"),
    cidr(31, 206, 0, 0, 15, "ترکیه"),
    cidr(78, 160, 0, 0, 11, "ترکیه"),
    cidr(88, 224, 0, 0, 11, "ترکیه"),
    cidr(5, 30, 0, 0, 15, "امارات متحده"),
    cidr(86, 96, 0, 0, 13, "امارات متحده"),
    cidr(94, 200, 0, 0, 13, "امارات متحده"),
];

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn classifies_local_iranian_and_global_ips_offline() {
        assert!(!lookup("127.0.0.1".parse().unwrap()).is_public);
        assert!(!lookup("192.168.1.25".parse().unwrap()).is_public);
        assert!(!lookup("10.0.0.5".parse().unwrap()).is_public);
        let ir = lookup("5.112.40.10".parse().unwrap());
        assert!(ir.is_public);
        assert!(ir.label.contains("ایران"));
        let de = lookup("138.201.10.5".parse().unwrap());
        assert_eq!(de.label, "آلمان");
    }
}
