# Design projects — HLD & LLD interview notes

Work-experience stories for **end-to-end design** interviews (Amazon SDE2 and similar). Each project section has **generic wording** for recruiters/EMs plus **proof bullets** you can deep-dive in the room. **Three** programs documented below (settlement override, rain top-up, embedded parent EOW).

Add new projects as **`## Project N: …`** sections below (or split into separate files in this folder later).

---

## Project 1: Cross-service earnings override (settlement)

Interview prep for **end-to-end design** on a program where **settlement-time rules** replace or narrow normal end-of-period pay, with **aligned customer-facing payout views**. Map examples to your services when interviewing.

**Internal reference only:** solutioning doc, settlement handler, tracker write/read handlers, shared mode helpers, unit/functional tests.

### Problem (30 seconds)

When certain **override incentives** are active at end-of-period settlement, the platform must:

- Stop paying selected **normal** incentive families (config-defined “kill set”).
- Keep paying the **override** families (config-defined “survivors”).
- Apply the **same business precedence** as before (e.g. full zero-out wins over partial overrides; combined override types use existing “max of” math).
- Run **deferred guarantee-style rules** only after the rest of earnings are known.
- Show the user **consistent** numbers on apps (what was computed vs what is stored/filtered on read).

### HLD — non-functional goals and how we backed them

| NFR | What we said in HLD | How we ensured it (key pointers) |
|-----|---------------------|----------------------------------|
| **Availability (money path)** | Settlement pay must succeed even if observability or secondary probes fail. | Counterfactual / comparison telemetry runs in **try/catch** and only on **copies**; failures are logged, **never thrown** into settlement. Eligibility probes for deferred overrides in “mixed override” cases are **instrumentation-only** with explicit catch so a probe error does not abort pay. |
| **Reliability / correctness** | Same rider event must not combine incompatible mode with removal lists; override state must not leak into normal pay maps. | **Single decision object** carries **mode + removal list** together so callers cannot mix mismatched policy. Deferred override eligibility uses a **separate probe map**, not the main evaluation map used for phase-3 payout—so early probes cannot accidentally pay guarantees before suppression is applied. |
| **Fault isolation** | “What would BAU have paid?” analytics must not mutate live settlement state. | Instrumentation path: **deep-copy** evaluation results and slot variables, run BAU max-of and deferred rules on copies, publish events from survivors on copies only. Money path maps and shared slot variables for real pay are updated only in the main pipeline. |
| **Consistency (cross-service)** | App/tracker view must match settlement semantics for the same run. | **Shared precedence function** for override mode (zero > combined partial > single partial > none; deferred-only mode when only end-guarantee override is active). Tracker **write path** filters persisted rows and stamps max-of flags **from the same mode** returned on the settlement payload for that run (not stale DB flags for override). **Read path** applies the same mode resolution + keep/kill helpers on stored rules (e.g. full zero-out → empty detailed view). |
| **Scalability** | Peak end-of-day volume; no per-rule remote config storm. | **Stateless** request handling: one settlement event loads override configs **once**, passes sets into resolve/filter/stamp. No long-lived mutable override state on instances—horizontal scale by adding workers. |
| **Concurrency / thread safety** | Many concurrent settlement events; no cross-request corruption. | All override state is **request-scoped** (local maps, copied slot variables for what-if paths). No static mutable override cache in the design; each event owns its evaluation map / removal list lifecycle. (**One thread per request** on each worker.) |
| **Operability / safe rollout** | Ops tunes rule categories without redeploying branching logic. | **Config-driven category lists** (override families, zero, deferred execute-at-end override, normal end-exec kill family, etc.). Precedence and kill/keep are code; **membership** is config. Documented ops rule: deferred override categories only in the override execute-at-end config. |
| **Testability / regression** | Large matrix of override × normal combinations. | **Unit tests** on mode resolution, keep/kill helpers, max-of stamp per mode; **settlement handler tests** for zero-only, single-family override, dual-family max-of, override + deferred guarantee mixes; **functional API tests** on tracker write/read. Solutioning doc locked **mode × deferred override matrix** before coding. |

#### HLD diagram (mental model)

