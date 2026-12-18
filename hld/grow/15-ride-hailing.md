# 15 — Ride hailing

A rider asks for a pickup and a drop. We store the trip, then offer it to the nearest available driver. One driver, one trip. The driver moving on the map is a hot location update. The assignment is a row.

The in-process version locks the driver and moves `AVAILABLE` to `ON_TRIP` only while the ride is still `REQUESTED`. Here that lock is two conditional updates in one transaction. The nearest scan is a Redis GEO query around the pickup, not a loop over every driver.

**60-min board:** trip row → GEO match → one winner on accept → live location → fare at the end.

---

## Functional

- Estimate a fare from pickup and drop.
- Request a ride. A retry of the same tap returns the same trip.
- Match the nearest driver who is online, free, and recently seen.
- The driver accepts. A second driver, or a second trip for this driver, loses.
- Rider tracks status and the driver on the map.
- Arrived, start, complete. The fare at the end can differ from the quote.
- Cancel before the trip starts frees the driver.
- Pay after the trip. The charge uses the trip id as the key.

Out of scope: maps and routing (an external API), the payment ledger (question 7), food dispatch (question 16 uses this same assign). Surge is a multiplier stored on the trip. It does not change who is nearest.

## Non-functional

| | Choice |
|--|--|
| Trip truth | Postgres. Status and `driver_id` live on the trip row |
| Who is nearby | Redis GEO for one city. A ping older than **30s** is not a candidate |
| One assignee | `UPDATE` the driver to `ON_TRIP` and the trip to `ASSIGNED` in one transaction. 0 rows means someone else won |
| Request retry | Idempotency key. One trip row |
| Live map | Status on a socket. Position sampled from Redis about every **5s** |
| Fare | Quote at request. Final fare at complete, using the surge already stored |

CAP: **the trip row and the driver row are CP.** The GEO index can be a few seconds stale. Two trips must not both believe they own the same driver.

---

## Back-of-envelope

One city, so the nearest-driver query is one place.

| Input | Number | Why |
|--|--|--|
| Drivers online | **50,000** | Fits in one GEO key |
| Location ping | Every **4s** | **~12,500 writes/s** into Redis. This is the spike |
| Stale | Last ping **> 30s** | Left out of match. A ghost car is worse than a slightly farther car |
| Active trips | **~10,000** | Each rider map reads Redis about every 5s, so **~2,000 reads/s** |
| Requests | **~100/s** at a rain peak | Matching is a GEO query plus one offer. Not the write spike |
| Offer | **15s** | No tap, mark the offer expired, try the next driver |
| First radius | **2 km**, then 4, then 6 | Stop after a couple of minutes and cancel the request |

10× drivers is 500,000 points and ~125,000 location writes/s. Split the GEO key by geohash cell inside the city. The trip row stays one row.

---

## APIs

**`POST /v1/trips/estimate`**

Pickup, drop. Maps returns distance and duration. Fare is `distance × rate × surge`. Surge is the multiplier for that cell right now. Nothing is stored yet.

**`POST /v1/trips`**

Header: `Idempotency-Key`. Body: pickup, drop.

```text
202 { tripId, status: MATCHING }
```

Same key returns the same `tripId`. It does not start a second match.

**Driver `POST /v1/trips/{id}/accept`**

Wins only if this driver is the open offer and the trip is still `MATCHING`.

**Driver location `POST /v1/drivers/{id}/location`**

`lat`, `lng`, `ts`. If `ts` is older than the last ping, drop it.

**Driver `POST /v1/trips/{id}/arrived`**, **`/start`**, **`/complete`**

The driver app sends these. Each one moves the trip only from the status before it. Complete also frees the driver and writes the final fare.

**`GET /v1/trips/{id}`**

Status, driver, last position and its timestamp. The socket is a faster copy of this. If the socket dies, the client polls.

**`POST /v1/trips/{id}/cancel`**

Before start: trip `CANCELLED`, driver `AVAILABLE` if one was assigned. After start: rejected, or a fee. The trip does not silently keep the driver.

---

## Architecture

