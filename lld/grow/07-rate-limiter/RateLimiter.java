import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

enum LimitDimension { USER_ID, IP_ADDRESS }

enum RateLimitKind { TOKEN_BUCKET, SLIDING_WINDOW_LOG, FIXED_WINDOW }

interface RateLimitStrategy {
    boolean allow(String clientKey);
}

/** Tokens refill continuously: capacity = maxRequests per windowMs. */
class TokenBucketStrategy implements RateLimitStrategy {
    private final double capacity;
    private final double refillPerMs;
    private final Map<String, BucketState> stateByKey = new ConcurrentHashMap<>();

    TokenBucketStrategy(int maxRequests, long windowMs) {
        this.capacity = maxRequests;
        this.refillPerMs = maxRequests / (double) windowMs;
    }

    @Override
    public boolean allow(String clientKey) {
        BucketState bucket = stateByKey.computeIfAbsent(clientKey, k -> new BucketState(capacity));
        bucket.lock.lock();
        try {
            long now = System.currentTimeMillis();
            long elapsed = now - bucket.lastRefillMs;
            if (elapsed > 0) {
                bucket.tokens = Math.min(capacity, bucket.tokens + elapsed * refillPerMs);
                bucket.lastRefillMs = now;
            }
            if (bucket.tokens < 1.0) {
                return false;
            }
            bucket.tokens -= 1.0;
            return true;
        } finally {
            bucket.lock.unlock();
        }
    }

    static class BucketState {
        final ReentrantLock lock = new ReentrantLock();
        double tokens;
        long lastRefillMs = System.currentTimeMillis();

        BucketState(double capacity) {
            this.tokens = capacity;
        }
    }
}

/** Exact sliding window: store request timestamps, drop entries older than windowMs. */
class SlidingWindowLogStrategy implements RateLimitStrategy {
    private final int maxRequests;
    private final long windowMs;
    private final Map<String, LogState> stateByKey = new ConcurrentHashMap<>();

    SlidingWindowLogStrategy(int maxRequests, long windowMs) {
        this.maxRequests = maxRequests;
        this.windowMs = windowMs;
    }

    @Override
    public boolean allow(String clientKey) {
        LogState log = stateByKey.computeIfAbsent(clientKey, k -> new LogState());
        log.lock.lock();
        try {
            long now = System.currentTimeMillis();
            long cutoff = now - windowMs;
            while (!log.timestamps.isEmpty() && log.timestamps.peekFirst() <= cutoff) {
                log.timestamps.pollFirst();
            }
            if (log.timestamps.size() >= maxRequests) {
                return false;
            }
            log.timestamps.addLast(now);
            return true;
        } finally {
            log.lock.unlock();
        }
    }

    static class LogState {
        final ReentrantLock lock = new ReentrantLock();
        final Deque<Long> timestamps = new ArrayDeque<>();
    }
}

/** Fixed window counter; simple but boundary bursts (interview contrast vs sliding log). */
class FixedWindowStrategy implements RateLimitStrategy {
    private final int maxRequests;
    private final long windowMs;
    private final Map<String, WindowState> stateByKey = new ConcurrentHashMap<>();

    FixedWindowStrategy(int maxRequests, long windowMs) {
        this.maxRequests = maxRequests;
        this.windowMs = windowMs;
    }

    @Override
    public boolean allow(String clientKey) {
        WindowState window = stateByKey.computeIfAbsent(clientKey, k -> new WindowState());
        window.lock.lock();
        try {
            long now = System.currentTimeMillis();
            if (now - window.windowStartMs >= windowMs) {
                window.windowStartMs = now;
                window.count = 0;
            }
            if (window.count >= maxRequests) {
                return false;
            }
            window.count++;
            return true;
        } finally {
            window.lock.unlock();
        }
    }

    static class WindowState {
        final ReentrantLock lock = new ReentrantLock();
        long windowStartMs = System.currentTimeMillis();
        int count;
    }
}

