# 22 — Charts and candles

Question 1 shows the latest price and drops a tick that is older than the one already on screen. A candle is the opposite. The tick belongs in the minute of its exchange timestamp, even when it arrives late. This doc is that fold: ticks in, candles out, and a way to rebuild a minute we already closed.

We store closed candles, not the raw tick stream, in Postgres. The minute that is still open sits in Redis. Kafka `md.ticks` is the same topic as question 1, with its own consumer group. Five-minute and hourly bars are rolled from the one-minute candles.

**10-min board:** file the tick by exchange time → late tick rewrites that minute → backfill from the log, then from the exchange file → Postgres for closed bars, Redis for the open one.

---

## Functional

- Candles for one symbol at 1m, 5m, 15m, 1h, and 1d.
- Each candle has open, high, low, close, volume, and the bucket start.
- A tick that arrives late still changes the candle it belongs to.
- A missing minute stays missing until we can rebuild it. We do not draw the previous close across the hole.
- History for the chart. The live price on the same screen is still question 1.

Out of scope: a second ingest from the exchange, indicators, drawing tools. Depth is not a candle.

## Non-functional

| | Choice |
|--|--|
| Which minute | The tick's **exchange timestamp**, not the time we received it |
| Open candle | Redis. Lost on restart and rebuilt from the Kafka tail |
| Closed candle | Postgres. Upsert on `(symbol, interval, bucket_start)` |
| Higher intervals | Rolled from closed 1m bars. One tick path, so the bars cannot disagree |
| Duplicate tick | Rebuild or update by trade id. Volume is added once |
| How late | Inside **15 minutes**, the live consumer fixes the bucket. After that, backfill |

A candle is not money, and it is not the quote. Question 1 may ignore an older tick. This consumer may not.

---

## Back-of-envelope

| Input | Number | Why |
|--|--|--|
| Symbols | **~2,500** | Same set as question 1 |
| Ticks | **~7k/s**, **~15k/s** on a violent day | Already on `md.ticks`. No extra ingest |
| Session | **~375** one-minute buckets | 6 hours 15 minutes |
| 1m rows | **~1M per day** | 2,500 × 375. A few hundred bytes each |
| One year of 1m | **~250M rows** | Fits a Postgres table partitioned by month, keyed by symbol and time |
| 5m, 15m, 1h, 1d | Far fewer | Derived, not a second copy of the tick stream |
| One symbol, one minute | A few hundred ticks at most | Rebuilding that bucket is a small read |

10× users does not 10× candles. 10× symbols would. The exchange's list does not grow that way. The chart read is a range scan for one symbol, which is what the primary key is for.

---

## APIs

**`GET /v1/candles?symbol=&interval=1m&from=&to=`**

Closed rows from Postgres, in time order. If `to` includes the current bucket, append the Redis candle on the end.

A minute with no row is a gap. The client leaves a hole.

Internal: the candle consumer on `md.ticks`. The end-of-day file lands on object storage and is applied by the backfill job.

---

## Architecture

```text
Kafka md.ticks     key = symbol     consumer group = candles
  one symbol stays in order on its partition

Open bucket, Redis
  key = symbol + 1m + bucket_start
  open, high, low, close, volume
  first_ex_ts, last_ex_ts
  the trade ids applied in this minute

Tick arrives, exchange time inside the open minute
  new trade id → apply
  same trade id → ignore
  price and time update open and close by timestamp, not by arrival:
    earlier than first_ex_ts → this price is the open, and maybe the low
    later than last_ex_ts → this price is the close, and maybe the high
    otherwise it only moves high, low, and volume

Tick arrives for a minute we already closed
  if it is inside 15 minutes:
    replay that symbol's ticks for that minute from Kafka
    dedupe by trade id while replaying
    upsert the 1m row
    re-roll the 5m, 15m, and 1h buckets that contain it
  if Kafka no longer has the day:
    wait for the exchange file

Minute rolls
  upsert Postgres
  delete the Redis trade-id set
  open the next bucket
  a minute we never saw is not written. The chart shows a gap

Rollup
  5m open = open of the first 1m
  high = max, low = min
  close = close of the last 1m
  volume = sum
  a late fix to one 1m row re-rolls that 5m

Backfill
  same day, log still here → replay the symbol from the gap offset, upsert
  older than Kafka retention → the exchange daily file
    the file is the 1d bar
    it does not invent 1m bars we never stored
    if our summed 1d disagrees with the file, the file wins for 1d only
```

