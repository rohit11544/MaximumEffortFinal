# Google Docs

The op log is the document. The ack waits for that insert. Object storage is a snapshot so the next open is short.

```mermaid
flowchart LR
  C[Client] -->|1 WS op, base_rev, client_op_id| GW[Gateway]
  GW -->|2 owner of doc_id| DOC[Doc SVC]
  DOC -->|3 transform, insert head+1| PG[(Postgres)]
  DOC -->|4 ack rev| C
  DOC -->|5 publish rev and op| R[[Redis doc:id]]
  R --> OGW[Gateways on that channel]
  OGW -->|6 apply in rev order| OC[Other clients]
  PG -->|7 about 200 ops or idle 30s| W[Compaction worker]
  W -->|8 doc/id/rev| S3[(Object storage)]
  S3 --> CDN[CDN]
  CDN -->|9 open snapshot| C
  PG -->|10 ops after snapshot_rev| C
```

1. Open reads the doc row and checks who can view, comment, or edit. The client loads the immutable snapshot `doc/{doc_id}/{snapshot_rev}` from the CDN, fetches ops with `rev` above that, and joins the socket at `head_rev`. The gateway subscribes to `doc:{id}` when its first local socket joins and unsubscribes when the last one leaves. A viewer receives ops and cannot append. Cursors sit in Redis with a short TTL.
2. The client applies the keystroke locally and keeps a pending queue. It sends one op at a time: `op`, `base_rev`, `client_id`, `client_op_id`. The gateway forwards it to the Doc SVC that owns `hash(doc_id)`.
3. That process transforms the op against every revision after `base_rev`, then inserts `rev = head + 1` in the same transaction. The ack is the assigned rev and the op as stored, and it leaves only after the commit. The same `(doc_id, client_id, client_op_id)` returns that rev again.
4. The committed op is published on `doc:{id}`. Each subscribed gateway writes it to its local sockets. Clients apply in rev order and hold a gap. A missing rev is loaded from the op log, which is also the reconnect path.
5. The append that pushes `head_rev - snapshot_rev` to about 200, or about 30 seconds idle, emits a compaction event keyed by `doc_id`. The worker loads the last snapshot, applies the tail, writes `doc/{doc_id}/{rev}`, then moves `snapshot_rev`. A slow sweep catches a missed event. Writing the same rev again is safe. Ops older than the snapshot can be archived, and kept when the history is required.

`docs(doc_id, head_rev, snapshot_rev, snapshot_key, owner_id, permission)`, `ops(doc_id, rev, client_id, client_op_id, op, ts)`. Primary key `(doc_id, rev)`. Unique `(doc_id, client_id, client_op_id)`. Shard by `doc_id`.

## Deep dive

1. Concurrent edits are operational transform, in the Doc SVC process. The text is `cat` at revision 5, and both users insert one character at index 1. The first append is revision 6, insert `X`, so the text is `cXat`. The second op still says base 5, so its index moves from 1 to 2 against revision 6. Revision 7 inserts `Y`. The text is `cXYat`. A CRDT is the alternative when peers stay offline for a long time: same log and revision cursor, a merge function instead of the server transform.
2. One Doc SVC sequences a document, routed by `hash(doc_id)`. Two owners during failover both try the next rev. The primary key lets one insert commit. The loser reloads the head, transforms again, and retries. If that process dies, the next owner reads the head from Postgres.
3. The client transforms an incoming remote op against its pending local ops. It sends the next queued op only after the ack, so the rest of the queue sits on the new head. Offline ops go up on reconnect with the `base_rev` they were typed against, one at a time. A resent `client_op_id` does not append a second row.
4. Every pushed op carries its rev. A client that applied 6 and then sees 8 fetches `after_rev = 6`. A crash after the commit and before the Redis publish leaves the row, and the gap fetch returns it. A dead gateway is a reconnect from `last_rev`. Redis down, the client polls the op log by rev.
5. The CDN object is that snapshot revision, so open is the object plus the tail. The room is capped at about 100 editors. A person produces a few ops a second, batched about every 50–100 ms. One gateway holds about 100k sockets. Writes for a document stay in its home region.
