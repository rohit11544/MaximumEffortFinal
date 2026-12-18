# Grow — HLD (60 min, whiteboard)

**One script every time:** requirements → numbers → diagram → deep dive 2–3 boxes → trade-offs → 10× + what you alert on.

**Defaults:** Kafka = buffer + replay (key = symbol or user). Redis = hot read. Postgres = orders and money. HTTP returns after **your** row is written.

**Diagram (same layout):** users left · services middle · Redis + Postgres right · Kafka along the bottom.

Twists inside a design (not new questions): multi-exchange / segment · market-open 10× · stale quote or duplicate order.

## Phase 1 — Asked at Groww

| # | Design |
|---|--------|
| 1 | [Price feed](./01-price-feed.md) |
| 2 | [Portfolio dashboard](./02-portfolio-dashboard.md) |
| 3 | [Order management](./03-order-management.md) |
| 4 | [GTT](./04-gtt.md) |
| 5 | [Auto square-off](./05-auto-square-off.md) |
| 6 | [Notifications](./06-notifications.md) |
| 7 | [Payments](./07-payments.md) |
| 8 | [Flight booking](./08-flight-booking.md) |

## Phase 2 — Other Groww features

| # | Design |
|---|--------|
| 9 | [SIP engine](./09-sip.md) |
| 10 | [IPO application](./10-ipo.md) |
| 11 | [Funds and settlement](./11-funds-settlement.md) |
| 12 | [Search and watchlist](./12-search-watchlist.md) |
| 20 | [Double-entry ledger](./20-double-entry-ledger.md) |

## Phase 3 — Reserve (`hld/core`)

| # | Design |
|---|--------|
| 13 | [News feed](./13-news-feed.md) |
| 14 | [Chat](./14-chat.md) |
| 15 | [Ride hailing](./15-ride-hailing.md) |
| 16 | [Food delivery](./16-food-delivery.md) |
| 17 | [URL shortener](./17-url-shortener.md) |
| 18 | [YouTube](./18-youtube.md) |
| 19 | [Google Docs](./19-google-docs.md) |
| 21 | [Rate limiter](./21-rate-limiter.md) |
| 22 | [Charts](./22-charts.md) |
| 23 | [KYC](./23-kyc.md) |
| 24 | [Reconciliation](./24-reconciliation.md) |

---

## Phase 1

## 1 — Real-time stock price feed

Full write-up: [`01-price-feed.md`](./01-price-feed.md).

**Cover:** ingest ticks → Kafka by **symbol** → Redis latest quote → fan-out only to subscribers. WebSocket for active users; poll / SSE when the socket is not worth it. Coalesce (one push per symbol per few hundred ms).

**Drill:** 10M users ≠ 10M sockets. Why not push every tick to everyone? Gateway dies — reconnect + snapshot from Redis. Stale price — show timestamp. Ordering per symbol.

## 2 — Portfolio / holdings dashboard

Full write-up: [`02-portfolio-dashboard.md`](./02-portfolio-dashboard.md).

**Cover:** Postgres holdings (qty, avg cost). Value = qty × live price (equity) or latest NAV (MF). Redis snapshot per user. Invalidate on fill, not on every page load. Recompute only users who **hold that symbol**.

**Drill:** read/write ratio. Shard by user. MF is daily NAV, equity is the feed from #1. Corporate action / split. Socket page = #1 subscribe set + this snapshot.

## 3 — Order management system

Full write-up: [`03-order-management.md`](./03-order-management.md).

**Cover:** `POST /orders` + **Idempotency-Key** → risk check → block cash or qty → row in Postgres → **202**. Exchange / registrar is async. State: CREATED → OPEN → PARTIAL → FILLED | REJECTED | CANCELLED. Kafka `order.events`. Shard risk by symbol, wallet by user.

**Drill:** where does the ~10ms SLA stop (your accept, not the fill)? Retry without a second order. Multi-exchange and segment (NSE/BSE, equity vs F&O). MF cut-off and NAV — hours, not milliseconds. What if the exchange ack never comes?

## 4 — GTT / smart orders

Full write-up: [`04-gtt.md`](./04-gtt.md).

**Cover:** rule stored ACTIVE, **not** sent to the exchange yet. Same tick pipe as #1. On cross: conditional update ACTIVE → TRIGGERED (once) → one child order into #3. `reference_id` is the idempotency key.

**Drill:** two consumers see the same tick. User cancels while the trigger fires. Price gaps through the trigger. OCO (one fill cancels the other leg) — verbal only unless they ask.

## 5 — Intraday auto square-off

Full write-up: [`05-auto-square-off.md`](./05-auto-square-off.md).

**Cover:** open position + margin. Each tick updates MTM for holders of that symbol. Breach (example: 80% of margin) → one market exit via #3. Kafka key = symbol so prices stay ordered.

