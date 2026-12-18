# 18 — YouTube

A watch is a few kilobytes of metadata from us, then the video bytes from a CDN. The upload never passes through the API. Object storage holds the original and the renditions. Postgres holds the title, the owner, the visibility, and whether the video is actually playable.

The home feed is question 13 with a video id in the list. Search is question 12. This question is the path from a file on disk to a manifest the player can fetch.

**60-min board:** pre-signed upload → transcode until READY → CDN playback → view count behind Kafka → takedown at the metadata row and the edge.

---

## Functional

- Upload a video. A dropped connection resumes the missing parts.
- Title, visibility: public, unlisted, or private.
- Watch only when status is `READY` and the viewer is allowed to see it.
- The player switches quality as the network changes.
- Like, comment, subscribe. The channel feed is question 13.
- Search by title and tags once the video is ready.
- A view count on the page, allowed to be a little behind.
- Takedown or delete. New playback stops, and the CDN is told to drop the file.

Out of scope: live streaming, the ranker that orders the home feed, the payment for ads. Recommendations can read the same activity stream as question 13. They are not a second video store.

## Non-functional

| | Choice |
|--|--|
| Bytes | Pre-signed upload straight to object storage. The API stores keys and status |
| Playable | `READY` only after the manifest and renditions are written. Complete-upload alone is not enough |
| Playback | Player reads the manifest and segments from the CDN |
| Quality | Client picks 1080, 720, or 480 at each segment from buffer and bandwidth |
| Metadata | Postgres. A watch start can cache the row in Redis |
| Views | One event after ~30s watched. Kafka, then a counter. The page total can lag |
| Feed and search | Updated after `READY`. A private or unlisted video is not in the public feed or the public index |
| Takedown | The row stops handing out a manifest immediately. A CDN purge drops bytes already cached |

CAP: **visibility, owner, and `READY` are CP.** Search, the home feed, and the view counter are eventual. A video that is not `READY` has no play URL, even if the original file is already in storage.

---

## Back-of-envelope

The control plane is small. The data plane is the CDN.

| Input | Number | Why |
|--|--|--|
| Uploads | **~10/s** | Each original is on the order of **100–500 MB**. That traffic terminates at object storage |
| Part size | **16 MB** | Resume restarts at the failed part, not at byte 0 |
| Renditions | **1080, 720, 480** | Segments of about **4s**. The manifest lists them |
| Transcode | Minutes, off the request | A worker pool. Queue depth is the wait before `READY` |
| Concurrent viewers | **~1M** in this example | At roughly **1 Mbps** average that is about **1 Tbps**. That pipe is the CDN |
| Popular video | Most segment GETs are edge hits | The origin sees a miss per edge, not a miss per viewer |
| View events | One per play, after 30s | 1M viewers is 1M events over the session, not 1M database inserts on the play request |
| Manifest cache | **~60s** at the CDN | A takedown stops new sessions on that order, then the purge finishes it |

10× viewers is more edge capacity. It is not 10× connections to the bucket. 10× uploads is more transcode workers and more ingest bandwidth into object storage.

---

## APIs

**`POST /v1/uploads`**

Header: `Idempotency-Key`. Creates the video row `UPLOADING` and a multipart upload. Returns `videoId`, the upload id, and pre-signed part URLs.

The same key returns the same video and the same upload, plus URLs for parts that are not in yet.

**`PUT` the part URLs**

The client talks to object storage. A part that already returned 200 is not sent again.

**`POST /v1/videos/{id}/complete`**

Assembles the multipart object, checks it exists, sets `UPLOADED`, and writes the outbox for transcode. Calling it twice returns the current status. It does not start a second job.

**`GET /v1/videos/{id}`**

Title, owner, visibility, status. If `READY` and the viewer is allowed, the body includes a CDN manifest URL. `UPLOADING`, `PROCESSING`, and `FAILED` include none. `BLOCKED` includes none.

**`POST /v1/videos/{id}/views`**

The player calls this after about 30 seconds of playback, with its own event id. Accepted and counted later.

**`DELETE /v1/videos/{id}`** or a takedown

Sets `BLOCKED`, drops the metadata cache, and requests a CDN purge of that video's prefix.

