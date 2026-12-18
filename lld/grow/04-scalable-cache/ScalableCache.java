import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

enum EvictionKind { FIFO, LRU, LFU }

class CacheEntry<V> {
    final V value;
    final long expireAt;

    CacheEntry(V value, long expireAt) {
        this.value = value;
        this.expireAt = expireAt;
    }
}

/** Scheduled expiry; compareTo orders by expireAt only (not wall clock inside compareTo). */
class ExpiryKey<K> implements Delayed {
    final K key;
    final long expireAt;

    ExpiryKey(K key, long expireAt) {
        this.key = key;
        this.expireAt = expireAt;
    }

    @Override
    public long getDelay(TimeUnit unit) {
        return unit.convert(expireAt - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public int compareTo(Delayed other) {
        return Long.compare(this.expireAt, ((ExpiryKey<?>) other).expireAt);
    }
}

interface EvictionPolicy<K> {
    void onPut(K key);
    void onGet(K key);
    void onRemove(K key);
    K evictKey();
}

class FifoEviction<K> implements EvictionPolicy<K> {
    private final Deque<K> insertionOrder = new ArrayDeque<>();

    @Override public void onPut(K key) { insertionOrder.addLast(key); }
    @Override public void onGet(K key) { }
    @Override public void onRemove(K key) { insertionOrder.remove(key); }
    @Override public K evictKey() { return insertionOrder.pollFirst(); }
}

/**
 * accessOrder=true: list head = LRU, tail = MRU. (16, 0.75f) = JDK hash-table tuning, not cache maxSize.
 */
class LruEviction<K> implements EvictionPolicy<K> {
    private final LinkedHashMap<K, Boolean> accessOrder = new LinkedHashMap<>(16, 0.75f, true);

    @Override public void onPut(K key) { accessOrder.put(key, Boolean.TRUE); }
    @Override public void onGet(K key) { accessOrder.get(key); }
    @Override public void onRemove(K key) { accessOrder.remove(key); }
    @Override public K evictKey() {
        for (K victim : accessOrder.keySet()) {
            accessOrder.remove(victim);
            return victim;
        }
        return null;
    }
}

class LfuEviction<K> implements EvictionPolicy<K> {
    private final Map<K, Integer> keyToFreq = new HashMap<>();
    private final Map<Integer, LinkedHashSet<K>> freqToKeys = new HashMap<>();
    private int minFreq = 0;

    @Override public void onPut(K key) { bump(key); }
    @Override public void onGet(K key) {
        if (keyToFreq.containsKey(key)) bump(key);
    }

    @Override public void onRemove(K key) {
        Integer f = keyToFreq.remove(key);
        if (f == null) return;
        LinkedHashSet<K> bucket = freqToKeys.get(f);
        if (bucket != null) {
            bucket.remove(key);
            if (bucket.isEmpty()) {
                freqToKeys.remove(f);
                if (f == minFreq) advanceMinFreq();
            }
        }
    }

    @Override public K evictKey() {
        LinkedHashSet<K> bucket = freqToKeys.get(minFreq);
        if (bucket == null || bucket.isEmpty()) return null;
        for (K victim : bucket) {
            bucket.remove(victim);
            keyToFreq.remove(victim);
            if (bucket.isEmpty()) {
                freqToKeys.remove(minFreq);
                advanceMinFreq();
            }
            return victim;
        }
        return null;
    }

    private void bump(K key) {
        int f = keyToFreq.getOrDefault(key, 0);
        if (f > 0) {
            freqToKeys.get(f).remove(key);
            if (freqToKeys.get(f).isEmpty() && f == minFreq) {
                advanceMinFreq();
            }
        }
        int nf = f + 1;
        keyToFreq.put(key, nf);
        freqToKeys.computeIfAbsent(nf, x -> new LinkedHashSet<>()).add(key);
        if (f == 0) minFreq = 1;
    }

    private void advanceMinFreq() {
        while (!freqToKeys.containsKey(minFreq) || freqToKeys.get(minFreq).isEmpty()) {
            minFreq++;
        }
    }
}

class EvictionPolicyFactory {
    static <K> EvictionPolicy<K> policyFactory(EvictionKind kind) {
        switch (kind) {
            case FIFO: return new FifoEviction<>();
            case LRU: return new LruEviction<>();
            case LFU: return new LfuEviction<>();
            default: throw new IllegalArgumentException("kind");
        }
    }
}

class Cache<K, V> {
    private static final long NO_EXPIRE = Long.MAX_VALUE;

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<K, CacheEntry<V>> cacheRegistry = new HashMap<>();
    private final DelayQueue<ExpiryKey<K>> expiryQueue = new DelayQueue<>();
    private final EvictionPolicy<K> evictionPolicy;
    private final int maxSize;
    private final Thread sweeper;

    Cache(EvictionPolicy<K> evictionPolicy, int maxSize) {
        this.evictionPolicy = evictionPolicy;
        this.maxSize = maxSize;
        sweeper = new Thread(this::runSweeper, "cache-ttl-sweeper");
        sweeper.setDaemon(true);
        sweeper.start();
    }

    /**
     * Demo/lifecycle: interrupt wakes sweeper from DelayQueue.take(); join waits briefly so the
     * thread exits before JVM teardown. Production: hook on app stop — interrupt, join (or
     * ExecutorService.awaitTermination), drain queue; ensure runSweeper restores interrupt flag
     * and exits the loop (see InterruptedException handler).
     */
    void shutdown() throws InterruptedException {
        sweeper.interrupt();
        sweeper.join(2_000);
    }

    private void runSweeper() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                ExpiryKey<K> task = expiryQueue.take();
                lock.lock();
                try {
                    removeIfExpired(task.key);
                } finally {
                    lock.unlock();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void dropKey(K key) {
        if (cacheRegistry.remove(key) != null) {
            evictionPolicy.onRemove(key);
        }
    }

    /** Remove only when expireAt <= now — stale DelayQueue task after re-put skips (entry has newer TTL). */
    private void removeIfExpired(K key) {
        CacheEntry<V> entry = cacheRegistry.get(key);
        if (entry == null || entry.expireAt > System.currentTimeMillis()) {
            return;
        }
        dropKey(key);
    }

    private void scheduleExpiry(K key, long expireAt) {
        if (expireAt != NO_EXPIRE) {
            expiryQueue.offer(new ExpiryKey<>(key, expireAt));
        }
    }

    void remove(K key) {
        lock.lock();
        try {
            dropKey(key);
        } finally {
            lock.unlock();
        }
    }

    void put(K key, V value) {
        put(key, value, 0);
    }

    /** ttlMs > 0 schedules expiry; 0 = no TTL. */
    void put(K key, V value, long ttlMs) {
        lock.lock();
        try {
            if (!cacheRegistry.containsKey(key)) {
                while (cacheRegistry.size() >= maxSize && maxSize > 0) {
                    K evict = evictionPolicy.evictKey();
                    if (evict != null) cacheRegistry.remove(evict);
                }
            }
            long expireAt = ttlMs > 0 ? System.currentTimeMillis() + ttlMs : NO_EXPIRE;
            cacheRegistry.put(key, new CacheEntry<>(value, expireAt));
            scheduleExpiry(key, expireAt);
            evictionPolicy.onPut(key);
        } finally {
            lock.unlock();
        }
    }

    V get(K key) {
        lock.lock();
        try {
            CacheEntry<V> entry = cacheRegistry.get(key);
            if (entry == null) return null;
            evictionPolicy.onGet(key);
            return entry.value;
        } finally {
            lock.unlock();
        }
    }
}

public class ScalableCache {

    public static void main(String[] args) throws InterruptedException {
        Cache<String, String> lru = new Cache<>(
                EvictionPolicyFactory.policyFactory(EvictionKind.LRU), 2);
        lru.put("a", "1");
        lru.put("b", "2");
        lru.get("a");
        lru.put("c", "3");
        System.out.println("LRU get a=" + lru.get("a") + " get b=" + lru.get("b"));

        Cache<String, String> ttlCache = new Cache<>(
                EvictionPolicyFactory.policyFactory(EvictionKind.LRU), 10);
        ttlCache.put("hot", "data", 150);
        System.out.println("ttl before=" + ttlCache.get("hot"));
        Thread.sleep(200);
        System.out.println("ttl after=" + ttlCache.get("hot"));
        ttlCache.shutdown();
    }
}

/*
 * --- MVP API ---
 * get, put (optional ttlMs on overload), remove, shutdown. Policy + maxSize in ctor (no runtime swap).
 *
 * --- Capacity ---
 * FIFO / LRU / LFU via EvictionPolicyFactory; evict when full on put (evictKey).
 *
 * --- TTL ---
 * expireAt in two places, different jobs (not duplicate source of truth):
 *   CacheEntry.expireAt — authoritative on the map entry; removeIfExpired uses it when a sweeper
 *   task fires. Re-put same key with a new TTL updates only this; old DelayQueue tasks are stale
 *   and are ignored because entry.expireAt > now.
 *   ExpiryKey.expireAt — snapshot on the DelayQueue alarm (key + when to wake); Delayed needs
 *   getDelay/compareTo without reading the map under lock.
 * DelayQueue + daemon sweeper calls removeIfExpired (not blind dropKey). get does not check
 * (tiny ms stale read possible until sweeper); optional strict lazy expiry on get = same check.
 *
 * --- Why DelayQueue here (vs notification PriorityBlockingQueue) ---
 * TTL: do not remove/process when the key is merely in the queue — wait until expireAt.
 * DelayQueue + ExpiryKey implements Delayed (getDelay / compareTo on time); sweeper take()
 * parks until due (idle thread, no busy-wait). Notification uses PriorityBlockingQueue because
 * each submit should run as soon as it arrives, ordered by priority not by wall-clock delay.
 *
 * --- Concurrency ---
 * One ReentrantLock per Cache; sweeper remove under lock.
 *
 * --- shutdown / interrupt ---
 * main calls shutdown(): interrupt() tells the sweeper to stop (unblocks DelayQueue.take());
 * join(2_000) makes the main thread wait until the sweeper has actually stopped (or 2s timeout)
 * before main continues — graceful shutdown, not fire-and-forget. runSweeper catches
 * InterruptedException, sets interrupt flag, exits. Production: same on app stop (interrupt + join
 * or awaitTermination); daemon alone is enough for a quick demo JVM exit.
 *
 * --- Patterns ---
 * Strategy: EvictionPolicy. Factory: EvictionPolicyFactory.
 *
 * --- LinkedHashMap vs LinkedHashSet vs HashSet vs TreeSet (eviction / ordering) ---
 * LinkedHashMap(…, accessOrder=true): get/put reorder keys — first in keySet iteration = LRU (least recently accessed).
 * LinkedHashSet: insertion order only (no accessOrder API). First in iteration = oldest still in THIS set — used in
 * LFU minFreq bucket as tie-break among equal-frequency keys. Not global LRU; minFreq picks the bucket first.
 * HashSet: no stable iteration order (hash buckets) — bad for “evict oldest” tie-break.
 * TreeSet: sorted by compareTo, not insertion or access recency — wrong for LRU/LFU tie unless you custom-sort.
 * LFU still needs keyToFreq + freqToKeys (LinkedHashSet per freq); evict: for (K v : bucket) { remove; return v; }.
 */