```mermaid
flowchart LR
  K[[md.ticks]] --> C[Candle consumer]
  C --> R[(Redis open minute)]
  C --> PG[(Postgres closed candles)]
  FILE[Exchange daily file] --> BF[Backfill]
  BF --> PG
  APP[Chart] --> PG
  APP --> R
```

Postgres is the history the chart scrolls. Redis is only the minute still forming. Kafka is how we rebuild a minute. The quote cache from question 1 is a different key. Writing the latest price there still drops an older tick. Writing a candle does not use that rule.

---

## Data

| Store | What | Key |
|--|--|--|
| Redis | The open 1m candle and the trade ids in it | `candle:{symbol}:1m:{bucket}`. Trade ids expire with the lateness window |
| Postgres `candles` | open, high, low, close, volume, `complete` | Primary key `(symbol, interval, bucket_start)`. Partition by month |
| Kafka `md.ticks` | The ticks, about **6 h** | Same topic as question 1. This consumer group has its own offset |
| Object storage | The exchange daily file | One file per day. Checksum so we apply it once |

```text
1m is the only bar that reads ticks
5m, 15m, 1h are functions of 1m
1d is that function, then replaced if the exchange file disagrees
```

---

## The three drills

**Late or out of order.** A 1m bucket starts at 10:01. The first tick we see is 10:01:20 at 100, so the open is 100. A tick from 10:01:01 at 99 arrives next. It is earlier inside the same minute, so the open becomes 99 and the low becomes 99. The close stays 100, because 10:01:20 is still the latest exchange time. A tick from 10:00, after we have closed that minute, does not move the 10:01 candle. It rebuilds 10:00.

**Duplicate.** The same trade id in the open minute does not add volume twice. A redelivered tick for a closed minute is handled by replaying that minute and deduping during the replay. The upsert replaces the row. It does not add the volume on top of the old volume.

**Backfill.** A crash loses the Redis minute. On start, replay Kafka from a few minutes back and rebuild the open bucket and any closed minute in that window. A hole older than the log is left as a hole. The daily file fills the 1d bar and checks our sum. It is not a source of fake 1m candles. Higher intervals are recomputed from whatever 1m rows exist. A 5m bar that is missing one of its minutes is marked partial.

**Storage.** One year of one-minute bars for this symbol list is on the order of 250 million rows. That is a Postgres table with the symbol and the bucket as the key, partitioned by month. The open minute is Redis because it changes on every tick and can be rebuilt. Raw ticks stay in Kafka for hours. They do not become a Postgres table. A column store is the answer only if someone asks for many years of one-second bars across the whole market in one scan. The chart query is one symbol and a time range, which this key already serves.

---

## Failures

| Failure | What the user sees | What the system does |
|--|--|--|
| **Tick older than the quote, inside this minute** | The candle's open or low moves | Applied by exchange time. The quote path may still ignore it |
| **Tick for a closed minute, within 15 min** | That candle changes | Replay the minute, upsert, re-roll the higher bars |
| **Same trade twice** | Volume unchanged the second time | Trade id on the open candle, or dedupe during replay |
| **Consumer down for an hour** | A gap, then the bars appear | Replay from the last committed offset. Upsert is safe to repeat |
| **Redis restart** | The current minute blinks and returns | Replay the tail |
| **Kafka retention passed** | Old 1m holes stay empty | The daily file fixes 1d only |
| **Our 1d sum ≠ the file** | The daily candle matches the exchange | File wins for 1d. 1m rows are not invented to force the sum |

---

## One-pass script

1. The candle consumer reads the same `md.ticks` topic as the quote. It files each tick into the minute of the exchange timestamp.
2. The open minute is Redis. A late tick inside that minute can change the open, not only the close. A duplicate trade id does not add volume twice.
3. A late tick for a minute we already closed replays that minute from Kafka and upserts the row, then re-rolls the 5m and hourly bars that contain it.
4. Closed history is Postgres, about a million one-minute rows a day. Higher intervals are computed from those rows. The exchange daily file is the authority for the daily bar only.
5. A minute we never saw stays a gap. We do not stretch the previous close across it.
