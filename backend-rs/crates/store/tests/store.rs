//! End-to-end behaviour of the embedded store: the account lifecycle, single-use auth state, prekey bundles, the
//! mailbox, media rows, expiry sweeping, persistence across reopen and group commit under concurrency.

use aether_core::{Clock, Ulid};
use aether_store::*;
use bytes::Bytes;
use std::time::Duration;

const T0: i64 = 1_800_000_000_000;

fn store() -> (Store, Clock) {
    let clock = Clock::manual(T0);
    (Store::open_temporary(clock.clone()).expect("open"), clock)
}

fn registration(phone: u8) -> Registration {
    let id = Ulid::new();
    Registration {
        user: User { id, phone_hash: Some(vec![phone; 32]), created_at: T0, ..User::default() },
        identity_key: vec![5; 32],
        identity_agreement: None,
        primary: Device {
            user_id: id,
            device_id: 1,
            auth_key: vec![9; 32],
            registration_id: 42,
            created_at: T0,
            last_seen_at: T0,
            ..Device::default()
        },
    }
}

fn envelope(user: Ulid, device: u8, payload: &'static [u8]) -> Envelope {
    Envelope {
        user_id: user,
        device_id: device,
        message_id: Ulid::new(),
        payload: Bytes::from_static(payload),
        server_ts: T0,
        expires_at: T0 + 3_600_000,
        ..Envelope::default()
    }
}

#[tokio::test]
async fn registration_and_devices() {
    let (s, _) = store();
    let reg = registration(1);
    let user = s.register(reg.clone()).await.expect("register");
    assert_eq!(s.user_by_phone_hash(&[1; 32]).expect("by phone").id, user.id);
    // Re-registering the number keeps the account id (Go semantics) and replaces the primary device.
    let again = s.register(registration(1)).await.expect("re-register");
    assert_eq!(again.id, user.id);
    assert_eq!(s.identity_key(user.id).expect("identity"), vec![5; 32]);
    assert_eq!(aether_core::token::DeviceAuthKeys::device_auth_key(&s, &user.id, 1), Some(vec![9; 32]));

    let mut ids = Vec::new();
    for _ in 0..5 {
        let d = s
            .add_device(Device { user_id: user.id, auth_key: vec![7; 32], registration_id: 1, ..Device::default() })
            .await
            .expect("companion");
        ids.push(d.device_id);
    }
    assert_eq!(ids, vec![2, 3, 4, 5, 6]);
    assert!(matches!(
        s.add_device(Device { user_id: user.id, auth_key: vec![7; 32], registration_id: 1, ..Device::default() }).await,
        Err(StoreError::DeviceLimit)
    ));
    s.remove_device(user.id, 4).await.expect("remove");
    assert_eq!(s.list_devices(user.id).expect("list").len(), 5);
    assert!(matches!(s.get_device(user.id, 4), Err(StoreError::NotFound)));
    let d = s
        .add_device(Device { user_id: user.id, auth_key: vec![7; 32], registration_id: 1, ..Device::default() })
        .await
        .expect("reuse id");
    assert_eq!(d.device_id, 4);
}

#[tokio::test]
async fn challenges_are_single_use_and_expire() {
    let (s, clock) = store();
    let c = Challenge {
        nonce: vec![3; 32],
        purpose: ChallengePurpose::Device,
        user_id: Ulid::new(),
        device_id: 1,
        expires_at: T0 + 60_000,
    };
    s.put_challenge(c.clone()).await.expect("put");
    assert_eq!(s.take_challenge(&[3; 32], clock.now_ms()).await.expect("take"), c);
    assert!(matches!(s.take_challenge(&[3; 32], clock.now_ms()).await, Err(StoreError::NotFound)));

    s.put_challenge(Challenge { nonce: vec![4; 32], ..c }).await.expect("put");
    clock.advance(Duration::from_secs(61));
    assert!(s.take_challenge(&[4; 32], clock.now_ms()).await.is_err());
}

#[tokio::test]
async fn prekey_bundles_consume_one_time_keys() {
    let (s, _) = store();
    let user = s.register(registration(2)).await.expect("register");
    let up = PreKeyUpload {
        signed_pre_key: Some(SignedPreKey { key_id: 1, public_key: vec![1; 32], signature: vec![2; 64] }),
        one_time_pre_keys: (1..=3).map(|i| OneTimePreKey { key_id: i, public_key: vec![i as u8; 32] }).collect(),
        pq_pre_keys: Vec::new(),
        last_resort_pq: Some(PqPreKey {
            key_id: 99,
            public_key: vec![8; 1184],
            signature: vec![3; 64],
            last_resort: true,
        }),
    };
    s.put_pre_keys(user.id, 1, up).await.expect("upload");
    assert_eq!(s.pre_key_counts(user.id, 1).expect("counts").one_time, 3);
    let mut seen = Vec::new();
    for _ in 0..4 {
        let b = s.take_bundle(user.id, 1).await.expect("bundle");
        assert_eq!(b.signed_pre_key.key_id, 1);
        assert_eq!(b.registration_id, 42);
        assert_eq!(b.pq_pre_key.as_ref().map(|k| k.key_id), Some(99), "last resort keeps serving");
        seen.push(b.one_time_pre_key.map(|k| k.key_id));
    }
    assert_eq!(seen, vec![Some(1), Some(2), Some(3), None]);
    assert_eq!(s.pre_key_counts(user.id, 1).expect("counts").one_time, 0);
}

