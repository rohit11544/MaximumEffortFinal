# 6 — Notifications

Tell the user something that already happened, or that a price they asked about was hit. The order, the fill, and the GTT are already committed in their own databases. This service only delivers the message. A failed push does not roll back a fill.

The "trade confirmation within 100 ms" line is **accepted into this pipeline**, not "the SMS is on the phone." Say that in the first minute. FCM is usually fast. An SMS gateway is not 100 ms, and it is not in our control.

**60-min board:** channels and providers → in-flight row in Postgres → fallback → 100 ms and a price alert.

---

## Functional

- Trade events: order accepted, filled, rejected, cancelled, GTT triggered, square-off exit, deposit, withdrawal.
- Channels: in-app push, SMS, email. The user can turn a channel off.
- Priority: OTP and trade confirmations before marketing. Marketing is not sent if they opted out.
- A price alert: symbol, above or below a price. Fire **once** when the level is crossed. Do not send again on every tick while the price sits there.
- The user can see a notification inbox even if the push never arrived.

Out of scope: placing the order, evaluating GTT into a child order (question 4), the payment itself. Those systems emit a fact. This one renders and sends it.

## Non-functional

| | Choice |
|--|--|
| 100 ms | From the producer's commit to a durable row plus a Kafka message in **this** service. Not provider delivery. |
| At least once in, exactly once sent | Kafka may redeliver. The send is skipped if `(event_id, user_id, channel)` is already `SENT`. |
| Async | `POST /orders` does not call FCM. The order API returns after its own commit. |
| Priority | Two topics, or one topic with OTP and trade on a separate consumer that is never stuck behind a marketing backlog. |
| Failure | Provider errors retry with backoff, then a DLQ. The order stays filled. |

CAP: **the notification row is the record of what we tried to send.** Dropping a trade push is bad. Sending it twice because a consumer retried is the bug users notice. Availability of the inbox beats waiting for SMS.

---

## Back-of-envelope

| Input | Number | Why |
|--|--|--|
| Users | 10M | |
| Trade events at the open | **~2k–5k/s** | Matches question 3's order spike. One event, one or two channels |
| Push attempts | **~5k–10k/s** peak | Most trade messages are push only. SMS is the expensive rare path |
| Marketing | Larger, but not at 9:15 | A blast of millions is a separate topic, drained slowly, and it must not delay a fill push |
| Price-alert rules | **Low millions** active | Same shape as GTT: in memory per symbol, not a SQL scan per tick |
| A hot symbol | Tens of thousands of alerts | A cross fires that many sends once, then stops. It is not 10 ticks × that many |
| Payload | ~1 KB stored | The trade spike is a few thousand row writes a second. Easy next to the order shard |

The provider quota is the ceiling, not Postgres. FCM will take the trade burst. An SMS blast will not, which is why SMS is not how you fan out a market-wide campaign in one second.

10× users is 10× trade pushes at the open and a fatter alert book. Still one send per event. The tick rate does not become the send rate.

---

## APIs

**Internal consume, not a public send API on the order path.**

Producers that already exist publish facts: `order.events`, deposit webhooks after the ledger commit, and the alert matcher. This service does not offer those teams a synchronous "send now and tell me."

**`POST /v1/alerts`**

Symbol, direction, price. Header: `Idempotency-Key`. Row `ACTIVE` in Postgres. Returned when the row commits. No push yet.

**`DELETE /v1/alerts/{id}`**

`ACTIVE → CANCELLED`.

**`GET /v1/notifications`**

The inbox. Postgres. Status `SENT` or `FAILED` is about the provider. The row exists either way so the in-app list still shows a trade confirm.

**`PUT /v1/users/me/notification-preferences`**

Channel toggles. The next send reads them. It does not recall a push already handed to FCM.

There is no `POST /notifications` that the app uses to text itself. OTP can be an internal event with the same dedupe key.

---

## Architecture

The fill is already committed. This service writes one row per channel and sends that row. A failed push does not roll the fill back.

```text
order.events                         already committed
  read preferences                   a channel that is off gets no row
  INSERT notifications               Postgres. One row per channel, status QUEUED
                                     unique (event_id, user_id, channel)
                                     100 ms stops here
  notification.trade                 marketing is a second topic, own workers

Worker
  UPDATE the same row SET SENDING WHERE QUEUED     SENDING is in-flight, stored on the row
  1 row → call the provider. The lock is released before the HTTP call.
  hard fail → backup for this channel only. Timeout stays on the same provider.
  success → same row SET SENT. Every provider failed → FAILED, then DLQ.

GET /v1/notifications                reads that same table

md.ticks → alerts in RAM
  UPDATE alerts SET TRIGGERED WHERE ACTIVE
  1 row → one event into the insert above. An alert does not place an order.
```

```mermaid
flowchart LR
  ORD[[order.events]] --> PREF[(preferences)]
  PREF --> PG[("Postgres notifications<br/>QUEUED, SENDING, SENT")]
  PG --> KT[[notification.trade]]
  KT --> W[Worker]
  W --> P[Provider]
  P --> PG
  GET[Inbox] --> PG
  MD[[md.ticks]] --> AL[(alerts)]
  AL -->|once| PG
```

