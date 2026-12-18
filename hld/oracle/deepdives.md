# HLD patterns

The prepared notes are 24. An Amazon question is the same family with a different noun. Postgres is the commit. Redis is the hot read. Kafka comes after that commit. Object storage holds the bytes. The CDN is the read path for those bytes.

| Pattern | Questions | Take care of |
|---|---|---|
| One money commit | Orders, payments, flights, SIP, IPO, funds, the ledger, reconciliation. GTT and square-off sit on the order rows. Amazon: last inventory unit, FastTag, locker | One transaction and an idempotency key. A conditional update so two callers cannot both win the row. Outbox, then Kafka. Shard by user when the heavy commits are a few thousand a second |
| A latest value, many readers | Price feed, portfolio, charts. Amazon: smart meter, temperature heatmap, metrics | The writer commits the latest. Readers use a replica or Redis. A unique key is the device and the time. A missed write still shows the last row. A metric is rolled up in a time window |
| Fan-out after the commit | Notifications, news feed, chat, Google Docs. Amazon: Twitter, the celebrity feed, the chat follow-up | The row is saved first. A small follower list is pushed. A celebrity is pulled when the reader opens the app. Chat and docs keep gateway ids in Redis and publish after the commit |
| Who is near, and a status row | Ride hailing, food delivery. Amazon: Uber, food delivery, the shuttle | Redis GEO for the live points. A phone ping overwrites the same member. Postgres holds requested, accepted, and completed. The driver app calls each transition |
| File beside the row | YouTube, Amazon Prime, Netflix, music, live streaming, Drive, the artifact repository, image distribution | Presigned PUT to object storage. The CDN URL is returned only when the row is `READY`. Metadata, checksum, and status stay in Postgres |
| A key that resolves to a record | Search, URL shortener. Amazon: URL shortener, autosuggest, Truecaller | Redis holds the hot key. The database or a search index is behind it. A missing cache key reads the source and fills Redis |
| One counter in front of the work | Rate limiter. Atlassian, Feb 2025: at most X requests in Y seconds, and unused requests become credit. Flipkart, Jun 2025: the same limiter, with Redis and without it | Redis holds the counter. Every server checks the same key. Over the limit, the request is rejected before the work is queued |
| A case moving through states | KYC. Amazon: save as draft, and a job scheduler. Rubrik, May 2025: a job runs only after its parent jobs have finished | The status moves only by a legal transition. A worker claims a due row with a conditional update. A dependency waits until the earlier row is done |
| A frontier of pages | Amazon: web crawler. Atlassian, Feb 2025: start from seed URLs, follow the nested URLs, and return the images grouped by the parent URL. 3 Nov 2025, company not named: scroll a list of sites and store the raw pages | A queue of URLs not yet fetched. A URL already seen is skipped. One host is fetched slowly. The page is stored, and its links join the queue |

# File beside the row

For any of these, follow this same design. YouTube, Amazon Prime, Netflix, music streaming, and live streaming. Drive. The artifact repository, where the worker is a scanner and a bad file becomes `QUARANTINE`. Image distribution, where the file is an OS or software image, the row holds the version and the checksum, and the devices download it from the CDN.

The client writes the file to object storage. The CDN URL is returned only after the row is `READY`.

```mermaid
flowchart LR
  C[Client] -->|1 ask to upload| API[Video API]
  API -->|2 row UPLOADING| PG[(Postgres)]
  API -->|3 object storage part URLs| C
  C -->|4 PUT the parts| S3[(Object storage)]
  C -->|5 resume| API
  API -->|6 which parts are already stored| S3
  API -->|7 URLs for the missing parts| C
  C -->|8 PUT those parts| S3
  C -->|9 complete| API
  API -->|10 checksum, PROCESSING plus outbox| PG
  PG -->|11 video.uploaded| K[[Kafka]]
  K --> W[Transcoder]
  W -->|12 read the original| S3
  W -->|13 write qualities and chunks| S3
  W -->|14 available| API
  API -->|15 READY| PG
  C -->|16 play| API
  API -->|17 CDN URL only if READY| CDN[CDN]
  CDN -->|18 miss| S3
```

If the client never pauses, step 4 is followed by step 9.

