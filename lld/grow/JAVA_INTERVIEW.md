# Java & design — Grow debrief crib

Use in **last 30 min** of machine coding + any Java fundamentals questions (reported in DSA round too).

---

## C++ vs Java (short)

| Topic | C++ | Java |
|--------|-----|------|
| Memory | Manual `new/delete`, RAII | **GC** — objects on heap, unreachable collected |
| Pointers | Raw pointers, arithmetic | **References only** — no pointer math |
| Multiple inheritance | Classes + virtual | **Single class** inheritance; **interfaces** for multiple types |
| Templates | Compile-time generics | **Generics** with erasure (runtime `List` is `List`) |
| Primitives | `int` on stack/value | `int` + **wrappers** `Integer`, autoboxing |
| Strings | `std::string` mutable-ish | **`String` immutable** — use `StringBuilder` for concat in loops |
| Equality | `==` may compare addresses | `==` references · **`.equals()`** value (override with `hashCode`) |
| Destructors | ~dtor() | **No destructors** — `try-finally` / try-with-resources (`AutoCloseable`) |
| Threads | `std::thread` | **`Thread`**, `ExecutorService`, `synchronized`, `java.util.concurrent` |
| Compile | To native | **Bytecode** → JVM (write once, run anywhere) |

**One line:** Java trades manual memory/control for **GC, JVM safety, and rich concurrency libs**.

---

## SOLID (one line each + Grow example)

| Principle | Meaning | Grow example |
|-----------|---------|----------------|
| **S**RP | One reason to change per class | `BrokerageCalculator` calculates; `RegularPlan` only brokerage % |
| **O**CP | Extend via new types, not editing core | New `UltraPlan` class, don’t patch `switch(plan)` |
| **L**SP | Subtypes substitutable | Any `BrokerPlan` works in calculator |
| **I**SP | Small interfaces | `EvictionPolicy` not fat `Cache` |
| **D**IP | Depend on abstractions | `BrokerageCalculator(BrokerPlan plan)` not concrete Regular |

---

## Patterns (name them in debrief)

| Pattern | Where in `lld/grow/` |
|---------|----------------------|
| **Strategy** | Broker plans, eviction, split type, notification channel |
| **Factory** | `BrokerPlanFactory.from(Plan)` |
| **Observer** | Price tick → alerts; ball event → scoreboard |
| **Facade** | `WalletService` over accounts |

---

## Concurrency (Grow criterion 05)

```java
// Per-wallet lock
synchronized (wallet) { debit(...); }

// Or
private final ConcurrentHashMap<String, Wallet> wallets;

// Idempotency
if (seen.putIfAbsent(idempotencyKey, tx) != null) return seen.get(key);
```

Say: **“In prod: DB unique on idempotency_key, optimistic locking on balance.”**

---

## `equals` / `hashCode`

Override **together** if using `HashMap` keys. Contract: equal objects → same hash.

---

## `final`

- `final` field → assign once  
- `final` class → no subclass  
- `final` method → no override  

---

## Checked vs unchecked

- **Checked** (`IOException`) — must catch or declare  
- **Unchecked** (`RuntimeException`, NPE) — optional handle  

---

## Back-to-back drill answers

**Why interface not abstract class?** Multiple inheritance of type; implementation separate.

**Immutable object?** `final` fields, no setters, defensive copy on getters.

**Thread-safe singleton?** enum singleton or `synchronized getInstance()` (mention double-checked locking only if asked).

**Fail debit?** Throw `InsufficientFundsException` or return `Result` — **don’t** negative balance for wallet.
