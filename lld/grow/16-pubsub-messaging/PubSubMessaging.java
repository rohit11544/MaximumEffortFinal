import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Grow #16 — Kafka-shaped pub-sub (in-memory broker).
 * Topic → partitions (append log) → consumer group (offsets + rebalance) → pull poll + commit.
 *
 *   javac PubSubMessaging.java && java PubSubMessaging
 */

// ========== log record ==========

class Message {
    final String key;
    final String payload;
    final long offset;

    Message(String key, String payload, long offset) {
        this.key = key;
        this.payload = payload;
        this.offset = offset;
    }
}

// ========== partition log ==========

class Partition {
    private final int id;
    private final List<Message> log = new ArrayList<>();
    private final AtomicLong nextOffset = new AtomicLong();
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    Partition(int id) {
        this.id = id;
    }

    int getId() {
        return id;
    }

    long append(String key, String payload) {
        lock.writeLock().lock();
        try {
            long off = nextOffset.getAndIncrement();
            log.add(new Message(key, payload, off));
            return off;
        } finally {
            lock.writeLock().unlock();
        }
    }

    List<Message> read(long fromOffset, int batchSize) {
        lock.readLock().lock();
        try {
            List<Message> batch = new ArrayList<>();
            for (Message m : log) {
                if (m.offset >= fromOffset) {
                    batch.add(m);
                    if (batch.size() >= batchSize) {
                        break;
                    }
                }
            }
            return batch;
        } finally {
            lock.readLock().unlock();
        }
    }
}

// ========== topic (partition pick = hash(key) % n) ==========

class Topic {
    private final String name;
    private final List<Partition> partitions = new ArrayList<>();

    Topic(String name, int partitionCount) {
        this.name = name;
        for (int i = 0; i < partitionCount; i++) {
            partitions.add(new Partition(i));
        }
    }

    String getName() {
        return name;
    }

    int partitionCount() {
        return partitions.size();
    }

    Partition pickPartition(String key) {
        int n = partitions.size();
        int idx = key == null ? 0 : Math.floorMod(key.hashCode(), n);
        return partitions.get(idx);
    }

    Partition getPartition(int id) {
        return partitions.get(id);
    }
}

// ========== consumer group (offsets + round-robin assignment) ==========

class ConsumerGroup {
    private final String topicName;
    private final List<String> memberIds = new ArrayList<>();
    /** Kafka-style: each member gets the partition ids it should poll. */
    private final Map<String, Set<Integer>> partitionsByConsumer = new HashMap<>();
    private final Map<Integer, AtomicLong> committedOffsets = new ConcurrentHashMap<>();

    ConsumerGroup(String topicName) {
        this.topicName = topicName;
    }

    String getTopicName() {
        return topicName;
    }

    void addMember(String consumerId) {
        memberIds.add(consumerId);
    }

    void rebalance(int partitionCount) {
        if (memberIds.isEmpty()) {
            throw new IllegalStateException("No members in group for topic " + topicName);
        }
        partitionsByConsumer.clear();
        for (String memberId : memberIds) {
            partitionsByConsumer.put(memberId, new HashSet<>());
        }
        for (int p = 0; p < partitionCount; p++) {
            String memberId = memberIds.get(p % memberIds.size());
            partitionsByConsumer.get(memberId).add(p);
        }
    }

    Set<Integer> assignedPartitions(String consumerId) {
        Set<Integer> assigned = partitionsByConsumer.get(consumerId);
        return assigned == null ? Collections.emptySet() : assigned;
    }

    long committedOffset(int partition) {
        return committedOffsets.computeIfAbsent(partition, k -> new AtomicLong(0)).get();
    }

    void commitOffset(int partition, long offset) {
        committedOffsets.computeIfAbsent(partition, k -> new AtomicLong()).set(offset);
    }
}

// ========== broker facade ==========

class MessagingBroker {
    private final Map<String, Topic> topics = new ConcurrentHashMap<>();
    private final Map<String, ConsumerGroup> groups = new ConcurrentHashMap<>();

    void createTopic(String name, int partitions) {
        topics.put(name, new Topic(name, partitions));
    }

