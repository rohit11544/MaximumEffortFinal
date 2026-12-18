# 16 — Food delivery

A customer pays, a restaurant accepts, and a partner picks the order up. The match is question 15 with different names: the restaurant is the pickup, the customer address is the drop, and the partner is the driver. One order, one partner. Redis GEO finds who is nearby. Postgres decides who got it.

What this question adds is the kitchen and the money. The restaurant must not start until the payment is captured. A reject, a stock miss, or no partner after we cancel is a refund of that same order. The customer reads status from the order row. A push tells them it changed.

**60-min board:** pay → restaurant accept → ready triggers the same assign as a trip → track → refund when the order dies before delivery.

---

## Functional

- Browse restaurants and a menu near the customer.
- Place an order. A second tap returns the same order and does not charge again.
- Pay before the kitchen starts.
- Restaurant accepts, rejects, or marks ready. Accept decrements stock.
- On ready, offer the nearest free partner. Accept is one winner.
- Customer tracks status, and the partner on the map once assigned.
- Delivered closes the order.
- Cancel, reject, out of stock, or no partner after we give up: cancel and refund.

Out of scope: the payment ledger (question 7), the push providers (question 6), maps (external). Cash on delivery is the same order with the charge moved to `DELIVERED`. Walk the prepaid path. Search over restaurants is question 12's index if they ask.

## Non-functional

| | Choice |
|--|--|
| Order truth | Postgres. `GET /orders/{id}` reads the row even if a push is late |
| Menu | Cached. A paid order keeps its own item and price snapshot |
| Stock | `UPDATE qty = qty - n WHERE qty >= n` at accept. 0 rows means that item is gone |
| Pay before kitchen | Restaurant is notified only after payment is `SUCCESS` |
| One partner | Same as question 15. `OFFERED` then `ON_TRIP` and `rider_id` in one transaction |
| Who is nearby | Redis GEO. A ping older than **30s** is not a candidate |
| Refund | One refund per cancelled paid order. Key is the order id |

CAP: **the order row, the stock decrement, and the partner row are CP.** The menu and the GEO index can be a few seconds stale. Two partners must not both be on the same order.

---

## Back-of-envelope

One city. Lunch is about **10×** the mid-afternoon order rate. Location writes stay the same shape as question 15.

| Input | Number | Why |
|--|--|--|
| Menu and restaurant reads | **Tens of thousands/s** at lunch | Cache. Not the order table |
| Orders | **~20/s** normal, **~200/s** at lunch | Each one is a row, a payment, then a kitchen push |
| Restaurants accepting | A few thousand active | One tablet each. They are not the GEO spike |
| Partners online | **20,000** | Ping every **4s** → **~5,000 writes/s** into Redis |
| Offer | **15s** | No tap, free the partner, try the next one |
| Restaurant accept | **2 minutes** | No tap and no reject: cancel and refund |
| Stale ping | **> 30s** | Left out of match |
| Map | About every **5s** | Status from Postgres. Position from Redis |

10× orders is the lunch column, and it is still far below location writes. 10× partners splits the GEO key by cell, same as question 15.

---

## APIs

**`GET /v1/restaurants?lat=&lng=`** and **`GET /v1/restaurants/{id}/menu`**

From the catalog cache. Prices there can be a few seconds old.

**`POST /v1/orders`**

Header: `Idempotency-Key`. Body: restaurant, lines, address.

```text
202 { orderId, status: PAYMENT_PENDING }
```

Same key returns the same `orderId`. The row stores the item names and prices from this request.

**`POST /v1/orders/{id}/pay`**

Question 7, with the order id as the payment key. `SUCCESS` moves the order to `PAID` and then the restaurant is told. A definite failure stays off the kitchen. Silence stays `PAYMENT_PENDING` and the client polls.

**Restaurant**

- `accept` — stock decrement, then `PREPARING`. Only from `PAID`.
- `reject` — `CANCELLED`, then refund.
- `ready` — `READY_FOR_PICKUP`. This starts dispatch.

**Partner**

Location, `accept`, `picked-up`, `delivered`. Accept is the question 15 transaction.

**`GET /v1/orders/{id}`**

Status, payment, partner, last position and its timestamp. The socket is a faster copy. If it drops, the client polls.

**`POST /v1/orders/{id}/cancel`**

Before pickup: `CANCELLED`, refund if already paid, partner freed if one was assigned. After pickup: rejected. The food is already with the partner.

---

## Architecture

