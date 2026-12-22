# SCALE-50K-001 Report — Cluster-Parallel Decomposition & 50,000-Order End-to-End Benchmark

**Run UTC timestamp:** `2026-12-20T07-23-00Z`  
**Result directory:** `GVRP_Benchmark/results/scale-50k/2026-12-20T07-23-00Z`  
**Git revision:** `claude/local-optimization-algorithms-61ca4f` @ `55bcc523b87e45745438bae46894f16dfe6611c4` (dirty working tree; see `env.txt`)  
**Raw artifacts:** `runs.csv` (28 runs), `env.txt`, `generator.md` (this directory)

---

## 1. Executive Summary & Acceptance Verdicts

Implemented `design.md` D1–D4 (`ClusterParallelSolver`, `gvrp.solve.mode=CLUSTER_PARALLEL` default, `gvrp.matrix.algorithm=CH_MANY_TO_MANY` default, parallel `fillLegGeometry`, and `50000` order/import ceiling in properties) and benchmarked `CLUSTER_PARALLEL` vs `MONOLITHIC` on identical synthetic Hanoi-region requests over the real Vietnam GraphHopper 11.0 edge-based CH graph from `N = 2,000` up to `N = 50,000`.

| Criterion / Claim | Measured Result | Epistemic Status |
|---|---|---|
| **AC-001 — 50,000-order end-to-end completion (`CLUSTER_PARALLEL`, `-Xms4g -Xmx10g`, seed 1)** | Completed cleanly (`status=ok`, `assertions_passed=true`, `0` OOMs) in **`4,692.16 s` (`78.20 min`)**: cluster-first `2.21 s`, matrix `369.72 s` (`6.16 min`), solve `4,315.59 s` (`71.93 min`), leg geometry `4.18 s`, total post-processing `4.61 s`. Simultaneous peak heap **`3,723.1 MiB` (`3.64 GiB`)** (pool-sum upper bound `4,875.6 MiB`). Served **`49,803 / 50,000` (`99.61%`)**, distance `42,288.93 km`, CO2 `6,371.32 kg`, cost `431.57M VND`, `813 / 834` vehicles used. | `VERIFIED` (synthetic uniform Hanoi instance, 1 seed) |
| **AC-001 comparison — 50,000-order `MONOLITHIC` (`-Xms4g -Xmx10g`, seed 1)** | Completed in `4,970.21 s` (`82.84 min`) with **`9,568.0 MiB` (`9.34 GiB`)** simultaneous peak heap (pool-sum `10,649.9 MiB`, near OOM under `-Xmx10g`), leaving **`3,006` orders unserved (`93.99%` served)**, `76,091.01 km`, `11,904.91 kg` CO2, `571.75M VND`. `CLUSTER_PARALLEL` beat `MONOLITHIC` on **every** dimension at 50k: `−5.59%` runtime, `−61.09%` (`2.57×` lower) peak heap, **`+2,809` more served orders (`+5.98%`)**, `−44.42%` distance, `−46.48%` CO2, `−24.52%` cost, and `−21` vehicles. | `VERIFIED` (1 seed) |
| **AC-002 — Cost, CO2, Distance, Feasibility (`N = 2k, 5k, 10k, 50k`)** | `CLUSTER_PARALLEL` dramatically outperforms `MONOLITHIC` on every seed at every scale (all `28/28` runs passed `assertNoSentinelEdgeTraversed`, `assertMaxDistances`, and exact served+unserved partition): Distance **`−40.9%` to `−55.8%`**, CO2 **`−45.1%` to `−57.3%`**, Cost **`−24.5%` to `−39.8%`**. | `VERIFIED` |
| **AC-002 — Served-order parity (`N = 2k, 5k, 10k, 50k`)** | **Nuanced / scale-dependent:** At `N = 5,000` (5 seeds), paired diff is `−4.20 ± 7.98` orders (`−0.08% ± 0.16%`; within seed variation, 3/5 seeds `≥ MONOLITHIC`). At `N = 2,000` (5 seeds) and `N = 10,000` (3 seeds), `CLUSTER_PARALLEL` served slightly fewer orders (`−5.00 ± 4.00` = `−0.25%` at 2k; `−5.33 ± 3.79` = `−0.05%` at 10k) while using `1.2` and `4.7` fewer vehicles respectively, caused by jsprit 1.8's `maxCosts` unit/sentinel penalty difference (§3). At `N = 50,000` (seed 1), `CLUSTER_PARALLEL` served **`+2,809` MORE orders** (`99.61%` vs `93.99%`). Strict `served_CP ≥ served_MONO` does **not** hold on every small-N seed due to the un-modified jsprit 1.8 penalty formula (`−0.05%` to `−0.25%` gap when unused vehicles exist). | `PARTIALLY_VERIFIED` (holds within seed SD at 5k and decisively at 50k; tiny `0.05–0.25%` negative mean diff at 2k/10k with verified root cause in §3) |
| **AC-003 — Unit & regression tests** | Engine CI suite: **`174/174` passed** (`0` failures, `0` errors, `0` skipped, including `12` new tests in `ClusterParallelSolverTest`). Full Engine `mvnw.cmd -B clean test` (no exclusions): `212` run, `208` passed, `0` failures, `4` errors — solely the 4 OSM-dependent benchmark tests lacking `./.data/vietnam-251213.osm.pbf` in the worktree (`GvrpEngineApiApplicationTests` Spring context boot passed). Entry limit tests (`OrderImportLimitsTest` + `PaginationValidationApiTest`): **`8/8` passed**. | `VERIFIED` |

