# 16 — Pub-sub / Kafka-shaped broker

**Grow-sized** in-memory broker (not a full Kafka clone). Deeper reference: [`MaximumEffort/PubSubMessagingQueue`](../../../PubSubMessagingQueue/).

| Piece | Responsibility |
|-------|----------------|
| `Topic` | N partitions; route `key` → `hash(key) % N` |
| `Partition` | Append-only log, monotonic offset |
| `MessagingBroker` | Topics, groups, publish, poll, rebalance |
| `ConsumerGroup` | Per-partition committed offset; round-robin assign |
| `Producer` | Client `send(topic, key, payload)` |

**Interview flow:** diagram broker + topic/partitions + one consumer group → code publish + poll + commit → debrief at-least-once + idempotent consumer (link **13**).

```bash
javac PubSubMessaging.java PubSubMessagingTest.java && java PubSubMessagingTest
```

Footer in `PubSubMessaging.java` — MVP vs real Kafka vs **06-notification**.
