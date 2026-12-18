import java.util.HashMap;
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

// ========== inventory ==========

class InventoryItem {
    final long priceCents;
    int available;
    int reserved;
    final ReentrantLock lock = new ReentrantLock();

    InventoryItem(long priceCents, int stock) {
        this.priceCents = priceCents;
        this.available = stock;
    }

    boolean reserve(int qty) {
        if (qty <= 0 || available < qty) return false;
        available -= qty;
        reserved += qty;
        return true;
    }

    void release(int qty) {
        int n = Math.min(qty, reserved);
        reserved -= n;
        available += n;
    }

    void finalizePurchase(int qty) {
        reserved -= Math.min(qty, reserved);
    }
}

class InventoryService {
    private final Map<String, InventoryItem> bySku = new ConcurrentHashMap<>();

    void addStock(String sku, long priceCents, int qty) {
        InventoryItem item = bySku.computeIfAbsent(sku, k -> new InventoryItem(priceCents, 0));
        item.lock.lock();
        try {
            item.available += qty;
        } finally {
            item.lock.unlock();
        }
    }

    long priceCents(String sku) {
        InventoryItem item = bySku.get(sku);
        return item == null ? 0L : item.priceCents;
    }

    int available(String sku) {
        InventoryItem item = bySku.get(sku);
        return item == null ? 0 : item.available;
    }

    boolean reserve(String sku, int qty) {
        InventoryItem item = bySku.get(sku);
        if (item == null) {
            return false;
        }
        item.lock.lock();
        try {
            return item.reserve(qty);
        } finally {
            item.lock.unlock();
        }
    }

    void release(String sku, int qty) {
        InventoryItem item = bySku.get(sku);
        if (item == null) {
            return;
        }
        item.lock.lock();
        try {
            item.release(qty);
        } finally {
            item.lock.unlock();
        }
    }

    void finalizePurchase(String sku, int qty) {
        InventoryItem item = bySku.get(sku);
        if (item == null) {
            return;
        }
        item.lock.lock();
        try {
            item.finalizePurchase(qty);
        } finally {
            item.lock.unlock();
        }
    }
}

// ========== checkout session (starts at Checkout — not long-lived Cart CRUD) ==========

enum CheckoutStatus {
    AWAITING_PAYMENT,
    PAYMENT_IN_PROGRESS,
    PAYMENT_FAILED,
    EXPIRED
}

/** One checkout: stock held until pay or hold TTL. orderId = payment API id (same as 13). */
class CheckoutSession {
    final String orderId = UUID.randomUUID().toString();
    final Map<String, Integer> skuQty = new HashMap<>();
    volatile CheckoutStatus status = CheckoutStatus.AWAITING_PAYMENT;
    long amountCents;
    final long holdExpiresAtMs;
    final ReentrantLock lock = new ReentrantLock();

    CheckoutSession(long holdTtlMs) {
        holdExpiresAtMs = System.currentTimeMillis() + holdTtlMs;
    }

    boolean holdAlive() {
        return System.currentTimeMillis() < holdExpiresAtMs;
    }
}

class CheckoutService {
    private final InventoryService inventory;
    private final PaymentClient payment;
    private final Map<String, CheckoutSession> openSessions = new ConcurrentHashMap<>();
    private final Thread sweeper;

    CheckoutService(InventoryService inventory, PaymentClient payment, long sweepMs) {
        this.inventory = inventory;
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

    /**
     * MVP: one cart contents map (single user, single cart). Reserve all SKUs or rollback.
     * Returns orderId for payment (13).
     */
    String checkout(Map<String, Integer> cartSkuQty, long holdTtlMs) {
        CheckoutSession session = new CheckoutSession(holdTtlMs);
        Map<String, Integer> reserved = new HashMap<>();
        long total = 0;
        for (Map.Entry<String, Integer> e : cartSkuQty.entrySet()) {
            if (!inventory.reserve(e.getKey(), e.getValue())) {
                reserved.forEach(inventory::release);
                return null;
            }
            reserved.put(e.getKey(), e.getValue());
            total += inventory.priceCents(e.getKey()) * e.getValue();
        }
        session.lock.lock();
        try {
            session.skuQty.putAll(reserved);
            session.amountCents = total;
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
                session.skuQty.forEach(inventory::finalizePurchase);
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
        session.skuQty.forEach(inventory::release);
        openSessions.remove(session.orderId);
    }

    void shutdown() throws InterruptedException {
        sweeper.interrupt();
        sweeper.join(2_000);
    }
}

public class ShoppingCart {
    public static void main(String[] args) throws InterruptedException {
        InventoryService inventory = new InventoryService();
        inventory.addStock("SKU-1", 100_00, 2);

        DummyPaymentClient payment = new DummyPaymentClient();
        CheckoutService checkout = new CheckoutService(inventory, payment, 300);

        Map<String, Integer> cart = new HashMap<>();
        cart.put("SKU-1", 1);
        String orderId = checkout.checkout(cart, 5000);

        payment.setFailOnce(true);
        System.out.println("pay fail=" + checkout.pay(orderId, "PAY_SESSION_1"));
        System.out.println("status=" + checkout.status(orderId));
        System.out.println("retry=" + checkout.pay(orderId, "PAY_SESSION_1"));

        checkout.checkout(cart, 400);
        Thread.sleep(500);
        System.out.println("available=" + inventory.available("SKU-1"));
        checkout.shutdown();
    }
}

/*
 * --- MVP (this file) ---
 * One user, one cart → Map<sku,qty> passed into checkout(). No CartService CRUD.
 * InventoryService (per-SKU lock) + CheckoutService (hold TTL, pay FSM, sweeper).
 * checkout → orderId + reserved stock; pay(orderId, idempotencyKey) → PaymentClient (see 13).
 *
 * --- Extension (say in interview, don’t code unless time) ---
 * CartService: userId → many carts (cartId); addItem/remove; checkout(cartId) → one CheckoutSession.
 * Lock per cartId / orderId, not whole user; same SKU still serialized in InventoryService.
 *
 * --- Payment ---
 * Order/hold rules here; idempotency + PSP in 13-payment-gateway.
 *
 * --- Concurrency ---
 * Different users or different open checkouts in parallel; one lock per CheckoutSession + per SKU.
 */
