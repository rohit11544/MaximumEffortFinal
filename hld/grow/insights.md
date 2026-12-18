# HLD insights

Question titles are the ones from the walkthrough. Bodies are the short form.

---

# 01 — real time stock price feed

1. **Subscribe.** App opens `wss://feed/v1/stream` and sends `subscribe {["RELIANCE", "ZOMATO"]}`.
2. **Snapshot.** Server sends the full block immediately. Reliance LTP 2500, O 2480, H 2510, L 2470, V 1M. Zomato LTP 260, O 255, H 265, L 254, V 5M. Screen renders before any new trade.
3. **Coalesce window (0–500 ms).** 100 ms Reliance 2501, held. 200 ms Zomato 261, held. 400 ms Reliance 2502, overwrites 2501.
4. **Batch at 500 ms.** One message: `[{RELIANCE: 2502}, {ZOMATO: 261}]`.
5. **Loop.** Timer resets. Next window starts.

A price replaced inside the window never reaches the phone. The frame has the latest value only.

---

# 02 — Portfolio / holdings dashboard

## The Formula in Action

At 9:15 the app pulls two layers and multiplies on the phone.

- **Redis:** you own **10** shares of Reliance.
- **Gateway RAM:** Reliance live price is **₹2,450**.
- **App UI:** `10 × ₹2,450 = ₹24,500`.

The server stores the 10. It does not store ₹24,500.

## Q) why send the live price in api if app subscribe to the symbol for live pirce?

The GET is the first paint. The socket is what moves the number after that.

### 1. Eliminating the "Flash of Zero" (The Blind Window)

1. 0 ms: `GET /v1/portfolio`.
2. 50 ms: response. App knows qty = 10.
3. 55 ms: app subscribes to RELIANCE on the socket.
4. 200 ms: socket is up.
5. 450 ms: first live tick.

Without a price on the GET, those ~400 ms are a spinner or ₹0. The cached price in the HTTP response makes the first frame complete.

### 2. Handling Quiet Stocks (The No-Tick Problem)

A thin stock may trade once in 10 minutes. At night and on weekends nothing trades, so the socket stays silent. Without the last price on the GET, that line stays empty until the next trade.

- **GET:** frozen complete picture, screen renders in one round trip.
- **WebSocket:** takes over after that and moves the numbers.

## Q) why what happens when the quantity changes?

The open screen is holding qty = 10. A fill or a split must replace that 10 before the next price tick multiplies.

**Phase 1: The Backend Update**

1. Fill, allotment, or corporate action updates Postgres `holdings` and the outbox in one commit.
2. Outbox worker publishes `holdings.updated`.
3. Cache writer overwrites Redis `portfolio:{userId}` with the new qty and average cost.

**Phase 2: The Proactive Push to the Client**

Same Kafka event, pushed to the online phone:

```json
{
  "type": "HOLDING_MUTATED",
  "instrumentId": "RELIANCE",
  "newQty": 15,
  "newAvgCost": 2410.00
}
```

**Phase 3: The Client-Side Hot Swap**

1. App replaces local qty 10 → 15 and the average cost.
2. New symbol: subscribe it on the price-feed socket.
3. Next tick uses the new qty: `15 × LTP`.

## Q) The Core Problem: Sharding by user_id?

Shards are split by user, not by symbol. Shard 1 has users 1–10,000. Shard 2 has 10,001–20,000.

Do not run this:

```sql
UPDATE holdings SET qty = qty * 2 WHERE symbol = 'RELIANCE';
```

No shard knows the others. A coordinator would broadcast that statement and every machine would scan for RELIANCE. That scatter-gather stalls the read path.

**Each Postgres shard consumes `corporate_action`.**

```text
[Corporate Action Event] -> "RELIANCE has a 1:2 Split"
              │
      ┌───────┴───────┐
      ▼               ▼
[Shard 1 Worker]  [Shard 2 Worker]
      │               │
  local rows      local rows
```

1. One Kafka event: `{"action": "SPLIT", "symbol": "RELIANCE", "ratio": 2}`.
2. Each shard has its own worker.
3. Shard 1 updates only RELIANCE rows on shard 1. Shard 2 does the same on its own disk, at the same time.

