# 1 — Real-time stock price feed

Retail app. Users see last traded price (LTP) for a watchlist or a stock page. Prompt scale: **10M users**. This doc is the display feed, not order matching. GTT and square-off read the **same Kafka topic** later, with their own consumer group. They are not designed here.

**60-min board:** requirements → numbers → diagram → fan-out + failures → 10× and alerts.

---

## Functional

- Live LTP, day OHLC, volume for NSE/BSE symbols the user subscribed to.
- Snapshot on connect, then deltas.
- Subscribe and unsubscribe while the socket stays open (stock page → one symbol, watchlist → many).
- Show exchange timestamp. If the quote is old, show it as delayed. Never show a blank price if we still have a last value.
- Market closed: serve the last close. No fake ticks.

Out of scope: order placement, GTT, alerts, full market depth. Candle history is question 22, on this same topic. The quote path still drops an older tick. The candle path files that tick into its minute.

## Non-functional

| | Choice |
|--|--|
| Latency | **1–2 s** behind the exchange is acceptable on the mobile app. Say this out loud. The trading terminal can be a tighter path later. |
| Consistency | **Last write wins per symbol**, using the exchange timestamp. A missed intermediate tick is fine. A tick applied twice is fine. An **older** tick overwriting a newer one is not. |
| Availability | Prefer a **stale price with a timestamp** over refusing to answer. |
| Ordering | Per symbol only. RELIANCE and TCS do not need a global order. |
| Durability | A tick is not money. Kafka retains hours so a restarted gateway can catch up. Postgres is not on this path. |

CAP for this system: **AP**. Availability of the last known price beats a perfectly fresh price.

---

## Back-of-envelope

State the assumptions before the boxes.

| Input | Number | Why |
|--|--|--|
| Registered users | 10M | Prompt |
| Peak sockets | **1M** (10%) | Market open. 10M sockets is not the design |
| Sockets that are actually on screen | **400k** | The other ~600k are connected but background. **No tick push** to them |
| Symbols | **2,500** | NSE cash + indices. F&O is the same pipe, more keys |
| Subscribed symbols per live user | **8** | One stock page is 1. A watchlist is ~15. 8 is the blend |
| Inbound ticks | **~7k/s** steady, **~15k/s** on a violent day | 500 hot names × 10–20/s + ~2,000 cold names × 1/s |
| Push cap | **At most 2 pushes/s per symbol per user** | Coalesce ~500 ms. Send the **latest** price only |

**Inbound is small.** 15k messages/s × ~200 bytes ≈ **3 MB/s** into Kafka. One broker topic handles this. Do not spend the interview scaling ingest.

**Fan-out is the bottleneck.**

```text
400k live users × 8 symbols × 2 pushes/s = 6.4M pushes/s
× ~80 bytes ≈ 500 MB/s cluster-wide
```

Gateways hold **~25k sockets** each → **~40 pods** at 1M sockets (live users are a subset of those sockets).

```text
6.4M / 40 ≈ 160k pushes/s per gateway
```

That is the number you design to. Levers if a pod falls behind: coalesce to 1/s, batch every symbol update for a user into **one** WebSocket frame, add gateway pods.

**Redis quote store** is tiny: 2,500 hashes × ~300 bytes ≈ **1 MB**.

**Kafka retention, 6 h:** 15k/s × 200 B × 6 × 3600 ≈ **65 GB**. Enough to replay after a dispatcher restart. Not a system of record.

**What 10× means here:** 10× users → 10× **sockets and fan-out**. The exchange does not emit 10× more symbols. Inbound ticks stay in the same order of magnitude. Scale the gateway tier, not the ingest tier.

---

## APIs

**WebSocket `wss://feed/v1/stream`** (foreground app)

| Client → server | Server → client |
|--|--|
| `subscribe {symbols[]}` | `snapshot {symbol, ltp, o, h, l, c, vol, exTs}` |
| `unsubscribe {symbols[]}` | `tick {symbol, ltp, vol, exTs}` batched |
| `ping` | `pong` |