class RateLimitStrategyFactory {
    static RateLimitStrategy create(RateLimitKind kind, int maxRequests, long windowMs) {
        switch (kind) {
            case TOKEN_BUCKET:
                return new TokenBucketStrategy(maxRequests, windowMs);
            case SLIDING_WINDOW_LOG:
                return new SlidingWindowLogStrategy(maxRequests, windowMs);
            case FIXED_WINDOW:
            default:
                return new FixedWindowStrategy(maxRequests, windowMs);
        }
    }
}

class RateLimiterService {
    private final LimitDimension dimension;
    private final RateLimitStrategy defaultStrategy;
    private final Map<String, RateLimitStrategy> strategyByUserId = new ConcurrentHashMap<>();

    RateLimiterService(LimitDimension dimension, RateLimitStrategy defaultStrategy) {
        this.dimension = dimension;
        this.defaultStrategy = defaultStrategy;
    }

    void setStrategyForUser(String userId, RateLimitStrategy strategy) {
        strategyByUserId.put(userId, strategy);
    }

    boolean allowRequest(String userId, String ipAddress) {
        String clientKey = clientKey(userId, ipAddress);
        RateLimitStrategy strategy = strategyByUserId.getOrDefault(userId, defaultStrategy);
        return strategy.allow(clientKey);
    }

    private String clientKey(String userId, String ipAddress) {
        if (dimension == LimitDimension.IP_ADDRESS) {
            return "ip:" + ipAddress;
        }
        return "user:" + userId;
    }
}

public class RateLimiter {

    public static void main(String[] args) {
        RateLimiterService byUser = new RateLimiterService(
                LimitDimension.USER_ID,
                RateLimitStrategyFactory.create(RateLimitKind.TOKEN_BUCKET, 2, 1_000));
        System.out.println("token bucket u1: "
                + byUser.allowRequest("u1", "1.1.1.1") + " "
                + byUser.allowRequest("u1", "1.1.1.1") + " "
                + byUser.allowRequest("u1", "1.1.1.1"));
        System.out.println("u2 independent: " + byUser.allowRequest("u2", "1.1.1.1"));

        RateLimiterService byIp = new RateLimiterService(
                LimitDimension.IP_ADDRESS,
                RateLimitStrategyFactory.create(RateLimitKind.SLIDING_WINDOW_LOG, 2, 1_000));
        System.out.println("sliding log same ip: "
                + byIp.allowRequest("u1", "9.9.9.9") + " "
                + byIp.allowRequest("u2", "9.9.9.9") + " "
                + byIp.allowRequest("u3", "9.9.9.9"));

        byUser.setStrategyForUser("vip",
                RateLimitStrategyFactory.create(RateLimitKind.FIXED_WINDOW, 5, 1_000));
        System.out.println("vip fixed window: "
                + byUser.allowRequest("vip", "2.2.2.2") + " "
                + byUser.allowRequest("vip", "2.2.2.2"));
        System.out.println("rate limiter demo ok");
    }
}

/*
 * --- Question (as asked) ---
 * Rate-limit API traffic per client. allowRequest → true/false. Strategies: token bucket,
 * sliding window (log), fixed window. Limit by userId or IP (config). Thread-safe per client;
 * different clients must not block each other.
 *
 * --- FR ---
 * allowRequest(userId, ipAddress) using LimitDimension. Optional per-user strategy override
 * (runtime / config). Factory picks strategy implementation (Strategy pattern).
 *
 * --- NFR ---
 * Per-clientKey ReentrantLock inside each strategy’s state map (ConcurrentHashMap for map only).
 * No global limiter lock — concurrency across users/IPs.
 *
 * --- Concurrency ---
 * ConcurrentHashMap.computeIfAbsent for lazy client state; lock scope = one clientKey only.
 *
 * --- SOLID ---
 * OCP: new RateLimitStrategy + factory case. SRP: service routes key; strategy enforces limit.
 *
 * --- Patterns ---
 * Strategy: TokenBucket / SlidingWindowLog / FixedWindow. Factory: RateLimitStrategyFactory.
 */
