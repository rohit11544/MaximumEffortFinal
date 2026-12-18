import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

enum AlertKind { ABOVE, BELOW }

interface AlertRule {
    boolean matches(long ltpCents);
}

class AboveThresholdRule implements AlertRule {
    private final long thresholdCents;

    AboveThresholdRule(long thresholdCents) {
        this.thresholdCents = thresholdCents;
    }

    @Override
    public boolean matches(long ltpCents) {
        return ltpCents >= thresholdCents;
    }
}

class BelowThresholdRule implements AlertRule {
    private final long thresholdCents;

    BelowThresholdRule(long thresholdCents) {
        this.thresholdCents = thresholdCents;
    }

    @Override
    public boolean matches(long ltpCents) {
        return ltpCents <= thresholdCents;
    }
}

class AlertRuleFactory {
    static AlertRule create(AlertKind kind, long thresholdCents) {
        if (kind == AlertKind.BELOW) {
            return new BelowThresholdRule(thresholdCents);
        }
        return new AboveThresholdRule(thresholdCents);
    }
}

class PriceAlert {
    private static final AtomicLong ID_SEQ = new AtomicLong();

    final String alertId;
    final String userId;
    final String symbol;
    final AlertRule rule;
    boolean triggered;

    PriceAlert(String userId, String symbol, AlertRule rule) {
        this.alertId = "a" + ID_SEQ.incrementAndGet();
        this.userId = userId;
        this.symbol = symbol;
        this.rule = rule;
    }
}

/** Observer: notified when a rule fires (notify-only; not GTT / auto-order). */
interface AlertListener {
    void onTriggered(PriceAlert alert, long ltpCents);
}

class LoggingAlertListener implements AlertListener {
    @Override
    public void onTriggered(PriceAlert alert, long ltpCents) {
        System.out.println("notify user=" + alert.userId + " symbol=" + alert.symbol
                + " ltpCents=" + ltpCents + " alertId=" + alert.alertId);
    }
}

class SymbolAlertBook {
    private final ReentrantLock lock = new ReentrantLock();
    private final List<PriceAlert> alerts = new ArrayList<>();

    void add(PriceAlert alert) {
        lock.lock();
        try {
            alerts.add(alert);
        } finally {
            lock.unlock();
        }
    }

    List<PriceAlert> onTick(long ltpCents) {
        List<PriceAlert> fired = new ArrayList<>();
        lock.lock();
        try {
            for (PriceAlert alert : alerts) {
                if (alert.triggered || !alert.rule.matches(ltpCents)) {
                    continue;
                }
                alert.triggered = true;
                fired.add(alert);
            }
        } finally {
            lock.unlock();
        }
        return fired;
    }
}

class PriceAlertService {
    private final Map<String, SymbolAlertBook> bookBySymbol = new ConcurrentHashMap<>();
    private final List<AlertListener> listeners = new ArrayList<>();

    void addListener(AlertListener listener) {
        listeners.add(listener);
    }

    String addAlert(String userId, String symbol, AlertKind kind, long thresholdCents) {
        PriceAlert alert = new PriceAlert(userId, symbol, AlertRuleFactory.create(kind, thresholdCents));
        bookBySymbol.computeIfAbsent(symbol, s -> new SymbolAlertBook()).add(alert);
        return alert.alertId;
    }

    List<String> onTick(String symbol, long ltpCents) {
        SymbolAlertBook book = bookBySymbol.get(symbol);
        if (book == null) {
            return new ArrayList<>();
        }
        List<PriceAlert> fired = book.onTick(ltpCents);
        List<String> userIds = new ArrayList<>();
        for (PriceAlert alert : fired) {
            userIds.add(alert.userId);
            for (AlertListener listener : listeners) {
                listener.onTriggered(alert, ltpCents);
            }
        }
        return userIds;
    }
}

public class PriceAlerts {

    public static void main(String[] args) {
        PriceAlertService service = new PriceAlertService();
        service.addListener(new LoggingAlertListener());

        service.addAlert("u1", "RELIANCE", AlertKind.ABOVE, 2_500_00);
        service.addAlert("u2", "RELIANCE", AlertKind.BELOW, 2_400_00);
        service.addAlert("u3", "TCS", AlertKind.ABOVE, 3_500_00);

        System.out.println("tick RELIANCE 2490 -> users " + service.onTick("RELIANCE", 2_490_00));
        System.out.println("tick RELIANCE 2501 -> users " + service.onTick("RELIANCE", 2_501_00));
        System.out.println("re-tick RELIANCE 2600 -> users " + service.onTick("RELIANCE", 2_600_00));
        System.out.println("tick TCS 3600 -> users " + service.onTick("TCS", 3_600_00));
        System.out.println("price alerts demo ok");
    }
}

/*
 * --- Question (as asked) ---
 * Users set price alerts on symbols (above/below threshold). On market tick (LTP),
 * fire matching alerts once and notify user — alert only, not GTT / auto-order.
 *
 * --- FR ---
 * addAlert(userId, symbol, kind, thresholdCents); onTick(symbol, ltpCents) → triggered userIds.
 * One-shot per alert (triggered flag). Index alerts by symbol for O(alerts on symbol) per tick.
 *
 * --- NFR ---
 * ConcurrentHashMap symbol → SymbolAlertBook; ReentrantLock per symbol so RELIANCE ticks
 * do not block TCS; thread-safe add + onTick on same symbol.
 *
 * --- SOLID ---
 * OCP: new AlertRule impl + factory case. SRP: SymbolAlertBook holds rules; service routes ticks.
 *
 * --- Patterns ---
 * Strategy: AboveThresholdRule / BelowThresholdRule. Observer: AlertListener on fire.
 * Facade: PriceAlertService. (Not full pub-sub market feed — onTick is the feed entry.)
 */
