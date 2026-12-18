# HLD keypoints

Short revision only. The flow stays in your own notes.

# 01 — real time stock price feed

10M users, 1M sockets, 400k actually on screen, ~2,500 symbols, ~8 each. Inbound ~15k ticks/s is about 3 MB/s. Fan-out if you push every tick: 400k × 8 × 2/s ≈ 6.4M pushes/s. ~40 gateways at 25k sockets, ~160k pushes/s each. Redis quotes ~1 MB. Kafka for 6 hours ~65 GB.

## Questions

1. Do you push every tick to the phone?
2. One tick comes in once, and 300k phones watch that symbol. Where does it break, and what do you change?
3. An older tick arrives after a newer one. The same tick is delivered twice. Do you need exactly-once?
4. Can two machines write ticks into Kafka? Can two machines update the quote?
5. What is in Redis, and what happens to a slow phone?
6. Redis already has the price. Why Kafka? A new socket connects. Where does the first price come from?
7. A gateway pod dies. What does the user do?
8. What actually spikes at 9:15?
9. The user buys at the price on the screen. The fill is different. NSE and BSE both trade the same company. What do you say?
10. Redis is wiped. Where do today's open, high, and low come from, and where does a one-year chart come from?

## Answers

1. No. Coalesce about 500 ms. Keep the latest tick per symbol, then send one update.
2. Receiving about 15k ticks/s is easy. Sending that tick to 300k phones is the break. Cut it by the 500 ms coalesce, skip phones that are not on that screen, and spread the sockets across gateways so one machine never writes all 300k.
3. Drop the older exchange timestamp. A duplicate tick is a no-op. Not exactly-once.
4. One ingest writer. A second writer reorders the same symbol. Many quote readers are fine, because the Kafka key is the symbol.
5. Redis stores the latest quote and the gateway ids. The user list stays on the gateway. A slow phone is dropped to the latest tick, then disconnected.
6. Kafka is the replay log. Redis is the current price. A new socket gets the price from Redis, not from the topic.
7. The phone reconnects through the load balancer onto a live pod and sends `subscribe` again. The new pod does not copy the dead pod's memory. It adds this socket to its own map, registers itself in Redis for those symbols, and serves the snapshot from Redis. The dead pod's gateway id expires, so the dispatcher stops sending there.
8. The connect storm, not the ticks. Spread reconnects so the snapshots do not hit Redis at once.
9. The screen price is not the fill price. NSE and BSE are different keys for the same company.
10. A checkpoint in Postgres is the quote hash plus the Kafka offset at that minute. Load it, then replay only the ticks after that offset, so the old high and low stay and the new ticks move them. With no checkpoint, replay from the session open and fold again. The one-year chart is a different consumer group on the same topic. It writes a one-minute candle to Postgres when the minute closes. The 500 ms push is not stored. The dispatcher dying only means phones miss a few live updates and snapshot Redis on reconnect.

# 02 — Portfolio / holdings dashboard

10M users, ~4M with a holding, ~6 lines each, ~24M rows, ~5 GB. Opens at 9:15 are ~10k/s. Fills are ~100/s, ~500/s at a spike. A tick must not recompute holders: 10 ticks/s × 500k holders is 5M writes/s. The read is 10k opens × 6 quotes ≈ 60k quote reads/s, and Redis stores qty and average only.

## Questions

1. The user owns 10 shares and the price is ₹2,450. Where do you store ₹24,500, and what is a tick allowed to update?
2. The app already subscribes to the symbol. Why is the live price still on `GET /portfolio`?
3. The screen is open at qty 10. A fill makes it 15. What has to reach the phone before the next tick?
4. Why shard holdings by `user_id`? What is wrong with `UPDATE holdings SET qty = qty * 2 WHERE symbol = 'RELIANCE'`?
5. A 1:2 split is published once. How does every shard apply it, and how do you stop a retry from doubling qty again?
6. The outbox is published. The cache writer is down. Postgres is version 6, Redis is still 5. The phone just saw FILLED. What does the GET do?
7. Redis is empty, and two API pods both rebuild this user's cache at the same time. Which database do they read, and do they need a lock?
8. The same fill event is delivered twice.
9. Why not cache the current rupee value and refresh it on every tick or every NAV?
10. A mutual fund line. Does it use the tick pipe, and when do the units show up?
11. Redis positions are down. Postgres is down. Both are down. What do you show?

## Answers

1. Nowhere. Redis has the 10. The price feed has ₹2,450. The phone multiplies. A tick updates a price. It does not recompute holders.
2. The GET is the first paint. Without a price, the gap before the first tick is ₹0. A quiet stock, or the market being closed, may not tick again for a long time. The socket only moves the number after that first frame.
3. Postgres updates qty and the outbox in one commit. The cache writer replaces that user's qty. A worker reads that event, finds the gateway holding the user's socket, and that gateway writes the new qty on the WebSocket. The phone does not consume Kafka. It swaps 10 for 15, then the next tick multiplies 15. If the screen is closed, the next GET reads Redis.
4. The page is always one user, so one shard answers it. Holdings are split by user, not by symbol. No shard can see every RELIANCE row. That update would scan every shard and stall the reads.
5. One Kafka event, ratio 2. Each shard's worker updates only the RELIANCE rows on its own disk. Unique `(action_id, user_id, instrument)` makes the retry a no-op. Qty and average change so the value stays the same. A dividend is cash, not this table.
6. The phone calls `GET /portfolio?if_version_less_than=6`. Redis is 5, so this request skips the cache and reads the primary. The response has the new qty. An async rebuild writes Redis so the next GET is a hit. The version went 5 to 6 in the same transaction as the qty.
7. The primary, or a replica that is already past that fill. A lagging replica would cache the old qty. Both pods can SET the same JSON. Last write wins, and the content matches.
8. Unique `fill_id`. The second apply changes nothing.
9. One price move would invalidate every holder of that symbol. You would rewrite millions of values because one number moved. Cache qty and average only.
10. No. NAV is one key per scheme, written once a day, and the next GET multiplies units by it. Do not flush the position caches when NAV changes. Units appear when the allotment is stored, not when the SIP money left the bank.
11. Redis down: read Postgres. The page is slower, not wrong. Postgres down and Redis still has the list: show it with the time it was written. Both down: fail the page. An empty portfolio and an unknown portfolio are different.

# 03 — Order management system

10M users, ~1M place an order, ~4 each, ~4M orders/day, ~170/s average, ~2k–5k/s at 9:15. ~1 KB a row ≈ 4 GB/day. History reads beat writes. 5k commits/s is a user-shard problem. The exchange session is slower, so extras stay `ACCEPTED` in the outbox.

## Questions

1. Where does the ~10 ms stop?
2. The interviewer puts Kafka in front of the order table so the open can absorb users. The user opens history while that message is still in the topic. What is wrong, and what do you do instead?
3. Why is the outbox in the same transaction, instead of the API publishing to Kafka, or writing Redis and Kafka together?
4. The app times out after the commit. The adapter times out after the send. How do you avoid a second order in each case?
5. The exchange never acks. Is that a reject?
6. What is each of the three Kafka topics for?
7. A 100-share buy fills as 40 and then 60. The 40 report arrives twice.
8. You cancel the rest. A fill arrives after the row is already cancelled. How do reports for one order stay in order?
9. At 9:15 everyone opens order history. How does that GET stay cheap, and which page can use a replica?
10. The exchange session is slower than your accepts. Do you add API pods? What does the user sit in?
11. The session ends and day orders are still open. Do you replay them in the morning?

## Answers

