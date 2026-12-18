# 8 — Flight booking

Search is a read. The booking is the reservation flow: hold the seats for a short time, pay once, confirm, or release. Two people cannot hold the same seat. A retry of the same payment must not charge twice.

This is the seat version of the cart checkout. A seat is held once. A SKU was a quantity. The pay path is the same: a session, a status, an idempotency key, and the payment call **after** the status is saved.

**60-min board:** hold → pay with the same key → confirm or release → the seat row is the lock.

---

## Functional

- Search flights and seats. This can be cached and a few seconds stale.
- Hold a set of seats. They stay unavailable until payment or until the hold expires.
- Pay with an idempotency key. The booking calls the payment service only after the row is `PAYMENT_IN_PROGRESS`. A second tap does not call it. A lost response retries the same key.
- Success confirms the seats. Failure leaves the hold so they can retry until it expires.
- Expiry releases the seats for someone else.
- The client can read the booking status at any time: awaiting payment, payment in progress, failed, confirmed, expired.

Out of scope: airline crew rostering, fare rules beyond a price on the seat, the PSP internals. Question 7 owns the charge, the webhook, and the ledger. This service does not store the card and does not read the payment Redis.

## Non-functional

| | Choice |
|--|--|
| One seat, one holder | `UPDATE seat SET HELD WHERE status = AVAILABLE`. 1 row or 0. Not a lock in application memory |
| Hold | A few minutes. A sweeper releases `HELD` after `expires_at` |
| Pay retry | The booking stops a second tap. The payment service returns the open attempt when this service retries a call whose response was lost |
| Payment unknown | Stay `PAYMENT_IN_PROGRESS`. Do not confirm and do not release. The payment row stays `PENDING` |
| Search | Cached. The seat row is what actually holds the seat |

CAP: **the seat row and the booking row are CP.** A cached "12 seats left" can be wrong. A double booking cannot.

---

## Back-of-envelope

| Input | Number | Why |
|--|--|--|
| Searches | **Tens of thousands/s** on a sale | Read cache. Not the seat table |
| Seats on one flight | **~200** | The write set is tiny |
| Holds | A few hundred at once per flight | Each hold is one conditional update per seat |
| Pay | One call to the payment service per booking, after the row commits | The bank call is question 7. This request does not wait on it while holding the seat lock |
| Hold TTL | **~10 minutes** | Long enough to pay. Short enough to free abandoned seats |

The spike is search. The correctness problem is the last seat. 10× users means more search replicas. It does not mean 10 copies of the seat row.

---

## APIs

**`POST /v1/bookings`**

Body: flight id, seat ids. Creates the booking and holds the seats, or holds none.

```text
202 { bookingId, status: AWAITING_PAYMENT, expiresAt, amount }
```

If any seat is not `AVAILABLE`, no seat stays held and the response is a conflict.

**`POST /v1/bookings/{id}/pay`**

Header: `Idempotency-Key`.

- Lock the booking row.
- Reservation expired: `EXPIRED`, seats released, return. No payment call.
- Already `CONFIRMED`: return it. No payment call.
- Already `PAYMENT_IN_PROGRESS`: return that status. No second call.
- `AWAITING_PAYMENT` or `PAYMENT_FAILED`, and `expires_at` has not passed: set `PAYMENT_IN_PROGRESS`, store the idempotency key, commit, release the row lock, then call the payment API with that same key.
- The payment API returns the existing `txnId` when this call is a retry of one it already accepted. A definite failure there comes back as `PAYMENT_FAILED`. Seats stay `HELD` until `expires_at`.

**`GET /v1/bookings/{id}`**

The status above. The client polls this. It does not guess from a timeout.

---

## Architecture

