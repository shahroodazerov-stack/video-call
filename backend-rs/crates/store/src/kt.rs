//! Key-transparency log (closes gap G13): an append-only RFC 9162 Merkle tree over
//! `leaf = H(0x00 ‖ str("Aether_KT_Leaf_v1") ‖ str(account) ‖ 0x01 ‖ identity[32] ‖ agreement[32])`, the exact leaf the
//! client verifier (`core/crypto/.../transparency/KeyTransparency.kt`) recomputes for the identity it sees.
//!
//! A leaf is appended in the same write transaction that publishes or changes an account's identity, so the log and
//! the served keys never disagree. Storage keeps every *perfect* subtree hash (`kt_nodes`, level ‖ index), filled in
//! as leaves complete them (amortised two writes per append), so a root, an inclusion proof or a consistency proof
//! costs O(log² n) point reads and no recomputation, whatever the log size.

use crate::error::{Corrupt, OpErr, StoreError, fail};
use crate::store::{RoTable, Store, rget};
use crate::tables::{META_KT_BACKFILLED, META_KT_SIZE, T};
use crate::writer::{W, meta_u64_decode};
use aether_core::Ulid;
use sha2::{Digest, Sha256};

const LEAF_TAG: &str = "Aether_KT_Leaf_v1";
const IDENTITY_TYPE: u8 = 0x01;

/// A 32-byte tree hash.
pub type Hash = [u8; 32];

/// What a client needs to check that an account's current identity is in the log.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct KtProof {
    pub tree_size: u64,
    pub root: Hash,
    pub leaf_index: u64,
    /// RFC 9162 inclusion path of `leaf_index` in the tree of `tree_size` leaves.
    pub inclusion: Vec<Hash>,
    /// RFC 9162 consistency path from the requested earlier size (empty when none or equal).
    pub consistency: Vec<Hash>,
}

/// The leaf input for `account` owning `identity` (Ed25519) with `agreement` (X25519).
pub fn leaf_data(account: &str, identity: &[u8], agreement: &[u8]) -> Vec<u8> {
    let mut d = Vec::with_capacity(4 + LEAF_TAG.len() + 4 + account.len() + 65);
    d.extend_from_slice(&(LEAF_TAG.len() as u32).to_be_bytes());
    d.extend_from_slice(LEAF_TAG.as_bytes());
    d.extend_from_slice(&(account.len() as u32).to_be_bytes());
    d.extend_from_slice(account.as_bytes());
    d.push(IDENTITY_TYPE);
    d.extend_from_slice(identity);
    d.extend_from_slice(agreement);
    d
}

pub fn leaf_hash(data: &[u8]) -> Hash {
    Sha256::new().chain_update([0u8]).chain_update(data).finalize().into()
}

pub fn node_hash(left: &Hash, right: &Hash) -> Hash {
    Sha256::new().chain_update([1u8]).chain_update(left).chain_update(right).finalize().into()
}

fn node_key(level: u8, index: u64) -> [u8; 9] {
    let mut k = [0u8; 9];
    k[0] = level;
    k[1..].copy_from_slice(&index.to_be_bytes());
    k
}

fn dec_hash(b: &[u8]) -> Result<Hash, Corrupt> {
    Hash::try_from(b).map_err(|_| Corrupt("kt node"))
}

/// Appends the leaf of `user`'s identity unless it already is the account's latest leaf (re-publishing the same keys
/// is a no-op). Called inside the identity-writing transaction.
pub(crate) fn append(w: &mut W<'_>, user: &Ulid, identity: &[u8], agreement: &[u8]) -> Result<(), OpErr> {
    let leaf = leaf_hash(&leaf_data(&user.to_string(), identity, agreement));
    if let Some(index) = w.get_with(T::KtAccounts, &user.0, meta_u64_decode)?
        && w.get_with(T::KtNodes, &node_key(0, index), dec_hash)? == Some(leaf)
    {
        return Ok(());
    }
    let index = w.get_with(T::Meta, META_KT_SIZE, meta_u64_decode)?.unwrap_or(0);
    w.put(T::KtNodes, &node_key(0, index), &leaf)?;
    // Every perfect subtree this leaf completes: levels 1.. while the leaf ends a block of 2^level leaves.
    let (mut level, mut hash) = (0u8, leaf);
    while (index + 1) % (1u64 << (level + 1)) == 0 {
        let block = index >> (level + 1);
        let Some(left) = w.get_with(T::KtNodes, &node_key(level, 2 * block), dec_hash)? else {
            return fail(StoreError::from(Corrupt("kt node missing")));
        };
        hash = node_hash(&left, &hash);
        level += 1;
        w.put(T::KtNodes, &node_key(level, block), &hash)?;
    }
    w.put(T::KtAccounts, &user.0, &index.to_be_bytes())?;
    w.put(T::Meta, META_KT_SIZE, &(index + 1).to_be_bytes())
}

