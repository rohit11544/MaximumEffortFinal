# 17 — Transactional key-value store

**Grow-sized** nested transactions (no TTL). Full reference: [`MaximumEffort/TransactionalKVStore`](../../../TransactionalKVStore/) · TTL-only sibling ideas in [`04-scalable-cache`](../04-scalable-cache/).

| Piece | Role |
|-------|------|
| `GlobalKeyValueStore` | Committed `Map` + `ReentrantReadWriteLock` |
| `TransactionalKeyValueStore` | `begin` / `commit` / `rollback`, `ThreadLocal` stack |
| `TOMBSTONE` | `remove` inside txn without touching global until root commit |

**Removed vs ME reference (on purpose):** `KeyValueStore` interface, `ValueNode`, `DelayQueue`, cleaner thread, `put(..., ttlMillis)`, debug prints.

```bash
javac TransactionalKVStore.java TransactionalKVStoreTest.java && java TransactionalKVStoreTest
```

Footer in `TransactionalKVStore.java` — vs **04**, vs ME, MVCC one-liner.