## Q) Optimistic Data Versioning - when Outbox published, cache writer down?

**Step 1: Where the Versions Live**

`portfolio_version` is one integer in two places, not a column on the holdings table.

1. **Postgres:** column on the user row, or a small `user_metadata` row.
2. **Redis:** `portfolio_version:{userId}`, next to the position list.

**Step 2: The Normal Path (The Happy Flow)**

1. You buy a stock.
2. One Postgres transaction: update qty, increment version 5 → 6, insert the outbox row.
3. Cache writer writes the position list and sets Redis version to 6.

The GET reads Redis only. Version 6 comes back from memory. No database query.

**Step 3: Handling the Failure (Cache Writer is Down)**

Postgres committed version 6. Cache writer crashed. Redis is still on 5. The phone saw FILLED and calls `GET /v1/portfolio`.

The phone carries the version. The API does not hit Postgres on every open.

1. Fill push to the phone: `{"status": "FILLED", "newExpectedVersion": 6}`.
2. Refresh: `GET /v1/portfolio?if_version_less_than=6`.
3. Redis version is 5. The phone asked for at least 6.
4. Mismatch. The cache is behind the fill.

**The Rebuild**

Only this request skips Redis and reads the Postgres primary. The response has the new qty. An async rebuild fixes Redis so the next GET is a cache hit again.

---

# 03 — Order management system

## Part 1: Explaining the Complete Architectural Flow

Three zones: API entry, Kafka, exchange connection.

### 1. The Entry Zone (The App & Order API)

Tap Buy → `POST /orders`. One Postgres transaction on that user's shard:

1. Insert `orders` row, status `ACCEPTED`.
2. Block the cash or the shares (buy ₹5,000 → that ₹5,000 cannot be spent again).
3. Insert a row in the `outbox` table.

Then `202 Accepted`. Kafka has not been touched. History already shows the order, because the row is in Postgres.

### 2. The Relay Zone (The Outbox & Kafka Commands)

**What is the Outbox, and why do we use it?**

- The outbox is a Postgres table. It is a waiting room, not a second database.
- The outbox relay is a worker that polls for rows not yet sent to Kafka.
- The API does not publish to Kafka itself. If Kafka accepted the message and then the database rolled back, an order would be on its way to the exchange for a user who has no row. The outbox row is in the **same** transaction, so the order and the message live or die together.

After the commit, the relay publishes `order.commands` and marks that outbox row sent.

### 3. The Execution Zone (Exchange Adapter & Reports)

The exchange adapter holds the live session to NSE or BSE.

1. It consumes `order.commands` and sends the order with our `client_order_id`.
2. The exchange answers: open on the book, or filled.
3. The adapter publishes those answers to `exchange.reports`.
4. The order updater writes the new status on the Postgres row (`ACCEPTED` → `OPEN` or `FILLED`) and releases leftover blocked cash if the fill was cheaper or the order was cancelled.
5. The updater publishes `order.events`. Portfolio (question 2) and notifications listen there.

## Part 2: Clarifying Specific Questions

### 1. What are the uses of the three Kafka topics?

- **`order.commands`:** to-do list for the adapter. "This row is committed. Send it to NSE/BSE."
- **`exchange.reports`:** incoming feed. "The exchange acknowledged, rejected, or executed."
- **`order.events`:** broadcast of facts to the rest of the company. Portfolio updates the position cache. Notifications ping the phone.

### 2. What is the Postgres fills table?

A fill carries an `exchange_fill_id`. 100 shares can arrive as 40 from one seller and 60 from another. Each batch has its own id.

The `fills` table stores those ids. If Kafka delivers the same report twice, the updater sees `exchange_fill_id` 12345 already stored and skips it. Quantity does not double.

## Part 3: Deep Dive into Consistency & Bottleneck Rules

### 1. Consistency: "Unknown submit. No ack is not a reject. Do not release the block and do not send a new id. Reconcile."

The adapter sends the order. At that millisecond the link to the exchange is cut. We do not know if the exchange got it. Status is `SUBMIT_UNKNOWN`.

