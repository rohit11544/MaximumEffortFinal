# 21 — Rate limiter

Every API pod has to enforce one shared budget. The in-process limiter locks a bucket that lives in that process. Ten pods would then allow ten times the limit. The bucket moves to Redis, and one Lua script refills it and takes a token in a single round trip.

The algorithm we walk is the token bucket. A logged-in caller is limited by user id. A caller who is not logged in is limited by IP. Reads fail open if Redis is down. Placing an order, withdrawing, and sending an OTP fail closed.

**60-min board:** one key per caller → Lua token bucket → 429 before the handler → fail open on reads, fail closed on money.

---

## Functional

- Allow the request, or answer **429** with `Retry-After`.
- Tell the client the limit, how many tokens remain, and when the bucket is full again.
- Use a different budget for reads than for orders, so a chart refresh cannot spend the order budget.
- A logged-in user is counted once, whichever pod received the call.
- An anonymous caller is counted by IP.

Out of scope: the CDN and the WAF that drop a volumetric flood before it reaches the app. This limiter is the line for callers who already reached an API pod. Question 3 still dedupes an order. This check only counts attempts.

## Non-functional

| | Choice |
|--|--|
| Algorithm | Token bucket. Capacity is the burst. Tokens refill continuously |
| Where the bucket lives | Redis. One Lua script reads, refills, takes a token, and writes |
| Key | `user:{id}:orders` or `user:{id}:reads` when the caller is logged in. `ip:{addr}` when not |
| Check cost | One round trip, before the handler. Over budget means the handler does not run |
| Redis timeout on a read | Allow, and alert. The quote screen stays up |
| Redis timeout on an order, a withdraw, or an OTP | **429**. Those paths do not run with no cap |
| A lost Redis key | The next call starts from a full bucket. A restart grants a fresh burst. It does not grant a second copy of an order |

CAP: **the bucket is AP.** Two pods can briefly disagree if Redis is partitioned, and the fail-closed paths would rather reject. The money move is still question 20. The limiter is not a lock on the balance.

---

## Back-of-envelope

| Input | Number | Why |
|--|--|--|
| API pods | **tens to a few hundred** | Each would have enforced its own limit if the map stayed in memory |
| Checks at the open | **~50,000/s** | One Redis call each. A cluster handles this |
| Order posts | **~2k–5k/s** at 9:15 | Fail-closed. Still one Lua call, then question 3 |
| Example order budget | Burst **10**, refill **5 per second** | A double tap gets through. A tight loop does not |
| Example read budget | Burst **100**, refill **50 per second** | Quotes and the portfolio |
| One key | A few bytes, `tokens` and `last_refill_ms` | A hot user is one key on one Redis node |
| Anonymous | IP key, a tighter budget | Many users behind one NAT share it, so the logged-in key is the one that matters once they authenticate |

10× pods does not 10× the allowed rate. The key is shared. 10× users is 10× keys, spread by hash slot.

---

## APIs

This is middleware, not a product the app calls on its own.

```text
Client → load balancer → API pod
  middleware builds the key and the route class
  EVAL the token-bucket script
  allowed → handler
  denied  → 429
            Retry-After: seconds until one token
            X-RateLimit-Limit, Remaining, Reset
```

The script, in one call:

```text
read tokens and last_refill_ms
add (now − last_refill) × refill_rate
cap at capacity
if tokens >= 1
  subtract 1
  write both fields
  return allow, and the remaining tokens
else
  write the refilled count without subtracting
  return deny, and the wait for one token
set a TTL of an hour so idle keys disappear
```

Two commands, an `INCR` and then a check, let two pods both observe the last token. The script is the lock the in-process bucket used, held only for that one Redis call.

---

## Architecture

```text
Request
  if Authorization present → key = user id + route class
  else → key = IP
  capacity and refill come from the tier config, cached on the pod
  Redis EVAL
  allow or 429

Tier config
  Postgres or a config file: free versus a higher cap
  the pod passes capacity in as an argument
  the Redis hash stores tokens and the timestamp, not the policy

Deny cache on the pod
  if Redis just returned deny-until time T
  further calls for that key before T can 429 locally
  this only short-circuits denies
  an allow still asks Redis, so a pod cannot secretly grant extra tokens
```

```mermaid
flowchart LR
  C[Client] --> LB[LB]
  LB --> API[API pods]
  API --> RL[Limiter]
  RL --> R[(Redis token buckets)]
  RL -->|allow| APP[Handler]
  RL -->|deny| DENY[429]
```

Redis holds the buckets. Postgres holds the tier numbers, and the pod can cache those for a minute. The handler sees only the requests that got a token. Kafka is not on this path. A delayed count would be a limit that is already too late.

---

## Data

