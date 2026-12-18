# Rate limiter

The check runs in the gateway, before Search. The counters live only in Redis. The database holds the rule, and a request never writes it.

```mermaid
flowchart LR
  C[Client] -->|1 request| GW[Gateway]
  DB[(Config DB)] -->|2 rule, about every 60s| GW
  GW -->|3 EVAL token bucket| R[(Redis)]
  GW -->|4 token left| S[Search]
  GW -->|5 none left| D[429]
```

1. The key is `rl:{user or ip}:{endpoint}`. A logged-in caller uses the user id. An anonymous caller uses the IP. Search and orders are different keys, so a search burst cannot spend the order budget. The rule, such as 100 requests a minute for a free plan, sits in Postgres and is cached in the gateway for about 60 seconds.
2. The algorithm is a token bucket. Capacity is the burst. Tokens refill from the last request time, so an unused second leaves credit. A fixed window can allow twice the limit at the boundary, 100 at 12:00:59 and 100 at 12:01:00. A sliding log is exact and stores every timestamp.
3. A retry still spends a token, because the limiter is protecting load. It does not look at the idempotency key. Search returns the existing row on its own.
4. Redis down, a search is allowed through a small in-memory limiter on that gateway, about `limit / N` pods, so the pods together stay near the real limit. Login, OTP, and payments are rejected. Postgres being down changes nothing on this path: the gateway keeps the last rule it cached.

## What the Lua script is

Lua is a small language Redis can run inside itself. The gateway sends one script with the key, the capacity, and the refill rate. Redis runs that script from start to finish on that key before any other command touches it.

The script does four things: read the tokens and the last time, refill from how long has passed, take one token if one remains, and write the new count. A key that sits idle gets a TTL of about two refill windows and disappears. The time comes from Redis, so two gateways with different clocks still agree.

That script is the whole check. Config is a normal cached read. Search does not run a script. Without the script, two gateways can both read "1 token left" and both allow the request.

## Why the counters are cheap

A restart wipes the buckets. The user gets a fresh one. The damage is at most one window of extra traffic. This is a soft limit, not a ledger. A replica failover loses only the last few replicated writes. Saving the counters to disk is wasted work, because a counter from ten minutes ago is already the wrong window. OTP and payments, where a fresh bucket is not acceptable, use a durable conditional update and pay the latency there.

Only active users have a key.

| | |
|--|--|
| Active users in a window | 10M |
| One bucket | about 150 bytes |
| Memory | 10M × 150 bytes ≈ 1.5 GB |
| Five keys per user | about 7 GB |

That fits one modest Redis. Idle users cost nothing because the key expires.

The limit is throughput. One node does about 80,000 of these checks a second. At 1M requests a second that is about 16 primaries, each with a replica. Redis Cluster hashes the key, and `{userId}` keeps one user's keys on one shard so the script stays atomic. One abusive client is one hot key: after a deny, the gateway blocks that client in memory for about a second and stops calling Redis. At very high scale the gateway takes a batch of about 50 tokens and spends them locally, which cuts Redis calls by about 10 to 50 times. The limit is then slightly approximate.
