# 2 — Portfolio / holdings dashboard

The holdings screen: quantity, average cost, current value, day P&L. Prompt scale: **10M users**. Equity prices come from the feed in [`01-price-feed.md`](./01-price-feed.md). Mutual fund value uses the day's NAV, not that tick pipe. Order placement is question 3. This doc is the **read model** of what the user already holds.

**60-min board:** requirements → numbers → diagram → what a tick is allowed to recompute → failures → 10× and alerts.

---

## Functional

- One screen: equity lines and mutual fund lines, plus a total.
- Each line: quantity (or units), average cost, current value, day change.
- Equity value = `qty × LTP`. MF value = `units × latest NAV`.
- After a fill, a split, or an allotment, the **quantity** on the next open is the new quantity. Not "refresh in a minute".
- A line with no fresh price still shows quantity and average. The value is marked delayed. The row is not hidden.
- Market closed: equity uses last close. MF uses the last published NAV and the NAV date.

Out of scope: placing an order, GTT, SIP debit, withdrawable cash (question 11), full chart history. A pending order can show as "in process". It is not a holding until the fill or the allotment exists.

## Non-functional

| | Choice |
|--|--|
| Read vs write | **Reads dominate.** Users open this screen all day. A holding row changes on a fill, a corporate action, or a NAV allotment. |
| Quantity | **Strong.** Qty and average cost match the ledger of fills. A double-applied fill is a bug. A price that is 1–2 s old is not. |
| Value | **Derived.** Recomputed from qty and the latest quote or NAV. Safe to be stale for the price-feed budget (1–2 s). |
| Latency | Page under a few hundred ms. Live ticks do not each trigger a portfolio write. |
| Availability | Serve last known positions if Postgres is briefly down. Do not invent quantity. |

CAP: **quantity is CP** (correct holdings beat a fast wrong page). **Displayed value is AP** (stale price with a timestamp beats a blank value).

---

## Back-of-envelope

| Input | Number | Why |
|--|--|--|
| Registered users | 10M | Prompt |
| Users with at least one line | **~4M** | Not everyone has bought |
| Lines per portfolio | **~6** | Mix of stocks and schemes |
| Holding rows | **~24M** | 4M × 6 |
| Row size | ~200 B | **~5 GB** plus indexes. Size is not why you shard |
| Peak page opens | **~10k/s** for a few minutes at 9:15 | 500k opens spread over ~10 min is ~1k/s average. Design for the spike |
| Fills | **~100/s** average, **~500/s** spike | A few million fills a day across 6.5 market hours |
| NAV publish | **Once per scheme per day** | Evening. Not a tick |

**Do not multiply ticks by holders.** RELIANCE at 10 ticks/s × 500k holders is 5M portfolio recomputes/s. That design fails. A tick updates a **price**. It does not update a holding.

**Cheap read, if the page joins prices at read time:**

```text
10k page opens/s × 6 quote reads = 60k key reads/s
```

60k/s against 2,500 hot quote keys is a cache hit problem, not a database problem. The whole quote set is ~1 MB ([question 1](./01-price-feed.md)). A gateway can keep it in memory.

**Holding-row reads** at 10k/s are fine on Postgres sharded by `user_id`. A Redis positions cache is there so 9:15 does not make every open a database query. It stores **qty and average**, not the live rupee value.

---

## APIs

**`GET /v1/portfolio`**

```text
positions: [{ instrumentId, exchange, product, qty, avgCost }]
quotes:    joined at read time, not stored on the position
nav:       latest NAV + navDate for MF lines
totals:    invested, current value, day P&L
asOf:      oldest quote timestamp used on this response
```

**`GET /v1/portfolio/stream`** (only while this screen is open)

Prefer the client to subscribe to **its own symbols** on the question 1 socket and compute `qty × ltp` locally. The server already sent qty. Pushing a new total from the server on every tick is the same math in a more expensive place.

If they insist on a server push: the gateway that already has this socket applies the coalesced tick to the qty it loaded at subscribe time, and sends **one** total per second. Still not a write to Postgres or Redis.

No `POST` on this service. Fills arrive as events from the order path.

---

## Architecture

```text
Fill / allotment / corporate action
        │
        ▼
   Postgres holdings          shard key = user_id
        │  same commit: outbox row
        ▼
   Kafka holdings.updated     key = user_id
        │
        ▼
   Cache writer  →  Redis portfolio:{userId}     qty + avg only

Read path
   App → GET /v1/portfolio
        → Redis positions (miss → Postgres, then fill cache)
        → prices from in-memory quotes (fed by question 1)
        → NAV from Redis nav:{scheme}
        → multiply, return

Live screen
   App holds qty from the GET
   App subscribes to those symbols on the price-feed socket
   App multiplies. No portfolio recompute on the tick.
```

