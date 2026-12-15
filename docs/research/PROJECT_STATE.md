# GVRP Project State

## 1. Purpose

This document records the current known state of the GVRP Logistics Optimize project.

It is not a general project description and it is not a historical issue log.

Every important technical or scientific claim should indicate:

* epistemic status
* evidence
* applicable revision or configuration
* verification scope
* limitations
* conditions requiring re-verification

Historical failures and lessons belong in:

```text
docs/research/KNOWN_ISSUES.md
```

Chronological discoveries and decisions belong in:

```text
docs/research/RESEARCH_LOG.md
```

---

# 2. Status Vocabulary

Use only the following primary knowledge states.

## VERIFIED

The claim has direct evidence sufficient for the stated scope.

## PARTIALLY_VERIFIED

Some aspects of the claim are verified, but important dimensions remain unverified.

## NOT_VERIFIED

The claim exists as a relevant project question but has not been sufficiently checked.

## HYPOTHESIS

The claim is proposed for scientific or engineering investigation.

## EXTRAPOLATION

The claim predicts behavior outside directly measured conditions.

## UNKNOWN

Available evidence is insufficient even to classify the claim more specifically.

---

# 3. Evidence Strength

Epistemic status and evidence strength are separate.

A claim may be technically `VERIFIED` within a very narrow scope while still having weak generalization evidence.

Use:

```text
STRONG
MODERATE
LIMITED
NONE
```

Example:

```text
status: VERIFIED
evidence_strength: LIMITED
```

may mean:

> The behavior was reproduced on one small dataset and one revision, but has not been validated at scale.

---

# 4. Claim Record Format

Use this format for significant project knowledge.

```yaml
id: STATE-<DOMAIN>-NNN

claim: >
  Concise statement of what is believed to be true.

status: VERIFIED | PARTIALLY_VERIFIED | NOT_VERIFIED | HYPOTHESIS | EXTRAPOLATION | UNKNOWN

evidence_strength: STRONG | MODERATE | LIMITED | NONE

verified_at: YYYY-MM-DD | null

revision:
  commit: "<git-sha>" | null
  branch: "<branch>" | null

evidence:
  source:
    - "<file:line or symbol>"
  tests:
    - "<test name>"
  experiments:
    - "<experiment id>"
  runtime:
    - "<log, benchmark, or observation>"
  external:
    - "<paper, specification, or official documentation>"

scope:
  modules:
    - "<module>"
  configuration:
    - "<configuration>"
  datasets:
    - "<dataset>"
  problem_size:
    min: null
    max: null

limitations:
  - "<known limitation>"

contradictions:
  - "<conflicting evidence if any>"

reverify_when:
  - "<condition>"
```

Not every field must contain a value.

Unknown fields should remain empty rather than being invented.

---

# 5. System Architecture

## STATE-ARCH-001 — Repository Components

```yaml
id: STATE-ARCH-001

claim: >
  The project contains separate Entry API, Engine API, client,
  benchmark, and documentation components.

status: NOT_VERIFIED
evidence_strength: NONE

verified_at: null

revision:
  commit: null
  branch: null

evidence:
  source: []
  tests: []
  experiments: []
  runtime: []
  external: []

scope:
  modules:
    - GVRP_Entry_API
    - GVRP_Engine_API
    - GVRP_Entry_client
    - GVRP_Entry_client_v2
    - GVRP_Benchmark
    - GVRP_Document

limitations:
  - Repository structure must be inspected before this claim is promoted.

contradictions: []

reverify_when:
  - repository structure changes
```

---

## STATE-ARCH-002 — Entry API Responsibility

```yaml
id: STATE-ARCH-002

claim: >
  GVRP_Entry_API is responsible for external API behavior,
  persistence, job dispatch, and callbacks.

status: NOT_VERIFIED
evidence_strength: NONE

verified_at: null

revision:
  commit: null
  branch: null

evidence:
  source: []
  tests: []
  experiments: []
  runtime: []
  external: []

scope:
  modules:
    - GVRP_Entry_API

limitations:
  - Exact responsibilities must be confirmed from current source code.

contradictions: []

reverify_when:
  - module boundaries change
```

---
## STATE-ARCH-003 — Engine API Responsibility

