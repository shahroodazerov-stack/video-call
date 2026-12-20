//! Spreading callers over several TURN nodes.
//!
//! `AETHER_TURN_URIS` may name several relays (extra boxes running `AETHER_ROLE=turn` with the same secret). A
//! WebRTC client allocates on every TURN server it is given, so handing everyone the whole list would multiply
//! allocations by the node count. Instead each user gets the URIs of [`HOSTS_PER_USER`] hosts chosen by rendezvous
//! hashing on the user id: stable for a user, even across nodes, and adding a node moves only the users that now
//! rank it first or second.

use sha2::{Digest, Sha256};

/// Hosts offered to one user: a primary and a fallback for when the primary is down.
pub const HOSTS_PER_USER: usize = 2;

/// The host of a `stun:`/`turn:`/`turns:` URI (`[v6]` brackets kept), or the whole URI if it has no scheme.
fn host(uri: &str) -> &str {
    let rest = uri.split_once(':').map_or(uri, |(_, r)| r);
    let rest = rest.trim_start_matches("//");
    if rest.starts_with('[') {
        return rest.find(']').map_or(rest, |end| &rest[..=end]);
    }
    rest.split([':', '?', '/']).next().unwrap_or(rest)
}

fn score(host: &str, key: &[u8]) -> u64 {
    let digest = Sha256::new().chain_update(host.as_bytes()).chain_update([0]).chain_update(key).finalize();
    let mut top = [0u8; 8];
    top.copy_from_slice(&digest[..8]);
    u64::from_be_bytes(top)
}

/// The URIs of the `hosts` best-ranked hosts for `key`, in the configured order. With `hosts` or fewer distinct
/// hosts configured the list is returned unchanged.
pub fn uris_for(uris: &[String], key: &[u8], hosts: usize) -> Vec<String> {
    let mut distinct: Vec<&str> = Vec::new();
    for u in uris {
        let h = host(u);
        if !distinct.contains(&h) {
            distinct.push(h);
        }
    }
    if distinct.len() <= hosts {
        return uris.to_vec();
    }
    let mut ranked: Vec<(u64, &str)> = distinct.iter().map(|h| (score(h, key), *h)).collect();
    ranked.sort_unstable_by(|a, b| b.cmp(a));
    ranked.truncate(hosts);
    uris.iter().filter(|u| ranked.iter().any(|(_, h)| *h == host(u))).cloned().collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn list(hosts: &[&str]) -> Vec<String> {
        hosts.iter().flat_map(|h| [format!("turn:{h}:3478?transport=udp"), format!("turns:{h}:5349")]).collect()
    }

    #[test]
    fn hosts_are_read_from_every_uri_form() {
        assert_eq!(host("turn:relay.example:3478?transport=udp"), "relay.example");
        assert_eq!(host("turns:relay.example:5349"), "relay.example");
        assert_eq!(host("stun:relay.example"), "relay.example");
        assert_eq!(host("turn:[2001:db8::1]:3478"), "[2001:db8::1]");
        assert_eq!(host("turn:203.0.113.9?transport=tcp"), "203.0.113.9");
    }

    #[test]
    fn a_small_cluster_is_offered_whole() {
        let uris = list(&["a", "b"]);
        assert_eq!(uris_for(&uris, b"user", HOSTS_PER_USER), uris);
    }

    #[test]
    fn each_user_gets_two_hosts_and_load_spreads_evenly() {
        let uris = list(&["a", "b", "c", "d"]);
        let mut load = std::collections::HashMap::new();
        for i in 0u32..4000 {
            let picked = uris_for(&uris, &i.to_be_bytes(), HOSTS_PER_USER);
            assert_eq!(picked.len(), 4, "both URIs of two hosts");
            assert_eq!(picked, uris_for(&uris, &i.to_be_bytes(), HOSTS_PER_USER), "stable");
            for u in picked.iter().step_by(2) {
                *load.entry(host(u).to_owned()).or_insert(0) += 1;
            }
        }
        // 8000 host slots over four hosts.
        assert_eq!(load.len(), 4);
        assert!(load.values().all(|&n| (1800..2200).contains(&n)), "{load:?}");
    }

    #[test]
    fn adding_a_node_moves_only_the_users_it_wins() {
        let before = list(&["a", "b", "c", "d"]);
        let after = list(&["a", "b", "c", "d", "e"]);
        let mut moved = 0;
        for i in 0u32..5000 {
            let k = i.to_be_bytes();
            let (old, new) = (uris_for(&before, &k, 2), uris_for(&after, &k, 2));
            if old != new {
                moved += 1;
                assert!(new.iter().any(|u| host(u) == "e"), "a changed set always includes the new node");
            }
        }
        // A fifth node enters the top two for 2/5 of users.
        assert!((1700..2300).contains(&moved), "{moved}");
    }
}
