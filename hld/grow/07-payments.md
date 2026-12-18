# 7 — Money movement / payment security

Take money from a user without storing their card or UPI secret, and never credit them twice. The booking or the order decides **whether** a pay is allowed. This service decides that one pay screen becomes **at most one success**.

The balance buckets and T+1 live in question 11. This doc is the PSP boundary: token, webhook, idempotency, and what we do when we do not know.

**60-min board:** no secrets → one success per key → webhook is the credit → unknown means do nothing.

---

## Functional

- Start a pay: amount, our order or booking id, and the client's idempotency key.
- Send the user to the PSP (UPI intent or a hosted card page). We never see the card number or the UPI PIN.
- Credit only when the PSP webhook says captured, and only once.
- Same key after success returns that success. It does not charge again.
- Same key after a definite failure may try again. A failed attempt is not cached as success.
- If we do not know the result, we do not credit and we do not start a second attempt.

Out of scope: seat hold and checkout status (question 8), ledger buckets (question 11), the SMS that says "payment received" (question 6). Those run after this row is `SUCCESS`.

## Non-functional

| | Choice |
|--|--|
| PCI | Card data stays at the PSP. We store a provider payment id and, if needed, a token the PSP gave us. Not PAN, not CVV |
| One success | Unique idempotency key among `SUCCESS` rows. A second success insert fails |
| Webhook | Verified signature. The browser redirect never credits |
| Unknown | Stay `PENDING`. Poll the same provider attempt. No credit, no second provider |
| Fallback | Next PSP only after a **definite** decline. A timeout is not a decline |

CAP: **the payment row and the ledger credit are CP.** A lost webhook is repaired by reconciliation. Guessing success is not.

---

## Back-of-envelope

| Input | Number | Why |
|--|--|--|
| Pays on a heavy morning | **~100/s**, bursts **~500/s** | Same order of magnitude as question 11 deposits |
| Webhooks | About one per pay, plus retries from the PSP | A few hundred per second. One row update each |
| Payload | A few hundred bytes | No card data, so the row stays small |
| Reconciliation | One job, every few minutes | Compares `PENDING` older than a few minutes with the PSP |

Postgres handles this easily. The PSP's rate and their webhook retries are the limit. 10× users is more API pods and the same one-row update.

---

## APIs

**`POST /v1/payments`**

Header: `Idempotency-Key`. Body: amount, `orderId`, method.

```text
202 { txnId, status: PENDING, redirectOrIntent }
```

Returned after the `PENDING` row commits. Then the user leaves for the PSP.

- Key already `SUCCESS`: return that payment. No new row.
- Key already `PENDING`: return that same attempt. Do not open a second one.
- Key's last attempt is a definite `FAILED`: insert a **new** attempt under the same key, new `txnId`, new provider payment id. Still at most one `SUCCESS`.

**`POST /v1/payments/webhook`**

PSP server to us. Signature checked. Body includes the `txnId` and their provider payment id.

**`GET /v1/payments/{id}`**

Postgres. `PENDING`, `SUCCESS`, or `FAILED`. The client polls. The redirect URL is not this.

---

## Architecture

```text
App → order service, with orderId and the idempotency key
  lock the order row. The payment gateway does not read it.
  hold expired, or already confirmed → return. No payment call.
  already PAYMENT_IN_PROGRESS → return. No second call.
  AWAITING_PAYMENT or PAYMENT_FAILED, and the reservation has not expired
    → set PAYMENT_IN_PROGRESS and commit
    → release the row lock
    → then call the payment API with the same key
  a second tap now sees PAYMENT_IN_PROGRESS and stops
  the gateway does not write this order status

Payment API
  one insert per idempotency key for an open attempt
  Redis: SUCCESS for this key → return it
  Postgres:
    key already SUCCESS → return it
    key already PENDING → return that attempt
    no row, or the last row is FAILED → insert a new PENDING attempt
  two calls at the same moment: one insert wins, the other reads that PENDING row
  commit
  then send the user to PSP A with the txnId

Webhook
  verify signature
  if no PENDING row for this txnId → store the payload, do not credit, answer 200 so they retry
  UPDATE attempt SET SUCCESS WHERE id = ? AND status = PENDING
  0 rows → already terminal, stop
  1 row → ledger credit in the same transaction (question 11)
         outbox row in that same commit
         Redis: cache this key → SUCCESS only

Definite decline
  UPDATE attempt SET FAILED WHERE id = ? AND status = PENDING
  do not write Redis
  same client key may start a new attempt, or the next PSP on a hard decline

Timeout / no webhook
  stay PENDING
  reconciler polls PSP A with the same txnId
  do not call PSP B
  do not credit

Outbox → Kafka payment.captured
  only after the ledger commit
  notification and any booking confirm consume it
  lost message is republished from the outbox
```

```mermaid
flowchart LR
  APP[App] --> ORD[Order service]
  ORD --> ODB[(Order row and hold)]
  ORD -->|IN_PROGRESS committed| API[Payment API]
  API -->|read SUCCESS| R[(Redis SUCCESS key only)]
  API --> PG[("Postgres attempts<br/>PENDING, SUCCESS, FAILED")]
  API -->|new attempt| PSP[PSP]
  PSP --> WH[Webhook]
  WH --> PG
  PG --> R
  PG --> OB[Outbox]
  OB --> K[[payment.captured]]
  K --> N[Notifications and booking]
```

