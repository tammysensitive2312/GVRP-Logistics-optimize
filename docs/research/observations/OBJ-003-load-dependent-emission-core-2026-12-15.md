# OBJ-003: Load-Dependent Emission Core (`M1`) in `GVRP_Engine_API`

Date: 2026-12-15.
Author: Antigravity (Phase 1 implementation under supervisor delegation).
Scope: `GVRP_Engine_API` (`org.truong.gvrp_engine_api.emission`, `OptimizationConfig`, `GreenVRPCostCalculator`, `OptimizationService`).

---

## 1. Question

Can the existing distance-only emission model (`M0`, where $E_r = e_{\text{ref}} \cdot D_r / 1000$) in `GVRP_Engine_API` be replaced—on an opt-in basis—with a linear load-dependent emission model (`M1`) inside `jsprit` 1.8 using exact $O(1)$ per-insertion state deltas and an exact matching global solution objective, without changing default `M0` behavior or introducing any external dependencies?

**Verdict:** `VERIFIED` for delivery-only routes under the implemented specification and `GVRP_Engine_API` unit/integration tests.

---

## 2. Mathematical Model (`M0` vs `M1`)

### 2.1 Parameters and Units

For each vehicle type $v$:

| Symbol | Code / Constant | Meaning | Unit |
|---|---|---|---|
| $e_{\text{ref}, v}$ | `VehicleType.emissionFactor` | Reference CO₂ emission factor (anchored as 50%-laden) | $\text{g CO}_2 / \text{km}$ |
| $\delta_v \in [0, 1)$ | `OptimizationConfig.loadEmissionDeltaByVehicleTypeId` | Half-spread asymmetry around 50% load (default `0.0`) | dimensionless |
| $Q_v > 0$ | `round(VehicleType.capacity * DEMAND_SCALE)` | Vehicle capacity in jsprit dimension-0 units (`DEMAND_SCALE = 10`) | capacity units |
| $e_{\text{empty}, v}$ | `(1 - delta) * eRef` | Empty-vehicle emission factor | $\text{g CO}_2 / \text{km}$ |
| $e_{\text{full}, v}$ | `(1 + delta) * eRef` | Full-vehicle (100%-laden) emission factor | $\text{g CO}_2 / \text{km}$ |
| $s_v$ | `2 * delta * eRef / capacity` | Emission slope per capacity unit | $\text{g CO}_2 / (\text{km} \cdot \text{capacity unit})$ |
| $P$ | `AppConstant.CARBON_PRICE_PER_TON` (`150000.0`) | Carbon price | $\text{VND} / \text{t CO}_2$ |
| $w_c, w_e$ | `OptimizationConfig.getEffectiveWeights()` | Normalized cost and CO₂ weights ($w_c + w_e = 1$) | dimensionless |
| $\kappa_v$ | `w_e * s_v * P / 1e9` | Monetary load-emission coefficient | $\text{VND} / (\text{capacity unit} \cdot \text{m})$ |

**Dimensional check (`VERIFIED`):**
- $\frac{L_t}{Q_v}$ is dimensionless because both $q_k$ and $Q_v$ are scaled by the same factor `DEMAND_SCALE = 10`.
- $s_v \cdot L_t$ has units $[\text{g CO}_2 / \text{km}]$.
- Arc distance $d_t$ inside `jsprit` and `MatrixBasedTransportCosts` is in metres ($\text{m}$); dividing by $1000$ converts to $\text{km}$, yielding $\text{g CO}_2$.
- Converting $\text{g CO}_2 / \text{km}$ to $\text{VND} / \text{m}$:
  $$\frac{\text{g CO}_2}{\text{km}} \times \frac{1\,\text{t}}{10^6\,\text{g}} \times \frac{P\,\text{VND}}{\text{t}} \times \frac{1\,\text{km}}{10^3\,\text{m}} = \frac{P}{10^9}\,\frac{\text{VND}}{\text{m}},$$
  matching `GreenVRPCostCalculator.buildGreenVehicleType`. Thus $\kappa_v \cdot q_k \cdot A_k$ has units:
  $$\frac{\text{VND}}{\text{capacity unit} \cdot \text{m}} \times (\text{capacity unit}) \times \text{m} = \text{VND}.$$