1. At our `202`. Validate, block cash or qty, commit the row, return `ACCEPTED`. The exchange ack and the fill are not in that number.
2. History would miss the order until a consumer runs. Commit the row first. `GET /orders` reads Postgres, never the topic. Kafka starts only after that commit, on the way to the exchange.
3. The order, the block, and the outbox row live or die together. If the API publishes and the database then rolls back, the exchange gets an order with no row. Redis plus Kafka is not atomic with the money. The relay publishes after the commit and marks the outbox sent. A second publish is the same order.
4. The app's retry uses the `Idempotency-Key` and gets the same `orderId` and the same block. The adapter's retry sends the same `client_order_id`. The exchange dedupes on that id. Two keys, same idea.
5. No. Status is `SUBMIT_UNKNOWN`. Keep the block. Do not mint a new id. Poll the exchange with that `client_order_id` until it is open or rejected. Releasing the block and then getting the fill means they bought stock with cash you already gave back.
6. `order.commands` tells the adapter the row is committed, send it. `exchange.reports` is the ack, the reject, and the fills. `order.events` is the fact for portfolio and notifications. History does not read any of them.
7. Each batch has its own `exchange_fill_id`. The second copy of the 40 is already stored, so qty does not move. The 60 is a new id and adds 60. A cancel after that releases only the unfilled remainder.
8. Kafka key is `client_order_id`, so that order's reports stay on one partition. The updater locks the row. A fill that shows up after the row is terminal is dropped. The order does not move backward.
9. Index `(user_id, created_at)`. The lookup seeks that user and takes the latest rows. It does not scan the company. The page right after `POST` uses the primary, or the `202` body the phone already has. A page from months ago can use a replica.
10. No. The adapter stays at the session limit. Extra orders wait as `ACCEPTED`. That queue is the outbox. Adding pods does not make the exchange faster.
11. No. The exchange drops day orders. The report sets `EXPIRED` and releases the leftover block. An order that must outlive the session is a GTT, and it was never this day order.

# 04 — GTT / smart orders

~1M creates/day, ~12/s, a few hundred/s at the open. Rules sit ~30 days, so ~30M ACTIVE, ~100k on RELIANCE. Ticks are the same ~15k/s. Scanning those 100k rows on every tick is the failure.

## Questions

1. A GTT can sit for a year and it blocks cash. Why is the book Postgres, and what is wrong with a Redis set plus a 3:30 cron that re-places whatever is left?
2. Two ticks, two matchers, or a replay all see the price cross. How does it fire once?
3. The matcher keeps RELIANCE → ₹2500 in RAM. It crashes. Does the tick loop read Redis?
4. The child is placed and does not fill that day. Or it fills 40 of 100. What is the GTT doing tomorrow?
5. Price crosses the trigger. Does that mean the buy or sell happens immediately?
6. The row is `TRIGGERED` and the process dies before the child exists. The block is stuck. What retries, and what is the idempotency key?
7. Why is one symbol single-threaded, and what is 32?
8. You deploy the matcher. It was down for a few seconds, and there are 30M rules. What do you load, and which ticks do you read?
9. The expiry job and a second matcher both try to move the same `ACTIVE` row. Who places the child?
10. A gap at 9:15 runs through 10,000 stops. What does the matcher do with those 10,000, and what does it not do?
11. OCO: target and stop on the same shares. One fires. How does the other die in the same moment?
12. The first tick for a symbol has to build the tree, and more ticks arrive while that load runs. What do you build, and what happens to those ticks?
13. Someone creates or cancels a GTT after the tree is already in RAM. How does the right matcher hear it?
14. A tick crosses 50 rules, and the next ticks are already waiting. When do you commit the offset, and when does the exchange see the child?

## Answers

1. Postgres is the book. Redis is not used to track GTT state. A crash or an eviction would delete the stop. The cron is worse: Redis dies overnight and the book is gone, or a market order re-placed at 9:15 fills at the open even when the price is nowhere near the trigger. There is no morning cron. `expires_at` still `ACTIVE` means a job expires it and releases the block.
2. `UPDATE gtt_orders SET status = 'TRIGGERED' WHERE id = ? AND status = 'ACTIVE'`. The first returns 1 and places the child. The second returns 0 and places nothing. The row is the lock.
3. No. On start, or on the first tick for a symbol it has not loaded, it reads `ACTIVE` rows from Postgres into its own RAM. After that the tick loop reads that list only. It completely bypasses Redis. RAM is a scratchpad.
4. The GTT is a one-time fuse. It stays `TRIGGERED`. The child is a normal day order. Unfilled quantity expires at the close and the leftover block is released. Next day's ticks do not re-check this rule. The user places a new one if they still want it. The id you return is the `child_order_id` from the day it fired.
5. Only if the child is a market order. A limit child is not "fill now." Trigger ₹95 with a limit of ₹93 places a buy at ₹93. If the price bounces to ₹98, that limit sits unfilled.
6. A reconciler selects `TRIGGERED AND child_order_id IS NULL` and submits again. The idempotency key is the `gtt_id`. If the order API already created the child, it returns that id. If it never got the call, it creates one. No second order.
7. One symbol, one Kafka partition, one matcher thread, so tick 2 cannot run before tick 1 and skip the cross. Comparing a sorted list is cheap. The database write happens only when a rule fires. 32 is an example partition count, not a law. A symbol stays on one partition.
8. Do not boot from yesterday's map. Users cancelled and created rules during the pause. Load a fresh `ACTIVE` list, then resume Kafka from the last committed offset. Fires can be a few seconds late. They are not dropped. Do not load 30M rows into one process. Each matcher owns its partitions, and a symbol is loaded on its first tick: `WHERE symbol = ? AND status = 'ACTIVE'`. A symbol that never ticks is never loaded.
9. Both run `UPDATE … WHERE status = 'ACTIVE'`. One gets 1. The other gets 0 and stops. If expiry won, there is no child. If the matcher won, expiry matches nothing and the fire stands. A second live matcher on the same symbol is safe for the same reason. Kafka only gives the partition to the standby after the first drops it.
10. It sets them `TRIGGERED` and drops the children into the question 3 outbox as `ACCEPTED`. They leave for the exchange at the session's rate. The matcher does not open 10,000 exchange connections.
11. Two rows, one `group_id`. One transaction sets the winner to `TRIGGERED` and the sibling to `CANCELLED`, and releases the sibling's block. Both commits or neither. There is no window where both are live.
12. One load of `WHERE symbol = ? AND status = 'ACTIVE'` builds two trees, `UP` and `DOWN`. A node is the trigger, the `gtt_id`, and the `user_id`. Ticks that arrive during the load stay in order, and the offset is not committed yet. The first tick only records the last price. The next tick fires the slice between those two prices.
13. Create and cancel commit the GTT row and an outbox row together. The relay publishes `gtt.updated` with key = symbol. That topic uses the same key and the same partition count as `md.ticks`, so RELIANCE is the same partition on both. Kafka assigns that partition to one matcher. The assignment lives in the consumer group, not in a table. The thread inserts or removes that one id between ticks. If the last applied price already crossed the new trigger, the insert fires it.
14. Each id in the slice is one user-shard transaction: `TRIGGERED`, move the block, insert the question 3 order and its outbox. The key is the `gtt_id`. The offset commits only after those transactions return, so the waiting ticks stay on the partition. The exchange send is the outbox drain after that, at the session's rate.

# 05 — Auto square-off

~500k intraday traders, ~1M open MIS at the peak, ~50k on RELIANCE. Ticks are the same ~15k/s. A gap is thousands of exits in one second. The 15:15 pass is once, over whatever is still `OPEN`.

## Questions

1. An MIS position is open. Walk `OPEN`, `EXITING`, and `FLAT`. What if the exit is rejected, and what if the user already sold everything?
2. You sell 6 of 10 at the same moment square-off wants to sell 10. Who sells what?
3. Intraday is 5×. The position is ₹50,000. When do you square off, and whose money is the loss coming out of?
4. The risk consumer is two minutes behind at 9:15. Do you replay that backlog tick by tick?
5. Two ticks and the 15:15 job all see the line crossed. How many exit orders?
6. The exit ack is lost. Or the exchange rejects the exit. How do you retry without selling the shares twice?
7. Why is the position book not Redis, and why not the price on the phone's socket?
8. 15:15 and an 80% loss. Is that two different sells? When do you start the clock job?
9. The user also holds the same stock in delivery. Does this job sell those shares?
10. The tick jumps from a small loss straight past the line. Do you need a print exactly at 80%?
11. The same ₹50,000 position is 50 shares at ₹1,000. What is a long, what is a short, and which price fires each?
12. A fill changes the quantity or the average after the trees are already in RAM. How does the right matcher hear it?

