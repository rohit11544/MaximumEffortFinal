# Grow — Machine coding (LLD) · prep plan

**Official round:** 120 min · runnable Java · diagram → MVP ~90 min → debrief (SOLID, OCP, concurrency).  
**Your prep:** **3 days × 10 h** · code every problem below until **midnight-ready**.

**Per problem folder:** `README.md` + code — **`01` uses `code/Main.java` (ATM style)**; others still `Solution.java` · `SolutionTest.java` until migrated.  
**Java / C++ / SOLID crib:** [`JAVA_INTERVIEW.md`](./JAVA_INTERVIEW.md).

**Any question (not in list):** [`MASTER_LLD.md`](./MASTER_LLD.md)  
**Design one-liners before code:** [`REVISE.md`](./REVISE.md)  
**DSA (done):** [`../../companies/grow/dsa/README.md`](../../companies/grow/dsa/README.md)

---

## Two-phase coding order (use this now)

**Phase 1 — Grow product / fintech (code first, working `main` + locks where needed)**  
Interview reports cluster here; variants stay on-platform (charges, wallet, orders, holdings, alerts, shuffle, scoreboard).

| Order | # | Folder | Focus |
|-------|---|--------|--------|
| 1 | 01 | [`01-brokerage-calculator`](./01-brokerage-calculator/) | `BrokerPlan`, breakdown, `code/Main.java` |
| 2 | 02 | [`02-wallet-ledger`](./02-wallet-ledger/) | Balance + ledger + **idempotency** + per-wallet lock |
| 3 | 03 | [`03-stock-broker-matching`](./03-stock-broker-matching/) | Order book, FIFO, partial fill |
| 4 | 09 | [`09-portfolio-tracker`](./09-portfolio-tracker/) | FIFO lots, realized P&L |
| 5 | 10 | [`10-price-alerts`](./10-price-alerts/) | Rules + trigger (fintech tie-in) |
| 6 | 11 | [`11-music-shuffle`](./11-music-shuffle/) | Shuffle / playlist logic |
| 7 | 12 | [`12-cricinfo-scoreboard`](./12-cricinfo-scoreboard/) | Innings, overs, score state |

**Phase 2 — Syllabus & classic patterns (after Phase 1)**  
Official Grow syllabus + LC; you already have deeper copies under `MaximumEffort/` — re-implement **interview-sized** here.

| Order | # | Folder | Focus |
|-------|---|--------|--------|
| 1 | 04 | [`04-scalable-cache`](./04-scalable-cache/) | `EvictionPolicy`, thread-safe |
| 2 | 05 | [`05-splitwise`](./05-splitwise/) | `SplitStrategy`, balances |
| 3 | 06 | [`06-notification-service`](./06-notification-service/) | Channels, observer / fallback |
| 4 | 07 | [`07-rate-limiter`](./07-rate-limiter/) | Token bucket / sliding window |
| 5 | 08 | [`08-parking-lot`](./08-parking-lot/) | Spots, pricing strategy |

**Phase 3 — Hold + payment idempotency (after Phase 2, optional depth)**

| Order | # | Folder | Focus |
|-------|---|--------|--------|
| 1 | 13 | [`13-payment-gateway`](./13-payment-gateway/) | Adapter, idempotency key + fingerprint |
| 2 | 14 | [`14-shopping-cart`](./14-shopping-cart/) | Reserve + cart TTL, pay attempt id |
| 3 | 15 | [`15-reservation-system`](./15-reservation-system/) | Seat hold TTL, confirm attempt id |

**Phase 4 — Async / messaging (optional depth)**

