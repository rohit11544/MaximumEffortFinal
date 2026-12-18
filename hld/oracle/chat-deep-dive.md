# Chat

Presence is a TTL key in Redis, pub/sub only routes to the gateway, and the gateway holds the socket map. Messages and the per-user inbox live in Postgres. A reconnect sends one `user_seq` and catches up with one range scan.

```mermaid
flowchart LR
  B[User B] --> GW2[Gateway 2]
  GW2 -->|socket map in memory| B
  GW2 -->|SUBSCRIBE gw:2| RS[[Redis pub/sub]]
  GW2 -->|SET presence:B EX 60| RP[(Redis presence)]
  A[User A] -->|1 message_id| GW1[Gateway 1]
  GW1 -->|2| MSG[Message service]
  MSG -->|3 messages, inbox, receipts| PG[(Postgres)]
  MSG -->|4 ack SENT| A
  MSG -->|5 GET presence:B| RP
  MSG -->|6 PUBLISH gw:2| RS
  RS --> GW2
  B -->|7 device ack, receipt| MSG
  MSG -->|8 no presence| OB[Outbox]
  OB --> W[Worker]
  W -->|9 FCM nudge| FCM[FCM]
```

## What lives where

| Thing | Where | Persistent? | Purpose |
|--|--|--|--|
| userId → socket | In the gateway’s memory | No (lost on gateway crash) | Write bytes to the right WebSocket |
| Presence: `presence:{userId} = gw:2`, TTL 60s | Redis (a plain key-value, not pub/sub) | No (ephemeral) | Which gateway holds B right now |
| Pub/sub channels: `gw:1`, `gw:2` | Redis, but it stores nothing | No | A pipe: `PUBLISH` to `gw:2` reaches whoever is subscribed to `gw:2` |
| Messages, inbox, receipts | DB | Yes | Source of truth |

## One-to-one: A sends to B

A’s gateway → message service. The request carries a client-generated `message_id` for idempotency.

One DB transaction:

- Assign `conv_seq` for this conversation (`last_seq+1`).
- `INSERT messages(conversation_id, conv_seq, message_id UNIQUE, ...)`.
- `INSERT` inbox rows (one for B, one for A’s other devices if you like), each with its own `user_seq`.
- Ack A with status `SENT` (the DB has it, so it’s safe).

Deliver: the message service does `GET presence:B` in Redis.

- Found `gw:2`: `PUBLISH gw:2 {msg}`. Redis pushes it to Gateway-2. The gateway looks in its local map for B’s socket and writes. B’s app acks, and the receipts table is updated. Status is pushed back to A.
- Not found (B is offline): put a push event in the outbox (written in the transaction above, or right after). A worker sends the FCM nudge.

The message stays in B’s inbox either way, until B has synced it.

## Reconnect

B has 50 chats, was offline for a day, and last synced up to `user_seq = 1200` (the client saved this).

```text
user_seq | conversation_id | message_id
  1201   |   chat-with-A   |  m91
  1202   |   group-7       |  m92
  1203   |   chat-with-C   |  m93
```

B’s app opens a WebSocket and sends `last_user_seq = 1200`.

Server: `SELECT ... FROM inbox WHERE user_id=B AND user_seq > 1200 ORDER BY user_seq LIMIT 200` (one partition range scan, not a whole-DB scan).

It fetches the message bodies by id and streams them down.

B’s app saves each message, and sends an ack with the highest `user_seq` it processed. Only now does the client’s cursor move to 1203.

If there are more than 200 rows, repeat. When the result is empty, B is caught up and live delivery takes over.

If the connection drops midway, the cursor did not advance, so the client asks again and dedupes by `message_id`.

## The two counters

`conv_seq` belongs to one conversation. A↔B is 1, 2, 3, and a group has its own 1, 2, 3. The client orders that chat by `conv_seq`. A gap inside the chat, 41 then 43, fetches 42 with `WHERE conversation_id = ? AND conv_seq > ?`.

`user_seq` belongs to one user’s inbox and runs across every chat that user is in. Reconnect sends that one cursor. The server does not take a cursor per conversation and query every shard.

## Redis down, groups, outbox

Gateways reconnect to Redis with backoff, `SUBSCRIBE gw:{id}` again, and rewrite `presence:{userId}` from the sockets still in memory. Frames published during the outage are gone. Each gateway tells its connected clients to sync, and the client also sends `last_user_seq`. The sender already has `SENT` because the commit finished.

A group under about 1000 members gets one inbox row per member, then a presence lookup per member. Offline members get the FCM nudge. A huge channel writes the message once, and members pull it by `conv_seq` when they open that chat.

The outbox row is only the FCM nudge, and the payload has no message body. The worker claims it with `FOR UPDATE SKIP LOCKED`. If the worker dies, the row is still there and another worker sends it. Consumers are idempotent on `message_id`. If presence said online and the publish was lost, B never acks; a retry checks presence again and sends the nudge. The app also syncs on open.

`conversations(conversation_id, last_seq)`, `messages(conversation_id, conv_seq, message_id, sender_id, body)`, `inbox(user_id, user_seq, conversation_id, message_id)`, `receipts(message_id, user_id, state)`. Primary key `(conversation_id, conv_seq)`. Unique `(conversation_id, message_id)`. Inbox primary key `(user_id, user_seq)`. Receipt primary key `(message_id, user_id)`. Receipt moves `SENT → DELIVERED → READ`, and only if the new rank is higher. Shard messages by `conversation_id`. Shard the inbox by `user_id`.