Pause happens in the middle of step 4. The client stops. Each part is about 16 MB and has its own URL. A part that already returned success stays in object storage, with its part number. The part that was in flight has no success, so it is sent again. The row stays `UPLOADING`, and it keeps the multipart upload id.

Step 5 is the later resume call. Step 6 asks object storage which part numbers are already in. Step 7 returns new object storage URLs for the missing numbers only. Old URLs are not reused. Step 8 writes those parts. Step 9 is the complete call. The API checks that the object is present and the checksum matches, then step 10 sets `PROCESSING` and writes the outbox in one transaction.

The transcoder reads the original from object storage, writes the qualities and the chunks back there, and step 14 tells the API the video is available. Step 17 is the first time a CDN URL is returned.

## Upload parts

1. The app reads the file size on the device and sends it on the first call. The API divides that size by the part size. 16 MB is the design choice, so a 100 GB file is 6,400 parts. The response is one object-storage URL per part, and the app PUTs each part to its own URL.
2. Pause leaves the successful parts stored. Resume returns URLs only for the remaining part numbers, and the app continues from there.
3. A part may be from 5 MB to 5 GB. A larger part means fewer URLs, and a failed part is sent again in full, so a 5 GB part costs another 5 GB. A smaller part means many URLs. 16 MB sits between those.

## Playback

1. The transcoder writes 1080, 720, and 480, each cut into segments of about 4 seconds. One manifest lists them. The API returns one CDN hostname for that manifest, and DNS sends the player to the nearest edge that shares the hostname. A 10 second segment means fewer requests, and a failed segment is fetched again in full. A 2 second segment starts sooner and switches quality sooner, and a long video becomes many requests. 4 seconds sits between those.
2. One request fetches one segment, with one or two in flight. Playback starts when the first segment arrives. The player then keeps about 20–30 seconds ahead, about 6–8 segments. After that, the next request goes out about every 4 seconds. A buffer of 10–15 segments, about 40–60 seconds, rides out a short dip, and a seek or a quit drops the extra download. A buffer of 1–2 segments seeks cheaply and stalls when the network dips.
3. Pause stops the requests. The position stays on the device, and the segments already in memory stay there. A short resume plays that memory. A long pause, past the segment URL signature, calls the video service again, gets a fresh manifest URL, and requests the segment at the saved position.
4. The player changes the quality. It watches the bandwidth and how full the buffer is, and takes the next segment from the rendition that fits. A slow network takes 480. When the buffer fills again, the following segment can come from 720 or 1080. The switch happens at a segment boundary, where each segment starts with a keyframe. The video service returns the manifest. The player makes the choice.

## Kafka and SQS

Arrow 11 is Kafka only. SQS can sit in that same place when the transcoder is the only reader.

1. A worker receives an SQS message and SQS hides it for a visibility timeout. The worker deletes it after success. A crash before that delete makes the message visible again. Retention is 1 minute to 14 days, and it applies only while the message has not been deleted. After the delete, it is gone.
2. Kafka appends the fact to a log. Reading it does not delete it. Each reader keeps its own offset. The log stays for the retention, often 7 days or a size limit. A reader can reset its offset and read the fact again until that retention ends.
3. `video.uploaded` stays on Kafka so the transcoder reads it now and a scanner added later still sees video 42. SQS would have deleted video 42 when the transcoder finished. Two SQS queues get a copy only if both exist when the fact is sent.
4. SQS is the queue for one job that should disappear when done, such as one receipt email. Kafka is the log when several readers need the same fact, or a reader must replay it. Kafka is not chosen only because SQS deletes messages. It is chosen to replay past events, to let independent consumers read the same fact, to take a high rate of events, to keep them for a long retention, and to keep order inside a partition.

## Live streaming

Music uses the finished-file path above, with an audio file in place of the video. A live broadcast is this flow. One broadcaster pushes the feed. The viewers read it from the CDN.

```mermaid
flowchart LR
  B[Broadcaster] -->|1 go live| API[Video API]
  API -->|2 row LIVE| PG[(Postgres)]
  B -->|3 push the feed| IN[Ingest]
  IN -->|4 transcode as each segment closes| S3[(Object storage)]
  V[Viewer] -->|5 play| API
  API -->|6 one CDN hostname while LIVE| V
  V -->|7 newest segments| CDN[CDN]
  CDN -->|8 miss, once per edge| S3
  PG -->|9 outbox after the bytes are stored| K[[Kafka]]
  K --> EV[Chat, counts, end]
```