```text
POST /trips
  Postgres: insert trip MATCHING, store quote, surge, idempotency key
  outbox trip.requested in the same transaction
  202 with tripId

Outbox → Kafka trip.requested     key = city (or pickup geohash)
  one city's matches stay ordered enough to retry

Dispatch
  Redis GEO around pickup
  skip OFFLINE, ON_TRIP, OFFERED, and last ping older than 30s
  nearest first
  UPDATE drivers SET status=OFFERED, offer_trip_id=:trip
    WHERE driver_id=:d AND status=AVAILABLE
  offer row, expires in 15s
  push the offer to that driver's app

Accept
  one transaction:
    UPDATE drivers SET status=ON_TRIP, active_trip_id=:trip
      WHERE driver_id=:d AND status=OFFERED AND offer_trip_id=:trip
    UPDATE trips SET driver_id=:d, status=ASSIGNED
      WHERE trip_id=:t AND status=MATCHING AND driver_id IS NULL
  either update returns 0 → roll back, the other side gets a conflict
  outbox trip.assigned

No accept by 15s
  UPDATE drivers SET status=AVAILABLE
    WHERE status=OFFERED AND offer_trip_id=:trip AND offer_expires < now()
  offer the next driver, or widen the radius

Location
  Redis GEOADD + last_ts
  match reads this
  a locations topic is analytics. Match does not wait on it

Rider
  socket for status changes
  map position from Redis, about every 5s, with the ping timestamp
  socket down → GET /trips/{id}

Driver POST /v1/trips/{id}/arrived
  trip ARRIVED, only from ASSIGNED, and only this driver

Driver POST /v1/trips/{id}/start
  trip IN_PROGRESS, only from ARRIVED

Driver POST /v1/trips/{id}/complete
  one transaction:
    UPDATE trips SET status=COMPLETED, final_fare=:fare
      WHERE trip_id=:t AND status=IN_PROGRESS AND driver_id=:d
    UPDATE drivers SET status=AVAILABLE, active_trip_id=NULL
      WHERE driver_id=:d AND status=ON_TRIP AND active_trip_id=:t
    outbox trip.completed
  either update returns 0 → roll back
Outbox → Kafka trip.completed     key = trip_id
  payment (question 7), idempotency key = trip_id
  a failed charge retries that payment. It does not put the driver back on the trip
```

```mermaid
flowchart LR
  RIDER[Rider] --> TRIP[Trip API]
  DRIVER[Driver app] -->|accept, arrived, start, complete| TRIP
  TRIP --> PG[(Postgres trip and driver)]
  PG --> OB[outbox in that commit]
  OB --> REQ[[trip.requested]]
  REQ --> MATCH[Dispatch]
  MATCH -->|who is near the pickup| GEO[(Redis GEO)]
  MATCH --> PG
  DRIVER -->|ping every 4s| GEO
  RIDER -->|map every 5s| GEO
  OB --> DONE[[trip.completed]]
  DONE --> PAY[Payment]
```

The driver app calls complete. The trip API commits the trip row, the driver row, and the outbox together. A relay reads the outbox and publishes Kafka. Postgres does not emit the event. Redis is the live point, not the signal that the trip ended.

Postgres decides who got the trip. Redis answers who is nearby and where they were a few seconds ago. Kafka starts the match only after the trip row commits, and it starts the charge only after complete. A message still in Kafka is not the assignment.

---

## Data

| Store | What | Key |
|--|--|--|
| Postgres `trips` | rider, pickup, drop, status, `driver_id`, quote, surge, final fare, idempotency key | Unique idempotency key. Shard by **city**, so assign and the driver row for that city meet in one place |
| Postgres `drivers` | `AVAILABLE` / `OFFERED` / `ON_TRIP` / `OFFLINE`, `offer_trip_id`, `active_trip_id` | The claim is this row |
| Postgres `offers` | trip, driver, `OFFERED` / `ACCEPTED` / `EXPIRED`, `expires_at` | One open offer per trip |
| Postgres `outbox` | `trip.requested`, `trip.assigned`, `trip.completed` | Same commit as the status change |
| Redis GEO | driver → lat/lng, plus `last_ts` | Per city, or per geohash cell when the write rate outgrows one key |
| Kafka `trip.requested` | dispatch | After the trip insert |
| Kafka `trip.completed` | charge | Key = `trip_id`. Question 7. One charge |

```text
MATCHING → OFFERED (driver) → ASSIGNED → ARRIVED → IN_PROGRESS → COMPLETED
    │            │
    │            └─ 15s, no tap → driver AVAILABLE, next driver
    └─ no driver / rider cancel → CANCELLED
```

`OFFERED` is the in-flight offer. Another dispatch in another pod sees it, so the same driver is not handed two trips.

---

## Consistency