```text
                    ┌─────────────────────┐
                    │  Config (TC sets)   │
                    └──────────┬──────────┘
                               │
     Settlement event          ▼
┌──────────────────┐    resolve mode + kill list
│ Computation svc  │──► max-of branch (by mode)
│ (phased pipeline)│──► apply removals / deferred guarantees
└────────┬─────────┘──► try/catch telemetry (copies only)
         │ payload (mode + rules)
         ▼
┌──────────────────┐    filter + max-of stamp + read filter
│ Tracker / API svc  │──► same mode helpers as computation
└──────────────────┘
```

### LLD — OOP, SOLID, patterns (with proof)

| Theme | Interview line | Proof in this project |
|-------|----------------|------------------------|
| **Phased pipeline** | Settlement is a **fixed sequence of phases**, not one god method. | Phase 1: evaluate non-deferred rules on a **copy** of inputs. Resolve override policy. Optional telemetry. Build removal list / skip temporary override when override ON. **Strategy by mode** for max-of. Phase 3: apply removals to results, earnings variables, audit. **Deferred module** runs last on filtered end list. |
| **Strategy** | Max-of behavior **varies by override mode** without duplicating the whole pipeline. | Branches: override-DI-only max among survivors, override-PI additive, cross max-of between families, normal path when override OFF. Deferred-only mode **skips** DI/PI max-of and only runs deferred guarantees. |
| **Value object / bundle** | Policy outcome is one immutable concept. | **Decision record**: mode enum + removal list—passed as one unit downstream. |
| **SRP** | Each module has one reason to change. | **Resolve** vs **max-of apply** vs **deferred calculator** vs **counterfactual publisher** vs **tracker filter/stamp**. Shared helpers for mode + keep/kill. |
| **OCP** | Add a new override family without rewriting core max-of. | New **config key** + deferred list + extend survivor removal + optional new **mode** only for “deferred alone”; mixes reuse existing partial modes + orthogonal deferred hook. |
| **Shared kernel** | Two services must not drift on precedence. | Shared **mode enum + resolve + keep helper** in tracker; settlement **mirrors** precedence in tests/comments. |
| **Encapsulation** | Hide “active override rule” detection. | Central **active override** predicate reused in resolve, conflict counting, tests. |
| **Composition** | No deep inheritance trees. | Handler **composes** helpers and policy functions. |
| **Defensive side channel** | Telemetry must not break pay. | Publisher on **deep copies** only; try/catch on money path boundary. |
| **Polymorphism** | Mode drives behavior. | Enum + mode switches for stamp/filter/max-of. |

**OOP to name:** abstraction (policy as mode + kill set), encapsulation (resolve owns removal list), single responsibility (deferred math only after suppressed earnings stripped from shared variables).

### Design highlight — partial override + deferred guarantee

- Partial overrides use **existing max-of modes** when active together.
- Deferred end guarantee is **orthogonal** (does not replace partial modes); runs after max-of.
- Deferred-only → dedicated mode, no partial max-of.
- Full zero-out beats all; read path empty when zero wins.

### Email one-liners (recruiter-safe)

**HLD:** Cross-service earnings override— traced settlement-to-UI flows, precedence and kill/survivor families, NFRs (stateless scale, fault-isolated telemetry, consistent write/read).

**LLD:** Multi-service shared mode helpers, phased pipeline, strategy-by-mode max-of, deferred guarantees last, SOLID split resolve / pay / telemetry / tracker stamp.

### Interview prompts

1. **Telemetry fails?** — Logged; settlement completes; live maps unchanged.
2. **Two override rules active?** — Conflict flag in telemetry; deterministic precedence on money path.
3. **Scale?** — Stateless per event; config once per request.
4. **API vs settlement?** — Same mode helpers; write filter + read filter + stamp from current run.
5. **Fourth override type?** — New config + survivor keep + optional “only this type” mode; mixes reuse partial modes (OCP).

---

## Project 2: Rain top-up incentive (EOD daily incentive overlay)

Interview prep for **end-to-end design** on a **new tertiary-category daily incentive** that pays **extra on top of existing DI / peak / surge**, scoped to **rain deliveries and rain rejects**, with **aligned tracker UI** on home and detailed views. Map service names to your org when interviewing.

**Internal reference only:** Rain solutioning doc, Janus counters + perf aggregation, collector timeslot services, rules executor EOT path, payout-comm tracker + comms handlers, app-gateway detailed-view transformers, SIT/functional tests, canary config checklist.

### Problem (30 seconds)

Product needed a **rain-only daily incentive** (new tertiary category) where:

