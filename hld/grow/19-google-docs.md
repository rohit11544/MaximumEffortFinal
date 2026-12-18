# 19 — Google Docs

Several people edit one document at the same time. A keystroke is an operation, appended to a log and given a server revision. The other editors apply that operation. The file in object storage is a snapshot taken in the background so the next open is short. It is not the save button, and it does not wait until the room is empty.

Cursors are presence. They are not operations in the text log. Comments are rows anchored to a range. They are not characters in the document.

**60-min board:** one room per document → transform concurrent ops → ack only after the append → reconnect from the last revision → snapshot plus the tail.

---

## Functional

- Create a document. Open it if the ACL allows.
- Edit in real time. Two people can change the same word, and both changes survive.
- A dropped connection resumes from the last revision the server acked.
- An edit made while offline is submitted on reconnect and merged into the head.
- See other people's cursors.
- Comment on a range without inserting that comment into the text.
- Restore an older revision by appending a new operation, so later edits stay in the history.

Out of scope: PDF export, the full text-layout engine, suggesting mode. Export renders whatever the latest snapshot plus tail already is. Presence and comments stay beside the text log.

## Non-functional

| | Choice |
|--|--|
| Order | One **server revision** per document, assigned when the op is appended. Clients apply in that order |
| Concurrent edits | **OT.** An op names the revision it was typed against. If the head has moved, the server transforms it against the gap, then appends |
| Durability | The ack is sent after the op-log insert commits. A crash after the ack still has the op |
| Catch-up | `after_revision`, same idea as chat's `afterSeq` |
| Retry | Unique `(doc_id, client_id, client_op_id)`. The retry returns the original revision |
| Snapshot | Every **~500** revisions, or a few minutes. Open reads the snapshot, then the ops after it |
| Presence | Redis, capped around **10 updates/s** per cursor. Not written to the op log |
| Room | One writer for that document. Other nodes receive the committed op on Redis pub/sub |

CAP: **the op log is CP.** A revision, once acked, is the history. Presence is allowed to be stale or missing. A pub/sub frame can disappear, because the client fills the gap from the log.

---

## Back-of-envelope

Scale is the number of active documents. One document stays a single sequence.

| Input | Number | Why |
|--|--|--|
| Editors on a busy doc | **tens**, room sized for a **few hundred** | Each op is still one append |
| Ops | A few dozen per second on that doc | A person types well under **10** characters a second. A paste is one op |
| Ack | After the insert. Aim under **~200 ms** | The editor is waiting on this round trip |
| Op size | Tens of bytes for a character, more for a paste | The log is small next to the snapshot |
| Snapshot | Every **~500** revisions | Open applies the tail, not the whole life of the document |
| Presence | **~10/s** per cursor | 50 cursors is about **500** messages a second, and none of them are rows |
| Documents | Millions, mostly idle | An idle doc is a snapshot pointer and a quiet shard |

10× editors on one document makes fan-out and the single append the ceiling. 10× documents adds shards. It does not split one document's revision counter.

---

## APIs

**`POST /v1/docs`**

Creates the row, revision 0, owner in the ACL.

**`GET /v1/docs/{id}`**

ACL check. Returns the latest revision, the snapshot key, and whether this user can edit or only view.

**`GET /v1/docs/{id}/snapshot`** and **`GET /v1/docs/{id}/ops?after_revision=`**

The snapshot is the document at revision N. The ops are N+1 through the head, in order. The client applies them and is caught up.

**WebSocket**

- `JOIN { docId, afterRevision }` — the tail the client is missing, then live ops.
- `OP { clientOpId, baseRevision, op }` — insert or delete. Ack is `{ clientOpId, serverRevision, transformedOp }`.
- `PRESENCE { cursor, selection }` — not acked as a revision.
- Leave is only a disconnect. Nothing is flushed because the op is already in the log.

A viewer socket can join and cannot append.

---

## Architecture