The broadcaster calls go-live, and the row is `LIVE`. The feed is one connection to an ingest server. That server cuts segments of about 2 seconds and transcodes 1080, 720, and 480 as each segment closes, for that same stream. The segments and the live manifest are written to object storage. The manifest gains a segment each time one closes, and the player re-reads it every few seconds. Encoding waits for the segment to close. A queue in front of that encode would add its wait to every viewer.

Kafka starts after those bytes are stored. It carries the stream events: chat, the viewer count, and the end of the broadcast. The frames stay on the ingest connection. Viewers read the CDN.

A crore of viewers each receive the same CDN hostname. DNS sends each player to a nearby edge. That edge fetches a new segment from object storage once, then serves the viewers on that edge from its cache. The video API returns the hostname. The origin sees one fetch per edge.

The live window is the last few minutes of segments. The CDN holds a segment for a short time, because the next segment is new. Kafka keeps the events for its usual retention, often about 7 days, and that log is the events. When the broadcast ends, the row becomes `ENDED`. The segments already in object storage become the replay, and playback continues on the finished-file path.

# A latest value, many readers

For any of these, follow this same design. The price feed, the portfolio, and charts. A smart meter, a temperature heatmap, and metrics.

A dashboard question uses arrows 7 to 9. The API reads the replica and the frontend draws the graph. A live question uses arrows 2 to 6. The client gets a push when the value changes.

```mermaid
flowchart LR
  W[Writer] -->|1 value and timestamp| IN[Ingest]
  IN -->|2 one publish, key = id| K[[Kafka]]
  K -->|3 consumer group quotes| R[(Redis latest)]
  K -->|4 consumer group dispatch| GW[WebSocket gateways]
  R -->|5 snapshot and gateway ids| GW
  GW -->|6 push the change| C[Subscribed clients]
  K -->|7 consumer group candles| PG[(Postgres)]
  PG -->|8 replica| API[Dashboard API]
  API -->|9 graph| D[Dashboard]
```

Ingest is the producer. It publishes each value once, to Kafka, with the key set to the id. Kafka holds that log. The consumers are the groups.

The consumer group `quotes` updates the Redis snapshot when the timestamp is newer. The consumer group `dispatch` pushes the changed value to the gateways that have a subscriber for that id. Both read the same topic, and each keeps its own offset. On connect, the gateway reads the snapshot from Redis, then the pushes follow. The gateway keeps the newest value for about 500 ms and sends that one.

The consumer group `candles` is arrow 7. It reads the same log. It folds every value in a minute into one row: open, high, low, close, volume. When that minute closes, it writes the row to Postgres. The minute still open sits in Redis. A slow reading is already one row per timestamp. The dashboard reads these rows from the replica. The live screen reads Redis.

## Deep dive

A JSON list of points in one cell rewrites the whole cell on every new timestamp, and a graph cannot start a range at one time inside it. The efficient store is a narrow key.

**Meter, temperature sensor, electrical meter.** One reading is about 20 bytes. Every 5 minutes is about 288 rows a day. Ten thousand meters is a few hundred megabytes a day.

| Table | Columns | Key |
|---|---|---|
| `devices` | house id, kind, `last_value`, `last_ts` | `device_id` |
| `readings` | value | `(device_id, ts)` |

The graph is `WHERE device_id = ? AND ts BETWEEN ? AND ?`. The latest point on the page is `last_value` and `last_ts`. An older reading is still inserted when that timestamp is new. It does not move `last_ts`.

**Exchange.** The consumer group `candles` stores the history. A tick stays in Kafka for about 6 hours. Postgres gets one candle per minute: open, high, low, close, volume. Sixty rows an hour. The session is 6 hours 15 minutes, so about 375 rows per symbol per day. About 2,500 symbols is about a million rows a day. A year of one-minute bars is on the order of 250 million rows. A 5-minute or hourly bar is rolled from these rows. A hot name is 10 to 20 ticks a second, and those ticks do not each become a row.

