# 10 — IPO application

A fixed window. The user bids a quantity and a price, or cut-off. The bank **blocks** that amount. It does not take the money yet. After the window, an allotment file says how many shares they actually got. The unused block is released. Charging the full bid when they were allotted nothing, or blocking twice, is the failure.

This is not a stock order. There is no tick, no day-order on the exchange book, and no fill during the window. The exchange here is a bidding pipe plus a file.

**60-min board:** requirements → numbers → diagram → block before the bid is real → allotment file twice → window close in flight.

---

## Functional

- One application per person per IPO. The identity is the PAN, not the device.
- Bid: lots, price, or cut-off. Cut-off blocks the **top of the price band**, because the issue price is not known yet.
- The user must approve a UPI block for that amount. Until the bank confirms the block, the bid is not sent on.
- Before the window closes they can change the bid or cancel. A change adjusts the block. After the close, both are rejected.
- Allotment arrives as a file. Partial, full, or zero. Debit only the allotted shares. Release the rest.
- The user sees: waiting for UPI, blocked, bid in, allotted N, or not allotted.

Out of scope: the exchange's book build, the listing-day tick feed, how the registrar picks winners. We consume their file. We do not run the lottery.

## Non-functional

| | Choice |
|--|--|
| One bid | Unique `(pan, ipo_id)`. A second tap returns the same application. |
| Money | Block is not a debit. Debit happens only for allotted quantity, after the file. |
| File | Applying the allotment file twice changes **0** rows the second time. |
| Window | The close time is a timestamp we enforce. A request that commits after it does not create a bid. |
| Latency | `POST` returns when **our** row exists, status `AWAITING_BLOCK`. It does not wait for the bank or for allotment. Allotment is the next day or later. |

CAP: **CP for the block and the allotment.** A bid that reaches the exchange without a block is a position we cannot pay for. A released block that is then allotted is the same bug in the other direction.

---

## Back-of-envelope

| Input | Number | Why |
|--|--|--|
| Users | 10M | Same scale |
| Applications on a hot IPO | **~5M** over about 3 days | A large fraction of the base applies |
| Last hour before close | **~500k** modifies and new bids | The spike is the close, not a flat 3 days |
| UPI approvals | Same order as bids | The rail, not Postgres, is the cap. Same lesson as SIP |
| Allotment file | **One file, ~5M rows**, once | A batch. Not a request path |
| Row | ~1 KB | 5M applications ≈ **5 GB**. Small |

5M inserts over three days is nothing for sharded Postgres. 500k UPI mandates in an hour is the rail's problem. Drain a queue. Do not open 500k bank calls on the API thread.

10× is a bigger file and a longer drain. The state machine does not change. The close timestamp is still one instant.

---

## APIs

**`POST /v1/ipos/{ipoId}/applications`**

Header: `Idempotency-Key`. Body: lots, price or `CUT_OFF`.

```text
202 { applicationId, status: AWAITING_BLOCK, amountBlockedIntent }
```

Returned after the row commits. The phone shows "approve the UPI request," not "you are allotted."

Same key, or the same PAN already on this IPO → the existing application. A different body on the same key → **409**.

**`PATCH /v1/ipos/{ipoId}/applications/{id}`**

New lots or price. Rejected if `now >= close_at` or the status is already terminal. Adjusts the block up or down.

**`DELETE`** the same path. Cancels and releases the block. Same time check.

**`GET /v1/ipos/{ipoId}/applications/me`**

Postgres. Status, blocked amount, allotted qty once the file has been applied.

The allotment file is an internal ingest, not a public POST the app can call.

---

## Architecture

```text
POST
  one transaction on the user shard
    insert application AWAITING_BLOCK
    unique (pan, ipo_id)
    amount = lots × lot_size × (price, or band high if cut-off)
  202

Kafka ipo.blocks     key = application_id
  worker asks the bank to block
  store the provider key in the same transaction that leaves AWAITING_BLOCK

Webhook
  success → BLOCKED, then submit the bid to the registrar with our application id
            status BID_SENT
  failure → BLOCK_FAILED, nothing sent to the registrar
  duplicate webhook → 0 rows

PATCH / DELETE before close_at
  version update, then a block-adjust message
  registrar modify uses the same application id

After close_at
  no new bids, no modifies
  in-flight PATCH that commits late is rejected and does not change the bid

Allotment file
  per user shard, one row at a time
  UPDATE … SET allotted_qty, status = ALLOTTED or NOT_ALLOTTED
  WHERE id = ? AND status = BID_SENT
  then debit allotted amount, release the remainder
```