### 2.2 Route Emissions: Arc Form vs Closed Form

Consider a delivery-only route $r = (0, v_1, v_2, \dots, v_m, m+1)$ where $0$ is `Start`, $m+1$ is `End`, customer $v_k$ has demand $q_{v_k} \ge 0$, and arc $t \in \{1, \dots, m+1\}$ connects $v_{t-1}$ to $v_t$ with distance $d_t$ (metres). Because the vehicle leaves the depot carrying all deliveries on the route, the carried load on arc $t$ entering $v_t$ is:
$$L_t = \sum_{k=t}^{m} q_{v_k} \qquad (t = 1, \dots, m), \qquad L_{m+1} = 0.$$

**Arc form (grams):**
$$E_r = \sum_{t=1}^{m+1} \frac{d_t}{1000} \left(e_{\text{empty}, v} + s_v L_t\right).$$

**Derivation of closed form (`VERIFIED`):**
Split the sum and substitute $L_t = \sum_{k=t}^{m} q_{v_k}$:
$$E_r = \frac{e_{\text{empty}, v}}{1000} \sum_{t=1}^{m+1} d_t + \frac{s_v}{1000} \sum_{t=1}^{m} d_t \sum_{k=t}^{m} q_{v_k}.$$
Define route length $D_r = \sum_{t=1}^{m+1} d_t$ and cumulative arrival distance at stop $k$ from route start $A_k = \sum_{t=1}^{k} d_t$. Interchanging the double sum over $1 \le t \le k \le m$:
$$\sum_{t=1}^{m} d_t \sum_{k=t}^{m} q_{v_k} = \sum_{k=1}^{m} q_{v_k} \sum_{t=1}^{k} d_t = \sum_{k=1}^{m} q_{v_k} A_k.$$
Therefore:
$$E_r = \frac{e_{\text{empty}, v} D_r}{1000} + \frac{s_v}{1000} \sum_{k=1}^{m} q_{v_k} A_k.$$
Under `M0` ($\delta_v = 0$), $s_v = 0$ and $e_{\text{empty}, v} = e_{\text{ref}, v}$, reducing to $E_r = e_{\text{ref}, v} D_r / 1000$ where visit order only matters through $D_r$. Under `M1` ($\delta_v > 0$), heavy deliveries served earlier (smaller $A_k$) strictly reduce $\sum_k q_{v_k} A_k$ and thus reduce CO₂.

### 2.3 Exact $O(1)$ Insertion Delta $\Delta$

Suppose job $k$ with size $q$ is inserted between consecutive activities $i$ (`prevAct`) and $j$ (`nextAct`) on route $r$ operated by vehicle $v$. Let:
- $A_i$ = arrival distance from route start to $i$ ($A_i = 0$ when $i$ is `Start`),
- $L_{ij}$ = total size of all jobs strictly after $i$ on route $r$ prior to insertion ($L_{ij} = \sum_{u \text{ after } i} q_u$; equal to total route size when $i$ is `Start`, and $0$ when $j$ is `End` or the route is empty),
- $d_{ik}, d_{kj}, d_{ij}$ = arc distances (metres) under `vrp.getTransportCosts().getDistance(...)`.

**Derivation of $\Delta$ (`VERIFIED`):**
1. The empty-vehicle emission term $e_{\text{empty}, v} (d_{ik} + d_{kj} - d_{ij}) / 1000$ (weighted by $w_e P / 10^6$) is already included in `VehicleTypeImpl.costPerDistance` via `GreenVRPCostCalculator.buildGreenVehicleType(..., eEmpty)` and charged by jsprit's standard activity insertion cost calculator.
2. For the load-dependent term $\kappa_v \sum_{u} q_u A_u$:
   - Every job $u$ at or before $i$ keeps its exact arrival distance $A_u$ unchanged.
   - The newly inserted job $k$ arrives at distance $A'_k = A_i + d_{ik}$, contributing $+\kappa_v \cdot q \cdot (A_i + d_{ik})$.
   - Every job $u$ strictly after $i$ (starting from $j$ onward) shifts its arrival distance by the exact path detour $\delta_d = d_{ik} + d_{kj} - d_{ij}$, contributing $+\kappa_v \sum_{u \text{ after } i} q_u (d_{ik} + d_{kj} - d_{ij}) = \kappa_v \cdot L_{ij} \cdot (d_{ik} + d_{kj} - d_{ij})$.
