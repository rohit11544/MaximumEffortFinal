import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Limit-order matching: TreeMap price levels + FIFO deque per level.
 * One {@link ReentrantLock} per symbol {@link OrderBook} (not global on BrokerService).
 */


enum Side { BUY, SELL }
enum OrderStatus { OPEN, PARTIAL, FILLED }
enum Role { USER, ADMIN }

class Order {
        public final String orderId;
        public final String userId;
        public final String symbol;
        public final Side side;
        public final long priceCents;
        public long remainingQty;
        public OrderStatus status = OrderStatus.OPEN;

        public Order(String orderId, String userId, String symbol, Side side, long priceCents, long qty) {
            this.orderId = orderId;
            this.userId = userId;
            this.symbol = symbol;
            this.side = side;
            this.priceCents = priceCents;
            this.remainingQty = qty;
        }
}

class MatchRecord {
        public final String buyOrderId;
        public final String sellOrderId;
        public final long priceCents;
        public final long qty;

        public MatchRecord(String buyOrderId, String sellOrderId, long priceCents, long qty) {
            this.buyOrderId = buyOrderId;
            this.sellOrderId = sellOrderId;
            this.priceCents = priceCents;
            this.qty = qty;
        }
}

/** Cash + shares per user (Grow: wallet + holdings). Lock = per-user across all symbols. */
class UserPortfolio {
        final ReentrantLock lock = new ReentrantLock();
        long cashCents;
        final Map<String, Long> qtyBySymbol = new HashMap<>();
}

class OrderBook {
        private final ReentrantLock lock = new ReentrantLock();
        private final TreeMap<Long, Deque<Order>> bids = new TreeMap<>(Comparator.reverseOrder());
        private final TreeMap<Long, Deque<Order>> asks = new TreeMap<>();
        private final List<MatchRecord> matches = new ArrayList<>();
        private long lastTradePriceCents;

        OrderBook(long referencePriceCents) {
            this.lastTradePriceCents = referencePriceCents;
        }

        ReentrantLock getLock() { return lock; }

        List<MatchRecord> getMatches() {
            lock.lock();
            try {
                return new ArrayList<>(matches);
            } finally {
                lock.unlock();
            }
        }

        /** Match + settle; caller must validate user funds/holdings before or inside this lock. */
        void place(Order order, Map<String, UserPortfolio> users) {
            lock.lock();
            try {
                long min = (long) (lastTradePriceCents * 0.8);
                long max = (long) (lastTradePriceCents * 1.2);
                if (order.priceCents < min || order.priceCents > max) {
                    throw new IllegalArgumentException("price band");
                }
                if (order.side == Side.BUY) {
                    validateBuy(order, users);
                    matchBuy(order, users);
                } else {
                    validateSell(order, users);
                    matchSell(order, users);
                }
            } finally {
                lock.unlock();
            }
        }

        private static void validateBuy(Order o, Map<String, UserPortfolio> users) {
            UserPortfolio p = users.computeIfAbsent(o.userId, k -> new UserPortfolio());
            p.lock.lock();
            try {
                long need = o.priceCents * o.remainingQty;
                if (p.cashCents < need) {
                    throw new IllegalStateException("insufficient balance");
                }
            } finally {
                p.lock.unlock();
            }
        }

        private static void validateSell(Order o, Map<String, UserPortfolio> users) {
            UserPortfolio p = users.computeIfAbsent(o.userId, k -> new UserPortfolio());
            p.lock.lock();
            try {
                long have = p.qtyBySymbol.getOrDefault(o.symbol, 0L);
                if (have < o.remainingQty) {
                    throw new IllegalStateException("insufficient quantity");
                }
            } finally {
                p.lock.unlock();
            }
        }

        private void matchBuy(Order buy, Map<String, UserPortfolio> users) {
            while (buy.remainingQty > 0 && !asks.isEmpty()) {
                long bestAsk = asks.firstKey();
                if (buy.priceCents < bestAsk) break;
                Deque<Order> queue = asks.get(bestAsk);
                Order sell = queue.peekFirst();
                if (sell == null) {
                    asks.remove(bestAsk);
                    continue;
                }
                long fill = Math.min(buy.remainingQty, sell.remainingQty);
                execute(buy, sell, bestAsk, fill, users);
                if (sell.remainingQty == 0) {
                    queue.pollFirst();
                    if (queue.isEmpty()) asks.remove(bestAsk);
                }
            }
            if (buy.remainingQty > 0) {
                add(bids, buy.priceCents, buy);
                buy.status = OrderStatus.PARTIAL;
            }
        }

