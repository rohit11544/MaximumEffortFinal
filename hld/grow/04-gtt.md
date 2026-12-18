# 4 — GTT / smart orders

Good Till **Triggered**. The user says "when RELIANCE crosses ₹2,500, sell 10." The exchange never sees that rule. The exchange only accepts **day** orders, and it drops them at the close. A GTT that lived only as a day order would die at 3:30. So the rule sits in **our** Postgres until the price crosses, then question 3 places **one** child order.

This is not "remember the order id in Redis and cron it back onto the exchange tomorrow." That design drops the rule if Redis dies, and it sends an order the user did not want yet. A market buy GTT is not "buy at the open every day until it fills."

The price feed and the order service already exist. This doc is the rule and the one-time fire.

**60-min board:** requirements → numbers → diagram → fire once → cancel versus trigger → 10× and alerts.

---

## Functional

- Create a GTT: instrument, side, qty, trigger price, direction (`UP` or `DOWN`), and the child order (limit or market, limit price if limit).
- It is `ACTIVE` immediately. It is not on the exchange.
- It survives the close, the weekend, and a deploy. Default life is up to a year (`expires_at`), then `EXPIRED`.
- When a tick crosses the trigger, place **one** child order through the question 3 path. Status becomes `TRIGGERED`. It does not arm again if that child is rejected.
- Cancel while `ACTIVE`. Modify is a cancel plus a new id, unless they ask for an in-place edit.
- The user can list active GTTs and see the child order id after the fire.

Out of scope: the exchange session, the portfolio multiply, the push text. OCO (target and stop, one fill cancels the other) is the same row-lock idea on two rows. Say that only if they ask.

## Non-functional

| | Choice |
|--|--|
| Durability | The rule is a Postgres row. Redis is not the book of GTTs. |
| Fire once | `UPDATE … WHERE status = ACTIVE` changes one row. A second tick, a second consumer, or a replay updates **zero** rows. |
| When it fires | On the **raw** tick from `md.ticks`, not on the 500 ms phone frame. The phone can skip a print. The matcher cannot. |
| Child order | Same guarantees as question 3. Idempotency key = `gtt_id`. A retry does not place a second child. |
| Latency | "Next tick after the cross," plus the question 3 accept. Not the 10 ms exchange budget. The exchange is not involved until the child exists. |

CAP: **CP for the rule and the reservation.** Missing a trigger because two pods both thought the other fired is the bug. Firing a few hundred milliseconds late is acceptable. Firing twice is not.

---

## Back-of-envelope

Use the numbers from the round that asked this, and separate **creates** from the **live book**.

| Input | Number | Why |
|--|--|--|
| New GTTs on a heavy day | **~1M** | Their assumption: a slice of the day's orders are GTT |
| Create rate | **~12/s** average, a few hundred/s at the open | 1M across the day. Easy for Postgres |
| How long a rule lives | Hours to **a year** | So the live book is not 1M. If a rule lives ~30 days, the book is **~30M ACTIVE** |
| Ticks | **~15k/s** peak, same as question 1 | The matcher does not see a new feed |
| Hot name | **~100k** ACTIVE rules on RELIANCE | The failure mode is "scan 100k rows on every tick" |

Creates are not the bottleneck. **Evaluation** is.

Do not, on each tick, `SELECT * FROM gtt WHERE symbol = RELIANCE AND status = ACTIVE`. At 10 ticks/s that is 1M row reads/s for one symbol.

Keep, in the matcher process that owns that symbol, a **sorted index by trigger price**:

- `UP` rules (fire when LTP ≥ trigger): sorted by trigger. A tick moves the price from 2490 to 2502. Fire the slice whose trigger is in (2490, 2502].
- `DOWN` rules: the mirror.

A quiet tick that does not cross any stored trigger does **zero** database writes. A cross of 50 rules does 50 conditional updates, then 50 child orders into question 3. That burst is an order spike, and question 3 already queues it as `ACCEPTED`.

10× more GTTs makes the in-memory index bigger and the cross-burst bigger. It does not create a new tick pipe. 10× ticks is question 1's ingest problem. This consumer group just lags, and lag here means a late trigger. Alert on it.

