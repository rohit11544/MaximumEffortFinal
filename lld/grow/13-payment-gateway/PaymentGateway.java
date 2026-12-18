import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

enum PaymentStatus { SUCCESS, FAILED }

enum PaymentMethod { CREDIT_CARD, UPI }

class PaymentRequest {
    private final String idempotencyKey;
    private final String orderId;
    private final long amountCents;
    private final PaymentMethod paymentMethod;

    PaymentRequest(String idempotencyKey, String orderId, long amountCents, PaymentMethod method) {
        this.idempotencyKey = idempotencyKey;
        this.orderId = orderId;
        this.amountCents = amountCents;
        this.paymentMethod = method;
    }

    String getIdempotencyKey() { return idempotencyKey; }
    String getOrderId() { return orderId; }
    PaymentMethod getPaymentMethod() { return paymentMethod; }
}

class PaymentResponse {
    private final String transactionId;
    private final PaymentStatus status;
    private final String providerName;
    private final String errorMessage;

    private PaymentResponse(String transactionId, PaymentStatus status, String providerName, String errorMessage) {
        this.transactionId = transactionId;
        this.status = status;
        this.providerName = providerName;
        this.errorMessage = errorMessage;
    }

    static PaymentResponse success(String txnId, String provider) {
        return new PaymentResponse(txnId, PaymentStatus.SUCCESS, provider, null);
    }

    static PaymentResponse failure(String txnId, String error) {
        return new PaymentResponse(txnId, PaymentStatus.FAILED, null, error);
    }

    PaymentStatus getStatus() { return status; }

    @Override
    public String toString() {
        return transactionId + " " + status
                + (providerName != null ? " " + providerName : "")
                + (errorMessage != null ? " err=" + errorMessage : "");
    }
}

/** DB = every attempt. Cache = SUCCESS by idempotencyKey only (fast dedupe; no FAILED in cache). */
class PaymentStore {
    private static class Row {
        final String idempotencyKey;
        final PaymentResponse response;

        Row(String idempotencyKey, PaymentResponse response) {
            this.idempotencyKey = idempotencyKey;
            this.response = response;
        }
    }

    private final List<Row> db = new ArrayList<>();
    private final Map<String, PaymentResponse> successCache = new ConcurrentHashMap<>();

    PaymentResponse findSuccess(String idempotencyKey) {
        PaymentResponse hit = successCache.get(idempotencyKey);
        if (hit != null) {
            return hit;
        }
        for (int i = db.size() - 1; i >= 0; i--) {
            Row row = db.get(i);
            if (row.idempotencyKey.equals(idempotencyKey)
                    && row.response.getStatus() == PaymentStatus.SUCCESS) {
                successCache.put(idempotencyKey, row.response);
                return row.response;
            }
        }
        return null;
    }

    void append(String idempotencyKey, PaymentResponse response) {
        db.add(new Row(idempotencyKey, response));
        if (response.getStatus() == PaymentStatus.SUCCESS) {
            successCache.put(idempotencyKey, response);
        }
    }

    int attemptsForDemo() {
        return db.size();
    }
}

interface BankAdapter {
    boolean supportsMethod(PaymentMethod method);
    PaymentResponse charge(String transactionId, PaymentRequest request);
}

class RazorpayAdapter implements BankAdapter {
    private volatile boolean failNext;

    void setFailNext(boolean fail) { failNext = fail; }

    @Override
    public boolean supportsMethod(PaymentMethod method) {
        return method == PaymentMethod.UPI || method == PaymentMethod.CREDIT_CARD;
    }

    @Override
    public PaymentResponse charge(String transactionId, PaymentRequest request) {
        if (failNext) {
            failNext = false;
            return PaymentResponse.failure(transactionId, "PSP_DOWN");
        }
        return PaymentResponse.success(transactionId, "RAZORPAY");
    }
}

class PaymentGatewayService {
    private final List<BankAdapter> adapters = new ArrayList<>();
    private final PaymentStore store = new PaymentStore();
    private final Map<String, ReentrantLock> keyLocks = new ConcurrentHashMap<>();

    void registerAdapter(BankAdapter adapter) {
        adapters.add(adapter);
    }

    PaymentStore store() {
        return store;
    }

    PaymentResponse processPayment(PaymentRequest request) {
        ReentrantLock lock = keyLocks.computeIfAbsent(request.getIdempotencyKey(), k -> new ReentrantLock());
        lock.lock();
        try {
            PaymentResponse cached = store.findSuccess(request.getIdempotencyKey());
            if (cached != null) {
                return cached;
            }
            PaymentResponse response = chargePsp(request);
            store.append(request.getIdempotencyKey(), response);
            return response;
        } finally {
            lock.unlock();
        }
    }

    private PaymentResponse chargePsp(PaymentRequest request) {
        String txnId = "TXN_" + UUID.randomUUID().toString().substring(0, 8);
        for (BankAdapter a : adapters) {
            if (a.supportsMethod(request.getPaymentMethod())) {
                return a.charge(txnId, request);
            }
        }
        return PaymentResponse.failure(txnId, "NO_ACQUIRER");
    }
}

public class PaymentGateway {
    public static void main(String[] args) {
        PaymentGatewayService gw = new PaymentGatewayService();
        RazorpayAdapter rzp = new RazorpayAdapter();
        gw.registerAdapter(rzp);

        String key = "PAY_KEY_ORD1";
        PaymentRequest req = new PaymentRequest(key, "ORD-1", 5000, PaymentMethod.UPI);

        rzp.setFailNext(true);
        System.out.println("fail1=" + gw.processPayment(req));
        System.out.println("retry same key=" + gw.processPayment(req));
        System.out.println("rows in db=" + gw.store().attemptsForDemo());
        System.out.println("success replay=" + gw.processPayment(req));
    }
}

/*
 * --- Payment gateway only ---
 * Order service (14/15) decides IF pay is allowed (hold + status). Gateway: no double SUCCESS
 * for same idempotencyKey.
 *
 * --- Storage ---
 * db (durable) — append EVERY attempt (SUCCESS + FAILED). production: payment_transactions table.
 * successCache — SUCCESS rows by idempotencyKey only; FAILED never cached → same key can retry
 * after failure. Idempotency read: cache → else scan db for SUCCESS on that key → backfill cache.
 *
 * --- Keys ---
 * idempotencyKey — client, one per pay screen; reuse on retry. orderId — from checkout.
 * transactionId — new per charge attempt (fail then success = two db rows, same idempotency key).
 *
 * --- Retries ---
 * Already SUCCESS + same key → return from cache/db, no PSP. FAILED not in cache → charge again.
 * Order PAID / IN_PROGRESS / hold expired — enforced in 14/15, not here.
 *
 * --- Interview ---
 * Cart / Tatkal / subscription: hold + order FSM here; payment dedupe SUCCESS-only.
 */
