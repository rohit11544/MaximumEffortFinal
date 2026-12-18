public class WalletLedgerTest {
    static void check(boolean c, String m) { if (!c) throw new AssertionError(m); }

    static void testIdempotency() {
        WalletService svc = new WalletService();
        Transaction a = svc.process("idem-1", "u1", TransactionType.DEPOSIT, 500);
        Transaction b = svc.process("idem-1", "u1", TransactionType.DEPOSIT, 500);
        check(a.transactionId.equals(b.transactionId), "same tx");
        check(svc.getOrCreate("u1").getBalanceCents() == 500, "no double credit");
        check(svc.getOrCreate("u1").getLedgerSnapshot().size() == 1, "one ledger row");
    }

    static void testInsufficient() {
        WalletService svc = new WalletService();
        svc.process("d1", "u2", TransactionType.DEPOSIT, 100);
        try {
            svc.process("w1", "u2", TransactionType.WITHDRAW, 200);
            throw new AssertionError("expected fail");
        } catch (IllegalStateException e) {
        }
    }

    public static void main(String[] args) {
        testIdempotency();
        testInsufficient();
        System.out.println("02-wallet-ledger: all tests passed");
    }
}
