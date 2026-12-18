# 13 — News feed

The home timeline. People post, people follow, and the feed is mostly reads. A normal user can be given each post at write time. A user with millions of followers cannot, because that write would try to update millions of feeds before the request returns.

The post itself is Postgres. The per-user feed is a Redis list of post ids. Kafka carries `post.created` only after the post row commits, and the fan-out workers consume it.

**60-min board:** fan-out on write → celebrity pull → read path → delete, unfollow, cursor.

---

## Functional

- Create a post. The author sees it immediately.
- Follow and unfollow.
- Home feed: posts from people you follow, newest first, then a stored score.
- Like, comment, and share. Like and comment stay on the post. A share is a new post in followers' feeds.
- Profile timeline for one author. People search uses the same Elasticsearch path as question 12.
- Delete or edit a post. It disappears from feeds that already received the id.
- Paginate without skipping or repeating a post when a new one arrives at the top.

Out of scope: training a ranker, stories, ads, chat. Scores come from activity events. The interview does not build the model.

## Non-functional

| | Choice |
|--|--|
| Read vs write | Reads dominate. The feed GET is the product |
| Post durability | Postgres. Redis can lose a feed list. It is rebuilt |
| Fan-out | Push to followers only when the author has fewer than a threshold (example **10k**). Above that, those followers **pull** the author's recent posts at read time |
| Freshness | A normal post shows up in followers' feeds within a second or two. A celebrity post shows up on the next GET, from the pull |
| Pagination | A cursor `(time, post_id)`. Not `OFFSET` |

CAP: **the post row is CP.** The home feed is **AP**. Missing a post for a second is fine. Showing a deleted post as live content is not, because hydrate checks the post row.

---

## Back-of-envelope

| Input | Number | Why |
|--|--|--|
| Users | **100M** | The 10M-follower case does not fit in a 10M-user product |
| Follows for a normal user | **a few hundred** | Fan-out on write is a few hundred Redis writes |
| Celebrity | **10M** followers | 10M Redis writes on the post request is the design you reject |
| Posts | **~50M/day** | Most from normal users. A handful of celebrities |
| Feed reads | **~100k/s** peak | Each is one Redis list plus a hydrate of about 20 posts |
| Feed list length | **~800 ids** | Trim. The user does not scroll a year of fan-out |

A normal post is a few hundred writes, async, after the response. A celebrity post is **one** Postgres insert and **zero** follower-list writes. The cost moves to the read: merge the celebrity's recent posts into the Redis list you already have.

10× users grows the Redis feed keys and the read QPS. It does not change the rule. The threshold still keeps one post off the 10M-write path.

---

## APIs

**`POST /v1/posts`**

Body: text or media pointer. Media bytes go to object storage, not Postgres.

```text
202 { postId }
```

Returned after the post row and the outbox row commit. Fan-out has not finished. The author's own profile read does not wait for it.

**`POST /v1/users/{id}/follow`** and **`DELETE`**

A follow row. Future posts use the new graph. Unfollow does not delete the world.

**`GET /v1/users/{id}/posts`**

That author's posts from Postgres. No home-feed cache.

**`GET /v1/search/users?q=`**

Elasticsearch on username and display name. Same idea as question 12. Do not `LIKE` the user table. The index is updated from `user.activity` or a profile event, a few seconds late.

**`POST /v1/posts/{id}/like`** and **`DELETE`**

Unique `(user_id, post_id)`. Publish `user.activity`. A counter moves. The home feed is not rewritten.

**`POST /v1/posts/{id}/comments`**

Insert sharded by `post_id`. Publish activity. Return the comment id. Comments are read on the post page with a cursor. They are not pushed into every follower's home list.

**`POST /v1/posts/{id}/share`**

A **new** post: author is the sharer, `type = SHARE`, `ref_post_id` is the original. Then the same fan-out as a normal post, so followers see it at home. The original's share count moves via the activity consumer.

**`GET /v1/feed?cursor=`**

About 20 posts plus a next cursor. The cursor is the last item's `(created_at, post_id)`.

1. Redis `feed:{me}` for posts that were pushed.
2. For each celebrity I follow, their recent ids (pull).
3. Merge by time, then by rank score from the rank cache.
4. Hydrate bodies. Drop `DELETED`. Drop authors I no longer follow.
5. Return the page and the cursor.

**`DELETE /v1/posts/{id}`**

The post row becomes `DELETED`. Feeds that still hold the id drop it when they hydrate.

---

## Architecture