/// Read access to stored perfect-subtree hashes.
trait Nodes {
    fn node(&mut self, level: u8, index: u64) -> Result<Hash, StoreError>;
}

struct ReadNodes<'a>(&'a RoTable);

impl Nodes for ReadNodes<'_> {
    fn node(&mut self, level: u8, index: u64) -> Result<Hash, StoreError> {
        rget(self.0, &node_key(level, index), dec_hash)?.ok_or_else(|| StoreError::from(Corrupt("kt node missing")))
    }
}

/// Largest power of two strictly below `n` (n ≥ 2).
fn split(n: u64) -> u64 {
    1u64 << (63 - (n - 1).leading_zeros())
}

/// MTH over the `n` leaves starting at `start` (always aligned so that perfect ranges are stored nodes).
fn mth(nodes: &mut impl Nodes, start: u64, n: u64) -> Result<Hash, StoreError> {
    if n.is_power_of_two() {
        let level = n.trailing_zeros() as u8;
        return nodes.node(level, start >> level);
    }
    let k = split(n);
    Ok(node_hash(&mth(nodes, start, k)?, &mth(nodes, start + k, n - k)?))
}

/// RFC 6962 §2.1.1 PATH(m, D[start..start+n]), leaf-to-root order.
fn path(nodes: &mut impl Nodes, m: u64, start: u64, n: u64, out: &mut Vec<Hash>) -> Result<(), StoreError> {
    if n <= 1 {
        return Ok(());
    }
    let k = split(n);
    if m < k {
        path(nodes, m, start, k, out)?;
        out.push(mth(nodes, start + k, n - k)?);
    } else {
        path(nodes, m - k, start + k, n - k, out)?;
        out.push(mth(nodes, start, k)?);
    }
    Ok(())
}

/// RFC 6962 §2.1.2 SUBPROOF(m, D[start..start+n], b).
fn subproof(
    nodes: &mut impl Nodes,
    m: u64,
    start: u64,
    n: u64,
    complete: bool,
    out: &mut Vec<Hash>,
) -> Result<(), StoreError> {
    if m == n {
        if !complete {
            out.push(mth(nodes, start, n)?);
        }
        return Ok(());
    }
    let k = split(n);
    if m <= k {
        subproof(nodes, m, start, k, complete, out)?;
        out.push(mth(nodes, start + k, n - k)?);
    } else {
        subproof(nodes, m - k, start + k, n - k, false, out)?;
        out.push(mth(nodes, start, k)?);
    }
    Ok(())
}

impl Store {
    /// Number of leaves in the key-transparency log.
    pub fn kt_size(&self) -> Result<u64, StoreError> {
        let r = self.rtx()?;
        Ok(rget(&r.t(T::Meta)?, META_KT_SIZE, meta_u64_decode)?.unwrap_or(0))
    }

    /// Proof that `user`'s current identity is in the log, plus consistency from `since` leaves (0 for none), all
    /// from one snapshot. `NotFound` for an account without a logged identity; `InvalidInput` when `since` exceeds
    /// the log.
    pub fn kt_proof(&self, user: Ulid, since: u64) -> Result<KtProof, StoreError> {
        let r = self.rtx()?;
        let tree_size = rget(&r.t(T::Meta)?, META_KT_SIZE, meta_u64_decode)?.unwrap_or(0);
        let leaf_index = rget(&r.t(T::KtAccounts)?, &user.0, meta_u64_decode)?.ok_or(StoreError::NotFound)?;
        if since > tree_size || leaf_index >= tree_size {
            return Err(StoreError::InvalidInput("since".into()));
        }
        let table = r.t(T::KtNodes)?;
        let mut nodes = ReadNodes(&table);
        let root = mth(&mut nodes, 0, tree_size)?;
        let mut inclusion = Vec::new();
        path(&mut nodes, leaf_index, 0, tree_size, &mut inclusion)?;
        let mut consistency = Vec::new();
        if since > 0 && since < tree_size {
            subproof(&mut nodes, since, 0, tree_size, true, &mut consistency)?;
        }
        Ok(KtProof { tree_size, root, leaf_index, inclusion, consistency })
    }

    /// RFC 6962 consistency proof from the tree of `from` leaves to the tree of `to` leaves, both no larger than the
    /// log (head gossip: a client holding signed heads of both sizes checks that one extends the other). Empty when
    /// `from == to`; `InvalidInput` unless `0 < from <= to <= size`.
    pub fn kt_consistency(&self, from: u64, to: u64) -> Result<Vec<Hash>, StoreError> {
        let r = self.rtx()?;
        let tree_size = rget(&r.t(T::Meta)?, META_KT_SIZE, meta_u64_decode)?.unwrap_or(0);
        if from == 0 || from > to || to > tree_size {
            return Err(StoreError::InvalidInput("range".into()));
        }
        let mut proof = Vec::new();
        if from < to {
            let table = r.t(T::KtNodes)?;
            subproof(&mut ReadNodes(&table), from, 0, to, true, &mut proof)?;
        }
        Ok(proof)
    }