- **Retry the request.** The idempotency key inserts one trip. The second POST reads that row and returns it.
- **Two riders, one driver.** The first accept moves the driver `OFFERED → ON_TRIP` for that trip. The second update changes 0 rows.
- **Two drivers accept one trip.** The trip update requires `driver_id IS NULL` and `status = MATCHING`. One commit wins. The loser stays `AVAILABLE` because their driver update rolls back with the trip update.
- **Offer expires while they tap.** The expiry update and the accept update both require `status = OFFERED` and this `offer_trip_id`. One of them changes 0 rows.
- **Cancel while matching.** Trip becomes `CANCELLED`. A late accept updates 0 trip rows, so the driver is not kept.
- **Cancel after assign, before start.** Trip `CANCELLED` and driver `AVAILABLE` in one transaction.
- **Stale ping.** Older `ts` is dropped. Match skips `last_ts` older than 30 seconds. The rider map shows the timestamp it does have.
- **Quote vs final.** Surge is copied onto the trip at request. Complete uses actual distance times that stored multiplier. A surge change during the ride does not rewrite the trip.
- **Payment.** Complete frees the driver before the charge returns. The payment key is the trip id, so a retry does not charge twice. The trip does not go back to `IN_PROGRESS` if the charge fails.

---

## Bottlenecks

| # | Where it breaks | What you do |
|--|--|--|
| 1 | Location writes | Redis GEO. The rider does not subscribe to every ping |
| 2 | One hot cell (airport, rain) | That cell's drivers are the match set. Widen the radius. Do not scan the whole city in Postgres |
| 3 | Offer wait | 15s then the next driver. The rider is in `MATCHING` the whole time and can cancel |
| 4 | Assign race | The transaction is two updates. It does not hold a lock across the driver's network |

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **Double tap request** | One trip | Same idempotency key |
| **Two riders, one nearest driver** | One assigned, one still matching | Driver row allows one `ON_TRIP` |
| **Second driver taps accept** | Conflict | Trip already has a `driver_id` |
| **Driver never taps** | Still searching | Offer expires, driver `AVAILABLE`, next candidate |
| **No drivers in range** | Cancelled after the deadline | Widen, then `CANCELLED`. Do not leave `MATCHING` forever |
| **Ping 2 minutes old** | That car is not offered | Excluded until a fresh ping |
| **Socket drops** | Map pauses, then resumes | `GET` returns status and last position |
| **GEO down** | New matches pause | Assigned trips stay in Postgres. We do not fall back to a full table scan |
| **Complete written, payment call dies** | Trip is done. Charge catches up | Same `trip_id` on the payment retry |

**Single points of failure**

- The trip and driver rows for that city. No assignment without that commit. The client retries accept. A second success is the same trip.
- Redis GEO. New matching stops. Trips already assigned still complete.

---

## Spike and scale

The spike is GPS, not requests. 50,000 drivers at one ping per 4 seconds is about 12,500 Redis writes a second. Requests at 100 a second are a rounding error next to that.

10× drivers splits the GEO key by cell. Match queries the pickup cell and its neighbors. The conditional update stays on the driver row. Do not put "who is assigned" in Redis. A lost key would give the same driver to two trips.

---

## Drill-downs

**Two riders, one driver.** Offer sets `OFFERED` only from `AVAILABLE`. Accept sets `ON_TRIP` only from that offer, and sets `driver_id` only if it is still null. The second rider is offered someone else.

**Stale location.** Drop an older timestamp. Skip anyone quieter than 30 seconds. Show the rider the time on the position we do draw.

**Request retry.** One idempotency key, one trip, one outbox event.

**Surge.** A multiplier on the quote, stored on the trip. Nearest driver is unchanged.

**Driver goes offline with no trip.** Status `OFFLINE` and remove the GEO member. An active trip is not cancelled by a dropped socket. The trip row still owns it.

**Why the offer is its own state.** The driver has to tap. Until they do, they are not `ON_TRIP`, and they are not free for a second trip either.

**Monitoring**

- Time to first offer, and time to `ASSIGNED`.
- Double-assign: two `ON_TRIP` rows for one driver, or two drivers on one trip. This stays zero.
- Offers that expire. A high rate means drivers are not seeing the offer, or the radius is wrong.
- Share of drivers with `last_ts` older than 30 seconds.
- Location ingest lag. Match is only as fresh as this.
- `trip.completed` with no successful payment after the retry window.

---

## One-pass script

1. Insert the trip `MATCHING` with the idempotency key, the quote, and the surge. Return the id. Kafka starts dispatch after that commit.
2. Redis GEO returns nearby drivers with a fresh ping. Offer the nearest. `OFFERED` means nobody else is offering them.
3. Accept is one transaction: driver `ON_TRIP`, trip `ASSIGNED`. The other rider and the other driver lose on 0 rows.
4. The map reads Redis every few seconds. Status moves arrived, started, completed. Cancel before start frees the driver in the same transaction.
5. The driver app calls complete. That transaction stores the final fare, sets the driver `AVAILABLE`, and writes `trip.completed`. The outbox relay publishes it. Payment uses the trip id. Redis is location. Postgres is who got the ride.