**Drill:** manual sell and auto square-off at the same time — row version or lock, one order. Retry must not open a short. Tick backlog at 9:15. What you do if the exit itself is rejected.

## 6 — Notifications

Full write-up: [`06-notifications.md`](./06-notifications.md).

**Cover:** order event → Kafka → workers → push / SMS / email. Dedupe `(event, user, channel)`. Priority: trade confirm and OTP above marketing. Price alert = symbol → rules, fire once, debounce around the line.

**Drill:** **~100ms = accepted into the queue**, not SMS delivered. Consumer retry must not double-send. Provider down → retry, then DLQ. User has push off.

## 7 — Money movement / payment security

Full write-up: [`07-payments.md`](./07-payments.md).

**Cover:** you never store card or UPI secrets. Token + redirect / intent. Webhook is the money truth, idempotent on provider id. Ledger row, then balance. Reconcile mismatches on a schedule.

**Drill:** webhook twice. Webhook before your `PENDING` row exists. User double-clicks pay. Fail closed when the ledger status is unknown. What is PCI scope (almost nothing if a PSP holds the card).

## 8 — Flight booking

Full write-up: [`08-flight-booking.md`](./08-flight-booking.md).

**Cover:** search is read-heavy. Hold seats with a TTL, then pay, then confirm. One seat, one holder. Payment fail → release the hold. Saga, not one giant transaction.

**Drill:** two users, last seat. Hold expires during payment. Payment succeeded, confirm failed. Inventory cache vs the row that actually locks the seat.

---

## Phase 2

## 9 — SIP engine

Full write-up: [`09-sip.md`](./09-sip.md).

**Cover:** user sets amount, fund, date. Mandate (UPI/bank) debits on the day. Retry on failure. Units allotted at that day's NAV. Pause, modify, cancel. Postgres holds the SIP and each installment. Kafka drives the debit batch.

**Drill:** debit succeeds, allotment fails. Same installment retried twice. User pauses on debit day. NAV not published yet. One mandate, many SIPs.

## 10 — IPO application

Full write-up: [`10-ipo.md`](./10-ipo.md).

**Cover:** fixed bidding window. User bids qty + price (or cut-off). UPI block for the bid amount. Allotment file from the exchange decides filled qty. Unused block is released. One application per user per IPO (PAN).

**Drill:** user edits the bid before the window closes. Block fails after you accepted the bid. Allotment file arrives twice. Partial allotment. Window closes while the request is in flight.

## 11 — Funds and settlement

Full write-up: [`11-funds-settlement.md`](./11-funds-settlement.md).

**Cover:** add money → PSP → ledger credit → withdrawable vs trading balance. Withdraw = debit ledger, payout to bank. Equity sell is not withdrawable until settlement (T+1). Postgres ledger is the balance. Reconcile with the bank and the broker back office.

**Drill:** add-money webhook twice. User withdraws the same rupee twice. Sell today, withdraw today — which balance blocks it? Payout fails after you already debited. Statement vs ledger mismatch.

## 12 — Instrument search and watchlist

Full write-up: [`12-search-watchlist.md`](./12-search-watchlist.md).

**Cover:** typeahead over symbols, names, MF names. Elasticsearch returns ids. Hydrate fills symbol and name from the instrument cache, then the master. Watchlist is a user → instrument id list and uses that same hydrate. Live prices come from #1, not from search.

**Drill:** new listing — how fast it is searchable. Typo / alias (RELIANCE vs RIL). Watchlist of 50 with live prices — you subscribe 50 symbols, you do not search on each tick. Stale index after a symbol rename. Hydrate still shows the new name from the master.

---

## Phase 3

## 13 — News feed

Full write-up: [`13-news-feed.md`](./13-news-feed.md).

**Cover:** fan-out on write under ~10k followers. Celebrity is pull on read. Redis holds feed ids. Postgres holds the post, comments, and likes. A share is a new post and fans out. Like and comment only update a score.

**Drill:** user with 10M followers — do not write 10M feed rows on the post path. Delete / edit a post already fanned out. Unfollow. Pagination without gaps. Like does not rewrite the home list.

## 14 — Chat

Full write-up: [`14-chat.md`](./14-chat.md).

**Cover:** 1:1 and group. Two gateways. Postgres is the transcript and the inbox. Redis routes the live socket and pub/sub between gateways. Offline users sync `afterSeq`. A push only wakes the phone. Per-recipient delivered / read.

**Drill:** group of 500. Same message delivered twice on retry. Read receipt when the sender is offline. A gap in `seq`. User on two devices.

## 15 — Ride hailing

Full write-up: [`15-ride-hailing.md`](./15-ride-hailing.md).