- Only **rain-mode** deliveries increment **`rain_trips_count`** and rain rejects increment **`rain_reject_count`** (twins of `trips_count` / `reject_count`, not double-counting normal trips).
- **EOD rules** evaluate against existing **DE performance** data (hourly + quarterly for slotted windows; **daily** row for full-day slots)—no new storage grain for rain-only metrics beyond counters in the same perf blobs.
- Riders see a **distinct tracker type** (`RAIN_INCENTIVE`) with **state-specific UI** (live strip vs past earned vs past missed—no banner on missed).
- **Settlement / ALL-EOD suppress** and **past-day visibility** must treat rain like other ALL_DAY families without breaking max-off or override programs already in prod.
- **Comms split**: payout-comm owns **text and logic**; mobile gateway owns **icons, gradients, play-bar audio** from config platform.

### HLD — non-functional goals and how we backed them

| NFR | What we said in HLD | How we ensured it (key pointers) |
|-----|---------------------|----------------------------------|
| **Correctness (counting)** | Rain trips must not inflate normal `trips_count`; rain rejects must not mix with generic reject UX/audio. | Janus **delivered** path increments `rain_trips_count` only when `rain_mode`; **reject** path increments `rain_reject_count` when reject aggregation applies and rain mode. Collector reads **`rain_trips_count` / `rain_reject_count`** via same factory as trips/reject—**hourly + quarterly** for slotted EOD; **daily perf blob** for full-day (`0`–`2400`) via weekday collector. |
| **Consistency (UI contract)** | Same card semantics on home, detailed view, and past-day screens. | **Three-state banner matrix** (live / past earned / past missed) documented in LLD; gateway **nil** banner on past non-success even if stale text slips through; payout **nil** banner on missed at source. **Tracker type** enum drives gateway audio (`RAIN_INCENTIVE_AUDIO` → `audioData.rainIncentiveSchemes`). |
| **Consistency (cross-service)** | Executor variables, Janus perf fields, and template allow-list must match. | **`rain_trips_count` + `rain_reject_count`** added to template valid variables and executor allow-list; payout maps `rain_reject_count` → **`RAIN_REJECT`** audio/config bucket (separate from `REJECT`). |
| **Availability** | Rain off in most cities until config rollout; missing config must not break home recompute. | **Empty** rain tertiary CSV → no-op on suppress lists; known **parse quirk** (empty config → log, skip token)—non-fatal. Feature gated by **`rain_top_up_incentive_tertiary_categories`** + past visibility list + parallel deploy of comm + gateway. |
| **Scalability** | Reuse existing perf tables and collector paths. | Per-order Janus writes **`AggregationType.ALL`** (quarterly, hourly, daily, weekly)—same as BAU trips. No new Dynamo grain for counters; EOT reads existing **timeslot collector** only. |
| **Operability / rollout** | Ops enables rain per env without code deploy. | Alchemist: template variables, **`OTHER_CONDITION_AUDIO_URLS_CONFIG["RAIN_REJECT"]`**, tertiary category **184**. CP (payout-comm): **`OTHER_CONDITION_AUDIO_URLS_CONFIG`**. CP (gateway): **`RAIN_INCENTIVE_AUDIO`**. DDB/CP: **`PAST_OFFER_VISIBILITY_CATEGORIES_ENABLED`**, **`ALL_DAYS_OFFERS_PRIORITY_ORDER`** (+ `RAIN_INCENTIVE`). |
| **Testability** | Matrix: live / earned / missed × slotted / full-day × reject audio. | Unit tests on **gateway** `applyRainIncentiveVisuals` branches; payout **populateRainBanner** + functional detailed view; Janus **delivered/reject agg** + collector sum tests; SIT **RainIncentiveTest** + payout functional API. |

#### HLD diagram (mental model)

```text
  Order events (deliver / reject, rain_mode)
           │
           ▼
  ┌────────────────────┐     perf blobs: trips_count, rain_trips_count,
  │ Janus per-order    │     reject_count, rain_reject_count
  │ agg (Q/H/D/W)      │
  └─────────┬──────────┘
            │ collector (EOD: slot → H+Q; full day → daily row)
            ▼
  ┌────────────────────┐     rain_* in rule expressions
  │ Executor EOT       │────► eot_execution_audit (slab rows)
  └─────────┬──────────┘
            │ ticketing / de_rule_map_daily
            ▼
  ┌────────────────────┐     tracker rows + conditions
  │ Payout-comm        │────► DDB recompute / home + detail API
  └─────────┬──────────┘
            │ trackerType RAIN_INCENTIVE, text-only banner
            ▼
  ┌────────────────────┐     icons, gradient, audioData,
  │ App gateway        │     reject sheet audio from CP
  └────────────────────┘
```

