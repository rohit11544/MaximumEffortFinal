public class StockBrokerMatchingTest {
    static void check(boolean c, String m) { if (!c) throw new AssertionError(m); }

    static void testPartialFill() {
        BrokerService broker = new BrokerService();
        broker.registerUser("admin", Role.ADMIN);
        broker.listStock("admin", "X", 100_00);
        broker.seedHolding("seller1", "X", 10);
        broker.deposit("buyer1", 1_000_000);
        broker.placeOrder(new Order("s1", "seller1", "X", Side.SELL, 100_00, 10));
        broker.placeOrder(new Order("b1", "buyer1", "X", Side.BUY, 102_00, 8));
        check(broker.getMatches("X").size() == 1, "one match");
        MatchRecord m = broker.getMatches("X").get(0);
        check(m.qty == 8 && m.priceCents == 100_00, "fill @100 qty 8");
    }

    public static void main(String[] args) {
        testPartialFill();
        System.out.println("03-stock-broker-matching: all tests passed");
    }
}