    /// Logs every identity that predates the log (databases created before it existed). Idempotent; returns how
    /// many leaves were appended.
    pub async fn kt_backfill(&self) -> Result<u64, StoreError> {
        self.write(|w| {
            if w.has(T::Meta, META_KT_BACKFILLED)? {
                return Ok(0);
            }
            let identities = w.scan(T::Identity, &[], None, usize::MAX, |k, v| {
                let user = Ulid(<[u8; 16]>::try_from(k).map_err(|_| Corrupt("identity key"))?);
                let ident = crate::accounts::dec_identity(v)?;
                Ok(ident.agreement.map(|a| (user, ident.public_key, a.key)))
            })?;
            let mut n = 0;
            for (user, identity, agreement) in identities {
                if !w.has(T::KtAccounts, &user.0)? {
                    append(w, &user, &identity, &agreement)?;
                    n += 1;
                }
            }
            w.put(T::Meta, META_KT_BACKFILLED, &[1])?;
            Ok(n)
        })
        .await
    }
}

/// RFC 9162 §2.1.3.2 inclusion verification (what clients run; used by tests and audits).
pub fn verify_inclusion(leaf: &Hash, index: u64, size: u64, path: &[Hash], root: &Hash) -> bool {
    if index >= size {
        return false;
    }
    let (mut fnn, mut sn, mut r) = (index, size - 1, *leaf);
    for p in path {
        if sn == 0 {
            return false;
        }
        if fnn & 1 == 1 || fnn == sn {
            r = node_hash(p, &r);
            while fnn & 1 == 0 && fnn != 0 {
                fnn >>= 1;
                sn >>= 1;
            }
        } else {
            r = node_hash(&r, p);
        }
        fnn >>= 1;
        sn >>= 1;
    }
    sn == 0 && &r == root
}

/// RFC 9162 §2.1.4.2 consistency verification (`first` ≥ 1).
pub fn verify_consistency(first: u64, second: u64, a: &Hash, b: &Hash, proof: &[Hash]) -> bool {
    if first == second {
        return proof.is_empty() && a == b;
    }
    if first == 0 || first > second || proof.is_empty() {
        return false;
    }
    let mut path = proof.to_vec();
    if first.is_power_of_two() {
        path.insert(0, *a);
    }
    let (mut fnn, mut sn) = (first - 1, second - 1);
    while fnn & 1 == 1 {
        fnn >>= 1;
        sn >>= 1;
    }
    let (mut fr, mut sr) = (path[0], path[0]);
    for c in &path[1..] {
        if sn == 0 {
            return false;
        }
        if fnn & 1 == 1 || fnn == sn {
            fr = node_hash(c, &fr);
            sr = node_hash(c, &sr);
            while fnn & 1 == 0 && fnn != 0 {
                fnn >>= 1;
                sn >>= 1;
            }
        } else {
            sr = node_hash(&sr, c);
        }
        fnn >>= 1;
        sn >>= 1;
    }
    sn == 0 && &fr == a && &sr == b
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Reference RFC 6962 implementation over an explicit leaf list.
    fn ref_mth(leaves: &[Hash]) -> Hash {
        match leaves.len() {
            0 => Sha256::digest([]).into(),
            1 => leaves[0],
            n => {
                let k = split(n as u64) as usize;
                node_hash(&ref_mth(&leaves[..k]), &ref_mth(&leaves[k..]))
            }
        }
    }

    struct Mem(Vec<Hash>);

    impl Nodes for Mem {
        fn node(&mut self, level: u8, index: u64) -> Result<Hash, StoreError> {
            let w = 1usize << level;
            let s = index as usize * w;
            Ok(ref_mth(&self.0[s..s + w]))
        }
    }

    #[test]
    fn roots_and_proofs_match_the_reference_tree() {
        let leaves: Vec<Hash> = (0u8..37).map(|i| leaf_hash(&[i])).collect();
        for n in 1..=leaves.len() as u64 {
            let mut mem = Mem(leaves[..n as usize].to_vec());
            assert_eq!(mth(&mut mem, 0, n).unwrap(), ref_mth(&leaves[..n as usize]), "root of {n}");
            for m in 0..n {
                let mut p = Vec::new();
                path(&mut mem, m, 0, n, &mut p).unwrap();
                assert!(verify_inclusion(&leaves[m as usize], m, n, &p, &ref_mth(&leaves[..n as usize])), "{m} in {n}");
            }
            for m in 1..n {
                let mut p = Vec::new();
                subproof(&mut mem, m, 0, n, true, &mut p).unwrap();
                let (a, b) = (ref_mth(&leaves[..m as usize]), ref_mth(&leaves[..n as usize]));
                assert!(verify_consistency(m, n, &a, &b, &p), "{m} -> {n}");
            }
        }
    }
}