| Store | What | Key |
|--|--|--|
| Redis hash | `tokens`, `last_refill_ms` | `rl:{userId}:orders`, `rl:{userId}:reads`, or `rl:ip:{addr}` |
| Pod memory | deny-until for a key Redis just rejected | Dropped any time. It cannot allow |
| Config | capacity and refill per route class and tier | Read at the call. A change applies on the next request |

```text
tokens = min(capacity, tokens + elapsed_ms × refill_per_ms)
allowed when tokens >= 1, then tokens -= 1
```

A fixed window would be one counter per clock minute. It is simpler, and at the boundary of two minutes it can allow twice the budget. A sliding log would store every timestamp and be exact, at a key that grows with the call rate. The token bucket is the one in the script above. Those two stay as the reason this script looks the way it does.

---

## Consistency

- **Ten pods.** They all `EVAL` the same key. The budget is the Redis number, not the sum of ten local maps.
- **Two requests, one token.** The script refills and subtracts before it returns. The second call sees the subtracted value.
- **Retry of an order.** This call takes another token. Question 3 and question 20 still post the order and the money once. The limiter is counting tries.
- **Clock.** The pod passes `now` into the script. Pods with skewed clocks refill at slightly different rates. NTP keeps that small. The script does not compare two pods' clocks to each other.
- **Idle key expired.** The next request starts at full capacity. That is a fresh burst, which the bucket already allows up to `capacity`.
- **Tier change.** The next call passes the new capacity. The stored token count is capped to it inside the script.
- **Reads while Redis is timing out.** The request proceeds. The alert fires. A user can go over the read budget during the outage.
- **An order while Redis is timing out.** 429. No token, no handler, no second path that "just places it."

---

## Bottlenecks

| # | Where it breaks | What you do |
|--|--|--|
| 1 | Check on every request | One Lua call. The handler is not reached on a deny |
| 2 | One abusive user | One hot key. A single key of two numbers is cheap. The deny-until cache keeps the loop off Redis |
| 3 | A NAT, many anonymous users | They share an IP key. After login, the user id is the key |
| 4 | Redis CPU | Cluster on the hash of the key. A user's orders and reads are two keys and can land on different nodes |

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **Over the order budget** | 429 and a retry time | Handler not called |
| **Burst of 10, then steady** | The burst succeeds, then about 5 per second | Capacity, then the refill |
| **Same user, two pods** | One shared budget | Both call the same key |
| **Redis down, opening the app** | Quotes still load | Fail open. Alert |
| **Redis down, placing an order** | 429 | Fail closed |
| **Redis failover** | A short burst of 429s or a fresh bucket | The key is recreated at full capacity if it was lost |
| **Client retries the same order hard** | Later tries get 429 | The first try that passed still dedupes in question 3 |

**Single points of failure**

- Redis for the fail-closed routes. Those routes stop when it stops.
- A pod. It is stateless. The bucket is not on it.

---

## Spike and scale

Market open is a spike of reads and of order posts. They are different keys, so the read spike cannot empty the order bucket.

10× API pods adds no extra allows. 10× users adds keys. A single noisy caller is one key plus the local deny cache. The WAF is what absorbs an anonymous flood that never presents a user id.

---

## Drill-downs

**Why the process-local map is wrong here.** The lock made one JVM exact. The second JVM has its own map. A limit of 5 orders a second on 20 pods is 100 orders a second if you leave the map where the LLD put it.

**Token bucket.** Burst up to capacity, then a steady refill. A double tap fits in the burst. A script looping on place-order empties it and then waits.

**Fixed window, if they ask.** One counter per minute is a single `INCR`. In the last second of minute 1 and the first second of minute 2 the caller can spend both windows. That is the burst we refused.

**Sliding log, if they ask.** Keep every timestamp for the last second and count them. Exact, and the key grows with traffic. Fine for a small limit, heavy as the default for every read.

**User versus IP.** The user id is the key after login. The IP is the key before that, and for anonymous abuse. One office NAT must not be the budget for every logged-in customer inside it.

**Fail open and fail closed.** A missed read is a product outage. A missed cap on withdraw is a real loss. The split is by route, using the same script.

**Monitoring**

- 429 rate by route class. A spike on orders is either abuse or a budget set too low.
- Redis timeout rate, next to fail-open allows and fail-closed rejects.
- Lua p99. This sits in front of every request.
- One key whose deny rate dominates. That is the hot caller.
- Orders that reached question 3 while Redis was unhealthy. This stays zero.

---

## One-pass script

1. The bucket is a token bucket in Redis. Capacity is the burst, refill is the steady rate. One Lua script refills and takes the token.
2. The key is the user id and the route class. Anonymous traffic uses the IP. Ten pods share that key.
3. Over budget is a 429 before the handler. A retry still spends a token. The order and the ledger dedupe on their own keys.
4. Reads proceed if Redis is down. Orders, withdrawals, and OTPs do not.
5. A fixed window can double up at the minute boundary. A sliding log is exact and fat. The script we run is the token bucket.
