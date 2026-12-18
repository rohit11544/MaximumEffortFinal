# Golden lines — LLD (read before you code)

Two lines that unblock design and concurrency. More context: [`MASTER_LLD.md`](./MASTER_LLD.md).

---

**Lambda:** A short way to write “do this when called” without a whole named class — callbacks are often written that way; lambdas are also used for sorting, streams, and suppliers, not only callbacks.

**Locks:** Use a **per-resource lock** (per user’s wallet, per symbol’s order book, per cache instance) — the **service only coordinates** `lock` / `try` / `finally` / `unlock`. **Never one global lock on the facade**, or every user blocks every other user (thread-safe but not concurrent).

**ConcurrentHashMap:** Each **single** map op (`get`, `put`, `putIfAbsent`) is atomic — not your full **check → debit → put** flow. CHM = registry; wallet lock (or `putIfAbsent` claim) = money + idempotency.

**`final` on a field:** **Fixed reference**, not an immutable collection — `private final Deque<Lot> lots = new ArrayDeque<>()` can **`addLast` / `pollFirst`**; you **cannot** reassign `lots = new ArrayDeque<>()`. Same for `final Map` + `put`/`remove` (portfolio **09**, registries everywhere).

## Practice feedback — 01 Brokerage / `lldPratice/BrokerageCalculator.java`

- **Math:** Regular + STT = **`amount × rate / 100`**; **Pro** = flat ₹ only (no `× amount`). No concurrency needed (stateless). Confirm **BUY** charges vs grow reference; add **validate** if you claim it in FR.

## Practice feedback — 02 Wallet / `LedgerWallet`

- **`wallets.computeIfAbsent(userId, …)`** then **wallet lock** — not `containsKey` + `put` (two wallets for same user).
- **Idempotency inside wallet lock:** `get` → if null apply → `put`; duplicate key **returns same `Transaction`**, not silent `return`.
- **Don’t swallow errors** — `debit` fails → throw or `Result` enum; no `catch` + print only. No idempotency `put` if debit failed.
- **Optional if time:** separate **`Ledger`** class (append-only list); wallet owns balance + ledger (see `02-wallet-ledger/WalletLedger.java`).
- **Interview:** idempotency keys are **globally unique per request** (same key = same user retry); if they ask same key across users → `putIfAbsent` on key before apply.

## Practice feedback — 03 Stock matcher

- **Two locks:** per-**symbol** book lock + per-**user** portfolio lock. CHM on `users` does not protect cash.
- **`settle`:** lock buyer & seller (consistent userId order), **check then debit**; call **before** mutating order qty on fill.
- **Cross-symbol:** parallel books OK; same buyer on two symbols → portfolio lock prevents negative cash.

## Practice feedback — 04 Cache / `lldPratice/ScalableCache.java`

- **`Cache<K,V>` + `EvictionPolicy<K>`:** `K`/`V` on the cache; policy only tracks **keys**; `EvictionPolicyFactory.policyFactory(EvictionKind)` returns `EvictionPolicy<K>`. Implement **FIFO + LFU** (copy grow); eviction in **`put`**: while `size >= maxSize` → **`evictKey()`** then `cacheRegistry.remove` — not inside strategy `onPut`.
- **Lock:** one **`ReentrantLock`** on all methods = **thread-safe, not read-concurrent** (gets block each other); optional **`ReadWriteLock`** for many readers. **`invalidate`:** drop from map only — policy may hold stale keys; OK if evict skips absent keys (see `04-scalable-cache/ScalableCache.java`).

## Practice feedback — 05 Splitwise / `lldPratice/Coding/Splitwise.java`

| Item | Status |
|------|--------|
| `EqualSplitStrategy` + `GroupLedger` lock + `merge` balances | Done |
| `SplitWiseService` + `ConcurrentHashMap` `computeIfAbsent` per group | Done |
| `setSplitStrategy` on ledger | Done |
| **`simplify(groupId)`** + `Settlement` (heap greedy) | **Pending** — main gap; see `lld/grow/05-splitwise/Splitwise.java` |
| `getNetBalance()` return **`new HashMap<>(...)`** copy | Quick fix |
| `getNetBalance(groupId)` — **`get`**, not `computeIfAbsent` on read | Quick fix |
| `setSplitStrategy(groupId, …)` on **service** facade | Optional |
| `SplitStrategyFactory.exactShares(map)` — no `SplitKind`; equal = default `EqualSplitStrategy` on short `addExpense` | Done in grow |
| Exact split | `addExpense(..., SplitStrategyFactory.exactShares(map), participants)` — per expense (OCP) |
| Simplify design talk | `BalanceSimplifyStrategy` separate from ledger (SRP/OCP) |

## Practice feedback — 06 Notification / `lldPratice/Notification.java`

- **Finish (compile-clean):** **`ChannelType`** vs **`NotificationProvider`** · **`submit` → queue → one worker `take()` → dedupe → send** (no pool / latch / flush) · **`inFlight` + `sent`**. Copy from `06-notification-service/Notification.java`.

## Practice feedback — 07 Rate limiter / `lldPratice/RateLimiter.java`

- **Facade + `LimitDimension`:** build `clientKey` from **userId or IP**; **factory** wires strategy. **Three strategies:** token bucket, fixed window, sliding window log — each with its own per-key state type (bucket / window counter / timestamp deque) + **lock per key**; CHM only for lookup.
- **Logic:** fixed window **reset count** when window rolls; token bucket **refill then consume** — not `||` mash-up; init times to `now`. Add the **two missing strategies** + align naming with grow `07-rate-limiter/RateLimiter.java`.
