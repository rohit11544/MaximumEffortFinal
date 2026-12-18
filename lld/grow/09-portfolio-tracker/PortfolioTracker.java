import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

enum SellLotKind { FIFO, LIFO }

class Lot {
    final long qty;
    final long priceCents;

    Lot(long qty, long priceCents) {
        this.qty = qty;
        this.priceCents = priceCents;
    }
}

interface SellLotStrategy {
    long sell(Deque<Lot> lots, long qty, long sellPriceCents);
}

class FifoSellLotStrategy implements SellLotStrategy {
    @Override
    public long sell(Deque<Lot> lots, long qty, long sellPriceCents) {
        return LotSellSupport.consume(lots, qty, sellPriceCents, true);
    }
}

class LifoSellLotStrategy implements SellLotStrategy {
    @Override
    public long sell(Deque<Lot> lots, long qty, long sellPriceCents) {
        return LotSellSupport.consume(lots, qty, sellPriceCents, false);
    }
}

class SellLotStrategyFactory {
    static SellLotStrategy create(SellLotKind kind) {
        if (kind == SellLotKind.LIFO) {
            return new LifoSellLotStrategy();
        }
        return new FifoSellLotStrategy();
    }
}

class LotSellSupport {
    static long consume(Deque<Lot> lots, long qty, long sellPriceCents, boolean fifo) {
        long realized = 0;
        long remaining = qty;
        while (remaining > 0 && !lots.isEmpty()) {
            Lot lot = fifo ? lots.pollFirst() : lots.pollLast();
            long take = Math.min(remaining, lot.qty);
            realized += take * (sellPriceCents - lot.priceCents);
            remaining -= take;
            if (lot.qty > take) {
                Lot remainder = new Lot(lot.qty - take, lot.priceCents);
                if (fifo) {
                    lots.addFirst(remainder);
                } else {
                    lots.addLast(remainder);
                }
            }
        }
        if (remaining > 0) {
            throw new IllegalStateException("insufficient qty");
        }
        return realized;
    }
}

/** One symbol’s lots for a user; lock = per (user, symbol) isolation. */
class SymbolHoldings {
    private final ReentrantLock lock = new ReentrantLock();
    private final Deque<Lot> lots = new ArrayDeque<>();
    private SellLotStrategy sellStrategy = new FifoSellLotStrategy();

    void setSellStrategy(SellLotStrategy sellStrategy) {
        lock.lock();
        try {
            this.sellStrategy = sellStrategy;
        } finally {
            lock.unlock();
        }
    }

    void buy(long qty, long priceCents) {
        if (qty <= 0) throw new IllegalArgumentException("qty");
        lock.lock();
        try {
            lots.addLast(new Lot(qty, priceCents));
        } finally {
            lock.unlock();
        }
    }

    long sell(long qty, long sellPriceCents) {
        if (qty <= 0) throw new IllegalArgumentException("qty");
        lock.lock();
        try {
            return sellStrategy.sell(lots, qty, sellPriceCents);
        } finally {
            lock.unlock();
        }
    }

    long holdingQty() {
        lock.lock();
        try {
            long total = 0;
            for (Lot lot : lots) {
                total += lot.qty;
            }
            return total;
        } finally {
            lock.unlock();
        }
    }
}

class UserPortfolio {
    private final Map<String, SymbolHoldings> bySymbol = new ConcurrentHashMap<>();

    void setSellStrategy(String symbol, SellLotStrategy strategy) {
        bySymbol.computeIfAbsent(symbol, s -> new SymbolHoldings()).setSellStrategy(strategy);
    }

    void buy(String symbol, long qty, long priceCents) {
        bySymbol.computeIfAbsent(symbol, s -> new SymbolHoldings()).buy(qty, priceCents);
    }

    long sell(String symbol, long qty, long sellPriceCents) {
        SymbolHoldings holdings = bySymbol.get(symbol);
        if (holdings == null) throw new IllegalStateException("no holdings");
        return holdings.sell(qty, sellPriceCents);
    }

    Map<String, Long> getHoldings() {
        Map<String, Long> out = new HashMap<>();
        for (Map.Entry<String, SymbolHoldings> e : bySymbol.entrySet()) {
            long qty = e.getValue().holdingQty();
            if (qty > 0) {
                out.put(e.getKey(), qty);
            }
        }
        return out;
    }
}

class PortfolioService {
    private final Map<String, UserPortfolio> byUserId = new ConcurrentHashMap<>();

    void buy(String userId, String symbol, long qty, long priceCents) {
        byUserId.computeIfAbsent(userId, u -> new UserPortfolio()).buy(symbol, qty, priceCents);
    }

    long sell(String userId, String symbol, long qty, long sellPriceCents) {
        UserPortfolio portfolio = byUserId.get(userId);
        if (portfolio == null) throw new IllegalStateException("unknown user");
        return portfolio.sell(symbol, qty, sellPriceCents);
    }

    void setSellStrategy(String userId, String symbol, SellLotStrategy strategy) {
        byUserId.computeIfAbsent(userId, u -> new UserPortfolio()).setSellStrategy(symbol, strategy);
    }

    Map<String, Long> getHoldings(String userId) {
        UserPortfolio portfolio = byUserId.get(userId);
        if (portfolio == null) return new HashMap<>();
        return portfolio.getHoldings();
    }
}

public class PortfolioTracker {

    public static void main(String[] args) {
        PortfolioService service = new PortfolioService();

        service.buy("u1", "RELIANCE", 100, 1_000);
        service.buy("u1", "RELIANCE", 50, 1_200);
        long fifoPnl = service.sell("u1", "RELIANCE", 120, 1_500);
        System.out.println("u1 FIFO realized cents=" + fifoPnl + " holdings=" + service.getHoldings("u1"));

        service.buy("u2", "TCS", 10, 3_000);
        service.buy("u2", "TCS", 10, 3_100);
        service.setSellStrategy("u2", "TCS", SellLotStrategyFactory.create(SellLotKind.LIFO));
        long lifoPnl = service.sell("u2", "TCS", 10, 3_500);
        System.out.println("u2 LIFO realized cents=" + lifoPnl + " holdings=" + service.getHoldings("u2"));

        System.out.println("portfolio tracker demo ok");
    }
}

/*
 * --- Question (as asked) ---
 * Portfolio: buy adds lots; sell reduces lots and returns realized P&L (sell - cost) * qty.
 * FIFO default; pluggable lot-matching on sell. Thread-safe per symbol per user; different
 * users / symbols proceed concurrently.
 *
 * --- FR ---
 * buy(userId, symbol, qty, priceCents); sell(...) → realized cents; getHoldings(userId).
 * SellLotStrategy FIFO vs LIFO via factory; setSellStrategy per user+symbol.
 *
 * --- NFR ---
 * No global portfolio lock. ConcurrentHashMap user → portfolio, symbol → SymbolHoldings;
 * ReentrantLock per SymbolHoldings (one user’s one symbol).
 *
 * --- SOLID ---
 * OCP: new SellLotStrategy. SRP: SymbolHoldings = lots; PortfolioService = router.
 *
 * --- Patterns ---
 * Strategy: FifoSellLotStrategy / LifoSellLotStrategy. Factory: SellLotStrategyFactory.
 * Facade: PortfolioService.
 */