Redis is a cache of **successful** keys so a retry does not need a slow read. A miss falls through to Postgres. `FAILED` and `PENDING` are never cached. Kafka is after the credit. The webhook does not publish and hope the ledger catches up.

**Providers**

PSP A, then PSP B, for a definite decline only. Same rule as a notification channel. A timeout stays on A and the same `txnId`. Switching to B after a timeout can capture twice.

---

## Data

| Store | What | Key |
|--|--|--|
| Postgres `payment_attempts` | `txnId` (we generate one per attempt), client idempotency key, `orderId`, amount, status, provider, provider payment id | `txnId` unique. Provider payment id unique. At most one `SUCCESS` per idempotency key |
| Postgres ledger | the credit, question 11 | Unique on provider payment id. Same transaction as `PENDING → SUCCESS` |
| Postgres `outbox` | `payment.captured` | Same commit as the credit |
| Redis | idempotency key → `SUCCESS` only. `PENDING` and `FAILED` are not cached | Dropped any time. An open attempt is the Postgres row |
| Kafka `payment.captured` | downstream fact | After the credit. Not the credit itself |

We do not have a column for card number, CVV, or UPI PIN. A token, if the PSP returns one for a repeat buy, is opaque.

---

## Consistency

- **Double click.** One `PENDING` row for that key. The second request gets the same redirect.
- **Webhook twice.** The status update matches 1 row the first time and 0 the second. The ledger unique key would also reject a second credit.
- **Webhook before the row.** We inserted `PENDING` before the redirect, and the provider echoes the `txnId`, so this is rare. If it happens, store the body and do not credit. Their retry finds the row later, or reconciliation does.
- **Redirect to the app.** Ignored for money. The user can land on "processing" while the webhook is still out.
- **Unknown.** No ledger line. No second provider. Poll. Fail closed means the booking stays unpaid until we know.
- **Definite failure then retry.** New attempt, same client key, still only one success allowed by the unique partial constraint.
- **Credit and outbox.** One transaction. Kafka cannot show a captured payment that the ledger does not have.

---

## Bottlenecks

| # | Where it breaks | What you do |
|--|--|--|
| 1 | PSP webhook retries | One conditional update. Handlers scale. A duplicate is a no-op |
| 2 | User mashing pay | They serialize on the idempotency key insert |
| 3 | Reconciliation | A query of old `PENDING` rows, not a scan of every payment on the pay path |
| 4 | Redis down | Pay still works. Success lookups read Postgres |

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **Webhook twice** | One credit | Second update matches 0 rows |
| **Webhook for an unknown id** | Still unpaid | Payload stored. No ledger line |
| **User closes the PSP page** | Pending until webhook or poll | Redirect did not credit |
| **Double click** | One attempt | Same key returns the `PENDING` row |
| **PSP timeout** | Pending | Poll A. Do not start B |
| **PSP declines** | Failed | `FAILED` not cached. Same key may try again or use the next PSP |
| **We credited, Kafka publish failed** | Money is in the ledger | Outbox republishes `payment.captured` |
| **Ledger write fails after we marked success in memory** | | We do not. Status and ledger are one commit. If it fails, the row stays `PENDING` |
| **Stolen webhook** | | Signature fails. No update |

**Single points of failure**

- The payment primary. No credit on a replica.
- The PSP. A second PSP is only for a definite decline. Reconciliation is per provider.

PCI scope is the PSP's page and the user's UPI app. Our servers see amount, the `txnId`, the provider payment id, and status.

---

## Spike and scale

Morning pay is a few hundred starts per second and the same number of webhooks.

- The API inserts `PENDING` and returns. It does not wait for capture.
- Webhook handlers are stateless aside from the one update.
- 10× is more pods. The uniqueness of the key does not change. Redis can drop. Postgres cannot.

---

## Drill-downs

**Webhook twice.** `PENDING → SUCCESS` once, ledger unique on the provider payment id.

**Webhook before the row exists.** Do not credit. Store it. The row was supposed to exist first. Reconciliation or their retry attaches it.

**Double click.** Same idempotency key, one `PENDING`. A new key while that attempt is open is rejected so they cannot run two charges for one booking.

**Unknown result.** Stay `PENDING`. No credit, no fallback PSP, no release of a seat that was waiting on this pay. Poll.

**What do we store?** Provider payment id and status. Not the card. A repeat-pay token is the PSP's token.

**Redis.** Only `SUCCESS` by idempotency key, same as the LLD cache. `FAILED` is not cached, so a retry is allowed. The cache is not the book.

**Kafka.** `payment.captured` after the ledger commit, via the outbox. Downstream notification and booking confirmation. Not the thing that credits the balance.

**Monitoring**

- `PENDING` older than a few minutes. Reconciliation should be polling these.
- Webhook signature failures.
- Ledger credits whose provider id has no `SUCCESS` attempt. Should be zero.
- `SUCCESS` attempts with no ledger line. Should be zero. That is a broken transaction.
- Fallback rate to PSP B. A spike means A is declining.

---

## One-pass script

1. Card and UPI secrets stay at the PSP. We store a `txnId`.
2. `POST` writes `PENDING` before the user is sent away. The redirect back does not credit.
3. One success per idempotency key. The webhook moves `PENDING → SUCCESS` and writes the ledger in one transaction. A second webhook does nothing.
4. A definite decline can retry or fall back to the next PSP. A timeout stays on the same attempt and does not credit.
5. Redis caches success only. Kafka publishes `payment.captured` only after that commit.
