# 9 — SIP engine

A SIP is a standing instruction: on this date every month, debit this amount and buy units of this mutual fund at that day's NAV. The user does not tap buy each time. The failure that matters is **charging twice**, or **charging once and never allotting units**.

Equity orders are question 3. A mutual-fund allotment is slower and the price is a NAV, not a tick. The portfolio screen is question 2: units show up only after allotment, not when the bank debit starts.

**60-min board:** requirements → numbers → diagram → debit versus allotment → pause on the due date → 10× and alerts.

---

## Functional

- Create a SIP: scheme, amount, day of month, mandate. It is `ACTIVE` until the user pauses or cancels.
- On the due date, debit the mandate once for that cycle. A failed debit retries on the next business days, up to a small cap (example: 3).
- After a successful debit, allot units at the **applicable NAV**. That NAV may not exist yet on the morning of the debit.
- Pause, resume, change amount, cancel. A change applies to cycles **not yet sent** to the bank.
- One mandate may back several SIPs. A day's presentations for that mandate cannot exceed its max amount.
- The user sees each cycle: scheduled, debit failed, money taken, units allotted.

Out of scope: the UPI app the user used to sign the mandate, the exchange tick pipe, intraday square-off. Adding money for a stock order is question 11. This debit is a mandate presentation, not a wallet top-up.

## Non-functional

| | Choice |
|--|--|
| Money | A cycle has one debit. The provider reference is stored **before** a retry is allowed to present again. |
| Units | Allotment is idempotent on the installment id. A second NAV file does not double units. |
| Debit without units | Money taken and allotment failed is a **stuck** cycle, not a reason to debit again. Retry the allotment, or refund. |
| Latency | The user does not wait on the bank inside `POST /sip`. The debit batch runs on the due date. Allotment can be hours later, after NAV publication. |
| Durability | SIP, mandate, and installment rows are Postgres. Kafka only fans the batch out to workers. |

CAP: **CP for the debit and the units.** A late allotment is normal. A second debit for the same cycle is not.

---

## Back-of-envelope

| Input | Number | Why |
|--|--|--|
| Registered users | 10M | Same scale |
| Active SIPs | **~20M** | Several per user is normal |
| Due on a peak date (1st, 5th, 10th) | **~2M** | Dates are not uniform. Design the peak, not the average day |
| Average day | **~700k** | 20M / ~30 |
| Debit attempts | Peak date plus retries | Retries add a few hundred thousand, not another 20M |
| Row size | Installment ~500 B | 2M rows on a peak day is about **1 GB**. The book of 20M SIP rows is small |
| Provider rate | **Far below 2M at once** | The bank or UPI autopay rail is the limit. A few thousand presentations/s is already a lot |

The database can insert 2M installment rows. The rail cannot debit 2M accounts in a minute. The design is a **durable queue of due cycles** drained at the provider's rate. Kafka is that queue. Postgres is the record of what was already presented.

10× SIPs is 10× the peak date, still drained by more workers up to the rail's cap, with the rest staying `SCHEDULED` until the provider accepts them. It is not 10× NAV math.

---

## APIs

**`POST /v1/sips`**

Body: scheme, amount, day of month, `mandateId`. Header: `Idempotency-Key`.

```text
202 { sipId, status: ACTIVE }
```

The first cycle is not debited inside this request. It is due on the next matching date.

**`POST /v1/sips/{id}/pause`**, **`POST /v1/sips/{id}/resume`**, **`PATCH` amount**, **`DELETE`**

Pause and cancel flip the SIP row. They do not call the bank if today's installment has not been submitted. Amount change stores the new amount for the **next** cycle.

**`GET /v1/sips`** and **`GET /v1/sips/{id}/installments`**

Postgres. Status of the SIP and of each cycle, including failure reason and units once allotted.

Internal:

- A scheduler materialises due rows.
- Workers call the mandate provider.
- The provider webhook and the NAV file advance the installment. The user's GET never calls the bank.

---

## Architecture

```text
Night before / early morning
  Scheduler, per user shard
    ACTIVE sips whose day-of-month is today (business day rules)
    insert installment (sip_id, cycle_date) UNIQUE
    status SCHEDULED
    if SIP is PAUSED → SKIPPED, no debit

Kafka sip.due     key = mandate_id
  so two SIPs on one mandate are debited in order, and the cap is checked in that order

Debit worker
  if mandate remaining today < amount → FAILED, reason CAP
  else status SCHEDULED → DEBIT_SUBMITTED with a provider idempotency key
  call the mandate rail

Webhook (the money truth)
  same provider debit id twice → no second transition
  success → DEBITED
  failure → DEBIT_FAILED, retry row for the next business day if attempts < 3

Allotment
  applicable NAV date from the cut-off
  if that NAV is not in yet → stay DEBITED, do not invent units
  when NAV arrives: units = amount / nav
  one transaction: installment ALLOTTED, holding units increased (question 2), unique installment id
```