```yaml
id: STATE-ARCH-003

claim: >
  On revision master@045a13a, static trace shows the active Engine
  optimization path is Entry OptimizationJobService.afterCommit →
  EngineApiClientImpl.submitOptimizationAsync → POST /api/v1/optimization
  → OptimizationController.optimize → OptimizationService.optimizeAsync →
  optimize, branching on enableParetoAnalysis (Pareto branch always dense;
  single-objective branch BLOCK iff N>=1000 and
  C=min(ceil(N/150),numVehicles)>1, else dense via the
  graphHoperDistanceProvider bean), through jsprit searchSolutions/bestOf,
  sentinel + max-distance asserts, metrics/extractor, to CallbackService →
  POST /api/v1/solutions/callbacks/{complete,failed,cancelled}. Secondary
  live path: POST /api/v1/optimization/evaluate → RouteEvaluationService.
  BatchGraphHopperMatrixProvider is unwired/dead; sibling
  GraphHoperDistanceProvider is live.

status: PARTIALLY_VERIFIED

evidence_strength: STRONG

verified_at: 2026-10-13

revision:
  commit: "045a13a"
  branch: "master"

evidence:
  source:
    - "GVRP_Entry_API/.../service/OptimizationJobService.java:133-138"
    - "GVRP_Entry_API/.../integration/external_api/EngineApiClientImpl.java:67-73"
    - "GVRP_Engine_API/.../controller/OptimizationController.java:25,34-43"
    - "GVRP_Engine_API/.../service/OptimizationService.java:91-155,271-442"
    - "GVRP_Engine_API/.../distance_matrix/DistanceMatrixService.java:69-77"
    - "GVRP_Engine_API/.../service/CallbackService.java:31-38"
  tests: []
  experiments: []
  runtime: []
  external: []

scope:
  modules:
    - GVRP_Entry_API
    - GVRP_Engine_API
  configuration:
    - "spring.optimization.engine.url=http://localhost:8081/api/v1"
  datasets: []
  problem_size:
    min: null
    max: null

limitations:
  - Static trace only; no runtime log, test execution, or HTTP trace inspected.
  - Bean-name derivation relies on Spring default naming, not observed startup.
  - Code literal is "/optimization"; "/api/v1" comes from config.

contradictions: []

reverify_when:
  - engine execution pipeline changes
  - optimization endpoint or callback contract changes
  - matrix construction or provider wiring changes
```

---

# 6. Solver State
## STATE-SOLVER-001 — Active Solver Stack

```yaml
id: STATE-SOLVER-001

claim: >
  The active optimization path builds a jsprit VehicleRoutingProblem in
  OptimizationService.buildGreenVRP, solves it with a jsprit
  VehicleRoutingAlgorithm via searchSolutions()/bestOf, and guards the
  result with sentinel-edge and max-distance asserts before metrics
  extraction. Cost queries flow through the CostMatrix interface
  (BlockDiagonalCostMatrix when cluster-eligible, DenseCostMatrix
  otherwise) served by the graphHoperDistanceProvider bean.

status: PARTIALLY_VERIFIED

evidence_strength: STRONG

verified_at: 2026-10-13

revision:
  commit: "045a13a"
  branch: "master"

evidence:
  source:
    - "GVRP_Engine_API/.../service/OptimizationService.java:280-296,369-386,452-505"
    - "GVRP_Engine_API/.../distance_matrix/CostMatrix.java:32-48"
    - "GVRP_Engine_API/.../distance_matrix/Impl/GraphHoperDistanceProvider.java:31-33"
  tests: []
  experiments: []
  runtime: []
  external: []

scope:
  modules:
    - GVRP_Engine_API
  configuration:
    - single-objective (enableParetoAnalysis false) and Pareto branches
  datasets: []
  problem_size:
    min: null
    max: null

limitations:
  - Static trace only; solver effectiveness and solution quality unverified.
  - Dependency presence alone was not used as evidence.

contradictions: []

reverify_when:
  - solver implementation changes
  - GraphHopper configuration changes
  - jsprit configuration changes
```

---

## STATE-SOLVER-002 — Solver Configuration