```text
JOIN
  ACL on the document row
  load snapshot at revision N
  read op_log where revision > max(N, client afterRevision)
  client applies that tail
  register the socket
  Redis: this user → gateway, for this doc

OP
  editor ACL
  if this client_op_id is already in the log → return that server revision
  if base_revision < head → transform the op against each revision after the base
  append in one transaction on the doc shard:
    server_revision = head + 1
    unique (doc_id, server_revision)
    unique (doc_id, client_id, client_op_id)
  ack the sender with the revision and the op as it was actually stored
  Redis pub/sub the committed op to every gateway that has this document open

Two writers during a failover
  both try to append the next revision
  one unique insert wins
  the loser reloads the head, transforms again, and retries

Presence
  Redis, short TTL, throttle about 10/s
  a dropped presence frame is not replayed

Snapshot worker
  every ~500 revisions
  replay the tail onto the previous snapshot
  PUT snapshots/{docId}/rev_N
  store the pointer on the document row
  the op log is already the save
  a failed snapshot retries
  open simply replays a longer tail until the new pointer exists

Restore
  build the text at the chosen revision from a snapshot plus ops
  append a new op that sets the document to that text
  history after the old point stays in the log
```

```mermaid
flowchart LR
  A[Editor A] --> GW1[Gateway 1]
  B[Editor B] --> GW2[Gateway 2]
  GW1 -->|op| DOC[Doc writer]
  DOC --> PG[(Postgres op log)]
  DOC -->|committed op| R[(Redis channel for this doc)]
  R --> GW2
  GW2 --> B
  PG --> SNAP[Snapshot worker]
  SNAP --> S3[(Object snapshot)]
```

Postgres is the op log, the ACL, and the snapshot pointer. Object storage is the compacted document. Redis carries presence and the hop to other gateways. The text does not live in Kafka. A missed broadcast is repaired with `after_revision`, the same way a missed chat frame is repaired with `afterSeq`.

---

## Data

| Store | What | Key |
|--|--|--|
| Postgres `documents` | owner, ACL, `latest_revision`, snapshot key and snapshot revision | One row per doc. The revision counter moves in the same transaction as the append |
| Postgres `op_log` | `doc_id`, `server_revision`, client, `client_op_id`, base revision, op | Append-only. Unique `(doc_id, server_revision)` and `(doc_id, client_id, client_op_id)`. Shard by **`doc_id`** |
| Postgres `comments` | doc, author, anchor revision, range, body | Not an op in the text log |
| Object storage | `snapshots/{docId}/rev_N` | The document at N. Open reads this, then the log after N |
| Redis pub/sub | committed op to gateways in the room | Not durable |
| Redis presence | doc, user, cursor | TTL. Throttled |

```text
type → base revision 5 → head is 5 → append as 6 → ack → broadcast
type → base revision 5 → head is 6 → transform against 6 → append as 7 → ack
retry the same client_op_id → return 7, no second row
open → snapshot at N → apply N+1 .. head
```

---

## Consistency

- **Ack.** The client hears a revision only after the insert commits. A gateway crash after that still leaves the row. The client that missed the ack retries the same `client_op_id` and gets the same revision.
- **One sequence.** Revisions increase by one on that document. A gap on the socket (saw 6, then 8) fetches `after_revision=6`.
- **Two inserts, one index.** The op that got the earlier revision keeps its index. The later op is shifted by the length of that insert. Both characters are in the document. The server's order is the order on screen.
- **Offline queue.** The client sends queued ops in order. Each names the revision it was built against. The server transforms across the gap and acks. The client sends the next queued op after that ack, so the rest of the queue is based on the new head.
- **View only.** The ACL rejects the append. The socket still receives broadcasts.
- **Presence.** A cursor update does not take a revision and is not transformed against text. Under load, extra cursor frames are dropped.
- **Comments.** A comment row points at an anchor revision and a range. Editing the text does not insert the comment into the character stream. The anchor can be marked stale when the range is deleted. The body of the document is unchanged.
- **Snapshot.** Readers can use a snapshot that is behind the head, because they then apply the log. A compaction crash does not lose edits that were already acked.
- **Restore.** A new revision whose payload is the old text. `latest_revision` moves forward. The ops in between remain for history.

