# 5 — Intraday auto square-off

Intraday (MIS) positions must not be left open, and a loss must not eat more than the blocked margin. Two triggers, **one exit path**:

- A tick pushes mark-to-market loss through a line (example: **80% of blocked margin**).
- The clock hits the broker cut-off (example: **15:15**) and the position is still open.

Either one places **one** opposite market order through question 3. A second order for the same quantity would flip the user into a short or a fresh long. That is the bug this design exists to prevent.

Delivery holdings are not in this system. GTT is a user-placed rule. This is the broker closing risk.

**60-min board:** requirements → numbers → diagram → one exit versus a manual sell → reject and lag → 10× and alerts.

---

## Functional

- Track each open MIS position: user, instrument, signed quantity (long positive, short negative), average price, margin blocked.
- On each tick for that symbol, compute loss against the blocked margin.
- If loss ≥ the threshold, square off the **remaining** quantity. One market order, opposite side.
- At the cut-off, square off whatever MIS quantity is still open. Same order path, not a second code path.
- A manual sell or cover in the same moment gets the quantity **or** the square-off does. Not both.
- Show the user why: `RISK` or `TIME`. The exit order is visible in question 3 history as soon as the row commits.

Out of scope: SPAN margin for a full F&O portfolio, the exchange session itself, the push text (question 6). F&O can use the same "one exit" transition later. The first design is equity MIS.

## Non-functional

| | Choice |
|--|--|
| Decision | Latest price per symbol, in tick order. An older tick must not undo a breach. |
| Once | The position row moves `OPEN → EXITING` with a version check. A second tick updates **0** rows. |
| No accidental short | The exit quantity is the quantity **reserved on that transition**, not "read qty, send, read qty, send again." |
| Latency | The exit should be in our database within a small number of ticks of the breach. The exchange ack is question 3. A late exit is bad. A double exit is worse. |
| Durability | The position and the exit order id are Postgres. Matcher RAM is a scratchpad, rebuilt on start. Redis is not the book of positions. |

CAP: **CP for the quantity reserved for exit.** Squaring off a second late is a risk miss. Squaring off twice is a new position the user did not take.

---

## Back-of-envelope

| Input | Number | Why |
|--|--|--|
| Intraday traders on a heavy day | **~500k** | A slice of 10M. Most users are delivery or just looking |
| Open MIS positions at the peak | **~1M** | About two positions each |
| Ticks | **~15k/s** peak | Same topic as question 1 and question 4 |
| Hot symbol | **~50k** open MIS rows | The set you actually reprice on a RELIANCE tick |
| Breach storm | **Thousands of exits in a second** on a gap | Same shape as 10k GTT stops. They enter question 3 as `ACCEPTED`. They do not each open a socket to the exchange |
| Cut-off | **One pass** over the still-`OPEN` book | 1M rows is a shard scan once a day, not a per-tick scan |

Do not, on each tick, scan every user. A RELIANCE tick walks that symbol's trees only. About 50k open rows live there. The database write happens only when a stop sits inside the price move.

10× users means more positions in RAM and a fatter cut-off scan. The tick rate does not become 10× because there are more users. A 10× tick burst is question 1. This consumer's failure mode is **lag**: the breach is seen late, after the loss is already past 80%.

---

## APIs

This service is not placed by the user. The app only reads.

**`GET /v1/positions/intraday`**

Postgres. Symbol, signed qty, average, margin blocked, MTM using the latest quote, status `OPEN` or `EXITING`, and `exitOrderId` if the square-off has been created.

There is no public "square me off" POST. A manual sell is an ordinary question 3 order. It competes for the same quantity inside the position transaction.

Internal, not a public API:

- Tick consumer decides `RISK`.
- A clock job at 15:15 decides `TIME`.
- Both call the same function: reserve quantity, insert one exit order.

---

## Architecture