        private void matchSell(Order sell, Map<String, UserPortfolio> users) {
            while (sell.remainingQty > 0 && !bids.isEmpty()) {
                long bestBid = bids.firstKey();
                if (sell.priceCents > bestBid) break;
                Deque<Order> queue = bids.get(bestBid);
                Order buy = queue.peekFirst();
                if (buy == null) {
                    bids.remove(bestBid);
                    continue;
                }
                long fill = Math.min(sell.remainingQty, buy.remainingQty);
                execute(buy, sell, bestBid, fill, users);
                if (buy.remainingQty == 0) {
                    queue.pollFirst();
                    if (queue.isEmpty()) bids.remove(bestBid);
                }
            }
            if (sell.remainingQty > 0) add(asks, sell.priceCents, sell);
        }

        private void execute(Order buy, Order sell, long price, long qty, Map<String, UserPortfolio> users) {
            settle(users, buy.userId, sell.userId, buy.symbol, price, qty);
            buy.remainingQty -= qty;
            sell.remainingQty -= qty;
            lastTradePriceCents = price;
            matches.add(new MatchRecord(buy.orderId, sell.orderId, price, qty));
            buy.status = buy.remainingQty == 0 ? OrderStatus.FILLED : OrderStatus.PARTIAL;
            sell.status = sell.remainingQty == 0 ? OrderStatus.FILLED : OrderStatus.PARTIAL;
        }

        private static void settle(Map<String, UserPortfolio> users, String buyerId, String sellerId,
                                   String symbol, long priceCents, long qty) {
            UserPortfolio buyer = users.computeIfAbsent(buyerId, k -> new UserPortfolio());
            UserPortfolio seller = users.computeIfAbsent(sellerId, k -> new UserPortfolio());
            if (buyerId.equals(sellerId)) {
                buyer.lock.lock();
                try {
                    applySettle(buyer, seller, symbol, priceCents, qty);
                } finally {
                    buyer.lock.unlock();
                }
                return;
            }
            UserPortfolio first = buyerId.compareTo(sellerId) < 0 ? buyer : seller;
            UserPortfolio second = buyerId.compareTo(sellerId) < 0 ? seller : buyer;
            first.lock.lock();
            second.lock.lock();
            try {
                applySettle(buyer, seller, symbol, priceCents, qty);
            } finally {
                second.lock.unlock();
                first.lock.unlock();
            }
        }

        private static void applySettle(UserPortfolio buyer, UserPortfolio seller, String symbol,
                                        long priceCents, long qty) {
            long amount = priceCents * qty;
            if (buyer.cashCents < amount) {
                throw new IllegalStateException("insufficient balance at settle");
            }
            long sellerHave = seller.qtyBySymbol.getOrDefault(symbol, 0L);
            if (sellerHave < qty) {
                throw new IllegalStateException("insufficient shares at settle");
            }
            buyer.cashCents -= amount;
            seller.cashCents += amount;
            buyer.qtyBySymbol.merge(symbol, qty, Long::sum);
            long sellerQty = sellerHave - qty;
            if (sellerQty == 0) {
                seller.qtyBySymbol.remove(symbol);
            } else {
                seller.qtyBySymbol.put(symbol, sellerQty);
            }
        }

        private static void add(TreeMap<Long, Deque<Order>> map, long price, Order o) {
            map.computeIfAbsent(price, k -> new ArrayDeque<>()).addLast(o);
        }
}

/** Facade: route by symbol; each symbol has its own book + lock. */
class BrokerService {
        private final Map<String, OrderBook> books = new ConcurrentHashMap<>();
        private final Map<String, UserPortfolio> users = new ConcurrentHashMap<>();
        private final Map<String, Role> userRoles = new ConcurrentHashMap<>();

        public void registerUser(String userId, Role role) {
            userRoles.put(userId, role);
        }