| Store | Columns | Key |
|---|---|---|
| Redis quote | last price, open, high, low, previous close, volume, exchange timestamp | `exchange + symbol` |
| Redis open minute | open, high, low, close, volume | `symbol + bucket start` |
| Postgres `candles` | open, high, low, close, volume | `(symbol, interval, bucket_start)`, partitioned by month |

A late tick updates the minute of its own exchange timestamp.

**Alerts and metrics.** Same log, two more groups. The group `alerts` keeps the rules for an id in memory. A cross runs `UPDATE alerts SET TRIGGERED WHERE ACTIVE` and gets one row, so the notification goes out once. Later values on the same side of the line match nothing. The group `metrics` writes one row per name and time window: a count, a sum, or a percentile. An alert on a metric fires when that window crosses its threshold, once, not on every event.

# Fan-out after the commit

## Feed

For any of these, follow this same design. A news feed, Twitter, Instagram, Facebook, and a blog.

```mermaid
flowchart LR
  C[Client] -->|1 create the post| API[Post API]
  API -->|2 post row and outbox| PG[(Postgres)]
  PG -->|3 post.created, key = author| K[[Kafka]]
  K --> FAN[Fan-out]
  FAN -->|4 followers under 10k: push the id| R[(Redis feed)]
  C -->|5 open the feed| FEED[Feed API]
  FEED -->|6 ids already pushed| R
  FEED -->|7 pull celebrities they follow| PG
  FEED -->|8 the page| C
```

The post row and the outbox commit together. The API returns after that commit. The author reads their own posts from Postgres.

Fan-out reads the follower count. Under 10k, it pushes the post id into each follower's Redis list and trims that list to about 800. At 10k or above, it writes nothing into those lists. A follower pulls that author's recent posts when they open the app.

The home feed is the Redis list plus that pull, merged by time. Hydrate reads the post row, so a deleted post drops out.

### Search

Finding a person on that feed. The username lives in Postgres. Elasticsearch answers which ids match the letters. Hydrate answers what that id is called right now.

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

A username change is one transaction: the user row and the outbox. After that commit the API overwrites Redis `user:{id}`, then returns. `GET /v1/users/{id}` and hydrate both read that key. A miss reads Postgres and fills it, so the new name is visible without waiting for the indexer. The old username is no longer on the row.

The indexer consumes `user.updated`. It upserts one Elasticsearch document by user id, with tokens for the username and the display name. The same user id replaces the old document, so the old name is not a second person. The indexer does not write Redis.

Typeahead is `GET /v1/users/search?q=`. The prefix is normalised. Redis holds that prefix to at most 10 user ids for a few hundred ms. A hit skips Elasticsearch. A miss queries Elasticsearch: exact username, then prefix, then display name. The id list is stored for those few hundred ms.

Hydrate runs on every search, including a cache hit. Redis `MGET` of those ids. A miss reads Postgres by primary key and fills Redis. The name in the response is the name from this hydrate. The profile API has already overwritten `user:{id}`, so the dropdown shows the new name while the prefix that finds the id can still be the old one.

A full username that the index does not have yet is looked up in Postgres by the unique username. That is how the new name is openable in the few seconds before the indexer finishes. Typeahead of a prefix follows the index, so it is those few seconds behind the commit. The query cache of an old prefix expires on its own in a few hundred ms.

#### Deep dive

Postgres stores the user as a row: id, username, display name, follower count. Elasticsearch stores one document for that same id.

```text
{ "id": 42, "username": "rohit", "display_name": "Rohit Borra", "followers": 1200 }
```

It is a document store. Indexing inside it maps each beginning of a word to the document ids that have it, so `roh` points at 42 and 77. A search uses that index and returns document ids. The rank we give it is exact username, then a username that starts with the typed text, then a display name. A tie inside one of those levels sorts by follower count. Elasticsearch applies that order and cuts the list at 10.

An update changes the Postgres row in place. The profile API then overwrites Redis `user:{id}`. The indexer upserts the same document id, so the old username is replaced and a second person is not created. The query cache is left alone and expires on its own.

Typeahead sends the letters typed so far as one query. `RO` is one query. `ROH` is the next. A cached prefix returns its ids. A miss asks Elasticsearch. Hydrate loads those ids from Redis, then Postgres, and the client shows those names in the dropdown.

## Notification

The order, the fill, or the alert is already committed somewhere else. This service only delivers it. A failed push does not undo that commit.