3. Summing both contributions yields the exact $O(1)$ delta:
   $$\Delta = \kappa_v \left[ q \cdot (A_i + d_{ik}) + L_{ij} \cdot (d_{ik} + d_{kj} - d_{ij}) \right].$$
4. Boundary cases:
   - **Insert after `Start` ($i = \text{Start}$):** $A_i = 0$, $L_{ij}$ = route total size (or $0$ if empty).
   - **Insert before `End` ($j = \text{End}$):** $L_{ij} = 0$, so $\Delta = \kappa_v \cdot q \cdot (A_i + d_{ik})$ (no downstream shift).
   - **Empty route:** $A_i = 0$, $L_{ij} = 0$, so $\Delta = \kappa_v \cdot q \cdot d_{\text{Start}, k}$.

### 2.4 Global Objective and Mirrored jsprit 1.8 Reference

In jsprit 1.8 (`GVRP_Document/_drafts/agy-tasks/jsprit-src/com/graphhopper/jsprit/core/algorithm/box/Jsprit.java`, `getObjectiveFunction`, lines 759–794), the default `SolutionCostCalculator` computes:
1. Per route:
   - `route.getVehicle().getType().getVehicleCostParams().fix`
   - Sum over all activities of `transportCosts.getTransportCost(prevAct.getLocation(), act.getLocation(), prevAct.getEndTime(), route.getDriver(), route.getVehicle())` + `activityCosts.getActivityCost(act, act.getArrTime(), route.getDriver(), route.getVehicle())`
   - Return leg `transportCosts.getTransportCost(prevAct.getLocation(), route.getEnd().getLocation(), prevAct.getEndTime(), route.getDriver(), route.getVehicle())`
   - Unassigned break penalty: if `vehicle.getBreak() != null && !hasBreak && route.getEnd().getArrTime() > vehicle.getBreak().getTimeWindow().getEnd()`, add `4 * (maxCosts * 2 + break.serviceDuration * perServiceTimeUnit)`.
2. Per unassigned job $j$: add `maxCosts * 2 * (11 - j.getPriority())`.

`LoadAwareSolutionCostCalculator` mirrors lines 762–792 verbatim (replacing `maxCosts * 2` with an explicit constructor parameter `penaltyBase`) and adds $\kappa_v \sum_k q_k A_k$ per route.

**Sentinel-safe `penaltyBase` (KI-034 avoidance):**
`Jsprit.java` sets `maxCosts` from `AvgServiceAndShipmentDistance` (`getTransportCost(..., null, null)`), which under `MatrixBasedTransportCosts` returns raw distances and would pick up `MatrixMask.PRUNED_METERS` ($10^9\,\text{m}$) when cluster pruning is active (`KI-034`). In `OptimizationService`, `LoadDependentEmissionWiring.computePenaltyBase(vrp, SENTINEL_DISTANCE_THRESHOLD)` scans only real job-to-job distances strictly below `SENTINEL_DISTANCE_THRESHOLD` ($5 \times 10^8\,\text{m}$), falling back to depot-to-job distances if fewer than two distinct job locations exist, and returns `2.0 * maxRealDistance`.

---

## 3. Relation to Literature (`LITERATURE.md`)

- **Linear load-dependent emission/fuel models** are established in the literature:
  - Xiao, Zhao, Kaku & Xu (2012, *Computers & Operations Research*, `doi:10.1016/j.cor.2011.08.013`, `PARTIALLY_VERIFIED` via Crossref/secondary summaries in `LITERATURE.md` §5.2) formulate linear load-dependent fuel consumption $\rho(L) = \rho_0 + \frac{\rho^* - \rho_0}{Q} L$.
  - Bektaş & Laporte (2011, *TR-B* 45(8), `doi:10.1016/j.trb.2011.02.004`, `ABSTRACT_ONLY + METADATA` in `LITERATURE.md` §2/§5.2) and Koç, Bektaş, Jabali & Laporte (2014, *TR-B* 70, `doi:10.1016/j.trb.2014.09.008`, `FULL_TEXT excerpt` in `LITERATURE.md` §2/§5.2) introduce and extend the Pollution-Routing Problem (PRP) with load, speed, and heterogeneous fleet factors.
  - Kara, Kara & Yetiş (2007, Energy Minimizing VRP): `NOT_VERIFIED` in this session (not present in `docs/research/LITERATURE.md`, full text/metadata not retrieved).
