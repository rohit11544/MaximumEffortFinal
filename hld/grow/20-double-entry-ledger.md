# 20 — Double-entry ledger

Question 11 decides which bucket a rupee sits in, and when a sell becomes withdrawable. This doc is how that movement is written down. Every posted movement is a journal entry with two legs, a debit and a credit, for the same amount. The legs are append-only. A mistake is a new entry. The balance row is the sum of the legs, updated in the same transaction, and rebuilt from them if it ever drifts.

The in-process wallet locks one user, checks the balance, then changes the number and appends history together. Here the lock is `SELECT … FOR UPDATE` on that user's balance row. The history row is the journal. A failed debit still writes nothing.

**60-min board:** two legs that balance → post under the user lock → same key returns the same entry → a reversal is a new entry.

---

## Functional

- Credit a deposit once the payment provider has confirmed it.
- Debit a withdrawal only when available cash covers it.
- Block cash for an order, release what did not fill, and turn a fill into the real debit. These are question 3 calling this ledger.
- Move a settled sell from unsettled to available. That is question 11's T+1 rule, posted as a pair of legs.
- Show a statement that lists every leg.
- Retrying the same request returns the original entry and does not move money again.
- Correct a posted entry by posting the opposite entry. The original row stays.

Out of scope: the UPI screen and the PSP webhook rules (question 7), the three-bucket product rules and the settlement file (question 11), brokerage math. Those choose the amount and the accounts. This doc only posts the pair.

## Non-functional

| | Choice |
|--|--|
| Posted rows | Insert only. No `UPDATE` of an amount, an account, or a side |
| A move | One journal row plus two legs, debit amount = credit amount, same transaction |
| Who can race | One user. `SELECT … FOR UPDATE` on that balance row. Other users are other shards |
| Retry | Unique idempotency key. The second insert conflicts and returns the first entry |
| Balance | One projection row per user, written in that same transaction. The legs win if they disagree |
| Money lock | The database row. A Redis lock can expire while the transaction is still open |

CAP: **the journal and the balance projection are CP, on the user-shard primary.** A replica can serve a statement that is a second behind. It cannot post. Two withdrawals of the last rupee cannot both commit.

---

## Back-of-envelope

Same traffic as question 11. The ledger does not add a new peak.

| Input | Number | Why |
|--|--|--|
| Users | **10M** | One balance row and a growing journal per user. Shard by **user_id** |
| Order blocks at 9:15 | **~2k–5k/s** | The hot write. Each is one journal insert and two legs on that user's shard |
| Deposit webhooks | **~500/s** for a few minutes | One conditional payment update plus one journal |
| Withdrawals | **Tens per second** | Same shape as a debit, plus the payout row from question 11 |
| Statement read | Index `(user_id, posted_at)` | A page of legs. Not a sum of the whole company |
| Entry size | Two legs, a few hundred bytes | A few million entries a day is a storage problem, not a locking problem |

10× users is 10× shards. One user's withdrawals still take that one row lock, one at a time.

---

## APIs

The app does not post arbitrary legs. It calls a named operation. Each operation builds the pair.

**`POST /v1/ledger/deposits/{providerPaymentId}`** — internal, from the verified webhook.

```text
200 { entryId, accounts: [house:cash DR, user:available CR] }
```

The same provider payment id returns the same `entryId`.

**`POST /v1/ledger/withdrawals`**

Header: `Idempotency-Key`. Body: amount.

Posts `user:available DR`, `house:payout_clearing CR`, and the payout row, or rejects with no journal row when available is short.

**`POST /v1/ledger/reversals`**

Body: the original `entryId`, and a new idempotency key. Posts the opposite legs. Used when a payout has definitely failed.

Order block, release, fill, and the T+1 move are the same post function, called inside question 3's transaction or the settlement job. They are not a second ledger.

**`GET /v1/funds/statement`**

The legs for this user. Question 11's screen.

---

## Architecture

```text
Post
  begin transaction on the user shard
  look up the idempotency key
    found → return that entry, commit nothing new
  SELECT available, blocked, unsettled FROM balances WHERE user_id = ? FOR UPDATE
  reject if this operation would drive the spent bucket below zero
    rollback. No journal row. Same rule as a debit that fails the in-memory check
  INSERT journal (entry_id, user_id, idempotency_key, kind, ref)
  INSERT two legs, amounts equal, sides opposite
  UPDATE the balance projection by those legs
  commit
  then ack

Deposit, after question 7 says SUCCESS
  DR house:cash          10,000
  CR user:available      10,000
  unique on the provider payment id

Withdraw of 4,000
  DR user:available       4,000
  CR house:payout_clearing 4,000
  payout row in the same commit

Payout definitely failed
  DR house:payout_clearing 4,000
  CR user:available        4,000
  new entry, points at the withdraw entry
  the withdraw's legs stay in the statement

Payout unknown
  no reversal, no second withdraw
  question 11 polls that payout id

Buy block of 1,000
  DR user:available  1,000
  CR user:blocked    1,000

Buy fill
  DR user:blocked    1,000
  CR house:cash      1,000

Cancel of an unfilled block
  DR user:blocked    1,000
  CR user:available  1,000

Sell fill, question 11
  DR house:settlement_receivable  4,000
  CR user:unsettled               4,000

T+1, once per fill id
  DR user:unsettled   4,000
  CR user:available   4,000
```

```mermaid
flowchart LR
  APP[App] --> API[Ledger post]
  API --> PG[(Postgres journal legs balance)]
  WH[Verified webhook] --> API
  ORD[Question 3] --> PG
  SET[T+1 job] --> PG
  PG --> CHK[Balance checker]
```

