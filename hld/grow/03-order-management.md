# 3 — Order management system

Place a buy or sell and show it in order history immediately. The exchange is already there: this service sends the order and applies the exchange's updates. Prompt context: about **10M users**, and a round that rejected a design where history could not see an order still sitting in Kafka. GTT that waits for a price is question 4. Holdings math is question 2. This doc is the **order row**.

**60-min board:** requirements → numbers → diagram → history before the exchange answers → failures → 10× and alerts.

---

## Functional

- Place market or limit, buy or sell, for a symbol on an exchange (NSE or BSE) and a segment (equity or F&O).
- Cancel an open order. See status: accepted, open, partial, filled, rejected, cancelled, expired.
- Order history for the user, including an order that has **not** reached the exchange yet.
- One tap twice, or a timeout retry, creates **one** order.
- Buy blocks cash. Sell blocks quantity. A reject or a cancel releases what did not fill.
- Day orders die with the exchange session. The app shows expired. It does not leave them open overnight.

Out of scope: the trigger that fires a GTT (question 4), live prices (question 1), portfolio multiply (question 2), the payment gateway that added the cash (question 7). Mutual fund orders use the same "row first" rule, then a registrar, not the equity exchange.

## Non-functional

| | Choice |
|--|--|
| Accept latency | The **~10 ms** people quote is **our** accept: validate, block funds, commit the row, return. It is not the exchange ack and not the fill. Say that before drawing Kafka. |
| History | **Read your writes.** `GET /orders` hits Postgres. If the API returned an `order_id`, that row is already committed. |
| Exactly once toward the exchange | At-least-once delivery, **one** order, because the row and the `client_order_id` exist before the first send. A retry sends the same id. The exchange dedupes on it. |
| Consistency | The order row, the cash or qty block, and the outbox insert are **one transaction**. Kafka is after that commit. |
| Durability | An order is money. Postgres is the record. Kafka is the bus to the exchange adapter, to holdings, and to notifications. |

CAP: **CP for the order and the block.** A lost response after commit is fine (the client retries the same idempotency key and gets the same order). A committed order that never happened is not fine. A second order because the first send timed out is not fine.

---

## Back-of-envelope

| Input | Number | Why |
|--|--|--|
| Registered | 10M | Same scale as the other two |
| Users who place an order on a heavy day | **~1M** | Most DAU only look |
| Orders per such user | **~4** | Not every tap is a GTT |
| Orders that day | **~4M** | 1M × 4 |
| Average rate | **~170/s** | 4M across 6.5 market hours |
| Open spike | **~2,000–5,000/s** for a few minutes | A large share of the day lands at 9:15 |
| History reads | **Higher than writes** | Every place is followed by a history refresh, plus people pulling the list |
| Payload | ~1 KB per order row | 4M × 1 KB ≈ **4 GB/day** of new rows, before indexes. A user shard holds this easily |

5,000 commits/s of one user-row transaction is a **shard** problem, not a Kafka problem. Spread users across shards. The tighter cap is usually the **exchange session**: how many orders per second that connection will take. Extra orders wait in the outbox as `ACCEPTED`. The user already has the row.

10× users multiplies **your** commits and the history reads. It does not multiply how fast the exchange accepts. The queue between the row and the exchange grows. That queue is the outbox, not a topic placed in front of the database.

---

## APIs

**`POST /v1/orders`**

Header: `Idempotency-Key`. Body: `instrument` (`NSE:EQ:RELIANCE`), side, type (`MARKET` or `LIMIT`), qty, limit price if limit, product (`CNC` or `MIS`).

```text
200/202 { orderId, status: ACCEPTED, clientOrderId }
```

Returned only after the transaction commits. The phone can open history and see this id.

Same key and same body → same `orderId`, no second block. Same key and a different body → **409**. Missing key → reject. Do not invent a key on the server and hope the retry matches.

**`GET /v1/orders?cursor=`** and **`GET /v1/orders/{orderId}`**