- Do not treat that as a reject. Releasing the block, then getting the fill 5 seconds later, means the user bought stock with cash the wallet already gave back.
- Keep the block. Do not mint a new order id. Poll: "Did you receive `client_order_id` 999?" until the answer is yes or no.

### 2. Consistency: "Order of reports... fills for one order stay in one partition. A fill for a cancelled remainder is ignored if the row is already terminal."

Messages with the same key stay in one partition and are processed in arrival order. Key = `client_order_id`, so `OPEN` for that order is handled before `FILLED`.

You cancel a partial. The row becomes `CANCELLED`, which is terminal. A late packet says "one more fill." The updater sees the terminal row and drops that fill. The order does not move backward.

### 3. Bottleneck: "History GET on the primary at the open. Index (user_id, created_at)... A replica can serve older pages"

At 9:15 everyone opens order history at once.

**The Index Fix: `(user_id, created_at)`**

Without the index, Postgres would scan the company's orders. The composite index is a pre-sorted cheat sheet:

1. Grouped by `user_id`. User 12345's rows sit together.
2. Inside that user, sorted by `created_at`.

```text
User: 12345 | 2026-10-31 09:15:02 -> row #9048
User: 12345 | 2026-10-31 09:15:00 -> row #1104
User: 12346 | 2026-10-31 09:15:01 -> row #4412
```

The lookup seeks `user_id = 12345` and takes the latest few rows. It does not read other users. That is a B-tree seek, milliseconds, however many other orders are being written.

**The Replica Fix**

"Orders from three months ago" does not need the primary. That page goes to a read replica. The primary stays on live 9:15 writes. The page right after `POST` still uses the primary, or the `202` body the phone already has, because a replica can be a few milliseconds behind.

---

# 04 — GTT / smart orders

## Part 1: Non-Functional Architecture & Logic

### 1. "Durability: The rule is a Postgres row. Redis is not the book of GTTs."

A GTT can stay active for a year, and it blocks cash or shares. Redis is not the master. A crash, a restart, or an eviction would delete the stop-loss. Postgres is the source of truth. Redis is not used to track GTT state.

### 2. "Fire once: UPDATE … WHERE status = ACTIVE changes one row. A second tick, a second consumer, or a replay updates zero rows."

```sql
UPDATE gtt_orders SET status = 'TRIGGERED' WHERE id = 12345 AND status = 'ACTIVE';
```

Postgres returns how many rows changed.

- First tick: the row is `ACTIVE`. Update returns **1**. Place the child.
- Second matcher, duplicate tick, or replay: status is already `TRIGGERED`. The `WHERE` misses. Update returns **0**. Place nothing.

The row is the lock.

### 3. The "Rejected Shape" (What the design avoids and why)

- **The bad way:** active ids in a Redis set. Remove an id when the exchange updates. At 3:30 a cron re-places whatever is left, next morning.
- **Why it breaks:** Redis dies overnight and the book is gone. A market order re-placed at 9:15 fills at the open, even if the price is nowhere near the trigger.
- **This system:** no morning cron. The row has `expires_at`. If it is still `ACTIVE` when that time passes, a job expires it and releases the block.

### 4. "Matcher memory: Rebuilt from Postgres on start. Not the source of truth"

Checking Postgres on every tick is too slow, so the matcher keeps a RAM index (`RELIANCE` → trigger ₹2500).

A crash wipes that RAM. On boot it reloads `SELECT * FROM gtt_orders WHERE status = 'ACTIVE'` for the symbols it owns, then listens again. Memory is a scratchpad. Postgres is the book.

### "The Matcher does not use Redis at all to process ticks. It completely bypasses Redis."

When the matcher boots, or when the first tick arrives for a stock it has not loaded, it reads the rows from Postgres and keeps them in its own process RAM. The tick loop after that reads that local list only. Redis is not consulted on the tick path.

## Part 2: Addressing Your Market Behavior Doubts

### Doubt 1: If the child order is placed but doesn't get executed/sold that day, what happens the next day? What order ID is returned?

A GTT is a one-time fuse. The touch turns it `TRIGGERED` and its job is over. The child is a normal day order in question 3.

