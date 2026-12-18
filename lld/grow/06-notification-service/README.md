# 06 — Notification service

**Source:** Grow official syllabus + [LC 2159197](https://leetcode.com/discuss/post/2159197/groww-sde-2-bangalore-offer-by-anonymous-1rle/)

## MVP

- Channels: Push, Email, SMS (`NotificationChannel`)  
- Priority: HIGH sent before LOW (queue or sort)  
- Retry: simple 3-attempt loop (extension: backoff)  

## Drill-down

| Q | A |
|---|---|
| Idempotent send? | `dedupeKey` set |
| New channel? | New class implements interface — OCP |
| Why unlock before `send`? | Don't hold dedupe mutex during slow I/O; other workers/instances can touch dedupe state |
| More throughput? | Multiple drain workers and/or async send pool; keep `inFlight` until send finishes |
| Multi-instance? | Shared dedupe (e.g. Redis atomic claim), not per-JVM HashSet only |

**Night-before review:** [`REVISE.md` §06](../REVISE.md) + footer in `Notification.java`.

## Run

`javac Notification.java NotificationTest.java && java NotificationTest`