```yaml
id: STATE-SOLVER-002

claim: >
  The effective solver configuration, including iteration budget,
  threading, constraints, and cost configuration, is fully understood.

status: NOT_VERIFIED
evidence_strength: NONE

verified_at: null

revision:
  commit: null
  branch: null

evidence:
  source: []
  tests: []
  experiments: []
  runtime: []
  external: []

scope:
  modules:
    - GVRP_Engine_API

limitations:
  - Effective runtime values have not yet been recorded here.

contradictions: []

reverify_when:
  - solver configuration changes
```

---

# 7. Objective Function State

## STATE-OBJECTIVE-001 — Active Objective Terms

```yaml
id: STATE-OBJECTIVE-001

claim: >
  The exact objective terms used by the active solver have been traced
  from configuration/input to the final solver cost.

status: NOT_VERIFIED
evidence_strength: NONE

verified_at: null

revision:
  commit: null
  branch: null

evidence:
  source: []
  tests: []
  experiments: []
  runtime: []
  external: []

scope:
  modules:
    - GVRP_Engine_API

limitations:
  - Declared fields or documentation do not prove that a term affects optimization.

contradictions: []

reverify_when:
  - objective code changes
  - solver cost configuration changes
  - API model changes
```

---

## STATE-OBJECTIVE-002 — Objective Units and Normalization

```yaml
id: STATE-OBJECTIVE-002

claim: >
  Units, scaling, normalization, and weights of all active objective
  terms are scientifically and numerically consistent.

status: NOT_VERIFIED
evidence_strength: NONE

verified_at: null

revision:
  commit: null
  branch: null

evidence:
  source: []
  tests: []
  experiments: []
  runtime: []
  external: []

scope:
  modules:
    - GVRP_Engine_API

limitations:
  - Mathematical definition and implementation still require independent comparison.

contradictions: []

reverify_when:
  - objective weights change
  - normalization changes
  - units or input representation changes
```

---

# 8. Carbon Emission State
## STATE-CARBON-001 — Active Carbon Model

```yaml
id: STATE-CARBON-001

claim: >
  Entry emissionFactor (from VehicleType.features JSON) is mapped through
  VehicleTypeMapper.toEngineDTO into the engine request and, when non-null,
  reaches GreenVRPCostCalculator.buildGreenVehicleType where it enters
  jsprit costPerDistance as (fuelPerM * cw) + (emissionFactor *
  150000.0/1e9 * cow). User goal maps to (costWeight, co2Weight) per
  OptimizationConfigMapper (null prefs object to 0.5/0.5; null goal inside
  prefs to MINIMIZE_COST 1.0/0.0); engine getEffectiveWeights applies
  null defaults 0.7/0.3 then normalizes. CARBON_PRICE_PER_TON=150000.0 is
  an engine-local constant with no API knob.

status: PARTIALLY_VERIFIED

evidence_strength: STRONG

verified_at: 2026-10-13

revision:
  commit: "0ca992f"
  branch: "master"

evidence:
  source:
    - "GVRP_Entry_API/.../mapper/VehicleTypeMapper.java:21-23"
    - "GVRP_Entry_API/.../service/OptimizationJobService.java:406-414"
    - "GVRP_Entry_API/.../mapper/OptimizationConfigMapper.java:84-148"
    - "GVRP_Engine_API/.../service/OptimizationService.java:779-780,460-472"
    - "GVRP_Engine_API/.../service/GreenVRPCostCalculator.java:108-129"
    - "GVRP_Engine_API/.../utils/AppConstant.java:14"
  tests: []
  experiments: []
  runtime: []
  external: []

scope:
  modules:
    - GVRP_Entry_API
    - GVRP_Engine_API
  configuration:
    - single-objective and Pareto branches
  datasets: []
  problem_size:
    min: null
    max: null

limitations:
  - Static trace only; runtime behavior, model validity, and effectiveness
    not established.
  - Holds only when emissionFactor is non-null; null throws NPE at
    GreenVRPCostCalculator.java:108 (see KI-031).
  - Entry null-prefs default (0.5/0.5) differs from engine null-weight
    default (0.7/0.3) for direct engine callers.

contradictions:
  - MeasuredLawsTest pins carbon price 100000.0 and related break-even
    laws; current constant is 150000.0 — 4 tests fail (see KI-030).

reverify_when:
  - emission model changes
  - objective implementation changes
  - API emission parameters change
  - carbon price constant changes
```

