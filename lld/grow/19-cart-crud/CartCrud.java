import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Grow #19 — Cart CRUD + DiscountStrategy on subtotal.
 * No checkout hold, no payment — see 14-shopping-cart and 13-payment-gateway.
 *
 *   javac CartCrud.java && java CartCrud
 */

class ProductCatalog {
    private final Map<String, Long> priceCentsBySku = new ConcurrentHashMap<>();

    void addProduct(String sku, long priceCents) {
        priceCentsBySku.put(sku, priceCents);
    }

    long priceCents(String sku) {
        Long p = priceCentsBySku.get(sku);
        if (p == null) {
            throw new IllegalArgumentException("unknown sku: " + sku);
        }
        return p;
    }

    boolean knows(String sku) {
        return priceCentsBySku.containsKey(sku);
    }
}

// ========== discount (Strategy + factory) ==========

interface DiscountStrategy {
    /** Amount to subtract from subtotal (cents). */
    long discountCents(long subtotalCents);
}

class NoDiscountStrategy implements DiscountStrategy {
    @Override
    public long discountCents(long subtotalCents) {
        return 0;
    }
}

class PercentDiscountStrategy implements DiscountStrategy {
    private final int percent;

    PercentDiscountStrategy(int percent) {
        if (percent < 0 || percent > 100) {
            throw new IllegalArgumentException("percent");
        }
        this.percent = percent;
    }

    @Override
    public long discountCents(long subtotalCents) {
        return subtotalCents * percent / 100;
    }
}

class FlatDiscountStrategy implements DiscountStrategy {
    private final long offCents;

    FlatDiscountStrategy(long offCents) {
        if (offCents < 0) {
            throw new IllegalArgumentException("offCents");
        }
        this.offCents = offCents;
    }

    @Override
    public long discountCents(long subtotalCents) {
        return Math.min(subtotalCents, offCents);
    }
}

enum DiscountKind { NONE, PERCENT, FLAT }

class DiscountStrategyFactory {
    static DiscountStrategy create(DiscountKind kind, long arg) {
        if (kind == DiscountKind.PERCENT) {
            return new PercentDiscountStrategy((int) arg);
        }
        if (kind == DiscountKind.FLAT) {
            return new FlatDiscountStrategy(arg);
        }
        return new NoDiscountStrategy();
    }

    static DiscountStrategy percent(int percent) {
        return new PercentDiscountStrategy(percent);
    }

    static DiscountStrategy flat(long offCents) {
        return new FlatDiscountStrategy(offCents);
    }
}

class Cart {
    private final Map<String, Integer> skuQty = new HashMap<>();
    private DiscountStrategy discountStrategy = new NoDiscountStrategy();
    private final ReentrantLock lock = new ReentrantLock();

    void add(String sku, int qty) {
        if (qty <= 0) {
            throw new IllegalArgumentException("qty");
        }
        lock.lock();
        try {
            int next = skuQty.getOrDefault(sku, 0) + qty;
            skuQty.put(sku, next);
        } finally {
            lock.unlock();
        }
    }

    void setQuantity(String sku, int qty) {
        lock.lock();
        try {
            if (qty <= 0) {
                skuQty.remove(sku);
            } else {
                skuQty.put(sku, qty);
            }
        } finally {
            lock.unlock();
        }
    }

    void remove(String sku) {
        lock.lock();
        try {
            skuQty.remove(sku);
        } finally {
            lock.unlock();
        }
    }

    void applyDiscount(DiscountStrategy strategy) {
        if (strategy == null) {
            throw new IllegalArgumentException("strategy");
        }
        lock.lock();
        try {
            this.discountStrategy = strategy;
        } finally {
            lock.unlock();
        }
    }

    void clearDiscount() {
        lock.lock();
        try {
            this.discountStrategy = new NoDiscountStrategy();
        } finally {
            lock.unlock();
        }
    }