## Answers

1. `OPEN` is the position. A breach or the clock does `UPDATE … SET status = 'EXITING' WHERE status = 'OPEN'`. One market sell for that qty goes out through question 3. The fill takes qty to 0 and the row becomes `FLAT`. If the exit is rejected and qty is still there, set it back to `OPEN` and bump the version, so one new attempt can run. If the user already flattened it, the clock sees `FLAT` and qty 0 and skips them.
2. Both lock the same position row. The one that commits first owns the shares. If you sell 6 first, square-off reads 4 and sells 4. If square-off reserved 10 first, your sell sees no free qty and is rejected. 6 + 4, or 10. Never 10 and 10.
3. You put up 20%, so blocked margin is ₹10,000. The other ₹40,000 is the broker's. The line is 80% of your ₹10,000, which is ₹8,000 of loss. At that loss, ₹2,000 of your margin is left. The matcher sells before the loss reaches the broker's ₹40,000.
4. No. Walking ₹100, then ₹99, then ₹98 can take minutes while the live price is already ₹70. Take the latest price per symbol, one pass, and anyone already through the line goes `EXITING` now. Then follow the live tail.
5. One. `UPDATE … SET status = 'EXITING', version = version + 1 WHERE status = 'OPEN'`. The first returns 1. The others return 0. The clock and a breach in the same millisecond share that update.
6. The idempotency key is `position_id:version`. A lost ack stays `SUBMIT_UNKNOWN` and polls that same `client_order_id`. The block stays. A new order exists only after the exit is stored as rejected and the row is back to `OPEN` with a new version. That attempt sells the remaining qty, not the original qty. Do not fire five market orders in the same second. A second reject is a person, not a loop.
7. A lost Redis key is a lost stop. `EXITING` and the question 3 outbox row commit together, before the send. RAM is only so the tick does not query Postgres. The phone socket is coalesced and only reaches people who have the app open. Risk reads raw `md.ticks` for every symbol that has an open MIS position.
8. Same transition, different reason. One update wins if both fire. The clock scans `OPEN` rows per user shard, not one primary for the whole market. Start around 15:15 so the outbox can drain before the session stops taking orders. Starting at 15:19 means the exchange rejects the tail.
9. No. This table is MIS only. The exit order's product is MIS. Delivery quantity is a different row and is not in this scan.
10. No. The first tick that shows the loss past the line fires. The next tick sees `EXITING` and writes nothing. An older tick than the one already applied is ignored, so a late print cannot square off on a stale loss or clear `EXITING`.
11. A long means you bought the shares. You lose when the price falls, so the exit is a sell. A short means you sold borrowed shares. You lose when the price rises, so the exit is a buy. The rupee line is still ₹8,000. Per share that is `(0.8 × margin) / quantity` = ₹8,000 / 50 = ₹160. A long fires when the price falls to the average minus that: ₹1,000 − ₹160 = ₹840. Same shape as a GTT `DOWN`. A short fires when the price rises to the average plus that: ₹1,000 + ₹160 = ₹1,160. Same shape as a GTT `UP`.
12. Same path as a GTT. The position commit writes the row and an outbox row together. The relay publishes `position.updated` with key = symbol, on the same partition count as `md.ticks`, so the matcher that owns RELIANCE ticks owns this event. Kafka's consumer group is the assignment. A long sits in the `DOWN` tree at `average − (0.8 × margin) / quantity`. A short sits in the `UP` tree at `average + (0.8 × margin) / quantity`. The event removes the old node and inserts the new price. Quantity 0 removes it. If the last applied price already crossed the new stop, that insert fires the exit.

# 06 — Notifications

Trade events at the open are ~2k–5k/s, and most become one push, so ~5k–10k pushes/s. Price alerts are a few million rules, tens of thousands on a hot symbol, and a cross sends once. SMS quota is the ceiling. A marketing blast is a separate topic.

## Questions

1. A trade confirmation must finish in 100 ms. Does that mean the push is already on the phone?
2. `POST /orders` calls FCM and then returns. What is wrong?
3. Kafka delivers the same fill twice. What stops the second push?
4. Two workers read one `QUEUED` row. Who calls the provider, and is the row lock held during that HTTP call?
5. FCM returns a hard error. FCM times out. What does each one do, and does the SMS row move?
6. The worker dies after FCM accepted the push and before the row is `SENT`. What does the sweeper send?
7. A campaign of millions shares the fill topic. What do you split, and what still shares a row?
8. The price sits on an alert and ten ticks arrive. How many pushes go out, and does this place an order?
9. The user turned push off, and the SMS providers are all down. What does the inbox show, and what happens to the fill?
10. Which counts do you page on?

## Answers

1. No. FCM is Google's service that delivers a push to the phone. The 100 ms stops when our row is committed `QUEUED`. The call to FCM, and any SMS, happens after that. We do not control when the phone shows it.
2. The order is already committed in its own database. The order API must return without waiting for a provider. A slow FCM would make the place-order call slow, and a failed push must not roll the fill back.
3. The insert is unique on `(event_id, user_id, channel)`. The second delivery inserts nothing. A row already `SENT` is not sent again.
4. `UPDATE notifications SET status = 'SENDING' WHERE id = ? AND status = 'QUEUED'`. One worker gets 1 and owns the row. The other gets 0 and stops. The claim is committed and the lock is released before the provider call. A slow FCM must not pin the row.
5. A hard error tries the next provider on that same push row, FCM then a backup push vendor. A timeout stays on FCM and retries the same notification id. The SMS row is a different row. It is not used as the backup for push, and a failed SMS does not send the push again.
6. The row is still `SENDING`, so the sweeper calls FCM again with the same notification id. It does not jump to the backup, because FCM may already have accepted. If FCM dedupes on that id, the phone gets one push.
7. Trade and OTP go to `notification.trade`. Marketing goes to `notification.marketing`, with its own workers. A blast cannot sit in front of a fill push. Each channel is still its own `notifications` row, so a campaign and a fill for the same user do not share a send.
8. The matcher keeps the alerts for that symbol in RAM. The cross runs `UPDATE alerts SET status = 'TRIGGERED' WHERE status = 'ACTIVE'` and gets 1 once. That one event enters the same ingest as a fill. The next nine ticks match 0 rows. An alert does not place an order.
9. Push is off, so that channel has no row and no send. The SMS row goes `FAILED` and then the DLQ after every SMS provider fails. `GET /v1/notifications` still reads Postgres, so the trade confirm is in the inbox. The fill stays filled.
10. p99 until `QUEUED`, which is the 100 ms number. Rows stuck in `SENDING`. Fallback count per channel. DLQ depth per channel. Fills with no `SENT` push row.

# 07 — Payments

Pays on a heavy morning are ~100/s, with bursts of ~500/s. About one webhook per pay. A row is a few hundred bytes and holds no card data. Reconciliation polls `PENDING` attempts older than a few minutes. The PSP's rate is the limit.

## Questions

1. The user taps pay. Who reads the order row, and who does not?
2. The reservation has not expired. Does the order service keep a lock until the bank answers?
3. The browser comes back from the UPI page. Does that credit the wallet?
4. The order service called the payment API, the attempt was saved, and the response never came back. Why does it call again, and what does the payment API do?
5. The bank declined. Redis has no key for it. The user taps pay again while the reservation is still valid. What is created?
6. The bank does not answer. Do you credit, switch to the second PSP, or poll?
7. The webhook arrives twice. How does the ledger get one credit?
8. The webhook arrives before the `PENDING` row exists. What do you do with the body?
9. Redis is wiped. The user taps a key that already succeeded. Where is that success, and is the bank called?
10. Which counts do you page on?

## Answers

