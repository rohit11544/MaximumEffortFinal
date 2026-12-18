# Job scheduler

The job row is the source of truth. The queue message is only a hint.

```mermaid
flowchart LR
  C[Client] -->|1 create, Idempotency-Key| API[Scheduler API]
  API -->|2 jobs, job_deps| PG[(Postgres)]
  API -->|3 job_id| C
  DISP[Dispatcher] -->|4 PENDING to QUEUED| PG
  DISP -->|5 push job_id| Q[[Ready queue]]
  Q --> W[Worker]
  W -->|6 claim QUEUED to RUNNING| PG
  W -->|7 heartbeat every 10s| PG
  W -->|8 SUCCEEDED, pending_deps--| PG
  REAP[Reaper] -->|9 stuck QUEUED or expired lease| PG
```

1. Create inserts the job and its dependency rows in one transaction. The same idempotency key returns that `job_id`. No parents: `PENDING`. Has parents: `BLOCKED`, with `pending_deps` set. Dependencies are a DAG. Before the insert, a topological sort of those jobs detects a cycle. A cycle rejects the whole request with a cyclic-dependency error, and nothing is created.
2. The dispatcher marks a batch of due jobs `QUEUED`, then pushes those ids onto a normal queue.

```sql
UPDATE jobs SET status='QUEUED', dispatched_at=now()
WHERE job_id IN (
  SELECT job_id FROM jobs
  WHERE status='PENDING' AND run_at <= now()
  ORDER BY run_at LIMIT 500 FOR UPDATE SKIP LOCKED)
RETURNING job_id;          -- then push these ids to the queue
```

3. The worker owns the job only if the update changes 1 row: `QUEUED` becomes `RUNNING`, with `lease_expires_at` about 30 seconds ahead. Each heartbeat, every 10 seconds, sets that lease to 30 seconds from now.
4. Success is one transaction for this attempt: `RUNNING` to `SUCCEEDED`, and `pending_deps` decremented on each child. The child moves `BLOCKED` to `PENDING` only when the count hits 0. A late zombie updates 0 rows. The work can run twice, so whatever it calls uses `job_id` as the idempotency key.
5. The reaper puts a `RUNNING` row with an expired lease back to `PENDING` with backoff, or to `FAILED` after `max_attempts`. If the dispatcher dies after marking `QUEUED` and before the push, the job would sit there: `QUEUED` with `dispatched_at` older than 60 seconds goes back to `PENDING`. The dispatcher then hints it again.

`jobs(job_id, status, run_at, attempt, max_attempts, worker_id, lease_expires_at, dispatched_at, pending_deps, payload)`, `job_deps(parent_id, child_id)`. Status moves `BLOCKED → PENDING → QUEUED → RUNNING → SUCCEEDED`, or back to `PENDING`, or `FAILED` or `CANCELED`.

## Due-job lookup

```sql
CREATE INDEX idx_due ON jobs (run_at) WHERE status = 'PENDING';

SELECT job_id FROM jobs
WHERE status='PENDING' AND run_at <= now()
ORDER BY run_at LIMIT 500 FOR UPDATE SKIP LOCKED;
```

Only `PENDING` rows are in the index. `BLOCKED`, `RUNNING`, `SUCCEEDED`, and future-dated rows stay out of it. The scan starts at the smallest `run_at` and stops after 500 rows. Each poll reads roughly what is due, usually a few hundred rows.

Three things to say if they push on scale:

1. Far-future jobs stay in Postgres. About every 30 seconds, load jobs due in the next 60 seconds into an in-memory timing wheel or a Redis ZSET scored by `run_at`. That structure fires each job at its second onto the ready queue. Second-level timing comes from memory. Postgres remains the source of truth for recovery.
2. One dispatcher owns a shard, `hash(job_id)`, so dispatchers do not compete. 10M jobs/day is about 115 jobs/s on average, and a 50× spike is about 6k/s. One indexed shard serves that. At 1B jobs/day, about 32 shards, each a few thousand due jobs per second.
3. Archive `SUCCEEDED` and `CANCELED` so the hot table is only active jobs. A stampede at `12:00:00` is spread by jitter on `run_at`, with a bigger `LIMIT` and several workers claiming batches.