```mermaid
flowchart LR
  SCH[Scheduler] --> PG[(Postgres SIP plus installment)]
  PG --> K[[sip.due]]
  K --> W[Debit worker]
  W --> BANK[Mandate rail]
  BANK --> WH[Webhook]
  WH --> PG
  NAV[NAV file] --> AL[Allotment]
  AL --> PG
  AL --> H[Holdings]
```

**Cut-off, said simply**

Equity-fund orders that reach the registrar before the cut-off (example **15:00**) take **that** business day's NAV. After the cut-off, the next business day's NAV. The installment stores `nav_date` when it is submitted for allotment. Units are filled only when the NAV for **that date** is published. A debit at 11:00 can sit `DEBITED` until evening.

**Pause on the due date**

- Installment still `SCHEDULED`: mark `SKIPPED`. The worker sees the status and does not present.
- Already `DEBIT_SUBMITTED`: the bank has the request. Pause applies from the **next** cycle. This cycle completes or fails on the webhook. You cannot un-present by flipping a flag.

---

## Data

| Store | What | Key |
|--|--|--|
| Postgres `sips` | user, scheme, amount, day of month, status, `mandate_id` | Shard **`user_id`** |
| Postgres `mandates` | max amount, status `ACTIVE` | Same user shard |
| Postgres `installments` | cycle date, status, provider debit id, attempts, `nav_date`, nav, units | Unique `(sip_id, cycle_date)`. Unique provider debit id once set |
| Postgres `nav` | scheme, date, value | One row per scheme per day. Question 2 reads the same value |
| Kafka `sip.due` | installment id to present | After the installment row exists |

```text
SCHEDULED → DEBIT_SUBMITTED → DEBITED → ALLOTTED
    │              │               │
    │              │               └─ allotment impossible → REFUND_PENDING → REFUNDED
    │              └─ webhook fail → DEBIT_FAILED → next cycle retry or STOPPED
    └─ pause before send → SKIPPED
```

Holdings gain units only in the `ALLOTTED` transaction. Question 2's pending line is the installment in `DEBITED`, with quantity 0.

---

## Consistency

- **One cycle, one row.** Unique `(sip_id, cycle_date)`. The scheduler can run twice. The second insert conflicts and stops.
- **One presentation.** Status moves to `DEBIT_SUBMITTED` with the provider idempotency key **in the same transaction that decides to call**. A crashed worker retries the **same** key. The rail returns the same debit. A new key would be a second pull.
- **Webhook twice.** Update only if the installment is still `DEBIT_SUBMITTED` and the provider id matches. The second delivery affects 0 rows.
- **Debit succeeds, allotment fails.** Status stays `DEBITED`. No retry of the debit. Replay the allotment. If the registrar rejects the order for good, refund that debit id once. Unique refund id.
- **NAV file twice.** The allotment update is `WHERE status = DEBITED`. The second file matches 0 rows. Units are not added again.
- **NAV missing.** Do not divide by yesterday's NAV and relabel it as today. Leave `DEBITED` and show "allotment pending."
- **One mandate, many SIPs.** Workers for that `mandate_id` are ordered. Before each present, sum of today's already-submitted amounts for the mandate plus this amount must be ≤ max. The check and the `DEBIT_SUBMITTED` write are one transaction. Two SIPs cannot both pass a stale "cap is free" read.
- **Modify amount.** The in-flight installment keeps the old amount. The SIP row's new amount is what the **next** `(sip_id, cycle_date)` inserts.

---

## Bottlenecks