1. The order service reads its own order row. The reservation has expired, or the order is already confirmed, or a payment is in progress: it returns and does not call the gateway. The status is `AWAITING_PAYMENT` or `PAYMENT_FAILED` and the reservation has not expired: it sets `PAYMENT_IN_PROGRESS`, commits, releases the row lock, and only then calls the payment API with the same key. A second tap sees `PAYMENT_IN_PROGRESS` and stops. The payment API does not open the order table. Two gateway calls that still arrive together insert one open attempt. The unique key makes the second insert fail, and that call returns the `PENDING` row.
2. No. The reservation is an expiry time on the order row. The status check locks that row only long enough to read it and set `PAYMENT_IN_PROGRESS`, then releases the lock before the payment call. The seats or the stock stay reserved until the user pays or that time passes.
3. No. The redirect is the user's browser. The wallet is credited only when the PSP webhook signature checks out and the attempt moves from `PENDING` to `SUCCESS`. `GET /v1/payments/{id}` reads Postgres. The redirect URL is not the status.
4. A timeout is not proof that the call failed. The order service retries the same idempotency key. Postgres already has the `PENDING` row, so the payment API returns that same `txnId` and the bank is not called again. A second tap from the user does not get this far. The order row is already `PAYMENT_IN_PROGRESS`.
5. The order service allows the call because the bank already refused and the reservation is still valid. The payment API finds no `SUCCESS` and no open `PENDING`. It inserts a new `PENDING` attempt under the same client key, with a new `txnId` and a new provider payment id. The old `FAILED` row stays in Postgres. That key can still have only one `SUCCESS`. Redis is not written.
6. Stay `PENDING`. Do not credit. Poll PSP A with the same provider payment id. Do not call PSP B. A timeout is not a decline.
7. `UPDATE … SET status = 'SUCCESS' WHERE status = 'PENDING'` and the ledger credit are one transaction. The ledger line is unique on the provider payment id. The second webhook updates 0 rows. `payment.captured` is published from the outbox after that commit.
8. Store the payload. Do not credit. Answer 200 so the PSP retries. The `PENDING` row is supposed to exist before the user is sent to the bank. Reconciliation can attach the stored body once the row is there.
9. Redis only caches `SUCCESS` keys. A miss reads Postgres, finds the `SUCCESS` row, and returns it. The bank is not called. `FAILED` and `PENDING` are never put in Redis.
10. `PENDING` older than a few minutes. Webhook signature failures. A ledger credit whose provider id has no `SUCCESS` attempt. A `SUCCESS` attempt with no ledger line. A spike of fallbacks to the second PSP.

# 08 — Flight booking

Searches on a sale are tens of thousands a second, from the cache. One flight has about 200 seats. A few hundred holds are open at once. A hold lasts about 10 minutes. The spike is search. The last seat is the correctness problem.

## Questions

1. Two users tap the last seat. What decides who gets it, and why is that not Redis?
2. The hold gets 14A, and 14B is already taken. What is stored?
3. Search said one seat was left. The hold returns a conflict. What was wrong?
4. The user taps pay. What is committed before the payment call, and what does a second tap see?
5. The booking called the payment API, the attempt was saved, and the response never came back. What does the booking do?
6. The bank declined, and the reservation has not expired. What happens to the seats, and which id changes?
7. The 10 minutes pass while payment is still in progress. Does the sweeper free the seats?
8. The charge succeeded and the process dies before the seats are confirmed. What confirms them, and is the bank called again?
9. Where does Kafka sit in this design?
10. Which counts do you page on?

## Answers

1. `UPDATE seat SET status = 'HELD' WHERE status = 'AVAILABLE'`. One update returns 1, the other returns 0. Every seat of that flight sits on one shard. Redis holds the search list and the free count. A lost Redis key must not be what sells the seat.
2. Nothing stays held. The seats are updated in seat-id order. The first update that returns 0 releases every seat this request already held. The response is a conflict.
3. The free count in Redis was stale. The seat row is the hold. Search can be a few seconds wrong. Two bookings for one seat cannot.
4. The booking row moves to `PAYMENT_IN_PROGRESS`, the idempotency key is stored, and that commits. The row lock is released before the call to question 7. The second tap sees `PAYMENT_IN_PROGRESS` and does not call. The reservation is `expires_at` on the seat and on the booking, about 10 minutes. It is not a lock held until the bank answers.
5. The booking calls question 7 again with the same idempotency key. Question 7 returns the open attempt and the same `txnId`. The bank is not called again. The seats stay `HELD`.
6. The booking becomes `PAYMENT_FAILED`. The seats stay `HELD` until `expires_at`. The next tap may call question 7 with the same key. Question 7 mints a new `txnId`. The payment service does not read the seat table.
7. No. The sweeper frees a `HELD` seat only when `expires_at` has passed and the booking is not `PAYMENT_IN_PROGRESS`. Releasing first, and then learning the charge succeeded, is a paid booking with no seat. If question 7 later says no, then the seats are released.
8. `payment.captured` arrives after the ledger credit, or a retry of the same key finds the `txnId` already stored. The seats move from `HELD` to `CONFIRMED`. The bank is not called again. A second confirm changes 0 rows.
9. Kafka is not in front of the hold. The seat update is the decision. `payment.captured` is question 7's event, and this service consumes it to confirm. `booking.confirmed` is published from the outbox after the seats are `CONFIRMED`, and that sends the ticket.
10. A hold whose `expires_at` passed while the booking is still `PAYMENT_IN_PROGRESS`. `PAYMENT_IN_PROGRESS` older than the payment timeout. A confirmed charge whose seat is still `HELD`.

# 09 — SIP engine

~20M active SIPs. A peak date such as the 1st is ~2M debits, an average day ~700k. Those rows are ~1 GB. The bank rail takes a few thousand presentations/s, so the 2M stay queued and drain.

## Questions

1. Postgres already has the installment. Why Kafka, and what if the message is lost?
2. Why is debit in the morning and allotment in the evening, instead of one call that pulls money and books units?
3. The 1st of the month is about 2 million debits. Why are the rows inserted overnight?
4. One mandate, cap ₹50,000. Two SIPs of ₹30,000 run together. How does the second one not also hit the bank?
5. The user pauses on the due date. The row is still `SCHEDULED`. What if it is already `DEBIT_SUBMITTED`?
6. The worker dies after the bank accepted the debit. How do you retry without a second pull?
7. The debit succeeded. Allotment fails, or today's NAV is not in the table yet. Do you debit again, or use yesterday's NAV?
8. The NAV file is applied twice. How do units not double?
9. The webhook never arrives. The row sits in `DEBIT_SUBMITTED`. What do you do, and what do you not do?
10. Which three signals do you actually page on?
11. What is a mandate, and why is the Kafka key `mandate_id` rather than `user_id`?

## Answers

1. Postgres is the book. Kafka is the conveyor. Every message maps to an installment row that already exists. A lost message is republished by a sweeper that finds `SCHEDULED` past its time. A message with no row is ignored. The drain rate stays independent of the scheduler, and a slow bank is not holding the scan thread.
2. A slow bank must not sit inside a database transaction, and a late NAV must not cause a second debit. Morning moves money. Evening, after that date's NAV exists, turns `DEBITED` into units. Holdings gain units only in the `ALLOTTED` transaction.
3. The morning should be a drain, not an insert storm plus a debit storm. The scheduler inserts due cycles with unique `(sip_id, cycle_date)`. A second run of the scheduler conflicts and stops. The bank is then called at the rail's rate, not at 2 million at once.
4. Kafka key is `mandate_id`, so that mandate's SIPs are serial. `SELECT FOR UPDATE` on the mandate, check today's already-submitted total plus this ₹30,000 against ₹50,000, and set `DEBIT_SUBMITTED` in that same transaction. The first presents. The second reads the reduced cap and fails `CAP`. They never both read "₹50,000 free."
5. Still `SCHEDULED`: set `SKIPPED`. The worker sees that status and drops the message. Already `DEBIT_SUBMITTED`: the request is at the bank. This cycle finishes on the webhook. Pause starts next month. An amount change works the same way. This cycle keeps the old amount.
6. The provider key is stored in the same transaction that sets `DEBIT_SUBMITTED`, before the call. The retry sends that same key. The bank returns the existing debit. A new key would be a second pull. A definite failure is `DEBIT_FAILED`, retry next business day, cap 3, same `(sip_id, cycle_date)`. Do not insert a second installment for that date.
7. Stay `DEBITED`. Do not present again. Replay allotment once the NAV row for that date exists. `units = amount / nav`. Do not divide by yesterday's NAV and call it today. If the registrar rejects the order for good, refund that debit id once and mark `REFUNDED`. A retry of the debit is the bug.
8. `UPDATE installments SET status = 'ALLOTTED' WHERE id = ? AND status = 'DEBITED'`. The second pass matches 0 rows. Units are not added again.
9. Poll the bank with the stored provider key. Do not present a new debit for that cycle. The webhook, when it comes, moves `DEBIT_SUBMITTED` to `DEBITED` only while the row is still submitted. A second webhook changes 0 rows.
10. `DEBIT_SUBMITTED` older than the bank's usual ack. `DEBITED` still not allotted after that date's NAV is in the table. A spike of allotment updates that match 0 rows. The guard held. The spike means the file is being applied twice.
11. A mandate is the bank permission for one account: the amount Groww may pull from it in a day. That cap is a column on the mandate row. `mandate_id` puts every SIP on that permission onto one partition, so one worker reduces the remaining amount in order. `user_id` would also serialize one mandate, because the mandate belongs to one user. It would also queue that user's second mandate behind the first. The second mandate has its own cap, so those two debits run in parallel.

