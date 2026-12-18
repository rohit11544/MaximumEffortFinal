# 01 — Brokerage calculator

**Source:** Grow SDE-2 machine coding **passed** — [LC Discuss Sep 2026](https://leetcode.com/discuss/post/8539548/groww-sde-2-interview-experience-15-yoe-g5r4h/)  
**Duration:** ~1 h (reports: interviewer may join late; still finish **runnable** code)

---

## Interview question (as asked)

> **Build a brokerage calculator** that computes **charges for stock trades** based on **broker plan** and **trade type** (segment).  
> Support **multiple trades** in a batch: for each trade, produce a **line-item breakdown** (brokerage, taxes, fees, total).  
> **Extension (if time):** marketing **campaigns** — e.g. discounted brokerage on particular trade days.

You may get trades as a list or one-by-one in `main`; clarify input format in the first 10 minutes.

---

## Functional requirements

### Trade types (segment)

| Type | Description |
|------|-------------|
| **Equity delivery** | Buy/sell for delivery (T+1 settlement) |
| **Equity intraday** | Same-day square-off |
| **Futures & options (F&O)** | Derivatives |

Each trade has: **trade id**, **segment/type**, **buy or sell**, **trade amount** (₹), **broker plan**.

### Broker plans — base brokerage

| Plan | Equity delivery | Equity intraday | F&O |
|------|-----------------|-----------------|-----|
| **Regular** | 0.5% of amount | 0.03% of amount | 0.05% of amount |
| **Pro** | ₹20 flat | ₹10 flat | ₹15 flat |
| **Ultra** | ₹10 flat | ₹10 flat | ₹10 flat |

### Additional charges (all plans)

| Charge | Rule |
|--------|------|
| **STT** | **Sell only:** delivery **0.1%** of amount · intraday **0.025%** of amount · **F&O: 0** in reference solution (confirm in interview) |
| **GST** | **18%** on **base brokerage** (not on full trade amount) |
| **Transaction charge** | **₹10** flat per trade |

### Behaviour

- **Calculate** base brokerage + STT + transaction charge + GST → **total charges** per trade.
- **Output** a **detailed breakdown** per trade (not only total).
- **Validate** inputs: amount **> 0**; valid trade type / plan / side.
- **Invalid trade** → reject or return error (define with interviewer).

### Clarify in interview (not always in PDF)

| Topic | Reference / passed candidate |
|--------|------------------------------|
| **Buy side** | Many solutions charge **only on Sell**; **Buy → ₹0** total charges |
| **Batch** | Process list of trades; print one row per trade id |

### Sample I/O

**Input (conceptual):**

```text
T1 | EQ | Delivery | Sell | ₹100,000 | Regular
T2 | FO | Intraday | Buy  | ₹200,000 | Ultra
```

**Output (charges row):**

```text
tradeId | baseBrokerage | STT | transactionCharge | GST | totalCharges
```

**T1 (Sell, Delivery, Regular, ₹100,000):**

| Line | Calculation | ₹ |
|------|-------------|---|
| Base brokerage | 0.5% × 100,000 | 500 |
| STT | 0.1% × 100,000 | 100 |
| Transaction | flat | 10 |
| GST | 18% × 500 | 90 |
| **Total** | | **700** |

### Extension (P2 — if MVP done)

- **Campaign / discount** on selected calendar days (reduce base brokerage via `BrokerageAdjustment` or decorator).
- New plan type without rewriting calculator core (**OCP**).

---

## Non-functional requirements

Aligned with Grow **Round 02 machine coding** rubric:

| # | Criterion | For this problem |
|---|-----------|------------------|
| **01** | Scope & MVP | One **Sell** path correct (T1) before campaigns; batch second |
| **02** | Design | **Class diagram** before code: `Trade`, `BrokerPlan`, `BrokerageCalculator`, `ChargeBreakdown` |
| **03** | Code quality | Clear names; validation; **state rounding** (`double` vs `BigDecimal`) aloud |
| **04** | Extensibility (**OCP**) | **`BrokerPlan` interface** — Regular / Pro / Ultra; factory or registry for new plans |
| **05** | Concurrency | Usually **single-threaded** MVP; say “per-trade calc is stateless; prod would be thread-safe service” |

| NFR | Expectation |
|-----|-------------|
| **Runnable** | `main` or tests with T1 → total **700** |
| **Maintainability** | Tax rates / flat fees in config maps or constants, not scattered magic numbers |
| **Testability** | Pure functions for breakdown; easy unit test per plan |
| **Time box** | Working MVP ~90 min; debug with println is OK (passed candidate went slightly over) |

---

## Code layout (ATM-style — one file)

```text
lld/grow/01-brokerage-calculator/code/Main.java
  Trade, ChargeBreakdown
  BrokerPlan ← RegularPlan, ProPlan, UltraPlan
  BrokerPlanFactory
  BrokerageService → calculate(Trade) → ChargeBreakdown
  public class Main → wires service + demo trades
```

No `static` nested classes — package-private types in one file, like `ATM/code/Main.java`.

## SOLID / patterns

- **Strategy:** `BrokerPlan`  
- **SRP:** calculator orchestrates; plan computes **base brokerage only**  
- **OCP:** new plan = new `BrokerPlan` impl; optional `CampaignDiscount` implements `BrokerageAdjustment`  
- **Factory:** `planFor` — mention `Map<Plan, BrokerPlan>` if interviewer asks about OCP on factory

## Drill-down Q&A

| Q | A |
|---|---|
| GST on total or brokerage? | **Brokerage only** (T1: ₹90 = 18% of ₹500) |
| STT on buy? | **No** in reference — sell side only |
| F&O STT? | **0** in reference — confirm |
| New plan? | New `BrokerPlan` class + register in factory |
| Rounding? | `BigDecimal` in prod; `double` OK if you say it |

## Run

```bash
cd lld/grow/01-brokerage-calculator/code
javac Main.java && java Main
```

Expected: `T1 ... TOTAL=700.0`
