# 9 — Artifact repository

A build uploads a finished file, such as `payments-1.4.jar` or a Docker image. Later any build or deploy downloads those exact bytes.

The file lives in object storage. Postgres holds the name, the version, the owner, the checksum, and the status. A fetch is allowed only when that status is `READY`.

## Functional

1. Publish an artifact: name, version, checksum, and the file bytes.
2. Fetch that exact name and version. The same version always returns the same bytes.
3. A new version is a new object. Version 1.4 stays as it was.
4. List the versions of one name.

Out of scope: building the code, a package manager's dependency solver, and deleting every old version on a schedule.

## Non-functional

1. The bytes go straight to object storage on a presigned PUT. The API stores the row.
2. GET returns a CDN URL only after the status is `READY`.
3. A hot version is downloaded from the CDN. The metadata is cached in Redis.
4. A malware hit never receives a CDN URL.
5. Upload success, upload failure, download latency, scan failure, and bytes stored are counted. An alert fires when the failure rate or the slow downloads cross a line.

## Diagram

```mermaid
flowchart LR
  C[Client] -->|ask and complete| API[Artifact API]
  API -->|UPLOADING, then SCANNING plus outbox| PG[(Postgres)]
  C -->|presigned PUT| S3[(Object storage)]
  PG --> K[[artifact.uploaded]]
  K --> SCAN[Scanner]
  SCAN -->|READY or QUARANTINE| PG
  C -->|GET| API
  API --> REDIS[(Redis metadata)]
  API -->|CDN URL when READY| CDN[CDN]
  CDN -->|miss| S3
```

Read the arrows in this order.

```text
1. POST /v1/artifacts
     insert Postgres: status=UPLOADING, name, version, checksum, object key
     return a presigned PUT url

2. PUT that url
     the client writes the bytes to object storage
     this hop has no API, no CDN, and no Kafka

3. POST /v1/artifacts/{id}/complete
     the API checks the object exists and the checksum matches
     one Postgres transaction:
       status=SCANNING
       outbox row artifact.uploaded
     a relay reads the outbox and publishes Kafka

4. Scanner consumes artifact.uploaded
     clean    → status=READY
     malware  → status=QUARANTINE

5. GET /v1/artifacts/{name}/versions/{version}
     metadata from Redis, or from Postgres on a miss
     READY       → metadata plus a CDN URL
     SCANNING    → not ready, no URL
     QUARANTINE  → blocked, no URL
     FAILED      → failed, no URL
```

The outbox row is written in Postgres, in the same transaction as `SCANNING`. Object storage does not write that row. The Kafka event means the file has landed and the scanner may run. The scanner is what moves the row to `READY` or `QUARANTINE`.

The presigned URL is step 2. The CDN URL is step 5, and only when the row is `READY`.

## Back-of-envelope

The row is about 1 KB. The file is megabytes to about a gigabyte, so the bytes stay in object storage.

Publishes are the CI rate, on the order of tens per second. The large number is downloads of one hot version, and those are served by the CDN. One Postgres database holds the rows.

## Data

Postgres `artifacts`

| Column | Why |
|--|--|
| artifact id | primary key |
| name, version | unique together. `payments` 1.4 and 1.5 are two rows |
| owner | who published it |
| status | `UPLOADING`, `SCANNING`, `READY`, `QUARANTINE`, `FAILED` |
| checksum, size | complete checks these before the scan starts |
| object key | where the bytes are. A new version gets a new key |

Redis key: `artifact:{name}:{version}` → the metadata row, with a TTL. A miss reads Postgres and fills the key. Redis down: GET reads Postgres. A complete still waits for the primary.

## Deep dive

1. The same version is uploaded twice. The unique key is name plus version, so the second call returns the row that already exists.
2. The client calls GET before complete, or while the scan is running. The status is `UPLOADING` or `SCANNING`, so the response has no CDN URL.
3. The scanner finds malware. The row becomes `QUARANTINE`. GET keeps refusing a URL. The object can stay for someone to inspect.
4. One base image is fetched by every build. The CDN caches the bytes. The metadata comes from Redis after the first read.
5. The counts are upload success, upload failure, download latency, scan failure, and bytes stored. A failed scan is retried. A hard failure sets `FAILED` and raises the alert.
6. The primary is down. Complete waits. A replica can still serve a GET for a row that is already `READY`. The replica does not take the new publish.
