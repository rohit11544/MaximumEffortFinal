# LLD revise — mental model (before you code)

One screen per problem: **what to get right in design**. Add rows as we finish each drill.

---

## 01 — Brokerage calculator

- **Base brokerage** = broker fee from **plan + segment** only; **STT** on **sell** by segment (not 0.01% everywhere); **GST 18% on base brokerage only**; **₹10** txn per trade.
- **Buy** → usually **₹0 charges** (clarify); **invalid** = bad amount/enums → fail, not “buy is illegal.”
- **Enums:** `Plan`, segment (`TradeType` / `EQUITY_*`), **`TradeAction` BUY/SELL** (don’t call side `TradeType`).
- **Varying step:** `BrokerPlan` + **`planFor(trade.plan)`** per trade; service returns **`ChargeBreakdown`**; **no state, no locks**.

---

## 02 — Wallet / ledger

- **`Wallet`** = `userId` + **balance** + **`Ledger`** (append-only txn list); **`Transaction`** = immutable row; same **per-wallet lock** for balance + ledger + idempotency in `process()`.
- **`Map<idempotencyKey, Transaction>`** (global) for **O(1) dedupe** — same result on retry (including **failed insufficient-funds**); don’t scan the ledger for keys.
- **Flow (per user, one lock):** idempotency hit → return; else validate → debit/credit balance → append ledger → put idempotency map. **`DEPOSIT`/`RECEIPT` = credit; `WITHDRAW`/`EXPENSE` = debit.**

---

## 03 — Stock broker + matching

- **Order book per symbol:** **bids** = best **highest** buy price first; **asks** = best **lowest** sell first → `TreeMap<price, Deque<Order>>` (buy map reversed). **FIFO only inside the same price level** (deque), not one global queue per side.
- **Match when** `bestBid >= bestAsk`; **partial fill** → trade `min(qty)`; **remainder stays on book** with reduced qty. **`placeOrder` adds to book then runs matching** — no external “live feed” for MVP (last trade price = band reference).
- **`Order`** (id, userId, symbol, side, limitPrice, **remainingQty**, status); **`MatchRecord`** for history. **Buy:** lock/check **cash** (price×qty); **sell:** lock/check **holdings**; on trade move **cash + shares**. **Cancel** = remove open order from its price deque. **Lock:** per **symbol** book (or one engine), then both users’ wallet/holdings.

---

## 04 — Scalable cache

- **`EvictionPolicy`** (FIFO / LRU / **LFU**) + **`Cache`**; **`ReentrantLock` per cache instance** on get/put/evict — not global.
- **LFU:** `keyToFreq` + `freqToKeys` (`LinkedHashSet` per freq); evict from **`minFreq` bucket** — first key in `for (K v : bucket)` = oldest in that bucket (tie-break).
- **LRU:** `LinkedHashMap(…, accessOrder=true)` — first key = least recently **accessed** (not the same as `LinkedHashSet` insertion order).
- **Ordering cheat sheet:** footer in `04-scalable-cache/ScalableCache.java` (HashSet vs TreeSet vs LinkedHash*).

## 05 — Splitwise

- **`SplitwiseService`** → `Map<groupId, GroupLedger>`. **`GroupLedger`**: per-group **`netBalanceCents`** + **`ReentrantLock`**.
- **`addExpense` / `getBalances` / `simplify(groupId)`** → **`Settlement`** list (heap greedy). **`SplitStrategy`** default equal; **`setSplitStrategy`**. Per-group lock.

## 06 — Notification

- **`NotificationService`**: **`submit`** → **`PriorityBlockingQueue`** → **one worker** (`drainQueue`: take → dedupe → send); **`ChannelType`** vs **`NotificationProvider`**.
- **Dedupe:** `dedupeKey` → `inFlight` then send → `sent`; duplicate while in flight or after sent → **drop** (continue loop).
- **`dedupeLock`:** only around **set** updates (`sent` / `inFlight`) — **never** hold across `provider.send()` (slow I/O).
- **Why unlock before send (this JVM):** other threads can update/check dedupe without waiting for SMS/email; with **one worker**, main win is **don’t mutex during I/O** + ready for **multiple drain workers**.
- **Multiple workers:** each runs take → short dedupe claim → unlock → send; parallel sends for **different** keys; same key blocked by **`inFlight`/`sent`**.
- **Scale-up (verbal):** hand send to **thread pool** / async — keep **`inFlight` until send completes**, then `sent` or clear in flight; queue drained faster than sync send on worker.
- **Multi-instance:** in-memory sets **per JVM** — production dedupe = **Redis** (atomic claim), still **short claim**, send outside long lock.
- **Queue:** **`take()`** not `poll`+`isEmpty` (empty startup). **PriorityBlockingQueue** = HIGH before LOW; not **DelayQueue** (that’s time-until-ready, e.g. cache TTL).
- **Patterns:** Strategy = provider per channel; not Observer (channels on request). Failover = try next provider — extension only.

## 07 — Rate limiter

- **`RateLimiterService`**: **`LimitDimension`** USER vs IP → `clientKey`; **`allowRequest`**. Per-user **`setStrategyForUser`** (runtime/config).
- **Strategy:** **`TokenBucketStrategy`**, **`SlidingWindowLogStrategy`**, **`FixedWindowStrategy`**; **`RateLimitStrategyFactory`**. Per-key **`ReentrantLock`** in state map — no global lock.

## 08 — Parking lot

