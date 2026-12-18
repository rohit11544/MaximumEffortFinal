# 14 — Chat

One-to-one and groups. The message is stored before anyone is told. Online users get it on the socket, including across gateways. Offline users get it when they connect, from Postgres. A push only wakes the phone. Delivered and read are per recipient. A group of 500 is a fan-out of pointers, not 500 copies of the text.

**60-min board:** two gateways → store then socket → inbox and receipts → gap fill with `afterSeq`.

---

## Functional

- Send a message in a 1:1 chat or a group.
- History, in order, including after a reconnect or a new phone.
- Delivered and read, per person. The sender can be offline when the receipt happens.
- A group member who is offline still has the message when they open the app.
- Two devices for one user both see the message. Read on one shows on the other.
- Inbox list (preview, unread) and last seen.
- A background push when the app is closed. The text still comes from sync.

Out of scope: a feed (question 13), end-to-end encryption, media upload. Push-provider failover is question 6. The inbox does not depend on the push arriving.

## Non-functional

| | Choice |
|--|--|
| Durability | Postgres is the message. The socket is a hint |
| Order | Per conversation. A `seq` assigned at insert. Not a global order across chats |
| Send retry | Client message id, unique per conversation. The second insert returns the first message |
| Online path | Redis maps user → gateway ids. A few ids, not the message body |
| Group of 500 | One row for the body. One receipt row per member. 500 is small enough to fan out on send |

CAP: **the message row is CP.** A receipt can be a second late. Losing the only copy because the recipient was offline is not acceptable.

---

## Back-of-envelope

| Input | Number | Why |
|--|--|--|
| Users | **100M** | Same class of product as the feed |
| Concurrent sockets | **~5M** peak | Gateways, about 25k connections each, about **200** pods |
| Messages | **~50k/s** peak | A short text is under 1 KB |
| A heavy conversation | Tens of messages a second | One partition, one `seq` stream |
| Group | **500** members | 500 receipt rows and 500 gateway lookups. Not 500 body copies |
| History page | **~50** messages | A cursor on `seq` |

50k inserts/s is a shard of conversations, not one Postgres primary. The hot key is a single busy conversation, and that one is ordered on purpose so it stays on one partition.

10× users is more gateway pods and more conversation shards. A group does not become a celebrity feed. If they ask for a million-member channel, that is question 13, not this fan-out.

---

## APIs

**WebSocket `wss://chat/v1`**

Connect authenticates and registers this device on a gateway.

Client → server: `send { conversationId, clientMessageId, body }`, `read { conversationId, seq }`, `sync { conversationId, afterSeq }`.

Server → client: `message`, `delivered`, `read`, and `ack { clientMessageId, seq }`.

**`POST /v1/conversations/{id}/messages`**

Same write as the socket, for a client that cannot hold one. Same `client_message_id` rule.

**`GET /v1/conversations/{id}/messages?afterSeq=`**

Postgres, in `seq` order. Reconnect, a new phone, or a gap (saw 5 then 7 → `afterSeq=5`). The socket is not the only copy.

**Inbox list**

Reads `user_inbox`: last preview, unread, last seq. Not a scan of every message.

**`POST /v1/conversations`** and member add/remove.

A 1:1 conversation id is the two user ids in a fixed order, so two devices cannot create two rooms for the same pair.

---

## Architecture