    Map<String, Integer> snapshot() {
        lock.lock();
        try {
            return new HashMap<>(skuQty);
        } finally {
            lock.unlock();
        }
    }

    long totalAfterDiscount(long subtotalCents) {
        lock.lock();
        try {
            long off = discountStrategy.discountCents(subtotalCents);
            return Math.max(0, subtotalCents - off);
        } finally {
            lock.unlock();
        }
    }
}

class CartService {
    private final ProductCatalog catalog = new ProductCatalog();
    private final Map<String, Cart> carts = new ConcurrentHashMap<>();

    void addProduct(String sku, long priceCents) {
        catalog.addProduct(sku, priceCents);
    }

    Cart getOrCreateCart(String userId) {
        return carts.computeIfAbsent(userId, k -> new Cart());
    }

    void addItem(String userId, String sku, int qty) {
        if (!catalog.knows(sku)) {
            throw new IllegalArgumentException("unknown sku: " + sku);
        }
        getOrCreateCart(userId).add(sku, qty);
    }

    void updateQuantity(String userId, String sku, int qty) {
        if (qty > 0 && !catalog.knows(sku)) {
            throw new IllegalArgumentException("unknown sku: " + sku);
        }
        getOrCreateCart(userId).setQuantity(sku, qty);
    }

    void removeItem(String userId, String sku) {
        getOrCreateCart(userId).remove(sku);
    }

    void applyDiscount(String userId, DiscountStrategy strategy) {
        getOrCreateCart(userId).applyDiscount(strategy);
    }

    void clearDiscount(String userId) {
        Cart cart = carts.get(userId);
        if (cart != null) {
            cart.clearDiscount();
        }
    }

    Map<String, Integer> viewCart(String userId) {
        Cart cart = carts.get(userId);
        return cart == null ? Collections.emptyMap() : cart.snapshot();
    }

    long subtotalCents(String userId) {
        Cart cart = carts.get(userId);
        if (cart == null) {
            return 0;
        }
        long total = 0;
        for (Map.Entry<String, Integer> e : cart.snapshot().entrySet()) {
            total += catalog.priceCents(e.getKey()) * e.getValue();
        }
        return total;
    }

    long totalCents(String userId) {
        Cart cart = carts.get(userId);
        if (cart == null) {
            return 0;
        }
        return cart.totalAfterDiscount(subtotalCents(userId));
    }
}

public class CartCrud {
    public static void main(String[] args) {
        CartService service = new CartService();
        service.addProduct("SKU-1", 100_00);
        service.addProduct("SKU-2", 50_00);

        service.addItem("u1", "SKU-1", 2);
        System.out.println("subtotal=" + service.subtotalCents("u1"));

        service.applyDiscount("u1", DiscountStrategyFactory.percent(10));
        System.out.println("after 10% off total=" + service.totalCents("u1"));

        service.applyDiscount("u1", DiscountStrategyFactory.flat(150_00));
        System.out.println("after flat 150 off total=" + service.totalCents("u1"));
    }
}

/*
 * --- MVP (this file) ---
 * ProductCatalog (sku → price). Cart per userId: Map<sku, qty>, one ReentrantLock per cart.
 * addItem merges qty; updateQuantity(0) removes line; removeItem drops sku.
 * subtotalCents = sum of line prices; totalCents = subtotal − DiscountStrategy (OCP via factory).
 * Does NOT reserve inventory on add (cart is advisory until checkout).
 *
 * --- vs 14-shopping-cart ---
 * 14 starts at checkout(): reserve stock, CheckoutSession TTL, pay + sweeper. Pass viewCart() as Map into checkout there.
 *
 * --- Extensions (verbal) ---
 * Tax after discount; stock read on add; merge guest cart on login.
 *
 * --- Patterns ---
 * Strategy: DiscountStrategy. Factory: DiscountStrategyFactory.percent / flat / create(kind, arg).
 */
