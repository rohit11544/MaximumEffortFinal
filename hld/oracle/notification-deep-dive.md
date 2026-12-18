# Notification service

The notification row is the source of truth. Kafka is published only after that row commits. A provider can still deliver twice, so the provider is called with the notification id.

OTP and a marketing burst are two topics. A few workers read only the OTP topic.

```mermaid
flowchart TB
  PROD[Producers: OTP, orders, marketing]
  API[Notification API]
  PG[(Postgres)]
  RELAY[Outbox relay]
  KC[[notify.critical]]
  KB[[notify.bulk]]
  WC[Critical workers]
  WB[Bulk workers]
  PROV[Twilio SMS, FCM push, SendGrid email]
  CB[Callback]
  REAP[Reaper]
  DLQ[[notify.dlq]]

  PROD -->|1 event_id, user_id, type| API
  API -->|2 one transaction: rows and outbox| PG
  API -->|3 accepted| PROD
  PG -->|4 unpublished outbox| RELAY
  RELAY -->|5 OTP and payment| KC
  RELAY -->|6 marketing| KB
  KC -->|7 reserved workers| WC
  KB -->|8 everyone else| WB
  WC -->|9 claim, then send| PROV
  WB -->|9 claim, then send| PROV
  PROV -->|10 later receipt| CB
  CB -->|11 same row| PG
  REAP -->|12 due, or lease expired| PG
  PG -->|13 new outbox row| RELAY
  REAP -->|14 attempts used up| DLQ
```

1. Auth, orders, and marketing call `POST /notifications` with `event_id`, `user_id`, a type, and the payload. The same `event_id` is how a retry of this request is recognized.
2. One transaction writes the notification rows and the outbox. Marketing writes one row per channel the user still has on, and a `SUPPRESSED` row for each opted-out channel with no outbox entry. OTP ignores preferences and writes its channel row anyway. The unique key is `(event_id, user_id, channel)`. A second insert of that key adds nothing.
3. The API returns after that commit. The 100 ms clock ends here. The SMS has not been sent yet.
4. The relay reads outbox rows whose `published_at` is empty, publishes them, then sets `published_at`. A crash after the commit and before the publish leaves the outbox row, and the next poll publishes it.
5. OTP and payment events go to `notify.critical`. Marketing goes to `notify.bulk`. The partition key is `user_id`, so one person's messages stay in order, and a campaign spreads across people.
6. Critical workers subscribe only to `notify.critical`. Bulk workers subscribe only to `notify.bulk`. A marketing backlog sits in the bulk topic. The critical workers never read it.
7. A worker claims one row, then calls the provider. The claim is the only place `attempts` increases.

```sql
UPDATE notifications
SET status = 'IN_FLIGHT',
    lease_until = now() + interval '2 minutes',
    attempts = attempts + 1
WHERE notification_id = ?
  AND status = 'PENDING'
  AND next_attempt_at <= now()
  AND attempts < max_attempts
```

Zero rows means another worker owns it, the backoff time has not arrived, or the attempts are used up. The provider call happens after this commit. SMS goes to Twilio, push to FCM, email to SendGrid. The provider is given `notification_id`, so a repeat call is the same send.

8. A definite rejection on that call, such as a 4xx, points this same row at the next provider for that channel, sets `PENDING`, and sets `next_attempt_at`. An invalid number, a hard bounce, or a dead device token sets `FAILED` and removes the token. A timeout leaves the row `IN_FLIGHT`. The worker extends `lease_until` while the call is still open.
9. A provider that answers "accepted" stores `provider_message_id` and returns. The row stays `IN_FLIGHT` until the receipt. The worker is free for the next record.
10. The callback loads the row by `provider_message_id`. Delivered sets `DELIVERED`, and the update matches only while the status is `IN_FLIGHT` or `SENT`. A soft failure sets `PENDING`, sets `next_attempt_at`, and writes a new outbox row. It does not add a notification row, and it does not add to `attempts`. The next claim is the next attempt.
11. The reaper is a timer. It is the sweeper, and it is the repairer. Those are three names for this one poller. It does not call Twilio.