```text
Question 3 fills
  order.events
        │
        ▼
Position updater
  Postgres mis_positions     shard = user_id
  OPEN, net qty, avg, margin, version
  outbox row for position.updated

position.updated  (key = symbol, same partition count as md.ticks)
  same risk-matcher thread that owns that symbol
        long:  DOWN tree at average − (0.8 × margin) / qty
        short: UP tree at average + (0.8 × margin) / qty
        replace that node, or remove it when qty is 0
        if the last applied price already crossed the new stop, fire now

md.ticks   key = symbol          (raw ticks, not the phone frame)
  consumer group "risk-squareoff"     its own group, not GTT, not the quote writer
        on a cross of that stop:
            UPDATE … SET EXITING, version = version + 1
            WHERE id = ? AND status = OPEN AND version = ?
            if 1 row: place one opposite market order (question 3)
                      idempotency key = position_id + version
                      drop that node
        commit this tick's offset only after those transactions return

15:15 clock
  each user shard: still OPEN → the same UPDATE and the same one order
```

```mermaid
flowchart LR
  FILLS[[order.events]] --> PU[Position updater]
  PU --> PG[(Postgres MIS positions)]
  PG --> UPD[[position.updated]]
  UPD --> R[Risk matcher]
  TICKS[[md.ticks]] --> R
  PG --> R
  CLOCK[15:15 job] --> PG
  R --> PG
  CLOCK --> PG
  R --> ORD[Question 3 one exit]
  CLOCK --> ORD
```

**Why RAM, and why not Redis**

Same reason as the GTT matcher. A tick cannot wait on a round trip per position. The risk process loads `OPEN` MIS rows for the symbols in its partitions into two trees. A long is a `DOWN` stop at `average − (0.8 × margin) / qty`. A short is an `UP` stop at `average + (0.8 × margin) / qty`. A boot or a first tick for a symbol reads Postgres. After that, fills arrive on `position.updated` and replace that one node. Redis is not on the tick path. Postgres remains the book: the `EXITING` update is the lock, not the RAM flag.

**The exit order**

Opposite side, quantity = the net quantity captured in the winning update, market, product MIS. Idempotency key = `position_id` plus the **version that won**. A retry of that attempt returns the same question 3 order. It does not sell the shares again.

The position stores `exit_order_id`. Fills of that order come back on `order.events` and reduce net qty. At zero the row becomes `FLAT` and the leftover margin is released.

---

## Data

| Store | What | Key |
|--|--|--|
| Postgres `mis_positions` | user, instrument, signed qty, avg, margin blocked, status, version, `exit_order_id`, reason `RISK` or `TIME` | Shard **`user_id`**. One open row per user + instrument + MIS |
| Matcher RAM | `UP` tree for shorts, `DOWN` tree for longs. Node is the derived stop, position id, `user_id` | Built on the first tick from `OPEN` rows. Fills after that arrive on `position.updated`. Not the source of truth |
| `md.ticks` | already exists | Same consumer group as `position.updated`. Key is the symbol on both, same partition count |
| `position.updated` | qty, average, or margin changed, or the position went flat | Outbox after the position commit. Key = symbol |
| Question 3 `orders` | the exit | Idempotency key `position_id:version` |

```text
OPEN → EXITING → FLAT
  │        │
  │        └─ exit rejected, qty still non-zero → OPEN again, version already bumped, one new attempt
  └─ manual order takes the qty first → qty 0 → FLAT, no exit order
```

Average price and qty change when an **opening** fill arrives (add to the position) or a **reducing** fill arrives (manual or square-off). The square-off service does not invent a second quantity. It consumes `order.events` from question 3.

---

## Consistency