```text
POST /posts
  Postgres: insert post, status VISIBLE
  outbox row in the same transaction
  202

Outbox → Kafka post.created     key = author_id
  so one author's posts stay ordered

Fan-out worker
  if follower_count < 10k:
    for each follower: LPUSH post_id into Redis feed:{userId}
    LTRIM to 800
  else:
    do nothing to follower feeds
    the author timeline in Postgres is what readers pull

GET /feed
  Redis feed:{me} → post ids
  for each celebrity I follow:
    their recent post ids from Postgres (or a small Redis author:{id} list)
  merge by (time, post_id)
  drop ids whose author I no longer follow
  hydrate from Postgres or a post cache
  drop DELETED
  return the page and the cursor

Like
  Postgres counter or a Redis counter flushed to Postgres
  the feed list does not change
```

```mermaid
flowchart TB
  C[Client] --> LB[LB]
  LB --> POST[Post service]
  LB --> FEED[Feed service]
  LB --> SEARCH[User search]
  LB --> CMT[Comments]
  POST --> PG[(Postgres posts)]
  CMT --> CDB[(Postgres comments by post)]
  SEARCH --> ES[(Elasticsearch users)]
  POST --> OB[Outbox]
  OB --> K[[post.created]]
  POST --> KA[[user.activity]]
  CMT --> KA
  KA --> RANK[Rank workers]
  RANK --> RS[(Redis rank scores)]
  K --> FAN[Fan-out workers]
  FAN --> FOL[(Postgres follows)]
  FAN --> RC[(Redis feed lists)]
  FEED --> RC
  FEED --> PG
  FEED --> RS
```

```text
Write: post or share → post.created → fan-out
       like, comment, follow, share → user.activity → rank workers
Read:  Redis feed ids + celebrity pull → sort by recency and score → hydrate
```

Redis holds feed ids and rank scores. Postgres holds posts, comments, likes, and follows. Elasticsearch is people search only. Kafka `post.created` is the fan-out bus after the post commit. Kafka `user.activity` only updates scores. It does not insert feed rows. A like does not fan out the home feed.

---

10M `LPUSH` calls is minutes of work and a Redis storm. The author already has an answer. Followers who open the app pull the latest posts for the few celebrities they follow. A user follows a handful of those, not 10M of them, so the read adds a few queries, not 10M.

---

## Data

| Store | What | Key |
|--|--|--|
| Postgres `posts` | author, body or media url, time, status, `type` POST or SHARE, `ref_post_id`, counts | Shard by **`author_id`**. Profile view is one author's posts |
| Postgres `comments` | post, user, body, time | Shard by **`post_id`**. A viral post's thread is one shard |
| Postgres `likes` | user, post | Unique `(user_id, post_id)` |
| Postgres `follows` | follower, followee, `follower_count` on the author | Both directions indexed. The count decides push versus pull |
| Postgres `outbox` | `post.created` and `user.activity` | Same commit as the action |
| Redis `feed:{userId}` | post ids, newest at the head, trimmed to ~800 | Lost list is rebuilt by pulling |
| Redis `author:{id}` | recent post ids for a celebrity | So the pull is not a Postgres query of the whole history |
| Redis rank | `post_id` → score | Written by activity workers. Read at merge time |
| Elasticsearch | username, display name | People search. Not the feed |
| Kafka `post.created` | fan-out job | Key = author id |
| Kafka `user.activity` | like, comment, share, follow | Rank only. Not a feed insert |

The home feed is not a Postgres table of `(user, post)` for every follower. That table is the celebrity problem in a more expensive form.

---

## Consistency

- **Author read-your-writes.** `GET /users/{me}/posts` reads Postgres. It does not read the fan-out list.
- **Follower feed.** A second or two late is acceptable. The post row exists before Kafka.
- **Duplicate fan-out.** Same post id pushed twice. The merge keeps one. Unique does not have to be a Redis transaction.
- **Delete.** The row is `DELETED`. Hydrate skips it. We do not synchronously delete that id from every follower list. Those lists trim themselves.
- **Edit.** The body lives on the post row. Lists store ids. The next hydrate shows the new text. No fan-out of the edit.
- **Unfollow.** The follow row goes away. The next GET drops ids from authors you do not follow. Old ids can sit in Redis until trim. Future posts are not pushed.
- **Follow.** The next post fans out. Backfill of old posts is optional and bounded (last few), not their whole history.
- **Cursor.** `(created_at, post_id)` of the last item returned. The next page asks for items strictly older than that. A new post at the top does not shift the page. `OFFSET` would skip or repeat when the head moves.
- **Like and comment.** No home-feed fan-out. They emit `user.activity`. The card's counts catch up. Comments are pulled on the post page.
- **Share.** A new post, so it **does** fan out like `POST`. Followers see it at home.
- **Who versus order.** Follows decide which posts can enter the feed. Activity scores decide which of those show first. The post API does not wait for the ranker.
- **Partial fan-out.** The worker retries. A second push of the same post id is ignored on read (`add if absent`).