```text
Connect
  sticky load balancer → a gateway
  Redis presence:{userId} TTL, and user → gateway ids (one per device)

Send
  gateway → message service
  Postgres, shard by conversation_id
    insert message (seq, body, client_message_id)
    unique (conversation_id, client_message_id)
    one receipt per other member, status STORED
    update user_inbox (preview, unread, last_seq) per member
  ack the sender with seq

Live fan-out. User A is on Gateway 1. User B is on Gateway 2.

  When User B connected, Gateway 2 wrote Redis gate:{userB} = "Gateway 2".
  Gateway 2 is also listening only to a Redis channel named after itself, "Gateway 2".
  The socket itself stays in Gateway 2's memory. Redis does not have it.

  User A sends "hi".
  Gateway 1 hands it to the message service.
  The message service saves the row in Postgres and acks User A with the seq.
  It then reads gate:{userB}. It does not publish to Gateway 1 and wait to see who answers.
  The value is "Gateway 2", so it publishes one frame, the seq and the text, on the channel named "Gateway 2".
  Gateway 2 is the only listener on that channel, so it receives the frame and writes it on User B's socket.
  If the value is "Gateway 1", User B's socket is already on the sender's gateway. The message service tells Gateway 1 to write that socket. There is no publish, because the read already named Gateway 1.
  If gate:{userB} is empty, User B is offline. Nobody is published to. The row is already in Postgres.
  A dropped frame is not stored in Redis. User B loads the row later with afterSeq.
  After the socket write, the receipt moves from STORED to DELIVERED.

Offline
  no gateway
  message is already in Postgres
  push (question 6) only wakes the phone
  the body is not stored in the push queue
  on open: sync afterSeq from Postgres

Read
  receipt → READ
  if the sender is online, pub/sub the receipt to their gateways
  if not, it is already in Postgres for their next sync
```

```mermaid
flowchart LR
  A[User A] --> GW1[Gateway 1]
  B[User B] --> GW2[Gateway 2]
  GW2 -->|on connect, gate userB = Gateway 2| MAP[(Redis gate user to gateway)]
  GW1 -->|send| MSG[Message service]
  MSG --> PG[(Postgres message)]
  MSG -->|read gate userB| MAP
  MSG -->|publish on channel Gateway 2| GW2
  GW2 --> B
```

Postgres is the transcript, the receipts, and the inbox preview. Redis is presence, which gateway holds the socket, and the pub/sub hop between gateways. The message text does not live in Kafka or in a per-user offline queue. The table plus `seq` is the offline store. A dropped pub/sub frame is repaired by `afterSeq`.

**Group of 500**

One body. 500 receipt rows. 500 inbox updates. 500 routing lookups. Members on gateway 2 get the frame via pub/sub. That is a normal write. It is not the celebrity path from question 13.

---

## Data

| Store | What | Key |
|--|--|--|
| Postgres `messages` | conversation, `seq`, sender, body, `client_message_id` | Shard by **`conversation_id`**. Unique `(conversation_id, client_message_id)`. `seq` monotonic per conversation |
| Postgres `receipts` | message, user, `STORED` / `DELIVERED` / `READ` | Unique `(message_id, user_id)`. Not a single status on the message |
| Postgres `members` | conversation, user | The fan-out list |
| Postgres `user_inbox` | per user: conversation, last preview, unread, last seq | The chat list. Not a scan of messages |
| Redis `gate:{userId}` | gateway ids for live devices | TTL heartbeat. A dead gateway expires |
| Redis `presence:{userId}` | online and last seen | TTL. Offline means no live fan-out |
| Redis pub/sub | frame from message service to the recipient's gateway | Not durable. Missed frame → `afterSeq` |

---

## Consistency

- **Retry.** The same `client_message_id` inserts once. The ack returns the original `seq`. The recipient is not given two bubbles.
- **Order.** `seq` is assigned in the insert on that conversation's shard. The client sorts by `seq`, not by when the socket frame arrived. A gap (5 then 7) calls `afterSeq=5`. There is no global order across chats.
- **Offline.** `STORED` until `sync`. The push only wakes the app. The text comes from Postgres.
- **Read while the sender is offline.** The receipt row is `READ` immediately. The sender learns on reconnect via `sync` of receipts, or when their gateway gets the receipt event. The receipt is not dropped because the sender has no socket.
- **Two devices.** Both gateway ids are in Redis. Delivery pushes to both. Read on one updates the receipt for the **user**, and the other device gets a read event so the badge clears.
- **Delivered twice.** The receipt update is `STORED → DELIVERED` only. The second push does not create a second message. The client also dedupes on `seq`.