| Order | # | Folder | Focus |
|-------|---|--------|--------|
| 1 | 16 | [`16-pubsub-messaging`](./16-pubsub-messaging/) | Topic, partitions, consumer group, offset commit |
| 2 | 17 | [`17-transactional-kv`](./17-transactional-kv/) | Txn stack, tombstone, atomic root commit |
| 3 | 18 | [`18-delay-task-scheduler`](./18-delay-task-scheduler/) | DelayQueue, schedule, cancel, worker pool |
| 4 | 19 | [`19-cart-crud`](./19-cart-crud/) | Add/remove/update qty, subtotal (no checkout) |
| 5 | 20 | [`20-elevator`](./20-elevator/) | One car, stop queues, step (skim) |
| 6 | 21 | [`21-issue-tracker`](./21-issue-tracker/) | Create, assign, status workflow (skim) |
| 7 | 22 | [`22-chat-app`](./22-chat-app/) | Room send + history (skim) |
| 8 | 23 | [`23-ride-sharing`](./23-ride-sharing/) | Request, match, complete (skim) — **last** |

| Phase | Problems | Suggested coding time |
|-------|----------|------------------------|
| **1** | 7 | ~18–22 h (timed mocks on 01–03) |
| **2** | 5 | ~12–14 h |
| **3** | 3 | ~6–8 h |
| **4** | 4 | ~6–7 h |

**Prep intent (LLD only):** Code **Phase 1 completely**, then **Phase 2**. Optional **Phase 3** for tatkal-style hold + idempotent pay; optional **Phase 4** (**16**–**23**, **23** last) for pub-sub, transactional KV, delay scheduler, cart CRUD, and skim drills. No HLD in this round — one runnable Java design per folder. Use [`REVISE.md`](./REVISE.md) + [`MASTER_LLD.md`](./MASTER_LLD.md) for any twist not in the list.

---

## The 12 questions (what you might be asked — LLD wording)

| # | One-line prompt |
|---|-----------------|
| 01 | Compute **per-trade charge breakdown** (plan × segment, STT, GST, fees). |
| 02 | **Multi-user wallet**: credit/debit, types, **idempotency**, thread-safe balance. |
| 03 | **Limit order book**: match buy/sell, best price, FIFO, partial fills, wallet/holdings checks. |
| 04 | Fixed-size **cache**: get/put, pluggable **FIFO/LRU** eviction, concurrent access. |
| 05 | **Splitwise**: group expense, split strategy, who owes whom. |
| 06 | **Notify** user on channel(s); optional provider retry. |
| 07 | **Rate limit** client/key (token bucket or sliding window). |
| 08 | **Parking lot**: park vehicle, spot fit, fee strategy. |
| 09 | **Portfolio**: buy/sell with **FIFO lots**, realized P&L on sell. |
| 10 | **Price alert**: on tick/price update, notify users (no auto-order). |
| 11 | **Music shuffle**: fair/random play without repeats (rules per prompt). |
| 12 | **Cricket scoreboard**: balls, overs, wickets, innings state. |

---

## Grow equity variants (LLD only — not separate syllabus)

If they extend **03** or **10** in the same 2 h slot, it is usually one of these **in-process** designs (no Kafka/OMS lecture):

| Variant | LLD idea |
|---------|----------|
| **GTT** | Store trigger rule; `onPrice(symbol, price)` → if met, **place one limit order** (reuse 03); trigger once. |
| **Market order** | Walk the book at best opposite price until qty filled. |
| **Block funds / shares** | On place order, reserve cash or qty; release on cancel/reject. |
| **Order status** | Enum + legal transitions on `Order` (OPEN → PARTIAL → FILLED / CANCELLED). |

**02** already covers **ledger-style wallet**; Grow’s “ledger” in MC is usually **balance + transaction list + idempotency**, not full double-entry unless they say so.

---

## 120-minute room script

| Min | Activity |
|-----|----------|
| 0–10 | Functional + non-functional requirements on paper; confirm MVP |
| 10–20 | Class diagram (entities, service, **interfaces**) |
| 20–110 | Code + `main` demo |
| 110–120 | Debrief: OCP, locks, tests, “Spring/DB later” |

---

## 12 problems (reference index)