- If it does not fill, the exchange expires it at 3:30. The app shows the child as `EXPIRED`.
- Ticks the next day do not re-check this GTT. It is dead. The user places a new one if they still want it.
- The API returns the `child_order_id` created on the day it fired.

### Doubt 2: What if the order is partially filled?

Buy 100. The child fills 40, then the close cancels the other 60.

- The 60 release their blocked cash.
- The GTT row stays `TRIGGERED`. It does not stay alive to hunt the remaining 60.

### Doubt 3: General Market Doubt — If the price crosses the trigger, doesn't that mean it will sell/buy instantly?

Only if the child is a **market** order. A **limit** child is not "fill now."

Stock at ₹100. Trigger ₹95, child limit ₹93.

1. Price hits ₹95. The GTT fires and places a limit buy at ₹93.
2. Price bounces to ₹98. The limit sits on the book unfilled, because the market never traded at ₹93.

## Part 3: Advanced Consistency Guarantees

### "Crash after TRIGGERED but before the child row... Idempotency key gtt_id makes the second attempt the same order."

The matcher tries to:

1. Set the GTT to `TRIGGERED`.
2. Call the order API to create the child.
3. Power dies between 1 and 2.

The row says `TRIGGERED`. There is no child. The block is stuck.

The reconciler selects `status = 'TRIGGERED' AND child_order_id IS NULL` and submits the child again. The idempotency key **is** the `gtt_id`.

- If the order API already got the first call, it returns the existing child id.
- If it never got it, it creates one.

No second order.

## What is a "Matcher" and why 32 Partitions?

A matcher is a worker loop: read a tick, check the in-memory triggers for that symbol, fire if the price crossed.

One process on one core cannot evaluate every symbol. Several matchers split the work. **32** is an example partition count for `md.ticks`, not a law. Partition 0 might own RELIANCE and TCS. Partition 1 might own HDFC and INFY. A symbol stays on one partition.

### 1. The Single-Threaded Bottleneck

"One symbol, one Kafka partition, one matcher thread. Correct, and the ceiling. A hot symbol's GTT evaluation is single-threaded on purpose so triggers stay ordered."

If two threads handled RELIANCE, tick 2 could run before tick 1 and the cross would be missed or late.

Kafka puts every RELIANCE tick in one partition, and one partition is read by one matcher thread. Order is the point. Comparing 100,000 triggers against a sorted list is sub-millisecond. The slow part is the database write, and that happens only when a rule actually fires.

### 2. Matcher Deploy & Consumer Lag

"Matcher deploy. Consumer lag. Triggers are late, not lost. On start, reload ACTIVE from Postgres, then resume the topic from the committed offset. Do not fire from a stale in-memory map."

A deploy stops the process for a few seconds. Ticks keep landing in Kafka. That unread pile is consumer lag.

Do not boot from yesterday's map. Users cancelled and created rules during the pause.

Boot → fresh `ACTIVE` list from Postgres → resume Kafka from the last committed offset. Fires can be a few seconds late. They are not dropped.

### 3. Reloading 30M Rows Lazily

"Reload of 30M rows into one process. Each matcher loads only the symbols in its partitions. 32 partitions → each holds a slice. Still large. Load per symbol lazily."

Loading 30M rules into one process will blow the heap.

1. 32 partitions means each matcher owns about 1/32 of the book (about 900k rules, not 30M).
2. Lazy load: memory starts empty. Nothing is read at boot.
3. The first RELIANCE tick of the day loads only `WHERE symbol = 'RELIANCE' AND status = 'ACTIVE'` into the sorted index. A symbol that never ticks is never loaded.

### 4. Expiry During the Day

"Expires during the day. EXPIRED, block released. The expiry job also uses WHERE status = ACTIVE. A fire that won first is left alone."

The rule expires today at 12:00. At that millisecond the cleanup job and a price crash both run.

- If the matcher wins: `UPDATE … SET status = 'TRIGGERED' WHERE id = X AND status = 'ACTIVE'` returns 1. The expiry job's `WHERE status = 'ACTIVE'` then matches nothing. The fire stands.
- If expiry wins first, the matcher's update returns 0. No child.

### 5. Single Points of Failure & Two Active Matchers

