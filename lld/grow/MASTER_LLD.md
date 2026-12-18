# Master LLD — decision making (any question)

Use this when the prompt is **not** in the 12-problem list.  
Problem list + schedule: [`PLAN.md`](./PLAN.md).

---

## Approach any question

Work in this order (first 10 min on paper, then code).

| # | What | How |
|---|------|-----|
| 0 | **Clarify** | Input/output, errors, buy vs sell, concurrency or persistence in scope? |
| 1 | **Enums** | **Fixed closed sets** from the prompt (plan, side, order status). Values = what they listed. |
| 2 | **Domain** | **Nouns** (and actors): things with data — `Trade`, `Order`, breakdown/receipt types. Prefer simple immutable fields; not “beans only.” |
| 3 | **Service** | **Verbs** → **methods** on a service (e.g. `calculate`, `placeOrder`). One service per area; extra service class only if the problem has a clear second subdomain. |
| 4 | **Edge cases** | In those methods: validate input, reject bad state, legal status transitions. |
| 5 | **Strategy?** | Only if a **step inside** an action varies by type (e.g. base brokerage by plan). 2–3 tiny branches → `switch` / map OK; interface + classes when logic diverges. |
| 6 | **Pick impl** | See **Step 1** below: inject at startup vs **factory** when the **request** carries the type. |
| 7 | **Memory** | `Map` / list of entities **only** if requirements keep state (wallet, cache, order book). Pure in → out (calculator) → caller holds data. |
| 8 | **Concurrency** | Locks / `ConcurrentHashMap` only when **shared mutable** state and concurrent access. |
| 9 | **`main`** | Wire dependencies once (composition root), call service APIs, demo **happy + one edge** path. |

**Interfaces:** contract + multiple impls for **swappable behavior** (Strategy is the common case in machine coding). **Observer** = many listeners on an event; **Strategy** = **one** algorithm picked — same idea, different intent.

**Often mention if time:** idempotency (wallet/payment), extension (e.g. campaign on `BrokerPlan`).

### SOLID — how the approach above maps

You don’t need to recite these in the interview; the structure should show them.

| Principle | In our design |
|-----------|----------------|
| **S — Single responsibility** | **Step 3:** one service per **area** (charges, wallet, matching), not one class per method. Split when the problem has another **boundary** / reason to change. |
| **O — Open / closed** | **Step 5:** new plan or eviction mode = **new impl class** (+ factory/map entry), not editing core `calculate()` / match logic. |
| **L — Liskov substitution** | **Step 5–6:** service uses `BrokerPlan` (interface); any impl must honour the same contract for valid input. Enum is only the **key**; behavior stays behind the interface. |
| **I — Interface segregation** | **Step 5:** strategy interface = **minimal** methods every impl needs. Extra logic stays private on concrete classes — no fat interface. |
| **D — Dependency inversion** | **Step 6 + 9:** service depends on **interfaces**; `main` / factory supplies concrete impls. No `new RegularPlan()` inside service methods. |

### Design patterns — use vs skim

Grow syllabus highlights **Strategy, Factory, Observer**. Don’t force patterns — use only what the story needs.

**Use often (12-set / typical MC)**

| Pattern | When | Maps to approach |
|---------|------|------------------|
| **Strategy** | A step varies by type (plan, eviction, rail) | Step 5 |
| **Factory** | Runtime enum/key picks impl (`planFor`) | Step 6 — simple factory / map, not Abstract Factory unless the prompt says “families of products” |
| **Facade** | One API surface for `main` | Step 3 — usually the **service** itself, not a separate `XxxFacade` class |
| **Observer** | Many listeners on one event (notify, audit) | Fan-out after an action |
| **State** | Lifecycle / status (order, booking) | Step 4 — enum + valid transitions; bigger problems → state objects |
| **Adapter** | External API ≠ your port (PSP, gateway) | Wrap third-party interface behind yours |

**Sometimes**

| Pattern | When |
|---------|------|
| **Singleton** | One shared instance (config, rate table) — often just **create once in `main`** and inject; no `getInstance()` required |
| **Decorator** | Add behavior on top (e.g. campaign wraps `BrokerPlan`) — optional extension hook |
| **Chain of Responsibility** | Pass work along handlers until one handles it: **vending** change/coin dispensers, **logging** levels/handlers, **notification** try provider₁ → provider₂ until success on a channel. Not every `for` loop — need **stop when handled** (or explicit “next handler”). |