- **Locked empirical parameterization (`LITERATURE.md` §5.1–§5.3):**
  - `delta` values come from UK DESNZ 2025 v1 HGV 0%/50%/100% laden conversion factors (`VERIFIED` in `LITERATURE.md` §5.1): e.g., `Rigid >7.5-17t` ($\delta = 0.1237 \approx 0.124$), `Rigid >3.5-7.5t` ($\delta = 0.0791$). Assignment of these classes to specific Vietnam fleet DTOs (5-tonne truck `id=9003`, Ford Transit van `id=9006`) is `PARTIALLY_VERIFIED` / `EXTRAPOLATION`; petrol motorcycle (`id=9005`) keeps primary $\delta = 0.0$ (`NOT_VERIFIED` / `HYPOTHESIS` for sensitivity).
  - All `emission_factor = 12.3` dummy rows are excluded per `EXPERIMENT_PROTOCOL.md` §9.1.
- **What is new in this codebase:** implementing the exact demand-weighted arrival-distance reformulation inside `jsprit` 1.8 (`StateManager` forward/reverse visitors + `SoftActivityConstraint` + mirrored `SolutionCostCalculator`) with $O(1)$ insertion delta evaluation and opt-in `OptimizationService` integration while preserving `M0` byte-for-byte when `emissionModel` is absent.

---

## 4. Implementation Map

New package `GVRP_Engine_API/src/main/java/org/truong/gvrp_engine_api/emission/`:
- `EmissionModelType`: `M0_DISTANCE`, `M1_LOAD_DEPENDENT`.
- `EmissionActivitySizes`: package-private helper returning `Math.abs(act.getSize().get(0))` (handles both `ServiceActivity` `+q` and `DeliverService` `-q`, and `0` for `Start`/`End`/`BreakActivity`).
- `LoadDependentEmission`: immutable value object `(eRef, delta, capacity)` with strict fail-loud validation and `eEmpty()`, `eFull()`, `slopePerUnit()`, `kappa(...)`, `arcGrams(...)`, `routeGramsArcForm(...)`, `routeGramsClosedForm(...)`.
- `ArrivalDistanceUpdater`: `ActivityVisitor` + `StateUpdater` storing per-activity cumulative arrival distance from route start (`"emission.arrival_distance_meters"`).
- `RemainingLoadUpdater`: `ReverseActivityVisitor` + `StateUpdater` storing per-activity remaining size strictly after the activity (`"emission.remaining_size_after_activity"`) and route total size (`"emission.route_total_size"`).
- `LoadEmissionInsertionCost`: stateless `SoftActivityConstraint` computing exact $\Delta$ using `iFacts.getNewVehicle()`'s `typeId` (throws `IllegalArgumentException` if missing).
- `LoadAwareSolutionCostCalculator`: stateless `SolutionCostCalculator` mirroring `Jsprit.java:762-792` plus $\kappa_v \sum_k q_k A_k$ per route.
- `LoadDependentEmissionWiring`: `install(...)` helper registering state IDs, updaters, soft constraint, and objective function on `Jsprit.Builder`, plus sentinel-filtered `computePenaltyBase(...)`.

Opt-in production wiring:
- `OptimizationConfig`: added nullable `emissionModel` and `loadEmissionDeltaByVehicleTypeId`, copied by `clone()`.
- `GreenVRPCostCalculator`: added 4-argument overload `buildGreenVehicleType(vt, costWeight, co2Weight, emissionFactorGramPerKm)`; existing 3-argument method left untouched.
- `OptimizationService`: only when `config.getEmissionModel() == EmissionModelType.M1_LOAD_DEPENDENT`, `buildGreenVRP` builds vehicle types with `eEmpty()` and `createAlgorithm` invokes `LoadDependentEmissionWiring.install(...)` with sentinel-filtered `penaltyBase`. When `emissionModel` is `null` or `M0_DISTANCE`, the existing `M0` code path is unchanged.

---

## 5. Verification Performed (`VERIFIED`)