---

## Architecture

```text
POST /uploads
  Postgres: video row UPLOADING, original key, idempotency key
  open a multipart upload
  return pre-signed part URLs

Client PUT parts → object storage

POST /complete
  storage says the object is complete
  UPDATE videos SET status = UPLOADED WHERE status = UPLOADING
  outbox video.uploaded in that commit
  202

Kafka video.uploaded     key = video_id
  one video, one transcode

Worker
  UPDATE status = PROCESSING WHERE status = UPLOADED
  0 rows → someone else has it, or it is not uploaded
  read the original
  write 1080 / 720 / 480 segments and one manifest
  UPDATE status = READY, manifest_key = ? WHERE status = PROCESSING
  outbox video.ready
  failure → retry the job
  after the retries → FAILED
  the original stays, so a retry does not need a new upload

GET /videos/{id}
  Postgres, with a Redis cache of the public metadata
  allowed and READY → CDN URL of the manifest
  player then requests the manifest and the segments from the CDN
  CDN miss → object storage
  the player chooses the rendition

video.ready
  public → question 13 fan-out of this video id, and question 12's index
  unlisted or private → neither

View
  event id, video id, user
  Kafka views, spread across partitions
  consumer increments Redis and drops a duplicate event id
  a flush writes the total onto the video row

Takedown
  status BLOCKED, delete the Redis metadata key
  GET returns no manifest
  purge CDN prefix videos/{id}/
  manifest TTL is about 60s, so a slow purge still stops new sessions quickly
  in-flight segment URLs die at the end of their signature
```

```mermaid
flowchart LR
  UP[Uploader] --> API[Video API]
  API --> PG[(Postgres video row)]
  UP -->|pre-signed parts| S3[(Object storage)]
  PG --> K[[video.uploaded]]
  K --> TX[Transcode]
  TX --> S3
  TX -->|READY| PG
  PLAYER[Player] --> API
  API -->|manifest URL| CDN[CDN]
  CDN -->|miss| S3
```

Postgres is the catalog and the `READY` gate. Object storage is the file. The CDN is who the player talks to for bytes. Kafka starts transcode only after the original exists, and it carries view events after playback has already begun.

---

## Data

| Store | What | Key |
|--|--|--|
| Postgres `videos` | owner, title, visibility, status, original key, manifest key, idempotency key, view total | Primary key `video_id` |
| Postgres `likes` | user, video | Unique `(user_id, video_id)` |
| Postgres `comments` | video, user, body | Shard by **video_id** |
| Object storage | `videos/{id}/original`, and `videos/{id}/renditions/...` segments plus the manifest | The original is kept so transcode can be redone |
| Redis | metadata for a public `READY` video, and the live view counter | Dropped on takedown, visibility change, and `READY` |
| Kafka `video.uploaded` | transcode job | After `UPLOADED` |
| Kafka `video.ready` | feed and search | After `READY`, public only for the public index |
| Kafka `views` | event id, video, user | Not keyed only by video id. A hot video would pin one partition |

```text
UPLOADING → UPLOADED → PROCESSING → READY
                │            │
                │            └─ retries exhausted → FAILED
                └─ object missing → stay UPLOADING
READY → BLOCKED on takedown
```

---

## Consistency

- **Resume.** The idempotency key is one video and one multipart upload. Parts already stored stay stored. The client asks again and uploads the holes.
- **Complete without a file.** The head check fails. Status stays `UPLOADING`. There is no transcode message.
- **Two workers.** `UPLOADED → PROCESSING` changes one row. The other worker sees 0.
- **READY.** The manifest key and `READY` commit together. `GET` includes a play URL only from that status, and only if visibility allows this viewer.
- **Private and unlisted.** The manifest URL is signed and short-lived. Unlisted is absent from the feed and from public search. Private is owner-only at `GET`.
- **Views.** The player can retry the same event id. The consumer counts it once. The number on the page is the Redis counter until the flush lands on the row. A lost event is a view missing from the total.
- **Feed.** Question 13 runs from `video.ready`. A video still `PROCESSING` is not fanned out. A later `BLOCKED` is the delete path of that feed: hydrate drops it.
- **Search.** The index updates from the same ready event. A takedown deletes the search document. Until it does, a hit still hydrates the row and finds `BLOCKED`.