# 10 — IPO application

~5M applications on a hot IPO over ~3 days, ~5 GB. The spike is the last hour: ~500k new bids and modifies. UPI cannot take those on the API thread, so they drain from a queue. The allotment file is one batch of those ~5M rows.

## Questions

1. `POST` returned. Is the user allotted, and has the registrar seen the bid?
2. Two accounts, one PAN, both apply. Why can't unique `(pan, ipo_id)` live only inside a user shard?
3. The user picks cut-off. The band is ₹90–₹100. What do you block, and what do you debit if the issue price is ₹95?
4. They tap twice. The block webhook arrives twice. The worker dies after the bank accepted the block. How many holds?
5. They edit the lots before the close. They edit again after the close. A block message is still in Kafka when the window ends. What wins?
6. The allotment file is applied twice. They asked for 10 lots and got 4. They got zero. How does money move, and how does it not move twice?
7. The file says allotted, but we had already cancelled that bid. Do you take the money?
8. The block succeeded. The registrar is down. What do you retry, and when do you release?
9. The row is already `NOT_ALLOTTED`, and the release call to the bank failed. Do you reopen the application?
10. Half a million bids arrive in the last hour. Do you call UPI on the API thread? What do you page on?

## Answers

1. No. `POST` only commits `AWAITING_BLOCK` and returns. The phone should say "approve the UPI request." The registrar is called only after the bank confirms the block. A failed block never becomes a bid. Allotment is a file, a day or more later. A block is not a debit.
2. The two accounts can sit on different user shards, so each shard would allow the insert. Write a `pan_ipo` row keyed by PAN before the 202. If that insert conflicts, return the existing application. Do not create two blocks.
3. Block the top of the band, because the issue price is not known yet. Allotment debits the allotted shares at the actual issue price. The difference, here ₹5 a share, is part of the release. It is not a second charge.
4. One. Unique `(pan, ipo_id)` or the same idempotency key returns the same application. The provider key is stored before the bank call, same as a SIP debit, so a retry is the same hold. The second webhook matches 0 rows.
5. A modify is `UPDATE … WHERE version = ? AND now < close_at`. The block change uses `application_id:version`, so a crash retries that adjust, not a new application. The later version wins. After `close_at` the write is rejected. A block message that arrives late sees a closed IPO and releases. It does not sneak the bid in.
6. `UPDATE … WHERE status = 'BID_SENT'`. Debit and release sit in that same transition, so the second file changes 0 rows. Partial: debit 4 lots times the issue price, release the rest, status `ALLOTTED`. Zero shares is `NOT_ALLOTTED` and a full release. Do not store `ALLOTTED` with quantity 0.
7. No. Allotment only matches `BID_SENT`. A cancelled row is not debited. Alert. The registrar and we disagree. Do not "fix" it by taking the money.
8. Retry the registrar with the same application id. If it will not accept, release the block and mark `BID_FAILED`. Do not leave money blocked on a bid the registrar does not have.
9. No. Retry the release by the block id. Do not reopen the application and do not debit again.
10. No. `POST` writes the row. `ipo.blocks` drains at the rail's rate. The user already waits on UPI. Page on `AWAITING_BLOCK` that will die at the close, on `BLOCKED` that never became `BID_SENT`, and on money still held after a terminal allotment.

# 11 — Funds and settlement

~200k users add money on a heavy morning, ~100/s, ~500/s for a few minutes. Withdrawals are tens per second. The hot write is the order block, ~2k–5k/s at 9:15, one ledger entry on the user shard. The settlement file is one morning batch, one move per unsettled fill.

## Questions

1. The user has ₹10,000 settled, sells ₹4,000 today, and has ₹1,000 blocked on an open buy. What can they buy, and what can they withdraw?
2. The browser comes back from the PSP and the screen says success. Do you credit?
3. The add-money webhook arrives twice. It arrives before you have a deposit row. It never arrives.
4. They tap withdraw twice with the same key. Two different keys both want the last rupee. An order block wants that rupee at the same time.
5. They sell and immediately withdraw. Can they buy with today's sell instead?
6. You already debited the withdrawal. The bank says it failed. The bank says nothing. Do you reverse, send again, or both?
7. The T+1 file is applied twice. The file is late on the morning after the sell. Someone asks you to make settlement T+0.
8. The balance row, the statement, and the bank statement disagree. Which one wins?
9. Question 3 needs to block cash. Does the order service keep its own balance?
10. What do you page on?

## Answers

1. `available` is settled cash and can be withdrawn. `unsettled` is today's sell and can fund a buy, not a withdrawal. `blocked` was already taken out of those two, so do not subtract it again. Trading power is ₹10,000 + ₹4,000 = ₹14,000. Withdrawable is ₹10,000. The ₹1,000 is already out of `available`.
2. No. The deposit row is `PENDING` before the redirect. Credit only on a verified webhook, or a poll that sees the same provider id. The redirect is not a credit.
3. `PENDING → SUCCESS` once, and the ledger key is the provider payment id. The second call inserts nothing. An unknown id is stored and not credited until it matches a deposit. A lost webhook stays pending. The reconciler polls by our deposit id and credits once if the PSP says captured.
4. The same key returns the first payout. Two keys take `SELECT … FOR UPDATE` on that user's balance. The second sees what the first left. The order block uses that same row, in the same user-shard transaction as the order. They cannot both take the last rupee.
5. The withdraw reads `available` only, so it fails. A buy may take `unsettled` first and then `available`. That is trading power. The withdraw path does not look at `unsettled`.
6. A definite failure is a new credit back to `available` and the payout marked `FAILED`. Do not delete the original debit. Unknown stays `PENDING`. Poll that same payout id. Do not reverse and do not send a second payout. Reversing and paying again is how they get paid twice.
7. The move is one pair per fill id, and only if that fill is not yet settled. The second run inserts nothing. If the file is late, withdrawable cash is still yesterday's `available`. Today's sell stays `unsettled`. Say the settlement date. T+0 is a change to when that job runs, not a new ledger.
8. The statement is the ledger. If the balance row disagrees, rebuild the row from the entries. Do not patch a number with no entry. The bank is a third book, matched on provider ids. A credit with no bank line is the alert. Totals that merely look close are not a match.
9. No. The block is a ledger entry that moves `available` or `unsettled` into `blocked` in the order transaction. Release and fill are further entries. The order is not acked until that commit exists.
10. Deposits `PENDING` past the usual capture time. Payouts `PENDING` past the usual ack. Ledger sum versus the balance row. `unsettled` still sitting after that trade date's file has been applied. A withdraw that succeeded for more than `available` is the page. Rejects for "exceeds withdrawable" are a product metric.

# 12 — Instrument search and watchlist

## Questions