---

## Bottlenecks

| # | Where it breaks | What you do |
|--|--|--|
| 1 | One hot document | One shard, one revision at a time. That is the ceiling for that doc. Other documents are other shards |
| 2 | Fan-out in a large room | Pub/sub of a small op. Presence is throttled so cursors are not the same traffic as text |
| 3 | Open of a long-lived doc | Snapshot plus a short tail. Without the snapshot, open replays from revision 0 |
| 4 | A large paste | Still one op and one revision. The snapshot worker picks it up later |

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **Ack lost** | The character stays, once | Same `client_op_id` returns the original revision |
| **Two people type in the same place** | Both characters, server order | Transform, then one append each |
| **Gateway dies** | Socket drops | Rejoin with `after_revision`. A new node loads the head from the log and becomes the writer |
| **Pub/sub drop** | A beat of silence | The revision gap triggers a fetch of the missing ops |
| **Snapshot worker down** | Open is slower | Replay a longer tail. New edits still append |
| **Offline for an hour** | Their typing shows up after reconnect | Each queued op is transformed against the head and appended |
| **Viewer sends an op** | Rejected | ACL. No row |

**Single points of failure**

- The document shard. No revision without that insert. The client retries the same op id.
- The room writer. Stateless aside from sockets and a cached head. The log is the head. Reconnect rebuilds it.
- Object storage. Snapshots pause. The op log still opens the document.

---

## Spike and scale

A spike is many documents active at once, or one document with a crowded room. The first adds shards. The second is one append stream and a fan-out of small messages.

10× documents does not change the rule for a single doc: one order, ack after the insert, snapshot so open stays short. Presence stays out of that log so a busy room of cursors cannot fill the history.

---

## Drill-downs

**Two users, the same word.** The text is `cat`, revision 5. Both insert at index 1. The first append is revision 6, insert `X`, text `cXat`. The second op still says base 5, so it is transformed against revision 6: its index moves from 1 to 2. Revision 7 inserts `Y`. The text is `cXYat`. Neither insert replaces the other.

**Reconnect.** The client stores the last acked revision and any op that has no ack. Join asks for everything after that revision. Ops that carry the client's own `client_op_id` clear the pending queue. Anything still pending is submitted again.

**Offline, then merge.** The queue goes up in order. The server transforms each op against the revisions it missed. The client waits for the ack before sending the next local op, so that next op is based on the transformed head.

**Snapshot vs the full log.** The log is every accepted edit. The snapshot is the document at revision N, rewritten every few hundred revisions, so open does not replay years of ops. Compaction can lag or fail. Catch-up from an older snapshot is correct. Waiting until the last user leaves to write the file would lose everything still only in memory.

**Comment vs the body.** A comment is a row with an anchor. It is broadcast as its own message if people should see it appear, and it is not fed through the insert/delete transform. The text log stays insert and delete.

**OT and CRDT.** The path above is OT: one server order, transform the late op, both edits remain. A CRDT puts a mergeable op in this same log and still uses the revision as the catch-up cursor. The merge function is what changes. Name that if they push on peers that were offline for a long time. The ack, the log, the snapshot, and the cursors stay as they are.

**Monitoring**

- Op ack p99. This is the typing latency.
- Reconnects that ask for a long tail. Snapshots are too rare, or clients are staying offline.
- Snapshot revision versus `latest_revision`. A growing gap means compaction is behind.
- Unique conflicts on `client_op_id`. Retries are happening, and they should return the old revision.
- Presence messages dropped by the throttle. Expected under a crowded room. Text ack p99 should not follow that drop.

---

## One-pass script

1. One document, one revision counter. A keystroke is an op appended to Postgres, and the ack waits for that commit.
2. If two people typed against the same revision, transform the later op. Both edits stay. The server order is the order in the log.
3. Reconnect and a socket gap use `after_revision`. The same client op id cannot append twice.
4. Cursors are presence in Redis. Comments are anchored rows. Neither is a character in the text.
5. A snapshot every few hundred revisions makes open short. The log is already the save. Leaving the room does not flush anything.