---

## STATE-CARBON-002 — Carbon vs Distance Dependence

```yaml
id: STATE-CARBON-002

claim: >
  The carbon objective contains information meaningfully distinct
  from distance and can therefore change route preference independently.

status: NOT_VERIFIED
evidence_strength: NONE

verified_at: null

revision:
  commit: null
  branch: null

evidence:
  source: []
  tests: []
  experiments: []
  runtime: []
  external: []

scope:
  modules:
    - GVRP_Engine_API

evidence:
  source:
    - "GVRP_Engine_API/src/main/java/org/truong/gvrp_engine_api/service/GreenVRPCostCalculator.java:88-132"
    - "GVRP_Engine_API/src/main/java/org/truong/gvrp_engine_api/model/ObjectivePreset.java:20-38"
    - "GVRP_Engine_API/src/main/java/org/truong/gvrp_engine_api/utils/AppConstant.java:14"

limitations:
  - Correlation with distance must be measured rather than inferred.
  - Presence of additional parameters does not prove they affect route ranking.
  - Term-level collinearity (carbon leg proportional to distance under
    fleet-uniform e) must not be equated with objective-level non-contrast:
    ECO_FOCUSED reweighting changes break-even vehicle-opening economics by
    ~35× on the reference vehicle (2026-09-05 Stage-0 review), so different
    routes remain possible; direction, magnitude, and service shift are
    unverified and require a preregistered solver experiment.

contradictions: []

reverify_when:
  - carbon model changes
  - cost calculation changes
  - vehicle energy model changes
  - fleet emission-factor distribution changes
```

---

## STATE-CARBON-003 — Independent Carbon Evaluation

```yaml
id: STATE-CARBON-003

claim: >
  Baseline and experimental route sets can be evaluated with the same
  independent carbon-emission evaluator.

status: PARTIALLY_VERIFIED
evidence_strength: MODERATE

verified_at: 2026-12-15

revision:
  commit: "8c71e79"
  branch: "claude/antigravity-gemini-cli-059012"

evidence:
  source:
    - "GVRP_Benchmark/evaluator/gvrp_eval/emission.py (EM0-distance-v1, EM1-load-linear-v1)"
    - "GVRP_Benchmark/evaluator/DESIGN.md section 1 (independence rules) and section 6"
  tests:
    - "GVRP_Benchmark/evaluator/tests (66 tests OK on 2026-12-15, incl. test_emission_em1.py)"
  experiments:
    - "docs/research/observations/EXP-LOAD-EMISSION-2026-12-15.md: 1,910 route sets of both arms re-evaluated by gvrp_eval; Java vs Python max relative difference 2.2e-12"
    - "Phase 4 (same report, sections 8-9): 224 OR-Tools route sets and 400 Hanoi road-network route sets re-evaluated; max relative difference below 1.3e-11"
  runtime: []
  external: []

scope_note: >
  Verified for offline instance bundles and route sets (Solomon-derived
  bundles, OR-Tools route sets, Hanoi road-network bundles; earlier Entry
  exports in EVAL-E2/E4). Since Phase 4A (2026-12-15) the live Engine path
  also computes the load-aware CO2 (SolutionMetrics.totalCo2KgLoadAware,
  arc form, only when M1 is active) next to the unchanged M0 totalCo2Kg,
  but the completion callback and the Entry API still carry only M0
  total_co2 (see KI-037), and live results are not scored by gvrp_eval.
  Supervisor review 2026-12-15.

scope:
  modules:
    - GVRP_Benchmark
    - GVRP_Engine_API

limitations:
  - An optimizer-internal objective is not automatically an independent evaluator.

contradictions: []

reverify_when:
  - emission evaluator changes
  - benchmark methodology changes
```


---

## STATE-CARBON-004 — Load-Dependent Emission Objective (M1)