### LLD — OOP, SOLID, patterns (with proof)

| Theme | Interview line | Proof in this project |
|-------|----------------|------------------------|
| **Twin metrics pattern** | Extend counting without forking trip/reject pipelines. | Same **delivered/reject agg services** and **perf serialization**; new JSON fields on aggregation pojos; collector **sumVariables** includes rain fields. |
| **Strategy (UI by state)** | Banner and audio depend on **tracker state + scheme status**, not one template for all. | Payout: missed → **nil** `TrackerCardBanner`; earned vs live text paths. Gateway: **defensive** clear entire banner if past + non-success before applying gradient; **iconUrl** only past + success. |
| **Separation of concerns** | Business copy vs presentation assets. | Payout-comm: caption/banner **text**, condition metadata, **`RAIN_REJECT`** subtype for condition audio lookup. Gateway: **`targetBackgroundUrl`**, caption icon, banner colors, **`rainIncentiveSchemes`** audio list. |
| **SRP** | Janus counts; executor evaluates; comms renders. | No rain banner URLs in payout rate-card constants (removed in review); gateway **`applyRainIncentiveVisuals`** only when `trackerType == RAIN_INCENTIVE`. |
| **Shared kernel** | Reject UX must not regress. | Normal reject still uses **`REJECT`** CP bucket; rain reject uses **`RAIN_REJECT`**—parallel keys, same banner-type shape (`info` / `warning` / `success` / `failed`). |
| **Config-driven membership** | Which TCs are “rain top-up” for suppress/visibility. | **`rain_top_up_incentive_tertiary_categories`** (e.g. **184**) on ALL-EOD suppress kill list alongside existing DI/PI/end-exec sets. |
| **Defensive read path** | Stale or partial config must not show wrong strip. | Gateway nil banner when text empty or past failed; **`GetFutureSurgesTertiaryCategories`** skips bad tokens. |
| **Phased rollout** | Comms can ship before rules live in a city. | Empty tertiary config → rain rules filtered out of suppress side effects; visibility list controls **past-day** cards only. |

**OOP to name:** strategy (state × status for banner/audio), value object (tracker card banner contract), composition (detailed view service composes CP audio maps + transformed payout payload).

### Design highlights — worth saying in the room

- **Full-day rain DI** reads **daily** perf (weekday collector); **slotted** rain reads **hourly + quarterly** roll-up—same as BAU trip rules, so we did **not** add a new table grain.
- **Per-order** still writes **daily + weekly** perf blobs, so full-day EOD and slotted paths stay consistent after live deliveries.
- **Rain is additive**: tertiary category **184**, priority **`RAIN_INCENTIVE`** in ALL_DAY sort order; not a replacement for peak or normal DI.
- **Reject condition** uses **`rain_reject_count`** in the rule; app plays **`RAIN_REJECT`** URLs from payout-comm CP (prod gap was missing block—ops add mirror of `REJECT`).

### Email one-liners (recruiter-safe)

**HLD:** End-to-end rain top-up incentive— traced order→Janus perf counters→EOT collector→executor→payout tracker→app gateway; reused hourly/quarterly/daily perf paths, config-driven TC 184 rollout, cross-service UI and audio contract.

**LLD:** Twin metrics (`rain_trips_count` / `rain_reject_count`), state-based banner matrix, comms vs gateway asset split, defensive gateway + shared reject audio buckets, unit/functional coverage on agg, collector, transformers, and detailed view.

### Interview prompts

1. **Why twin counters instead of filtering `trips_count` by rain?** — Clean EOT expressions, collector field enum parity, no change to existing DI rules’ semantics.
2. **Full-day vs slotted fetch?** — Timeslot collector: full day → **daily** blob; slot → **H+Q** merge via `getAvgAggregationPojo` (sums rain counts like trips).
3. **Who owns reject audio?** — Payout-comm CP **`OTHER_CONDITION_AUDIO_URLS_CONFIG`**, key **`RAIN_REJECT`**; not gateway play-bar audio.
4. **Missed rain card—banner?** — **No strip**; payout nil + gateway nil before gradient; earned past shows gradient + cash icon only.
5. **Rollout without redeploy?** — Tertiary CSV, visibility list, priority JSON, CP audio keys; 5‑min Alchemist cache on comm configs.