---

## APIs

**`POST /v1/gtt`**

Header: `Idempotency-Key` (Groww's `reference_id` is this). Body: instrument, side, qty, `triggerPrice`, `triggerDirection`, child `orderType`, child `limitPrice` if limit, product.

```text
202 { gttId, status: ACTIVE, expiresAt }
```

Same key and same body returns the same `gttId`. The exchange is not called.

**`DELETE /v1/gtt/{gttId}`**

Only from `ACTIVE`. Returns `CANCELLED` or a conflict if the fire won the race.

**`GET /v1/gtt`** and **`GET /v1/gtt/{gttId}`**

Postgres. After the fire, the response includes `childOrderId`. History of the child is question 3.

There is no "replay my GTT at 9:15" API.

---

## Architecture

```text
POST /v1/gtt  or DELETE
  one transaction on the user shard
    gtt row ACTIVE, or CANCELLED
    reserve cash (buy) or qty (sell), tagged with gtt_id
    outbox row for gtt.updated
    202

gtt.updated  (key = symbol, same partition count as md.ticks)
  same matcher thread that owns that symbol
        insert or remove one node in the UP or DOWN tree
        if the last applied price already crossed this trigger, fire now

md.ticks  (question 1, key = symbol, every tick)
  consumer group "gtt-matcher"     different group from the quote writer and the fan-out
        in memory: UP tree and DOWN tree, trigger → gtt id + user id
        on cross:
            UPDATE gtt SET TRIGGERED WHERE id = ? AND status = ACTIVE
            if 1 row:
                move the reservation onto a child order (question 3 transaction)
                idempotency key = gtt_id
            if 0 rows:
                stop
        commit this tick's offset only after those transactions return
```

```mermaid
flowchart LR
  APP[App] --> API[GTT API]
  API --> PG[(Postgres GTT plus reservation)]
  PG --> UPD[[gtt.updated]]
  UPD --> M[gtt-matcher]
  TICKS[[md.ticks]] --> M
  PG --> M
  M --> PG
  M --> ORD[Question 3 place]
  ORD --> EX[Exchange]
```

**Why the matcher reads `md.ticks`**

The phone feed coalesces to one price per 500 ms and can drop a print that punched through the trigger and came back. The matcher needs every tick, in symbol order, which is what the partition key already gives. It does not subscribe to the WebSocket.

**Why the reservation is taken at create**

A stop-loss that finds "you already sold the shares" at the moment of the crash is a broken stop. The buy-side GTT that finds an empty wallet at the trigger is the same bug. Block when the rule is accepted. Tag the block with `gtt_id`.

When the fire wins, **one transaction** on the user shard:

- `ACTIVE → TRIGGERED`, set `child_order_id`
- move that block from "GTT hold" to "order hold" (do not block a second time)
- insert the question 3 order row and its outbox

The child then follows the exchange path in question 3. This service does not open an exchange session.

**Rejected shape**

Redis set of order ids. On any exchange update, remove the id. At the close, a cron places whatever is left. That confuses a day order with a trigger, loses the book if Redis restarts, and can re-place a market order every morning. The cron is not in this design. Expiry is a timestamp on the row, and a job that releases the block when `expires_at` passes and the status is still `ACTIVE`.

---

## Data

| Store | What | Key |
|--|--|--|
| Postgres `gtt_orders` | user, instrument, side, qty, trigger, direction, child type, child limit, status, `expires_at`, `child_order_id`, idempotency key | Shard by **`user_id`** for create, cancel, and the fire transaction (the reservation lives there). A non-unique index `(symbol, status)` speeds `WHERE symbol = ? AND status = 'ACTIVE'`. Thousands of RELIANCE rows can all be `ACTIVE`. Unique `(user_id, idempotency_key)` is the separate rule that stops a double create |
| Wallet / holdings block | same user shard, tagged `gtt_id` | Released on cancel, expire, or moved on fire |
| Matcher memory | UP tree and DOWN tree for symbols in this Kafka partition. Node is trigger, `gtt_id`, `user_id` | Built on the first tick from Postgres. Creates and cancels after that arrive on `gtt.updated`. Not the source of truth |
| `md.ticks` | already exists | Same consumer group as `gtt.updated`. Key is the symbol on both, same partition count, so one process owns the symbol |
| `gtt.updated` | create, cancel, expire | Outbox after the GTT commit. Key = symbol |

Status:

```text
ACTIVE → TRIGGERED → (child follows question 3)
   │
   ├─► CANCELLED
   └─► EXPIRED
```

`TRIGGERED` is terminal for this rule even if the child is later `REJECTED`. The user places a new GTT if they still want one. Auto re-arm double-fires after a reject that was actually a late fill.

---

## Consistency

- **Once.** The fire is `UPDATE … WHERE status = ACTIVE`. The row count is the lock. Two matchers, a replayed tick, and a retry all lose if the first update committed.
- **Crash after `TRIGGERED` but before the child row.** A reconciler selects `TRIGGERED AND child_order_id IS NULL` and runs the same child insert. Idempotency key `gtt_id` makes the second attempt the same order.
- **Cancel versus fire.** Both are conditional updates on the same row. One commits. If cancel commits, the tick updates 0 rows and places nothing. If fire commits, cancel returns conflict and the child is already in question 3. Do not cancel the child implicitly. The user can cancel the child through question 3.
- **Gap.** Last tick 100, this tick 90, trigger 95 `DOWN`. The range (90, 100] contains 95. Fire. You do not need the print at 95. You need the two ticks in order, which the symbol partition gives.
- **Tick older than the last one applied for that symbol.** Drop it, same `exTs` rule as question 1. A late tick must not fire a rule the newer price has already left behind. Compare against the last `exTs` the matcher applied, not against wall clock.
- **Reservation.** Create, cancel, expire, and fire all change the block in the same transaction as the status change. No path leaves `ACTIVE` with no block, or a block whose GTT is `CANCELLED`.
- **Child fill** does not come back here. Question 3 emits `order.events`. Question 2 updates qty. The GTT row stays `TRIGGERED`.

---

## Bottlenecks

| # | Where it breaks | What you do |
|--|--|--|
| 1 | SQL scan of every ACTIVE rule on every tick | In-memory sorted triggers per symbol. Disk only on a cross, a create, or a reload |
| 2 | One symbol, one Kafka partition, one matcher thread | Correct, and the ceiling. A hot symbol's GTT evaluation is single-threaded on purpose so triggers stay ordered. 100k **comparisons** against a sorted index are cheap. 100k **row updates** happen only when the price runs through them |
| 3 | A price runs through 10k triggers at once | 10k child orders into question 3. They commit as `ACCEPTED` and drain through the exchange session. This service's job is to emit each child once, not to outrun the exchange |
| 4 | Matcher deploy | Consumer lag. Triggers are late, not lost. On start, reload ACTIVE from Postgres, then resume the topic from the committed offset. Do not fire from a stale in-memory map built yesterday |
| 5 | Reload of 30M rows into one process | Each matcher loads only the symbols in **its** partitions. 32 partitions → each holds a slice. Still large. Load per symbol lazily on the first tick, and keep the sorted index after that |

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **Two consumers, one tick** | One child | One `UPDATE` wins. The other gets 0 rows |
| **Tick replayed after the fire** | Nothing new | Status is not `ACTIVE` |
| **Cancel and the cross in the same millisecond** | Either `CANCELLED` or a child, never both | Single conditional update |
| **Process dies after `TRIGGERED`, no child** | Rule shows triggered, order appears on retry | Reconciler places the child with idempotency key `gtt_id` |
| **Child rejected by the exchange** | Child `REJECTED`, GTT stays `TRIGGERED`, block released by question 3 | No automatic second fire |
| **Redis of triggers wiped** | | Nothing, if Redis is not the book. If a cache was used, rebuild from Postgres. The row was always there |
| **Matcher lag at 9:15** | Trigger late by the lag | Alert on consumer lag. Do not skip ahead and drop ticks. A skipped tick is a missed cross |
| **Price punches through and back inside one phone frame** | Phone may show only the end price | Matcher saw both ticks on `md.ticks` and fired |
| **User creates the same GTT twice** | One row | Idempotency key |
| **Expires during the day** | `EXPIRED`, block released | The expiry job also uses `WHERE status = ACTIVE`. A fire that won first is left alone |
| **Day-end exchange cancel** | The GTT is unchanged | It was never sent. The child, if it was sent today and did not fill, expires in question 3. The rule does not get placed again by a cron |

**Single points of failure**

- The user-shard primary, same as question 3. No GTT commit if that shard is down.
- The matcher for a partition. A second instance in the same consumer group only takes over after the first drops its partitions. Two active matchers on the same symbol are still safe because of the conditional update, but they are not the steady state. Lag and a double-fire attempt are the symptoms. The update stops the double fire.

---

## Spike and scale

The open is a create spike and a tick spike together.

- Creates are user-shard transactions. A few hundred per second is not the design limit.
- The matcher stays on the raw topic. If it falls behind, triggers are late. Scale by partitions **only** if you also shard symbols the same way. Do not add a second consumer to the same symbol.
- A fast market that runs through a crowd of stop-losses is an order storm into question 3. Show it as a queue of `ACCEPTED` children, not as 10k synchronous exchange calls inside the matcher.

**10× ACTIVE rules:** more memory per matcher, lazy load per symbol, same fire SQL. The cross still updates one row per rule.

**10× ticks:** question 1's ingest. This group alerts on lag. Firing late is visible. Firing twice is the outage.

A year-end expiry of a large book is a batch `ACTIVE → EXPIRED` by `expires_at`, shard by user, releasing blocks. It is not the 9:15 path.

---

## Drill-downs

**"At the end of the day the exchange drops orders, so a cron re-places every GTT id we kept in Redis."** That makes a day order look like a trigger, and Redis is not durable enough for "must not be dropped." The rule is a Postgres row that was never sent. The exchange drop does not apply to it. The child, once sent, is a day order and dies at the close like any other. The rule does not come back in the morning unless it is still `ACTIVE` because it has not triggered.

**Two consumers see the same tick.** Conditional update. Winner places the child. Loser stops. Idempotency key `gtt_id` covers the winner crashing mid-place.

**User cancels while the trigger fires.** Same `WHERE status = ACTIVE`. One of them gets 1 row. If the child exists, cancel the child through question 3 if they still want out.

**Price gaps through the trigger.** Fire if the trigger sits between the previous tick and this tick, inclusive of this tick. You do not wait for a trade at the exact trigger price.

**Older tick after a newer one.** Ignore it. Otherwise a delayed print fires a stop the market has already left.

**Why not evaluate on the WebSocket fan-out?** That stream is coalesced and only goes to gateways with subscribers. A GTT must fire even when nobody is watching the symbol.

**OCO.** Two rows, one group id. The fire transaction sets one to `TRIGGERED` and the sibling to `CANCELLED` in the same commit. The sibling's block is released. Do not build it until they ask.

**Notification.** After `TRIGGERED`, `order.events` (or the child order's events) is enough. Do not call the notification service inside the matcher. Question 6 sends "your GTT was placed."

**Monitoring**

- Matcher consumer lag, per partition. This is "triggers are late."
- Count of `TRIGGERED` with `child_order_id` null, older than a few seconds. The reconciler is behind.
- Fire rate per symbol. A vertical line here is a stop-loss cascade into question 3.
- Create p99, cancel conflicts (the race), expiry job lag.
- Reservation that does not match an `ACTIVE` or in-flight child. That is a block leak.

---

## One-pass script

1. GTT is a rule in Postgres, not an exchange order. Day-end drop does not delete it. Redis-and-cron is the design that loses the rule.
2. About 1M creates on a heavy day. The live book is larger because rules sit until they trigger or expire. Evaluate from an in-memory index, not a table scan per tick.
3. The matcher is a consumer group on `md.ticks`. On a cross, `UPDATE … WHERE ACTIVE` once, move the reservation, place one child with idempotency key `gtt_id`.
4. Cancel, expire, and a second consumer all lose if that update already committed. A crash before the child row is a reconciler, not a second GTT.
5. A gap still fires. A coalesced phone frame is not an input. A late tick is ignored.
6. Alerts: matcher lag, triggered-without-child, fire-rate spike.