| What it finds | What it writes |
|---|---|
| `IN_FLIGHT` and `lease_until` has passed, attempts remain, `expire_at` is still ahead | Same provider, `PENDING`, `next_attempt_at`, a new outbox row. The attempt was already counted at the claim |
| `PENDING` and `next_attempt_at` has arrived, and no unpublished outbox row exists | A new outbox row, so the relay publishes again |
| `attempts >= max_attempts`, or `expire_at` has passed | `FAILED`, and a copy on `notify.dlq` |

The first of the callback and the reaper to update an `IN_FLIGHT` row wins. The other matches zero rows.

`next_attempt_at` is `now()` plus `2 ^ attempts` seconds, plus a small random gap, so a failed batch does not all wake on the same second. After the first claim the wait is about 2 seconds, then about 4, then about 8. OTP sets `expire_at` about 5 minutes out. Marketing sets it out to a day. The inbox reads this same table, including a row whose push never arrived.

## Outbox, relay, reaper

The outbox is a row in the same transaction as the notification. It is the note that says this notification still needs to be published. If that transaction rolls back, Kafka never hears about it. If the process dies after the commit, the notification and the note are both on disk.

The relay is the publisher for that note. It polls unpublished outbox rows, writes Kafka, and fills `published_at`. It does not decide retries. It does not look at leases.

The reaper is the timer that looks at the notification table. A crashed worker stops extending `lease_until`, and the reaper sees the expired lease. A callback that never arrives is the same expired lease. A row waiting for its backoff becomes due when `next_attempt_at` arrives. In every one of those cases the reaper writes a new outbox row, and the relay publishes it. The reaper is also the piece that stops: when the attempts are used or `expire_at` has passed, it sets `FAILED` and does not write an outbox row.

A worker that is blocked inside the provider call cannot read the next Kafka record. The claim, the provider call, and the status write are the whole record. Waiting for the callback happens on `lease_until`, after the worker has already moved on.

## OTP ahead of marketing

Two topics. `notify.critical` carries OTP and payment. `notify.bulk` carries marketing. Each topic has its own consumer group. A few workers subscribe only to `notify.critical`, so a full bulk topic leaves them idle and ready.

A second consumer group on `notify.bulk` still receives the marketing records. It does not reserve capacity for OTP. The split is the topic, and the reserved workers are the ones that never subscribe to the bulk topic.

Inside one topic, one consumer group handles every channel. The worker reads the channel on the row and calls Twilio, FCM, or SendGrid. A group per channel on that same topic would read the other channels as well, and skip them.

## Schema

```text
notifications(
  notification_id,
  event_id,
  user_id,
  channel,              -- sms, push, email
  status,               -- PENDING, IN_FLIGHT, SENT, DELIVERED, SUPPRESSED, FAILED
  provider,             -- twilio, fcm, sendgrid
  provider_message_id,
  attempts,
  max_attempts,
  next_attempt_at,      -- the row may be claimed only after this time
  lease_until,          -- IN_FLIGHT owner, or the deadline for the receipt
  expire_at,            -- give up even if attempts remain
  payload
)
unique (event_id, user_id, channel)

outbox(
  outbox_id,
  notification_id,
  topic,                -- notify.critical or notify.bulk
  published_at
)

preferences(user_id, channel, opted_out)
device_tokens(user_id, token)
```

```sql
CREATE INDEX idx_due ON notifications (next_attempt_at)
  WHERE status = 'PENDING';

CREATE INDEX idx_lease ON notifications (lease_until)
  WHERE status = 'IN_FLIGHT';
```

Status moves `PENDING → IN_FLIGHT → SENT → DELIVERED`. A soft failure returns the row to `PENDING` with a later `next_attempt_at`. A hard failure, or a used-up attempt count, or a passed `expire_at`, sets `FAILED`. An opted-out marketing channel is `SUPPRESSED` and never enters the outbox.

## What this keeps from the other write-up

The two topics, the claim before the provider call, `next_attempt_at` with backoff, the lease, the callback as a later receipt, a hard failure deleting a dead token, and the reserved workers on the critical topic are the same design.

The dedup is the unique key. Redis holds the bulk per-user throttle. A key written before the transaction can remember an OTP whose commit never landed, and the next hour would drop it.

About 10 million daily users and about 5 notifications each is about 50 million a day. That is about 600 a second on average and about 3,000 a second at the peak. One primary holds the notification rows at that rate. The partition count on each topic starts small and grows when one partition's consumers fall behind.
