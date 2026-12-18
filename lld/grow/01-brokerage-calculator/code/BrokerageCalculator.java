import java.util.HashMap;
import java.util.Map;

/**
 * Grow — Brokerage calculator (ATM-style single file).
 * Run: javac BrokerageCalculator.java && java BrokerageCalculator
 */

// ========== ENUMS ==========

enum TradeType { EQUITY_DELIVERY, EQUITY_INTRADAY, FUTURES_OPTIONS }
enum TradeAction { BUY, SELL }
enum Plan { REGULAR, PRO, ULTRA }

// ========== DOMAIN ==========

class Trade {
    final String tradeId;
    final double amount;
    final TradeAction action;
    final TradeType type;
    final Plan plan;

    Trade(String tradeId, double amount, TradeAction action, TradeType type, Plan plan) {
        this.tradeId = tradeId;
        this.amount = amount;
        this.action = action;
        this.type = type;
        this.plan = plan;
    }
}

class ChargeBreakdown {
    final String tradeId;
    final double baseBrokerage;
    final double stt;
    final double transactionCharge;
    final double gst;
    final double total;

    ChargeBreakdown(String tradeId, double baseBrokerage, double stt,
                    double transactionCharge, double gst, double total) {
        this.tradeId = tradeId;
        this.baseBrokerage = baseBrokerage;
        this.stt = stt;
        this.transactionCharge = transactionCharge;
        this.gst = gst;
        this.total = total;
    }

    @Override
    public String toString() {
        return tradeId + " | base=" + baseBrokerage + " STT=" + stt
                + " txn=" + transactionCharge + " GST=" + gst + " TOTAL=" + total;
    }
}

// ========== STRATEGY: BROKER PLANS ==========

interface BrokerPlan {
    double baseBrokerage(Trade trade);
}

class RegularPlan implements BrokerPlan {
    private final Map<TradeType, Double> percentByType;

    RegularPlan(Map<TradeType, Double> percentByType) {
        this.percentByType = percentByType;
    }

    @Override
    public double baseBrokerage(Trade trade) {
        return trade.amount * percentByType.get(trade.type) / 100.0;
    }
}

class ProPlan implements BrokerPlan {
    private final Map<TradeType, Double> flatByType;

    ProPlan(Map<TradeType, Double> flatByType) {
        this.flatByType = flatByType;
    }

    @Override
    public double baseBrokerage(Trade trade) {
        return flatByType.get(trade.type);
    }
}

class UltraPlan implements BrokerPlan {
    private final double flat;

    UltraPlan(double flat) {
        this.flat = flat;
    }

    @Override
    public double baseBrokerage(Trade trade) {
        return flat;
    }
}

class BrokerPlanFactory {
    static BrokerPlan planFor(Plan plan) {
        if (plan == Plan.REGULAR) {
            Map<TradeType, Double> m = new HashMap<>();
            m.put(TradeType.EQUITY_DELIVERY, 0.5);
            m.put(TradeType.EQUITY_INTRADAY, 0.03);
            m.put(TradeType.FUTURES_OPTIONS, 0.05);
            return new RegularPlan(m);
        }
        if (plan == Plan.PRO) {
            Map<TradeType, Double> m = new HashMap<>();
            m.put(TradeType.EQUITY_DELIVERY, 20.0);
            m.put(TradeType.EQUITY_INTRADAY, 10.0);
            m.put(TradeType.FUTURES_OPTIONS, 15.0);
            return new ProPlan(m);
        }
        return new UltraPlan(10.0);
    }
}

// ========== SERVICE ==========

class BrokerageService {
    private final BrokerPlan brokerPlan;
    private final double gstPercent;
    private final double transactionCharge;
    private final Map<TradeType, Double> sttPercentOnSellEquity;

    BrokerageService(BrokerPlan brokerPlan, double gstPercent,
                     double transactionCharge,
                     Map<TradeType, Double> sttPercentOnSellEquity) {
        this.brokerPlan = brokerPlan;
        this.gstPercent = gstPercent;
        this.transactionCharge = transactionCharge;
        this.sttPercentOnSellEquity = sttPercentOnSellEquity;
    }

    boolean validate(Trade trade) {
        return trade != null && trade.amount > 0 && trade.type != null;
    }

    ChargeBreakdown calculate(Trade trade) {
        if (!validate(trade)) {
            throw new IllegalArgumentException("Invalid trade");
        }
        if (trade.action == TradeAction.BUY) {
            return new ChargeBreakdown(trade.tradeId, 0, 0, 0, 0, 0);
        }
        double base = brokerPlan.baseBrokerage(trade);
        double stt = calculateStt(trade);
        double gst = base * gstPercent / 100.0;
        double total = base + stt + transactionCharge + gst;
        return new ChargeBreakdown(trade.tradeId, base, stt, transactionCharge, gst, total);
    }

    private double calculateStt(Trade trade) {
        if (trade.type == TradeType.FUTURES_OPTIONS) {
            return 0;
        }
        Double pct = sttPercentOnSellEquity.get(trade.type);
        if (pct == null) {
            return 0;
        }
        return trade.amount * pct / 100.0;
    }
}

// ========== DRIVER ==========

public class BrokerageCalculator {

    private static Map<TradeType, Double> sttMap(double delivery, double intraday) {
        Map<TradeType, Double> m = new HashMap<>();
        m.put(TradeType.EQUITY_DELIVERY, delivery);
        m.put(TradeType.EQUITY_INTRADAY, intraday);
        return m;
    }

    public static void main(String[] args) {
        BrokerPlan plan = BrokerPlanFactory.planFor(Plan.REGULAR);
        BrokerageService svc = new BrokerageService(
                plan,
                18.0,
                10.0,
                sttMap(0.1, 0.025));

        Trade t1 = new Trade("T1", 100_000, TradeAction.SELL,
                TradeType.EQUITY_DELIVERY, Plan.REGULAR);
        ChargeBreakdown b1 = svc.calculate(t1);
        System.out.println(b1); // TOTAL=700

        Trade t2 = new Trade("T2", 200_000, TradeAction.BUY,
                TradeType.FUTURES_OPTIONS, Plan.ULTRA);
        System.out.println(svc.calculate(t2));
    }
}
