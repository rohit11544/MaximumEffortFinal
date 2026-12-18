import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/** Grow wallet — idempotent credit/debit, per-user ledger. Per-wallet {@link ReentrantLock}. */


enum TransactionType { DEPOSIT, WITHDRAW, EXPENSE, RECEIPT }

class Transaction {
    public final String transactionId;
    public final String idempotencyKey;
    public final String userId;
    public final TransactionType type;
    public final long amountCents;

    public Transaction(String transactionId, String idempotencyKey, String userId,
                       TransactionType type, long amountCents) {
        this.transactionId = transactionId;
        this.idempotencyKey = idempotencyKey;
        this.userId = userId;
        this.type = type;
        this.amountCents = amountCents;
    }
}

    /** Append-only history for one user; mutated only under {@link Wallet#getLock()}. */
class Ledger {
    private final List<Transaction> entries = new ArrayList<>();

    void append(Transaction tx) {
        entries.add(tx);
    }

    List<Transaction> copyEntries() {
        return new ArrayList<>(entries);
    }
}

class Wallet {
    private final String userId;
    private final ReentrantLock lock = new ReentrantLock();
    private final Ledger ledger = new Ledger();
    private long balanceCents;

    Wallet(String userId) {
        this.userId = userId;
    }

    String getUserId() { return userId; }
    ReentrantLock getLock() { return lock; }
    long getBalanceCents() { return balanceCents; }

        /** Snapshot for reads; uses wallet lock internally. */
    List<Transaction> getLedgerSnapshot() {
        lock.lock();
        try {
            return ledger.copyEntries();
        } finally {
            lock.unlock();
        }
    }

        /** Call only while holding {@link #getLock()}. */
    void credit(long amountCents) {
        if (amountCents <= 0) throw new IllegalArgumentException("amount");
        balanceCents += amountCents;
    }

        /** Call only while holding {@link #getLock()}. */
    void debit(long amountCents) {
        if (amountCents <= 0) throw new IllegalArgumentException("amount");
        if (balanceCents < amountCents) throw new IllegalStateException("insufficient");
        balanceCents -= amountCents;
    }

        /** Call only while holding {@link #getLock()}. */
    void appendLedger(Transaction tx) {
        ledger.append(tx);
    }
}

class WalletService {
    private final Map<String, Wallet> wallets = new ConcurrentHashMap<>();
    private final Map<String, Transaction> byIdempotencyKey = new ConcurrentHashMap<>();

    public Wallet getOrCreate(String userId) {
        return wallets.computeIfAbsent(userId, Wallet::new);
    }

    public Transaction process(String idempotencyKey, String userId,
                               TransactionType type, long amountCents) {
        Wallet w = getOrCreate(userId);
        ReentrantLock lock = w.getLock();
        lock.lock();
        try {
            Transaction existing = byIdempotencyKey.get(idempotencyKey);
            if (existing != null) {
                return existing;
            }

            if (type == TransactionType.DEPOSIT || type == TransactionType.RECEIPT) {
                w.credit(amountCents);
            } else if (type == TransactionType.WITHDRAW || type == TransactionType.EXPENSE) {
                w.debit(amountCents);
            } else {
                throw new IllegalArgumentException("type");
            }

            Transaction tx = new Transaction(
                    UUID.randomUUID().toString(), idempotencyKey, userId, type, amountCents);
            w.appendLedger(tx);
            byIdempotencyKey.put(idempotencyKey, tx);
            return tx;
        } finally {
            lock.unlock();
        }
    }
}

public class WalletLedger {

    public static void main(String[] args) {
        WalletService svc = new WalletService();
        svc.process("k1", "u1", TransactionType.DEPOSIT, 1000);
        svc.process("k2", "u1", TransactionType.WITHDRAW, 300);
        Wallet w = svc.getOrCreate("u1");
        System.out.println("balance=" + w.getBalanceCents());
        System.out.println("ledgerEntries=" + w.getLedgerSnapshot().size());
    }
}

/*
 * --- Question (as asked) ---
 * Design a multi-user wallet. credit(userId, amount, type, idempotencyKey) and
 * debit(userId, amount, type, idempotencyKey); debit fails if balance insufficient.
 * Types: DEPOSIT, WITHDRAW, EXPENSE, RECEIPT. Same idempotencyKey twice → same
 * result, no double apply. Safe when many threads hit the same user's wallet.
 *
 * --- FR ---
 * Multi-user wallet: credit/debit with types DEPOSIT, WITHDRAW, EXPENSE, RECEIPT.
 * IdempotencyKey: duplicate request returns same transaction, no double apply.
 * Per user: current balance + append-only ledger (transaction history).
 * Invalid amount or insufficient balance fails clearly; no ledger row on failed debit.
 *
 * --- NFR ---
 * Thread-safe for concurrent requests on the same user; different users do not block each other.
 * O(1) idempotency lookup; balance update O(1).
 *
 * --- Concurrency ---
 * Per-wallet ReentrantLock: one critical section for idempotency check, balance, ledger append.
 * ConcurrentHashMap for wallet lookup only; mutations happen under that user's lock.
 *
 * --- Wallet vs ledger (model) ---
 * One aggregate per user: Wallet owns balance + Ledger (history). Ledger does not own Wallet.
 * Alternative: separate maps keyed by userId — same lock scope must cover both.
 *
 * --- SOLID ---
 * SRP: Wallet = balance + history; WalletService = orchestration + idempotency index.
 * DIP: callers use WalletService facade, not raw balance fields.
 *
 * --- Patterns ---
 * Facade: WalletService.process(...). No strategy/factory for this MVP.
 */
