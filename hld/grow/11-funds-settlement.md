# 11 — Funds and settlement

The user adds money, buys, sells, and withdraws. One number called "balance" is how people get paid twice or withdraw a sell that has not settled. The ledger has **buckets**. Postgres is the ledger. The bank webhook is how money enters. The payout rail is how it leaves.

Question 3 blocks and debits this ledger when an order is placed. It does not have its own balance. Question 2 shows shares, not withdrawable cash. Each of those movements is a pair of journal legs in question 20. This doc is the buckets and the settlement rules. That doc is the rule that a posted row is never edited. Question 24 is the batch that matches those entries to the bank file and the exchange file.

**60-min board:** requirements → numbers → buckets → add-money webhook → withdraw versus an unsettled sell → reconcile.

---

## Functional

- Add money from a bank or UPI. After the provider confirms, it can be used to trade.
- Withdraw to the bank. Only **settled** cash can leave.
- A sell today credits the account for trading. It does not become withdrawable until settlement (T+1).
- An open buy blocks cash. A cancel or a reject releases what did not fill. A fill turns the block into a debit.
- The user can see a statement: every credit, debit, block, release, and the bucket it hit.
- A retried add or a retried withdraw does not move the money twice.

Out of scope: the UPI app itself, SIP mandates (question 9), IPO blocks at the user's bank (question 10). Those never sit in this ledger as spendable cash. A stock sell does.

## Non-functional

| | Choice |
|--|--|
| Source of truth | Append-only **ledger** on Postgres. The balance row is a cache of that ledger, updated in the **same** transaction as the entry. |
| Add money | Credit only on a **verified** webhook (or a reconciler that sees the same provider id). Never on the redirect back to the app. |
| Withdraw | Debit and the payout row commit together. A second payout for the same request is the same provider key. |
| Settlement | A job moves unsettled sell proceeds to withdrawable. It is idempotent per fill. |
| Reads | The app reads the balance row. The statement reads the ledger. Neither calls the bank on the request path. |

CAP: **CP for the ledger.** A withdraw that succeeds in the app and fails at the bank is repaired by a **reversal entry**, not by editing the old row. A missed webhook is repaired by crediting **once** when reconciliation sees the provider id.

---

## Back-of-envelope

| Input | Number | Why |
|--|--|--|
| Users | 10M | |
| Users who add money on a heavy morning | **~200k** | Not everyone funds every day |
| Peak add-money | **~100/s** average in that hour, **~500/s** for a few minutes | The PSP rate limit binds before Postgres |
| Withdrawals | **Lower** than adds | Tens per second at a peak |
| Order blocks | Question 3's peak, **~2k–5k/s** at 9:15 | Each is one ledger entry on the user shard. This is the hotter write |
| Ledger growth | A few million entries a day | A user's statement is an index range, not a scan of the company |
| Settlement file | One batch a morning | One credit move per unsettled fill. Hundreds of thousands of rows, once |

The hot path is the **per-user row lock** at the open, because orders and withdraws serialize on that user. Different users are different shards. 500 payment webhooks a second are a small extra.

10× users is 10× shards. It does not make T+1 become T+0.

---

## Buckets

Every rupee sits in one bucket. The screen can show a total. Withdrawals cannot use the total.

| Bucket | What it is | Buy | Withdraw |
|--|--|--|--|
| `available` | Settled cash, not blocked | Yes | Yes |
| `blocked` | Held for an open order or a GTT | No | No |
| `unsettled` | Sell proceeds before T+1 | Yes, to fund a new buy | **No** |

```text
trading power  = available + unsettled − nothing already inside blocked
withdrawable   = available
```

`blocked` was taken from `available` or from `unsettled` and is not in those two numbers anymore. Do not subtract it a second time.

A ₹10,000 deposit lands in `available`. A sell of ₹4,000 today lands in `unsettled`. The user can buy with ₹14,000. They can withdraw ₹10,000. Tomorrow the job moves the ₹4,000 into `available` if the exchange's settlement file confirms that fill.

---

## APIs

**`POST /v1/funds/deposits`**

Header: `Idempotency-Key`. Body: amount.

```text
202 { depositId, status: PENDING, pspIntent }
```

The row exists before the user is sent to the PSP. The redirect URL hitting our app does **not** credit.

**`POST /v1/funds/withdrawals`**

Header: `Idempotency-Key`. Body: amount.

```text
202 { withdrawalId, status: PENDING }
```