```text
Search
  Redis: flight list and free count
  miss or exact check → Postgres seats
  a hold does not trust Redis

POST /bookings
  Postgres, one flight shard
  for each seat, in a fixed order:
    UPDATE seat SET HELD, booking_id, expires_at
      WHERE seat_id = ? AND status = AVAILABLE
    0 rows → release every seat this request already held, return conflict
  insert booking AWAITING_PAYMENT
  Redis free-count is not updated inside this transaction
  it expires on its own, or the next search rebuilds it

POST /pay
  lock the booking row. The payment service does not read the seat table.
  reservation expired → EXPIRED, release seats, return
  CONFIRMED → return it
  already PAYMENT_IN_PROGRESS → return it. A second tap stops here.
  AWAITING_PAYMENT or PAYMENT_FAILED, and expires_at has not passed
    → set PAYMENT_IN_PROGRESS, store the idempotency key, commit
    → release the row lock
    → call the payment API with that same key

  response lost → call the payment API again with the same key
    it returns the open attempt. The bank is not called twice.
  payment SUCCESS → seats CONFIRMED, booking CONFIRMED, outbox row
  payment FAILED → booking PAYMENT_FAILED, seats stay HELD until expires_at
    the next tap may call again with the same key. Question 7 mints a new txnId.
  payment PENDING → stay PAYMENT_IN_PROGRESS. Do not release.

payment.captured
  only after question 7 has committed the ledger credit
  confirm the seats if this booking is still PAYMENT_IN_PROGRESS
  a second delivery changes 0 rows

Outbox relay → Kafka booking.confirmed
  only after the confirm commit
  notification (question 6) sends the ticket
  if the message is lost, the sweeper republishes from the outbox row

Sweeper
  reads Postgres
  HELD and expires_at passed and booking is not PAYMENT_IN_PROGRESS
    → seat AVAILABLE, booking EXPIRED
  if payment is in progress, do not release
    the attempt is still PENDING in question 7
```

```mermaid
flowchart LR
  APP[App] --> API[Booking API]
  API --> R[(Redis search cache)]
  API --> PG[("Postgres seats HELD plus expires_at")]
  API -->|IN_PROGRESS committed| PAY[Payment API]
  CAP[[payment.captured]] --> API
  PG --> OB[Outbox]
  OB --> K[[booking.confirmed]]
  K --> N[Notifications]
  SW[Sweeper] --> PG
```

Redis is the search cache. Postgres is the seat and the booking. Kafka is only the ticket event after confirm. It is not in front of the hold. Two users racing for one seat must see the `UPDATE` result now. A message still sitting in Kafka cannot be the thing that decides who got the seat.

---

## Data

| Store | What | Key |
|--|--|--|
| Postgres `seats` | flight, seat, status `AVAILABLE` / `HELD` / `CONFIRMED`, `booking_id`, `expires_at` | The hold. One row per seat. All seats of a flight on **one shard** |
| Postgres `bookings` | user, seat ids, amount, status, `expires_at`, idempotency key, `txnId` | The order row. Unique idempotency key once pay starts. `txnId` comes back from question 7 |
| Postgres `outbox` | `booking.confirmed` not yet published | Same commit as confirm |
| Redis | flight list and free count | Short TTL. Never the lock |
| Kafka `booking.confirmed` | ticket email and push, after confirm | Key = `booking_id`. Replay from the outbox |

```text
AWAITING_PAYMENT → PAYMENT_IN_PROGRESS → CONFIRMED
        │                    │
        │                    └─ payment FAILED → PAYMENT_FAILED → same key again if expires_at has not passed
        └─ TTL → EXPIRED, seats released
```

`PAYMENT_IN_PROGRESS` is the in-flight payment. It is a column, so another API pod sees it.

---

## Consistency

- **Last seat.** Conditional update. No in-memory seat lock. The loser rolls back the seats they did hold.
- **All seats or none.** Update in seat-id order. On the first 0-row update, release the ones already held.
- **Same pay key.** Stored on the booking before the payment call. A second tap sees `PAYMENT_IN_PROGRESS` and does not call. A lost response calls question 7 again with the same key and gets the same attempt.
- **In progress.** The client gets `PAYMENT_IN_PROGRESS` and polls the booking. The payment attempt stays `PENDING` until the webhook.
- **Definite failure.** Status `PAYMENT_FAILED`. Seats stay held. The same key may call question 7 again while `expires_at` has not passed. Question 7 mints a new `txnId`.
- **Hold expires during payment.** The sweeper must not free seats while status is `PAYMENT_IN_PROGRESS`. If question 7 then says success, confirm. If it says no, then release. Releasing first and then learning the charge succeeded is a paid booking with no seat.
- **Payment succeeded, confirm write fails.** The `txnId` is already on the booking. Seats stay `HELD`. The `payment.captured` delivery, or a retry of the same key, confirms. It does not charge again and it does not release.
- **Cache.** Free-count in search can be high. The hold still fails closed on the seat row.