- **One exit.** `UPDATE … SET status = EXITING, version = version + 1 WHERE status = OPEN AND version = ?`. Two ticks, the cut-off job, and a retry: one of them gets 1 row.
- **Manual sell versus square-off.** Both lock the position row on the user shard. The manual order reserves or reduces quantity in that same transaction as the question 3 place. The square-off update then sees either `version` changed or qty already 0. If the user sold 6 of 10 and committed first, the exit is for **4**, not 10. If the exit reserved 10 first, the manual sell sees no free qty and is rejected. Nobody sends 10 and 10.
- **Retry must not open a short.** The idempotency key is tied to the version that reserved the qty. The exchange adapter retries that same `client_order_id`. A second logical attempt exists only after the first exit order is **terminal and rejected** and the position was explicitly moved back to `OPEN`. That new attempt has a new version and a new key, and its qty is the **remaining** net, not the original net.
- **Partial fill of the exit.** Net qty drops by the fill. Status stays `EXITING` until the exit order is terminal. Remainder is still reserved, so a manual order cannot take it and a second square-off cannot. If the exit expires at the close with a remainder, one follow-up order is allowed for that remainder, new version, new key.
- **Older tick.** Ignore `exTs` older than the last applied tick for that symbol. A late print must not compute MTM against a stale loss and must not clear `EXITING`.
- **Gap.** You do not need a tick exactly at the 80% price. The tick that first shows loss above the line fires. The next tick sees `EXITING` and writes nothing.
- **Position updater versus exit fill.** Both apply `order.events` idempotently on `exchange_fill_id` (question 3 already stored it). A redelivered fill does not reduce qty twice.

---

## Bottlenecks

| # | Where it breaks | What you do |
|--|--|--|
| 1 | Repricing every user on every tick | Only positions of **this** symbol, in RAM |
| 2 | One symbol, one partition, one thread | On purpose, so tick 2 cannot pass tick 1. The tree walk is the cheap part. The database write happens only when a stop is crossed |
| 3 | A gap that breaches tens of thousands at once | The matcher only does the `EXITING` update and the question 3 insert. The outbox drains to the exchange at session speed |
| 4 | 15:15 scan of 1M open rows on one primary | Each user shard scans its own `OPEN` rows. The exit transaction is the same one-row update |
| 5 | Risk lag at the open | Consumer lag on `md.ticks`. A late decision means a deeper loss. Do not skip ahead and drop the breach. After a long lag, one pass at the **latest** price per symbol is enough to catch positions already past the line, then resume tick-by-tick. Do not apply the backlog tick-by-tick if that delays the exit by minutes |
| 6 | Reading Postgres on every tick | That is the rejected shape. RAM, reload from Postgres on start and on the first tick for a symbol |

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **Two ticks both breach** | One exit order | Second update matches 0 rows |
| **User sells out as the breach fires** | Either their sell or our exit, for each share once | Row lock. Qty reserved by the winner only |
| **Exit sent, ack lost** | Question 3 `SUBMIT_UNKNOWN` | Same `client_order_id`. Block stays. No second sell |
| **Exit rejected** (price band, RMS) | Position still open, status back to `OPEN`, reason stored | Alert. One new attempt for the **remaining** qty, new version. Do not loop five market orders in the same second |
| **Exit partial, then rejected** | Flat for the filled part, remainder still open | Follow-up qty = remainder only |
| **Redelivered exit fill** | Qty unchanged the second time | `exchange_fill_id` already applied |
| **Matcher dies** | Exits stop until the new owner boots | Reload `OPEN` from Postgres, resume the partition. A breach during the gap is caught by the latest-price pass, not lost as a forgotten tick |
| **Two matchers during a rebalance** | | Both try the version update. One gets 1 row |
| **Cut-off and a breach in the same millisecond** | One order | Same `WHERE status = OPEN` |
| **Tick backlog at 9:15** | Exit later than the print that crossed 80% | Lag alert. Catch-up uses the latest price so a position already through the line does not wait behind a million stale ticks |
| **Squared off to zero, late opening fill** | Would reopen a position the user thinks is closed | Fills carry the order id. An opening fill after `FLAT` creates quantity only if that order is still a live entry, not the exit. Do not apply a stale open fill onto a `FLAT` row without the order id check |