**Hybrid**

| Author | What happens |
|--|--|
| Under ~10k followers | Push the id into each follower's Redis list |
| At or over that | No push. Followers pull that author's recent ids on GET |

Home feed = the Redis list plus those pulls, then sort.

---

## Bottlenecks

| # | Where it breaks | What you do |
|--|--|--|
| 1 | Celebrity post | Pull on read. Do not write 10M feed keys |
| 2 | Fan-out worker lag | Normal users see the post late. Alert on consumer lag. The post API already returned |
| 3 | Feed GET | One Redis read plus a hydrate of 20 ids. Post bodies cached. Follow graph cached per user for a short TTL |
| 4 | Hot post likes | Counter in Redis, flush to Postgres. The feed list does not rewrite on each like |
| 5 | Rebuild after Redis loss | Rebuild from follows plus recent author posts, capped. Not from a `(user, post)` table you never stored |

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **Celebrity posts** | It appears on the next refresh | Pull merge. No 10M writes |
| **Fan-out message twice** | One copy | Dedupe ids when merging |
| **Fan-out message lost** | Late, then it appears | Outbox republish |
| **Delete after fan-out** | Gone on the next GET | Hydrate sees `DELETED` |
| **Edit** | New text, same place in the feed | Body read from the post row |
| **Unfollow** | Their future posts stop. Old ones disappear on read | Filter by current follows. Do not scan every feed to delete |
| **New post while you scroll** | Page 2 does not skip | Cursor, not offset |
| **Redis feed empty** | Slower first load | Rebuild by pulling the people you follow. Same path as a celebrity, just more authors. Cap it |

**Single points of failure**

- The author shard for the post insert. No outbox, no fan-out, if that commit fails. The client retries the post with an idempotency key so a retry is not a second post.
- Redis. Feeds degrade to a rebuild. Posts do not disappear from Postgres.

---

## Spike and scale

A viral post is a **read** spike of hydrates on one post id, plus likes. The fan-out already happened, or it was a celebrity and there was no fan-out. Cache the post body. The like counter is one key.

10× users is 10× feed keys and 10× GET QPS. The celebrity rule stays. Raising the threshold toward millions brings back the write storm. Lowering it toward zero turns every read into a scatter of author timelines. 10k is a knob you can say out loud and move.

---

## Drill-downs

**Like, comment, share.** Like and comment do not rewrite home lists. Share is a new post and uses fan-out. Ranking reads `user.activity`. It does not block the write.

**10M followers.** Do not `LPUSH` on the post path. Persist the post. Readers who follow that author merge the author's recent ids at GET.

**Delete or edit after fan-out.** Lists hold ids. The post row holds the body and `DELETED`. Hydrate applies both. An edit does not rewrite millions of lists.

**Unfollow.** Future fan-out stops. The read drops authors not in the follow set. No global delete.

**Pagination.** Cursor `(time, post_id)`. Offset skips rows when a new post lands at the top.

**Why Kafka if Redis is the feed?** Redis is the materialized list. Kafka is how fan-out workers hear about a committed post and can retry. The post API does not loop the followers inside the request.

**Monitoring**

- `post.created` consumer lag. This is "normal feeds are late."
- Fan-out writes per post. A post over the threshold should be near zero Redis follower writes.
- Feed GET p99.
- Hydrate misses on `DELETED`. A spike is fine. A spike of errors from the post store is not.
- Rebuild rate. Redis is losing lists.

---

## One-pass script

1. Post row in Postgres, then outbox, then 202. Kafka `post.created` is after that commit.
2. Under about 10k followers, workers push the post id onto each follower's Redis list and trim it. Over that, they do not. Readers pull the celebrity's recent posts and merge.
3. The feed stores ids. Delete and edit are on the post row, applied at hydrate.
4. Unfollow filters on read and stops future pushes. The cursor is `(time, post_id)`, not an offset.
5. Like and comment emit activity for the score. They do not rewrite home lists. A share is a new post and uses the same fan-out.
6. Redis can be rebuilt. A lost Kafka message is republished from the outbox. A celebrity post never waits on 10M writes.
