# 02 — Wallet / ledger (Grow spec)

**Source:** [LC 8537835](https://leetcode.com/discuss/post/8537835/groww-sde-2-interview-experience-by-anon-y1qz/) — **rejection** story; over-practice.

## MVP

- Multi-user wallet, balance  
- `credit` / `debit` — debit fails if insufficient  
- Types: DEPOSIT, WITHDRAW, EXPENSE, RECEIPT  
- **`idempotencyKey`** → duplicate returns same transaction, no double apply  

## Classes

`Transaction`, `TransactionType`, `Wallet`, `WalletService`

## Concurrency

`synchronized(wallet)` on debit/credit · mention `ConcurrentHashMap<String, Wallet>`

## Drill-down

| Q | A |
|---|---|
| Idempotency store? | `Map<String, Transaction>` global or per-user |
| WITHDRAW vs EXPENSE? | Both debit; type for reporting |
| Thread-safe? | Lock per wallet (finer than global lock) |
| vs double-entry Ledger? | Grow wants **simple wallet**; mention ledger for audit in prod |

## Run

`javac Solution.java SolutionTest.java && java SolutionTest`