```mermaid
flowchart LR
  APP[App] --> API[IPO API]
  API --> PG[(Postgres application)]
  PG --> K[[ipo.blocks]]
  K --> BANK[UPI block]
  BANK --> WH[Webhook]
  WH --> PG
  WH --> REG[Registrar bid]
  FILE[Allotment file] --> AL[Allotment worker]
  AL --> PG
  AL --> BANK
```

**When the bid becomes real**

Not when `POST` returns. When the block webhook has moved the row to `BLOCKED` and the registrar has accepted the application id. If the block fails, the user sees a failed application and the registrar has no bid. "Block fails after you accepted the bid" is the bug where we told the user and the registrar yes, then the bank said no. This order avoids it: registrar is **after** the block.

---

## Data

| Store | What | Key |
|--|--|--|
| Postgres `ipos` | window open, `close_at`, lot size, price band, status | Small. One row per issue |
| Postgres `ipo_applications` | user, PAN, lots, price or cut-off, blocked amount, status, version, allotted qty, provider block id | Shard **`user_id`**. Unique `(pan, ipo_id)`. Unique idempotency key |
| Kafka `ipo.blocks` | application id to present or adjust | After the row exists |
| Allotment file | registrar's result, keyed by our application id or PAN + IPO | Applied once |

```text
AWAITING_BLOCK → BLOCKED → BID_SENT → ALLOTTED
       │             │          │           or NOT_ALLOTTED
       │             │          └─ cancel before close → CANCELLED, block released
       └─ bank no → BLOCK_FAILED
```

`ALLOTTED` with `allotted_qty = 0` is not used. Zero shares is `NOT_ALLOTTED` and a full release. Partial is `ALLOTTED` with qty less than the bid, debit for the shares, release the rest.

---

## Consistency

- **One application.** Unique `(pan, ipo_id)`. Two devices, one row.
- **Block once.** The provider key is stored before the call, same as a SIP debit. A retry is the same block. A second webhook matches 0 rows.
- **No bid without a block.** The registrar call is after `BLOCKED`. If that call fails, status `BID_FAILED` and the block is released. We do not leave money blocked on a bid the registrar does not have.
- **Modify.** `UPDATE … WHERE id = ? AND version = ? AND status IN (BLOCKED, BID_SENT) AND now < close_at`. One winner. The block delta is a follow-up with its own idempotency key (`application_id:version`). A crash retries that adjust, not a new application.
- **Close in flight.** The transaction checks `close_at` inside the same write. A commit that loses the race does not change lots. A block request already in Kafka for a new application that misses the close is ignored when the worker sees `now >= close_at` or status cancelled, and any block that landed is released.
- **Allotment twice.** `WHERE status = BID_SENT`. The second file updates 0 rows. Debit and release run in that same transition, so a replay cannot debit again or release twice.
- **Partial.** Debit = allotted qty × issue price. Release = blocked amount − debit. Both use the provider block id. If the issue price is below the band high we blocked, the difference is part of the release.
- **Cancel versus allotment.** Allotment only matches `BID_SENT`. A cancelled row is not in the file's update. If the file still names it, the worker does not debit. It alerts. The registrar and we disagree, and we do not take money for a bid we cancelled.

---

## Bottlenecks

