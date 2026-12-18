import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Grow #17 — Transactional in-memory KV (no TTL; see MaximumEffort/TransactionalKVStore for TTL).
 * Global map + RWLock; per-thread txn stack; tombstone delete; nested commit merges to parent.
 *
 *   javac TransactionalKVStore.java && java TransactionalKVStore
 */

// ========== committed store ==========

class GlobalKeyValueStore {
    private final Map<String, String> data = new HashMap<>();
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    String get(String key) {
        lock.readLock().lock();
        try {
            return data.get(key);
        } finally {
            lock.readLock().unlock();
        }
    }

    void put(String key, String value) {
        lock.writeLock().lock();
        try {
            data.put(key, value);
        } finally {
            lock.writeLock().unlock();
        }
    }

    void remove(String key) {
        lock.writeLock().lock();
        try {
            data.remove(key);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** Root commit: one write pass (multi-key atomic visibility). */
    void applyBatch(Map<String, Object> batch, Object tombstone) {
        lock.writeLock().lock();
        try {
            for (Map.Entry<String, Object> e : batch.entrySet()) {
                if (e.getValue() == tombstone) {
                    data.remove(e.getKey());
                } else {
                    data.put(e.getKey(), (String) e.getValue());
                }
            }
        } finally {
            lock.writeLock().unlock();
        }
    }
}

// ========== txn facade ==========

class TransactionalKeyValueStore {
    private static final Object TOMBSTONE = new Object();

    private final GlobalKeyValueStore global = new GlobalKeyValueStore();
    private final ThreadLocal<Deque<Map<String, Object>>> txnStack =
            ThreadLocal.withInitial(ArrayDeque::new);

    void begin() {
        txnStack.get().push(new HashMap<>());
    }

    String get(String key) {
        Deque<Map<String, Object>> stack = txnStack.get();
        if (stack.isEmpty()) {
            return global.get(key);
        }
        for (Map<String, Object> layer : stack) {
            if (!layer.containsKey(key)) {
                continue;
            }
            Object val = layer.get(key);
            return val == TOMBSTONE ? null : (String) val;
        }
        return global.get(key);
    }

    void put(String key, String value) {
        Deque<Map<String, Object>> stack = txnStack.get();
        if (stack.isEmpty()) {
            global.put(key, value);
            return;
        }
        stack.peek().put(key, value);
    }

    void remove(String key) {
        Deque<Map<String, Object>> stack = txnStack.get();
        if (stack.isEmpty()) {
            global.remove(key);
            return;
        }
        stack.peek().put(key, TOMBSTONE);
    }

    void commit() {
        Deque<Map<String, Object>> stack = txnStack.get();
        if (stack.isEmpty()) {
            throw new IllegalStateException("No active transaction");
        }
        Map<String, Object> current = stack.pop();
        if (!stack.isEmpty()) {
            stack.peek().putAll(current);
            return;
        }
        global.applyBatch(current, TOMBSTONE);
    }

    void rollback() {
        if (txnStack.get().isEmpty()) {
            throw new IllegalStateException("No active transaction");
        }
        txnStack.get().pop();
    }
}

// ========== demo ==========

public class TransactionalKVStore {
    public static void main(String[] args) {
        TransactionalKeyValueStore store = new TransactionalKeyValueStore();

        store.put("balance", "1000");

        store.begin();
        store.put("balance", "900");
        store.put("note", "debit-pending");

        store.begin();
        store.remove("note");
        System.out.println("inner txn note=" + store.get("note"));
        store.rollback();
        System.out.println("after rollback note=" + store.get("note"));

        store.commit();
        System.out.println("committed balance=" + store.get("balance"));
        System.out.println("committed note=" + store.get("note"));
    }
}

/*
 * --- MVP (this file) ---
 * GlobalKeyValueStore: HashMap + ReentrantReadWriteLock (like 04 cache engine, no eviction/TTL).
 * TransactionalKeyValueStore: ThreadLocal Deque<Map> stack; get walks top→bottom then global.
 * remove in txn → TOMBSTONE in top layer (masks lower layers + global until commit/rollback).
 * Nested commit → putAll into parent; root commit → applyBatch under one write lock.
 *
 * --- Concurrent transactions (ThreadLocal) ---
 * Each thread has its own txn stack; others read committed global only until you root-commit.
 * That supports many open txns in parallel when they touch different keys — fine in practice.
 * Same key from two threads (both read global → both write → both commit) → lost update
 * (last commit wins; two debits on one balance of 100 can both “ succeed”). This design does
 * NOT prevent that. It works well when txns do not conflict on the same keys.
 *
 * --- Production fixes (say in debrief; not coded here) ---
 * Per-key lock: before read/modify/write on a key, lock that key until commit or rollback;
 * another txn on the same key waits (same idea as per-wallet lock in 02-wallet-ledger).
 * Optimistic locking: store (value, version) per key; on root commit, apply only if global
 * version still matches what this txn read — if changed, rollback the whole txn and retry.
 *
 * --- vs 04-scalable-cache ---
 * 04 = immediate put/get + eviction policy. This = uncommitted writes isolated per thread until commit.
 *
 * --- vs MaximumEffort/TransactionalKVStore ---
 * Same txn stack + tombstone; ME adds ValueNode, DelayQueue TTL, KeyValueStore interface.
 *
 * --- Follow-ups (verbal) ---
 * MVCC / WAL / Raft only if interviewer pushes distributed or scale (names only).
 */