---

## 2. Design as Built (D1–D4) and Deviations

### 2.1 D1 — Cluster-Parallel Solve (`ClusterParallelSolver`, `OptimizationService`)
- Added `ClusterParallelSolver` (`@Component` in `org.truong.gvrp_engine_api.service`) owning a dedicated bounded fixed thread pool (`gvrp.solve.cluster-parallelism`, default `0` → `Math.max(1, availableProcessors - 1)`, named daemon threads `gvrp-cluster-solver-*`, shut down via `@PreDestroy shutdownPool()`). Never uses `ForkJoinPool.commonPool()`.
- Added `gvrp.solve.mode` (`CLUSTER_PARALLEL` default | `MONOLITHIC`) parsed fail-fast by `ClusterParallelSolver.SolveMode.parse(String)` and added both `gvrp.solve.mode=CLUSTER_PARALLEL` and `gvrp.solve.cluster-parallelism=0` to `GVRP_Engine_API/src/main/resources/application.properties`.
- When `solveMode == CLUSTER_PARALLEL` and `clusterCount(clusterAssignment) > 1` (both single-objective and Pareto weight points, D1.7):
  1. Partitions jobs and vehicles from the global VRP by `clusterAssignment` in deterministic ascending ID order.
  2. Copies each cluster's `Vehicle` and `Service` into an isolated per-cluster `VehicleRoutingProblem` sharing the read-only global `MatrixBasedTransportCosts` and `FleetSize.FINITE` — copying explicitly (`VehicleImpl.Builder` + `addSkills` because jsprit 1.8's `VehicleImpl.copyOf` drops skills, and `Service.Builder` without `setMaxTimeInVehicle` which throws `UnsupportedOperationException`) so the global VRP's internal jsprit indices are never mutated.
  3. Clusters with orders but zero assigned vehicles return all orders unassigned without invoking jsprit (D1.2).
  4. Runs single-threaded jsprit per cluster (`THREADS=1`, `ITERATIONS=maxIterations`, `FAST_REGRET=true`, `CONSTRUCTION=REGRET_INSERTION`, seed `baseSeed + clusterId` when seeded) with identical constraints (`NoPrunedEdgeConstraint` CRITICAL, `MaxDistanceConstraint` HIGH, `ClusterRouteConstraint` guard).
  5. Uses one shared `SolverDeadline` across all clusters. Cancellation stops queued/running clusters and throws `JobCancelledException`. Pre-expired or hit runtime cap returns valid best/all-unassigned solutions and logs the cap warning once. Any cluster exception cancels remaining futures and fails the job (never swallowed).
  6. Aggregates progress into `JobRegistry.ProgressSnapshot` (`iteration = Σ iter_c`, `maxIterations = C × maxIterations`, overflow-guarded if `C × maxIterations > Integer.MAX_VALUE / 100`, `bestCost = Σ bestCost_c`, `routes = Σ routes_c`, `unassigned = Σ unassigned_c`, throttled at 50 ms + forced on completion).
  7. Merges routes and unassigned jobs in deterministic ascending `clusterId` order into one `VehicleRoutingProblemSolution` (`cost = Σ cost_c`). Downstream `assertNoSentinelEdgeTraversed`, `assertMaxDistances`, `SolutionMetricsCalculator.calculate`, `extractRouteDetails`, `fillLegGeometry`, and `UnassignedOrderDiagnosticService.diagnose(globalVrp, ...)` run unchanged.
  8. Small jobs (`< CLUSTER_FIRST_ORDER_THRESHOLD`), `C <= 1`, or `gvrp.solve.mode=MONOLITHIC` follow the unchanged monolithic `createAlgorithm` path (keeping the exact 5-arg `OptimizationService` compatibility constructor and 5-arg `createAlgorithm` signature used by existing tests).

### 2.2 D2 — Matrix Default (`DistanceMatrixService`, Engine `application.properties`)
- Changed `gvrp.matrix.algorithm` default to `CH_MANY_TO_MANY` in both `GVRP_Engine_API/src/main/resources/application.properties` and `DistanceMatrixService`'s `@Value("${gvrp.matrix.algorithm:CH_MANY_TO_MANY}")` / `MatrixAlgorithm.parse`. `PAIRWISE` remains selectable.

### 2.3 D3 — Parallel `fillLegGeometry` (`OptimizationService`, `ClusterParallelSolver`)
- `OptimizationService.fillLegGeometry(List<RouteDetail> routes)` dispatches one `Runnable` per route onto `ClusterParallelSolver.runAll(...)` (same dedicated bounded pool, never common pool) when `routes.size() > 1`, mutating disjoint per-route `List<Stop>` objects while preserving exact route list order and per-stop output. Verified identical to sequential in `ClusterParallelSolverTest.parallelFillLegGeometryMatchesSequentialOutputAndUsesDedicatedPool`.

