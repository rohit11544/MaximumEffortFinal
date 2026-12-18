import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

// ========== payment stub (API = 13 PaymentGateway; impl in folder 13) ==========

enum PaymentMethod { UPI, CREDIT_CARD }

class PaymentRequest {
    final String idempotencyKey;
    final String orderId;
    final long amountCents;
    final PaymentMethod paymentMethod;

    PaymentRequest(String idempotencyKey, String orderId, long amountCents, PaymentMethod method) {
        this.idempotencyKey = idempotencyKey;
        this.orderId = orderId;
        this.amountCents = amountCents;
        this.paymentMethod = method;
    }
}

interface PaymentClient {
    boolean processPayment(PaymentRequest request);
}

class DummyPaymentClient implements PaymentClient {
    private volatile boolean failOnce;

    void setFailOnce(boolean fail) { failOnce = fail; }

    @Override
    public boolean processPayment(PaymentRequest request) {
        if (failOnce) {
            failOnce = false;
            return false;
        }
        return true;
    }
}

// ========== seat inventory (parallel to 14 InventoryService) ==========

enum SeatState { AVAILABLE, HELD, CONFIRMED }

class Seat {
    final String seatId;
    volatile SeatState state = SeatState.AVAILABLE;
    final ReentrantLock lock = new ReentrantLock();

    Seat(String seatId) { this.seatId = seatId; }
}

class SeatInventoryService {
    private static final long PRICE_CENTS_PER_SEAT = 100_00;

    private final Map<String, Seat> seats = new ConcurrentHashMap<>();

    SeatInventoryService(List<String> seatIds) {
        for (String id : seatIds) {
            seats.put(id, new Seat(id));
        }
    }

    long priceForSeats(int count) {
        return count * PRICE_CENTS_PER_SEAT;
    }

    boolean hold(String seatId) {
        Seat seat = seats.get(seatId);
        if (seat == null) {
            return false;
        }
        seat.lock.lock();
        try {
            if (seat.state != SeatState.AVAILABLE) {
                return false;
            }
            seat.state = SeatState.HELD;
            return true;
        } finally {
            seat.lock.unlock();
        }
    }

    void release(String seatId) {
        Seat seat = seats.get(seatId);
        if (seat == null) {
            return;
        }
        seat.lock.lock();
        try {
            if (seat.state == SeatState.HELD) {
                seat.state = SeatState.AVAILABLE;
            }
        } finally {
            seat.lock.unlock();
        }
    }

    void confirm(String seatId) {
        Seat seat = seats.get(seatId);
        if (seat == null) {
            return;
        }
        seat.lock.lock();
        try {
            seat.state = SeatState.CONFIRMED;
        } finally {
            seat.lock.unlock();
        }
    }
}

// ========== checkout session (same orchestration as 14-shopping-cart) ==========

enum CheckoutStatus {
    AWAITING_PAYMENT,
    PAYMENT_IN_PROGRESS,
    PAYMENT_FAILED,
    EXPIRED
}

class CheckoutSession {
    final String orderId = UUID.randomUUID().toString();
    final String userId;
    final List<String> seatIds = new ArrayList<>();
    volatile CheckoutStatus status = CheckoutStatus.AWAITING_PAYMENT;
    long amountCents;
    final long holdExpiresAtMs;
    final ReentrantLock lock = new ReentrantLock();

    CheckoutSession(String userId, long holdTtlMs) {
        this.userId = userId;
        holdExpiresAtMs = System.currentTimeMillis() + holdTtlMs;
    }

    boolean holdAlive() {
        return System.currentTimeMillis() < holdExpiresAtMs;
    }
}

class CheckoutService {
    private final SeatInventoryService seats;
    private final PaymentClient payment;
    private final Map<String, CheckoutSession> openSessions = new ConcurrentHashMap<>();
    private final Thread sweeper;

    CheckoutService(SeatInventoryService seats, PaymentClient payment, long sweepMs) {
        this.seats = seats;
        this.payment = payment;
        sweeper = new Thread(() -> runSweeper(sweepMs), "checkout-sweeper");
        sweeper.setDaemon(true);
        sweeper.start();
    }

