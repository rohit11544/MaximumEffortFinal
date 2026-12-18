# 07 — Rate limiter

**Grow official syllabus** · Strategy pattern.

## MVP

`allowRequest(userId, ipAddress)` → boolean · limit by **user** or **IP** · token bucket / sliding window log / fixed window · optional per-user strategy override

## Run

`javac RateLimiter.java && java RateLimiter`