Only if `available >= amount` in the same transaction that debits it. Otherwise 409 with the withdrawable figure.

**`GET /v1/funds`**

The three buckets plus trading power and withdrawable. Balance row. Not the bank.

**`GET /v1/funds/statement`**

Ledger entries for this user, newest first. Index `(user_id, created_at)`.

Internal: the PSP webhook, the payout rail, and the T+1 settlement file. Question 3's order transaction calls the same ledger code on this shard. It does not HTTP back to this service if both live in one user-shard commit. If they are separate processes, the order service still must not ack the order until this shard has committed the block. One transaction is the simpler interview answer.

---

## Architecture

```text
Add money
  insert deposit PENDING + idempotency key
  user pays at PSP
  webhook (provider payment id)
    UPDATE deposit SET SUCCESS WHERE id = ? AND status = PENDING
    insert ledger CREDIT available
    if 0 rows, stop (duplicate webhook)

Withdraw
  one transaction
    lock user balance
    available >= amount
    available -= amount
    ledger DEBIT
    payout row PENDING
    outbox
  202
  worker pays the bank with payout id as the idempotency key
  webhook success → payout SUCCESS
  webhook definite fail → reversal ledger CREDIT available, payout FAILED
  no webhook → stay PENDING, poll. Do not reverse and do not send a second payout

Sell fill (from question 3)
  ledger CREDIT unsettled, keyed by exchange_fill_id
  second delivery → 0 rows

T+1 file
  for each fill the exchange says settled
    UPDATE the ledger entry WHERE bucket = unsettled AND fill_id = ? AND not yet moved
    unsettled -= amount, available += amount
```

```mermaid
flowchart LR
  APP[App] --> API[Funds API]
  API --> PG[(Postgres ledger plus balance)]
  API --> PSP[PSP]
  PSP --> WH[Deposit webhook]
  WH --> PG
  PG --> K[[payouts]]
  K --> BANK[Payout rail]
  BANK --> PG
  SET[T+1 file] --> PG
  ORD[Question 3 fills] --> PG
```

---

## Data

| Store | What | Key |
|--|--|--|
| Postgres `balances` | available, blocked, unsettled | One row per user. Shard **`user_id`**. Locked on every money move |
| Postgres `ledger` | append-only: type, bucket, amount, signed delta, ref id | Unique `(type, ref_id)` so the same fill, deposit, or payout cannot post twice. Index `(user_id, created_at)` |
| Postgres `deposits` | our id, provider payment id, status | Unique idempotency key. Unique provider payment id |
| Postgres `payouts` | our id, amount, status | Unique idempotency key |
| Outbox | payout id to send | Same transaction as the debit |

No updates in place on a ledger row except the settlement mark "moved," and that is a new ledger pair (debit unsettled, credit available) plus a flag on the original fill ref. The history of the sell credit stays.

---

## Consistency

- **Webhook twice.** Deposit goes `PENDING → SUCCESS` once, and the ledger unique key is the provider payment id. The second call credits nothing.
- **Webhook before we care.** We created the deposit row **before** the redirect, and the provider echoes our id. The webhook finds the row. If it ever arrives for an unknown id, store it and do not credit until it matches a deposit. Do not credit from an unmatched payload.
- **Two withdraws of the same rupee.** Different idempotency keys, same user: the balance row lock. The second transaction sees what the first left. Same key: return the first payout. No second debit.
- **Sell today, withdraw today.** The sell increased `unsettled` only. The withdraw checks `available`. It fails even if trading power would have covered a buy.
- **Sell proceeds used to buy.** The buy block may consume `unsettled` and then `available`. That is trading power. The withdraw path does not look at `unsettled`.
- **Payout fails after the debit.** The user is missing cash until the reversal. A **definite** failure inserts a credit and marks the payout `FAILED`. An **unknown** result does not reverse. Polling with the same payout id either confirms success or confirms failure. A second payout instruction is how you pay them twice.
- **Statement versus ledger.** The statement **is** the ledger. The balance row must equal the sum of entries. A checker sums them. If the balance row drifted, the ledger wins and the balance row is rebuilt. The bank statement is a third book: matched on provider ids, not on "the totals look close."
- **T+1 twice.** The move is `WHERE fill_id = ? AND not settled`. The second file run inserts nothing.

---

## Bottlenecks

