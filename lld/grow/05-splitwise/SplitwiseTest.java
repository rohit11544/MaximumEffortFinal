import java.util.Arrays;
import java.util.Map;

public class SplitwiseTest {
    static void check(boolean c, String m) { if (!c) throw new AssertionError(m); }

    static void testEqualSplit() {
        SplitwiseService app = new SplitwiseService();
        app.addExpense("g1", "A", 300, Arrays.asList("A", "B", "C"));
        Map<String, Long> balances = app.getBalances("g1");
        check(balances.get("A") == 200, "A net");
        check(balances.get("B") == -100 && balances.get("C") == -100, "B,C owe");
    }

    static void testExactSplit() {
        SplitwiseService app = new SplitwiseService();
        Map<String, Long> shares = new java.util.HashMap<>();
        shares.put("A", 200L);
        shares.put("B", 300L);
        app.addExpense("g1", "A", 500, SplitStrategyFactory.exactShares(shares),
                Arrays.asList("A", "B"));
        Map<String, Long> balances = app.getBalances("g1");
        check(balances.get("A") == 300, "A paid 500 owes 200 share");
        check(balances.get("B") == -300, "B owes 300");
    }

    static void testGroupsIsolated() {
        SplitwiseService app = new SplitwiseService();
        app.addExpense("g1", "A", 100, Arrays.asList("A", "B"));
        app.addExpense("g2", "X", 100, Arrays.asList("X", "Y"));
        check(app.getBalances("g1").get("A") == 50, "g1 only");
        check(app.getBalances("g2").get("X") == 50, "g2 only");
    }

    public static void main(String[] args) {
        testEqualSplit();
        testExactSplit();
        testGroupsIsolated();
        System.out.println("05-splitwise: all tests passed");
    }
}
