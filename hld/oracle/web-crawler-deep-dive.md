# Web crawler

A bounded crawl of 10 billion pages in about 5 days. Priority and politeness are separate. The fetcher holds no state.

## Scale

| | |
|--|--|
| Sustained fetch | 10B ÷ 432,000 s ≈ 23K pages/s. Provision about 30K/s |
| Raw HTML | about 300 KB × 10B = 3 PB, about 1 PB gzipped |
| URL metadata | about 1 KB × 10B = 10 TB |
| Bloom filter | 10 bits per URL, about 1% false positives, 12.5 GB, sharded |
| Frontier | about 100 bytes × 10B pending ≈ 1 TB, distributed |
| Fetchers | about 500–1,000 connections per node, so about 40–60 nodes |

At 1 request a second per host, 30K pages/s needs at least 30K hosts in flight. A web-scale seed set has millions of hosts, so that is feasible. A small seed set is bounded by politeness, not by bandwidth.

DNS at 30K uncached lookups a second would overwhelm a resolver. A local cache, then Redis, then the resolver, with the real TTL, is about a 99% hit rate, so about 300 lookups a second. A dead domain is cached too.

```mermaid
flowchart TB
  S[Seed URLs] -->|1| FQ[Front queues]
  FQ -->|2 have we fetched this URL| BL[Bloom filter]
  BL -->|3 new URL| BQ[Back queue of that host]
  ROB[robots cache] -->|4 delay and disallow| BQ
  BQ -->|5 host is due| ORCH[Orchestrator]
  ORCH -->|6 lease| FET[Fetcher]
  FET -->|7 host to IP| DNS[DNS cache]
  FET -->|8 GET| H[Host]
  FET -->|9 page bytes| HASH[Content hash]
  HASH -->|10 new HTML| S3[(Object storage)]
  HASH -->|11 row| KV[(URL store)]
  HASH -->|12 new links| FQ
```

A URL the Bloom filter has already seen stops at step 3. A page whose content hash is already stored stops at step 9: it is not written again, and its links are not followed.

**Bloom filter**

The Bloom filter is the URL check. Before a URL enters that host's back queue, you ask "have we already fetched this exact address?" A yes stops it, so the home page linked from every article is downloaded once. It stores no page, only a yes or no for the URL.

**Content hash**

The content hash is the page check, after the download. MD5 turns the bytes into a short fingerprint. The same page always produces the same fingerprint, so a copy hosted at a second URL is dropped and its links are not followed. SimHash is the same idea for a page that is almost the same, not byte for byte.

**Robots cache**

The robots cache is one saved copy of that host's `robots.txt`. The file lists forbidden paths and how long to wait between requests. The back queue uses the wait. A forbidden path never gets a queue. You save it so a thousand URLs on one host do not download that file a thousand times.

**DNS cache**

The DNS cache turns `example.com` into an IP address and remembers it. The fetcher looks in its own memory, then in the shared cache, and asks the real resolver only when both miss. The download needs the IP, not the name.

## HLD

There is no gateway. A seed list enters the frontier workers. The workers are stateless. The queues, the Bloom bits, Redis, the URL rows, and the HTML are the stored parts.

```mermaid
flowchart TB
  SEED[Seed list] -->|1 URLs| FW[Frontier workers]
  FW -->|2 by priority| FQ[(Front queues)]
  FQ -->|3 next URL| BW[Bloom workers]
  BF[(Sharded Bloom)] -->|4 already fetched?| BW
  BW -->|5 unseen URL| BQ[(Back queue per host)]
  ROB[(Redis robots)] -->|6 delay and disallow| BQ
  BQ -->|7 host is due| ORCH[Orchestrator]
  DB[(URL store)] -->|8 lease row| ORCH
  ORCH -->|9 IN_FLIGHT| FET[Fetcher workers]
  DNS[(Redis DNS)] -->|10 host to IP| FET
  FET -->|11 GET| HOST[Host]
  FET -->|12 page bytes| DW[Dedup workers]
  DW -->|13 MD5 and SimHash| DB
  DW -->|14 new HTML| S3[(Object storage)]
  DW -->|15 new links| FQ
  DB -->|16 expired lease| REAP[Reaper]
  REAP -->|17 back on that host's queue| BQ
```

The Bloom filter is stored, sharded, and rebuilt from the URL store. A worker restart does not empty it. A yes at step 4 stops the URL, so it never reaches a back queue. Robots and DNS are Redis keys. The URL row is the lease. The reaper, not the fetcher, returns an expired `IN_FLIGHT` URL to that host's back queue.

## Frontier

Front queues are priority. A high-value host, or a page that changed, is crawled first.

Back queues are politeness. Every URL for a host sits in exactly one back queue. Each queue keeps the hosts' next-allowed time in a min-heap. A fetcher pulls only a queue whose head host is due. One fetch is in flight per host.

The frontier is sharded by hash of the host, so one host never sits on two shards.

## Fetch

DNS is three levels: the node's own cache, Redis, then the resolver. Robots is one cached document per domain. A 404 on robots means allow. A 5xx or a failed fetch means disallow. Crawl-delay is honored.

On 429, 403, or a timeout, that host waits with exponential backoff and jitter, and honors Retry-After. Repeated blocks quarantine the host. The crawler names itself.

## Process

Three checks, in order:

1. MD5 of the body. An exact copy is not stored again.
2. A 64-bit SimHash. Hamming distance 3 or less is a near-duplicate, so a mirror is dropped.
3. The URL is normalized: lowercase host, no fragment, no session or tracking params, query params sorted. The Bloom filter is 10 bits per URL. A false positive skips one page, which is acceptable. A Bloom filter cannot delete, so it is rebuilt from the URL store.

Redirects follow at most 10 hops. A repeated URL in the chain aborts. The stored URL is the final one.

A trap is capped: URLs per host, depth, URL length, and number of params. A host whose SimHash duplicate rate spikes is quarantined.

## State

`url_hash → status, http_code, last_fetched, next_fetch, simhash, object_key, depth, retry_count, parent, image_urls`

Status moves `NEW → QUEUED → IN_FLIGHT → FETCHED`, or `DUP`, `BLOCKED`, or `ERROR`.

Object storage holds gzipped HTML, spread by crawl batch and hash of the URL. The seen set is the sharded Bloom filter. Fetchers are stateless. The frontier and this row are the state.

A fetcher gets a lease. Missed heartbeats expire it, and the URL is queued again. The GET and the content-hash write can run twice safely.

The crawl is finished when every shard reports an empty queue, nothing in flight, and no retry left, for several quiet checks in a row. A continuous crawler does not finish. It re-crawls.
