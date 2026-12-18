# 10 — Price alerts

**Grow / HireStepX** — notify only (not GTT order).

## MVP

`addAlert(userId, symbol, ABOVE|BELOW, thresholdCents)` · `onTick(symbol, ltp)` → user ids · per-symbol lock

## Run

`javac PriceAlerts.java && java PriceAlerts`