### 2.4 D4 — Ceilings & Entry API Cap Audit
- Updated `gvrp.limits.max-orders=50000` in `GVRP_Engine_API/src/main/resources/application.properties` and `gvrp.import.max-rows=50000` in `GVRP_Entry_API/src/main/resources/application.properties` only. Code default constants (`EngineLimits.DEFAULT_MAX_ORDERS`, `OrderImportService.DEFAULT_MAX_IMPORT_ROWS`, `AppConstant.MAX_ORDER_PAGE_SIZE`) were **not** changed per Hard Rule 4.
- **Entry API cap audit (read-only inspection of `GVRP_Entry_API/src/main/java`):**
  1. `OptimizationJobController.submitRoutePlanning` (`POST /api/v1/jobs/plan`) → `RoutePlanningRequest`: `@Size(min = 1)` — **no upper cap** on `orderIds` or `vehicleIds` in the controller, DTO, `OptimizationJobService.submitJob`, `buildEngineRequest`, `RestrictionCompiler.compile`, or `EngineApiClientImpl.submitOptimizationAsync`.
  2. **`AppConstant.MAX_ORDER_PAGE_SIZE = 25_000`** (`OrderController.getListOrders` `@Max` and `OrderService.getAllOrdersPaginated`): caps single-page order listing to 25,000 rows. Any client fetching all 50,000 orders before submitting `/plan` must paginate (2 pages of 25,000) unless `MAX_ORDER_PAGE_SIZE` is raised in a future change with user approval to update `PaginationValidationApiTest`.
  3. **`AppConstant.MAX_VEHICLE_PAGE_SIZE = 1_000`** (`VehicleController`, `VehicleService`): adequate for 50k orders at `N/60 = 834` vehicles, though below Engine's `max-vehicles = 5,000`.
  4. **`OrderImportService.DEFAULT_MAX_GEOCODE_ROWS = 5_000`** (`gvrp.import.max-geocode-rows=5000`): caps only rows missing coordinates that trigger paid geocoding (pre-geocoded 50k CSV/JSON imports are allowed under `gvrp.import.max-rows=50000`).
  5. **`ZoneMembershipService.MAX_ORDERS = 200`**: applies only to `GET /api/v1/zones/membership?orderIds=...`, not to optimization submission.

### 2.5 Implementation Additions / Deviations
1. **`O(N)` location lookup in `OptimizationService.buildGreenVRP`:** Replaced per-order `context.allLocations().stream().filter(...).findFirst()` (`O(N^2)` = `1.25 × 10^9` scans at `N = 50,000`) with a local `Map<String, Location>` built once in `buildGreenVRP` (pure representation optimization, zero behavioral change; `buildGreenVRP` took `< 0.2 s` at 50k).
2. **`RunDiagnostics` hook on `OptimizationService`:** Added a lightweight `RunDiagnostics` record (`clusterFirstNanos`, `matrixNanos`, `solveNanos`, `legGeometryNanos`, `postProcessNanos`, `totalNanos`, `clusterCount`, `runtimeCapHit`) exposed via `lastRunDiagnostics()` and phase-timing INFO logs (counts and ms only, no coordinates/PII) so `ScaleBench` records exact per-phase timings and `capped` status directly from the real `OptimizationService.optimize(request, handle)` pipeline.

---

## 3. jsprit 1.8 Unassigned-Job Penalty & `maxCosts` Analysis (`VERIFIED` from Source)

Inspected `jsprit-core-1.8-sources.jar` (`Jsprit.java:441-451, 759-794`, `JobNeighborhoodsFactory.java`, `JobNeighborhoodsOptimized.java:90-143`, `AvgServiceAndShipmentDistance.java:81-91`) together with `MatrixBasedTransportCosts.java:59-67`:

1. **How jsprit 1.8 computes `maxCosts`:**
   - Unless `Jsprit.Parameter.MAX_TRANSPORT_COSTS` is explicitly set (it is not set by `OptimizationService`), `Jsprit.create(vrp)` builds `JobNeighborhoodsOptimized(vrp, new AvgServiceAndShipmentDistance(vrp.getTransportCosts()), (int)(|jobs| * 0.5))` and calls `jobNeighborhoods.initialise()`.
   - For every ordered pair of distinct jobs `(i, j)` in `vrp`, `AvgServiceAndShipmentDistance` calls `vrp.getTransportCosts().getTransportCost(loc_i, loc_j, 0.0, null, null)` and tracks `maxDistance = max_{i ≠ j} distance`.
   - `MatrixBasedTransportCosts.getTransportCost(..., vehicle == null)` returns **`costs.distanceMeters(i, j)` in meters** (NOT VND).
   - Edge case: if a cluster has `|jobs| == 1`, `capacity = (int)(1 * 0.5) = 0`, so `initialise()` returns early and `maxCosts = 0.0`.
2. **How jsprit 1.8 uses `maxCosts`:**
   - **Unassigned-job penalty** (`Jsprit.java:787-789`): `costs += maxCosts * 2 * (11 - job.getPriority())`. For default priority `2`, penalty = **`18 * maxCosts`**.
   - **Search noise** (`Jsprit.java:453-463, 493-499`): `InsertionNoiseMaker` adds random noise up to `INSERTION_NOISE_LEVEL (0.15) * maxCosts` on `20%` of iterations, and `RuinWorst` adds `RUIN_WORST_NOISE_LEVEL * maxCosts * rand`.