```mermaid
flowchart LR
  FILL[Fill or allotment] --> PG[(Postgres holdings)]
  PG --> OB[Outbox]
  OB --> K[[holdings.updated]]
  K --> CW[Cache writer]
  CW --> PR[(Redis positions)]
  APP[App] --> API[Portfolio API]
  API --> PR
  API --> Q[Quote cache from feed]
  API --> NAV[(Redis NAV)]
  FEED[Price feed] --> Q
  APP --> FEED
```

**Why qty is not recomputed on a tick**

- A tick does not change what the user owns.
- The live number is `qty × price`. Qty is already on the phone. Price is already on the question 1 socket.
- The server recomputes a user only when **their rows change**: fill, split, bonus, MF allotment.

**Who holds this symbol** is not needed on the tick path. It is needed for a corporate action. Each Postgres shard consumes `corporate_action` and updates only the rows **on that shard**. You never run `UPDATE holdings WHERE symbol = RELIANCE` across a database that is sharded by user.

**Mutual funds** do not use the tick pipe. A NAV file or vendor feed writes `nav:{scheme}` once. The next GET multiplies units × that NAV. You do not invalidate 4M position caches because a NAV changed. The cache does not store the multiplied rupees.

---

## Data

| Store | What | Key / shard |
|--|--|--|
| Postgres `holdings` | instrument, qty, avg cost, product (CNC / MIS / MF), updated_at | **Shard by `user_id`**. Index `(user_id)` |
| Postgres `holding_fills` | fill_id applied to that holding | Unique `fill_id`. Replay does not move qty twice |
| Postgres `corporate_actions_applied` | action_id applied for this user and instrument | Unique `(action_id, user_id, instrument_id)` |
| Redis `portfolio:{userId}` | The position list: qty, avg, instrument. **No LTP** | TTL none. Replaced on `holdings.updated`. Miss rebuilds from Postgres |
| Redis `nav:{scheme}` | nav, navDate | One key per scheme. Thousands, not millions |
| Quote cache | From question 1. LTP, prev close, exchange ts | Not owned here |

Average cost on a buy: `(oldQty × oldAvg + fillQty × fillPrice) / newQty`. On a sell, qty drops and average stays. Realized P&L and FIFO lots are a drill, not the first schema. If they ask, lots live in a separate table. The screen's average is the running average.

Pending settlement (T+1) does not change this page's quantity. The user sees the shares. Whether the cash is withdrawable is question 11.

---

## Consistency

- **Qty write** is the fill consumer (or the allotment consumer) applying one `fill_id` inside a transaction: update `holdings`, insert `holding_fills`, insert the outbox row. Commit once.
- **Cache is not the source of truth.** If Redis is wrong, a miss or an explicit rebuild reads Postgres.
- **Read your own trade.** The outbox worker deletes or replaces `portfolio:{userId}` after the commit. The GET that lost the race rebuilds from Postgres on miss. Do not return a cached page that is older than a fill you already showed as FILLED in the order screen. Practical rule: the client refetches portfolio when an order it placed reaches FILLED. The server still invalidates, so an old cache cannot survive that refetch.
- **Price consistency** is the question 1 rule. Value can lag 1–2 s. Qty must not.
- **NAV** is eventually consistent with the AMC, on their schedule. Show `navDate`. Do not show today's NAV before it is published.
- **MF units** appear when allotment is stored, not when the SIP money left the bank. Until then the line is a pending order, with qty 0.

---

## Bottlenecks

| # | Where it breaks | What you do |
|--|--|--|
| 1 | Recomputing every holder on every tick | Do not. Multiply on the client, or once per second on the gateway, from qty you already have |
| 2 | 9:15 read spike on Postgres | Redis position cache. Quote set is in gateway memory, so the GET does not MGET Redis for every symbol on every call |
| 3 | Caching the **rupee value** | A price move or a NAV publish invalidates millions of keys. Cache positions only |
| 4 | `UPDATE … WHERE symbol = ?` on a user-sharded database | Corporate action is an event. Each shard updates its own rows |
| 5 | Fill consumer lag | Qty on the page lags the fill. Alert on `holdings.updated` lag. The order screen can be ahead of the portfolio. Say that, then fix the lag. Do not read the exchange on the GET |
| 6 | One hot user key | A single `portfolio:{userId}` is one small value. No hot key. The hot data is the **quote** set, already handled in question 1 |

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **Duplicate fill event** | Qty must not double | `fill_id` unique. Second apply is a no-op |
| **Outbox published, cache writer down** | Next GET might still be the old Redis list | Writer retries. GET after the client's FILLED refetch: if you do not trust the cache, version it (`positionsVersion` on the user row). Cached version ≠ Postgres version → rebuild. Version bumps in the **same** transaction as the qty update |
| **Redis positions down** | Page slower, not wrong | Read Postgres. Prices still from the gateway quote cache |
| **Postgres down** | | If Redis has the position list, show it with "positions as of {updated_at}". If both are down, fail the page. Do not show an empty portfolio. Empty and "unknown" are different |
| **Price feed stale** | Values delayed, qty correct | Show the exchange timestamp from question 1. Do not fail the holdings list |
| **NAV file late or missing** | MF value uses yesterday, with yesterday's date | Do not block the equity lines on the NAV job |
| **Split applied twice** | Qty would double | Unique `(action_id, user_id, instrument)` |
| **User bought on NSE, price read from BSE** | Wrong value | Instrument id carries the exchange, same key as `quote:{ex}:{sym}` |
| **Cache rebuilt from a replica that has not caught up** | User does not see a fill they just got | Rebuild from the **primary**, or from a replica that is past the fill's commit version. Do not fill the cache from a lagging read |