- **`ParkingLotService`**: levels → spots; **`park` / `unpark`**; **`spotByPlate`** (ConcurrentHashMap).
- **Per-spot `ReentrantLock`** — concurrent across different spots. **Strategy:** **`HourlyFeeStrategy`**, **`FlatFeeStrategy`**, **`NearestFreeSpotStrategy`**.

## 09 — Portfolio tracker

- **`PortfolioService`** → **`UserPortfolio`** → **`SymbolHoldings`** (lots deque). **`buy` / `sell` / `getHoldings`**.
- **Strategy:** **`FifoSellLotStrategy`**, **`LifoSellLotStrategy`**. **`ReentrantLock` per symbol per user** — concurrent across users/symbols.

## 10 — Price alerts

- **`PriceAlertService`**: index by **symbol** → **`SymbolAlertBook`**. **`onTick`** evaluates rules, **one-shot** `triggered`.
- **Strategy:** **`AboveThresholdRule`**, **`BelowThresholdRule`**. **Observer:** **`AlertListener`**. Per-symbol lock — concurrent across symbols.

## 11 — Music shuffle

- **`MusicShuffleService`** → **`PlaylistPlayer`** per userId. **`next()`** no repeat until cycle ends, then reset.
- **`CycleShuffleStrategy`**: `Collections.shuffle` per cycle, pop queue. Lock per player. Factory for OCP.

## 12 — Cricinfo scoreboard

- **`CricinfoService`** → **`MatchScoreboard`** per **matchId**. Append-only **`eventLog`**; **`replay()`** rebuilds state.
- **Observer:** **`ScoreObserver`**. **Strategy:** legal vs **extra** delivery scoring. Per-match lock — concurrent across matches.

## 16 — Pub-sub (Kafka-shaped)

- **`MessagingBroker`**: **`createTopic`**, **`publish`**, **`poll`**, consumer **`createConsumerGroup` / join / rebalance`**, **`commitOffset`**.
- **`Topic`** → **`Partition`** append log + offset; **`key` → `floorMod(hash, N)`** (ordering per key in one partition).
- **`ConsumerGroup`**: shared offset per partition; **round-robin rebalance** → **`partitionsByConsumer`** (member → partition ids); **`pollAssigned`** = pull + commit (at-least-once story). Not the same as **06** (push channels).

## 17 — Transactional KV

- **`GlobalKeyValueStore`**: **`HashMap` + `ReentrantReadWriteLock`**; **`applyBatch`** on root commit (one write lock).
- **`TransactionalKeyValueStore`**: **`ThreadLocal<Deque<Map>>`**; **`begin` / `commit` / `rollback`**; nested commit → **`putAll`** to parent.
- **`TOMBSTONE`** on **`remove`** in txn; **`get`** scans stack top→bottom then global. No TTL here — see ME **`TransactionalKVStore/`** or eviction in **04**.

## 18 — Delay task scheduler

- **`DelayTaskSchedulerService`**: **`schedule(Runnable, delayMs)`** → taskId; **`cancel(taskId)`** soft-delete.
- **`DelayQueue<ScheduledJob>`** + daemon **`take()`** (like **04** expiry wake); **`nanoTime()`** for run time.
- Worker pool runs task; recurring / PQ+Condition version in ME **`DelayedTaskScheduler/`** (verbal only here).

## 19 — Cart CRUD

- **`CartService`** + **`ProductCatalog`**; per-user **`Cart`** = `Map<sku, qty>` + **`ReentrantLock`**.
- **`addItem`** (merge qty), **`updateQuantity`** (0 = remove line), **`removeItem`**, **`subtotalCents`**, **`totalCents`** after **`DiscountStrategy`** (`DiscountStrategyFactory.percent` / `flat`). No reserve on add.
- Checkout / hold / pay → **14**; payment gateway → **13**.

## 20 — Elevator (skim)

- **`ElevatorCar`**: **`stopsAbove` / `stopsBelow`** (`TreeSet`), **`step()`** one floor, **`Direction`** UP/DOWN/IDLE.
- **`ElevatorController.pressFloor`** → split stops vs **`currentFloor`**. Multi-car + **`DispatcherStrategy`** → ME **`ElevatorSystem/`** (verbal only).

## 21 — Issue tracker (skim)

- **`IssueTrackerService`**: **`create`**, **`assign`**, **`transition`**; **`Workflow`** = **`Map<IssueStatus, List<IssueStatus>>`** of legal next states.
- **Guard (in code):** **IN_PROGRESS** requires assignee. Full ME: **`TransitionGuard`**, Observer, audit → **`IssueTracker/`**.

## 22 — Social chat (skim)

- **`ChatService`**: **`createRoom`**, **`send(roomId, senderId, text)`**, **`history(roomId, limit)`** → **`ChatRoom`** (members + append-only **`ChatMessage`** list).
- **Send** requires membership; per-room **`ReentrantLock`**. Push/offline/receipts → ME **`SocialChat/`** (verbal).

## 23 — Ride sharing (skim) — last optional #

- **`RideSharingService`**: **`registerDriver`**, **`requestRide`**, **`matchRide`** (**`NearestAvailableDriverStrategy`**) or **`accept`**, **`complete`**, **`cancel`** (REQUESTED only).
- **`RideStatus`** REQUESTED → ON_TRIP → COMPLETED; **`DriverStatus`** AVAILABLE ↔ ON_TRIP; lock **ride + driver** on assign/complete. Grid/pricing/trip FSM → ME **`RideSharing/`** (verbal).