Postgres only. Status, filled qty, average fill price, reject reason, exchange timestamp. No call to the exchange on this path. No read of Kafka.

**`POST /v1/orders/{orderId}/cancel`**

Sets cancel requested on the row. The adapter sends the cancel if the exchange already has the order. If the order is still `ACCEPTED` and not sent, the worker does not send it.

Mutual fund is the same POST with a product of MF. Status stays accepted until allotment. That hop is hours and a cut-off clock, not 10 ms. Do not pretend the registrar is the equity exchange.

---

## Architecture

```text
App
  │  POST /orders
  ▼
Order API  ── one transaction on the user shard ──►  Postgres
                 order row ACCEPTED                  orders
                 block cash or qty                   wallet / holdings
                 outbox row                          outbox
  │
  └── 202 to the app          (Kafka has not been touched yet)

Outbox relay
  │  after commit
  ▼
Kafka order.commands          key = client_order_id
  │
  ▼
Exchange adapter  ── one active session per exchange ──►  Exchange
  │  stores exchange_order_id, status OPEN or REJECTED
  ▼
Kafka exchange.reports        key = client_order_id
  │
  ▼
Order updater  →  Postgres status + release unused block
  │
  ▼
Kafka order.events            key = user_id
  ├── holdings consumer (question 2)
  └── notification consumer (question 6)
```

```mermaid
flowchart LR
  APP[App] --> API[Order API]
  API --> PG[(Postgres user shard)]
  PG --> OB[Outbox relay]
  OB --> KC[[order.commands]]
  KC --> EXA[Exchange adapter]
  EXA --> EX[Exchange]
  EX --> EXA
  EXA --> KR[[exchange.reports]]
  KR --> UP[Order updater]
  UP --> PG
  UP --> KE[[order.events]]
  KE --> H[Holdings]
  KE --> N[Notifications]
```

**Where Kafka is not**

Kafka does not sit between the app and the order row. That was the failure mode in the drill: the user opens history while the message is still in the topic, and the database does not have the order yet. The fix is not a second write to Redis beside the produce. The fix is to **commit the row first** and let history read the row.

**Outbox, not a dual write**

The insert and the outbox row commit together. The relay publishes `order.commands` and then marks the outbox sent. Two failure orders:

- Crash before publish. The row is `ACCEPTED`. History shows it. The relay retries. Nothing is lost and nothing is doubled, because there is only one `client_order_id`.
- Publish succeeded, marking the outbox failed. The relay publishes again. The adapter treats the same `client_order_id` as the order it already sent.

Redis is not in this path. A Lua script around Redis streams does not make the money row atomic with the bus. Postgres already did.

**Exchange adapter**

One active connection per exchange session. It sends `client_order_id`, which we stored on the row before the call. A timed-out HTTP is not a new order. Status becomes `SUBMIT_UNKNOWN` until a report or a poll by that same id returns. Poll is the reconciliation when the ack never comes. It is not a second place.

---

## Data

| Store | What | Key |
|--|--|--|
| Postgres `orders` | user, instrument, side, type, qty, filled_qty, limit, status, `client_order_id`, `idempotency_key`, exchange_order_id | Shard **`user_id`**. Unique `(user_id, idempotency_key)`. Unique `client_order_id` |
| Postgres wallet / holdings | blocked cash, blocked qty, on the **same user shard** so the block and the order commit together | `user_id` |
| Postgres `outbox` | unpublished commands | Polled by the relay. Same transaction as the order |
| Postgres `fills` | each exchange fill id applied once | Unique `exchange_fill_id` |
| Kafka `order.commands` | "send this client_order_id" | After commit only |
| Kafka `exchange.reports` | ack, fill, reject, cancel, expire | Adapter is the only producer |
| Kafka `order.events` | fact for holdings and notifications | Not the history API |

Status machine:

```text
ACCEPTED → OPEN → PARTIAL → FILLED
    │         │        │
    │         │        └─► CANCELLED (remainder released)
    │         └─► CANCELLED | REJECTED | EXPIRED
    └─► CANCELLED (never sent) | REJECTED
```

`ACCEPTED` means "we have it, the exchange might not." History shows that word. It does not show a spinner that waits for Kafka.

Day end: the exchange drops day orders. The report sets `EXPIRED` and releases the leftover block. We do not scan Redis and place them again tomorrow. An order that must outlive the session is a GTT row in question 4, and it was never this day order.

---

## Consistency

- **History.** The moment `POST` returns, `GET /v1/orders/{id}` on the primary returns the row. A replica read can be behind for a few milliseconds. History immediately after place goes to the **primary**, or the client displays the `POST` body it already has until the list catches up.
- **Idempotency.** The unique key is the lock. Two retries serialize on that insert. The loser reads the winner's row and returns it.
- **Block.** Cash or qty moves in the same transaction as `ACCEPTED`. A crash after commit cannot leave an order with no block, or a block with no order.
- **Fills.** `exchange_fill_id` unique. A redelivered report does not add qty twice and does not double-release the block. Partial fill reduces the block by the filled amount only.
- **Unknown submit.** No ack is not a reject. Do not release the block and do not send a new id. Reconcile.
- **Order of reports.** Same `client_order_id` is the Kafka key, so fills for one order stay in one partition. A fill for a cancelled remainder is ignored if the row is already terminal.
- **User shard.** Wallet, holdings block, and orders for one user sit on one shard. Two devices placing at once take the user row lock in turn. They do not deadlock across shards.

---

## Bottlenecks

| # | Where it breaks | What you do |
|--|--|--|
| 1 | Exchange session orders/s | Keep accepting into Postgres. Drain the outbox at the session's rate. The user sees `ACCEPTED`, then `OPEN` |
| 2 | One Postgres primary for all users | Shard by `user_id`. A user's orders and their wallet move together |
| 3 | Hot lock on one user mashing buy | Their orders queue on that row. Other users are unaffected |
| 4 | History `GET` on the primary at the open | Index `(user_id, created_at)`. The list is one user's page, not a scan of the day. A replica can serve older pages |
| 5 | Kafka in front of the API "to absorb load" | That absorbs load by hiding the order. Take the commit on the API. Kafka absorbs the **exchange** being slower than the users |
| 6 | Sync notification inside `POST` | `POST` returns after the commit. `order.events` feeds question 6. A slow push must not fail the order |

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **App times out, row committed** | They retry | Same idempotency key returns the same `orderId`. One block |
| **Outbox relay down** | Status stays `ACCEPTED` | Alert on outbox age. No second row. When the relay returns it sends the same `client_order_id` |
| **Adapter sent, ack lost** | `SUBMIT_UNKNOWN`, not a new order | Poll the exchange by `client_order_id`. Then `OPEN` or `REJECTED` |
| **Exchange reject** | `REJECTED` plus reason | Release the full block. One report applied once |
| **Partial fill, then cancel** | Filled qty stays, remainder cancelled | Release only the unfilled block. Holdings consumer sees one fill event |
| **Duplicate fill report** | Nothing changes | `exchange_fill_id` already applied |
| **Day-end drop** | `EXPIRED` | Release leftover block. Do not re-place in a cron |
| **Wrong exchange on the instrument** | Would show a BSE fill on an NSE order | `client_order_id` is tied to `NSE:EQ:…`. The adapter for that session is the only sender |
| **User opens history "while it is in Kafka"** | They see `ACCEPTED` | The row was written before the produce. Kafka lag does not hide it |
| **Publish to Kafka succeeded, a Redis history write failed** | This design does not do that write | History is the row. There is no second store to disagree |

**Single points of failure**

- The user-shard primary. Lose the shard, those users cannot place. Replicas are not written to for a new order. Fail the place rather than accept with no record.
- The exchange session. One active adapter. A standby connects only after the active one is fenced, so two sessions do not send the same order twice. The `client_order_id` is still the backstop.