Postgres is the journal, the legs, and the projection. Redis is not on this path. Kafka is question 11's payout message, and it is written to the outbox in the same commit as the withdraw entry. A message is not what makes the debit true.

---

## Data

| Store | What | Key |
|--|--|--|
| Postgres `journal` | entry id, user, kind, idempotency key, ref to a reversed entry | Unique idempotency key. Shard by **user_id** |
| Postgres `legs` | entry, account, `DR` or `CR`, amount as a positive number | Two legs per entry. A check that they sum equal per entry |
| Postgres `balances` | available, blocked, unsettled | One row per user. The lock and the projection |
| Accounts | `user:available`, `user:blocked`, `user:unsettled`, `house:cash`, `house:payout_clearing`, `house:settlement_receivable` | The house leg is stored on the user's entry so the pair commits in one shard |

```text
available  = credits to user:available  − debits to user:available
blocked    = credits to user:blocked    − debits to user:blocked
unsettled  = credits to user:unsettled  − debits to user:unsettled
```

Question 11 still decides the meaning: withdraw reads `available` only, a buy may use `available` and `unsettled`. This table is how those numbers are derived. An entry that does not balance is rejected by the database, not fixed up later.

---

## Consistency

- **Same key.** The unique idempotency key returns the first entry. A lost response is safe to retry. A second withdraw of the same rupees needs a new key, and then the row lock decides.
- **Two keys, one balance.** Both take `FOR UPDATE`. The second reads the projection the first already changed. If the remainder is short, it rolls back and leaves no legs.
- **Debit that does not fit.** No journal row. The statement does not show a failed attempt as money that moved.
- **Webhook twice.** The provider payment id is the idempotency key. The second post finds the entry.
- **Reversal.** A new entry with the sides swapped, linked to the original. Deleting or editing the original would make the statement lie about what was posted that day.
- **Unknown payout.** No reversing entry until the bank says the payout failed. Question 11 owns that wait.
- **Projection drift.** A checker sums the legs into the three buckets. On a mismatch the legs are copied onto the balance row. Nobody edits a leg to force the row to match.
- **House totals.** The house leg sits on the user shard so the user's pair is one commit. Finance sums house legs asynchronously. That sum can lag. The user's available balance cannot.

---

## Bottlenecks

| # | Where it breaks | What you do |
|--|--|--|
| 1 | One user, many debits | They queue on one row. Other users do not |
| 2 | 9:15 blocks | Spread across user shards. The journal insert is the block |
| 3 | Statement of a heavy trader | Page the legs by `(user_id, posted_at)`. Do not sum every leg on the request |
| 4 | The drift checker | Runs per shard, off the post path. It reads legs. It does not post |

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **Withdraw tapped twice, same key** | One payout | The second call returns the first entry |
| **Two different keys, one balance** | The second fails or takes what is left | `FOR UPDATE`, then the check |
| **Debit larger than available** | Rejected | Rollback. Zero new legs |
| **Process dies after commit, before the HTTP response** | Retry looks like success | The key finds the entry |
| **Payout failed for certain** | Cash returns | A reversing entry. The debit remains in the statement |
| **Payout result unknown** | Pending | No new legs |
| **Balance row wrong** | The screen is corrected from the legs | Alert. The legs are not rewritten |
| **A leg pair that does not balance** | That post never committed | The insert check rejects it |

**Single points of failure**

- The user-shard primary. Posting does not happen on a replica.
- A Redis lock is not in this design. Expiry of that lock would be a second debit.

---

## Spike and scale

The spike is question 3's open, already counted there. Each order posts one balanced entry on the user shard and updates the projection in that transaction.

10× users adds shards. It does not add a queue in front of the journal. The row is either posted or it is not. A worker retrying a block uses the order id as the idempotency key, so a crash in the middle of a batch posts each user once.

---

## Drill-downs

**Why two legs.** A single balance `+=` hides where the rupee went. The withdraw debit on `user:available` is the same amount as the credit on `house:payout_clearing`. The statement can show both. The sum of every posted debit equals the sum of every posted credit.

**The in-memory lock.** One wallet lock covered the idempotency map, the balance, and the append. The transaction covers those three. A second request for that user waits. A request for someone else takes a different shard.

**Never update a posted amount.** The payout failure inserts the opposite pair. Anyone reading yesterday's statement still sees the debit, then the credit.

**Redis as the lock.** The lock has to be held until the commit. A key that expires at 10 seconds lets a second withdrawal in. The row lock ends when the transaction ends.

**Question 11.** Buckets, T+1, and "a sell is not withdrawable today" stay there. Each of those moves is one of the pairs above. There is not a second book.

**Monitoring**

- Journal inserts whose two legs are not equal. This stays zero. The check should make it zero.
- Balance row versus the summed legs, per shard. Drift pages someone.
- Idempotency conflicts. A high rate is clients retrying. The original entry should be the one returned.
- Reversals. A spike is the payout rail, not the ledger.
- Posts rejected for insufficient available. A product metric. A post that committed with a negative bucket is the page.

---

## One-pass script

1. Every movement is two legs for the same amount. Deposits, withdrawals, blocks, fills, and T+1 are different pairs, one journal.
2. The user row is locked, the balance is checked, and the legs and the projection commit together. A debit that does not fit writes nothing.
3. The same idempotency key returns the same entry. Two keys on one user serialize on the row.
4. A correction is a new entry with the sides swapped. Posted amounts stay as they were.
5. The projection is a cache of the legs. If they disagree, the legs are copied back onto the row. Question 11 is the meaning of the buckets. This is the book.