**Skim only (rare in Grow-style LLD)**

| Pattern | Typical context (usually not worth coding in 90 min) |
|---------|--------------------------------------------------------|
| **Builder** | Many optional fields on one object |
| **Prototype** | Clone-heavy domains (games, assets) |
| **Composite / Iterator** | File-tree style traversal |
| **Command** | Undo / queued actions — different from Chain of Responsibility |
| **Proxy / Visitor / Template method** | Know the name; apply only if the question is obviously about that |

**Not GoF but common:** in-memory **`Map` / repository** when state persists across calls (Step 7).

---

## Step 1 — Two questions only

### Q1: Does behaviour change by **type**?

Examples: fees, eviction, notification channel, split rule, payment rail, broker plan.

| Answer | Action |
|--------|--------|
| **No** — one way only | Single class; no Strategy |
| **Yes** | **Strategy** — interface + implementations |

### Q2: **Who** chooses the type, and **when**?

| Who / when | Wiring |
|------------|--------|
| **You / config at startup** — one impl per deployment, wired in `main` or Spring | **No factory in your code** — pick impl once at **composition root** |
| **Caller / request at runtime** — `Plan`, `PaymentMethod`, `EVICTION=LRU`, user picks in UI | **Factory** (if-else, map, or framework) — **key in → impl out** |

Everything else: entities, service, validation = normal OOP.

The 12 folders are **rehearsed examples** of this check, not a different ruleset.

---

## Strategy **without** factory (valid)

| Case | What you do |
|------|-------------|
| **Only one algorithm** | No Strategy — one class |
| **Choice once at startup** | `main` / Spring: `new BrokerageService(new LruEviction())` — user never switches in the request path |
| **Caller already has the impl** | `new OrderService(pricingStrategy)` — constructor injection; factory (if any) is **above** this layer |
| **Framework is the factory** | Spring `@Bean` / `@Qualifier` — container resolves impl; you don’t write `planFor()` |

**Production:** Core logic depends on **interfaces**, not `new ConcretePlan()` inside methods. **Who** constructs: composition root or factory — not scattered `new` in services.

---

## Strategy **with** factory (worth it)

- Request carries type: `plan=REGULAR`, `channel=SMS`, `eviction=LRU`.
- Map **input → impl** in **one place**; service stays dumb: e.g. `calculate(trade, planEnum)` → internally `planFactory.planFor(planEnum)`.
- Factory = **that mapping**, not “because Strategy exists.”

---

## Factory implementation pick

| Situation | Prefer |
|-----------|--------|
| Few **fixed** types (3–4), different `new` per branch | **if-else / `switch`** or **immutable `Map.of`** with **pre-built** instances |
| **Many** types, or **dynamic** register, or **config-driven** keys | **Map registry** |
| Stateless strategy, fixed config | **Object in map** — reuse on every `get()` |
| **New instance** each `get()`, or **expensive / lazy** create | **`Supplier`** — `() -> new ...` then `.get()` |

| Map value | Effect |
|-----------|--------|
| `BrokerPlan` instance | **Reuse** same object |
| `Supplier<BrokerPlan>` | **Create** (or lazy-create) on each `.get()` |

---

## Anti-patterns

| Avoid | Do instead |
|-------|------------|
| `switch(plan)` + `new RegularPlan()` **inside** service method | Factory or inject `BrokerPlan` |
| Factory “for every user” | Factory for **type/key** (plan, channel), unless user literally picks plan per request |
| `Supplier` for simple stateless brokerage plans | if-else or `Map.of` with shared instances |

---

## Quick flow (cheat line)

```text
Clarify → enums → nouns → verbs (service methods) → edge cases
"What step varies?" → Strategy (if needed) → startup inject OR runtime factory
Memory / locks only if the story needs them → main()
```

---

## Golden lines

**Lambda:** A short way to write “do this when called” without a whole named class — and callbacks are often written that way; but lambdas are also used for sorting, streams, suppliers — not only callbacks.