---

## Spike and scale

**9:15** is a burst of `POST`s, then a burst of history `GET`s, then a burst of exchange reports as those orders fill.

- API pods scale on accept QPS. Each request is one short transaction.
- Outbox depth is the gauge of "accepted but not at the exchange." It is allowed to be non-zero at the open. It is not allowed to grow all morning.
- Do not add API pods in the hope the exchange will go faster. The adapter stays at the session limit.
- Fills update one row and emit `order.events`. Question 2's consumer applies qty. This service does not recompute the portfolio.

**10× orders:** more user shards, same state machine. The exchange limit binds first. Users wait in `ACCEPTED`. That is an honest status, not a hidden Kafka message.

**100×** still writes the row in the request. You add shards and you add exchange sessions only if the broker actually has them. You do not put Redis in front of history to survive the dual-write problem. That problem is gone.

Mutual fund allotment at night is a separate, slow consumer on the same row. It does not change the equity open.

---

## Drill-downs

**The interviewer asks for Kafka before the order service, to absorb concurrent users.** Kafka can sit **after** the commit, on the way to the exchange. If it sits before the row, history is a lie until a consumer runs. Load is absorbed by user shards and by leaving status at `ACCEPTED` when the exchange is the slow one.

**"We update the order database only after the trade."** Then history cannot show pending, and a crash after the exchange ack loses the only proof. The row exists from the accept. Trades **update** it.

**"The order is still in Kafka and the user wants history."** `GET` does not read the topic. If this case exists, the design is wrong. Walk the `POST` transaction again.

**"Write Redis and Kafka, and if one fails use the outbox. Or use Redis streams and Lua so it is atomic."** The atomic pair is the order row and the outbox row in Postgres. A Lua script atomic with Redis is not atomic with the money. Skip the Redis history.

**Where does 10 ms stop?** At the `202`. Measure p99 of the transaction. The exchange round trip is not in that number. Neither is the fill.

**Retry without a second order.** `Idempotency-Key` for the client's retry. `client_order_id` for the adapter's retry. Two different keys, same idea.

**Ack never comes.** `SUBMIT_UNKNOWN`, keep the block, poll by `client_order_id`, alert if it stays unknown.

**Multi-exchange and segment.** The instrument id carries exchange and segment. F&O blocks margin, not just cash. The state machine does not change. A second adapter process owns the F&O session.

**Cancel vs fill race.** Both reports are keyed by `client_order_id`. The updater locks the order row. A fill that arrives after a full cancel is rejected if the exchange fill id was not already applied. If the fill is real, the row follows the exchange: filled qty wins, cancel applies only to the rest.

**Notifications.** Do not call the notification service inside `POST`. Publish `order.events` after the status change. Question 6 sends the push. A failed push does not roll back the order.

**Monitoring**

- p99 of `POST` (the 10 ms budget).
- Outbox age and depth. This is "not at the exchange yet."
- Count of `SUBMIT_UNKNOWN` older than a few seconds.
- Exchange reject rate, by session.
- Fill-consumer lag. This is "portfolio qty is behind the order screen."
- Day-end: open day orders still `OPEN` after the session drop should be zero.

---

## One-pass script

1. 10M users, ~4M orders on a heavy day, a few thousand places per second at 9:15. The exchange will not take all of them at once.
2. `POST` commits the order, the block, and the outbox, then returns `ACCEPTED`. History reads that row. Kafka is next, not first.
3. The adapter sends one `client_order_id`. Retries and lost acks do not create a second order. No ack → `SUBMIT_UNKNOWN` → poll.
4. Fills update the same row once. Leftover block is released on cancel, reject, or day-end expire.
5. 10× adds user shards. It does not add a Redis write beside Kafka. The outbox is how the bus stays tied to the row.
6. Alerts: accept p99, outbox age, unknown submits, fill lag.