```yaml
id: STATE-CARBON-004

claim: >
  The opt-in M1 objective (emission factor linear in on-board load,
  e(L) = e_empty + s * L, solved with an exact O(1) insertion delta) makes
  the order of deliveries matter for CO2 and lowers independently evaluated
  load-dependent CO2 versus the distance-only model M0 at equal service.

status: PARTIALLY_VERIFIED
evidence_strength: MODERATE

verified_at: 2026-12-15

status_note: >
  Downgraded from VERIFIED on 2026-12-15 (Phase 4). The formulation is
  verified exactly in two solvers, but the CO2 reduction is solver- and
  budget-dependent: present for jsprit on loose-window Solomon instances,
  not distinguishable from zero for OR-Tools at equal search budget or for
  jsprit on Hanoi road instances at seed level. See contradictions.

revision:
  commit: "e6d2015 (core), 8c71e79 (evaluator, runner), Phase 4 commit on the same branch (OR-Tools, Hanoi, live metrics)"
  branch: "claude/antigravity-gemini-cli-059012"

evidence:
  source:
    - "GVRP_Engine_API/src/main/java/org/truong/gvrp_engine_api/emission/"
    - "docs/research/observations/OBJ-003-load-dependent-emission-core-2026-12-15.md"
  tests:
    - "GVRP_Engine_API emission tests (9): closed form, insertion delta vs brute force, delta=0 reduces to M0, 720-permutation optimum"
    - "Full Engine suite 202 run, 0 failures (supervisor re-run 2026-12-15)"
  experiments:
    - "docs/research/observations/EXP-LOAD-EMISSION-2026-12-15.md (E1, sensitivity, E2, section 6a long search)"
    - "Same report section 8: OR-Tools 9.12 exact M1 via distance-dimension soft upper bounds; objective equals gvrp_eval EM1 within the derived rounding bound on every run"
    - "Same report section 9: 8 Hanoi road instances (n 100/200), trucks and mixed fleet, 400 runs"
  runtime: []
  external:
    - "UK DESNZ 2025 v1 HGV laden factors (LITERATURE.md section 5)"

result: >
  Solomon 2-series (loose windows), 10,000 iterations, delta 0.124, 135
  paired runs: EM1 CO2 -0.42 % (95 % CI -0.65 to -0.20 %), CO2 per km
  -0.30 % (95 % CI -0.38 to -0.21 %), distance -0.13 %; R2 -0.67 %,
  RC2 -0.50 %, C2 0. Tight-window 1-series: about 0. Effect grows with
  delta (0.067 to 0.246). 100 % service in every run.

scope:
  modules:
    - GVRP_Engine_API
    - GVRP_Benchmark
  datasets:
    - Solomon VRPTW 100-customer instances, planar, 1 unit = 1 km
  configurations:
    - homogeneous 5 t truck (id 9003 parameters), delivery-only routes

limitations:
  - Road network tested only on 8 Hanoi instances (n 100/200) with a relaxed shift (no 8 h cap); heterogeneous-fleet effect not significant.
  - Money cost stays load-independent; only CO2 depends on load.
  - Under the configured carbon price (150,000 VND/t, lambda = 1) the load
    term is about 0.26 % of fuel cost per km and does not change routes
    measurably (E2).
  - jsprit search noise is scaled in metres while costs are in VND
    (KI-036), so short searches overstate M1-vs-M0 differences.
  - Vehicle-switch insertions use the old vehicle's arrival distances
    (OBJ-003 limitation 5).

contradictions:
  - "OR-Tools, 56 Solomon instances, equal budget (M1 and M0 both warm-started from the same M0 solution, 60 s each): EM1 CO2 -0.011 % (95 % CI -0.215 to +0.194 %), CO2/km -0.255 % offset by distance +0.246 %. The naive ORT_M1_WS vs ORT_M0 figure (-0.366 %) is inflated by 60 s of extra search."
  - "Hanoi road network, 8 instances x 5 seeds: no (fleet, lambda) cell has a seed-level mean significantly different from zero (best: mixed lambda 1000 -0.86 %, CI crosses 0). Per-instance best-of-5 with trucks at lambda 1000: -0.61 %, 8 of 8 instances better (sign p 0.0078); at lambda 1 (real carbon price) no effect."

reverify_when:
  - emission package or OptimizationService M1 wiring changes
  - delta values or emission factors change
  - larger road-network or heterogeneous-fleet experiments are run
  - KI-036 (jsprit noise scale) is fixed
```

---

# 9. Service-Level Comparison State

## STATE-SERVICE-001 — Comparable Service Metrics