    void createConsumerGroup(String groupId, String topicName) {
        if (!topics.containsKey(topicName)) {
            throw new IllegalArgumentException("Unknown topic: " + topicName);
        }
        groups.put(groupId, new ConsumerGroup(topicName));
    }

    void joinGroup(String groupId, String consumerId) {
        requireGroup(groupId).addMember(consumerId);
    }

    void rebalance(String groupId) {
        ConsumerGroup group = requireGroup(groupId);
        group.rebalance(topics.get(group.getTopicName()).partitionCount());
    }

    long publish(String topic, String key, String payload) {
        return topics.get(topic).pickPartition(key).append(key, payload);
    }

    List<Message> poll(String topic, int partition, long fromOffset, int batchSize) {
        return topics.get(topic).getPartition(partition).read(fromOffset, batchSize);
    }

    List<Message> pollAssigned(String groupId, String consumerId, int batchSize) {
        ConsumerGroup group = requireGroup(groupId);
        Topic topic = topics.get(group.getTopicName());
        List<Message> out = new ArrayList<>();
        for (int p : group.assignedPartitions(consumerId)) {
            long offset = group.committedOffset(p);
            List<Message> batch = poll(topic.getName(), p, offset, batchSize);
            out.addAll(batch);
            if (!batch.isEmpty()) {
                Message last = batch.get(batch.size() - 1);
                group.commitOffset(p, last.offset + 1);
            }
        }
        return out;
    }

    long getCommittedOffset(String groupId, int partition) {
        return requireGroup(groupId).committedOffset(partition);
    }

    void commitOffset(String groupId, int partition, long offset) {
        requireGroup(groupId).commitOffset(partition, offset);
    }

    private ConsumerGroup requireGroup(String groupId) {
        ConsumerGroup group = groups.get(groupId);
        if (group == null) {
            throw new IllegalArgumentException("Unknown group: " + groupId);
        }
        return group;
    }
}

class Producer {
    private final MessagingBroker broker;

    Producer(MessagingBroker broker) {
        this.broker = broker;
    }

    void send(String topic, String key, String payload) {
        broker.publish(topic, key, payload);
    }
}

// ========== demo ==========

public class PubSubMessaging {
    public static void main(String[] args) {
        MessagingBroker broker = new MessagingBroker();
        broker.createTopic("trade-events", 2);

        Producer producer = new Producer(broker);
        producer.send("trade-events", "user-A", "ORDER_PLACED");
        producer.send("trade-events", "user-B", "ORDER_PAID");
        producer.send("trade-events", "user-A", "ORDER_FILLED");

        String groupId = "ledger-workers";
        broker.createConsumerGroup(groupId, "trade-events");
        broker.joinGroup(groupId, "worker-1");
        broker.joinGroup(groupId, "worker-2");
        broker.rebalance(groupId);

        for (Message m : broker.pollAssigned(groupId, "worker-1", 10)) {
            System.out.println("worker-1: " + m.payload);
        }
        for (Message m : broker.pollAssigned(groupId, "worker-2", 10)) {
            System.out.println("worker-2: " + m.payload);
        }

        producer.send("trade-events", "user-C", "WITHDRAWAL");
        System.out.println("second poll worker-1=" + broker.pollAssigned(groupId, "worker-1", 10).size());
        System.out.println("second poll worker-2=" + broker.pollAssigned(groupId, "worker-2", 10).size());
    }
}

/*
 * --- MVP (this file) ---
 * In-memory broker: Topic → N partitions (append-only log + offset).
 * Producer: key → partition via hash % N (ordering per key within one partition).
 * Consumer group: shared committed offset per partition; rebalance → Map<consumerId, Set<partition>>.
 * Pull model: poll from committed offset; advance offset after batch (at-least-once if you commit after process).
 *
 * --- Grow / Kafka debrief (verbal) ---
 * Real Kafka: segments on disk, replication, ISR, __consumer_offsets topic, coordinator.
 * Use cases at Grow: trade fills, payment status, async notifications — consumers must be idempotent (see 13).
 *
 * --- Extension (don’t code in 90 min unless asked) ---
 * Custom partitioner; sticky assign; manual commit vs auto; dead-letter topic; retention/compaction.
 *
 * --- vs 06-notification ---
 * 06 = fan-out to channels (push). This = durable log + competing consumers in a group (pull).
 */
