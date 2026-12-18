# 17 — URL shortener

Someone hands us a long URL and gets back a short code. The visit is a lookup: code to long URL, then a redirect. Creates are rare. Redirects are the product.

The code is a counter turned into base62 and stored in Postgres. Redis remembers the hot ones. A click is counted after we already know where to send the browser. A lost count is a missing number. It is not a wrong destination.

**60-min board:** generate the code → row → Redis then Postgres on GET → 302 → clicks on Kafka.

---

## Functional

- Create a short link from a long URL. The response includes the code only after the row is committed.
- A retry of that create returns the same code.
- Optional custom alias. If that code is taken, the create fails.
- Visit `GET /{code}` and land on the long URL.
- Expire or delete a code. The next visit is a 404.
- Click counts, late and approximate, off the redirect path.

Out of scope: crawling the destination, auth on the long URL, a full analytics product. Same long URL may be shortened more than once. Deduping by the long URL is a product choice, not the lookup.

## Non-functional

| | Choice |
|--|--|
| Mapping | Postgres. `short_code` is the primary key |
| Redirect | Redis, then Postgres on a miss, then **302** |
| Create ack | After the primary commit. Then we fill Redis. A failed cache fill still returns the code |
| Alias | Same unique column as a generated code |
| Clicks | Kafka after the redirect decision. The 302 does not wait for it |
| Expiry | `expires_at` on the row. The cache TTL is the sooner of a few hours and that time |

CAP: **the mapping row is CP.** Two creates cannot both own one code. A cached redirect can be a few seconds behind a delete. A browser that we answer with 302 comes back to us, so a delete shows up on the next visit.

---

## Back-of-envelope

About **100 redirects per create**.

| Input | Number | Why |
|--|--|--|
| Redirects | **~1,000/s** average, **~10,000/s** peak | About 100M visits a day, peak near 10× |
| Creates | **~10/s** average, **~100/s** peak | The 100:1 split |
| Cache hit | **~90%** and higher for codes people actually share | Postgres sees roughly **~1,000 reads/s** at peak |
| Row | **~500 bytes** with the URL and indexes | **~1M new rows/day** is on the order of **1 GB/day**. A few years fits one primary |
| Code | Base62 of an integer, starting wide enough for **7** characters | 62^7 is trillions of codes. Creates at 100/s do not use that up |
| Click event | A few dozen bytes | 10,000/s is a small Kafka topic |

10× peak is ~100,000 redirects/s. Redis still holds the hot set. Postgres is sized for the misses, with replicas once one primary's reads hurt. Shard by `hash(short_code)` when storage or that read rate says so. The lookup is still one primary key.

---

## APIs

**`POST /v1/urls`**

Header: `Idempotency-Key`. Body: long URL, optional alias, optional `expires_at`.

```text
201 { shortCode, shortUrl }
```

Same key returns the same code. An alias that already exists is a conflict. We do not silently pick a different code.

**`GET /{shortCode}`**

302 `Location: long URL`, or 404 if the code is missing or expired. This is the hot path.

**`DELETE /v1/urls/{shortCode}`**

Removes the row and the Redis key. The next GET is a 404.

**`GET /v1/urls/{shortCode}/stats`**

The aggregated count. It can be behind the live redirects.

---

## Architecture

```text
POST /urls
  take the next integer from a block already handed to this node
  short_code = base62(that integer)
  or, if the client sent an alias, use that string and skip the counter
  INSERT into Postgres
    unique (short_code)
    unique (idempotency key)
  conflict on the key → return the row we already stored
  conflict on an alias → 409
  commit
  SET Redis code → long URL, with TTL
  201

The counter
  one Postgres row hands this node 1000 integers in one update
  UPDATE counter SET next = next + 1000 RETURNING next
  example: next was 5000, the update returns 6000, this node now owns 5000 through 5999
  each new URL takes the next integer from that range, so the codes are 5000, then 5001, then 5002
  the counter row is touched once per 1000 URLs, not once per URL
  a crash throws away whatever is left of the range. Those numbers are skipped and never reused
  the next node asks again and receives 6000 through 6999, so two nodes never share an integer

GET /{code}
  Redis GET
  hit, and not past expires_at → 302
  miss → Postgres by primary key
    found and live → SET Redis, 302
    missing or expired → 404
    a short negative cache so a scan of random codes does not all reach Postgres
  after the 302 is decided, publish a click
  the publish is not on the path of the response

Click
  Kafka clicks
  a consumer increments the count
  Kafka down → the redirect still returns
  the count skips ahead
```

```mermaid
flowchart LR
  C[Client] --> LB[LB]
  LB -->|POST| API[URL API]
  LB -->|GET code| REDIR[Redirect]
  API --> PG[(Postgres urls)]
  API --> R[(Redis code to URL)]
  REDIR --> R
  R -->|miss| PG
  REDIR --> C
  REDIR -.-> K[[clicks]]
  K --> COUNT[Count writer]
```

Postgres owns the mapping. Redis is the redirect cache. Kafka is the click stream after we have already chosen the Location. A create does not wait on the count, and a redirect does not wait on Kafka.

---

## Data

| Store | What | Key |
|--|--|--|
| Postgres `urls` | `short_code`, long URL, `expires_at`, owner, idempotency key | Primary key `short_code`. Shard later by **hash(short_code)** |
| Postgres `counter` | next integer | One row, updated only to hand out a block |
| Redis | code → long URL, or a short "missing" marker | TTL is a few hours, sooner if the row expires first |
| Kafka `clicks` | code, time | No order required. A viral code's events can land on many partitions |
| Count store | code → total | Written by the consumer. Redis `INCR` or a rollup table. Not read on the redirect |