---

## Project 3: Embedded parent EOW (bulk weekly incentive)

Interview prep for **end-to-end design** on **weekly (EOW) bulk incentives** where **parent peak gates** (login hours, later trip count in the same window) and **child peak counters / slabs** live on **one rule**, replacing the old **two-rule parent→child link**. Map service names to your org when interviewing.

**Internal reference only:** embedded parent login COUNT doc, peak trip-count solutioning, executor empty rule-timeslot fix, Themis master templates + `parentChildExpMapping`, Databricks bulk → eotschedular → Themis `createRule`, SIT `EmbeddedParentEOWBulkIncentiveTest`, payout-comm `eow_parent_cond` / detailed-view expansion.

### Problem (30 seconds)

**Before:** Ops created a **parent** rule (EOD/EOW login peak), then a **separate child** EOW rule and **wired the parent rule id** into child metadata. Payout depended on **two lifecycles**, ordering, and parent DDB outcomes for weekly COUNT—fragile for **bulk city/zone rollout**.

**After:** **One embedded EOW master template**—parent conditions (expression indices + per-condition timeslots) and child peak counters (`parentConditionIdx` → parent index) on the **same rule**. Weekly COUNT and tracker UX use **`eow_parent_cond`** + executor parent evaluation, **no second rule creation**.

**Later enhancement:** Same template shape extended so parent expressions can include **`trips_count` in the parent peak window** (Janus slot collect), not only `login_time`—without redesigning the embedded model.

### Phase A — Core design (main story): remove parent-rule dependency

| Layer | HLD decision | LLD / proof |
|-------|----------------|-------------|
| **Rule model (Themis / Alchemist)** | Single **master template** with `conditionTimeslot=true`, **parent** expression rows + **child** peak counters; **`parentChildExpMapping`** validates child indices against filled parent slots. | `validateParentChildExpMappingAgainstConditionVarValues`, mandatory slab/condition checks on create; separate template ids for login-only vs login+trips parent rows; payout-comm JSON aligned with template indices. |
| **Legacy vs embedded COUNT** | Legacy: payout-comm **summed parent EOD DDB** into child COUNT. Embedded: **partial COUNT** from `eow_parent_cond` on comms + **executor** adds today; **Monday EOT**: executor **full pass count** from per-weekday maps (login from DLM / perf). | Documented in login COUNT aggregation note; executor parent eval path; no remote “fetch parent rule by id” on hot path for embedded shape. |
| **Live tracker (Delivered → EOW)** | payout-comm **`ComputeEvent(EOW, isActualEOTRun=false)`**; Janus supplies **scalar parent `login_time`** for target day when `fromParentCondition`; executor evaluates parent expr → updates **`eow_parent_cond`**. | Janus `DeLoginCollectService` EOW + comms branches; payout-comm writes Conditions + parent snapshot to main EOW DDB row. |
| **Weekly EOT** | Janus **JSON map per weekday** for parent login; executor loops map → **`par_condCOUNT`**; child slabs use **week-level** metrics separately. | Executor multi-condition parent evaluation; ticketing path reuses Alchemist → Janus EOT after collect changes ship. |
| **Cross-service consistency** | **Empty rule-level timeslot** must not leak **condition weekdays** onto rule `SlotDefinition` (bug: rule hidden Tue when parent is Fri–Sun only). | **Executor-only fix**: when `conditionTimeslot=true` and rule timeslots empty, **do not** copy condition slots to rule-level definition; SIT TC validates detailed view shows rule **Mon–Sun** with parent still **Fri–Sun**. |
| **Fault tolerance / ops** | Bulk create must not depend on “parent rule exists first”; validations fail **at Themis** with clear policy (validity buffer, template active, mapping). | Stateless create per request; config/template driven; SIT bulk helpers + Themis createRule logging for env debug. |

#### HLD diagram — embedded model (mental model)

