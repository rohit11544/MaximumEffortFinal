public class PaymentGatewayTest {
    static void check(boolean c, String m) { if (!c) throw new AssertionError(m); }

    public static void main(String[] args) {
        PaymentGateway.main(new String[0]);
        System.out.println("13-payment-gateway: ok");
    }
}