```text
create → row committed → Redis filled → 201
visit  → Redis hit → 302
       → miss → Postgres → fill Redis → 302
       → missing or expired → 404
delete → row gone → Redis key gone → next visit 404
```

---

## Consistency

- **Retry the create.** The idempotency key is unique. The second insert conflicts and returns the original code. It does not mint another integer for that request. A lost response after commit is safe.
- **Two clients, one alias.** Both insert the same `short_code`. One commits. The other gets a conflict.
- **Generated codes.** The block is a range of integers, spent once in that process. Two nodes hold different blocks, so they do not hand out the same integer. The unique primary key is still there if a bug reuses one.
- **Read after create.** The 201 happens after the commit, and we set Redis before returning. If that set fails, the first GET misses and reads Postgres. The creator still lands on the right URL.
- **Delete.** The row goes first. Then the Redis key. A GET in between can still 302 until the key is gone. We retry the key delete. We send 302 so the browser does not store the Location on its own.
- **Expiry.** The row's `expires_at` wins. A cache hit past that time is a 404, and we drop the key. The TTL is only there so expired keys disappear even if nobody visits.
- **Replica lag.** A miss reads the primary. A replica that is a second behind would 404 a code that was just created. The primary lookup is one key.
- **Clicks.** The count moves when the consumer runs. A visitor is not blocked, and a missing event is not replayed from the redirect.

---

## Bottlenecks

| # | Where it breaks | What you do |
|--|--|--|
| 1 | Redirect QPS | Redis. Postgres only on a miss |
| 2 | One viral code | One small key. Redirect pods keep a few seconds of it in memory so a TV ad does not pin a single Redis core |
| 3 | Random 404 scans | Negative cache for a few seconds |
| 4 | Counter row | Updated once per 1000 creates, not once per create |
| 5 | Click topic | Many partitions, no key that forces one code onto one partition |

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **Create retried** | One short URL | Same idempotency key |
| **Alias taken** | Conflict | Unique `short_code`. We do not pick a substitute |
| **Redis down** | Redirects get slower | Each GET reads Postgres. One in-flight load per code so a miss does not become a stampede |
| **Postgres down, cache warm** | Hot links still redirect | 302 from Redis |
| **Postgres down, cache miss** | That visit fails | 503. We do not invent a long URL |
| **Create while the primary is down** | Create fails | 503. A replica is promoted before writes resume |
| **Kafka down** | The link still works | Clicks buffer or drop. The count is short |
| **Delete and Redis delete fails** | One more 302, then 404 | Retry the key delete. The row is already gone, so a later miss stays a 404 |

**Single points of failure**

- The primary for the mapping. Cached codes keep redirecting. New codes and cache misses wait.
- The counter row. Losing it stops new generated codes. Aliases and existing redirects keep working. A node that already holds a block can finish that block.

---

## Spike and scale

A viral link is one key and a lot of GETs. The row is a few hundred bytes. One Redis node can serve a very hot key until the CPU of that one key is the ceiling. Past that, the redirect process remembers the Location for a few seconds and stops asking Redis every time.

10× traffic adds redirect pods and Redis read capacity. The counter still hands out blocks. Shard the URL table by hash of the code when the misses, not the creates, outgrow one primary. Each shard is still a primary-key read.

---

## Drill-downs

**How the id is generated.** A counter hands each node a block of integers. The node encodes the next one as base62 and inserts it. Unused numbers in a crashed process are skipped, not reused. A custom alias does not touch the counter. It is the same unique column.

**Two creates, one code.** An alias race is the unique index. An idempotent retry is the idempotency key. A generated code collides only if a block were issued twice, and the insert would still fail.

**Alias already taken.** 409. The long URL is not stored under a different code unless the client asks again without that alias.

**Viral link.** One Redis key, then a few seconds of memory on the redirect pods. We do not split one string across shards. Clicks for that code are spread across Kafka partitions and summed later.

**301 vs 302.** 301 lets the browser remember the destination and skip us next time. Counts stop, and a delete still looks live on that browser. We send 302 so every visit asks us. Expiry and delete then work on the next click.

**Redirect database down.** Cached codes keep 302-ing. A miss returns 503. Creates wait for a primary. We do not redirect from memory that was never filled from a row.

**Why the cache is safe.** We do not edit the long URL. The value for a live code does not change. Delete and expiry remove it. The TTL is how long we are willing to serve a code we have already decided to drop, plus the retry of that delete.

**Monitoring**

- Redirect p99, split by cache hit and miss.
- Cache hit ratio. A drop means Redis or the TTL, and Postgres load follows it.
- 404 rate versus 503 rate. A 404 is a bad code. A 503 is us.
- Replication lag, once replicas exist. Misses stay on the primary until that lag is boring.
- Click consumer lag. The redirect p99 should not move with it.
- Counter block updates. They should be about creates divided by 1000.

---

## One-pass script

1. The code is base62 of a counter block. The row is inserted in Postgres, and the 201 waits for that commit. An alias is the same unique column.
2. GET reads Redis, then Postgres, and answers 302. A miss or an expiry is 404.
3. We send 302 so the browser comes back. A 301 would cache the destination without us.
4. Clicks go to Kafka after the Location is chosen. The redirect does not wait. The count can lag or skip.
5. Redis down means redirects hit Postgres. Postgres down means cached codes still work and everything else fails closed.