Targeted new test suite under `GVRP_Engine_API/src/test/java/org/truong/gvrp_engine_api/emission/`:
- Command: `Set-Location GVRP_Engine_API; .\mvnw.cmd -q "-Dtest=LoadDependentEmissionTest,LoadEmissionSolverIntegrationTest,LoadEmissionProductionWiringTest" test`
- Result: `Tests run: 9, Failures: 0, Errors: 0, Skipped: 0`
  - `LoadDependentEmissionTest` (3 tests): input validation + **T1** `closedFormEqualsArcForm` (1000 random routes, seed `20261215L`, rel tol `1e-12`) + **T4** `heavyFirstBeatsLightFirst` (symmetric instance: equal `M0`, strictly lower `M1` for heavy-first).
  - `LoadEmissionSolverIntegrationTest` (4 tests): **T2** `insertionDeltaMatchesBruteForce` (9 services, 4-stop route + 5 unrouted across all positions including `Start`, `End`, and empty route, rel tol `1e-9`) + **T3** `deltaZeroReducesToM0` (heterogeneous 2-type problem + unassigned job, rel tol `1e-12`) + **T5** `jspritFindsBruteForceOptimumSmall` (6 customers, 1 vehicle, 720 permutations, seed `7L`, 500 iterations, 1 thread: brute-force M1 min = `609.17357662`, jsprit cost = `609.17357662`, `relErr = 0.0 <= 1e-6`; M1 optimal order `[c4, c5, c6, c1, c2, c3]` differs from lexicographic M0 optimal order `[c5, c4, c3, c2, c1, c6]`, where M0 ties all 12 perimeter tours while M1 strictly prefers visiting all heavy nodes `[c4, c5, c6]` first) + **T6** `objectiveMatchesIndependentRecompute` (30 customers, 3 vehicles, 2 types, 200 iterations, rel tol `1e-9` against independent arc-form recomputation).
  - `LoadEmissionProductionWiringTest` (2 tests): **T7** `defaultPathUnchanged` (identical `VehicleCostParams` and `clone()` null/map preservation) + opt-in `M1` wiring in `OptimizationService` (`buildGreenVRP` / `createAlgorithm`) and KI-034 sentinel filtering in `computePenaltyBase`.

Full engine test suite & pinned-law verification:
- `Set-Location GVRP_Engine_API; .\mvnw.cmd -q "-Dtest=MeasuredLawsTest" test`
  - Result: `Tests run: 25, Failures: 0, Errors: 0, Skipped: 0`
- `Set-Location GVRP_Engine_API; .\mvnw.cmd -q "-Dmaven.test.redirectTestOutputToFile=true" "-DargLine=-javaagent:<local Maven repository>/net/bytebuddy/byte-buddy-agent/1.17.8/byte-buddy-agent-1.17.8.jar" test`
  - Result across all 40 test classes: `Tests run: 202, Failures: 0, Errors: 0, Skipped: 0` (193 baseline + 9 new emission tests).
  - Note on Windows sandbox CLI flags: plain `.\mvnw.cmd -q test` inside the Windows sandbox stalled on Mockito dynamic self-attach (`byte-buddy-agent-1.17.8.jar`) and saturated the harness log pipe on `CircuityFactorMeasurementTest`'s ~1,001,000 `WARN` lines when `vietnam-251213.osm.pbf` is absent; `-DargLine=-javaagent:...` attaches Mockito's agent at JVM startup and `-Dmaven.test.redirectTestOutputToFile=true` directs test stdout/stderr to `target/surefire-reports/*-output.txt` without modifying `pom.xml` or any test.

---

## 6. Limitations