On subscribe, snapshot first, then deltas. Batch ticks for that user into one frame every coalesce window.

**HTTP** (background, or a client that will not hold a socket)

- `GET /v1/quotes?symbols=NSE:RELIANCE,NSE:TCS` → same fields as the snapshot. Cache **200 ms** at the gateway. Do not put a 30 s CDN TTL on LTP.

**Not on this request path:** Postgres, the exchange, Kafka.

---

## Architecture

```text
Exchange / vendor feed
        │  (you do not let NSE write into your Kafka)
        ▼
   Ingest  (one active writer per exchange, one hot standby)
        │  key = symbol
        ▼
   Kafka  md.ticks          partition key = symbol, ~32 partitions
        │
        ├─ consumer group "quotes"  → Redis quote:{ex}:{sym}   (snapshot source)
        │
        └─ consumer group "dispatch" → only gateways that have this symbol
                    │
                    ▼
            WS gateway fleet  (local map: symbol → sessions on THIS pod)
                    │
                    ▼
                 phones
```

```mermaid
flowchart LR
  EX[Exchange feed] --> ING[Ingest]
  ING --> K[[md.ticks]]
  K --> Q[Quote writer]
  Q --> R[(Redis quotes)]
  K --> D[Dispatcher]
  GSET[(Redis symbol to gateways)] --> D
  D --> GW[WS gateways]
  GW --> U[Apps]
  U -->|subscribe| GW
  GW -->|snapshot| R
```

**Why this shape**

1. **Ingest** is the only producer. Two writers for one exchange will reorder ticks. Active/passive, not active/active.
2. **Kafka key = symbol** so one symbol stays ordered. Partition count is ~32, **not** 2,500. One partition per symbol makes rebalance the outage.
3. **Two consumer groups** on `md.ticks`. Quote writer and dispatcher fail independently. A slow gateway must not stop Redis updates.
4. **Subscriptions live on the gateway**, in memory: `symbol → session ids on this pod`. Redis only stores `symbol → set of gateway ids` (dozens of ids, not millions of sessions). A hot symbol must not be one giant Redis set of user ids.
5. **Dispatcher** reads a tick, looks up gateway ids, forwards to those pods. Pods with zero subscribers for RELIANCE never see RELIANCE.
6. **Coalesce on the gateway**, per session, per symbol: keep the newest tick, flush on a timer. Dropped intermediate prices are the product.

**Rejected:** Redis pub/sub as the bus. It has no replay, and every subscriber to a channel gets every message. A restarted gateway cannot catch up.

**Connect path**

1. LB places the socket on a gateway. Sticky by connection, not by user, is enough.
2. Client subscribes.
3. Gateway reads Redis quotes for those symbols (snapshot) and registers itself in `symbol → gateways`.
4. Later ticks arrive only if this pod is in that set.

**Background app:** socket may stay up for fast resume. Tick push is off until the app is foreground. Otherwise the 600k idle sockets dominate the 6.4M number.

---

## Data

| Store | What | Key |
|--|--|--|
| Redis hash `quote:{ex}:{sym}` | ltp, open, high, low, prev close, volume, exchange ts, ingest ts | One key per symbol. Lua update: apply only if `exTs >= stored exTs`. High/low updated in the same script |
| Redis set `gates:{ex}:{sym}` | gateway ids that currently have ≥1 subscriber | SADD on first local subscriber, SREM when the local count hits 0 |
| Gateway memory | `symbol → sessions`, send buffer per session | Lost on pod death. Client reconnects and snapshots |
| Kafka `md.ticks` | the log | Key `ex:sym`. Value is the tick. Retention ~6 h |
| Postgres `instruments` | symbol, exchange, lot size, tradable flag | **Not** prices. Thousands of rows |

No tick table in Postgres. Writing 15k rows/s of LTP is the wrong bottleneck.