"The matcher for a partition. A second instance in the same consumer group only takes over after the first drops its partitions. Two active matchers on the same symbol are still safe."

Matcher A dies. Kafka gives its partition to matcher B. During the handoff both can see the same tick.

Both run the fire update. One gets 1 row. The other gets 0 and stops. No double order.

### 6. Spike and Scale (Why it breaks and what you do)

At 9:15:

- Creates are inserts on sharded Postgres. A few hundred per second is fine.
- A gap that runs through 10,000 stops must not open 10,000 exchange connections inside the matcher.
- The matcher sets `TRIGGERED` and drops 10,000 children into the question 3 outbox as `ACCEPTED`. They leave for the exchange at the session's rate.

### 7. OCO (One-Cancels-the-Other) Smart Orders

"OCO. Two rows, one group id. The fire transaction sets one to TRIGGERED and the sibling to CANCELLED in the same commit. The sibling's block is released."

Target and stop together. "Sell RELIANCE at ₹2600 for profit, or at ₹2400 to cut the loss." Only one may fire. If the profit sell happens, the stop must die or a later dip sells shares the user no longer has.

Two rows, one `group_id`. One transaction:

```sql
UPDATE gtt_orders SET status = 'TRIGGERED' WHERE id = TARGET_ID AND status = 'ACTIVE';
UPDATE gtt_orders SET status = 'CANCELLED' WHERE group_id = SHARED_GROUP_ID AND id = STOP_LOSS_ID;
```

Both commits or neither. The stop's block is released in that same transaction. There is no window where both are live.

---

# 05 — Intraday auto square-off

## Part 1: The Status Machine (OPEN → EXITING → FLAT)

```text
OPEN → EXITING → FLAT
  │        │
  │        └─ exit rejected, qty still non-zero → OPEN again, version already bumped, one new attempt
  └─ manual order takes the qty first → qty 0 → FLAT, no exit order
```

### Scenario A: The Normal Risk Breach Flow

- **OPEN:** buy 10 Reliance intraday.
- **EXITING:** the crash hits the risk line. One update:

```sql
UPDATE mis_positions SET status = 'EXITING' WHERE id = ? AND status = 'OPEN';
```

That row moves to `EXITING`. One market sell for those 10 shares goes out through question 3.

- **FLAT:** the fill report comes back. Net qty 10 → 0. Status `FLAT`. Position is closed.

### Scenario B: The Exit Order is Rejected (The Loop-Back)

Status is `EXITING` and the market sell is sent. The exchange rejects it (lower circuit, no buyers). Qty is still 10.

Do not leave the row in `EXITING`. Set it back to `OPEN` and bump the version so an old message cannot match. The next evaluation can make **one** new attempt.

### Scenario C: The Manual Order Wins the Race

At 1:00 PM you exit all 10 yourself. Qty hits 0. Status goes `OPEN → FLAT` directly. At 3:15 the clock job sees `FLAT` and qty 0 and skips you. No square-off order is created.

## Part 2: Manual Sell vs. Auto Square-Off Race Condition

"Manual sell versus square-off. Both lock the position row on the user shard. The manual order reserves or reduces quantity in that same transaction as the question 3 place. The square-off update then sees either version changed or qty already 0. If the user sold 6 of 10 and committed first, the exit is for 4, not 10. If the exit reserved 10 first, the manual sell sees no free qty and is rejected. Nobody sends 10 and 10."

If both sent a sell for 10, the user would be short 10 by mistake. Only one transaction holds the row. The winner decides what the loser can still send.

```text
[Postgres user shard row: qty = 10]
                 │
    ┌────────────┴────────────┐
    ▼ (ms 0)                  ▼ (ms 1)
[Manual order]          [Square-off]
 locks row                waits
 sells 6
 commits qty = 4
    │
    └──────────────────► locks the row
                         sees qty 4, not 10
                         exit for 4 only
```

### Case 1: The Manual Sell Wins the Race

You sell 6 of 10. Your transaction commits qty = 4. Square-off runs after the lock and reads 4, so it sells 4. 6 + 4 = 10. No short.

### Case 2: The Auto Square-Off Wins the Race

