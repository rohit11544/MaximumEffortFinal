import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

interface SplitStrategy {
    Map<String, Long> split(long totalCents, List<String> participants);
}

class EqualSplitStrategy implements SplitStrategy {
    @Override
    public Map<String, Long> split(long totalCents, List<String> participants) {
        if (participants.isEmpty()) throw new IllegalArgumentException("empty participants");
        if (totalCents <= 0) throw new IllegalArgumentException("amount");
        long each = totalCents / participants.size();
        Map<String, Long> shares = new HashMap<>();
        for (String p : participants) {
            shares.put(p, each);
        }
        return shares;
    }
}

/** Per-expense exact amounts; create via SplitStrategyFactory.exactShares for each add. */
class ExactSplitStrategy implements SplitStrategy {
    private final Map<String, Long> shareCentsByUser;

    ExactSplitStrategy(Map<String, Long> shareCentsByUser) {
        this.shareCentsByUser = new HashMap<>(shareCentsByUser);
    }

    @Override
    public Map<String, Long> split(long totalCents, List<String> participants) {
        long sum = 0;
        for (Long share : shareCentsByUser.values()) {
            sum += share;
        }
        if (sum != totalCents) {
            throw new IllegalArgumentException("exact shares must sum to total");
        }
        for (String p : participants) {
            if (!shareCentsByUser.containsKey(p)) {
                throw new IllegalArgumentException("participant missing from exact shares: " + p);
            }
        }
        return new HashMap<>(shareCentsByUser);
    }
}

class SplitStrategyFactory {
    static SplitStrategy exactShares(Map<String, Long> shareCentsByUser) {
        return new ExactSplitStrategy(shareCentsByUser);
    }
}

class Settlement {
    final String fromUserId;
    final String toUserId;
    final long amountCents;

    Settlement(String fromUserId, String toUserId, long amountCents) {
        this.fromUserId = fromUserId;
        this.toUserId = toUserId;
        this.amountCents = amountCents;
    }

    @Override
    public String toString() {
        return fromUserId + " pays " + toUserId + " " + amountCents;
    }
}

class BalanceSimplifier {
    private static class Entry {
        final String userId;
        long amountCents;

        Entry(String userId, long amountCents) {
            this.userId = userId;
            this.amountCents = amountCents;
        }
    }

    static List<Settlement> simplify(Map<String, Long> netBalanceCents) {
        PriorityQueue<Entry> creditors = new PriorityQueue<>(
                (a, b) -> Long.compare(b.amountCents, a.amountCents));
        PriorityQueue<Entry> debtors = new PriorityQueue<>(
                (a, b) -> Long.compare(b.amountCents, a.amountCents));
        for (Map.Entry<String, Long> e : netBalanceCents.entrySet()) {
            if (e.getValue() > 0) {
                creditors.offer(new Entry(e.getKey(), e.getValue()));
            } else if (e.getValue() < 0) {
                debtors.offer(new Entry(e.getKey(), -e.getValue()));
            }
        }
        List<Settlement> settlements = new ArrayList<>();
        while (!creditors.isEmpty() && !debtors.isEmpty()) {
            Entry creditor = creditors.poll();
            Entry debtor = debtors.poll();
            long pay = Math.min(creditor.amountCents, debtor.amountCents);
            settlements.add(new Settlement(debtor.userId, creditor.userId, pay));
            creditor.amountCents -= pay;
            debtor.amountCents -= pay;
            if (creditor.amountCents > 0) {
                creditors.offer(creditor);
            }
            if (debtor.amountCents > 0) {
                debtors.offer(debtor);
            }
        }
        return settlements;
    }
}

/**
 * One group's ledger: userId -> net balance (positive = others owe them).
 * Per-group lock — different groups can add expenses concurrently.
 */
class GroupLedger {
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, Long> netBalanceCents = new HashMap<>();
    private SplitStrategy splitStrategy = new EqualSplitStrategy();

    void setSplitStrategy(SplitStrategy splitStrategy) {
        lock.lock();
        try {
            this.splitStrategy = splitStrategy;
        } finally {
            lock.unlock();
        }
    }

    void addExpense(String payerId, long amountCents, List<String> participantIds) {
        addExpense(payerId, amountCents, splitStrategy, participantIds);
    }

    void addExpense(String payerId, long amountCents, SplitStrategy strategy, List<String> participantIds) {
        if (payerId == null || participantIds == null || participantIds.isEmpty()) {
            throw new IllegalArgumentException("invalid expense");
        }
        lock.lock();
        try {
            Map<String, Long> shares = strategy.split(amountCents, participantIds);
            netBalanceCents.merge(payerId, amountCents, Long::sum);
            for (Map.Entry<String, Long> entry : shares.entrySet()) {
                netBalanceCents.merge(entry.getKey(), -entry.getValue(), Long::sum);
            }
        } finally {
            lock.unlock();
        }
    }