---

## Bottlenecks

| # | Where it breaks | What you do |
|--|--|--|
| 1 | Socket count | More gateway pods. Redis only tracks which pod |
| 2 | One hot conversation | One shard, ordered. That is the ceiling for that room. Other rooms are other shards |
| 3 | Group send | 500 receipt inserts in one transaction is fine. The body is one row. Do not copy the text 500 times |
| 4 | History on reconnect | `WHERE conversation_id = ? AND seq > ?` with a limit. The index is that pair |
| 5 | Pub/sub drop | The frame is gone. `afterSeq` still returns the row. Redis is not the transcript |

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **Send retried** | One message | Unique `client_message_id` |
| **Recipient offline** | Message is there later | Row is `STORED`. `sync(afterSeq)` on connect |
| **Gateway dies** | Socket drops | Client reconnects, registers the new gateway, syncs from the last `seq` |
| **Delivery worker runs twice** | One bubble | Same message id. Receipt update matches 0 rows the second time if already `DELIVERED` |
| **Sender offline, someone reads** | Receipt appears when they return | Receipt row is already `READ` |
| **Two phones** | Both get it. Read clears both badges | Two gateway ids. One receipt per user |
| **Group of 500, 400 offline** | 100 get a socket frame. 400 sync later | Same 500 receipt rows |
| **Out-of-order socket frames** | Still the right order on screen | Sort by `seq` |

**Single points of failure**

- The conversation shard. No `seq` without that commit. The client retries the same `client_message_id`.
- A gateway. Stateless aside from sockets. Redis heartbeats drop it.

---

## Spike and scale

The spike is **connections and small messages**, not a single fan-out of millions.

- Gateways scale on socket count.
- Message inserts scale on conversation shards.
- A group of 500 is one transaction of receipt and inbox rows. Socket writes happen after the ack, through the gateway that already holds the user or through pub/sub.
- 10× users adds pods and shards. A million-person channel stops being this design. Point at the feed: store once, pull on read, do not push to every member on the send path.

---

## Drill-downs

**Group of 500.** One body, 500 receipts, fan-out of the message id to whoever is online. Offline members are already covered by the row.

**Same message delivered twice.** `client_message_id` on the insert. `seq` on the client. Receipt transition only moves forward.

**Read receipt, sender offline.** Write `READ` now. The sender's sync or their next session receives it. Do not require their socket to accept the receipt.

**Ordering.** One `seq` per conversation, assigned in Postgres. The client sorts by that. A hole (5 then 7) is `afterSeq=5`. Pub/sub does not have to stay ordered, because sync does.

**Two devices.** Redis set of gateway ids. Push to all. Read state is per user, then echoed to the other device.

**Why not Kafka for the text?** The message table is already the durable log, with `seq`. Pub/sub only hops between gateways. A per-user Kafka queue would be a second copy of history. Delivery retries are optional. The default catch-up is `afterSeq`.

**Monitoring**

- Insert p99. This is send latency before fan-out.
- Store-to-socket lag for users Redis says are online.
- Receipts stuck in `STORED` for users Redis says are online. Delivery is missing them.
- Sync QPS after a gateway deploy. Reconnect storm.
- Duplicate `client_message_id` conflicts. A high rate means clients are retrying. The guard should hold.

---

## One-pass script

1. Insert the message, the receipts, and the inbox preview, then ack `seq`.
2. Redis says which gateways are live. The same gateway writes the socket. Another gateway gets the frame on pub/sub. Offline users `sync` Postgres. A push only wakes them.
3. A retry with the same client message id returns the original `seq`. A gap in `seq` is the same sync.
4. Delivered and read are per recipient. A read sticks even if the sender is offline. The other device catches up.
5. One conversation has one order. A group of 500 is this same path. A million-member room is a feed, not a chat fan-out.