| # | Folder | Phase | Grow signal |
|---|--------|-------|-------------|
| 01 | [`01-brokerage-calculator`](./01-brokerage-calculator/) | **1** | **Passed** LC Sep 2026 |
| 02 | [`02-wallet-ledger`](./02-wallet-ledger/) | **1** | **Asked**; idempotency |
| 03 | [`03-stock-broker-matching`](./03-stock-broker-matching/) | **1** | **Passed** LC |
| 09 | [`09-portfolio-tracker`](./09-portfolio-tracker/) | **1** | FIFO lots / Grow blog |
| 10 | [`10-price-alerts`](./10-price-alerts/) | **1** | Fintech + alerts |
| 11 | [`11-music-shuffle`](./11-music-shuffle/) | **1** | LC offer post |
| 12 | [`12-cricinfo-scoreboard`](./12-cricinfo-scoreboard/) | **1** | Cricbuzz LLD |
| 04 | [`04-scalable-cache`](./04-scalable-cache/) | **2** | **EvictionPolicy** |
| 05 | [`05-splitwise`](./05-splitwise/) | **2** | Syllabus + LC |
| 06 | [`06-notification-service`](./06-notification-service/) | **2** | Syllabus |
| 07 | [`07-rate-limiter`](./07-rate-limiter/) | **2** | Syllabus |
| 08 | [`08-parking-lot`](./08-parking-lot/) | **2** | Practice |

**Total ≈ 30 h** (Phase 1 first, then Phase 2).

---

## Suggested schedule (10 h / day × 3)

### Day 1 — Phase 1 (part A)
| Block | Task |
|-------|------|
| 3 h | **01** brokerage timed mock → `code/Main.java` |
| 3 h | **02** wallet + idempotency + locks |
| 3 h | **03** broker matching cold code |
| 1 h | `REVISE.md` + `JAVA_INTERVIEW.md` |

### Day 2 — Phase 1 (part B)
| Block | Task |
|-------|------|
| 2.5 h | **09** portfolio FIFO |
| 2 h | **10** price alerts |
| 2 h | **11** shuffle · **12** cricinfo |
| 3.5 h | Re-run **01 + 02 + 03** cold (no notes) |

### Day 3 — Phase 2
| Block | Task |
|-------|------|
| 2.5 h | **04** cache · **07** rate limiter |
| 3 h | **05** splitwise · **06** notification |
| 2 h | **08** parking lot |
| 2.5 h | Pick weakest Phase 1 folder — full timed mock |

---

## Run tests (no Maven, **Java 8+**)

```bash
cd lld/grow/01-brokerage-calculator/code
javac Main.java && java Main
```

Run all: `for d in lld/grow/*/; do (cd "$d" && javac Solution.java SolutionTest.java && java SolutionTest) || exit 1; done`

---

## Evaluation criteria → folder proof

| Grow criterion | Show in debrief |
|----------------|-----------------|
| Scope / MVP | README “MVP vs extension” in each folder |
| Design | Class list in README before code section |
| Code quality | Small methods, validation |
| OCP | `BrokerPlan`, `EvictionPolicy`, `NotificationChannel`, `SplitStrategy` |
| Concurrency | `synchronized` / `ConcurrentHashMap` in 02, 04, 07 |

---

## Related repo (deeper LLD)

| Topic | `MaximumEffort/` |
|--------|------------------|
| Ledger (double-entry) | `Ledger/` |
| Splitwise | `Splitwise/` |
| Cache | `InMemoryCache/` |
| Pub-sub (fuller) | `PubSubMessagingQueue/` |
| Transactional KV (+ TTL) | `TransactionalKVStore/` |
| Delay scheduler (fuller) | `DelayedTaskScheduler/` |
| Ride sharing (fuller) | `RideSharing/` |
| Broker HLD | `hld/core/Broker App (Groww) — HLD.md` |

Grow solutions are **interview-sized** (single-file or few classes), not full production clones.