```mermaid
flowchart LR
  E[Order, fill, or alert] -->|1 already committed| N[Notification service]
  N -->|2 channel that is off is skipped| PR[(Preferences)]
  N -->|3 one row per channel, QUEUED| PG[(Postgres)]
  PG -->|4 notification.trade| K[[Kafka]]
  K --> W[Worker]
  W -->|5 claim SENDING, then call| P[Push, SMS, or email]
  P -->|6 SENT, or the next provider| PG
  C[Client] -->|7 inbox| PG
```

One event becomes one row per channel. The unique key is `(event_id, user_id, channel)`. A second delivery inserts nothing. A channel the user turned off gets no row. The other channels still send. The 100 ms budget ends when those rows are `QUEUED`. It is not the time until the SMS arrives.

The worker claims a row with `UPDATE … SET SENDING WHERE QUEUED`. One worker gets the row. The provider call happens after that commit. A definite failure tries the next provider for that channel only. A timeout retries the same provider and the same id. Success is `SENT`. Every provider failing is `FAILED`. Push and SMS are separate rows, so a failed SMS does not resend a push that already succeeded.

Trade and OTP use `notification.trade`. Marketing is a second topic, so a blast cannot sit in front of a fill. The inbox reads this same table, including a row whose push never arrived.

A price alert fires once: `UPDATE alerts SET TRIGGERED WHERE ACTIVE` matches one row, and that one event enters this same path. Later ticks on the same side of the line match nothing.

# Who is near, and a status row

## Order

A food order. This diagram ends when the restaurant marks the order ready. Finding the person who carries it is the next diagram.

```mermaid
flowchart LR
  C[Customer] -->|1 place, Idempotency-Key| API[Order API]
  API -->|2 PAYMENT_PENDING, prices frozen| PG[(Postgres)]
  C -->|3 pay| API
  API -->|4 SUCCESS moves the order to PAID| PAY[Payment]
  PAY --> PG
  PG -->|5 restaurant is told| R[Restaurant]
  R -->|6 accept, qty minus n| PG
  R -->|7 ready| PG
```

The same idempotency key returns the same order and does not charge again. The row stores the item names and prices from this request. Payment moves the order to `PAID`. A definite failure stays off the kitchen. Silence stays `PAYMENT_PENDING`.

Accept decrements stock with `UPDATE qty = qty - n WHERE qty >= n`. Zero rows means that item is gone. Every line taken moves the order to `PREPARING`. Ready moves it to `READY_FOR_PICKUP`. A reject, or two minutes still `PAID`, cancels the order and refunds it once. The refund key is the order id.

## Match

Uber, a shuttle, Swiggy, and a food delivery. The pickup is the rider or the restaurant. The drop is the destination. One trip, one driver. The driver and the customer each hold a WebSocket to a gateway. The gateway is the process that writes Redis.

```mermaid
flowchart LR
  DR[Driver] -->|1 socket| GW[Gateway]
  CU[Customer] -->|2 socket| GW
  GW -->|3 ping every 4s| GEO[(Redis GEO)]
  APP[Ready order] -->|4 MATCHING and outbox| API[Dispatch API]
  API --> PG[(Postgres)]
  PG -->|5 requested| K[[Kafka]]
  K --> D[Dispatch]
  D -->|6 nearest, ping under 30s| GEO
  D -->|7 OFFERED for 15s| PG
  D -->|8 publish gw:2| GW
  DR -->|9 accept on the socket| GW
  GW -->|10 accept| API
  API -->|11 ON_TRIP and ASSIGNED| PG
  GW -->|12 one point every 5s| CU
```

The gateway keeps `driverId → socket` and sets `presence:{driverId} = gw:2` for 60 seconds. A ping, an accept, arrived, start, and complete all ride that socket. The gateway writes the ping with `GEOADD` and `last_ts`. An older `ts` is dropped. Accept, arrived, start, and complete are forwarded to the dispatch API.

Dispatch asks Redis who is near the pickup and skips anyone offline, already on a trip, already offered, or last seen more than 30 seconds ago. The nearest driver is `OFFERED` for 15 seconds. Dispatch reads `presence:{driverId}` and publishes that gateway channel. The gateway writes the offer onto the driver's socket. Accept is one transaction: the driver moves to `ON_TRIP` only from that offer, and the trip moves to `ASSIGNED` only while it is still `MATCHING`. Either update matching zero rows rolls back. A second driver loses.