```yaml
id: STATE-SERVICE-001

claim: >
  Routing experiments record enough service-level metrics to prevent
  a lower-emission result from being caused merely by serving less demand.

status: NOT_VERIFIED
evidence_strength: NONE

verified_at: null

revision:
  commit: null
  branch: null

evidence:
  source: []
  tests: []
  experiments: []
  runtime: []
  external: []

scope:
  modules:
    - GVRP_Benchmark

limitations:
  - At minimum the benchmark should be able to distinguish served and
    unserved demand and route feasibility.

contradictions: []

reverify_when:
  - benchmark output format changes
  - solution metrics change
```

Important comparison metrics should normally include:

```text
served_orders
unserved_orders
delivered_demand
feasibility
distance
emissions
runtime
```

Additional metrics may be required depending on the research question.

---

# 10. Routing Matrix State

## STATE-MATRIX-001 — Matrix Representation Semantics

```yaml
id: STATE-MATRIX-001

claim: >
  The current optimized routing-matrix representation preserves the
  logical cost-query semantics of the intended routing problem.

status: NOT_VERIFIED
evidence_strength: NONE

verified_at: null

revision:
  commit: null
  branch: null

evidence:
  source: []
  tests: []
  experiments: []
  runtime: []
  external: []

scope:
  modules:
    - GVRP_Engine_API

limitations:
  - Memory reduction alone does not demonstrate semantic equivalence.

contradictions: []

reverify_when:
  - matrix construction changes
  - node indexing changes
  - depot handling changes
```

---

## STATE-MATRIX-002 — Representation Optimization vs Approximation

```yaml
id: STATE-MATRIX-002

claim: >
  It has been determined whether the current matrix optimization is
  only a representation optimization or whether it changes the feasible
  routing problem.

status: NOT_VERIFIED
evidence_strength: NONE

verified_at: null

revision:
  commit: null
  branch: null

evidence:
  source: []
  tests: []
  experiments: []
  runtime: []
  external: []

scope:
  modules:
    - GVRP_Engine_API

limitations:
  - Removing otherwise valid cross-region edges changes the problem,
    not merely its representation.

contradictions: []

reverify_when:
  - clustering logic changes
  - edge filtering changes
  - matrix block construction changes
```

---

## STATE-MATRIX-003 — Solution-Level Validation

```yaml
id: STATE-MATRIX-003

claim: >
  Optimized matrix representations have been validated at the solution
  level against an appropriate reference.

status: NOT_VERIFIED
evidence_strength: NONE

verified_at: null

revision:
  commit: null
  branch: null

evidence:
  source: []
  tests: []
  experiments: []
  runtime: []
  external: []

scope:
  modules:
    - GVRP_Engine_API
    - GVRP_Benchmark

limitations:
  - Stochastic solvers are not expected to return identical routes.
  - Validation should compare independently recomputed feasibility and
    solution quality rather than route identity alone.

contradictions: []

reverify_when:
  - matrix representation changes
  - solver behavior changes
```

---

# 11. Benchmark and Performance State

## STATE-BENCH-001 — Maximum Verified Problem Size

```yaml
id: STATE-BENCH-001

claim: >
  The maximum problem size for which runtime, memory, feasibility,
  and solution-quality behavior have been verified is known.

status: NOT_VERIFIED
evidence_strength: NONE

verified_at: null

revision:
  commit: null
  branch: null

evidence:
  source: []
  tests: []
  experiments: []
  runtime: []
  external: []

scope:
  modules:
    - GVRP_Benchmark
    - GVRP_Engine_API

limitations:
  - Historical benchmark numbers must not be copied here without evidence.

contradictions: []

reverify_when:
  - new larger benchmark is accepted
  - benchmark methodology changes
```

---

## STATE-BENCH-002 — Runtime Scaling

```yaml
id: STATE-BENCH-002

claim: >
  Runtime scaling behavior is supported by measurements over a defined
  problem-size range.

status: NOT_VERIFIED
evidence_strength: NONE

verified_at: null

revision:
  commit: null
  branch: null

evidence:
  source: []
  tests: []
  experiments: []
  runtime: []
  external: []

scope:
  modules:
    - GVRP_Benchmark
    - GVRP_Engine_API

limitations:
  - Predictions outside the measured interval must be labeled extrapolation.

contradictions: []

reverify_when:
  - algorithm changes
  - hardware changes materially
  - solver configuration changes
  - matrix implementation changes
```