```text
POST /orders
  Postgres: insert PAYMENT_PENDING, snapshot lines and prices, idempotency key
  202 with orderId

Pay (question 7)
  SUCCESS → order PAID, outbox order.paid, same transaction as the payment success we already store
  FAILED  → PAYMENT_FAILED, kitchen never hears it
  silence → stay PAYMENT_PENDING, poll the same key

Outbox → Kafka order.events     key = order_id
  notify the restaurant app (question 6)
  the tablet does not read Kafka

Restaurant accept
  for each line, in item-id order:
    UPDATE stock SET qty = qty - n WHERE item_id = ? AND qty >= n
  any 0 rows → put back the lines already taken, leave the order PAID, restaurant can reject
  all lines taken → status PREPARING

Reject or accept timeout (2 min still PAID)
  order CANCELLED
  outbox refund, key = order_id

Ready
  status READY_FOR_PICKUP
  outbox starts dispatch

Dispatch (question 15)
  Redis GEO around the restaurant
  skip offline, on a delivery, already offered, ping older than 30s
  nearest partner → OFFERED for 15s
  accept in one transaction:
    partner ON_TRIP only from that offer
    order rider_id set only if it is still null and status is READY_FOR_PICKUP
  no tap → partner AVAILABLE, next partner, then a wider radius

Location
  Redis GEOADD + last_ts
  customer map samples it about every 5s

Delivered
  order DELIVERED, partner AVAILABLE, one transaction
  outbox for the customer push

Refund
  question 7 with key = order_id
  order stays CANCELLED
  payment moves to REFUNDED when that call succeeds
  a second refund event hits the same key
```

```mermaid
flowchart LR
  C[Customer] --> ORD[Order API]
  ORD --> PG[(Postgres order and stock)]
  ORD --> PAY[Payment]
  PAY -->|SUCCESS| PG
  PG -->|paid| N[Notify restaurant]
  RESTO[Restaurant accept] --> PG
  PG -->|READY_FOR_PICKUP| DISP[Dispatch]
  DISP -->|near the restaurant| GEO[(Redis GEO)]
  DISP --> PG
  RIDER[Partner ping] --> GEO
  C -->|map every 5s| GEO
```

Postgres is the order, the stock, and the partner. Redis is the menu and who is near the restaurant. Kafka runs after the commit: tell the restaurant, start dispatch, tell the customer. Dispatch does not assign from a message that has not been committed, and the customer can always `GET` the row.

---

## Data

| Store | What | Key |
|--|--|--|
| Postgres `orders` | restaurant, customer, address snapshot, status, payment status, `rider_id`, promised ETA, idempotency key | Unique idempotency key. Shard by **city** with the partners, same as the trip shard |
| Postgres `order_lines` | item, name, price, qty, frozen at place time | Refunds and the kitchen use this, not the live menu |
| Postgres `stock` | item, qty | Conditional decrement at accept |
| Postgres `partners` | `AVAILABLE` / `OFFERED` / `ON_TRIP` / `OFFLINE`, offer order id | The claim, same columns as the driver row |
| Postgres `outbox` | paid, ready, assigned, delivered, refund | Same commit as the status change |
| Redis menu | restaurant menu | Short TTL. The order snapshot wins after place |
| Redis GEO | partner → lat/lng, `last_ts` | Around the restaurant at dispatch time |
| Kafka `order.events` | notify and dispatch | Key = `order_id` |

```text
PAYMENT_PENDING → PAID → PREPARING → READY_FOR_PICKUP → RIDER_ASSIGNED → PICKED_UP → DELIVERED
        │           │         │              │
        │           │         │              └─ offer expires → next partner
        │           └─ reject, stock miss, 2 min silence, customer cancel → CANCELLED → refund
        └─ definite pay failure → PAYMENT_FAILED, no refund, no kitchen
```

---

## Consistency

- **Double tap.** One idempotency key, one order. Pay uses that order id, so a second pay call sees the question 7 row.
- **Pay not finished.** Status stays `PAYMENT_PENDING`. The restaurant consumer only runs after `PAID`. A timeout does not both charge and ignore the order: poll the payment, then mark `PAID` or `PAYMENT_FAILED`.
- **Out of stock after pay.** The menu still showed the item. Accept updates `qty WHERE qty >= n`. A miss rolls back the other lines. The restaurant rejects, or the order is cancelled, and the refund uses the order id.
- **Restaurant silent.** After 2 minutes still `PAID`, cancel and refund. A late accept updates 0 rows.
- **Two partners, one order.** `rider_id` is set only while it is null. One commit wins.
- **One partner, two orders.** `OFFERED` only from `AVAILABLE`. The second offer updates 0 rows.
- **No partner.** Stay `READY_FOR_PICKUP`, widen, keep offering. If we then cancel, the customer is refunded. The cooked food is not a second order.
- **Cancel after pickup.** Rejected. Status stays `PICKED_UP` until `DELIVERED`.
- **Push late.** `GET` returns the committed status. The map shows the ping timestamp. A partner quieter than 30 seconds is not drawn as live, and was not eligible to be assigned.
- **Menu edit after pay.** The line snapshot is the price we charged and the qty we cook.

