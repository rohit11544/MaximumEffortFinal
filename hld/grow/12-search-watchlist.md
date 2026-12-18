# 12 — Instrument search and watchlist

The search box and the list of symbols the user pinned. Search answers "RELI" and "RIL." The watchlist answers "these 50 symbols, with prices." Those prices are the feed from question 1. Search does not run on a tick.

The instrument master is small. Tens of thousands of stocks and schemes, not 10M documents. The load is **queries**, and the freshness of a new listing.

**60-min board:** requirements → numbers → index versus Postgres → watchlist subscribe → new listing and rename.

---

## Functional

- Typeahead on symbol and name, for equities and mutual funds.
- Best hits first: exact symbol, then prefix, then a known alias. Volume breaks ties.
- A new listing is searchable without a nightly rebuild.
- A rename does not leave the old document as a second stock, and it does not drop the user's watchlist row.
- Watchlist: add, remove, list. A cap (example **50**). Live prices on that screen.
- Paste of a full symbol still resolves if the index is a few seconds behind.

Out of scope: the order ticket, the portfolio multiply, news search, people search. Ranking is not a recommendation engine.

## Non-functional

| | Choice |
|--|--|
| Search path | **Elasticsearch.** Inverted index over symbol, name, and aliases. Not `LIKE '%RELI%'` on Postgres under the keystrokes. |
| Freshness | A new or renamed instrument is searchable within a few seconds of the master commit. |
| Watchlist durability | Postgres, shard by user. The list is ids, not prices. |
| Prices | Question 1. Stale price with a timestamp is that system's rule. Search returns no LTP on the hot path. |
| Availability | If Elasticsearch is down, exact-symbol lookup still hits Postgres by primary key. Typeahead degrades. The watchlist does not. |

CAP: the **master row is CP**. The index is a replica and can lag by seconds. A watchlist id that does not yet match a renamed symbol must not happen, because the id never was the symbol string.

---

## Back-of-envelope

| Input | Number | Why |
|--|--|--|
| Instruments | **~20k** | Listed stocks plus MF schemes. The index fits in RAM on a small cluster |
| Document size | ~1 KB with aliases | **~20 MB** of source text. Trivial |
| Search at the open | **~20k queries/s** peak | A fraction of the 1M sockets are typing. Each query is a prefix lookup |
| Popular prefixes | `REL`, `TAT`, `HDF` | The same query from thousands of phones. Cache the response for a few hundred ms |
| Watchlist reads | **~10k/s** at 9:15 | Same shape as the portfolio open. One user's rows |
| Adds | A few hundred/s | Not the spike |

20k prefix queries/s against a 20 MB index is a caching and replica problem, not a storage problem. Do not size Elasticsearch as if it held a document per user. It holds one document per instrument.

**Why Elasticsearch**

Postgres keeps the master row. Elasticsearch holds the search document: symbol, name, and aliases as tokens, plus yesterday's volume for the tie-break. Its inverted index maps a prefix like `reli` to that instrument id. The search API hydrates the id from Redis, then from the master, for the symbol and name it actually returns. About 20,000 documents fit in RAM on the data nodes. We upsert by `instrument_id`, so a rename replaces the document instead of adding a second stock. The cluster is there for query replicas and for the inverted index, not because the data is large.

10× users multiplies **queries**, not documents. More search replicas. The same 20k instruments. 10× listings in a decade is still a small index.

---

## APIs

**`GET /v1/instruments/search?q=REL`**

```text
[{ instrumentId, exchange, symbol, name, kind: EQ|MF }]
```

The index returns ranked ids. Symbol and name are filled by hydrate, from the instrument cache, then the master. No LTP in this payload. Ten hits is enough. The client asks question 1 for a price if the row is on screen.

**`GET /v1/instruments/{id}`**

The master row. This is the exact lookup that still works when the index is behind.

**`POST /v1/watchlist`** `{ instrumentId }` and **`DELETE`**

Reject at 50. Idempotent add: the same id twice is one row.

**`GET /v1/watchlist`**

The user's ids from Postgres, then the same hydrate for symbol and name. The client subscribes those ids on `wss://feed/v1/stream`. The next ticks update the prices. This GET is not called again on each tick.

---

## Architecture

Three paths. A tick is on none of them.

**Update — a listing, a rename, an alias**

```text
Admin / listing feed
  Postgres instruments + aliases, one transaction
  outbox row in that same commit
  200 to the writer. Search is not called here

Outbox → Kafka instrument.updated     key = instrument_id
  one instrument stays ordered

Indexer
  upsert Elasticsearch by instrument_id
    tokens: symbol, name, aliases
    tie-break: yesterday's volume
    the doc does not carry LTP
  SET Redis instrument:{id} → symbol, name, exchange, kind
  drop query-cache keys only if you must. A few hundred ms of a stale id list is acceptable
```