#[tokio::test]
async fn take_bundles_serves_every_device_with_keys_in_one_commit() {
    let (s, _) = store();
    let user = s.register(registration(4)).await.expect("register");
    s.add_device(Device {
        user_id: user.id,
        device_id: 2,
        auth_key: vec![2; 32],
        registration_id: 9,
        ..Device::default()
    })
    .await
    .expect("device 2");
    let up = |first: u32| PreKeyUpload {
        signed_pre_key: Some(SignedPreKey { key_id: 1, public_key: vec![1; 32], signature: vec![2; 64] }),
        one_time_pre_keys: (first..first + 2).map(|i| OneTimePreKey { key_id: i, public_key: vec![4; 32] }).collect(),
        pq_pre_keys: Vec::new(),
        last_resort_pq: None,
    };
    s.put_pre_keys(user.id, 1, up(10)).await.expect("upload 1");
    // Device 2 has no signed prekey yet and device 7 does not exist: both are left out, not errors.
    let got = s.take_bundles(user.id, vec![2, 1, 7]).await.expect("bundles");
    assert_eq!(
        got.iter().map(|b| (b.device_id, b.one_time_pre_key.as_ref().map(|k| k.key_id))).collect::<Vec<_>>(),
        vec![(1, Some(10))]
    );
    s.put_pre_keys(user.id, 2, up(20)).await.expect("upload 2");
    let got = s.take_bundles(user.id, vec![1, 2]).await.expect("bundles");
    let ids: Vec<_> = got.iter().map(|b| (b.device_id, b.one_time_pre_key.as_ref().map(|k| k.key_id))).collect();
    assert_eq!(ids, vec![(1, Some(11)), (2, Some(20))], "each call consumes one key per device");
    assert_eq!(s.pre_key_counts(user.id, 1).expect("counts").one_time, 0);
    assert_eq!(s.pre_key_counts(user.id, 2).expect("counts").one_time, 1);
    assert!(s.take_bundles(Ulid::new(), vec![1]).await.expect("unknown user").is_empty());
}

#[tokio::test]
async fn mailbox_orders_filters_and_acks() {
    let (s, clock) = store();
    let user = s.register(registration(3)).await.expect("register");
    let a = envelope(user.id, 1, b"a");
    let mut later = envelope(user.id, 1, b"later");
    later.deliver_at = T0 + 10_000;
    let b = envelope(user.id, 1, b"b");
    let other = envelope(user.id, 2, b"other device");
    s.enqueue(vec![a.clone(), later.clone(), b.clone(), other]).await.expect("enqueue");

    let now = clock.now_ms();
    let p = s.pending(user.id, 1, 0, now, 100).expect("pending");
    assert_eq!(p.iter().map(|e| e.payload.clone()).collect::<Vec<_>>(), vec![Bytes::from("a"), Bytes::from("b")]);
    assert!(p[0].seq < p[1].seq, "global seq is monotonic");
    let after_first = s.pending(user.id, 1, p[0].seq, now, 100).expect("after");
    assert_eq!(after_first.len(), 1);

    clock.advance(Duration::from_secs(11));
    assert_eq!(s.pending(user.id, 1, 0, clock.now_ms(), 100).expect("pending").len(), 3);
    assert_eq!(s.ack(user.id, 1, &[a.message_id, b.message_id, Ulid::new()]).await.expect("ack"), 2);
    let left = s.pending(user.id, 1, 0, clock.now_ms(), 100).expect("pending");
    assert_eq!(left.len(), 1);
    assert_eq!(left[0].message_id, later.message_id);

    clock.advance(Duration::from_secs(3600));
    assert!(s.pending(user.id, 1, 0, clock.now_ms(), 100).expect("pending").is_empty(), "expired");
    let swept = s.sweep(clock.now_ms(), 10_000).await;
    assert!(swept.mailbox >= 1, "{swept:?}");
}