**Cover:** trip row first, then Redis GEO for the nearest fresh driver. Offer, then one conditional assign. Location is the hot write. Fare is quoted up front and finalized at complete. Payment uses the trip id.

**Drill:** two riders, one driver. Stale ping. Same request key must not create a second trip. Surge is a multiplier on the fare. The matcher still picks the nearest free driver.

## 16 — Food delivery

Full write-up: [`16-food-delivery.md`](./16-food-delivery.md).

**Cover:** question 15's match, with the restaurant as the pickup. Pay before the kitchen. Accept decrements stock. Ready starts the offer. Reject, stock miss, or give-up cancels and refunds that order id.

**Drill:** item out of stock after payment. No partner nearby. Restaurant does not accept. Partner location versus the promised ETA. Duplicate place-order tap.

## 17 — URL shortener

Full write-up: [`17-url-shortener.md`](./17-url-shortener.md).

**Cover:** base62 of a counter block, stored in Postgres. Redirect is Redis, then the row, then a 302. A custom alias is the same unique column. Clicks go to Kafka after the redirect is already decided.

**Drill:** two creates, one code. A viral link is one hot key. 301 remembers the destination in the browser. 302 asks us every time. Alias already taken. Redirect database down.

## 18 — YouTube

Full write-up: [`18-youtube.md`](./18-youtube.md).

**Cover:** the file goes to object storage in parts. Transcode writes a few renditions, then the row becomes `READY`. The player fetches the manifest from the CDN and picks the quality. View counts lag on Kafka. The feed is question 13 with a video id.

**Drill:** upload dies halfway and resumes the missing parts. A slow network stays on a lower rendition. The view count is approximate. A popular video is served from the edge. Takedown blocks the metadata immediately and purges the CDN.

## 19 — Google Docs

Full write-up: [`19-google-docs.md`](./19-google-docs.md).

**Cover:** one room and one revision counter per document. A keystroke is an operation appended to the log, then broadcast. Concurrent edits are transformed so both survive. Cursors and comments stay off that log. A snapshot is only there so open does not replay the whole history.

**Drill:** two people type in the same word. Reconnect from the last acked revision. Offline ops merge on the way back. Snapshot versus the op log. A comment is an anchor, not a character.

## 20 — Double-entry ledger

Full write-up: [`20-double-entry-ledger.md`](./20-double-entry-ledger.md).

**Cover:** question 11's movements as a journal. Two legs, same amount, append-only. The user row lock is the check. The same idempotency key returns the same entry. A payout failure is a new reversing entry. The balance row is the sum of the legs.

**Drill:** two withdrawals, one balance. Same key retried. A debit that does not fit writes nothing. Why a Redis lock is the wrong lock. The statement still shows the original debit after a reversal.

## 21 — Rate limiter

Full write-up: [`21-rate-limiter.md`](./21-rate-limiter.md).

**Cover:** token bucket in Redis, one Lua script, shared by every API pod. User id when logged in, IP when not. Reads and orders have separate budgets. Reads fail open. Orders, withdrawals, and OTPs fail closed.

**Drill:** ten pods with an in-memory map. One token left and two requests. Fixed window at the minute boundary. Redis down on a quote versus on place-order. A retried order still spends a token.

## 22 — Charts

Full write-up: [`22-charts.md`](./22-charts.md). About ten minutes. Same tick topic as question 1.

**Cover:** file each tick into the minute of its exchange timestamp. The open minute is Redis. Closed candles are Postgres, about a million one-minute rows a day. Higher intervals are rolled from the one-minute bars.

**Drill:** a late tick changes the open of that minute, not the quote rule of "drop anything older." A duplicate trade id does not add volume twice. A closed minute is rebuilt from Kafka and upserted. The daily exchange file wins for the daily bar only. A missing minute stays a gap.

## 23 — KYC

Full write-up: [`23-kyc.md`](./23-kyc.md). About ten minutes.

**Cover:** the application row is saved before the vendor is called. A timeout polls the same vendor request id. A definite rejection waits for the user. `VERIFIED` is written on the user row in that same transaction, which is what question 3 checks.

**Drill:** worker dies after the vendor said yes. Two devices submit. An order placed while the case is still in review. Webhook twice. Documents are objects, not columns.

## 24 — Reconciliation

Full write-up: [`24-reconciliation.md`](./24-reconciliation.md). About ten minutes. The batch behind question 11 and question 20.

**Cover:** match the bank file and the exchange file to the journal on ids. The only automatic repair is a deposit they have and we do not, posted with the provider payment id. Amount mismatches and unknown fills wait. A settlement line moves that fill from unsettled to available once.

**Drill:** webhook and file race. Amounts differ. We credited and the bank has no line. A fill that never appears in the settlement file. The same file uploaded twice.
