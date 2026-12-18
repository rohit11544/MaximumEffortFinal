# Search and typeahead

Postgres holds the person. Elasticsearch answers which ids match the letters. Hydrate answers what that id is called right now. The same path is a username on a feed or a symbol on a watchlist. One document per person, upserted by that person's id.

```mermaid
flowchart LR
  C[Client] -->|1 change the username| API[Profile API]
  API -->|2 user row and outbox| PG[(Postgres)]
  API -->|3 overwrite user:id| R[(Redis user)]
  PG -->|4 user.updated, key = user id| K[[Kafka]]
  K --> IX[Indexer]
  IX -->|5 upsert by user id| ES[(Elasticsearch)]
  C -->|6 typeahead prefix| S[Search API]
  S -->|7 prefix to ids| QC[(Redis query cache)]
  S -->|8 miss| ES
  S -->|9 hydrate those ids| R
  R -->|10 miss| PG
  S -->|11 the people| C
```

## The four stores

Postgres `users`. One row per person. `GET /v1/users/{id}` and hydrate both read Redis `user:{id}` first. A miss reads this row and fills Redis.

| id | username | display_name | followers |
|---|---|---|---|
| 8 | roh | Roh Captain | 50 |
| 42 | rohit | Rohit Borra | 1200 |
| 77 | rohini | Rohini Shah | 300 |
| 15 | amit | Amit Rohan | 9000 |

`id` is the primary key. `username` is unique. A profile read is one point lookup. An exact username is one unique lookup.

Elasticsearch stores one document for that same id. The document id is the user id, so a second write replaces the document.

```text
{ "id": 42, "username": "rohit", "display_name": "Rohit Borra", "followers": 1200 }
```

Redis has two different keys.

| Key | Value | How long | Who writes it |
|---|---|---|---|
| `user:{id}` | username and display name | a few minutes, refreshed by the profile API | profile API, after the commit |
| `q:{prefix}` | at most 10 user ids | a few hundred ms, then it expires | search API, after an Elasticsearch miss |

The query cache stores ids. It does not store the name that was true at the time of the search.

## A username change

User 42 changes `rohit` to `neo`. One Postgres transaction updates the user row and inserts the outbox row. After that commit the API overwrites Redis `user:42` with `neo` and `Rohit Borra`, then returns. `GET /v1/users/42` reads that key, so the profile already says `neo`. A miss reads Postgres and fills the key. The old username is no longer on the row.

The outbox relay publishes `user.updated` with key = user id. If that process dies before the publish, the outbox row is still there. The next relay publishes it. Elasticsearch does not read the user table itself.

The indexer consumes `user.updated` and upserts document 42:

```text
{ "id": 42, "username": "neo", "display_name": "Rohit Borra", "followers": 1200 }
```

The same user id replaces the old document. There is still one document. The indexer stops there. It does not write `user:42`, and it does not write `q:roh`.

Until that upsert lands, the index still has the old letters. The name cache does not:

| Store | username it has |
|---|---|
| Postgres | neo |
| Redis `user:42` | neo |
| Elasticsearch | rohit |
| Redis `q:roh`, if someone searched in the last few hundred ms | the id 42, among others |

A full username `neo` that the index does not have yet is looked up in Postgres by the unique username. That opens the profile in the few seconds before the indexer finishes. A prefix follows the index, so `neo` as a prefix is empty until the upsert, and `roh` still finds 42 because the document still says `rohit`.

If the API dies after the commit and before the Redis write, `user:42` still says `rohit`. The profile and the dropdown name both show `rohit`. The key expires after a few minutes. The next read misses, loads `neo` from Postgres, and fills Redis. The indexer has already moved the prefixes in Elasticsearch by then. It never repairs this key.

## What each question returns

**Profile, before the indexer.** `GET /v1/users/42` reads Redis `user:42` and shows `neo`.