#[tokio::test]
async fn account_deletion_cascades() {
    let (s, clock) = store();
    let user = s.register(registration(4)).await.expect("register");
    s.enqueue(vec![envelope(user.id, 1, b"x")]).await.expect("enqueue");
    s.delete_account(AccountDeletion { user_id: user.id, channel: DeletionChannel::InApp, deleted_at: T0 })
        .await
        .expect("delete");
    assert!(matches!(s.get_user(user.id), Err(StoreError::NotFound)));
    assert!(matches!(s.user_by_phone_hash(&[4; 32]), Err(StoreError::NotFound)));
    assert!(s.list_devices(user.id).expect("devices").is_empty());
    assert!(s.pending(user.id, 1, 0, clock.now_ms(), 10).expect("mailbox").is_empty());
    assert_eq!(s.account_deletion(user.id).expect("audit").channel, DeletionChannel::InApp);
    // The phone number is free again.
    s.register(registration(4)).await.expect("re-register");
}

#[tokio::test]
async fn usernames_are_unique() {
    let (s, _) = store();
    let a = s.register(registration(5)).await.expect("a");
    let b = s.register(registration(6)).await.expect("b");
    s.set_username(a.id, "alice").await.expect("set");
    assert!(matches!(s.set_username(b.id, "alice").await, Err(StoreError::Conflict)));
    assert!(matches!(s.set_username(b.id, "9bad").await, Err(StoreError::InvalidInput(_))));
    assert_eq!(s.user_by_username("alice").expect("lookup"), a.id);
    s.set_username(a.id, "alice2").await.expect("rename");
    s.set_username(b.id, "alice").await.expect("freed");
}