`notifications` is sharded by `user_id`. Status moves `QUEUED → SENDING → SENT`. A second delivery of the same event inserts nothing. A worker that dies while `SENDING` retries the same provider and the same id.

---

## Data

| Store | What | Key |
|--|--|--|
| Postgres `notifications` | one row per channel attempt: event, user, channel, status, which provider we are on | Unique `(event_id, user_id, channel)`. Shard by **`user_id`** |
| Providers | ordered list per channel, config | Not a row per send |
| Postgres `preferences` | which channels are on | Read before the insert. Off → no row, or `SKIPPED` |
| Kafka | the event, then the notification id to a worker | After the row exists. Trade topic separate from marketing |
| Postgres `alerts` | symbol, direction, price, `ACTIVE` or `TRIGGERED` | The one-shot. Not the send dedupe |

`QUEUED` means not started. `SENDING` means in flight. `SENT` means done. A pod dying does not forget that, because it is a row.

---

## Consistency

- **Dedupe.** The unique key stops a second row. `SENT` stops a second send. `SENDING` stops a second pod from starting one.
- **Claim.** `UPDATE … WHERE status = QUEUED` returns 1 or 0. That is the lock. It is released before the HTTP call.
- **Fallback.** Next provider only after a definite error from this one. A timeout with no answer stays on the same provider and the same id.
- **Channels are independent.** Three rows. One can be `SENT` and another `SENDING`.
- **Push off.** That channel is not claimed. The others still send.
- **Fill versus push.** The order is already committed. `FAILED` does not unfill.

---

## Bottlenecks

| # | Where it breaks | What you do |
|--|--|--|
| 1 | A campaign filling the same queue as fill pushes | Separate topic. Trade workers do not read it |
| 2 | SMS quota | Push for trade confirms. SMS for OTP and users with no device token |
| 3 | Slow provider | The row is already `SENDING`. Other notifications proceed. This one retries or falls back |
| 4 | Two pods send the same push | They cannot. The `QUEUED → SENDING` update admits one |
| 5 | Alert scan on every tick | In-memory rules per symbol. A tick that misses the line writes nothing |

---

## Failures

| Failure | What happens |
|--|--|
| **Kafka delivers the fill twice** | Second insert hits the unique key. No second row |
| **Two workers take the same row** | One update gets 1 row. The other gets 0 and stops |
| **FCM returns a hard error** | Same push row tries the backup push vendor. SMS row is untouched |
| **FCM times out** | Stay on FCM. Retry the same notification id. Do not also call the backup |
| **Worker dies after FCM accepted, before `SENT`** | Row left `SENDING`. Sweeper calls FCM again with the same id. If FCM dedupes, one push. If it cannot, say that limit |
| **All providers for that channel fail** | `FAILED`, DLQ. Other channels still stand. Order still filled |
| **User turned push off** | No push row claimed. Inbox still has the event if you wrote it before the channel loop |
| **Price oscillating on the line** | Alert stays `TRIGGERED`. One notification event |

**Single points of failure**

- The user-shard primary. No claim without the row. Kafka retry inserts again and the unique key makes that safe.
- One provider. The next provider on that channel is the fallback. A dead SMS vendor does not stop push workers.

---

## Spike and scale

The open is a few thousand trade events a second, each becoming one or two channel rows.

- Inserts are the 100 ms path.
- Workers scale per channel. A stuck SMS pool does not occupy the push pool.
- A price gap that triggers many alerts creates many events once, then the same channel path.
- 10× users is more pods and more partitions. It is not a send call inside `POST /orders`.

---

## Drill-downs

**Why one row per channel?** So fallback and retries for SMS do not resend a push that already succeeded.

**Why is in-flight in the database?** Two pods, and a crash, must see that a send already started. A set inside one process cannot tell the other pod.

**When do we fall back?** Only a definite failure. A crash or a timeout retries the same provider with the same id.

**Is 100 ms the SMS?** No. It is the channel rows committed as `QUEUED`.

**Provider down.** That channel retries, then the next provider, then DLQ. The fill stays.

**Price alert on every tick.** `TRIGGERED` is once. Then it is a normal event on this path.

**Monitoring**

- p99 until `QUEUED`. That is the 100 ms number.
- Rows stuck in `SENDING`.
- Fallback count per channel. A spike means the primary provider is failing.
- DLQ depth per channel.
- Fills versus `SENT` push rows.

---

## One-pass script

1. An event becomes one Postgres row per channel. Unique `(event_id, user_id, channel)`.
2. A worker claims it with `QUEUED → SENDING`. That claim is the in-flight dedupe. The provider call happens after the commit.
3. Each channel has an ordered provider list. Definite failure tries the next provider. A timeout retries the same one. Success is `SENT`.
4. A failed channel does not resend the others. A failed push does not undo the order.
5. 100 ms ends at `QUEUED`. A price alert fires once, then uses this same send path.