**Fetch — typeahead**

```text
GET /instruments/search?q=REL
  normalise the prefix
  Redis query cache: that prefix → up to 10 instrument ids
    hit → skip Elasticsearch
    miss → Elasticsearch prefix query
           rank: exact symbol, prefix, alias, then yesterday's volume
           store the id list for a few hundred ms
  hydrate those ids
    Redis MGET instrument:{id}
    any miss → Postgres master by primary key, then fill Redis
  a full exact symbol that the index does not have
    Postgres by (exchange, symbol), including aliases
    this is how a brand-new listing is openable before the indexer runs
  return id, symbol, name, kind
  no price
```

**Fetch — watchlist, then the price**

```text
GET /watchlist
  Postgres watchlist for this user → instrument ids, in order
  same hydrate as search: Redis instrument:{id}, then the master
  return id, symbol, name

Phone
  one subscribe of those symbols on the question 1 socket
  snapshot, then ticks
  the next price does not call search, does not hydrate again, and does not read the watchlist
```

```mermaid
flowchart TB
  subgraph update [Update]
    ADM[Listing or rename] --> MA[(Postgres master)]
    MA --> OB[Outbox]
    OB --> K[[instrument.updated]]
    K --> IDX[Indexer]
    IDX --> ES[(Elasticsearch)]
    IDX --> IC[(Redis instrument cache)]
  end
  subgraph search [Search fetch]
    APP[App] --> SE[Search API]
    SE --> QC[(Redis query cache)]
    QC -->|miss| ES
    SE --> IC
    IC -->|miss| MA
  end
  subgraph watch [Watchlist fetch]
    APP --> WL[Watchlist API]
    WL --> WPG[(Postgres watchlist ids)]
    WL --> IC
    APP --> FEED[Question 1 socket]
  end
```

Elasticsearch answers "which ids match REL." Hydrate answers "what is id 1001 called right now." The watchlist does not ask Elasticsearch. It already has the ids. The socket answers the price, and only after hydrate has returned the symbols.

**What is not on the tick path**

A tick updates the quote cache and the sockets. It does not upsert Elasticsearch, it does not refresh `instrument:{id}`, and it does not rewrite watchlist rows. Volume used for ranking is yesterday's volume, written by the same indexer on a schedule. Otherwise every tick is an index write.

---

## Data

| Store | What | Key |
|--|--|--|
| Postgres `instruments` | id, exchange, symbol, name, kind, status | Source of truth. Symbol unique per exchange |
| Postgres `instrument_aliases` | `RIL` → that id, old symbol after a rename | Unique alias per exchange |
| Elasticsearch | tokens for symbol, name, aliases, plus yesterday's volume | Doc id = `instrument_id`, so a rename overwrites. Returns ids. Not the source of truth |
| Redis `instrument:{id}` | symbol, name, exchange, kind | The hydrate cache. Filled from the master by the indexer, and on a miss |
| Redis query cache | normalised prefix → instrument ids | A few hundred ms. Ids only. Hydrate still runs |
| Postgres `watchlist` | user, instrument id, position | Shard **`user_id`**. Unique `(user_id, instrument_id)` |
| Quote cache | question 1 | Not owned here. Not a hydrate field |

Watchlist stores **`instrument_id`**. The symbol is read from the master when rendering. A rename changes one master row and one search doc. Every watchlist that pinned that id still points at the company.

---

## Consistency

- **Index lags the master.** A listing committed in Postgres is searchable after the indexer runs. Until then, `GET /instruments/{id}` and an exact symbol lookup on Postgres succeed. Typeahead may miss it for those seconds. Hydrate of an id the client already has still reads the master, so a watchlist row shows the new symbol before typeahead does.
- **Upsert by id.** The indexer writes the whole doc. It does not create a second doc for the new symbol and leave the old one. Alias `RIL` is a field on the same doc.
- **Rename.** One transaction: update symbol, insert the old symbol as an alias, outbox. Search then has one doc. Queries for the old ticker still hit, and the result shows the new symbol.
- **Watchlist add twice.** Unique pair. Second insert is a no-op.
- **Cap.** The count check and the insert lock the user's watchlist rows, or a counter on the user, in one transaction. Two parallel adds cannot both become item 51.
- **Prices.** The search response is not a quote. The watchlist GET is not a quote. The socket is. Mixing them means a tick storm turns into a search storm.

---

## Bottlenecks