---

## Consistency

- **Per symbol, timestamp order.** Quote writer and gateway both ignore a tick whose `exTs` is older than what they already applied.
- **At-least-once Kafka.** A redelivered tick with the same or older `exTs` is a no-op. You do not build exactly-once for prices.
- **Snapshot then delta.** The snapshot is the Redis value at subscribe time. Deltas after that can repeat a price; the client replaces by `exTs`.
- **Cross-symbol:** no snapshot isolation. RELIANCE can be 200 ms newer than TCS on the same screen. Fine for a watchlist.
- **Two exchanges:** `NSE:RELIANCE` and `BSE:RELIANCE` are different keys. Never merge the book by ticker string alone.

---

## Bottlenecks

| # | Where it breaks | What you do |
|--|--|--|
| 1 | **Fan-out**, not ingest | Coalesce, batch frames, push only to foreground sessions, add gateway pods |
| 2 | One hot name (NIFTY, RELIANCE) on every watchlist | Still one Kafka partition for that symbol (ordered, and a single partition can hold 15k/s). Spread the **sockets** across gateways so no pod writes that symbol to all 300k users |
| 3 | `symbol → all userIds` in Redis | Don't. Gateway-local sessions. Redis holds gateway ids only |
| 4 | Slow phone | Cap the per-session send buffer. Drop to the latest tick. If the buffer stays full, disconnect that socket. One slow client must not stall the event loop for the pod |
| 5 | Quote Redis | 2,500 keys is not a scale problem. Miss path is "wait for snapshot", not Postgres |
| 6 | Ingest CPU on a burst | 15k/s is one process. Scale **up** ingest only if you take full depth later. Don't autoscale ingest horizontally (two writers reorder) |

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **Ingest process dies** | Prices freeze, timestamp ages | Standby ingest promotes. If no tick for a symbol for N seconds **during market hours**, mark `delayed`. Keep showing last LTP |
| **Vendor feed silent, process is up** | Same stale banner | Alert on `now - max(exTs)` per exchange. Do not invent prices. Optional second vendor is a later hook, still **one** active producer into Kafka |
| **Kafka lag on dispatch** | Prices late but moving | Quote writer is a **different group**, so HTTP snapshot can stay fresher than a lagging socket. Client snapshot-on-reconnect catches up. Alert on consumer lag |
| **Redis quotes down** | New snapshots fail | Gateways serve the last price they already applied in memory. Subscribe returns that, with `delayed` if ingest ts is old. Restore Redis by replaying Kafka from the last committed offset (6 h retention) |
| **One gateway pod dies** | That pod's sockets drop | Client reconnects through LB, subscribes, gets a Redis snapshot. In-memory sessions on the dead pod are gone. `gates:{sym}` entries expire (TTL refresh via heartbeat) so the dispatcher stops sending to a dead pod |
| **Duplicate tick** | Nothing | Same `exTs` or older → drop |
| **Tick from the past after a restart** | Nothing | Same `exTs` check. Replay is safe |
| **Deploy / mass reconnect** | Connect storm | Pre-warm pods **before** 9:15 and before a rollout. Snapshot reads are 2,500 hot keys, but 1M reconnects at once will crush Redis. Stagger: jittered reconnect (0–30 s), snapshot batching, coalesce loosened to 1/s for the first minutes |
| **Client subscribes to 500 symbols** | Would blow fan-out | Cap subscriptions per socket (example: 50). Watchlist product limit matches the cap |

**Single points of failure you must name**

- Ingest is deliberately **one active writer**. Mitigate with a hot standby and a feed-lag alert, not with two concurrent producers.
- Kafka and Redis are multi-node. A gateway is stateless. The LB has more than one node.

---

## Spike (market open, ~9:15)

Two spikes stack, and they are different:

1. **Connect storm.** Hundreds of thousands of sockets in a few minutes. This is LB + gateway + Redis snapshot. It is **not** a Kafka problem.
2. **Tick burst.** Hot names jump from ~10/s toward ~20/s. Inbound still well under 20k/s.

**Before the open (standing capacity, not a reaction):** gateway count sized for 1M sockets, not for the midday 300k. Ingest standby already warm.

**During the open, if gateways fall behind:**

- Coalesce window **500 ms → 1 s** (automatic, from send-buffer depth or lag).
- One frame per user per window, all dirty symbols inside it.
- Shed background sockets' pushes first (already the steady-state rule).
- Refuse new subscriptions above the cap. Do not drop an existing LTP.

**After 9:30:** most of the connect storm is over. Tick rate stays elevated; fan-out stays the limit. Scale gateway pods on **connection count** and **outbound queue depth**, not on CPU alone (a WS server often dies in queues before CPU).

**10× users (100M registered, ~10M peak sockets):** ~400 gateway pods if the pod size stays 25k. Kafka ingest unchanged. Split the dispatcher by symbol hash if one dispatch consumer cannot read 15k/s and fan gateway-ids in time (it can, at this size; say the split only at 10×). Redis quote data is still megabytes; **snapshot QPS** on reconnect is the Redis risk, so reconnect jitter stays.

**100×** is not 100× Kafka. It is 100× connection tier + stricter coalesce (1 s for everyone except a small paid terminal tier on its own gateway pool).

---

## Drill-downs

**Why not poll every 2 s?** Poll of 400k users × 8 symbols is the same read load and the price is always up to 2 s staler, with no coalesce control. Polling is the fallback for a client that cannot hold a socket, not the primary path.

**WebSocket vs SSE.** WebSocket because the client must also send subscribe and unsubscribe. SSE is server → client only. Fine as a fallback, not as the main API.

**Why Kafka if Redis pub/sub is "real time"?** Pub/sub drops messages when a subscriber is gone and cannot replay. A gateway deploy would permanently miss the ticks published during the restart. Kafka is the buffer and the replay. Redis is the latest-value cache.

**Can two quote writers run?** Yes, same consumer group, different partitions. They will not both write the same symbol, because the symbol key sticks to one partition. Two **ingests** writing the same symbol is the thing you forbid.

**Exactly once?** No. Last `exTs` wins. Say that before they ask.

**How does a new gateway get the price before the next tick?** From Redis, not from Kafka. Kafka is the stream of changes. Redis is the current value. A symbol that does not trade for ten minutes still has a price.

**User sees a price, places an order, fill is different.** Expected. This feed is coalesced and up to ~1–2 s behind. The order path (question 3) must not trust the UI price as the fill price. Mention the split. Do not redesign OMS here.

**Multi-exchange.** `ex:sym` everywhere: Kafka key, Redis key, client payload. BSE ticks must not move an NSE LTP.

**Monitoring (close the round on this)**

- Ingest: age of last tick per exchange. Page if market is open and age > a few seconds.
- Kafka: consumer lag for `quotes` and `dispatch`, separately.
- Gateway: open sockets, outbound queue depth, ticks dropped by coalesce, slow-client disconnects.
- Redis: snapshot p99, error rate.
- Product: % of sessions whose newest `exTs` is older than 2 s.

---

## One-pass script

1. 10M users, **1M sockets**, **400k live**. Latency budget 1–2 s. Stale-with-timestamp beats blank.
2. Inbound ~10k ticks/s. Fan-out ~6M pushes/s if you are careless. Coalesce to 2/s and skip background sockets.
3. Draw ingest → Kafka (key = symbol) → Redis quotes **and** dispatcher → gateways → sockets.
4. Deep dive they will pick: fan-out index (gateway-local sessions), `exTs` ordering, pod death + reconnect snapshot.
5. Open spike = connect storm + a small tick burst. Scale gateways. Do not add a second ingest writer.
6. Alerts: feed age, both consumer lags, gateway queue depth.