1. At 9:15 people type `REL`. Why not `LIKE` on Postgres, and what does the index actually return?
2. A listing or a rename commits. Who calls Elasticsearch, and what gets written?
3. Search came back with ids. Where do the symbol and the name on the screen come from?
4. `RIL` is renamed to `RELIANCE`. A watchlist had pinned `RIL`. Someone still types `RIL`. Is there a second stock?
5. A tick moves the price. Does the index change? What breaks a tie between two matches?
6. The watchlist has 50 names and live prices at 9:15. What do you read, and what do you not call?
7. Elasticsearch is down. What still works?
8. A stock lists during the day. How fast can someone search it, and how can they open it before that?
9. Rank an exact symbol, a prefix, an alias, and a one-character typo.
10. Two adds at once would make the 51st row. What do you page on?

## Answers

1. A leading-wildcard scan under the keystrokes is the outage. About 20,000 instruments fit in RAM. The inverted index maps tokens like `reli` to instrument id 1001. Elasticsearch returns ranked ids. It does not hold a document per user.
2. The master commit and the outbox are one transaction. The API does not call the search engine. The indexer upserts by `instrument_id`, so a rename replaces document 1001. It also sets Redis `instrument:{id}` with the current symbol and name. A few seconds of lag is the SLO. The commit does not wait on the index.
3. Hydrate. Redis `MGET` of those ids. A miss reads the master by primary key and fills Redis. The query cache only stores the id list for a few hundred milliseconds. Hydrate still runs, so a rename can show the new name even while that id list is briefly stale.
4. No. The watchlist row is `(user_id, instrument_id)`. It never stored the string `RIL`. The master changes the symbol, and `RIL` becomes an alias on the same document. Upsert replaces document 1001. Inserting a new doc would show two stocks, and that is a bug. The screen loads 1001 and renders `RELIANCE`.
5. No. A tick updates the quote socket only. It does not upsert Elasticsearch, refresh `instrument:{id}`, or rewrite watchlist rows. Rank is exact, then prefix, then alias. Yesterday's volume breaks a tie inside a tier. Live volume would turn every print into an index write.
6. Postgres already has the 50 ids, so skip Elasticsearch. Hydrate symbol and name the same way as search. One `subscribe` of those symbols on the question 1 socket. The next tick does not search, does not hydrate again, and does not read the watchlist.
7. Typeahead fails. Exact symbol or id still reads Postgres, including aliases. The watchlist still loads. Prices follow question 1. A stale price does not hide the names.
8. Typeahead within a few seconds, when the indexer upserts. Until then, `GET /instruments/{id}` and an exact symbol lookup on Postgres already work. The watchlist hydrates from the master, so a pinned id shows the new symbol before typeahead does.
9. Exact symbol, then prefix of symbol, then prefix of name, then alias. Fuzzy ranks below those, and only after a few characters. One character would match the whole market.
10. The count check and the insert are one transaction, so both cannot become item 51. Page on indexer lag, search errors, and a spike of exact-lookup fallback. That spike means people can already type a symbol the index does not have. Do not page on tick rate.

# 13 — News feed

100M users. A normal user follows a few hundred people. A celebrity has 10M followers. About 50M posts a day. Feed reads peak around 100k/s. A home list keeps about 800 ids. A normal post is a few hundred Redis writes after the 202. A celebrity post is one Postgres insert and zero follower-list writes.

## Questions

1. A user with 10M followers posts. Why does the 202 return before any follower feed is updated?
2. A normal user posts. What is written, and when does a follower see the id?
3. The fan-out message is lost after the post commit. Is the post gone?
4. A like, a comment, and a share all happen. Which of those rewrites the home lists?
5. The post is deleted after it was already pushed. Do you delete that id from every follower list?
6. The user unfollows someone. What happens to the ids already in Redis, and to the next post?
7. The user is on page 2 and a new post lands at the top. Why not `OFFSET`?
8. The Redis feed list is wiped. How does the home screen come back?
9. A celebrity posts and a follower opens the app. What is merged, and why is that not 10M reads?
10. Which counts do you page on?
11. A celebrity opens their own home feed. How is that feed built?

## Answers

1. Pushing that post into 10M Redis lists is a write storm, and the author would wait on it. The post row and the outbox commit, then the 202 returns. Kafka `post.created` is published after that commit, keyed by `author_id`. The fan-out worker sees the follower count is over 10k and writes nothing to follower lists. Those followers pull this author's recent ids on the next GET.
2. The same commit writes the post and the outbox. The worker `LPUSH`es the post id into each follower's `feed:{userId}` and trims the list to about 800. A follower sees it within a second or two. The author's own profile reads Postgres and does not wait for the fan-out.
3. No. The post is in Postgres. A lost message is republished from the outbox. A second delivery of the same id is one copy on read. The home list can be a second late. The post row cannot be missing.
4. A like and a comment do not rewrite home lists. They emit `user.activity`, and the rank workers update a score. The counts catch up on the card. Comments are stored by `post_id` and read on the post page. A share is a new post, so it uses the same fan-out as `POST`.
5. No. The post row becomes `DELETED`. Hydrate skips that id. The lists trim themselves. An edit is the same shape: the lists store ids, and the next hydrate reads the new body from the post row.
6. The follow row goes away, so future posts are not pushed. The next GET drops ids whose author is no longer followed. Old ids can sit in Redis until the trim. There is no scan of every feed to delete them.
7. The cursor is the last item's `(created_at, post_id)`. The next page asks for items strictly older than that. A new post at the head does not shift this page. `OFFSET` skips or repeats when the head moves.
8. Rebuild by pulling recent posts from the people you follow, capped. That is the celebrity path used for more authors. Posts are still in Postgres. There is no `(user, post)` table to restore from, because that table is the 10M-write problem.
9. The GET reads `feed:{me}`, then the recent ids of each celebrity that user follows, and merges them by time and rank score. One user follows a handful of celebrities, not 10M of them. The extra work is a few author reads, then a hydrate of about 20 posts. `DELETED` rows and unfollowed authors are dropped in that hydrate.
10. `post.created` consumer lag, which means normal feeds are late. Fan-out writes per post: a celebrity post should be near zero follower writes. Feed GET p99. Errors from the post store on hydrate. The rate of feed rebuilds, which means Redis is losing lists.
11. The same GET as anyone else. `feed:{celebrity}` already holds ids pushed by normal accounts they follow. Other celebrities they follow are pulled at read time, a handful of author lists, not their 10M followers. Their own post was never pushed into a home list. The profile read is Postgres, so they see it immediately. The 10M figure is only the fan-out that was skipped when they posted.

# 14 — Chat

100M users, about 5M sockets at the peak. About 200 gateway pods at 25k sockets each. About 50k messages/s. A group of 500 is one message row and 500 receipt rows, not 500 copies of the text.

## Questions

1. User A is on Gateway 1 and User B is on Gateway 2. User A sends "hi". How does it reach User B's socket?
2. Redis `gate:{user}` is down, or Gateway 2 dies and User B's socket is gone. Where is "hi", and how does User B get it?
3. What is a receipt, and why is it not a status column on the message?
4. User B marks "hi" read while User A is offline. Where does that tick go?
5. The app retries the send with the same client message id. How many rows are inserted?
6. The phone saw seq 5 and then seq 7. What does it ask for?
7. The app is killed. What does the push notification contain?
8. A group has 500 members, and 400 are offline. How many copies of the text are stored?
9. User B has two phones. One of them opens the chat. What do the two phones show?
10. Why is there no per-user Kafka queue of undelivered messages?
11. Which counts do you page on?

## Answers