        /** Exchange listing: creates the per-symbol order book (not warehouse inventory). */
        public void listStock(String adminUserId, String symbol, long referencePriceCents) {
            requireRole(adminUserId, Role.ADMIN);
            if (referencePriceCents <= 0) {
                throw new IllegalArgumentException("reference price");
            }
            books.computeIfAbsent(symbol, s -> new OrderBook(referencePriceCents));
        }

        private void requireRole(String userId, Role required) {
            Role role = userRoles.get(userId);
            if (role != required) {
                throw new IllegalStateException("forbidden: " + userId + " needs " + required);
            }
        }

        private void requireListed(String symbol) {
            if (!books.containsKey(symbol)) {
                throw new IllegalArgumentException("symbol not listed: " + symbol);
            }
        }

        public void deposit(String userId, long cashCents) {
            UserPortfolio p = users.computeIfAbsent(userId, k -> new UserPortfolio());
            p.lock.lock();
            try {
                p.cashCents += cashCents;
            } finally {
                p.lock.unlock();
            }
        }

        public void seedHolding(String userId, String symbol, long qty) {
            requireListed(symbol);
            UserPortfolio p = users.computeIfAbsent(userId, k -> new UserPortfolio());
            p.lock.lock();
            try {
                p.qtyBySymbol.put(symbol, qty);
            } finally {
                p.lock.unlock();
            }
        }

        public void placeOrder(Order order) {
            requireListed(order.symbol);
            OrderBook book = books.get(order.symbol);
            book.place(order, users);
        }

        public List<MatchRecord> getMatches(String symbol) {
            OrderBook book = books.get(symbol);
            return book == null ? Collections.<MatchRecord>emptyList() : book.getMatches();
        }
}

public class StockBrokerMatching {

    public static void main(String[] args) {
        BrokerService broker = new BrokerService();
        broker.registerUser("admin", Role.ADMIN);
        broker.registerUser("seller1", Role.USER);
        broker.registerUser("buyer1", Role.USER);

        broker.listStock("admin", "X", 100_00);
        broker.seedHolding("seller1", "X", 10);
        broker.deposit("buyer1", 1_000_000);

        broker.placeOrder(new Order("s1", "seller1", "X", Side.SELL, 100_00, 10));
        broker.placeOrder(new Order("b1", "buyer1", "X", Side.BUY, 102_00, 8));

        System.out.println("matches=" + broker.getMatches("X").size());
    }
}

/*
 * --- Question (as asked) ---
 * Design a simple stock broker with an internal matching engine.
 * Users place LIMIT buy/sell orders (symbol, price, quantity).
 * Match when buy price >= sell price: best price first, FIFO at same price.
 * Partial fills OK — leftover quantity stays on the book.
 * Users have cash and holdings; reject if insufficient balance or shares.
 * Record match history. Reject orders outside ±20% of last traded price (per symbol).
 * Thread-safe for concurrent placeOrder on same or different symbols.
 *
 * --- Plain English ---
 * Sellers post "I will sell at least at ₹100". Buyers post "I will pay up to ₹102".
 * When the best bid >= best ask, they trade (often at the ask/sell price). Unfilled
 * quantity waits on the order book. No external live feed — your placeOrder() drives everything.
 *
 * --- FR ---
 * placeOrder(limit buy/sell), matching, partial fill, match records, price band, validations.
 * ADMIN listStock(symbol, refPrice) opens the symbol on the exchange (order book only — not
 * company inventory). Users place orders only on listed symbols (LC 8021077 role + add stock).
 *
 * --- NFR ---
 * Concurrent placeOrder: per-symbol lock (RELIANCE book does not block TCS book).
 * Same symbol: one thread in book at a time — consistent book + settlement.
 *
 * --- Concurrency ---
 * Per-symbol OrderBook lock: matching + book structure for that symbol only.
 * Per-user UserPortfolio lock: cash/holdings — settle locks buyer + seller (userId order) and
 * re-checks balance/shares before debit; prevents double-spend cash across parallel symbols.
 * validate* at place is early reject; settle is authoritative. CHM on users = lookup only.
 * Optional production: reserve cash when a buy rests on the book (not in this MVP).
 *
 * --- SOLID ---
 * SRP: OrderBook = match; BrokerService = API; UserPortfolio = cash/holdings.
 * Facade: BrokerService.placeOrder.
 *
 * --- Patterns ---
 * Facade (BrokerService). Order book structure: TreeMap<price, Deque<Order>> (not a GoF pattern name).
 */
