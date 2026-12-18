# 23 — KYC and onboarding

Opening an account is a state machine that waits on other companies. We store the application, then a worker calls the vendor. The user can trade only after our row says `VERIFIED`. A slow vendor delays the screen. It does not leave the decision in Kafka.

The money rules apply here. A timeout is the same attempt. A definite rejection is a new attempt only after the user changes something. Documents sit in object storage. The row stores the key and the status.

**10-min board:** save the application → one vendor attempt → poll when the answer is unknown → `VERIFIED` on the user row is what the order path reads.

---

## Functional

- Collect PAN, a proof of address, a selfie, and a bank account.
- Submit once. A retry returns the same application.
- Show the state: submitted, with the vendor, needs a fix, in review, verified, rejected.
- A definite vendor rejection tells the user what to fix. A timeout keeps the same attempt.
- A human can approve or reject a case the vendor will not decide.
- Verified users can place an order. Everyone else cannot.

Out of scope: the vendor's model, the brokerage plan, funding the account (question 11). This stops at a verified user row.

## Non-functional

| | Choice |
|--|--|
| Truth | Postgres. One active application per user |
| Vendor call | After the commit. The HTTP response to the user is the state, not the vendor's decision |
| Unknown vendor result | Stay `VENDOR_IN_PROGRESS`. Poll with the same vendor request id |
| Definite rejection | `NEEDS_INFO` or `REJECTED`. Do not call the vendor again with the same payload |
| Trade gate | `users.kyc_status = VERIFIED`, written in the same transaction as the transition |
| Documents | Object storage, via a pre-signed upload. The database stores the object key |

CAP: **the application row is CP.** A replica must not be where we decide `VERIFIED`. Search or a CRM copy of the status can lag. The order check cannot.

---

## Back-of-envelope

| Input | Number | Why |
|--|--|--|
| New applications | **Tens of thousands a day**, bursts on a campaign | Not the market-open order rate |
| Vendor latency | **Seconds to minutes**, sometimes hours for review | The user request does not wait for this |
| Documents | A few images per user, a few MB | Object storage. Not a column |
| Poll | Applications still `VENDOR_IN_PROGRESS` past a few minutes | The same id. A small query |
| Order check | One column on the user row | Question 3 reads it on the way in. No call to the vendor |

10× signups adds workers and vendor quota. It does not add a second status for the same user.

---

## APIs

**`POST /v1/kyc/applications`**

Header: `Idempotency-Key`. Body: PAN and the document keys, after the uploads have landed.

```text
202 { applicationId, status: SUBMITTED }
```

The same key returns the same application. A second active application for that user is a conflict.

**`GET /v1/kyc/applications/{id}`**

The state the row holds. The client polls this. A loading spinner is not a verification.

**`POST /v1/kyc/applications/{id}/resubmit`**

Only from `NEEDS_INFO`. New documents, same application, a new vendor attempt id. `REJECTED` does not resume.

Internal: vendor webhook, the poller, and the review tool that moves `REVIEW` to `VERIFIED` or `REJECTED`.

---

## Architecture

```text
Upload
  pre-signed PUT to object storage
  the image never goes through the API body

POST /applications
  insert SUBMITTED, unique (user_id) among active rows, unique idempotency key
  outbox kyc.submitted
  202

Worker
  UPDATE status = VENDOR_IN_PROGRESS
    WHERE id = ? AND status = SUBMITTED
  store vendor_request_id
  call the vendor with that id
  timeout or 5xx → leave VENDOR_IN_PROGRESS
    poll later with the same vendor_request_id
    do not open a second vendor case
  definite reject → NEEDS_INFO or REJECTED
  definite accept → the verify transaction below
  vendor says "human" → REVIEW

Webhook
  UPDATE … WHERE status = VENDOR_IN_PROGRESS AND vendor_request_id = ?
  0 rows → already terminal, or unknown id. Store the body. Do not invent a user

Verify, one transaction
  application VERIFIED
  users.kyc_status = VERIFIED
  outbox for the welcome notification (question 6)

Order path (question 3)
  read users.kyc_status
  anything else → reject the order
  do not read the Kafka topic to decide this
```

```mermaid
flowchart LR
  APP[App] --> API[KYC API]
  APP -->|pre-signed PUT| S3[(Object storage)]
  API --> PG[(Postgres application and user)]
  PG --> OB[Outbox]
  OB --> K[[kyc.submitted]]
  K --> W[Vendor worker]
  W --> V[Vendor]
  V --> W
  W --> PG
  ORD[Question 3] --> PG
```

Postgres is the state. Object storage is the images. Kafka starts the worker after the commit and carries the "you are verified" notification. The vendor is called with an id we stored first. Question 3 reads the user row.

---

## Data

| Store | What | Key |
|--|--|--|
| Postgres `kyc_applications` | user, status, idempotency key, `vendor_request_id`, reason | One active row per user. Unique vendor request id |
| Postgres `users` | `kyc_status` | The column question 3 checks |
| Object storage | PAN image, address proof, selfie | Key on the application. Not the bytes in the row |
| Kafka `kyc.submitted` | application id | After `SUBMITTED` |

```text
SUBMITTED → VENDOR_IN_PROGRESS → VERIFIED
                │
                ├─ definite fixable problem → NEEDS_INFO → resubmit → VENDOR_IN_PROGRESS
                ├─ definite terminal → REJECTED
                └─ vendor will not decide → REVIEW → VERIFIED or REJECTED
```

`VENDOR_IN_PROGRESS` is the unknown. It is the same idea as a payment that has not come back yet.

---

## What to say if this is the whole question

**Retry.** The worker crashed after the vendor accepted and before we committed `VERIFIED`. The poll uses `vendor_request_id`, learns it was accepted, and runs the verify transaction once. A second webhook updates zero rows.

**Definite no.** Wrong PAN, or the face does not match. Status `NEEDS_INFO` with a reason. The same payload is not sent again. Resubmit stores a new vendor request id and goes back to `VENDOR_IN_PROGRESS`.

**Two devices submit.** One idempotency key, one active row. The other request gets the existing application.

**Someone places an order during review.** `kyc_status` is not `VERIFIED`. Question 3 rejects it. A notification consumer being behind cannot create a window where Kafka says verified and the row does not, because the row is written first and the message is the outbox.

**Documents.** Pre-signed upload, same shape as a small question 18. The vendor worker reads the object. The API log does not contain the image or the full id number beyond what the vendor call needs.

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **Double tap submit** | One application | Idempotency key and one active row |
| **Vendor timeout** | Still in progress | Same `vendor_request_id`, poll |
| **Vendor rejects the PAN** | Fix and resubmit | `NEEDS_INFO`. No automatic retry |
| **Webhook twice** | Stays verified | The second update matches 0 rows |
| **Webhook for an unknown id** | Nothing | Stored, not applied |
| **Worker dies after the vendor said yes** | Verified once the poll runs | Verify transaction is idempotent on the application id |
| **Order before verification** | Order rejected | User row is not `VERIFIED` |

---

## One-pass script

1. The application row is committed as `SUBMITTED` before any vendor is called. The user gets that state immediately.
2. One vendor request id. A timeout polls that id. A definite rejection waits for the user. We do not open a second case to see if the first one would have worked.
3. `VERIFIED` is the application and the user row in one transaction. Question 3 reads the user row and does not read Kafka.
4. Documents are objects. The row holds the key.
5. A human review is just the state `REVIEW`. The same transaction is how they approve.