---

## STATE-BENCH-003 — Memory Scaling

```yaml
id: STATE-BENCH-003

claim: >
  Memory behavior is supported by measurements using a clearly defined
  memory metric.

status: NOT_VERIFIED
evidence_strength: NONE

verified_at: null

revision:
  commit: null
  branch: null

evidence:
  source: []
  tests: []
  experiments: []
  runtime: []
  external: []

scope:
  modules:
    - GVRP_Engine_API
    - GVRP_Benchmark

limitations:
  - Theoretical matrix storage must not be confused with JVM heap or
    total process memory.

contradictions: []

reverify_when:
  - matrix representation changes
  - JVM configuration changes
  - benchmark instrumentation changes
```

---

# 12. Data and Persistence State

## STATE-DATA-001 — Database Schema

```yaml
id: STATE-DATA-001

claim: >
  The current database schema and identifier-generation strategy have
  been verified against the persistence implementation.

status: NOT_VERIFIED
evidence_strength: NONE

verified_at: null

revision:
  commit: null
  branch: null

evidence:
  source: []
  tests: []
  experiments: []
  runtime: []
  external: []

scope:
  modules:
    - GVRP_Entry_API

limitations:
  - Entity annotations alone are not enough if production schema differs.

contradictions: []

reverify_when:
  - schema changes
  - JPA mapping changes
  - migration strategy changes
```

---

# 13. Research Questions

Research questions are not verified project facts.

Keep them explicitly separate.

Example candidate questions:

```text
RQ-001
Does a carbon-emission objective containing information independent
from route distance produce materially different and lower-emission
solutions under comparable service levels?

RQ-002
Does the optimized routing-matrix representation preserve solution
quality while reducing memory consumption?

RQ-003
How does solver iteration budget affect solution quality and runtime
as problem size increases?
```

These remain candidate questions until explicitly adopted into the research plan.

---

# 14. Verification Queue

The following items are high-value candidates for initial repository verification.

```text
VQ-001
Identify the active Engine optimization execution path.

VQ-002
Trace every active objective term from input/configuration to jsprit cost.

VQ-003
Identify the exact active carbon-emission equation.

VQ-004
Determine whether carbon cost contains information independent of distance.

VQ-005
Determine whether emission-related API parameters reach the Engine.

VQ-006
Determine whether matrix optimization preserves cost-query semantics.

VQ-007
Identify the largest reproducibly benchmarked dataset.

VQ-008
Identify the current solver iteration and threading configuration.
```

Do not mark these as resolved without evidence.

---

# 15. Promotion Rule

Information must not be promoted into `VERIFIED` project state merely because:

* an agent states it
* documentation states it
* a class name suggests it
* a field exists
* one implementation path appears to support it

A state should be promoted only after evidence appropriate to the claim has been inspected.

Example:

```text
NOT_VERIFIED
    ↓
source inspection
    ↓
test or measurement
    ↓
scope recorded
    ↓
VERIFIED / PARTIALLY_VERIFIED
```

Scientific conclusions may require experiment review before promotion.

---

# 16. Contradiction Rule

When evidence conflicts, record the contradiction.

Example:

```yaml
contradictions:
  - >
    Documentation defines emission in kgCO2/km,
    but implementation appears to multiply by travel time.
```

Do not silently rewrite the project state to match whichever source was inspected last.

Resolve the contradiction through investigation.

---

# 17. Re-Verification Rule

Verification is not permanent.

Re-check a state when a relevant dependency changes.

Typical triggers include:

* source implementation changes
* solver version changes
* objective changes
* configuration changes
* data representation changes
* experiment methodology changes
* benchmark scope expands
* emission-model assumptions change

A previously verified claim may become stale.

---

# 18. Maintenance Rule

When updating this file:

1. update the smallest affected claim
2. attach evidence
3. record revision and date
4. record verification scope
5. preserve unresolved contradictions
6. avoid turning observations into general conclusions
7. move historical narratives to `KNOWN_ISSUES.md`
8. move chronological decisions to `RESEARCH_LOG.md`

This file should answer:

> What do we currently know, how do we know it, and within what scope?