    private void runSweeper(long sweepMs) {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                Thread.sleep(sweepMs);
                for (CheckoutSession session : openSessions.values()) {
                    if (session.holdAlive()) continue;
                    session.lock.lock();
                    try {
                        if (!session.holdAlive()) {
                            expire(session);
                        }
                    } finally {
                        session.lock.unlock();
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** MVP: one user picks seats → hold all (sorted ids) or rollback. Returns orderId for pay / 13. */
    String checkout(List<String> seatIds, String userId, long holdTtlMs) {
        List<String> sorted = new ArrayList<>(seatIds);
        Collections.sort(sorted);
        List<String> held = new ArrayList<>();
        for (String id : sorted) {
            if (!seats.hold(id)) {
                held.forEach(seats::release);
                return null;
            }
            held.add(id);
        }
        CheckoutSession session = new CheckoutSession(userId, holdTtlMs);
        session.lock.lock();
        try {
            session.seatIds.addAll(sorted);
            session.amountCents = seats.priceForSeats(sorted.size());
            openSessions.put(session.orderId, session);
            return session.orderId;
        } finally {
            session.lock.unlock();
        }
    }

    boolean pay(String orderId, String idempotencyKey) {
        CheckoutSession session = openSessions.get(orderId);
        if (session == null) throw new IllegalStateException("no checkout session");

        session.lock.lock();
        try {
            if (!session.holdAlive()) throw new IllegalStateException("hold expired");
            if (session.status == CheckoutStatus.PAYMENT_IN_PROGRESS) {
                throw new IllegalStateException("payment in progress");
            }
            if (session.status != CheckoutStatus.AWAITING_PAYMENT
                    && session.status != CheckoutStatus.PAYMENT_FAILED) {
                throw new IllegalStateException("cannot pay: " + session.status);
            }
            session.status = CheckoutStatus.PAYMENT_IN_PROGRESS;
        } finally {
            session.lock.unlock();
        }

        boolean ok = payment.processPayment(new PaymentRequest(
                idempotencyKey, orderId, session.amountCents, PaymentMethod.UPI));

        session.lock.lock();
        try {
            if (!session.holdAlive()) {
                expire(session);
                return ok;
            }
            if (ok) {
                session.seatIds.forEach(seats::confirm);
                openSessions.remove(orderId);
            } else {
                session.status = CheckoutStatus.PAYMENT_FAILED;
            }
            return ok;
        } finally {
            session.lock.unlock();
        }
    }

    CheckoutStatus status(String orderId) {
        CheckoutSession s = openSessions.get(orderId);
        return s == null ? null : s.status;
    }

    private void expire(CheckoutSession session) {
        session.status = CheckoutStatus.EXPIRED;
        session.seatIds.forEach(seats::release);
        openSessions.remove(session.orderId);
    }

    void shutdown() throws InterruptedException {
        sweeper.interrupt();
        sweeper.join(2_000);
    }
}

public class ReservationSystem {
    public static void main(String[] args) throws InterruptedException {
        SeatInventoryService seats = new SeatInventoryService(Arrays.asList("A1", "A2", "B1"));
        DummyPaymentClient payment = new DummyPaymentClient();
        CheckoutService checkout = new CheckoutService(seats, payment, 300);

        String orderId = checkout.checkout(Arrays.asList("A1", "A2"), "alice", 5000);

        payment.setFailOnce(true);
        System.out.println("pay fail=" + checkout.pay(orderId, "PAY_SESSION_1"));
        System.out.println("status=" + checkout.status(orderId));
        System.out.println("retry=" + checkout.pay(orderId, "PAY_SESSION_1"));

        checkout.checkout(Arrays.asList("B1"), "bob", 400);
        Thread.sleep(500);
        System.out.println("bob rebook B1=" + checkout.checkout(Arrays.asList("B1"), "bob", 2000));
        checkout.shutdown();
    }
}

/*
 * --- Same orchestration as 14-shopping-cart ---
 * SeatInventoryService (hold / release / confirm, per-seat lock) ≈ InventoryService (SKU).
 * CheckoutService: checkout → orderId + hold TTL; pay → PaymentClient (13).
 *
 * --- MVP ---
 * One user, one seat selection per checkout. Tatkal: atomic hold under lock ≈ DB UPDATE IF AVAILABLE.
 *
 * --- Extension (verbal) ---
 * Multi show / multi pending selections per user; queue + read cache = HLD. Payment idempotency in 13.
 *
 * --- Difference from cart (one line) ---
 * Cart: sku → qty map. Seats: each seatId held once (List). Pay + hold FSM identical.
 *
 * --- Concurrency ---
 * Lock per CheckoutSession + per Seat; different users / orders in parallel.
 */