**Prefix `roh`, before the indexer.** Elasticsearch still has `rohit`, and `roh` is a prefix of it, so the id 42 comes back. Hydrate reads the same `user:42` key and shows `neo`. The query cache can still be holding that id from a few hundred milliseconds ago. What lags is which prefix finds 42, not the name drawn next to it.

**Prefix `neo`, before the indexer.** The prefix follows the index. The document does not contain `neo` yet, so 42 is absent. The exact string `neo` is the Postgres lookup above, and that one finds 42.

**After the upsert.** Document 42 says `neo`. The term `rohit` no longer points at 42. Redis `user:42` says `neo`. A prefix search for `roh` no longer gets 42 from Elasticsearch.

**The same event delivered twice.** The second upsert writes document 42 again. The count of documents for that id stays one. The old username matches only until the first upsert. It does not match again because a second copy was created.

**Display name changes, and the prefix hits a 200 ms-old query cache.** The cache returns the ids and nothing else. Hydrate still runs. `MGET user:{id}` returns the name the profile API wrote. A miss reads Postgres by primary key and fills Redis. The dropdown shows that name. The cached id list does not freeze the display name.

**Elasticsearch is down.** The exact username is the Postgres unique lookup, so that person still opens. A prefix that is already in `q:{prefix}` still returns those ids, then hydrate reads Redis and Postgres. A prefix that misses the query cache has no index to ask, so it returns no people. Nobody scans the user table for a prefix.

**Cached prefix after the rename.** Nothing deletes `q:roh`. It expires on its own after a few hundred ms. While it is alive it can still contain 42. Hydrate shows the current name for 42. When the key expires, the next search asks Elasticsearch, which no longer has 42 under `roh`.

## Rank

Search `roh`. Elasticsearch applies this order and cuts the list at 10.

1. Exact username.
2. Username that starts with the typed text.
3. Display name.
4. Inside one of those levels, more followers first.

| Order | Why | id | What matched | followers |
|---|---|---|---|---|
| 1 | exact username | 8 | username `roh` | 50 |
| 2 | username prefix | 42 | username `rohit` | 1200 |
| 3 | username prefix | 77 | username `rohini` | 300 |
| 4 | display name | 15 | display name `Amit Rohan` | 9000 |

42 ranks above 77 because both are username prefixes and 1200 > 300. 15 has the most followers and still comes last, because a display-name match is a lower level than a username prefix.

## Two keystrokes

`RO` is one query. `ROH` is the next query. The prefix is normalised to `ro`, then `roh`. A cache hit on `q:roh` returns at most 10 ids. The names are loaded after that, by hydrate.

## How the index avoids a full scan

A scan would open every user row and test the username. The index is built once, when the document is written, and the search reads a dictionary.

The mapping is the instruction for that build. Username and display name are split into the beginnings of each word. Followers stays a number so the tie-break can sort without reading Postgres. The document id is the user id.

`rohit` becomes the beginnings `r`, `ro`, `roh`, `rohi`, `rohit`.

`Rohit Borra` is two words. Each word grows the same way: `r` … `rohit`, and `b` … `borra`.

`Amit Rohan` contributes `amit` and `roh` from the second word.

The dictionary after those four documents, showing only the term `roh`:

| Term | Document ids |
|---|---|
| roh | 8, 42, 77, 15 |

8, 42, and 77 are there because the username starts with `roh`. 15 is there because the display-name word `Rohan` starts with `roh`. A search for `roh` reads this one row of the dictionary and gets four ids. It then sorts those four with the rank above and returns them. A million other users whose names do not start with `roh` are not opened.

The indexer does that rebuild for one document. On `user.updated` for 42 it loads the new username, display name, and follower count, and upserts document 42. Elasticsearch drops 42 from the terms of `rohit` and adds 42 to the terms of `neo`. The other documents stay where they are. A replay of the same message upserts 42 again and the dictionary still has one entry for that id.