---

## Bottlenecks

| # | Where it breaks | What you do |
|--|--|--|
| 1 | Playback bytes | CDN. The API returns a URL |
| 2 | One viral video | Many edges hold the segments. The origin fills a miss once per edge |
| 3 | Transcode backlog | More workers. The watch API does not transcode |
| 4 | View events on a premiere | Spread across partitions. Redis `INCR` is the hot total |
| 5 | Comment thread on that video | Shard by video id, same as a post's comments |

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **Upload dies at 40%** | Resume | Same video id, same upload id, only the missing parts |
| **Complete called early** | Still uploading | Object is not there. No `READY`, no job |
| **Transcode fails** | Processing, then failed if retries end | Original is still in storage. The job can be run again |
| **Two completes** | One job | Status moves forward once |
| **Redis metadata down** | Watch page slower | `GET` reads Postgres |
| **CDN miss storm on a new video** | First viewers wait on the origin | Edges fill. Later viewers hit the edge |
| **Kafka views lag** | Count is behind | Playback is unaffected |
| **Takedown** | No new play URL | Row is `BLOCKED`. Purge the prefix. Signed segment URLs expire |

**Single points of failure**

- The video row for the gate. No `READY`, no manifest URL.
- Object storage for the bytes. The CDN serves what it already cached and cannot fill a miss until storage is back.
- A transcode worker is replaceable. The job is still `PROCESSING` or returns to a retry.

---

## Spike and scale

A premiere is a read spike of one manifest and a small set of segments. The CDN absorbs it. The origin's job is to answer each edge once.

Uploads spike into object storage and the transcode queue, not into the watch API. 10× concurrent viewers is an edge-capacity problem. The Postgres row for that video is still one row. The view counter is one Redis key, fed by a spread of events.

---

## Drill-downs

**Upload fails halfway.** Multipart, 16 MB parts, pre-signed per part. The row remembers the upload id. A retry of the create key does not open a second upload. Complete runs only when storage has the full object.

**Which rendition.** The manifest names 1080, 720, and 480. The player measures bandwidth and how full the buffer is, and takes the next segment from the rendition that fits. A slow network stays on 480. We do not pick the quality inside `GET /videos`.

**View count.** A view is an event after about 30 seconds, with an event id. Kafka carries it. Redis increments once per event id. Postgres gets a flush. The figure on the page can lag, and an event that never made the topic is absent. An exact unique insert on every play would sit on the watch path.

**One popular video.** The player is connected to the CDN. A miss is fetched from object storage into that edge and reused. A million viewers do not each open a connection to the bucket.

**Takedown.** `BLOCKED` is immediate, and the metadata cache entry is removed, so the next `GET` has no manifest URL. The CDN can still have the file until the purge lands. The manifest TTL is about a minute, and segment URLs are signed, so a session that already started loses the ability to fetch the next ones as those signatures end.

**Feed.** Public plus `READY` is a question 13 post whose body is a video id. A channel with millions of subscribers is the celebrity pull. Likes and comments do not fan out the home list.

**Monitoring**

- Transcode queue age, and the share of uploads that reach `READY`.
- `FAILED` after retries.
- Completes where the object was missing.
- CDN hit ratio and origin bytes for the hottest video.
- Time from `BLOCKED` to purge done.
- View-consumer lag. Watch p99 should not follow it.
- Search and feed lag after `video.ready`.

---

## One-pass script

1. The API creates the row and the multipart upload. The file goes to object storage in parts. A retry fills the missing parts.
2. Complete checks the object, sets `UPLOADED`, and only then queues transcode. `READY` is the manifest commit. Until then there is no play URL.
3. The player gets a CDN manifest URL and chooses 1080, 720, or 480 itself. A popular video is served from the edge.
4. Views are events after 30 seconds. The counter lags on purpose. The feed and the search index run from `video.ready`, which is question 13 and question 12.
5. Takedown flips the row, so new sessions get nothing, and a purge plus short-lived URLs clear the CDN.