| # | Where it breaks | What you do |
|--|--|--|
| 1 | One user hammering buy and withdraw | They serialize on their balance row. Everyone else is unaffected |
| 2 | PSP webhook burst | One conditional update and one ledger insert. Scale handlers. Do not call the exchange here |
| 3 | 9:15 order blocks | Same shard as question 3, same transaction. The limit is shard lock rate, already counted there |
| 4 | Statement of a heavy user | Index `(user_id, created_at)`. Page the ledger. Do not `SUM(*)` the whole table on the request |
| 5 | T+1 morning | Batch per user shard. One move per fill. Not a single transaction for the whole market |

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **Add-money webhook twice** | One credit | Status already `SUCCESS`. Ledger unique on provider id |
| **User closes the PSP and the app shows success** | Still pending until the webhook | Redirect never credits |
| **Webhook lost** | Pending | Reconciler polls by our deposit id. Credits once if the PSP says captured |
| **Same withdraw retried** | Same payout id | Idempotency key |
| **Two withdraws, one balance** | Second fails or is reduced | Row lock, check `available` inside the transaction |
| **Sell then immediate withdraw** | Withdraw rejected | Sell is in `unsettled` |
| **Payout sent, debit done, bank says fail** | Money returns | Reversal entry. Payout `FAILED`. Not a deleted debit |
| **Payout sent, no answer** | Pending | Poll. No reversal, no second send |
| **Settlement file replayed** | No second move into `available` | Fill id already marked settled |
| **Balance row ≠ sum of ledger** | | Rebuild the row from the ledger. Alert. Do not "patch" a number with no entry |
| **Question 3 and a withdraw race** | | Same row lock. The order block and the withdraw cannot both take the last rupee |

**Single points of failure**

- The user-shard primary. No withdraw and no credit on a replica.
- The PSP. A second PSP is a later adapter. The ledger key stays our deposit id plus whichever provider id comes back. Reconciliation is per provider.

---

## Spike and scale

Morning volatility is a burst of **deposits and order blocks**, then a burst of webhooks.

- Deposits stay `PENDING` until the webhook. The API does not get slower because the bank is slow.
- Order blocks are the 9:15 write. Shards by `user_id` spread them.
- T+1 is scheduled before the open so withdrawable cash is updated before the withdraw button gets the morning traffic. If the file is late, withdraws still see yesterday's `available`. They do not see today's sells. Say that on the screen with the settlement date rather than showing a wrong withdrawable number.

**10× users:** more shards, same three buckets. **A faster settlement cycle** (T+0) is a product change to the job, not a new ledger. Until that file says settled, the sell stays in `unsettled`.

---

## Drill-downs

**Add-money webhook twice.** Conditional `PENDING → SUCCESS` plus a ledger row whose id is the provider payment id. The second delivery inserts nothing and does not move `available`.

**User withdraws the same rupee twice.** Same idempotency key returns the first payout. Two keys take the row lock. The second reads the balance the first already reduced.

**Sell today, withdraw today.** Withdraw reads `available` only. The sell credited `unsettled`. A buy could still use it. Say the rule out loud before the boxes.

**Payout fails after you already debited.** Definite failure → reversal credit. Unknown → poll the same payout id. Never a second payout and a reversal together.

**Statement versus ledger mismatch.** The statement is the ledger. If the balance row disagrees, rebuild it from the entries. The bank's statement is matched by provider id: missing webhook → credit once, ledger credit with no bank credit → that is the alert, because the webhook should have been the only way in.

**Blocked cash and question 3.** The block is a ledger entry that moves `available` or `unsettled` into `blocked` in the order transaction. Release and fill are further entries. Question 3 does not keep a private balance.

**Monitoring**

- Deposits `PENDING` past the PSP's usual capture time.
- Payouts `PENDING` past the rail's usual ack time.
- Ledger sum versus balance row, per shard, as a continuous check. Not zero drift.
- `unsettled` still sitting after the T+1 file for that trade date has been applied.
- Withdraw rejects for "exceeds withdrawable" is a product metric. A spike of withdraws that **succeeded** for more than `available` is the page.

---

## One-pass script

1. Three buckets. Trading can use settled cash and today's sells. Withdrawal can use settled cash only.
2. Credit a deposit only from the webhook, once, keyed by the provider id. The browser redirect is not a credit.
3. A withdraw debits `available` and writes the payout in one transaction. Retry is the same payout. A definite bank failure is a reversal entry.
4. T+1 moves `unsettled` to `available` per fill. A replayed file does not move it twice.
5. The balance row is a cache of the ledger. If they disagree, the ledger wins.
6. Alerts: pending deposits, pending payouts, unsettled cash left behind after the file, balance drift.
