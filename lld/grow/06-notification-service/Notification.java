import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

enum Priority { HIGH, LOW }

/** Medium: what kind of notification (push / email / SMS). */
enum ChannelType { PUSH, EMAIL, SMS }

class NotificationRequest implements Comparable<NotificationRequest> {
    private static final AtomicLong SEQ = new AtomicLong();

    final String dedupeKey;
    final String userId;
    final String message;
    final Priority priority;
    final List<ChannelType> channels;
    final long seq = SEQ.incrementAndGet();

    NotificationRequest(String dedupeKey, String userId, String message,
                        Priority priority, List<ChannelType> channels) {
        this.dedupeKey = dedupeKey;
        this.userId = userId;
        this.message = message;
        this.priority = priority;
        this.channels = channels;
    }

    @Override
    public int compareTo(NotificationRequest other) {
        int byPriority = Integer.compare(this.priority.ordinal(), other.priority.ordinal());
        if (byPriority != 0) return byPriority;
        return Long.compare(this.seq, other.seq);
    }
}

/** Vendor that actually sends on one channel (FCM, SendGrid, Twilio, …). */
interface NotificationProvider {
    ChannelType channel();
    void send(String userId, String message) throws Exception;
}

class FcmPushProvider implements NotificationProvider {
    @Override public ChannelType channel() { return ChannelType.PUSH; }
    @Override public void send(String userId, String message) { }
}

class SendGridEmailProvider implements NotificationProvider {
    @Override public ChannelType channel() { return ChannelType.EMAIL; }
    @Override public void send(String userId, String message) { }
}

class TwilioSmsProvider implements NotificationProvider {
    @Override public ChannelType channel() { return ChannelType.SMS; }
    @Override public void send(String userId, String message) { }
}

class NotificationFactory {
    /** One primary provider per channel; interview: add a second provider in the list for failover. */
    static Map<ChannelType, NotificationProvider> defaultProviders() {
        Map<ChannelType, NotificationProvider> map = new HashMap<>();
        map.put(ChannelType.PUSH, new FcmPushProvider());
        map.put(ChannelType.EMAIL, new SendGridEmailProvider());
        map.put(ChannelType.SMS, new TwilioSmsProvider());
        return map;
    }
}

class NotificationService {
    private final ReentrantLock dedupeLock = new ReentrantLock();
    /** Already delivered — ignore same dedupeKey again. */
    private final Set<String> sentDedupeKeys = new HashSet<>();
    /** Send started, not finished yet — blocks duplicate while first send is running. */
    private final Set<String> inFlightDedupeKeys = new HashSet<>();
    private final Map<ChannelType, NotificationProvider> providerByChannel;
    private final PriorityBlockingQueue<NotificationRequest> queue = new PriorityBlockingQueue<>();
    private final Thread worker;

    NotificationService(Map<ChannelType, NotificationProvider> providerByChannel) {
        this.providerByChannel = new HashMap<>(providerByChannel);
        worker = new Thread(this::drainQueue, "notification-worker");
        worker.setDaemon(true);
        worker.start();
    }

    void submit(NotificationRequest request) {
        queue.offer(request);
    }

    void shutdown() throws InterruptedException {
        worker.interrupt();
        worker.join(2_000);
    }

    /** take (priority) → dedupe → send on this thread — read `sendRequest` next. */
    private void drainQueue() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                NotificationRequest request = queue.take();
                String key = request.dedupeKey;
                dedupeLock.lock();
                try {
                    if (sentDedupeKeys.contains(key) || inFlightDedupeKeys.contains(key)) {
                        continue;
                    }
                    inFlightDedupeKeys.add(key);
                } finally {
                    dedupeLock.unlock();
                }
                sendRequest(request);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    /** Retries, provider.send per channel, then update dedupe sets (success → sent, fail → drop in-flight). */
    private void sendRequest(NotificationRequest request) {
        String key = request.dedupeKey;
        try {
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    for (ChannelType channelType : request.channels) {
                        NotificationProvider provider = providerByChannel.get(channelType);
                        if (provider == null) {
                            throw new IllegalArgumentException("no provider for " + channelType);
                        }
                        provider.send(request.userId, request.message);
                    }
                    dedupeLock.lock();
                    try {
                        inFlightDedupeKeys.remove(key);
                        sentDedupeKeys.add(key);
                    } finally {
                        dedupeLock.unlock();
                    }
                    return;
                } catch (Exception e) {
                    if (attempt == 2) {
                        throw e;
                    }
                }
            }
        } catch (Exception e) {
            dedupeLock.lock();
            try {
                inFlightDedupeKeys.remove(key);
            } finally {
                dedupeLock.unlock();
            }
        }
    }
}

public class Notification {

    public static void main(String[] args) throws Exception {
        NotificationService service = new NotificationService(NotificationFactory.defaultProviders());

        service.submit(new NotificationRequest("k-low", "u1", "low", Priority.LOW,
                Arrays.asList(ChannelType.PUSH)));
        service.submit(new NotificationRequest("k-high", "u2", "urgent", Priority.HIGH,
                Arrays.asList(ChannelType.PUSH)));
        service.submit(new NotificationRequest("k-dup", "u1", "once", Priority.HIGH,
                Arrays.asList(ChannelType.PUSH)));
        service.submit(new NotificationRequest("k-dup", "u1", "once", Priority.HIGH,
                Arrays.asList(ChannelType.PUSH)));

        Thread.sleep(300);
        service.shutdown();
        System.out.println("notification demo ok");
    }
}

/*
 * --- Question ---
 * Multi-channel notifications (Push, Email, SMS). HIGH before LOW. Retries. dedupeKey skips duplicates.
 *
 * --- Model ---
 * ChannelType = medium. NotificationProvider = vendor that sends on that medium (FCM, SendGrid, Twilio).
 *
 * --- Flow ---
 * submit → PriorityBlockingQueue → one daemon worker: take() → dedupe → send (same thread).
 * Parallel delivery = optional follow-up (executor after dedupe). Demo: sleep or shutdown().
 *
 * --- Dedupe ---
 * Same dedupeKey twice: 1st → inFlight → send → sent. 2nd while sending or after sent → drop.
 * ReentrantLock only around set updates; never during provider.send().
 *
 * --- Concurrency (review before interview) ---
 * Send outside dedupeLock: short critical section; worker still runs send synchronously until done
 * (one worker = one send at a time from queue unless you add a pool).
 * Multiple drain workers: parallel sends for different keys; same key guarded by inFlight/sent.
 * Async / executor: submit send after inFlight claim; clear inFlight + add sent only when async completes.
 * Multi-server: share dedupe in Redis (claim in flight); do not hold distributed lock through provider I/O.
 *
 * --- Interview stretch ---
 * Failover = List<NotificationProvider> per channel, try next on exception (not wired here).
 *
 * --- Why PriorityBlockingQueue + take() (not poll + isEmpty) ---
 * Worker loop: only check interrupted — do NOT gate on queue.isEmpty(). On startup the queue
 * is empty; while (!isEmpty()) { poll() } exits immediately and never sees later submit()s.
 * take() blocks until a request arrives (thread parks — no busy-spin). PriorityBlockingQueue =
 * blocking queue + HIGH before LOW via compareTo. Plain FIFO BlockingQueue is fine if priority
 * is not required.
 *
 * --- Why PriorityBlockingQueue here (vs cache DelayQueue) ---
 * Notification: entry is ready as soon as submit() enqueues — process immediately, but HIGH
 * before LOW (compareTo on request). take() blocks only while empty, not until a future time.
 * Cache TTL uses DelayQueue because work must wait until expireAt (Delayed.getDelay).
 */
