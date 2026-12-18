import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/** Slim matcher (interview). Types prefixed Mb* to coexist with StockBrokerMatching.java in this folder. */

enum MbSide { BUY, SELL }

class MbOrder {
    final String orderId, userId, symbol;
    final MbSide side;
    final long priceCents;
    long remainingQty;

    MbOrder(String orderId, String userId, String symbol, MbSide side, long priceCents, long qty) {
        this.orderId = orderId;
        this.userId = userId;
        this.symbol = symbol;
        this.side = side;
        this.priceCents = priceCents;
        this.remainingQty = qty;
    }
}

class MbMatchRecord {
    final String buyOrderId, sellOrderId;
    final long priceCents, qty;

    MbMatchRecord(String buyOrderId, String sellOrderId, long priceCents, long qty) {
        this.buyOrderId = buyOrderId;
        this.sellOrderId = sellOrderId;
        this.priceCents = priceCents;
        this.qty = qty;
    }
}

class MbUserPortfolio {
    final ReentrantLock lock = new ReentrantLock();
    long cashCents;
    final Map<String, Long> qtyBySymbol = new HashMap<>();

    static void withUser(Map<String, MbUserPortfolio> users, String userId, Runnable action) {
        MbUserPortfolio p = users.computeIfAbsent(userId, k -> new MbUserPortfolio());
        p.lock.lock();
        try {
            action.run();
        } finally {
            p.lock.unlock();
        }
    }

    static void runWithUserLocks(String idA, String idB, MbUserPortfolio a, MbUserPortfolio b, Runnable action) {
        if (idA.equals(idB)) {
            a.lock.lock();
            try {
                action.run();
            } finally {
                a.lock.unlock();
            }
            return;
        }
        MbUserPortfolio first = idA.compareTo(idB) < 0 ? a : b;
        MbUserPortfolio second = idA.compareTo(idB) < 0 ? b : a;
        first.lock.lock();
        second.lock.lock();
        try {
            action.run();
        } finally {
            second.lock.unlock();
            first.lock.unlock();
        }
    }
}

class MbOrderBook {
    private final ReentrantLock lock = new ReentrantLock();
    private final TreeMap<Long, Deque<MbOrder>> bids = new TreeMap<>(Comparator.reverseOrder());
    private final TreeMap<Long, Deque<MbOrder>> asks = new TreeMap<>();
    private final List<MbMatchRecord> matches = new ArrayList<>();
    private long lastTradePriceCents = 100_00;

    List<MbMatchRecord> getMatches() {
        lock.lock();
        try {
            return new ArrayList<>(matches);
        } finally {
            lock.unlock();
        }
    }

    void place(MbOrder order, Map<String, MbUserPortfolio> users) {
        lock.lock();
        try {
            long min = (long) (lastTradePriceCents * 0.8);
            long max = (long) (lastTradePriceCents * 1.2);
            if (order.priceCents < min || order.priceCents > max) {
                throw new IllegalArgumentException("price band");
            }
            if (order.side == MbSide.BUY) {
                MbUserPortfolio.withUser(users, order.userId, () -> {
                    if (users.get(order.userId).cashCents < order.priceCents * order.remainingQty) {
                        throw new IllegalStateException("insufficient balance");
                    }
                });
                match(order, users, true);
            } else {
                MbUserPortfolio.withUser(users, order.userId, () -> {
                    long have = users.get(order.userId).qtyBySymbol.getOrDefault(order.symbol, 0L);
                    if (have < order.remainingQty) {
                        throw new IllegalStateException("insufficient quantity");
                    }
                });
                match(order, users, false);
            }
        } finally {
            lock.unlock();
        }
    }

    private void match(MbOrder incoming, Map<String, MbUserPortfolio> users, boolean isBuy) {
        TreeMap<Long, Deque<MbOrder>> book = isBuy ? asks : bids;
        TreeMap<Long, Deque<MbOrder>> rest = isBuy ? bids : asks;
        while (incoming.remainingQty > 0 && !book.isEmpty()) {
            long best = book.firstKey();
            if (isBuy ? incoming.priceCents < best : incoming.priceCents > best) break;
            Deque<MbOrder> q = book.get(best);
            MbOrder resting = q.peekFirst();
            if (resting == null) {
                book.remove(best);
                continue;
            }
            MbOrder buy = isBuy ? incoming : resting;
            MbOrder sell = isBuy ? resting : incoming;
            long fill = Math.min(incoming.remainingQty, resting.remainingQty);
            settle(users, buy.userId, sell.userId, incoming.symbol, best, fill);
            buy.remainingQty -= fill;
            sell.remainingQty -= fill;
            lastTradePriceCents = best;
            matches.add(new MbMatchRecord(buy.orderId, sell.orderId, best, fill));
            if (resting.remainingQty == 0) {
                q.pollFirst();
                if (q.isEmpty()) book.remove(best);
            }
        }
        if (incoming.remainingQty > 0) {
            rest.computeIfAbsent(incoming.priceCents, p -> new ArrayDeque<>()).addLast(incoming);
        }
    }

    private static void settle(Map<String, MbUserPortfolio> users, String buyerId, String sellerId,
                               String symbol, long priceCents, long qty) {
        MbUserPortfolio buyer = users.computeIfAbsent(buyerId, k -> new MbUserPortfolio());
        MbUserPortfolio seller = users.computeIfAbsent(sellerId, k -> new MbUserPortfolio());
        MbUserPortfolio.runWithUserLocks(buyerId, sellerId, buyer, seller, () -> {
            long amount = priceCents * qty;
            if (buyer.cashCents < amount) throw new IllegalStateException("insufficient balance at settle");
            long sellerHave = seller.qtyBySymbol.getOrDefault(symbol, 0L);
            if (sellerHave < qty) throw new IllegalStateException("insufficient shares at settle");
            buyer.cashCents -= amount;
            seller.cashCents += amount;
            buyer.qtyBySymbol.merge(symbol, qty, Long::sum);
            long left = sellerHave - qty;
            if (left == 0) seller.qtyBySymbol.remove(symbol);
            else seller.qtyBySymbol.put(symbol, left);
        });
    }
}

class MbBrokerService {
    private final Map<String, MbOrderBook> books = new ConcurrentHashMap<>();
    private final Map<String, MbUserPortfolio> users = new ConcurrentHashMap<>();

    void deposit(String userId, long cashCents) {
        MbUserPortfolio.withUser(users, userId, () -> users.get(userId).cashCents += cashCents);
    }

    void seedHolding(String userId, String symbol, long qty) {
        MbUserPortfolio.withUser(users, userId, () -> users.get(userId).qtyBySymbol.put(symbol, qty));
    }

    void placeOrder(MbOrder order) {
        books.computeIfAbsent(order.symbol, s -> new MbOrderBook()).place(order, users);
    }

    List<MbMatchRecord> getMatches(String symbol) {
        MbOrderBook book = books.get(symbol);
        return book == null ? new ArrayList<MbMatchRecord>() : book.getMatches();
    }
}

public class StockBrokerMatchingFinal {

    public static void main(String[] args) {
        MbBrokerService broker = new MbBrokerService();
        broker.seedHolding("seller1", "X", 10);
        broker.deposit("buyer1", 1_000_000);
        broker.placeOrder(new MbOrder("s1", "seller1", "X", MbSide.SELL, 100_00, 10));
        broker.placeOrder(new MbOrder("b1", "buyer1", "X", MbSide.BUY, 102_00, 8));
        System.out.println("matches=" + broker.getMatches("X").size());
    }
}