No tap in 15 seconds frees that driver and offers the next one. The radius starts at 2 km, then 4, then 6. Each later status moves only from the one before it. Complete frees the driver in the same transaction.

The customer's gateway keeps `customerId → socket` and `presence:{customerId}`. After the order row commits, the status is published on that gateway channel and written to the customer socket. About every 5 seconds the gateway reads that one driver's point from Redis and writes it down the same socket. A dropped socket calls `GET` the order. The status in that response is the Postgres row.

# A key that resolves to a record

## URL shortener

A short link, and a phone-number lookup such as Truecaller. Both are one exact key and one row. Autosuggest is the typeahead already under the feed. Search returns many ids. This returns one record.

```mermaid
flowchart LR
  C[Client] -->|1 create, Idempotency-Key| API[URL API]
  API -->|2 base62 of the next integer| PG[(Postgres)]
  API -->|3 code to long URL| R[(Redis)]
  API -->|4 201| C
  C -->|5 GET the code| REDIR[Redirect]
  REDIR -->|6 hit| R
  REDIR -->|7 miss| PG
  REDIR -->|8 fill, then 302| R
  REDIR -->|9 click, after the 302| K[[Kafka]]
```

Create takes the next integer from a block this node already owns. One counter update hands the node 1,000 integers, so the counter row is not touched on every URL. Two nodes hold different blocks, so they do not generate the same integer. A crash drops the rest of that block. Those numbers are skipped. The code is the base62 of the integer, stored as the primary key. The same idempotency key returns that row. The 201 is sent after the primary commit. Redis is filled after that. A failed cache fill still returns the code.

A visit reads Redis. A hit that is still inside `expires_at` is a 302. A miss reads Postgres by that primary key, fills Redis, and redirects. A missing or expired code is a 404, and a short negative cache keeps a scan of random codes off the primary. The click is published after the 302 is chosen. Kafka being down does not change the destination. The count can lag.

About 1,000 redirects a second on average, and about 10,000 a second at the peak. Creates are about 100 a second at the peak. A hot code is served from Redis, so Postgres sees the misses, roughly a tenth of the peak. One primary holds a few years of these rows. At about 100,000 redirects a second, add Redis and read replicas. The redirect does not wait on a click.

### Deep dive

The short code is not a hash of the long URL. The same long URL can be shortened again and gets a new code.

There are 62 symbols: `0–9`, `a–z`, `A–Z`. The create path takes the next integer, 0, then 1, then 2, and writes that integer in base 62 with those symbols. Counting goes `0 … 9`, then `a … z`, then `A … Z`, then `10`. A code is at most 7 characters. `62^7` is about 3.5 trillion codes. At 100 creates a second, that space is not used up.

`hash(short_code)` is only which shard holds the row. The code itself is still the counter. One code lives on one shard, and the redirect reads that shard by the primary key. Add a shard when one primary's reads or disk require it. The counter stays one row that hands each node a block of integers, so two nodes still do not generate the same code.

# One counter in front of the work

## Rate limiter

One limit across many API servers. Atlassian, February 2025, keeps unused requests as credit. Flipkart, June 2025, asks for the same limiter with Redis and without it.

```mermaid
flowchart LR
  C[Client] -->|1 request| API[API pods]
  API -->|2 one key, one script| R[(Redis bucket)]
  API -->|3 token left| H[Handler]
  API -->|4 none left| D[429]
```

The bucket is a token bucket. Capacity is the burst. Tokens refill over time, so an unused second leaves credit in the bucket. A logged-in caller uses `user:{id}`. An anonymous caller uses the IP. Reads and orders are different keys, so a chart refresh cannot spend the order budget.

Every pod runs one Redis script: refill from the last timestamp, take one token if any remain, and write the new count. The handler runs only after that script allows the call. Over the limit, the response is 429 and the handler does not run. A counter kept inside one pod would let ten pods allow ten times the limit. That is the limiter without Redis.