| # | Where it breaks | What you do |
|--|--|--|
| 1 | Keystroke QPS | Cache popular prefixes. Replicas of the index. The data set is small, so replicas are cheap |
| 2 | `LIKE` on Postgres | That scan is the rejected design. Postgres is the exact lookup and the master |
| 3 | Ranking by live volume | Do not write the index on each tick. Use the last session's volume |
| 4 | Watchlist of 50 at 9:15 | One read of 50 ids. Then 50 subscriptions on the existing feed. Not 50 searches, and not a search per tick |
| 5 | Indexer falling behind on a batch of listings | Lag on the outbox. Exact lookup still works. Alert. Do not block the master commit on the index |

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **New listing** | Exact page works immediately. Typeahead within a few seconds | Outbox upsert. SLO on indexer lag |
| **Rename** | Watchlist still shows the company, under the new symbol | Id on the watchlist. One doc in the index. Old ticker is an alias |
| **Stale index after rename** | A search might briefly show the old symbol **and** the new one if you inserted instead of upserting | Doc id is the instrument id, so the write replaces. A second doc is a bug, not an eventual state you accept |
| **Typo / alias** | `RIL` returns Reliance | Alias field. Fuzzy match only after a few characters, and it ranks **below** exact and prefix. One-character fuzzy matches the whole market |
| **Index down** | Typeahead fails | Exact symbol still reads Postgres. Watchlist unaffected |
| **Feed down, search up** | Names load, prices delayed | Question 1's stale-price behaviour. Do not hide the watchlist |
| **Add the 51st** | Rejected | Cap inside the insert transaction |
| **Subscribe 50 including a halted symbol** | The row stays. The price is the last quote or empty with a status | Search is not asked. The feed sends a snapshot or nothing new |

**Single points of failure**

- The instrument master primary. A listing that did not commit does not get indexed.
- The Elasticsearch cluster. Typeahead dies. Exact get and watchlist do not. Run more than one replica. The index is tiny.

---

## Spike and scale

The open is **search QPS** plus **watchlist GET** plus **subscriptions**.

- Cache `REL`, `TCS`, and the other head prefixes at the search API for a few hundred ms. Invalidation is lazy: a few hundred ms of a stale top-10 after a listing is acceptable. The exact-get path is not cached for long.
- Watchlist GET scales like question 2's position read: user shard, small rows. Prices are already in gateway memory from the feed.
- Do not fan a tick out through search. The phone already has the 50 ids and the socket.

**10× users:** more search replicas and more watchlist shards. Still ~20k documents. **10× instruments** is still a small index. The design breaks only if someone starts putting a document per user into the same index.

---

## Drill-downs

**New listing, how fast is it searchable?** Seconds, not the nightly batch. Master commit writes an outbox row. The indexer upserts by `instrument_id`. Lag is the metric. Until it catches up, exact symbol lookup uses Postgres.

**`RELIANCE` versus `RIL`.** Alias on the same document. Rank: exact symbol, prefix of symbol, prefix of name, alias, then a tight fuzzy. Volume only breaks ties inside a tier. Fuzzy does not outrank an exact prefix.

**Watchlist of 50 with live prices.** `GET` returns 50 ids. The client sends one `subscribe` with those 50 on the question 1 socket. A tick updates the quote. Nobody calls search.

**Stale index after a rename.** Replace the doc. Do not insert a new one. The watchlist holds `instrument_id`, so the pinned row survives. The old symbol remains an alias so muscle memory still finds it.

**Why not Postgres `LIKE`?** At 20k queries/s a leading-wildcard scan is the outage. A prefix index in Postgres can serve a demo. The interview answer is Elasticsearch: an inverted index, explicit rank, aliases, Postgres kept as the master.

**Monitoring**

- Indexer lag: master `updated_at` versus doc `updated_at`.
- Search p99 and error rate.
- Cache hit rate on the head prefixes.
- Exact-lookup fallback rate. A spike means the index is missing symbols people can already type in full.
- Watchlist size distribution. Someone at the cap on every add is a client bug or a missing delete.

---

## One-pass script

1. About 20k instruments. The index is small. The open is tens of thousands of prefix queries a second.
2. Postgres is the master. Elasticsearch is the inverted index, one document per instrument, upserted by instrument id. Aliases and a rename live on that one document.
3. Rank exact, then prefix, then alias. Volume is a tie-break from the last session, not from the live tick.
4. Search fetches ids, then hydrates symbol and name from the instrument cache. A watchlist already has the ids, hydrates the same way, and takes prices from a subscribe on the question 1 feed. Search is not in that loop.
5. If Elasticsearch is down, exact symbol lookup still hits Postgres. The watchlist still loads.
6. Alert on indexer lag and on exact-lookup fallback, not on tick rate.
