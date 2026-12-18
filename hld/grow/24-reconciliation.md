# 24 — Reconciliation

Question 11 and question 20 record what we believe. The bank and the exchange send files that say what they believe. Reconciliation is the batch that matches those lines and repairs only the case we already know how to post. Everything else waits in an exception queue.

A missed deposit webhook is repaired by posting the same credit, with the provider payment id as the key. An amount that does not match is never "fixed" by editing a leg. A sell moves to available only when the settlement file names that fill.

**10-min board:** three books → match on ids → auto-repair only a missing deposit → everything else is an exception → running the file twice posts nothing new.

---

## Functional

- Take the PSP or bank statement and the exchange trade and settlement files.
- Match each external line to a journal entry.
- Show matched, missing on our side, missing on their side, and amount mismatches.
- Credit a deposit that the bank has and we do not, once.
- Leave amount mismatches and unknown fills for a person.
- Move unsettled sell proceeds to available only for fills the settlement file confirms.

Out of scope: the webhook itself (question 7), the journal shape (question 20), the bucket rules (question 11). This job is how those stay honest after the fact.

## Non-functional

| | Choice |
|--|--|
| When | A batch. Not on the order path |
| Match key | Provider payment id, our payout id, or the exchange fill id. Not the amount alone |
| Auto-repair | One case: they have a deposit, we have no journal entry. Post question 20's deposit pair with that provider id |
| Amount mismatch | Exception. No new legs, no edited legs |
| Same file twice | Unique checksum, and the post uses the same idempotency key as the webhook |
| Grace | A line younger than the expected delay stays `TIMING`, not an exception |

CAP: **a repair is a normal journal post, so it is CP.** The match report can be computed again from the file and the journal. The file in object storage is the evidence. The exception queue is Postgres.

---

## Back-of-envelope

| Input | Number | Why |
|--|--|--|
| Deposit and payout lines | **Hundreds of thousands a day** on a heavy day | Question 11's payment volume, plus the bank's view of them |
| Fills | Question 3's day | One settlement line per fill that is due |
| File arrival | Once or a few times a day per source | The open does not wait on this job |
| Match | One lookup per line on an indexed id | The batch is I/O, not a new hot key |
| Exceptions | Should be a small fraction | A spike is the page, not the steady design |

10× users is 10× lines in the file. The match is still one id at a time. It is not a join of the whole journal against the whole file in one transaction.

---

## APIs

This is an internal job and an ops screen.

**`POST /v1/recon/files`** — the drop. Stores the file, checksum, source, and business date. The same checksum returns the existing run.

**`GET /v1/recon/runs/{id}`** — counts of matched, missing internal, missing external, amount mismatch, timing.

**`GET /v1/recon/exceptions`** — the rows a person has to clear. Clearing a deposit exception means posting the known credit, or marking it investigated. It does not mean typing a new balance.

---

## Architecture

```text
File lands
  object storage, checksum
  insert recon_files unique (source, business_date, checksum)
  same file → stop

Parse
  one recon_items row per line
  unique (source, external_id)
  a repeated line inside the file does not become two items

Match each item
  deposits: external_id = provider payment id
  payouts: external_id = our payout id
  trades: external_id = exchange fill id

  found, same amount, already posted → MATCHED
  found, different amount → AMOUNT_MISMATCH
    no journal write
  not found, and the line is a deposit the bank settled → MISSING_INTERNAL
    post the deposit pair from question 20
    idempotency key = provider payment id
    the webhook racing us inserts the same key and one of them wins
  not found, and the line is a payout or a fill → MISSING_INTERNAL exception
    do not invent a trade or send money back automatically
  we have a journal entry the file does not, and it is older than the grace → MISSING_EXTERNAL
    deposit we credited with no bank line: exception. Do not reverse it in the job
    payout still inside the bank's delay: TIMING
    fill past settlement date with no settlement line: exception
    do not move that fill to available

Settlement file, happy path
  fill id exists, bucket is unsettled, amount matches
  post question 20's T+1 pair
  unique on the fill id
  a second run of the file inserts nothing

Grace
  a deposit webhook can be minutes behind the file, or the file behind the webhook
  younger than the source's usual delay → TIMING, check again next run
  older → the exception classes above
```

```mermaid
flowchart LR
  FILE[Bank and exchange files] --> S3[(Object storage)]
  S3 --> JOB[Match job]
  JOB --> PG[(Postgres items and exceptions)]
  JOB --> LEDGER[(Journal question 20)]
  OPS[Ops] --> PG
```

The journal stays the book. The file is evidence. Object storage keeps the file we matched. Postgres keeps the result of the match. The only write into the journal from this job is a post we already defined: a deposit credit, or a T+1 move, both idempotent.

---

## Data

| Store | What | Key |
|--|--|--|
| Object storage | The original file | Checksum |
| Postgres `recon_files` | source, business date, checksum, counts | Unique checksum |
| Postgres `recon_items` | external id, amount, status | Unique `(source, external_id)` |
| Postgres `journal` | the other side of the match | Provider payment id, payout id, or fill id, from question 20 |

```text
MATCHED            both sides, same amount
MISSING_INTERNAL   they have it, we do not
MISSING_EXTERNAL   we have it, they do not
AMOUNT_MISMATCH    both sides, different amount
TIMING             too young to call
```

---

## What to say if this is the whole question

**Missed webhook.** The bank file has provider payment id `p9` for ₹10,000. No journal entry. Post the deposit pair with key `p9`. If the webhook arrives while the job is posting, the unique key makes one credit. This is the repair question 11 already allowed. The file is just the thing that noticed.

**Amount mismatch.** The file says ₹10,000 and the journal says ₹9,000 for the same id. Leave both. An edited leg would destroy the statement. A person decides whether a second entry is justified. The job does not decide the amount.

**We credited, the bank has no line.** This is the dangerous direction. Do not auto-reverse. It may be a file that is not final, or a real bug. It becomes `MISSING_EXTERNAL` after the grace window. Withdrawable cash is not silently reduced by a batch.

**Exchange file.** A fill we have as unsettled, same qty and price, gets the T+1 pair once. A fill id we have never seen goes to exceptions. We do not create a trade from a settlement line. A fill we have that never appears in the file stays unsettled, and after settlement date it is an exception. Available cash does not increase on our fill alone.

**Run the file twice.** The checksum short-circuits the same blob. A regenerated file with the same external ids hits the unique item key and the same journal keys. Counts stay the same.

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **Webhook lost, file has the deposit** | The credit appears when the job runs | One post, provider payment id |
| **Webhook and file race** | One credit | Unique key |
| **Amounts differ** | Nothing changes | Exception |
| **Payout in the journal, not yet at the bank** | Still pending | `TIMING` until the grace passes |
| **Payout marked sent, bank later has no trace, grace over** | Cash not auto-returned | Exception. A person posts a reversal if it is really failed |
| **Settlement line for a known fill** | Unsettled moves to available | T+1 pair, once per fill id |
| **Settlement line we cannot find** | No new position | Exception |
| **Same file uploaded again** | No second credit | Checksum and external id |

---

## One-pass script

1. Three books: our journal, the bank or PSP file, and the exchange file. Match on provider payment id, payout id, or fill id.
2. The only automatic repair is a deposit they have and we do not. It uses the same journal post and the same key as the webhook.
3. An amount mismatch, a credit we cannot see at the bank, and a fill we never recorded wait for a person. The job does not edit a posted leg.
4. A sell becomes withdrawable when the settlement line for that fill matches. A second copy of the file does not move it again.
5. Lines younger than the usual delay stay in timing. Older unmatched lines are the alert.
