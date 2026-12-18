# 13 — Payment gateway

**Source:** `MaximumEffort/PaymentGateway/` — aligned with order orchestration in **14/15**.

## MVP

`processPayment(idempotencyKey, orderId, amount, method)`  
**PaymentStore** — `db` = all attempts; `successCache` = SUCCESS idempotency only (no FAILED in cache).
`BankAdapter` + ordered fallback (Razorpay demo)

## Idempotency rule

| Outcome | Stored in idempotency index? | Same key again |
|---------|------------------------------|----------------|
| SUCCESS | Yes (cache + DB) | Return cached — no double charge |
| FAILED | No (only in txn ledger) | New PSP attempt — new TXN |

## Run

```bash
cd lld/grow/13-payment-gateway
javac PaymentGateway.java PaymentGatewayTest.java && java PaymentGatewayTest
```

## Order service (14/15)

Calls gateway only after hold + `AWAITING_PAYMENT` / `PAYMENT_FAILED`. See footer in `PaymentGateway.java`.