Square-off locks first, sets `EXITING`, and reserves all 10. Your manual order then sees 0 free and is rejected: "Position already undergoing auto square-off." Exactly 10 are sold by the system.

## Part 3: What is the "Margin" Concept?

Delivery pays 100%. ₹50,000 of shares needs ₹50,000 in the wallet.

Intraday (MIS) here is **5× leverage**. You put up 20%. The broker funds the rest.

- Blocked margin = 20% × ₹50,000 = **₹10,000**.
- The other ₹40,000 is the broker's money at the exchange.

Losses come out of your ₹10,000, not out of the lent ₹40,000, until the stop. The line is 80% of blocked margin:

- 80% × ₹10,000 = **₹8,000** max loss.
- At ₹8,000 down, ₹2,000 of your margin is left. The matcher on `md.ticks` moves `OPEN → EXITING` and dumps the shares before the loss reaches the broker's ₹40,000.

## Part 4: Risk Lag and Tick Backlogs at 9:15 AM

"Risk lag at the open. After a long lag, one pass at the latest price per symbol is enough to catch positions already past the line, then resume tick-by-tick. Do not apply the backlog tick-by-tick if that delays the exit by minutes."

At 9:15 the feed is about 15,000 ticks/s. A two-minute lag leaves the matcher behind the live price.

### The Wrong Way to Catch Up (Replaying Tick-by-Tick)

Walking the backlog one print at a time (₹100, then ₹99, then ₹98) can take minutes. The live price may already be ₹70. The user is still losing while the engine reads history.

### The Correct Way (Latest-Price Catch-Up Pass)

1. For each symbol, take the **latest** tick on that partition (RELIANCE = ₹2,400), not the million messages in front of it.
2. One MTM pass on open positions at that price.
3. Anyone already through the line goes `EXITING` immediately.
4. Then attach to the live tail and follow tick by tick again.

---

# 09 — SIP engine

## 1. The Core Architectural Philosophy

- **Postgres is the truth, Kafka is the conveyor.** Every Kafka message maps to an installment row that already exists on the user shard. If the message is lost, a sweeper republishes from the row. Kafka is not the book.
- **Two phases.** Debit in the morning, allotment in the evening. A slow bank must not hold a database thread. A late NAV must not delay a debit, and must not cause a second one.

## 2. Complete Lifecycle Flow & Transitions

```text
[ Scheduler ] ── insert row ──> SCHEDULED
                                   │
                    pause / cap fail ──> SKIPPED / FAILED
                                   │
                    pushed to Kafka and picked
                                   ▼
                          DEBIT_SUBMITTED ── worker crash ──> same provider key
                                   │
                         bank webhook success
                                   ▼
                                DEBITED ── permanent registrar reject ──> REFUNDED
                                   │
                         evening NAV published
                                   ▼
                          ALLOTTED (units on the portfolio)
```

1. **Overnight pre-materialisation.** The scheduler inserts due cycles with `UNIQUE(sip_id, cycle_date)`. The morning reads a queue. It does not insert 2M rows and call the bank in the same burst.
2. **The drain.** Installment ids go to Kafka, key = `mandate_id`. The worker checks the mandate's remaining daily limit, sets `DEBIT_SUBMITTED`, stores the provider idempotency key, then calls the bank.
3. **The webhook.** Success → `DEBITED`. Failure → `DEBIT_FAILED`, retry next business day, cap 3.
4. **Evening allotment.** After the NAV row exists, per shard: `WHERE status = DEBITED AND nav_date = X`, `units = amount / nav`, status `ALLOTTED`, holdings increased, one transaction.

## 3. SDE-2 High-Yield Technical Insights

### A. The Multi-SIP Mandate Race Condition

One mandate, cap ₹50,000 a day. Two SIPs of ₹30,000 each. In parallel both read "₹50,000 free" and both present. The bank bounces one and can penalise the mandate.

Kafka key is `mandate_id`, so that mandate's SIPs are serial on one partition. The cap check and the move to `DEBIT_SUBMITTED` are one transaction, with `SELECT FOR UPDATE` on the mandate row.

### B. The "Pause on Due Date" Dilemma