| # | Where it breaks | What you do |
|--|--|--|
| 1 | UPI rail in the last hour | `POST` only writes the row. `ipo.blocks` drains at the rail's rate. The user waits on "approve UPI," which is already async |
| 2 | Close timestamp | Reject in the write transaction. Do not depend on a queue draining before 5 PM. A message still in Kafka after close releases rather than bids |
| 3 | Allotment file of 5M rows | Split by user shard. One conditional update per application. Not one giant transaction |
| 4 | Hot IPO read ("did I apply?") | Point read on `(user_id, ipo_id)`. No scan |
| 5 | Modify storm in the last minutes | Same version update as create. The registrar modify rate is the cap. Extra modifies stay on our row as the latest version and only the latest adjust is sent |

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **Double tap** | One application | Unique PAN + IPO, or the same idempotency key |
| **UPI rejected or ignored** | Not applied | `BLOCK_FAILED`. Registrar was never called |
| **Block webhook twice** | Nothing the second time | Conditional status update |
| **Block ok, registrar down** | Blocked, bid not confirmed | Retry the registrar with the same application id. If it will not accept, release the block and mark `BID_FAILED` |
| **User edits before close** | New lots, block adjusted | Version bump. Old adjust is not applied after a newer version |
| **User edits after close** | Rejected | `close_at` check in the transaction |
| **Request in flight at close** | The commit that lands after `close_at` does not change the bid | Worker drops a block message for a row that is no longer allowed to bid, and releases if money was blocked |
| **Allotment file twice** | Same allotted qty | Second update matches 0 rows |
| **Partial allotment** | N shares, rest of the money free | Debit N × price, release the remainder, one transition |
| **Zero allotment** | Not allotted, full amount free | `NOT_ALLOTTED`, full release |
| **File says allotted, we had cancelled** | | Do not debit. Alert. Do not "fix" it by taking the money |
| **Release call fails after allotment update** | Status already terminal, money still blocked | Retry the release by block id. Do not reopen the application and do not debit again |

**Single points of failure**

- The user-shard primary for the application row. No registrar call without that commit.
- The registrar window. We cannot extend it. Late bids are released, not queued for the next IPO.

---

## Spike and scale

The spike is the **last hour** and the **file**, not the open of the cash market.

- Applications are spread over days. Pre-create nothing: each bid is a user action. The queue is only the UPI block.
- At close, stop accepting writes. Let in-flight transactions finish against `close_at`. Then drain cancels and releases. Do not start allotment until the registrar file exists.
- The file is an overnight batch per shard. Holdings for the listing day are a question 2 update when the shares actually land. This system only needs allotted qty and the money movement.

**10× applications** on one IPO is a bigger file and a longer UPI drain. Start the drain early. The close does not move. Bids that have not got a block by `close_at` fail and release. That is better than a bid the bank never blocked.

---

## Drill-downs

**User edits before the window closes.** Version on the row. Block adjustment uses `application_id:version`. The registrar sees one application id, modified. Two edits: the later version wins. The earlier adjust is discarded if the version moved on.

**Block fails after you accepted the bid.** Do not accept at the registrar first. `POST` means "we have a row." The registrar sees the bid only after `BLOCKED`. If the block fails, there is no bid to undo.

**Allotment file arrives twice.** `WHERE status = BID_SENT`. Debit and release sit in that same update. The replay does not move money again.

**Partial allotment.** Allotted qty from the file, not from the user's bid. Debit that qty times the issue price. Release blocked minus debit.

**Window closes while the request is in flight.** `close_at` is checked in the write. A block message that arrives late sees a closed IPO and releases. It does not sneak the bid in.

**Cut-off price.** Block the top of the band. Allotment uses the actual issue price, which can be lower. The difference is a release, not a second charge.

**One PAN, two accounts.** Unique `(pan, ipo_id)` across shards means the PAN check cannot be only inside one user shard. Keep a small `pan_ipo` table keyed by PAN, or a single lookup store, written in the create path before the 202. If that insert conflicts, return the existing application. Do not create two blocks.

**Monitoring**

- `AWAITING_BLOCK` older than the UPI approval window. Those will die at the close if you do not fail them.
- `BLOCKED` but not `BID_SENT`. Registrar submit is stuck. Money is blocked and the bid is not in.
- Allotment updates that match 0 rows, while a file is in progress. A small number is replay. A spike against rows still `BID_SENT` means the file is not matching our ids.
- Blocks still held after `NOT_ALLOTTED` or after a partial debit. Release retry is behind.
- Applications created in the last minute before `close_at`, and how many of them failed the time check.

---

## One-pass script

1. One row per PAN per IPO. About 5M bids on a hot issue. UPI is the limit. `POST` only commits the row.
2. Block first, registrar second. A failed block never becomes a bid. The provider key makes the block retry the same hold.
3. Modify and cancel are version updates before `close_at`. After that, the write loses.
4. The allotment file is applied once: debit the allotted shares, release the rest. A second file changes 0 rows.
5. A request still in flight at the close does not bid. A block that lands late is released.
6. Alerts: waiting on UPI, blocked but not sent, money still blocked after a terminal allotment.