```text
  OLD (two rules)                         NEW (one embedded EOW rule)
  ┌─────────────┐                         ┌──────────────────────────────┐
  │ Parent rule │──rule id link──►        │ Master template              │
  │ (EOD/EOW)   │                         │  parent conds: login (+slot) │
  └──────┬──────┘                         │  child peaks: parentCondIdx  │
         │ DDB outcomes                   └──────────────┬───────────────┘
         ▼                                              │
  ┌─────────────┐         Delivered / EOT                 ▼
  │ Child EOW   │    ◄── same rule id ──►  Janus collect (fromParentCondition)
  │ rule        │                         Executor parent eval + COUNT
  └─────────────┘                         payout-comm eow_parent_cond + tracker read
                                                    │
                                                    ▼
                              Databricks CSV ──► eotschedular ──► Themis createRule
```

### Phase B — Enhancements (same architecture, extended variables)

| Enhancement | Why it was easy | What we added |
|-------------|-----------------|---------------|
| **Parent `trips_count` in peak window** | Reuse **embedded parent** contract: `fromParentCondition` + same comms scalar / EOT map split as login. | Janus **timeslot perf collect** for parent `trips_count`; executor **multi-map** parent eval on EOT (login + trips in one expression); payout-comm **read path** mirrors login for trips on home/detailed view (`eow_parent_cond`). |
| **Bulk onboarding** | Template + CSV contract already defined; no new “create parent then child” orchestration. | Databricks job: columns for parent login/trip vars + child peaks; row validation → bulk **CreateRule**; validity windows generated future-dated (Themis buffer). |
| **Regression / NFR** | Phased flows documented (template → live tracker → EOT → read → bulk). | Executor UT (empty rule slot); Janus collect tests; SIT bulk matrix (empty rule slot, weekday-scoped parent, trip+login detailed V2 asserts). |

### HLD — non-functional goals (embedded program)

| NFR | What we said in HLD | How we ensured it |
|-----|---------------------|-------------------|
| **Correctness** | Child peak must not pay unless **embedded parent** passes for that day/week semantics. | Executor parent evaluation + `eow_parent_cond`; template **`parentConditionIdx`** validated at create. |
| **Consistency** | Tracker **home + detailed** must show per-day parent progress like login (and trips after enhancement). | `expandParentConditionsByDate`; past days from **`eow_parent_cond`**; empty rule slot fix so **rule active all week**. |
| **Operability** | Bulk cities without manual two-step rule wiring. | Databricks → Themis pipeline; master template ids in Alchemist; ops binds tertiary category once. |
| **Backward compatibility** | Cities still on **legacy two-rule** shape must not break. | Login-only embedded parents unchanged when expression has no `trips_count`; legacy COUNT path documented separately. |
| **Availability / scale** | More Janus reads on parent slot collect (trips); bounded same order as login EOT maps. | Replica-lag called out for comms collect; no new payout fork for ticketing—existing EOT path. |
| **Testability** | Large bulk + weekday matrix. | SIT embedded bulk class; executor UT for slot-definition bug; solutioning locked before multi-service rollout. |

### LLD — OOP, SOLID, patterns (with proof)

| Theme | Interview line | Proof in this project |
|-------|----------------|------------------------|
| **Composition over linking** | One **aggregate rule** composes parent + child conditions instead of **associating two rule entities**. | Template `parentChildExpMapping`; single `createRule` payload with `conditionIdxToTimeSlot`. |
| **Strategy (COUNT path)** | **Legacy vs embedded** COUNT aggregation differs by rule shape, not one hack in executor. | Comms: partial from DDB snapshot + today increment; EOT: full map evaluation. |
| **SRP** | Themis **validates**; Janus **collects**; executor **evaluates**; payout-comm **persists + reads**. | No Janus EOW parent eval on Delivered; payout-comm owns `getEmbeddedParentConditionCounts`. |
| **Shared contract** | **`fromParentCondition`** flag drives Janus collect branches for any parent metric. | Extended from login to **`trips_count`** without new cross-service RPC. |
| **Defensive boundary** | Rule-level slot empty vs condition slot filled—**don’t merge wrongly**. | `ExecutionUseCase.getPayoutCommDetailsBuilder` guard for `conditionTimeslot`. |
| **OCP** | Add parent metric (trips) by **template variables + collect**, not new child-rule type. | New master template rows; executor multi-map eval; Themis unchanged for PARENT metadata pattern. |

### Email one-liners (recruiter-safe)