1. Gateway 1 gives the text to the message service. That service inserts the message in Postgres, one receipt for User B at `STORED`, and the inbox preview, then acks User A with the `seq`. It reads `gate:{userB}` and gets `"Gateway 2"`. It publishes one frame on the Redis channel named `"Gateway 2"`. Gateway 2 subscribed to that channel when it booted, and the socket is in its memory, so it writes User B's socket and moves the receipt to `DELIVERED`. If the read had said `"Gateway 1"`, Gateway 1 would write its own socket and there would be no publish. The Redis read still happens.
2. The message is already in Postgres. Redis only names the gateway. It does not hold the text or the socket. If `gate:{userB}` cannot be read, there is no live publish, and the receipt stays `STORED`. If Gateway 2 dies, User B's socket is gone and that gateway id expires. The phone reconnects through the load balancer, lands on a live gateway, and that gateway writes the new name into `gate:{userB}`. The phone then calls `sync` with `afterSeq` of the last seq it has. The body comes from Postgres.
3. A receipt is one row per recipient: `STORED`, then `DELIVERED` when the socket is written, then `READ` when they open the chat. A group of 500 can have one member `READ` and another still `STORED`. One status on the message cannot say that. Two phones of the same person share one receipt.
4. The receipt row is set to `READ` immediately. User A has no socket, so nothing is published. The row waits in Postgres. User A sees the tick on the next sync, or when their gateway is registered again and the receipt event is published.
5. One. The unique key is `(conversation_id, client_message_id)`. The second insert returns the first message and the same `seq`. It does not write a second "hi".
6. `sync` with `afterSeq = 5`. Postgres returns 6, then 7, in `seq` order. The socket is not the only copy. A gap is the same call as a reconnect.
7. A wake-up only. The text is not in the push. When the app opens, it loads the message from Postgres with `afterSeq`. The inbox does not depend on the push arriving.
8. One message row. 500 receipt rows and 500 inbox updates, in that same commit. The 100 online members get a socket frame through whichever gateway `gate:{user}` names. The 400 offline members stay `STORED` and load the same row later. This is not the celebrity fan-out from the feed.
9. Both phones are in `gate:{userB}`, so both got the message. Read updates the one receipt for User B. The other phone gets a read event so its badge clears.
10. The message table is already the durable log, ordered by `seq` inside the conversation. A per-user queue would be a second copy of history. A missed live frame is repaired by `sync`, not by replaying a bus.
11. Store-to-socket lag for users Redis says are online. Receipts stuck in `STORED` for those same users. A reconnect storm of `sync` after a gateway deploy.

# 15 — Ride hailing

50,000 drivers in one city, a ping every 4 seconds, about 12,500 Redis writes/s. That is the spike. About 10,000 active trips, so the maps read Redis about 2,000 times/s. Requests are about 100/s in the rain. An offer lasts 15 seconds.

## Questions

1. What is Redis GEO, and what is it not allowed to decide?
2. Two riders want the same nearest driver. Who gets that driver?
3. Why is the driver `OFFERED` before `ON_TRIP`?
4. The rider taps request twice. How many trips start?
5. The driver's socket drops during a trip. Is the trip cancelled?
6. A ping is older than the last one, or the last ping is 40 seconds old. What happens to each?
7. The driver does not tap within 15 seconds. What is offered next?
8. The trip completes and the charge fails. Does the driver go back on that trip?
9. The rider cancels before the trip starts. What is freed?
10. Which counts do you page on?

## Answers

1. Redis GEO is the map index. Each online driver is a latitude and longitude, and a request asks who is near the pickup. A ping older than 30 seconds is skipped. It does not decide who owns the trip. That is the driver row and the trip row in Postgres. A lost GEO key must not assign the same driver twice.
2. The offer sets the driver to `OFFERED` only from `AVAILABLE`. Accept is one transaction: the driver moves to `ON_TRIP` only from that offer, and the trip sets `driver_id` only if it is still null and still `MATCHING`. The other update returns 0 and rolls back. The second rider is offered someone else.
3. The driver has to tap. Until they do, they are not on the trip, and they are not free for a second offer either. No tap by 15 seconds sets them back to `AVAILABLE`.
4. One. The idempotency key returns the same `tripId`. Dispatch starts from `trip.requested` only after that row commits.
5. No. The trip row still owns the driver. A socket drop with no trip sets the driver `OFFLINE` and removes them from GEO.
6. An older timestamp than the last ping is dropped. A driver quiet for more than 30 seconds is left out of the match. The rider's map still shows the last point it has, with that ping's timestamp.
7. That offer expires, the driver returns to `AVAILABLE`, and the next nearest driver is offered. The radius goes from 2 km to 4 km to 6 km. After a couple of minutes with nobody, the request is cancelled.
8. No. Complete stores the final fare, sets the driver `AVAILABLE`, and then payment is called with the trip id. A failed charge retries that payment. It does not put the driver back on the trip. The quote and the surge were stored at request time. The final fare can differ.
9. The trip becomes `CANCELLED` and the driver becomes `AVAILABLE` in one transaction, if one had been assigned. After the trip has started, the cancel is rejected or a fee is charged. The driver is not silently kept.
10. Time to the first offer, and time to `ASSIGNED`. Two `ON_TRIP` rows for one driver, or two drivers on one trip. That stays zero. Offers that expire. Drivers whose last ping is older than 30 seconds. A completed trip with no successful payment after the retry window.

# 16 — Food delivery

Menu reads are tens of thousands a second at lunch and come from cache. Orders are about 20/s, about 200/s at lunch. About 20,000 partners, a ping every 4 seconds, about 5,000 Redis writes/s. The restaurant has 2 minutes to accept. A partner offer lasts 15 seconds.

## Questions

1. What is the same as a ride, and what is added?
2. The customer has not paid. Does the restaurant see the order?
3. Payment succeeded and the item is gone. What happens to the money and the stock lines already taken?
4. The restaurant does not tap for 2 minutes. What status can still accept?
5. Why does dispatch wait until the food is ready?
6. Two partners tap the same ready order. Who is assigned?
7. The menu cache shows yesterday's price. What price is on the order?
8. Redis GEO is down after the order is ready. Do you scan every partner in Postgres?
9. The refund call dies after the order is cancelled. What is retried?
10. Which counts do you page on?

## Answers

1. The partner match is the ride match. The restaurant is the pickup, the customer address is the drop, and Redis GEO finds who is near. Postgres decides who got it, with the same `OFFERED` then `ON_TRIP` update. What this adds is pay before the kitchen, a stock decrement on accept, and one refund of that order id if the order dies before delivery.
2. No. The row is `PAYMENT_PENDING` until question 7 says `SUCCESS`. Then the order is `PAID` and the restaurant is told. A definite failure never reaches the kitchen. Silence stays `PAYMENT_PENDING` and the client polls the same key.
3. The stock update is `qty = qty - n` only where `qty >= n`. A 0-row update puts back the lines already taken in that attempt, leaves the order `PAID` for a reject, or cancels and refunds. The menu cache was wrong. The stock row is right. The refund key is the order id.
4. Only an order still `PAID`. The timeout or an explicit reject sets `CANCELLED` from `PAID`, then one refund. A late accept updates 0 rows.
5. The partner is matched to the restaurant when the food is `READY_FOR_PICKUP`, not when the customer pays. Offering at `PAID` leaves the partner waiting on the cook. The assign SQL is the same as a trip.
6. One transaction. The partner moves to `ON_TRIP` only from that offer, and `rider_id` is set only if it is still null and the order is still `READY_FOR_PICKUP`. The other tap returns 0.
7. The prices and names copied onto the order at place time. The live menu can change after that. Refunds and the kitchen use the snapshot.
8. No. Ready orders wait. A lost GEO key stops new offers. An order that already has a partner still delivers. Status is always available from the order row, even if the socket and the push are late.
9. The same order id, until the refund is `SUCCESS`. The order stays `CANCELLED`. A second refund event hits that same key and does not pay the customer twice.
10. Paid orders with no restaurant decision after 2 minutes. Refunds that are not `SUCCESS`. Ready orders with no partner. Two partners on one order. That stays zero. Menu cache versus the snapshot is not a page. The snapshot already won.

# 17 — URL shortener

About 100 redirects per create. Redirects are about 1,000/s average and about 10,000/s at the peak. Creates are about 10/s, about 100/s at the peak. A row is about 500 bytes, so about 1M new rows a day is about 1 GB. The counter row is updated about once per 1,000 creates.

## Questions

1. How does every node take a unique integer without talking to the other nodes?
2. The node restarts while it still holds part of its block. Which URLs are lost?
3. The client sends an alias that is already taken. What is stored?
4. Why is the redirect 302?
5. One link is suddenly most of the traffic. How many Redis keys is that?
6. Postgres is down. Which codes still redirect?
7. The click event is lost. Is the destination wrong?
8. The same idempotency key creates again. The same alias is raced by two clients. What stops each?
9. Why is the code not a hash of the long URL?
10. Which counts do you page on?