- Still `SCHEDULED`: set `SKIPPED`. The worker drops the message when it sees that status.
- Already `DEBIT_SUBMITTED`: the request is at the bank. This cycle finishes on the webhook. Pause starts next month.

### C. Absolute Idempotency Defenses

- **Double debit.** The provider key is stored in the same transaction that sets `DEBIT_SUBMITTED`. A crash after the network call retries that same key. The bank returns the existing debit.
- **Double allotment.**

```sql
UPDATE installments SET status = 'ALLOTTED', units = :units
WHERE id = :id AND status = 'DEBITED';
```

A replayed NAV file matches 0 rows. Units are not added again.

## 4. What to Monitor (Interview Gold)

- **Stale `DEBIT_SUBMITTED`.** Webhook dropped or the rail is down. Reconcile by polling the bank with the stored key. Do not present again.
- **Stale `DEBITED`.** Money taken, no units. If this is still true after that date's NAV is in the table, allotment did not run.
- **Zero-row allotment updates.** A spike of updates that match 0 rows means the NAV file or the allotment stream is being applied more than once. The guard holds. The spike is still the signal.

---

# 12 — Instrument search and watchlist

## 1. The Core Concept: The "Search Document" and "Inverted Index"

Postgres stores rows. `WHERE name LIKE '%RELI%'` at 9:15 scans the table under the keystrokes. A search index does not.

- **The document** is one JSON object per stock, not a row:

```json
{
  "instrument_id": 1001,
  "symbol": "RELIANCE",
  "name": "Reliance Industries Limited",
  "aliases": ["RIL", "RELI"],
  "volume_rank": 9982,
  "exchange": "NSE",
  "kind": "EQ"
}
```

- **The inverted index** maps tokens (`reli`, `relian`, `reliance`) back to document 1001. Typing `REL` hits that document directly. About 20,000 instruments fit in RAM, so the match is memory, not a disk scan.

## 2. How the Whole Architecture Works Together

```text
[ Admin / corporate action ]
            │
            ▼
┌───────────────────────────────┐
│     Master DB (Postgres)      │
│  instruments                  │ ── same commit ──> [ outbox ]
│  instrument_aliases           │                      │
└───────────────────────────────┘                      ▼
                                              [ Indexer ]
                                                       │
                                                       ▼
                                           ┌───────────────────────┐
                                           │  Search index (RAM)   │
                                           └───────────────────────┘
```

1. **Postgres is the source of truth.** Stocks live in tables.
2. **Outbox.** A new listing or a rename updates the master row and writes the outbox in one transaction. The API does not call the search engine.
3. **Indexer.** A worker reads the outbox, builds the JSON, and upserts the index. That is a few seconds. The master commit does not wait on the index.

## 3. Deep Dive: The Rename Flow & Aliases (Interview Gold)

Reliance changes symbol from `RIL` to `RELIANCE`. A watchlist that pinned `RIL` must not go empty. Typing `RIL` out of habit must still find the company.

- **Watchlist stores `instrument_id`.** The row is `(user_id: 456, instrument_id: 1001)`. It does not store the string `RIL`.
- **Master row.** Id 1001 changes `symbol` from `RIL` to `RELIANCE`.
- **Alias.** `instrument_aliases` gains `(instrument_id: 1001, alias: "RIL")`.

The indexer **upserts document id 1001**, so the old JSON is replaced:

```json
{
  "instrument_id": 1001,
  "symbol": "RELIANCE",
  "name": "Reliance Industries Limited",
  "aliases": ["RIL"],
  "volume_rank": 9982
}
```

- **No second stock.** Document 1001 already exists, so this is an update. `RIL` sits in `aliases`.
- **Watchlist stays.** The screen loads id 1001 from the master and renders `RELIANCE`. It was never tied to the old text.

## 4. Key Takeaways for your SDE-2 Interview

1. **No LTP in the search index.** Rank is text match plus historic volume (yesterday), not the live tick. The client subscribes to the price-feed socket with the ids that search or the watchlist returned.
2. **If the search cluster is down, typeahead dies.** Exact lookup by `instrument_id` or symbol still hits Postgres, so the watchlist and the buy path still work.