**HLD:** End-to-end embedded parent EOW—replaced two-rule parent/child wiring with single master-template rule, traced Delivered/EOT collect→executor→`eow_parent_cond`→tracker read, Databricks bulk create, then extended parent peaks with trip-count without new rule dependencies.

**LLD:** Themis parent–child template validation, Janus `fromParentCondition` collect (login then trips slot maps), executor parent COUNT + empty rule-timeslot fix, payout-comm embedded snapshot/read expansion, SIT bulk regression matrix.

### Interview prompts

1. **Why embed instead of two rules?** — One lifecycle, bulk CSV, no ordering failure; COUNT semantics owned in embedded path docs.
2. **Where is weekly parent COUNT computed?** — Comms: partial in payout-comm + executor today; EOT: executor over weekday JSON map from Janus.
3. **Empty rule timeslot bug?** — Condition weekdays leaked to rule slot → wrong `isRuleActive`; fixed in executor response shaping only.
4. **Adding trips to parent?** — Same embedded pattern as login; Janus perf slot read; detailed view reads `eow_parent_cond` like login.
5. **Bulk rollout?** — Databricks columns match template; Themis validity future buffer; no “create parent rule id first” step.

---

## Recruiter / email — design exposure (short)

**Spoken answer (30–45 s):** In my current org I’ve contributed to **end-to-end solutioning** on driver payout programs—**HLD** (flows, NFRs, rollout, cross-service consistency) and **LLD** (boundaries, validation, collect/evaluate/write/read, tests). **Three** programs at this depth: settlement suppression, rain top-up daily incentive, and embedded parent weekly bulk (single-rule model, bulk onboarding jobs, trip-count extension)—details in the project sections above for interview deep-dives.

**Walk-through in interview:** Lead with **Project 3** for reframing + multi-service rollout; **Project 1** for override/precedence; **Project 2** for greenfield incentive + UI contract. (Project sections use internal names—translate to generic language with a recruiter.)

**Paste-ready email block (design exposure question):**

> **Could you share your exposure to design projects… HLD and LLD… end-to-end… how many?**
>
> Yes. In my current organization I work on **driver payout** systems and have **hands-on end-to-end design** on several programs—**HLD** (how services connect, rollout, reliability, consistency) and **LLD** (boundaries, validation, event processing, storage, read APIs, tests).
>
> Three examples I can go deep on:
>
> **(1) Embedded parent weekly bulk incentive** — For about eight years, ops created **two weekly rules** (parent first, then a child rule linked to it). I moved us to **one weekly rule** (parent checks and child targets in the same template), **removed that dependency in code**, **automated bulk rule creation** with a **Databricks job** that creates rules through our APIs, and **added trip-count on parent peaks later** without going back to two rules.
>
> **(2) Cross-service settlement earnings suppression** — When override incentives apply at settlement, we define **which normal incentives to suppress vs pay through**, in the right **order of precedence**, and keep **what we store vs what riders see in the app** aligned.
>
> **(3) Rain top-up daily incentive** — Separate **rain delivery and rain reject** counts, **day-end rule evaluation**, and **incentive cards + mobile UI** kept consistent across backend and client layers.
>
> Beyond these, I have **driven design for roughly 7–10 similar projects** (solutioning, cross-team alignment, and implementation support)—happy to walk through any of the three above in a loop.

**Recruiter-safe one-liners (no internal service names):**

| Project | HLD (one line) | LLD (one line) |
|---------|----------------|----------------|
| **1 — Settlement suppression** | End-of-period pay override—cross-service flow, precedence and config-driven suppress/pay families, NFRs (stateless scale, isolated analytics, consistent persistence vs read APIs). | Shared policy helpers across compute and read paths, phased settlement pipeline, strategy by override mode, deferred guarantees last, modular resolve / pay / telemetry / view filtering. |
| **2 — Rain top-up** | End-to-end daily rain incentive—order events to performance metrics to day-end evaluation to rider cards and mobile presentation; config-driven rollout, cross-layer UI contract. | Parallel rain vs normal counters, state-based card/banner behavior, business copy vs client assets split, defensive reads, unit and integration tests on aggregation and APIs. |
| **3 — Embedded parent weekly** | Replaced eight years of two linked weekly rules with one template rule; automated bulk city setup; later added trip-count on parent peaks. | One-rule template, validation at create, parent progress in storage, tests for bulk rollout. |