| # | Where it breaks | What you do |
|--|--|--|
| 1 | The mandate rail, not Postgres | Keep cycles `SCHEDULED` and drain `sip.due` at the provider's allowed rate. More API pods do not make the bank faster |
| 2 | The 1st and the 10th | Pre-create installment rows overnight so the morning is a drain, not an insert storm plus a debit storm |
| 3 | A hot mandate with many SIPs | Partition key `mandate_id`. The cap transaction is per mandate, so one mandate's SIPs are serial. Different mandates run in parallel |
| 4 | NAV file for thousands of schemes | Write `nav` rows, then allot `DEBITED` installments for that scheme and `nav_date` in batches per user shard. Do not allot inside the HTTP request that uploaded the file |
| 5 | Webhook burst after a big debit window | Webhook handler is a single-row conditional update. Scale the handlers. The work per call is one installment |

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **Insufficient balance** | Cycle failed, SIP still active | `DEBIT_FAILED`. Retry next business day up to 3. Then stop retrying and show the failure. Do not create a second installment for the same `cycle_date` |
| **Same cycle picked twice** | One debit | Unique `(sip_id, cycle_date)` |
| **Worker dies after the bank accepted** | Pending, then debited | Retry uses the same provider key. Webhook moves `DEBIT_SUBMITTED → DEBITED` |
| **Webhook never arrives** | Stuck submitted | Reconcile by provider key. Do not present a new debit for that cycle |
| **Debited, registrar down** | Money taken, units not yet there | Stay `DEBITED`. Retry allotment. Alert on age |
| **Debited, registrar rejects** | Refund | One refund for that debit id. Status `REFUNDED`. SIP stays active for next month |
| **NAV late** | "Allotment pending", no units | Holdings unchanged until the NAV row exists |
| **Pause at 8:00, debit job at 8:05, still `SCHEDULED`** | Skipped | Status `SKIPPED` |
| **Pause after `DEBIT_SUBMITTED`** | This month still completes | Pause bit on the SIP applies to the next cycle |
| **Allotment file replayed** | Units unchanged | `WHERE status = DEBITED` already moved on |
| **Two SIPs, one mandate, together over the cap** | First presents, second fails `CAP` | Ordered by `mandate_id`, cap in the same transaction as submit |

**Single points of failure**

- The user-shard primary for that user's SIPs. Do not debit from a replica read that then fails to commit the installment.
- The provider. Multi-provider is a later hook. Today one rail, idempotent presents, reconcile when the webhook is missing.

---

## Spike and scale

The spike is the **calendar**, not 9:15.

- Overnight: materialise the peak date's installment rows. Morning: publish ids to `sip.due` in a smooth rate, not 2M messages in one second if the rail cannot take them.
- Workers scale with the rail's quota. Backlog age on `sip.due` is the number to watch. A growing age means debits will miss the NAV cut-off and slip to the next day's NAV. That is allowed only if the product says so. If the cut-off is a promise, start the drain early enough.
- NAV evening: batched allotment per scheme. Holdings updates are the question 2 path, one user at a time, idempotent on installment id.

**10× SIPs:** more shards, a longer drain, the same state machine. The rail cap is still the ceiling. **100×** does not allot inside the debit webhook. Debit and NAV stay two steps so a slow registrar cannot cause a second pull.

---

## Drill-downs

**Debit succeeds, allotment fails.** The cycle is `DEBITED`. Replay allotment. Refund only if allotment is permanently rejected. A retry of the **debit** is the bug.

**Same installment retried twice.** Same `(sip_id, cycle_date)`, same provider idempotency key. The second present is the same debit. The second webhook changes 0 rows.

**User pauses on debit day.** If the row is still `SCHEDULED`, skip it. If the bank already has it, this cycle finishes and pause starts next month.

**NAV not published yet.** No units, no fake price. `DEBITED` until `nav(scheme, nav_date)` exists. Then `units = amount / nav` once.

**One mandate, many SIPs.** Serial per mandate. Cap checked in the submit transaction. The second SIP fails cleanly instead of over-presenting.

**Why Kafka if Postgres already has the rows?** So the drain rate is independent of the scheduler, and a worker crash retries from the topic **after** the installment row exists. The topic is not the source of truth. A message without a row is ignored. A row without a message is republished by a sweeper that looks for `SCHEDULED` past its time.

**Why not debit inside the scheduler thread?** A slow bank would stall the scan, and a timeout would tempt a second call without a stored idempotency key.

**Monitoring**

- Due rows still `SCHEDULED` after the drain window should have finished.
- `DEBIT_SUBMITTED` older than the provider's usual ack time.
- `DEBITED` not `ALLOTTED` after NAV for that date is in the table. That is money without units.
- Double-allotment attempts (update matched 0 because already allotted). A spike means a file is being applied twice. The guard holds. The spike is still a page.
- Mandate cap rejects, by day. A spike means too many SIPs were allowed onto one mandate.

---

## One-pass script

1. SIP is a row plus a monthly cycle. Peak dates are about 2M debits. The bank rail is the limit, not Postgres.
2. Materialise `(sip_id, cycle_date)` first. Present once, with a provider key stored before the call. Kafka only drains.
3. Webhook moves the cycle to `DEBITED`. NAV later writes units once. A second file or a second webhook does nothing.
4. Debit without units retries **allotment** or refunds. It does not debit again. Pause skips a cycle only if it has not been submitted.
5. Several SIPs on one mandate share a cap, enforced in the submit transaction.
6. Alerts: scheduled-but-not-sent, submitted-without-webhook, debited-without-units after NAV is in.