---

## Bottlenecks

| # | Where it breaks | What you do |
|--|--|--|
| 1 | Search at a sale | Cache and replicas. Seat rows are not on that path |
| 2 | One hot flight | Its seats live on one shard. 200 conditional updates is the cap, and it is enough |
| 3 | PSP latency | Status is already `PAYMENT_IN_PROGRESS` and the row lock is released. The payment call is question 7 |
| 4 | Sweeper versus pay | Sweeper skips `PAYMENT_IN_PROGRESS`. Pay checks `expires_at` before calling the payment API |

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **Two users, last seat** | One hold, one conflict | One `UPDATE` returns 1 |
| **Hold of A1 works, A2 is taken** | No booking | A1 released |
| **Double click pay** | One charge | Second tap sees `PAYMENT_IN_PROGRESS` and does not call |
| **Payment call times out** | In progress | Retry the same key against question 7. That returns the open attempt. Do not release. Do not send a new key |
| **Payment says no** | Failed, seats still held until `expires_at` | `PAYMENT_FAILED`. Same key may try again. New `txnId` |
| **Payment succeeded, process dies before confirm** | Poll returns confirmed once the retry writes it | Same key, `txnId` already stored, seats `HELD` → `CONFIRMED` |
| **User walks away** | Seats come back | Sweeper, only if payment is not in progress |
| **Search said 1 seat left** | Hold fails | Cache was stale. The seat row wins |

---

## Spike and scale

A fare sale is a search spike. Holds are much fewer. Size the cache for search. Size the flight shard for the seat updates.

10× traffic adds search replicas. The seat row stays one row. Do not put the inventory lock in Redis. A lost Redis key would sell the seat twice. Redis can cache the free count only.

---

## Drill-downs

**Two users, one seat.** `WHERE status = AVAILABLE`. The second update changes 0 rows.

**Hold expires during payment.** Do not release while `PAYMENT_IN_PROGRESS`. Ask question 7. Then confirm or release.

**Payment succeeded, confirm failed.** The `txnId` is on the booking. Seats are still `HELD`. `payment.captured`, or a retry of the same key, confirms. It does not charge again.

**Why can the client retry?** `GET` shows the status. A second tap while `PAYMENT_IN_PROGRESS` does not call the payment service. After a definite failure, the same key may call again until `expires_at`. A new key on an in-progress booking is rejected.

**Inventory cache.** Search may over-count free seats. The hold does not read the cache.

**Monitoring**

- Holds that expire with a payment still `PAYMENT_IN_PROGRESS`. The sweeper is wrong if this is non-zero.
- `PAYMENT_IN_PROGRESS` older than the PSP timeout.
- Confirmed payments with a seat still `HELD`. The confirm write did not finish.
- Search free-count versus a count of `AVAILABLE` rows. Drift is fine. A confirmed seat still showing free for minutes is not.

---

## One-pass script

1. Search is cached. The hold is `UPDATE seat SET HELD WHERE AVAILABLE`. One seat, one holder. All seats or none.
2. The booking row is `AWAITING_PAYMENT` with an expiry. The sweeper releases abandoned holds.
3. Pay sets `PAYMENT_IN_PROGRESS`, commits, and releases the row lock before calling question 7. A second tap does not call. A lost response retries the same key and gets the same attempt.
4. Success confirms the seats. A definite no leaves them held for a retry. Silence stays in progress. Question 7 owns the bank call.
5. Do not free seats while payment is in progress. Redis is only the search cache. Kafka fires only after the seat is `CONFIRMED`.
