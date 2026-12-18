# 04 — Scalable cache

**Source:** [LC 6683943](https://leetcode.com/discuss/post/6683943/groww-sde-ii-bengaluru-april25-by-a2sh8u-1nvq/) — say **EvictionPolicy** early.

## MVP API

`get`, `put` / `put(key, value, ttlMs)`, `remove`, `shutdown` — `maxSize` + `EvictionKind` in ctor.

## OCP

`EvictionPolicy` + `EvictionPolicyFactory`; TTL sweeper (`DelayQueue` + daemon thread).

## Run

`javac ScalableCache.java ScalableCacheTest.java && java ScalableCacheTest`