1. **Delivery-only routes:** The closed form $A_k$-weighted identity and `RemainingLoadUpdater` assume all route jobs are deliveries loaded at `Start` and unloaded along the tour (no pickups or paired pickup-delivery `Shipment` jobs).
2. **Monetary fuel cost remains load-independent (`M0` fuel):** `VehicleType.costPerKm` is still applied per metre independent of load; only the CO₂ term (`e_empty` + $\kappa_v \sum q_k A_k$) is load-dependent in Phase 1.
3. **Post-solve reporting unchanged in Phase 1:** `SolutionMetricsCalculator` and `GreenVRPCostCalculator.calculateRouteCO2` are untouched in Phase 1 and continue to report `M0` (`e_ref`) CO₂; load-dependent reporting/evaluator alignment is deferred to a later phase.
4. **Parameter provenance:** `delta` values come from UK DESNZ 2025 v1 class averages (`LITERATURE.md` §5.1–§5.3); van (`0.067`, sensitivity `0.054`/`0.079`) and motorcycle (`0.0` primary, `0.10` `HYPOTHESIS`) carry explicit epistemic caveats. All `12.3` dummy factors are excluded (`EXPERIMENT_PROTOCOL.md` §9.1).
5. **Vehicle-switch insertion approximation:** During `jsprit` insertion search across a non-empty route when `iFacts.getNewVehicle()` switches vehicle types or start depots, `ArrivalDistanceUpdater` stores $A_i$ computed using the current route's vehicle/start depot, whereas `LoadAwareSolutionCostCalculator` evaluates the full candidate solution exactly.
6. **jsprit internal noise scaling:** `Jsprit.java` still computes its internal `maxCosts` (used for insertion noise and ruin-worst noise) via `AvgServiceAndShipmentDistance`; only the objective's `unassigned` and `break` penalty base uses sentinel-filtered `computePenaltyBase`.

---

## 7. Live-path metrics (2026-12-15)

Phase 4A exposes M1 load-aware CO₂ reporting on the live `GVRP_Engine_API` metrics path additively, without changing `totalCo2Kg` or `co2CostVnd` (which remain M0 byte-for-byte) and without modifying `GVRP_Entry_API` or `SolutionConverter` callback payloads:

- **`SolutionMetrics` additive fields:**
  - `emissionModel` (`String`, `"M0"` or `"M1"`, always populated by `SolutionMetricsCalculator`),
  - `totalCo2KgLoadAware` (`Double`, kg CO₂; `null` unless `M1_LOAD_DEPENDENT` is active),
  - `co2CostVndLoadAware` (`Double`, VND; `null` unless `M1_LOAD_DEPENDENT` is active).
- **Shared M1 parameter resolution (`LoadDependentEmissionWiring`):** `isM1Active(config)`, `resolveDelta(vt, config)`, `forScaledCapacity(vt, config)` (for jsprit solver scaling by `DEMAND_SCALE = 10`), and `forRawCapacity(vt, config)` (for unscaled post-solve metrics). Missing vehicle type entries in `loadEmissionDeltaByVehicleTypeId` resolve to `delta = 0.0`, contributing M0 emissions.
- **Independent arc-form metrics calculation (`SolutionMetricsCalculator`):**
  - Preserves the 3-argument `calculate(solution, context, matrix)` signature (`emissionModel = "M0"`, load-aware fields `null`) and adds `calculate(solution, context, matrix, config)` wired from both `OptimizationService.optimizeSingleObjective` and `OptimizationService.optimizeMultiObjective`.
  - When M1 is active, accumulates per-route CO₂ via `LoadDependentEmission.routeGramsArcForm(double[] arcDistancesMeters, double[] demandsInVisitOrder)` using the exact matrix distances from the route distance loop and raw unscaled `Order.demand` values (computed via backward suffix sums), independently cross-checking the solver's closed-form objective. Logs one additional aggregate `CO2 (M1 load-aware)` line without order or customer data.
- **Callback boundary (`GVRP_Entry_API`):** Static inspection shows `GVRP_Entry_API`'s `WebConfig.objectMapper()` instantiates `new ObjectMapper()` directly (default `FAIL_ON_UNKNOWN_PROPERTIES = true`) and `EngineCallbackRequest.*` DTOs do not carry `@JsonIgnoreProperties(ignoreUnknown = true)`. `SolutionConverter` is therefore kept unchanged in Phase 4A so completion callbacks are not rejected.
- **Verification (`VERIFIED`):**
  - `LoadAwareMetricsTest` (`6`), `LoadDependentEmissionTest` (`3`), `LoadEmissionProductionWiringTest` (`2`), `LoadEmissionSolverIntegrationTest` (`4`), `SolutionMetricsCalculatorTest` (`1`): `16` run, `0` failures, `0` errors, `0` skipped.
  - `MeasuredLawsTest`: `25` run, `0` failures, `0` errors, `0` skipped.