    Map<String, Long> getBalances() {
        lock.lock();
        try {
            return new HashMap<>(netBalanceCents);
        } finally {
            lock.unlock();
        }
    }

    List<Settlement> simplify() {
        lock.lock();
        try {
            return BalanceSimplifier.simplify(netBalanceCents);
        } finally {
            lock.unlock();
        }
    }
}

/** Facade: route by groupId; each group has its own GroupLedger and lock. */
class SplitwiseService {
    private final Map<String, GroupLedger> groups = new ConcurrentHashMap<>();

    void addExpense(String groupId, String payerId, long amountCents, List<String> participantIds) {
        if (groupId == null || groupId.isEmpty()) throw new IllegalArgumentException("groupId");
        groups.computeIfAbsent(groupId, id -> new GroupLedger())
                .addExpense(payerId, amountCents, participantIds);
    }

    void addExpense(String groupId, String payerId, long amountCents, SplitStrategy strategy,
                    List<String> participantIds) {
        if (groupId == null || groupId.isEmpty()) throw new IllegalArgumentException("groupId");
        groups.computeIfAbsent(groupId, id -> new GroupLedger())
                .addExpense(payerId, amountCents, strategy, participantIds);
    }

    void setSplitStrategy(String groupId, SplitStrategy strategy) {
        groups.computeIfAbsent(groupId, id -> new GroupLedger()).setSplitStrategy(strategy);
    }

    Map<String, Long> getBalances(String groupId) {
        GroupLedger ledger = groups.get(groupId);
        if (ledger == null) return new HashMap<>();
        return ledger.getBalances();
    }

    List<Settlement> simplify(String groupId) {
        GroupLedger ledger = groups.get(groupId);
        if (ledger == null) return new ArrayList<>();
        return ledger.simplify();
    }
}

public class Splitwise {

    public static void main(String[] args) {
        SplitwiseService app = new SplitwiseService();
        app.addExpense("trip-goa", "A", 300, Arrays.asList("A", "B", "C"));
        System.out.println("goa equal=" + app.getBalances("trip-goa"));

        Map<String, Long> exact = new HashMap<>();
        exact.put("A", 200L);
        exact.put("B", 300L);
        app.addExpense("trip-goa", "A", 500, SplitStrategyFactory.exactShares(exact),
                Arrays.asList("A", "B"));
        System.out.println("goa after exact=" + app.getBalances("trip-goa"));
        System.out.println("goa simplify=" + app.simplify("trip-goa"));

        app.addExpense("home-flat", "B", 200, Arrays.asList("B", "C"));
        System.out.println("flat=" + app.getBalances("home-flat"));
        System.out.println("flat simplify=" + app.simplify("home-flat"));
    }
}

/*
 * --- Question (as asked) ---
 * Design a Splitwise-style expense sharing system. Users in groups add expenses:
 * one person pays; split among participants. Track net balances per user per group.
 * Equal or exact per expense via SplitStrategy on addExpense (OCP). simplify: who pays whom from nets.
 * Safe under concurrent adds — different groups should not block each other.
 *
 * --- FR ---
 * addExpense(..., participantIds) = equal; addExpense(..., strategy, ids) per expense (exactShares map).
 * getBalances(groupId); simplify(groupId) -> greedy max creditor vs max debtor.
 * Ledger: credit payer +total, debit each share from strategy.split().
 *
 * --- NFR ---
 * Thread-safe and concurrent across groups: O(participants) per expense.
 *
 * --- Concurrency ---
 * ConcurrentHashMap groupId -> GroupLedger. Each GroupLedger has its own ReentrantLock on
 * net balances — thread-safe within a group; concurrent across groups (not one global lock).
 * SplitwiseService only routes; no facade-wide lock on all groups.
 *
 * --- SOLID ---
 * OCP: new SplitStrategy + factory. SRP: GroupLedger = one group balances; SplitwiseService = router.
 *
 * --- Patterns ---
 * Strategy: SplitStrategy. Factory: SplitStrategyFactory.exactShares(map). Facade: SplitwiseService.
 *
 * --- No SplitKind / create(EQUAL) ---
 * Equal is stateless (only total + participants); exact/% need per-expense state in the strategy
 * object (share map). One enum+create(kind) fits equal only — exact would need a fat context or
 * unused params (poor ISP at the factory API). Default addExpense uses EqualSplitStrategy; exact
 * uses SplitStrategyFactory.exactShares(map) on addExpense(..., strategy, ids).
 */