#[tokio::test]
async fn data_survives_reopen() {
    let dir = tempfile::tempdir().expect("dir");
    let path = dir.path().join("a.redb");
    let clock = Clock::manual(T0);
    let user;
    let first_seq;
    {
        let s = Store::open(&path, StoreOptions::default(), clock.clone()).expect("open");
        user = s.register(registration(7)).await.expect("register");
        s.enqueue(vec![envelope(user.id, 1, b"persist")]).await.expect("enqueue");
        first_seq = s.pending(user.id, 1, 0, T0, 10).expect("pending")[0].seq;
        s.close().await.expect("close");
    }
    let s = Store::open(&path, StoreOptions::default(), clock).expect("reopen");
    assert_eq!(s.get_user(user.id).expect("user").id, user.id);
    s.enqueue(vec![envelope(user.id, 1, b"next")]).await.expect("enqueue");
    let p = s.pending(user.id, 1, 0, T0, 10).expect("pending");
    assert_eq!(p.len(), 2);
    assert!(p[1].seq > first_seq, "seq keeps rising across restarts");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn concurrent_writes_are_group_committed() {
    let (s, _) = store();
    let user = s.register(registration(8)).await.expect("register");
    let mut tasks = Vec::new();
    for _ in 0..64 {
        let s = s.clone();
        tasks.push(tokio::spawn(async move {
            for _ in 0..16 {
                s.enqueue(vec![envelope(user.id, 1, b"m")]).await.expect("enqueue");
            }
        }));
    }
    for t in tasks {
        t.await.expect("task");
    }
    let p = s.pending(user.id, 1, 0, T0, 10_000).expect("pending");
    assert_eq!(p.len(), 1024);
    assert!(p.windows(2).all(|w| w[0].seq < w[1].seq));
    let st = s.stats();
    assert!(st.commits < st.ops, "batched: {st:?}");
}

#[tokio::test]
async fn mailbox_sweep_walks_with_a_wrapping_cursor() {
    let (s, clock) = store();
    let user = s.register(registration(9)).await.expect("register");
    let mut envs = Vec::new();
    for i in 0..25u8 {
        let mut e = envelope(user.id, 1, b"x");
        e.payload = Bytes::from(vec![i]);
        // Every other row expires in a minute; the rest live an hour.
        if i % 2 == 0 {
            e.expires_at = T0 + 60_000;
        }
        envs.push(e);
    }
    s.enqueue(envs).await.expect("enqueue");
    clock.advance(Duration::from_secs(120));
    // A budget of 4 visits at most 4 rows per call; repeated calls cover the table and wrap around.
    let mut deleted = 0;
    for _ in 0..20 {
        deleted += s.sweep(clock.now_ms(), 4).await.mailbox;
    }
    assert_eq!(deleted, 13);
    let left = s.pending(user.id, 1, 0, clock.now_ms(), 100).expect("pending");
    assert_eq!(left.len(), 12);
    // Acks still find rows through the message index after a sweep.
    assert_eq!(s.ack(user.id, 1, &[left[0].message_id]).await.expect("ack"), 1);
    assert_eq!(s.sweep(clock.now_ms(), 100).await.mailbox, 0);
}

#[tokio::test]
async fn identities_are_logged_append_only_with_verifiable_proofs() {
    let (s, _) = store();
    let agreement = |b: u8| IdentityAgreement { key: vec![b; 32], signature: vec![b; 64] };
    let mut with_keys = registration(20);
    with_keys.identity_agreement = Some(agreement(1));
    let a = s.register(with_keys).await.expect("a");
    let b = s.register(registration(21)).await.expect("b without agreement key");
    assert_eq!(s.kt_size().unwrap(), 1, "only complete identities are logged");
    assert!(matches!(s.kt_proof(b.id, 0), Err(StoreError::NotFound)));

    let check = |user: Ulid, agreement: u8, since: u64, old_root: Option<[u8; 32]>| {
        let p = s.kt_proof(user, since).expect("proof");
        let leaf = kt_leaf_hash(&kt_leaf_data(&user.to_string(), &[5; 32], &[agreement; 32]));
        assert!(kt_verify_inclusion(&leaf, p.leaf_index, p.tree_size, &p.inclusion, &p.root), "inclusion");
        if let Some(old) = old_root {
            assert!(kt_verify_consistency(since, p.tree_size, &old, &p.root, &p.consistency), "consistency");
        }
        p
    };
    let first = check(a.id, 1, 0, None);
    assert_eq!((first.tree_size, first.leaf_index), (1, 0));

    s.set_identity_agreement(b.id, agreement(2)).await.expect("b publishes");
    s.set_identity_agreement(b.id, agreement(2)).await.expect("same key again");
    assert_eq!(s.kt_size().unwrap(), 2, "re-publishing the same key appends nothing");
    let pb = check(b.id, 2, 1, Some(first.root));
    assert_eq!(pb.leaf_index, 1);

    s.set_identity_agreement(a.id, agreement(3)).await.expect("a rotates");
    for i in 0..9u8 {
        let mut r = registration(30 + i);
        r.identity_agreement = Some(agreement(40 + i));
        s.register(r).await.expect("more");
    }
    let rotated = check(a.id, 3, 2, Some(pb.root));
    assert_eq!((rotated.tree_size, rotated.leaf_index), (12, 2), "the account resolves to its newest leaf");
    // The old leaf no longer proves inclusion for the account's current view.
    let stale = kt_leaf_hash(&kt_leaf_data(&a.id.to_string(), &[5; 32], &[1; 32]));
    assert!(!kt_verify_inclusion(&stale, rotated.leaf_index, rotated.tree_size, &rotated.inclusion, &rotated.root));
    assert!(matches!(s.kt_proof(a.id, 13), Err(StoreError::InvalidInput(_))));

    s.delete_account(AccountDeletion { user_id: a.id, channel: DeletionChannel::InApp, deleted_at: T0 }).await.unwrap();
    assert!(matches!(s.kt_proof(a.id, 0), Err(StoreError::NotFound)));
    assert_eq!(s.kt_size().unwrap(), 12, "deletion never shrinks the log");
    assert_eq!(s.kt_backfill().await.unwrap(), 0, "every logged identity is already present");
    assert_eq!(s.kt_backfill().await.unwrap(), 0);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn online_snapshots_are_consistent_and_open_as_a_store() {
    let dir = tempfile::tempdir().expect("dir");
    let clock = Clock::manual(T0);
    let s = Store::open(&dir.path().join("live.redb"), StoreOptions::default(), clock.clone()).expect("open");
    let user = s.register(registration(9)).await.expect("register");
    // ~12 MiB of mailbox rows: more than one copy batch.
    for chunk in 0..30 {
        let envs = (0..100)
            .map(|i| Envelope {
                payload: Bytes::from(vec![(chunk * 100 + i) as u8; 4096]),
                ..envelope(user.id, 1, b"")
            })
            .collect();
        s.enqueue(envs).await.expect("enqueue");
    }
    // Writers keep going while the snapshot runs; it sees one consistent point in time.
    let writer = {
        let s = s.clone();
        tokio::spawn(async move {
            for _ in 0..200 {
                s.enqueue(vec![envelope(user.id, 1, b"during")]).await.expect("enqueue during snapshot");
            }
        })
    };
    let dest = dir.path().join("snapshot.redb");
    let snap = {
        let (s, dest) = (s.clone(), dest.clone());
        tokio::task::spawn_blocking(move || s.snapshot_to(&dest)).await.expect("join").expect("snapshot")
    };
    writer.await.expect("writer");
    assert!(snap.entries >= 3_001 && snap.bytes > 12_000_000, "{snap:?}");
    assert!(!dir.path().join("snapshot.redb.partial").exists());

    let copy = Store::open(&dest, StoreOptions::default(), clock.clone()).expect("open the snapshot");
    assert_eq!(copy.get_user(user.id).expect("user").id, user.id);
    let rows = copy.pending(user.id, 1, 0, T0, 10_000).expect("pending");
    assert!((3_000..=3_200).contains(&rows.len()), "{}", rows.len());
    assert!(rows.windows(2).all(|w| w[0].seq < w[1].seq));
    assert!(rows[..3_000].iter().enumerate().all(|(i, r)| r.payload.len() == 4096 && r.payload[0] == i as u8));
    let live = s.pending(user.id, 1, 0, T0, 10_000).expect("pending");
    assert_eq!(live.len(), 3_200, "the live store kept every write");
    assert_eq!(
        &live[..rows.len()].iter().map(|r| r.seq).collect::<Vec<_>>(),
        &rows.iter().map(|r| r.seq).collect::<Vec<_>>()
    );
    // The copy is a working database, and its free space is gone.
    copy.enqueue(vec![envelope(user.id, 1, b"restored")]).await.expect("write to the restored copy");
    copy.close().await.expect("close copy");
    drop(copy);
    assert!(std::fs::metadata(&dest).expect("size").len() <= std::fs::metadata(s.path()).expect("size").len());

    // A second snapshot replaces the first.
    let again = tokio::task::spawn_blocking({
        let (s, dest) = (s.clone(), dest.clone());
        move || s.snapshot_to(&dest)
    })
    .await
    .expect("join")
    .expect("snapshot again");
    assert!(again.entries >= snap.entries);
    let copy = Store::open(&dest, StoreOptions::default(), clock).expect("open the second snapshot");
    assert_eq!(copy.pending(user.id, 1, 0, T0, 10_000).expect("pending").len(), 3_200);
}

fn sized(user: Ulid, device: u8, n: usize) -> Envelope {
    Envelope { payload: Bytes::from(vec![7; n]), ..envelope(user, device, b"") }
}

#[tokio::test]
async fn mailbox_quota_refuses_until_the_device_drains() {
    let clock = Clock::manual(T0);
    let opts = StoreOptions {
        durability: Durability::Eventual,
        mailbox_max_envelopes: 3,
        mailbox_max_bytes: 1000,
        ..StoreOptions::default()
    };
    let s = Store::open_temporary_with(opts, clock.clone()).expect("open");
    let user = s.register(registration(11)).await.expect("register");
    let other = s.register(registration(12)).await.expect("register");
    // The envelope cap: the fourth of a batch is refused, the others and another account's are stored.
    let batch = vec![sized(user.id, 1, 10), sized(user.id, 1, 10), sized(other.id, 1, 10), sized(user.id, 1, 10)];
    assert_eq!(s.enqueue(batch).await.expect("enqueue"), 0);
    assert_eq!(s.enqueue(vec![sized(user.id, 1, 10)]).await.expect("enqueue"), 1);
    assert_eq!(s.stats().mailbox_full, 1);
    // A duplicate of a queued message is ignored, not refused.
    let queued = s.pending(user.id, 1, 0, T0, 10).expect("pending");
    assert_eq!(queued.len(), 3);
    let dup = Envelope { message_id: queued[0].message_id, ..sized(user.id, 1, 10) };
    assert_eq!(s.enqueue(vec![dup]).await.expect("enqueue"), 0);
    // An ack frees room (duplicate ids count once).
    let id = queued[0].message_id;
    assert_eq!(s.ack(user.id, 1, &[id, id]).await.expect("ack"), 1);
    assert_eq!(s.enqueue(vec![sized(user.id, 1, 10), sized(user.id, 1, 10)]).await.expect("enqueue"), 1);
    // The byte cap: 3 rows of 10 B leave 970 B on the other account.
    assert_eq!(s.enqueue(vec![sized(other.id, 1, 991)]).await.expect("enqueue"), 1);
    assert_eq!(s.enqueue(vec![sized(other.id, 1, 990)]).await.expect("enqueue"), 0);
    // Expiry frees room through the sweep.
    clock.advance(Duration::from_secs(2 * 3600));
    let now = clock.now_ms();
    assert_eq!(s.sweep(now, 100).await.mailbox, 5);
    let fresh = |n| Envelope { expires_at: now + 3_600_000, ..sized(user.id, 1, n) };
    assert_eq!(s.enqueue(vec![fresh(10), fresh(10), fresh(10), fresh(10)]).await.expect("enqueue"), 1);
    assert_eq!(s.stats().mailbox_full, 4);
}

#[tokio::test]
async fn removing_a_device_resets_its_mailbox_usage() {
    let opts = StoreOptions { durability: Durability::Eventual, mailbox_max_envelopes: 2, ..StoreOptions::default() };
    let s = Store::open_temporary_with(opts, Clock::manual(T0)).expect("open");
    let user = s.register(registration(13)).await.expect("register");
    let second = Device { device_id: 2, ..registration(13).primary };
    let second = || Device { user_id: user.id, ..second.clone() };
    s.add_device(second()).await.expect("add");
    let three = || (0..3).map(|_| sized(user.id, 2, 1)).collect::<Vec<_>>();
    assert_eq!(s.enqueue(three()).await.expect("enqueue"), 1);
    s.remove_device(user.id, 2).await.expect("remove");
    s.add_device(second()).await.expect("re-add");
    assert_eq!(s.enqueue(three()).await.expect("enqueue"), 1, "a fresh device starts empty");
    assert_eq!(s.pending(user.id, 2, 0, T0, 10).expect("pending").len(), 2);
}

#[tokio::test]
async fn schema_1_files_get_their_mailbox_usage_rebuilt() {
    let dir = tempfile::tempdir().expect("dir");
    let path = dir.path().join("a.redb");
    let clock = Clock::manual(T0);
    let opts = || StoreOptions { mailbox_max_envelopes: 3, ..StoreOptions::default() };
    let user;
    {
        let s = Store::open(&path, opts(), clock.clone()).expect("open");
        user = s.register(registration(14)).await.expect("register");
        s.enqueue(vec![sized(user.id, 1, 5), sized(user.id, 1, 5)]).await.expect("enqueue");
        s.close().await.expect("close");
    }
    {
        // Turn the file back into what a schema 1 build wrote: no usage table.
        let db = redb::Database::open(&path).expect("raw open");
        let txn = db.begin_write().expect("txn");
        let usage: redb::TableDefinition<&[u8], &[u8]> = redb::TableDefinition::new("mailbox_usage");
        assert!(txn.delete_table(usage).expect("delete"));
        let meta: redb::TableDefinition<&[u8], &[u8]> = redb::TableDefinition::new("meta");
        txn.open_table(meta).expect("meta").insert(&b"schema_version"[..], &1u32.to_be_bytes()[..]).expect("put");
        txn.commit().expect("commit");
    }
    let s = Store::open(&path, opts(), clock).expect("upgrade");
    assert_eq!(s.enqueue(vec![sized(user.id, 1, 5), sized(user.id, 1, 5)]).await.expect("enqueue"), 1);
    s.close().await.expect("close");
    drop(s);
    let s = Store::open(&path, opts(), Clock::manual(T0)).expect("reopen at schema 2");
    assert_eq!(s.pending(user.id, 1, 0, T0, 10).expect("pending").len(), 3);
}

#[tokio::test]
async fn a_nearly_full_disk_refuses_growth_but_keeps_draining() {
    let dir = tempfile::tempdir().expect("dir");
    let path = dir.path().join("a.redb");
    let clock = Clock::manual(T0);
    let user;
    let queued;
    {
        let s = Store::open(&path, StoreOptions::default(), clock.clone()).expect("open");
        assert!(!s.space_low() && !s.poisoned());
        user = s.register(registration(15)).await.expect("register");
        s.enqueue(vec![sized(user.id, 1, 4), sized(user.id, 1, 4)]).await.expect("enqueue");
        queued = s.pending(user.id, 1, 0, T0, 10).expect("pending");
        s.close().await.expect("close");
    }
    // A reserve larger than any disk: the store opens in low-space mode.
    let opts = StoreOptions { min_free_bytes: u64::MAX, ..StoreOptions::default() };
    let s = Store::open(&path, opts, clock).expect("reopen");
    assert!(s.space_low());
    assert_eq!(s.enqueue(vec![sized(user.id, 1, 4)]).await, Err(StoreError::Full));
    assert_eq!(s.register(registration(16)).await.map(|u| u.id), Err(StoreError::Full));
    let media = MediaObject { id: Ulid::new(), owner_id: user.id, total_size: 1, ..MediaObject::default() };
    assert_eq!(s.create_media(media).await, Err(StoreError::Full));
    // Reads, acknowledgements, bookkeeping and deletions still work.
    assert_eq!(s.ack(user.id, 1, &[queued[0].message_id]).await, Ok(1));
    s.touch_device(user.id, 1, T0 + 1).await.expect("touch");
    s.remove_device(user.id, 1).await.expect("remove");
    assert_eq!(s.stats().mailbox_full, 0, "refusals for space are not quota refusals");
    // A zero reserve turns the check off.
    let s2 =
        Store::open_temporary_with(StoreOptions { min_free_bytes: 0, ..StoreOptions::default() }, Clock::manual(T0))
            .expect("temp");
    assert!(!s2.space_low());
}

#[tokio::test]
async fn enqueue_each_names_the_refused_envelopes() {
    let opts = StoreOptions { durability: Durability::Eventual, mailbox_max_envelopes: 2, ..StoreOptions::default() };
    let s = Store::open_temporary_with(opts, Clock::manual(T0)).expect("open");
    let a = s.register(registration(21)).await.expect("register");
    let b = s.register(registration(22)).await.expect("register");
    let c = s.register(registration(23)).await.expect("register");
    s.enqueue(vec![sized(b.id, 1, 10), sized(b.id, 1, 10)]).await.expect("fill b");
    // One transaction across accounts: b is full; a and c take theirs; the third envelope for a is over its cap.
    let batch =
        vec![sized(a.id, 1, 10), sized(b.id, 1, 10), sized(a.id, 1, 10), sized(c.id, 1, 10), sized(a.id, 1, 10)];
    assert_eq!(s.enqueue_each(batch).await.expect("enqueue"), vec![1, 4]);
    assert_eq!(s.stats().mailbox_full, 2);
    assert_eq!(s.pending(a.id, 1, 0, T0, 10).expect("pending").len(), 2);
    assert_eq!(s.pending(c.id, 1, 0, T0, 10).expect("pending").len(), 1);
    assert_eq!(s.enqueue_each(Vec::new()).await.expect("empty"), Vec::<usize>::new());
}

#[tokio::test]
async fn media_uploads_are_bounded_by_the_account_quota() {
    let clock = Clock::manual(T0);
    let opts = StoreOptions { durability: Durability::Eventual, media_quota_bytes: 1000, ..StoreOptions::default() };
    let s = Store::open_temporary_with(opts, clock.clone()).expect("open");
    let a = s.register(registration(17)).await.expect("register");
    let b = s.register(registration(18)).await.expect("register");
    let upload = |owner: Ulid, size: i64, expires_at: i64| MediaObject {
        id: Ulid::new(),
        owner_id: owner,
        total_size: size,
        chunk_size: 65_536,
        chunk_count: 1,
        created_at: T0,
        expires_at,
        ..MediaObject::default()
    };
    let soon = T0 + 60_000;
    let later = T0 + 3_600_000;
    s.create_media(upload(a.id, 600, soon)).await.expect("first");
    assert_eq!(s.create_media(upload(a.id, 401, later)).await, Err(StoreError::QuotaExceeded));
    s.create_media(upload(a.id, 400, later)).await.expect("exactly at the quota");
    s.create_media(upload(b.id, 1000, later)).await.expect("another account");
    // An expired upload stops counting before the sweep removes it.
    clock.advance(Duration::from_secs(120));
    s.create_media(upload(a.id, 600, later)).await.expect("room freed by expiry");
    assert_eq!(s.create_media(upload(a.id, 1, later)).await, Err(StoreError::QuotaExceeded));
}

#[tokio::test]
async fn a_drained_mailbox_gives_its_space_back_on_restart() {
    let dir = tempfile::tempdir().expect("dir");
    let path = dir.path().join("c.redb");
    let clock = Clock::manual(T0);
    let opts = StoreOptions { compact_min_free_bytes: 1 << 20, ..StoreOptions::default() };
    let len = || std::fs::metadata(&path).expect("file").len();
    let (user, peak);
    {
        let s = Store::open(&path, opts, clock.clone()).expect("open");
        user = s.register(registration(21)).await.expect("register");
        for _ in 0..40 {
            s.enqueue((0..50).map(|_| sized(user.id, 1, 4_000)).collect()).await.expect("enqueue");
        }
        s.close().await.expect("close");
        drop(s);
        peak = len();
        let s = Store::open(&path, opts, clock.clone()).expect("reopen");
        assert_eq!(len(), peak, "a full mailbox has nothing to give back");
        loop {
            let ids: Vec<_> =
                s.pending(user.id, 1, 0, T0, 500).expect("pending").iter().map(|e| e.message_id).collect();
            if ids.is_empty() {
                break;
            }
            s.ack(user.id, 1, &ids).await.expect("ack");
        }
        s.close().await.expect("close");
    }
    assert!(peak > 8 << 20, "the burst grew the file to {peak} B");
    let s = Store::open(&path, opts, clock).expect("reopen");
    assert!(len() * 4 < peak, "{peak} B before, {} B after", len());
    assert_eq!(s.get_user(user.id).expect("user").id, user.id);
    s.enqueue(vec![envelope(user.id, 1, b"after")]).await.expect("enqueue");
    assert_eq!(s.pending(user.id, 1, 0, T0, 10).expect("pending").len(), 1);
}

/// A standby fed by a dump and the changes after it holds exactly the active store's rows.
#[tokio::test]
async fn a_replica_follows_every_change() {
    use aether_store::{AccountDeletion, Change, DeletionChannel, Position, Replica};
    fn drain(feed: &aether_store::Feed, replica: &Replica, mut pos: Position) -> Position {
        while let Some(c) = feed.after(pos).expect("still in the feed") {
            pos.seq += 1;
            let Change::Rows(ops) = c else { panic!("only rows here") };
            replica.apply(&ops, Some(pos)).unwrap();
        }
        pos
    }
    fn rows(s: &Store) -> Vec<Vec<u8>> {
        let feed = s.feed(1 << 20);
        let mut all = Vec::new();
        s.dump(&feed, |b| {
            all.push(b.to_vec());
            true
        })
        .unwrap();
        all
    }

    let clock = Clock::manual(1_800_000_000_000);
    let store = Store::open_temporary(clock.clone()).unwrap();
    let register = |n: u8| {
        let user = User { id: Ulid([n; 16]), phone_hash: Some(vec![n; 32]), ..Default::default() };
        let primary = Device { auth_key: vec![n; 32], registration_id: 1, ..Default::default() };
        let agreement = Some(IdentityAgreement { key: vec![n; 32], signature: vec![n; 64] });
        Registration { user, identity_key: vec![n; 32], identity_agreement: agreement, primary }
    };
    let letter = |to: u8, id: u8| Envelope {
        user_id: Ulid([to; 16]),
        device_id: 1,
        message_id: Ulid([id; 16]),
        payload: bytes::Bytes::from(vec![id; 300]),
        ..Default::default()
    };
    store.register(register(1)).await.unwrap();
    let feed = store.feed(1 << 20);
    store.register(register(2)).await.unwrap();

    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("replica.redb");
    let replica = Replica::open(&path).unwrap();
    assert_eq!(replica.position().unwrap(), None);
    let mut pos = store.dump(&feed, |b| replica.apply(&b, None).is_ok()).unwrap().unwrap();
    replica.apply(&[], Some(pos)).unwrap();

    // Puts, deletes, taken rows and range deletes.
    store.enqueue((1..=9).map(|i| letter(1, i)).collect()).await.unwrap();
    store.enqueue((1..=9).map(|i| letter(2, i)).collect()).await.unwrap();
    store.ack(Ulid([1; 16]), 1, &[Ulid([3; 16]), Ulid([4; 16])]).await.unwrap();
    store.set_username(Ulid([2; 16]), "eve").await.unwrap();
    store.set_username(Ulid([1; 16]), "ada").await.unwrap();
    pos = drain(&feed, &replica, pos);
    let gone = AccountDeletion { user_id: Ulid([2; 16]), channel: DeletionChannel::InApp, deleted_at: 5 };
    store.delete_account(gone).await.unwrap();
    pos = drain(&feed, &replica, pos);
    assert_eq!(replica.position().unwrap(), Some(pos));
    assert!(replica.apply(&[1, 0, 0, 0, 0, 9, 1], None).is_err(), "a torn change is refused");
    replica
        .apply(&[2, 0, 0, 0, 0, 11, b'r', b'e', b'p', b'l', b'i', b'c', b'a', b'_', b'p', b'o', b's'], None)
        .unwrap();
    drop(replica);

    let promoted = Store::open(&path, StoreOptions::default(), clock).unwrap();
    assert_eq!(rows(&promoted), rows(&store));

    // Too far behind, or another process's feed: start again.
    for i in 0..20u8 {
        store.enqueue(vec![Envelope { payload: vec![i; 100_000].into(), ..letter(1, 100 + i) }]).await.unwrap();
    }
    assert!(feed.after(pos).is_err());
    assert!(feed.after(Position { epoch: pos.epoch ^ 1, seq: 0 }).is_err());
}

#[tokio::test]
async fn history_transfer_is_bounded_per_account_and_frees_room() {
    let clock = Clock::manual(1_000_000);
    let opts = StoreOptions { history_quota_bytes: 100, ..StoreOptions::default() };
    let s = Store::open_temporary_with(opts, clock.clone()).unwrap();
    let u = s.register(registration(1)).await.unwrap().id;
    let (a, b) = (vec![1u8; 16], vec![2u8; 16]);
    let exp = clock.now_ms() + 1000;
    let put = |t: &Vec<u8>, i, n| s.put_history_chunk(u, t.clone(), i, vec![0; n], exp);
    put(&a, 0, 60).await.unwrap();
    assert_eq!(put(&b, 0, 41).await, Err(StoreError::QuotaExceeded));
    // Replacing a chunk counts only the difference.
    put(&a, 0, 100).await.unwrap();
    put(&a, 0, 60).await.unwrap();
    put(&b, 0, 40).await.unwrap();
    // Deleting a transfer and expiry both give the room back.
    s.delete_history(u, &a).await.unwrap();
    put(&b, 1, 60).await.unwrap();
    assert_eq!(put(&b, 2, 1).await, Err(StoreError::QuotaExceeded));
    assert_eq!(s.sweep(exp, 100).await.history, 2);
    s.put_history_chunk(u, a, 0, vec![0; 100], exp + 1000).await.unwrap();
}