**Single points of failure**

- The user-shard primary. No reserve, no exit order, if that shard cannot commit. Fail closed: do not "fire and forget" an exchange order without the `EXITING` row.
- The risk consumer for a hot partition. Standby takes the partition after the first drops it. The version update covers the overlap.

---

## Spike and scale

**9:15** is a tick spike and an order spike, not yet a square-off spike, unless the open gaps. If it gaps:

- RAM already holds the positions that were loaded as the first ticks arrived.
- Each breach is one row update and one outbox row.
- Question 3 accepts them at a few thousand per second and the exchange session drains them. Status `EXITING` with an `ACCEPTED` exit order is the honest state. A second wave must not start because the first has not reached `OPEN` at the exchange.

**15:15** is a full scan, but only of rows still `OPEN`. Positions already flattened during the day are skipped. Spread the scan across shards. A few minutes of drain is the plan. Starting the clock job at 15:15 when the exchange cut-off is 15:20 gives the outbox time to drain. If you start at 15:19 you will still be sending when the session rejects.

**10× positions:** more RAM per partition, same one-row transition. **10× ticks:** lag, then a latest-price catch-up so the exit is late by seconds, not by the length of the backlog.

A cron that every minute loads all positions and all prices from Postgres is the design that misses the gap and melts the database. The tick path is the risk path. The clock is only the session cut-off.

---

## Drill-downs

**Manual sell and auto square-off together.** One position row, one version. The transaction that commits first owns the quantity. The other sends only what is left, which may be zero.

**Retry must not open a short.** Same idempotency key for the same version. A new order only after the previous exit is rejected or expired, and only for the remaining net. Opposite side, never "sell the original qty again."

**Tick backlog at 9:15.** Lag means the loss is already worse than 80% by the time you see it. Alert. For catch-up, apply the latest tick per symbol and fire what is already through the line. Then follow the live tail. Replaying an hour of ticks one by one delays the exit.

**The exit order is rejected.** Remain `OPEN` only after that reject is stored. One retry for the remainder. If the second fails, page a human. Do not keep a tight loop of market orders.

**Why not square off from the WebSocket fan-out?** That stream is coalesced and only reaches gateways with subscribers. Risk must see raw `md.ticks` for every symbol that has an open MIS position, even if nobody has the app open.

**Why not Redis for the position book?** A lost key is a lost stop. The `EXITING` update has to be durable before the order is sent, in the same transaction as the question 3 outbox row. RAM is only so the tick does not query Postgres.

**Time cut-off versus 80%.** Same transition. Different reason code. If both fire, one update wins.

**CNC shares.** Not this table. A square-off must not sell delivery holdings. The position row is MIS only, and the exit order's product is MIS.

**Monitoring**

- Risk consumer lag. This is "we are late to the breach."
- Count of `EXITING` whose exit order is not `FILLED` and is older than a few seconds.
- Rejected exits, by reason.
- Open MIS rows still `OPEN` at 15:18. The cut-off is about to lose them.
- Exit orders that would make signed qty cross through zero. That counter should stay at zero. It is the short-protection alarm.

---

## One-pass script

1. MIS only. Loss versus blocked margin on the raw tick, plus a 15:15 sweep. Both use one transition.
2. About 1M open positions. A tick fires the slice of that symbol's tree between the last price and this price. Postgres is written when a stop is crossed, not on every print.
3. `OPEN → EXITING` with a version check reserves the quantity and places one opposite market order. Idempotency key is `position_id:version`.
4. A manual sell locks the same row. Each share is in one order. A retry cannot sell them again.
5. A rejected exit re-arms once for the remainder. A tick backlog is caught up from the latest price, then the live tail.
6. Alerts: lag, exits stuck in `EXITING`, anything still `OPEN` at the cut-off, any exit that would cross through zero.
