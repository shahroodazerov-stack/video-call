# Standby and failover

Two boxes run the same binary. One is the **active** gateway; the other is a **standby** that holds a live copy of its
database, blobs and secrets, and takes over when an operator says so.

## Why this shape

| Option | Why not |
|---|---|
| Move to a replicated database (PostgreSQL, FoundationDB) | Undoes the one-process design and its cost per phone; three or more machines to run. |
| Block replication (DRBD) | Loses nothing, but needs a kernel module that many hosted machines do not allow, and cannot be tested in CI. |
| Ship snapshots more often | Every copy is the whole database; the loss window stays minutes. |
| **Ship each commit** (chosen) | Every write already goes through one writer thread, so one hook sees every change. |

## How it works

- The writer records the puts and deletes of each committed batch in a memory buffer (64 MiB). The standby holds one
  HTTPS request open to the active gateway and receives them in commit order, usually within milliseconds.
- On first contact, or after falling further behind than the buffer, the standby gets the whole database from one read
  snapshot, into a side file that replaces its copy only when complete. Writers are never blocked. A restart of the
  active gateway also causes a full copy, because the buffer is in memory.
- Blob changes travel in the same stream as names; the standby fetches the files. On every connect it compares the
  complete list, so nothing missed while disconnected stays missed.
- The standby answers `/healthz` with 200, `/readyz` with 503 and everything else with 404. A load balancer or DNS
  service that checks `/readyz` therefore sends phones to whichever box is active.

**What a failover can lose.** Replication is asynchronous: a message is confirmed to its sender once it is on the active
box's disk. If that box is destroyed, whatever it confirmed in the last moments (normally under a second) and had not
sent yet is gone. A crash or a reboot alone loses nothing: the box comes back with everything it confirmed.

**Who decides.** Without a witness, an operator (or their monitoring) runs `aether-server promote`. With two boxes,
neither can tell "the other is dead" from "the link between us is down", and guessing wrong gives two active gateways that
each accept messages the other never sees.

**Automatic takeover** (optional) adds a third, independent **witness**: a very small box running the same binary with
`AETHER_ROLE=witness`. It holds no data, only which gateway may be active.

- The active gateway renews a lease with the witness every 3 s. If it reaches neither the witness nor the standby for
  10 s, it stops serving and exits.
- The standby takes over when it has lost the active gateway, has not been asked anything by it for 15 s, holds a copy
  that was current in the last 45 s, and the witness has not heard from the active gateway for 20 s. Takeover needs
  about 20–25 s.
- A gateway that starts while it has neither the lease nor a standby answering waits instead of serving.
- The witness being down changes nothing while the two gateways see each other; no takeover happens until it is back.
- A planned stop of the active gateway longer than 20 s also makes the standby take over. To upgrade, upgrade the standby
  first, then let the takeover happen.
- A standby that had not been following recently is never promoted by itself; `promote` still does it.

**Coming back.** Each promotion has a higher *term*. An active gateway asks its peer at start and every 15 s; if the peer
is active with a higher term, it steps down: it exits, restarts as the standby and copies the new active box. Its old
database is kept as `aether.redb.diverged`, in case the last messages are worth recovering by hand.

## Set-up

On both boxes, with the same `AETHER_REPLICATION_SECRET` (`openssl rand -base64 32`):

| Variable | |
|---|---|
| `AETHER_REPLICATION_SECRET` | Standard base64, at least 32 bytes. **It opens the whole database: treat it like the data itself.** |
| `AETHER_REPLICATION_PEER` | The other box's own address, such as `https://b.chat.example`. It must reach that box whichever one is active. |
| `AETHER_REPLICATION_CA` | Optional PEM file of the certificate to trust, when the peer's is not from a public authority. |
| `AETHER_ROLE` | `standby` on the second box. Read only until the first role change; then `<data dir>/role` decides. |
| `AETHER_WITNESS` | Optional, on both gateways: the witness's own address, such as `https://w.chat.example`. |

The witness box needs only `AETHER_ROLE=witness`, the same `AETHER_REPLICATION_SECRET`, `AETHER_DATA_DIR`,
`AETHER_HTTP_ADDR` and a certificate. Put it in a different place from both gateways (another provider or site): a
witness beside one of them fails together with it.

The TLS certificate must cover each box's own name as well as the public one. Secrets kept in the data directory are
copied; secrets set through the environment must be the same on both boxes. Both must run the same version: upgrade the
standby first, then the active one. A standby refuses to start on a data directory that holds a gateway's database.

## Taking over

```bash
aether-server promote      # on the standby, as root, with the service's settings loaded
```

It waits for the standby to become active (seconds), then prints the result. Move the public DNS name or address unless
something watching `/readyz` does. For a planned switch, stop the active gateway first: nothing is lost.

Watch `aether_replication_followers` on the active box (0 = no standby attached) and, on the standby,
`aether_replication_connected` and `aether_replication_last_frame_seconds`.

## What was checked

`a_standby_takes_over_with_everything` runs on every push. On two processes of the release binary: after 40,000 messages
and `kill -9` of the active one, `promote` took 0.5 s, the new active gateway had every message row and passed
`cmd/smoke`; the old one came back as its standby. Promoting while the old one was still running made it exit after 10 s.
**During those seconds (at most about 15) both accept messages**, and what the old one accepts then stays only in
`aether.redb.diverged`. Stop the old gateway first whenever it can be reached.

`a_witness_lets_the_standby_replace_a_dead_gateway` runs on every push, and so does `scripts/failover-drill.sh`: three
processes of the release binary, `kill -9` of the active one, the standby serving `cmd/smoke` about 21 s later, and the
old one returning as its standby. All on one machine: real network faults between separate machines are not tested.
