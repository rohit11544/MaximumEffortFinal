# 1 — Smart meter electricity monitoring

Meters in homes send consumption. A dashboard shows the latest reading and a history graph.

Assumption: each meter pushes a reading every 5 minutes. The server does not call the meters.

## Functional

1. Register a meter to a house.
2. Accept a reading: meter id, timestamp, consumption.
3. Dashboard for one meter: latest reading, and a time range for the graph.
4. Filter meters in an area. Sort or filter by usage, for example above X or below Y.

## Non-functional

1. A missed report does not break the dashboard. Show the last reading and mark it stale after 15 minutes.
2. The latest value on the dashboard is the newest timestamp stored for that meter.
3. A dashboard read returns within a second.
4. History reads still work if the collector is down. A new reading waits if the primary database is down.

## Diagram

```mermaid
flowchart LR
  M[Meter] -->|POST reading every 5 min| IN[Ingest]
  IN --> PG[(Postgres meters and readings)]
  PG --> DASH[Dashboard]
```

```text
POST /v1/readings
  meter_id, ts, kwh
  insert the reading
  move last_kwh and last_ts only when ts is newer

GET /v1/meters/{id}                    latest
GET /v1/meters/{id}/readings?from&to   history
GET /v1/areas/{id}/meters?min_kwh&sort filter
```

Postgres `meters`: meter id, house id, area id, last kwh, last timestamp.

Postgres `readings`: meter id, timestamp, kwh. Indexed by meter id and time.

One reading is about 20 bytes. Every 5 minutes is about 288 rows a day, a few kilobytes per meter. Ten thousand meters is a few hundred megabytes a day. One Postgres database holds it.

## Deep dive

1. The same reading arrives twice. The unique key is meter id plus timestamp, so the second insert does nothing.
2. An older reading arrives after a newer one. The latest columns move only when the timestamp is greater, so the dashboard does not go backwards.
3. A meter goes silent. The dashboard keeps the last row and shows stale after 15 minutes. The collector does not block the other meters.
4. The primary database is down. The dashboard reads a replica. Ingest pauses until the primary is back. A replica is not asked to take the new reading.