About 50,000 checks a second at the open is one Redis call each. The keys spread by hash slot, so a hot user is one key on one node. Ten times as many pods does not raise the allowed rate, because the key is shared. Ten times as many users is ten times as many keys. A read whose Redis call times out is allowed. An order, a withdrawal, or an OTP is rejected.

# A frontier of pages

## Web crawler

Amazon's crawler. Atlassian, February 2025, returns the images grouped by the parent page. One interview on 3 November 2025 scrolls a list of sites and stores the raw pages.

```mermaid
flowchart LR
  S[Seeds] -->|1 unseen URL| Q[[Frontier]]
  W[Workers] -->|2 claim by host| Q
  W -->|3 already seen| SEEN[(Seen set)]
  W -->|4 fetch slowly for that host| WEB[Site]
  W -->|5 raw page| OBJ[(Object storage)]
  W -->|6 url, parent, image list| PG[(Postgres)]
  W -->|7 new links| Q
```

A seed URL enters the frontier once. A worker claims a URL for a host and fetches it. The same host is fetched slowly, so more workers speed up other hosts and do not hammer one site. A URL already in the seen set is skipped. The raw page goes to object storage. The row stores the URL, the parent URL, and the image URLs found on that page, grouped under that parent.

New links from the page join the frontier when they are not in the seen set. The frontier is partitioned by host, so one host's pages stay ordered and the politeness delay is one queue. Add workers and frontier partitions to crawl more hosts at once. The bytes sit in object storage. Postgres holds the small rows. A scroll-and-store crawl is this same path with the raw page as the result.

# One money commit

For any of these, follow this same design. An idempotent order placement and an idempotent payment. Flight booking, ticket booking, event booking, hotel booking, and any other booking system. An e-commerce checkout, including Amazon. The cart, the lock, the hold, and the checkout are this commit.

The client checks out through the order service. That service holds the items and owns the order status. The payment service charges. The bank callback lands on the payment service.

## Expiry

1. Expiry sweeper (the one in this design). `holds.expires_at` is indexed. A job runs every few seconds with `WHERE status = 'HOLD' AND expires_at < now() LIMIT n FOR UPDATE SKIP LOCKED`. Simple, durable, and two workers do not take the same row.
2. Delay queue or timers. SQS delay (max 15 min), RabbitMQ TTL + DLX, Redis ZSET, Temporal or Quartz timers.

![Order payment board](order-payment-board.png)

```mermaid
flowchart LR
  G[Gateway] -->|1 POST /v1/checkout, Idempotency-Key, cart qty price| OS[Order service]
  OS -->|2 HOLD, expires_at, order AWAITING_PAYMENT| PG[(Postgres orders and holds)]
  G -->|3 pay| OS
  OS -->|4 only while AWAITING_PAYMENT| PS[Payment service]
  PS -->|5 same key returns, else a new txn| PSP[PSP]
  PSP --> BK[Bank]
  BK -->|6 payment.status| PS
  PS -->|7 result| OS
  OS -->|8 SOLD and PAYMENT_SUCCESS, or refund| PG
  SW[Expiry sweeper] -->|9 due HOLD rows, SKIP LOCKED| PG
```

Checkout is one transaction. The order service locks each item. Free quantity becomes `HOLD` with `expires_at`. The order row is `AWAITING_PAYMENT`, with the idempotency key and a new order id. The same checkout key returns that order.

Pay starts at the order service. `PAYMENT_SUCCESS`, `EXPIRED`, or `FAILED` returns with no charge. `AWAITING_PAYMENT` calls the payment service with the order id as the idempotency key. A key already success or awaiting returns that attempt. Otherwise the payment service opens a new transaction id, sends the user to the PSP, and the PSP talks to the bank.

The bank callback lands on the payment service. That service checks the signature, then calls the order service. While the order is still `AWAITING_PAYMENT`, one transaction moves the hold from `HOLD` to `SOLD` and the order to `PAYMENT_SUCCESS`. If the sweeper already set `EXPIRED`, that update matches no row and the payment service refunds.

The sweeper reads `holds.expires_at`. A locked row that is still `HOLD` goes back to available, and the order becomes `EXPIRED` only while it is still `AWAITING_PAYMENT`. A hold already `SOLD` matches no row. The success commit can write an outbox row in that same transaction for a later reader. Expiry is this job. Checkout only stores `expires_at` on the hold.