---

## Bottlenecks

| # | Where it breaks | What you do |
|--|--|--|
| 1 | Lunch browse | Menu cache. Place-order still writes Postgres |
| 2 | One restaurant's stock row | A few hot items. The conditional update is the cap. A miss becomes a reject, not a queue of oversells |
| 3 | Partner GPS | Redis GEO. The customer does not get every ping |
| 4 | Ready burst at lunch | Same offer path as question 15. 15s then the next partner. The order stays `READY_FOR_PICKUP` |
| 5 | Refund retry | One key per order. The cancel row is already committed, so a second event does not cancel twice |

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **Double tap place** | One order | Same idempotency key |
| **Pay times out** | Still pending | Poll question 7. Restaurant is not notified |
| **Pay declined** | Failed, nothing to refund | `PAYMENT_FAILED` |
| **Item gone at accept** | Order cancelled, money back | Stock update returned 0. Refund key = order id |
| **Restaurant rejects or ignores** | Cancelled, money back | `CANCELLED` from `PAID` only. Late accept loses |
| **Two partners tap** | One assigned | One `rider_id` update returns 1 |
| **No partner in range** | Still "finding a partner", then cancelled if we stop | Widen first. Cancel refunds |
| **Partner ping is old** | Map shows the last time | Match skips them |
| **Socket down** | Status still moves | `GET` the order |
| **GEO down** | Ready orders wait | Do not scan every partner in Postgres |
| **Refund call dies** | Order already cancelled | Retry the same order id until the refund is `SUCCESS` |

**Single points of failure**

- The order row. No kitchen and no partner without that commit.
- The partner row for the city, same as the driver row. A lost GEO key stops new offers. Orders already `RIDER_ASSIGNED` still deliver.

---

## Spike and scale

Lunch is a browse spike and an order spike together. Cache the menu. The order insert and the stock update stay on Postgres.

Partner location is the steady hot write, a few thousand a second in this city. Lunch does not multiply GPS by 10. It multiplies `POST /orders` and restaurant notifications.

10× partners is the question 15 split: GEO by cell, assignment still on the partner row.

---

## Drill-downs

**Duplicate place.** Same key, same order, same payment key.

**Out of stock after payment.** The cache was wrong. The stock `UPDATE` is right. Failure cancels and refunds. Lines already decremented are put back in that same attempt.

**Restaurant does not accept.** Two minutes, or an explicit reject. Both set `CANCELLED` only from `PAID`, then one refund.

**No partner nearby.** Same widen-and-retry as a trip with no driver. Giving up refunds a paid order. The food is already the restaurant's; we do not create another order to represent the waste.

**Location vs ETA.** Checkout stores prep time plus the route. After assign, the live figure is the remaining route from the last Redis point. The timestamp on that point is what we show. We do not route from a ping older than 30 seconds.

**Why ready starts dispatch.** The partner is matched to the restaurant, not to the moment of payment. Offering at `PAID` leaves them waiting on the cook. The assign SQL is unchanged if you later pull that offer a few minutes forward.

**Monitoring**

- Orders `PAID` longer than 2 minutes. The restaurant timer is late.
- Time from `READY_FOR_PICKUP` to `RIDER_ASSIGNED`.
- Double-assign: two partners on one order, or one partner `ON_TRIP` for two orders. Stays zero.
- Refunds still open after cancel. The payment retry has not landed.
- `PAYMENT_PENDING` older than the payment poll window.
- Share of partners with `last_ts` older than 30 seconds.

---

## One-pass script

1. One order row, snapshotted lines, idempotency key. Pay through question 7. The kitchen hears the order only after `PAID`.
2. Accept decrements stock with a conditional update. A miss, a reject, or two minutes of silence cancels and refunds that order id once.
3. Ready starts the question 15 match around the restaurant. One partner, 15-second offer, 0 rows for everyone else.
4. The customer reads status from Postgres. The map samples Redis every few seconds and shows the ping time.
5. Delivered frees the partner. A cancel before pickup frees them too, and refunds if the charge already succeeded.