## Answers

1. One Postgres row is the counter. A node runs `UPDATE counter SET next = next + 1000 RETURNING next`. Postgres locks that row, so the next node cannot run the update until this one commits. If `next` was 5000, this node receives 6000 and owns 5000 through 5999 in memory. The next node receives 7000 and owns 6000 through 6999. The nodes never send each other a number. After the block is taken, each new URL uses the next integer, encoded as base62, and that row is inserted in Postgres. The counter row is touched once per 1,000 URLs.
2. None of the ones already inserted. The memory only holds the unused integers. If the node died at 5010, the rows 5000 through 5010 still redirect. 5011 through 5999 were never a URL. They are skipped and never reused. The next node starts at 6000.
3. Nothing new. The alias is the same unique column as a generated code. Taken means 409. The long URL is not stored under a different code unless the client asks again without that alias.
4. So the browser comes back to us on the next click. A 301 can be remembered by the browser, the click count stops, and a delete still looks live on that browser. Expiry and delete then work on the next visit.
5. One key for that code. If that key is too hot for one Redis node, the redirect process keeps the Location in its own memory for a few seconds and stops asking Redis on every hit. The string is not split across shards. Clicks are spread across Kafka and summed later.
6. Codes already in Redis still 302. A miss returns 503. It is not redirected from a guess. Creates wait for the primary. A node that already holds a block can finish that block.
7. No. The 302 is chosen from the row before the click is published. A lost event is a missing count. The destination does not change, and the visitor is not blocked on the counter.
8. The same idempotency key returns the first code. Two different clients racing for one alias hit the unique index. One insert wins. A generated code collides only if a block were issued twice, and that insert would still fail on the primary key.
9. A hash of the URL is one code for one URL, so two users cannot have two names for the same address, and a custom alias does not fit. The counter gives a new integer per create. The alias, when the client sends one, skips the counter and uses that string in the same column.
10. Redirect p99, split by cache hit and miss. A falling hit ratio, because Postgres load follows it. 503s, which are us, separately from 404s, which are bad codes. Click-consumer lag should not move the redirect p99. Counter updates should be about the creates divided by 1,000.

# 18 — YouTube

Uploads are about 10/s. An original is about 100 to 500 MB and goes to object storage in 16 MB parts. Playback for about 1M concurrent viewers, at about 1 Mbps each, is about 1 Tbps, and that pipe is the CDN. A view is one event after about 30 seconds watched. The manifest is cached at the edge for about 60 seconds.

## Questions

1. The original file is in storage and the row is `UPLOADED`. Can the player have a URL yet?
2. The upload dies at 40%. What is sent again?
3. Complete is called twice, or called before the object exists. How many transcode jobs start?
4. Transcode fails after writing nothing. Is a new upload required?
5. Who chooses 1080, 720, or 480?
6. A new video is popular. What does the origin see, compared with the viewers?
7. A million people press play. When is a view counted, and does that insert happen on the play request?
8. When do the home feed and search learn about the video?
9. The video is taken down while people are watching. What stops?
10. Which counts do you page on?

## Answers

1. No. `GET` returns a CDN manifest URL only when the row is `READY` and the viewer is allowed. `UPLOADING`, `PROCESSING`, `FAILED`, and `BLOCKED` include none. The original file is not a playable rendition.
2. The missing parts only. The same video id and the same upload id are returned for the same idempotency key. A part that already returned 200 is not sent again. The bytes go to object storage on a pre-signed URL. They do not pass through the API.
3. One, and only if the object is actually complete. Complete sets `UPLOADED` from `UPLOADING` and writes the outbox in that commit. A second call returns the current status. An early call finds no object, so there is no `READY` and no job.
4. No. The original stays in storage. The worker moves `UPLOADED` to `PROCESSING` with one update, so a second worker gets 0 rows. It writes the 1080, 720, and 480 segments and one manifest, then sets `READY`. A failure retries that job. After the retries the row is `FAILED`.
5. The player. The API hands it the manifest URL. The player picks a rendition per segment from its buffer and bandwidth. A CDN miss for a segment falls through to object storage.
6. One fill per edge that does not have the segment yet, not one fill per viewer. Later viewers hit that edge. About 1 Tbps of viewing does not arrive at the bucket.
7. After about 30 seconds watched, one event with its own id. Kafka spreads those events. The consumer increments Redis and drops a duplicate event id. A flush writes the total onto the video row. The play request does not insert the count. A lagging counter does not stop playback.
8. After `video.ready`, and only if the video is public. That event is question 13's fan-out of this video id and question 12's index. Unlisted or private goes to neither. Search and the feed can lag. The watch page reads the row.
9. The row is `BLOCKED` immediately and the Redis metadata key is deleted, so `GET` returns no manifest. The CDN prefix for that video is purged. The manifest lived about 60 seconds at the edge, so a slow purge still stops new sessions on that order. A segment URL already signed dies when that signature ends.
10. Transcode queue depth, which is the wait before `READY`. Watch errors on videos that are `READY`. View-consumer lag. The play p99 should not follow it. Takedowns whose CDN prefix is still being served after the purge window.

# 19 — Google Docs

A busy document has tens of editors, and the room is sized for a few hundred. A person types well under 10 characters a second, and a paste is one op. The ack is after the insert, aimed under about 200 ms. A snapshot is written about every 500 revisions. Cursors are about 10 updates a second and are not rows.

## Questions

1. The text is `cat` at revision 5. Two people both insert one character at index 1. What is the text, and which revision does each insert become?
2. Why is the ack after the Postgres insert, and why is the text not put on Kafka first?
3. The client retries the same op id. How many revisions are appended?
4. The socket drops. What does the client send to catch up?
5. Why write a snapshot every 500 revisions if the log is already the save?
6. Fifty cursors are moving. Do those updates go into the op log?
7. Two writers both try to append the next revision during a failover. Who wins?
8. The Redis frame to the other gateway is dropped. How does that editor get the op?
9. A comment is added on a word. Does it go through the same transform as an insert?
10. Which counts do you page on?

## Answers

1. The first append wins revision 6 and inserts `X`, so the text is `cXat`. The second op still says it was based on revision 5, so the server transforms it against revision 6 and moves its index from 1 to 2. Revision 7 inserts `Y`. The text is `cXYat`. Neither insert replaces the other.
2. A revision exists only after the row is committed. The ack returns that server revision and the op as it was stored. Kafka in front of the log would acknowledge a keystroke that might not be in the history. The log is the save. Other gateways hear the committed op on the Redis channel for this document, the same hop as chat.
3. One. The unique key is `(doc_id, client_id, client_op_id)`. The retry returns the original server revision. It does not append a second copy of that keystroke.
4. The last revision it has seen, as `after_revision`. The server sends the snapshot at or below that point only if the client does not have it, then the ops after that revision, in order. The client's own op ids clear its pending queue. Anything still pending is sent again. This is the same idea as chat's `afterSeq`.
5. Open would otherwise replay every op since the document was created. The snapshot is the document at revision N, stored as an object, and the pointer sits on the document row. Open loads that snapshot and applies the tail. If the snapshot job fails, open replays a longer tail from the older snapshot. The log is still complete.
6. No. Presence is a Redis message with a short TTL, throttled to about 10 updates a second per cursor. A dropped cursor frame is not replayed. Putting cursors in the log would fill the history with movements that are not edits.
7. The unique key `(doc_id, server_revision)` lets one insert commit. The loser reloads the head, transforms its op against the revisions it missed, and retries. Both edits remain. The document stays one sequence. It is not split across writers.
8. The same catch-up as a dropped socket. The op is already in Postgres. The other editor asks for everything after the last revision it applied. Redis is the live hop, not the history.
9. No. A comment is its own row, anchored to a place in the document. It can be broadcast so the room sees it appear. It is not an insert or a delete, so it is not run through that transform. The text log stays insert and delete.
10. Op ack p99, which is the typing latency. Reconnects that ask for a long tail, which means snapshots are too rare or clients stayed offline. The gap between the snapshot revision and the latest revision. Unique conflicts on `client_op_id`, which should return the old revision rather than grow the log. Presence drops should not move the text ack p99.