**Single points of failure**

- Postgres primary for a user shard. Mitigate with a replica and a small number of shards so one primary is not all 10M users. Fail the shard rather than serve guessed qty.
- The fill consumer. Lag is visible. It is not a second writer of qty. One consumer group, idempotent apply.

---

## Spike and scale

**9:15** is a **read** spike. Fills are not the peak yet.

- Position cache warm from the night before. Most users' qty did not change overnight.
- Portfolio API pods scale on GET QPS.
- Quote cache is already warm because the price feed is up before the open.
- MF NAV does not move at 9:15.

**NAV publish (~22:00)** is a write of thousands of `nav:{scheme}` keys, then the next GET picks them up. No thundering herd, because position caches stay valid.

**A split in RELIANCE** is a batch over holders, shard by shard, idempotent. The user who opens the app mid-job may still see the old qty until their shard finishes. `corporate_actions_applied` plus the version bump makes the page flip once, not twice.

**10× users (100M):** 10× holding rows is still tens of GB. Add shards on `user_id`. Read QPS is 10× GETs of a small Redis value plus an in-memory quote table. The tick path still does not recompute portfolios.

**10× fills** is still a few thousand applies/s of one row plus one cache replace. The unique `fill_id` is the scale limit you care about, not Kafka throughput.

**100×** still does not mean 100× price computations on the server. It means more shards and more API pods. The multiply stays on the client.

---

## Drill-downs

**Why not store the current value in Redis and refresh it?** Every tick or every NAV becomes a cache invalidation. You end up rewriting millions of values because one price moved.

**The interviewer wants the total pushed on a socket.** Only for sockets that are on this screen. The gateway has the position list from the GET. It applies the coalesced price from question 1 and emits one frame a second. Postgres and Redis are not in that loop. When a fill happens, push a position refresh (the new qty), then continue multiplying.

**Read/write ratio.** Say ~10k reads/s at the open against ~100 writes/s of holding rows. Cache the read. Make the write idempotent. Do not use the same store for ticks and for qty.

**Shard key.** `user_id`. A portfolio is one user's rows, and the page always loads one user. Sharding by symbol makes every page a scatter-gather and makes the fill's transaction cross shards.

**Corporate action.** Event per action. Each user shard applies it to local rows. Bonus and split change qty and average so the value is unchanged. Dividend is cash. That is the wallet, not this table.

**Two pods rebuild the cache at the same time.** Both read Postgres and SET the same JSON. Last write wins and the content is the same. No lock.

**User sells everything.** Qty becomes 0. Drop the line. Cache replace includes the delete. Do not leave a ghost line because Redis was not updated.

**Intraday product (MIS).** Same table, `product` column so CNC and MIS do not average together. Square-off (question 5) sets MIS qty to 0 through the same fill path. This page does not square anyone off.

**Monitoring**

- `holdings.updated` consumer lag. This is "the page is behind the fill".
- Cache version mismatches (rebuild rate). A spike means the writer is losing to reads, or a bug is invalidating everyone.
- Portfolio GET p99, Postgres qps per shard, error rate.
- % of equity responses whose quote `exTs` is older than 2 s. That is a price-feed alert, page them there.
- NAV age during the evening window. Alert if today's NAV is missing past the usual publish time. Do not page at 9:15 for NAV.

---

## One-pass script

1. 10M users, ~24M holding rows, ~10k page opens/s at 9:15, ~100 fills/s. Reads dwarf writes.
2. Postgres qty, sharded by user. Redis stores positions, not rupee value. Price comes from question 1. NAV is one key per scheme per day.
3. A tick never recomputes holders. The open screen multiplies `qty × ltp` from the feed socket.
4. A fill updates qty once (`fill_id`), bumps a version, and replaces that one user's cache via the outbox.
5. Stale price: show it. Unknown qty: do not show an empty portfolio.
6. 10× is more user shards and more GET pods. It is not 10× tick processing.