3. **Why `MONOLITHIC` and `CLUSTER_PARALLEL` differ dramatically:**
   - **In `MONOLITHIC` (`C > 1` with `BlockDiagonalCostMatrix`):** Cross-cluster job pairs return `MatrixMask.PRUNED_METERS = 1e9 m`, so **`maxCosts = 1e9`**!
     - Unassigned penalty = `1.8 × 10^10` (orders of magnitude above any vehicle's fixed + travel cost in VND), forcing jsprit to ALWAYS dispatch every vehicle (`100%` vehicles used on all 14 MONOLITHIC runs).
     - **Severe side effect:** `InsertionNoiseMaker` injects up to `1.5 × 10^8` noise (100–10,000× larger than true insertion costs in VND!), severely degrading `MONOLITHIC` route quality (+60%–130% excess distance/CO2) AND `JobNeighborhoodsOptimized` allocates `new int[N + 1][N / 2]` (`5.0 GB` at `N = 50,000`) and evaluates `N^2 = 2.5 × 10^9` pairs (`233.6 s` before iteration 1 at 50k).
   - **In `CLUSTER_PARALLEL` (per-cluster `VRP_c`):** All jobs in `VRP_c` share cluster `c`, so `maxCosts` is the true in-cluster max road distance in **meters** (`~3,000–18,000 m`), eliminating both the `O(N^2)` neighborhood blowup (`~45 KB` per cluster) and the `1e9` noise corruption.
     - **Side effect (unit mismatch, meter vs VND):** Because `maxCosts` is in meters while route fixed/variable costs are in VND (`weightedFixedCost = 84,000–98,000` + depot stem `~30,000–60,000`), in compact clusters `18 * maxCosts` (`~54,000–180,000`) can be smaller than the cost of opening an additional vehicle for a few leftover orders. This directly explains why `CLUSTER_PARALLEL` used `1–5` fewer vehicles and left `~0.05%–0.25%` more orders unassigned at `N = 2k/5k/10k` while cutting distance/CO2/cost by `31%–57%`.
   - Per `TASK.md`, no behavior change was made beyond D1; this is documented for future follow-up (e.g., setting `MAX_TRANSPORT_COSTS` in VND scaled from finite in-cluster costs + max fixed cost).

---

## 4. Test Verification Results (`VERIFIED`)

| Suite | Command | Run | Passed | Failures | Errors | Skipped | Notes |
|---|---|---:|---:|---:|---:|---:|---|
| New unit tests (`ClusterParallelSolverTest`) | `mvnw.cmd -B test -Dtest=ClusterParallelSolverTest` | 12 | 12 | 0 | 0 | 0 | Synthetic block-matrix VRPs (no GraphHopper/OSM): exact-once job partition, no cross-cluster mixing, no-vehicle cluster → unassigned, skills preserved across copy, `JobCancelledException`, pre-expired deadline quick return, fixed-seed reproducibility, `MONOLITHIC` vs `CLUSTER_PARALLEL` mode dispatch, failed cluster propagation, parallel vs sequential `fillLegGeometry` identity & dedicated pool thread names, invalid mode/parallelism validation, 50k accept / 50,001 → 413 check. |
| Engine full suite (no exclusions, clean build) | `mvnw.cmd -B clean test` (in `GVRP_Engine_API`) | 212 | 208 | 0 | 4 | 0 | `GvrpEngineApiApplicationTests` (Spring context boot with new defaults) passed. **4 pre-existing environment errors (exact names):** `BridgeCrossingWorstCaseTest.measureWorstCaseBridgeCrossingRatio`, `CircuityFactorMeasurementTest.measureCircuityFactor`, `JspritConvergenceBenchmarkTest.benchmarkConvergenceAtFullIterations`, `JspritPerformanceBenchmarkTest.benchmarkAllConfigurations` — all fail with `IllegalStateException: GraphHopper is not initialized` because `./.data/vietnam-251213.osm.pbf` is not present inside the worktree (per CI exclusion list and Hard Rule 7). |
| Engine CI suite (`.github/workflows/ci.yml` filter) | `mvnw.cmd -B test -Dtest=!GvrpEngineApiApplicationTests,...` | 174 | 174 | 0 | 0 | 0 | Clean `BUILD SUCCESS` (`13.7 s`). |
| Entry limit tests | `mvnw.cmd -B test -Dtest=OrderImportLimitsTest,PaginationValidationApiTest` (in `GVRP_Entry_API`) | 8 | 8 | 0 | 0 | 0 | `OrderImportLimitsTest` `5/5`, `PaginationValidationApiTest` `3/3` (`BUILD SUCCESS`). |
| Secret scanner | `node tools/check-secrets.mjs` | — | OK | — | — | — | `check-secrets: OK (5 tracked config file(s)).` |

---

## 5. Benchmark Results & Analysis (`runs.csv`, 28 Runs)

All runs executed sequentially (one JVM per run, nothing else heavy running) on Windows 11 (`Intel Core i5-11400H`, 6C/12T, 16 GB RAM, JDK 21.0.1, GraphHopper 11.0 Vietnam graph, jsprit 1.8, `CH_MANY_TO_MANY` matrix, `maxIterations = 2,000`, request `numThreads = 1`, `runtimeCap = 7,200 s`).  
Heap flags: Stages A, B, C used **`-Xms2g -Xmx6g`** (`6,144 MiB`); Stage D used **`-Xms4g -Xmx10g`** (`10,240 MiB`).  
All metrics (`total_distance_km`, `co2_kg`, `total_cost_vnd`, `orders_served`, `delivered_demand`, `vehicles_used`) come from `SolutionMetricsCalculator` (same independent evaluator for both modes). Every paired run verified bit-for-bit identical input via `request_sha256` and passed all assertions (`assertions_passed = true`, `28/28`).

### 5.1 Stage Summary — Mean ± Sample SD (`ddof=1`) per Mode (`MEASURED`)

| Stage | `N` | Seeds | Mode | Status | Matrix (s) | Solve (s) | Leg Geo (s) | Total (s) | Peak Heap (MiB) | Served Orders | Delivered Demand | Distance (km) | CO2 (kg) | Total Cost (M VND) | Vehicles Used |
|---|---:|---:|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| A | 2,000 | 5 | `MONOLITHIC` | 5/5 ok | `18.69 ± 0.65` | `57.43 ± 2.43` | `0.54 ± 0.02` | `76.74 ± 2.77` | `3,802.2 ± 96.0` | `1,996.8 ± 5.6` | `5,958.2 ± 64.9` | `6,413.7 ± 371.8` | `1,056.5 ± 97.2` | `38.16 ± 1.99` | `34.0 ± 0.0` |
| A | 2,000 | 5 | `CLUSTER_PARALLEL` | 5/5 ok | `18.19 ± 0.70` | `176.96 ± 11.72` | `0.47 ± 0.05` | `195.70 ± 11.38` | `3,650.4 ± 57.7` | `1,991.8 ± 3.4` | `5,936.2 ± 60.1` | **`3,780.8 ± 49.1`** | **`577.8 ± 28.6`** | **`26.09 ± 0.34`** | `32.8 ± 0.8` |
| B | 5,000 | 5 | `MONOLITHIC` | 5/5 ok | `40.41 ± 1.20` | `95.57 ± 1.80` | `0.99 ± 0.10` | `137.12 ± 1.70` | `3,597.3 ± 87.8` | `4,981.8 ± 12.0` | `14,892.6 ± 93.2` | `15,715.7 ± 733.9` | `2,544.4 ± 148.6` | `93.41 ± 3.42` | `84.0 ± 0.0` |
| B | 5,000 | 5 | `CLUSTER_PARALLEL` | 5/5 ok | `38.88 ± 1.56` | `417.78 ± 14.05` | `0.75 ± 0.08` | `457.56 ± 12.90` | `3,603.3 ± 207.6` | `4,977.6 ± 4.1` | `14,869.8 ± 92.7` | **`7,202.0 ± 92.7`** | **`1,117.9 ± 21.0`** | **`56.17 ± 0.36`** | `83.4 ± 0.9` |
| C | 10,000 | 3 | `MONOLITHIC` | 3/3 ok | `78.06 ± 2.71` | `202.54 ± 4.55` | `1.29 ± 0.07` | `282.16 ± 4.16` | `3,883.9 ± 145.8` | `9,975.7 ± 12.7` | `29,708.7 ± 98.0` | `27,026.9 ± 1,469.6` | `4,310.6 ± 202.5` | `167.00 ± 5.77` | `167.0 ± 0.0` |
| C | 10,000 | 3 | `CLUSTER_PARALLEL` | 3/3 ok | `74.70 ± 1.63` | `830.39 ± 8.56` | `0.82 ± 0.10` | `906.19 ± 9.82` | `4,031.6 ± 49.8` | `9,970.3 ± 9.0` | `29,681.0 ± 111.1` | **`11,927.7 ± 134.0`** | **`1,839.8 ± 19.9`** | **`101.20 ± 0.62`** | `162.3 ± 0.6` |
| D | 50,000 | 1 | `MONOLITHIC` | 1/1 ok | `377.62` | `4,584.49` | `5.26` | `4,970.21` | `9,568.0` | `46,994` | `138,312` | `76,091.0` | `11,904.9` | `571.75` | `834` |
| D | 50,000 | 1 | `CLUSTER_PARALLEL` | 1/1 ok | `369.72` | `4,315.59` | `4.18` | **`4,692.16`** | **`3,723.1`** | **`49,803`** | **`148,848`** | **`42,288.9`** | **`6,371.3`** | **`431.57`** | **`813`** |

*(Note: `Peak Heap` is simultaneous JVM heap sampled every 100 ms via `MemoryMXBean.getHeapMemoryUsage().getUsed()`. `runs.csv` also records `pool_peak_heap_mib`, the upper-bound sum of G1GC per-pool peaks.)*

### 5.2 Paired Per-Seed Differences (`CLUSTER_PARALLEL − MONOLITHIC`, `MEASURED`)

Negative values for distance, CO2, cost, vehicles, runtime, and peak heap indicate `CLUSTER_PARALLEL` is lower (better); positive values for served orders / delivered demand indicate `CLUSTER_PARALLEL` served more.

| Stage (`N`, seeds) | `Δ Served Orders` | `Δ Delivered Demand` | `Δ Distance (km)` | `Δ CO2 (kg)` | `Δ Cost (M VND)` | `Δ Vehicles Used` | `Δ Total Time (s)` | `Δ Peak Heap (MiB)` |
|---|---|---|---|---|---|---|---|---|
| **A** (`2,000`, `n=5`) | `−5.00 ± 4.00` (`−0.25%`)<br>*(s1:−3, s2:−9, s3:+1, s4:−7, s5:−7)* | `−22.00 ± 16.31` (`−0.37%`) | **`−2,632.88 ± 395.46`** (`−40.88% ± 3.75%`) | **`−478.68 ± 69.71`** (`−45.14% ± 2.47%`) | **`−12.07 ± 1.76`** (`−31.51% ± 2.94%`) | `−1.20 ± 0.84` | `+118.96 ± 13.07` (`+155.5%`) | `−151.7 ± 115.9` (`−3.9%`) |
| **B** (`5,000`, `n=5`) | `−4.20 ± 7.98` (`−0.08%`)<br>*(s1:+1, s2:+2, s3:−7, s4:−17, s5:0)* | `−22.80 ± 35.67` (`−0.15%`) | **`−8,513.73 ± 702.14`** (`−54.10% ± 1.96%`) | **`−1,426.54 ± 164.31`** (`−55.91% ± 3.34%`) | **`−37.24 ± 3.54`** (`−39.80% ± 2.36%`) | `−0.60 ± 0.89` | `+320.43 ± 12.22` (`+233.7%`) | `+6.0 ± 244.7` (`+0.2%`) |
| **C** (`10,000`, `n=3`) | `−5.33 ± 3.79` (`−0.05%`)<br>*(s1:−1, s2:−8, s3:−7)* | `−27.67 ± 13.05` (`−0.09%`) | **`−15,099.26 ± 1,342.71`** (`−55.80% ± 2.00%`) | **`−2,470.74 ± 184.44`** (`−57.27% ± 1.58%`) | **`−65.80 ± 5.15`** (`−39.36% ± 1.75%`) | `−4.67 ± 0.58` | `+624.04 ± 10.88` (`+221.2%`) | `+147.7 ± 194.7` (`+3.9%`) |
| **D** (`50,000`, `n=1`) | **`+2,809`** (`+5.98%`) | **`+10,536`** (`+7.62%`) | **`−33,802.08`** (`−44.42%`) | **`−5,533.59`** (`−46.48%`) | **`−140.17`** (`−24.52%`) | **`−21`** | **`−278.05`** (`−5.59%`) | **`−5,844.9`** (`−61.09%`) |

*(Stage C ran 3 seeds because Stage B `MONOLITHIC` averaged `2.29 min << 30 min`. Stage D ran both modes because Stage C `MONOLITHIC` averaged `4.70 min < 1 h`.)*

### 5.3 Exact Service-Parity Sub-Cases (`VERIFIED`)
On seeds where both modes delivered **identical or higher** demand and orders (`A:s3`, `B:s1`, `B:s2`, `B:s5`, `D:s1`), `CLUSTER_PARALLEL` still cut distance by `37.2%–55.2%`, CO2 by `41.7%–57.7%`, and cost by `24.5%–41.1%`, proving the quality gain is genuine routing optimization (more search iterations per order + no sentinel noise corruption), not unserved-order shedding.

### 5.4 Stage D (`N = 50,000`) Detailed Breakdown & Recommended `-Xmx`

| Phase (`N = 50,000`, seed 1, `-Xms4g -Xmx10g`) | `CLUSTER_PARALLEL` | `MONOLITHIC` | Notes |
|---|---:|---:|---|
| Cluster-first (K-means + merge + vehicle quota) | `2.21 s` (`0.05%`) | `2.18 s` (`0.04%`) | `334` clusters, `834` vehicles (`KMeans` hit 100-iter cap) |
| Distance matrix (`CH_MANY_TO_MANY`, 11 threads) | `369.72 s` (`7.88%`) | `377.62 s` (`7.60%`) | `7,968,414` computed pairs (`21,103 route/s`, `7.4–7.6 ms/loc`), `128.3 MB` BLOCK storage (`311×` smaller than `37.26 GiB` dense), `0` failed |
| Solve (`maxIterations = 2,000`) | **`4,315.59 s` (`91.97%`)** | `4,584.49 s` (`92.24%`) | `CLUSTER_PARALLEL`: `334` clusters × `2,000` iter (`12.92 s/cluster` wall on 11 threads). `MONOLITHIC`: `233.6 s` `JobNeighborhoodsOptimized` (`5 GB` array) + `106.0 s` construction (left `47,728` unassigned!) + `4,244.7 s` iterations (still ended with `3,006` unassigned) |
| Leg geometry (D3 parallel, 11 threads) | **`4.18 s` (`0.09%`)** | `5.26 s` (`0.11%`) | `~50,600` legs across `813`/`834` routes |
| Post-processing total (incl. leg geometry, metrics, extraction, diagnostics) | `4.61 s` (`0.10%`) | `5.89 s` (`0.12%`) | |
| **Total wall-clock time** | **`4,692.16 s` (`78.20 min`)** | `4,970.21 s` (`82.84 min`) | Both finished under the `7,200 s` cap (`capHit=false`) |
| **Simultaneous peak heap (100 ms sampler)** | **`3,723.1 MiB` (`3.64 GiB`)** | `9,568.0 MiB` (`9.34 GiB`) | `CLUSTER_PARALLEL` stays flat across `N = 2k..50k` (`3.6–4.0 GiB`) |
| **G1GC pool-sum peak heap (upper bound)** | `4,875.6 MiB` (`4.76 GiB`) | `10,649.9 MiB` (`10.40 GiB`) | |

- **Scaling law (`VERIFIED` across `N = 2k, 5k, 10k, 50k`):**
  - `CLUSTER_PARALLEL` solve wall-time per cluster is **strictly O(1) per cluster** (`O(N)` total): `12.64 s/cluster` (`N=2k`, `C=14`) → `12.29 s/cluster` (`N=5k`, `C=34`) → `12.44 s/cluster` (`N=10k`, `C=67`) → `12.92 s/cluster` (`N=50k`, `C=334`).
  - `MONOLITHIC` shows super-linear blowup between `10k` and `50k` (`solve`: `202.5 s` → `4,584.5 s` = **`22.6×`** for `5×` orders, peak heap `3.88 GiB` → `9.57 GiB`) due to `JobNeighborhoodsOptimized` `O(N^2)` memory/time and `RegretInsertionFast` construction collapse.
- **Recommended `-Xmx` for 50,000-order `CLUSTER_PARALLEL` production jobs:**
  - **Minimum:** `-Xmx6g` (measured simultaneous peak `3.64 GiB`, pool-sum upper bound `4.76 GiB` including `~1.5 GiB` Vietnam GraphHopper RAM_STORE + `128 MB` BLOCK matrix + 11 concurrent 150-order cluster solvers).
  - **Recommended:** **`-Xms4g -Xmx8g`** on a 16 GB host (gives >2× headroom over simultaneous peak heap for concurrent HTTP/Pareto/GC spikes without starving OS page cache). *(If `MONOLITHIC` were ever enabled at 50k, it would require `-Xmx12g+` and still suffer severe quality collapse.)*
- **Extrapolation (separate from measured values, Protocol §21):**
  - *Model:* Linear `CLUSTER_PARALLEL` scaling (`7.4 ms/loc` matrix + `12.9 s/cluster` solve at `S=150`, `maxIterations=2000`, 11 threads on i5-11400H).
  - *Prediction (`EXTRAPOLATION`, `NOT_VERIFIED`):* At `maxIterations = 500` (Entry `FAST` preset), a 50k job would take roughly `~6.2 min` matrix + `~18 min` solve ≈ **`~25 min`**; at `maxIterations = 1,000`, **`~42 min`** (assumes linear iteration cost with negligible per-cluster setup overhead).

---

## 6. Limitations

1. **Single synthetic generator & uniform geography:** Uniform random points in Hanoi `[20.80–21.25, 105.55–106.05]`, wide 12 h time windows, 4 depots, 2 vehicle types, no skills/LEZ rules. Real production distributions (skewed density, tight time windows, heterogeneous capacity/skills) are `NOT_VERIFIED`.
2. **Stage C (3 seeds) & Stage D (1 seed):** Variance across multiple seeds at `N = 50,000` is `NOT_VERIFIED` (~78 min per seed).
3. **Single machine class:** Windows 11 laptop (`i5-11400H` 6C/12T, 16 GB RAM); thermal throttling over 1+ hour runs can add ~5% variance.
4. **Wall-clock tradeoff at small N (`2k–10k`):** With `maxIterations = 2,000` per cluster, `CLUSTER_PARALLEL` performs `C × 2,000` total iterations (`14×–67×` more search work than `MONOLITHIC`), taking `2.5×–3.3×` longer wall time at `N = 2k–10k` in exchange for `31%–57%` lower distance/CO2/cost, then overtaking `MONOLITHIC` in both speed and quality by `N = 50,000`.
5. **Unassigned-job penalty unit mismatch in jsprit 1.8 (§3):** Left unmodified per `TASK.md`; produces the `0.05%–0.25%` served-order gap when compact clusters decline to open an unused vehicle.
6. **Entry API / DB / UI at 50k:** Out of scope per `request.md`; `AppConstant.MAX_ORDER_PAGE_SIZE = 25,000` remains a 2-page listing cap on Entry (§2.4).
7. **OSM-dependent `@SpringBootTest` benchmarks:** The 4 tests requiring `./.data/vietnam-251213.osm.pbf` inside the worktree errored on full `mvnw.cmd clean test` because the worktree has no `.osm.pbf` copy (Hard Rule 7).

---

## 7. Files Added and Modified

### Modified (`src/main` & properties)
- `GVRP_Engine_API/src/main/java/org/truong/gvrp_engine_api/service/OptimizationService.java` — Wired `ClusterParallelSolver` + `gvrp.solve.mode` (D1) for single-objective and Pareto paths, parallelized `fillLegGeometry` on the bounded pool (D3), replaced `O(N^2)` location stream lookup in `buildGreenVRP` with `O(1)` map lookup, and added `RunDiagnostics` phase timings while preserving backward-compatible constructors and `createAlgorithm` signature.
- `GVRP_Engine_API/src/main/java/org/truong/gvrp_engine_api/distance_matrix/DistanceMatrixService.java` — Switched `@Value` / `MatrixAlgorithm.parse` default from `PAIRWISE` to `CH_MANY_TO_MANY` (D2).
- `GVRP_Engine_API/src/main/resources/application.properties` — Updated `gvrp.limits.max-orders=50000` (D4), `gvrp.matrix.algorithm=CH_MANY_TO_MANY` (D2), and added `gvrp.solve.mode=CLUSTER_PARALLEL`, `gvrp.solve.cluster-parallelism=0` (D1).
- `GVRP_Entry_API/src/main/resources/application.properties` — Updated `gvrp.import.max-rows=50000` (D4).

### Added (`src/main`, `src/test`, and benchmark outputs)
- `GVRP_Engine_API/src/main/java/org/truong/gvrp_engine_api/service/ClusterParallelSolver.java` — Dedicated cluster-parallel VRP solver bean with bounded thread pool, `@PreDestroy` shutdown, explicit skill-preserving `Vehicle`/`Service` copying, shared `SolverDeadline`, aggregated `ProgressSnapshot`, deterministic cluster-ID merge, and `runAll` helper for D3.
- `GVRP_Engine_API/src/test/java/org/truong/gvrp_engine_api/service/ClusterParallelSolverTest.java` — 12 CI-safe unit tests covering D1, D3, and D4 50k limit checks.
- `GVRP_Engine_API/src/test/java/org/truong/gvrp_engine_api/bench/ScaleBench.java` — End-to-end synthetic benchmark harness invoking real `OptimizationService.optimize(request, handle)` on the Vietnam GraphHopper graph.
- `GVRP_Benchmark/results/scale-50k/2026-12-20T07-23-00Z/{runs.csv,env.txt,generator.md,REPORT.md}` — Raw benchmark data, environment snapshot, generator spec, and this report.

---

## 8. Commands Executed

All commands executed inside `E:\OR-tools java example\GVRP-Logistics_Optimize\.claude\worktrees\local-optimization-algorithms-61ca4f` (PowerShell 5.1, `JAVA_HOME=C:\Program Files\Java\jdk-21`):

1. Session brief: `node tools/session-brief.mjs`
2. Source verification of jsprit 1.8 (`Jsprit.java`, `VehicleRoutingProblem.java`, `JobNeighborhoodsOptimized.java`, `AvgServiceAndShipmentDistance.java`, `Service.java`, `VehicleImpl.java`, `AbstractVehicle.java`, `VehicleTypeImpl.java`) extracted via `jar.exe xf` into `...\scratchpad\jsprit-src-check`.
3. New unit tests: `Push-Location GVRP_Engine_API; .\mvnw.cmd -B test -Dtest=ClusterParallelSolverTest; Pop-Location` (`12/12` passed).
4. Whole Engine suite (no exclusions, clean build): `Push-Location GVRP_Engine_API; .\mvnw.cmd -B clean test; Pop-Location` (`212` run, `208` passed, `0` failures, `4` OSM-missing errors).
5. Entry limit tests: `Push-Location GVRP_Entry_API; .\mvnw.cmd -B test -Dtest=OrderImportLimitsTest,PaginationValidationApiTest; Pop-Location` (`8/8` passed).
6. Compile `ScaleBench` + Engine CI suite: `Push-Location GVRP_Engine_API; .\mvnw.cmd -B test-compile; .\mvnw.cmd -B test -Dsurefire.failIfNoSpecifiedTests=false -Dtest=!GvrpEngineApiApplicationTests,!KMeansClustererTest,!VehicleClusterAssignerTest,!BridgeCrossingWorstCaseTest,!CircuityFactorMeasurementTest,!GeoUtilsTest,!JspritConvergenceBenchmarkTest,!JspritPerformanceBenchmarkTest; Pop-Location` (`174/174` passed).
7. Benchmark Stages A–D (sequential, one JVM per run, writing incrementally to `GVRP_Benchmark\results\scale-50k\2026-12-20T07-23-00Z\runs.csv`):
   - Stage A (`N=2000`, seeds `1..5`, `CLUSTER_PARALLEL` & `MONOLITHIC`, `-Xms2g -Xmx6g`)
   - Stage B (`N=5000`, seeds `1..5`, `CLUSTER_PARALLEL` & `MONOLITHIC`, `-Xms2g -Xmx6g`)
   - Stage C (`N=10000`, seeds `1..3`, `CLUSTER_PARALLEL` & `MONOLITHIC`, `-Xms2g -Xmx6g`)
   - Stage D (`N=50000`, seed `1`, `CLUSTER_PARALLEL` then `MONOLITHIC`, `-Xms4g -Xmx10g`)
   ```powershell
   & "$env:JAVA_HOME\bin\java.exe" <heapFlags> -cp $cp org.truong.gvrp_engine_api.bench.ScaleBench `
     --stage <A|B|C|D> --n <N> --seed <seed> --mode <CLUSTER_PARALLEL|MONOLITHIC> `
     --max-iter 2000 --runtime-cap-sec 7200 `
     --out GVRP_Benchmark\results\scale-50k\2026-12-20T07-23-00Z `
     --osm 'E:\OR-tools java example\GVRP-Logistics_Optimize\GVRP_Engine_API\.data\vietnam-251213.osm.pbf' `
     --graph 'C:\Users\ACER\AppData\Local\Temp\claude\s\129131206038\scratchpad\gh-graph-copy'
   ```
8. Independent statistics recomputation from `runs.csv` via PowerShell `Import-Csv`, secret check (`node tools/check-secrets.mjs`), and git boundary checks (`git status --short`, `git diff --stat`).
