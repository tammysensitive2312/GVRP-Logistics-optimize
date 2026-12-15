# OR-Tools Solomon VRPTW Runner (`ortools-runner`)

Standalone Java 21 Maven project providing an independent OR-Tools (`com.google.ortools:ortools-java:9.12.4544`) baseline (`ORT_M0`) and exact load-dependent emission solver (`ORT_M1`) on Solomon VRPTW instances.

## 1. Mathematical Formulation (`ORT_M0` & `ORT_M1`)

The problem mapping matches `GVRP_Engine_API/.../experiment/LoadEmissionExperiment.java` and `gvrp_eval`:

- **Planar coordinates & travel times:** 1 benchmark unit = 1 km (`1000 m` Euclidean, untruncated double legs in emitted route JSONs); travel time = Euclidean distance (`1` benchmark time unit = `1 s`).
- **Windows, service, fleet:** Customer time windows (`STRICT`) and service times as in the Solomon file; depot due date = vehicle shift end; **finite** fleet equal to the instance vehicle count; homogeneous `xe tai 5 tan` (`e_ref = 350.0 g/km`, `P = 150,000 VND/t`, fixed/time cost = `0`).
- **Mandatory customers:** No disjunctions are added; every customer must be served.
- **Exact `q * A` identity in OR-Tools (`ORT_M1`):**
  For a delivery-only route leaving the depot with all deliveries:
  $$E_r = \frac{e_{\text{empty}} D_r}{1000} + \frac{s}{1000} \sum_k q_k A_k$$
  where $e_{\text{empty}} = (1 - \delta) e_{\text{ref}}$, $s = 2 \delta e_{\text{ref}} / Q$ (g/km per demand unit), $D_r$ is route distance (m), and $A_k$ is the distance-dimension cumul at customer $k$ (m). In OR-Tools, this is expressed **exactly without custom search code** by:
  1. Setting arc cost to $\mathrm{round}(K \cdot e_{\text{empty}}) \cdot \hat{d}_{ij}$, where $\hat{d}_{ij}$ is integer metres.
  2. Adding a zero-slack `"Distance"` dimension (`fix_start_cumul_to_zero = true`) with transit $\hat{d}_{ij}$.
  3. Calling `RoutingDimension.setCumulVarSoftUpperBound(index, 0, round(K * s * q_k))` at every customer $k$.

## 2. Integer Scaling, Exact-Double Feasibility, and Overflow Bounds

### 2.1 Integer Scaling (`S = 1000`, `K = 20`)

- **Distance & time scale `S = 1000`** per benchmark unit (metres and milliseconds):
  - Distance transit: $\hat{d}_{ij} = \mathrm{round}(1000 \cdot d_{ij})$ (`0` on diagonal).
  - Travel-time transit: $\hat{\tau}_{ij} = \lceil 1000 \cdot t_{ij} \rceil$ (`ceil`, `0` on diagonal).
  - Service times and time windows: exact integer seconds $\times 1000$.
- **Exact-double feasibility guarantee:** Since $\hat{\tau}_{ij} \ge 1000 \cdot t_{ij}$ for every arc and service/window endpoints are exact multiples of $1000$, by induction along any route, integer arrival $\hat{a}_k \ge 1000 \cdot a_k$ and integer service-start $\hat{b}_k \ge 1000 \cdot b_k$. Therefore any route satisfying $\hat{b}_k \le 1000 \cdot \text{due}_k$ and $\hat{a}_{\text{depot}} \le 1000 \cdot \text{due}_0$ is **guaranteed feasible** under exact double-precision simulation in `gvrp_eval`.
- **Coefficient scale `K = 20` (deviation from `K = 1000` in the task draft):**
  - Empirical testing on `ortools-java:9.12.4544` showed that `RoutingModel` immediately returns `ROUTING_FAIL` whenever any single arc cost exceeds `Integer.MAX_VALUE` (`2,147,483,647`; succeeds at `2,147,480,000`, fails at `2,147,490,000`), even with `softUpperBound` and GLS disabled.
  - Across all 56 Solomon instances, `max_dist_m = 101,213 m`. With `K = 1000`, `round(1000 * 306.6) = 306,600`, giving single-arc costs up to `3.103e10` (~14.5x `INT32_MAX`), which failed on `C101`, `R201`, and `RC201`.
  - Setting `K = 20` (configurable via `--coeff-scale-k`) keeps `20 * 350 * (1 - delta)` an **exact integer** for all 3-decimal DESNZ deltas (`6531, 6132, 5621, 5278`), caps single-arc cost at `7,000 * 101,213 = 708,491,000` (`33.0%` of `INT32_MAX` at `delta = 0`; `28.9%` at `delta = 0.124`), and keeps total `int64` objective at `~10^{10} - 10^{12} << Long.MAX_VALUE` (`9.22e18`). Both limits are checked explicitly before solving.

### 2.2 Objective-vs-`gvrp_eval` Rounding Bounds

Let $N$ be the number of customers (`100`), $R$ the number of non-empty routes, $\hat{D} = \sum \hat{d}_{ij}$ total integer metres, and $\hat{A}_k$ integer arrival distance at customer $k$.

- **`ORT_M0`:** Each of the $N + R$ traversed legs has $|\hat{d}_{ij} - d_{ij}| \le 0.5\text{ m}$, so:
  $$\left|\frac{\text{obj}_{\text{ORT\_M0}}}{S} - D_{\text{eval,km}}\right| \le \frac{0.5(N + R)}{1000}\text{ km}$$
  (at most `0.055 - 0.0625 km` for $N=100, R \le 25$).

- **`ORT_M1`:** Let $c_{\text{arc}} = \mathrm{round}(K e_{\text{empty}})$ and $c_k = \mathrm{round}(K s q_k)$, with $|\frac{c_{\text{arc}}}{K} - e_{\text{empty}}| \le \frac{0.5}{K}$ and $|\frac{c_k}{K} - s q_k| \le \frac{0.5}{K}$. Expanding exact-double `EM1` in closed form against $\text{obj}_{\text{ORT\_M1}} / (K \cdot 10^6)$ gives the tight per-solution bound (in kg CO2):
  $$\left|\frac{\text{obj}_{\text{ORT\_M1}}}{K \cdot 10^6} - E_{\text{eval,kg}}\right| \le \frac{1}{10^6}\left[0.5(N e_{\text{full}} + R e_{\text{empty}}) + \frac{0.5}{K}\left(\hat{D} + \sum_{k=1}^{N} \hat{A}_k\right)\right]$$
  and replacing $\sum_k \hat{A}_k \le N \hat{D}$ gives a route-sequence-free conservative bound. At $K = 20, \delta = 0.124$, the tight bound is `~0.14 - 0.28 kg` (`< 0.08%`).

## 3. Build & Run Commands (Offline)

### Build offline

```powershell
Set-Location GVRP_Benchmark\ortools-runner
.\mvnw.cmd -o -q package
```

Produces `target\ortools-runner-0.1.0.jar` and runtime dependencies in `target\lib\`.

### Run smoke test (`C101`, `R201`, `RC201`, 10 s limit)

From repository root (use `%JAVA_HOME%\bin\java.exe`, JDK 21):

```powershell
& "$env:JAVA_HOME\bin\java.exe" `
  -cp "GVRP_Benchmark\ortools-runner\target\ortools-runner-0.1.0.jar;GVRP_Benchmark\ortools-runner\target\lib\*" `
  org.truong.gvrp.benchmark.SolomonOrToolsRunner `
  --instances "GVRP_Benchmark/datasets/solomon/raw/instances/C101.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R201.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC201.txt" `
  --arms ORT_M0,ORT_M1 --delta 0.124 --time-limit-s 10 `
  --out GVRP_Benchmark/ortools-runner/target/smoke-test
```

### Run full 56-instance batch (`run_ortools.ps1`)

```powershell
.\GVRP_Benchmark\ortools-runner\run_ortools.ps1 -TimeLimitS 30 -OutDir GVRP_Benchmark\ortools-runner\target\ortools-30s
```

Optional first-solution override (default `PATH_CHEAPEST_ARC`):
- `SolomonOrToolsRunner` accepts `--first-solution <STRATEGY>` (e.g. `PATH_CHEAPEST_ARC`, `PARALLEL_CHEAPEST_INSERTION`, `LOCAL_CHEAPEST_INSERTION`, `SAVINGS`, etc.).
- `run_ortools.ps1` accepts `-FirstSolution <STRATEGY>` and `-WarmStartDir <dir1,dir2,...>`.
- Every CSV row records `first_solution` (plus `warm_start_from` and `ws_objective` as the last two columns), and every route JSON records `meta.first_solution` (and `meta.warm_start_from` / `meta.ws_objective` for `ORT_M1_WS`).

### Warm-Started `ORT_M1_WS` & Equal-Budget Control `ORT_M0_WS` (Phase 4B-3 / 4B-4)

**Why `ORT_M1_WS` and `ORT_M0_WS` exist:** On the full 60 s cold-start batch (49 `PATH_CHEAPEST_ARC` pairs; and all 56 pairs including the 7 fallback instances), `ORT_M1` optimizes the exact EM1 formulation (objective vs `gvrp_eval` within the rounding bound on every run), yet its average EM1 CO2 is slightly higher than `ORT_M0` (`+0.247%` across the 49 `PATH_CHEAPEST_ARC` pairs: 18 better / 18 worse / 13 equal, `R2 +0.33%`, `RC2 +0.82%`; `+0.214%` across all 56 pairs) even though CO2/km (`dLoadIntensity`) is lower (`-0.395%`). Because every `ORT_M0` solution is feasible for `ORT_M1`, a higher `ORT_M1` objective reflects under-convergence of cold-start M1 search in 60 s: `PATH_CHEAPEST_ARC` builds the initial route set from `e_empty` arc costs only, and soft cumul penalties are not arc costs so GLS arc penalties guide the search less effectively.

Warm-starting `ORT_M1_WS` from `ORT_M0` routes gives `ORT_M1_WS` 60 s + 60 s = 120 s total search budget, compared to 60 s for `ORT_M0`. To isolate the M1 objective from the extra 60 s of GLS search, `ORT_M0_WS` runs the exact same warm-start and 60 s GLS budget under the M0 (distance) objective; `ORT_M1_WS` vs `ORT_M0_WS` is therefore the **primary** equal-budget OR-Tools comparison.

**How `ORT_M1_WS` and `ORT_M0_WS` work:**
1. `ORT_M1_WS` builds the exact same M1 model as `ORT_M1` (`cArc` + `"Distance"` dimension soft upper bounds); `ORT_M0_WS` builds the exact same M0 model as `ORT_M0` (integer metre arc costs only).
2. Both search `--warm-start-dir` (one or more directories, checking `<dir>/routes/<inst>_ORT_M0_delta<tag>.json` then `<dir>/<inst>_ORT_M0_delta<tag>.json`) and select the first **complete** `ORT_M0` route set (skipping unsolved `ROUTING_FAIL_TIMEOUT` files such as the 7 tight-window files in `target/batch60/all/routes/`).
3. Both load the route set with `routing.readAssignmentFromRoutes(routeIndices, true)`, verify `wsAssignment.objectiveValue()` equals the independently recomputed integer objective on those routes (`M1` scaled CO2 units for `ORT_M1_WS`, integer metres for `ORT_M0_WS`), and solve with `routing.solveFromAssignmentWithParameters(wsAssignment, searchParams)` (GLS, single thread, `--time-limit-s`).
4. **No silent fallback:** If no complete `ORT_M0` route file exists or `readAssignmentFromRoutes` returns `null`, both warm-start arms fail loudly (`WARM_START_MISSING` / `WARM_START_INCOMPLETE` / `WARM_START_NULL_ASSIGNMENT`, `ortools_objective = -1`, non-zero exit) and never fall back to a cold start.
5. **Monotonicity & rounding-bound guarantees:** Because GLS only accepts improving or equal-objective feasible states from the `ORT_M0` warm start $x_0$, $O(x_1) \le O(x_0)$ holds exactly in integer units (`ortools_objective <= ws_objective`) for both arms. In `gvrp_eval`:
   - For `ORT_M1_WS`: $E_{\text{eval}}(x_1) \le E_{\text{eval}}(x_0) + B_{\text{M1}}(x_0) + B_{\text{M1}}(x_1)$.
   - For `ORT_M0_WS`: $D_{\text{eval}}(x_1) \le D_{\text{eval}}(x_0) + B_{\text{M0}}(x_0) + B_{\text{M0}}(x_1)$, where $B_{\text{M0}}(x) = \frac{0.5(N + R)}{S}$ km.
   Both `SolomonOrToolsRunner` and `ortools_compare.py` assert these guarantees loudly.

Exact 4-shard `java` command lines for the supervisor to run all 56 instances for `ORT_M0_WS` at 60 s into `target/batch60_ws0/p1..p4` (matching the `target/batch60_ws/p1..p4` instance groups and warm-starting from `target/batch60/all,target/batch60_fallback/p1,target/batch60_fallback/p2`):

```powershell
# Shard p1 (14 instances: C101-C109, C201-C205)
& "$env:JAVA_HOME\bin\java.exe" -cp "GVRP_Benchmark\ortools-runner\target\ortools-runner-0.1.0.jar;GVRP_Benchmark\ortools-runner\target\lib\*" org.truong.gvrp.benchmark.SolomonOrToolsRunner --instances "GVRP_Benchmark/datasets/solomon/raw/instances/C101.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C102.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C103.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C104.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C105.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C106.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C107.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C108.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C109.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C201.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C202.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C203.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C204.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C205.txt" --arms ORT_M0_WS --delta 0.124 --time-limit-s 60 --warm-start-dir "GVRP_Benchmark/ortools-runner/target/batch60/all,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p1,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p2" --out GVRP_Benchmark/ortools-runner/target/batch60_ws0/p1

# Shard p2 (14 instances: C206-C208, R101-R111)
& "$env:JAVA_HOME\bin\java.exe" -cp "GVRP_Benchmark\ortools-runner\target\ortools-runner-0.1.0.jar;GVRP_Benchmark\ortools-runner\target\lib\*" org.truong.gvrp.benchmark.SolomonOrToolsRunner --instances "GVRP_Benchmark/datasets/solomon/raw/instances/C206.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C207.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C208.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R101.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R102.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R103.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R104.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R105.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R106.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R107.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R108.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R109.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R110.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R111.txt" --arms ORT_M0_WS --delta 0.124 --time-limit-s 60 --warm-start-dir "GVRP_Benchmark/ortools-runner/target/batch60/all,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p1,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p2" --out GVRP_Benchmark/ortools-runner/target/batch60_ws0/p2

# Shard p3 (14 instances: R112, R201-R211, RC101-RC102)
& "$env:JAVA_HOME\bin\java.exe" -cp "GVRP_Benchmark\ortools-runner\target\ortools-runner-0.1.0.jar;GVRP_Benchmark\ortools-runner\target\lib\*" org.truong.gvrp.benchmark.SolomonOrToolsRunner --instances "GVRP_Benchmark/datasets/solomon/raw/instances/R112.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R201.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R202.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R203.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R204.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R205.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R206.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R207.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R208.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R209.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R210.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R211.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC101.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC102.txt" --arms ORT_M0_WS --delta 0.124 --time-limit-s 60 --warm-start-dir "GVRP_Benchmark/ortools-runner/target/batch60/all,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p1,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p2" --out GVRP_Benchmark/ortools-runner/target/batch60_ws0/p3

# Shard p4 (14 instances: RC103-RC108, RC201-RC208)
& "$env:JAVA_HOME\bin\java.exe" -cp "GVRP_Benchmark\ortools-runner\target\ortools-runner-0.1.0.jar;GVRP_Benchmark\ortools-runner\target\lib\*" org.truong.gvrp.benchmark.SolomonOrToolsRunner --instances "GVRP_Benchmark/datasets/solomon/raw/instances/RC103.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC104.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC105.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC106.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC107.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC108.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC201.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC202.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC203.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC204.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC205.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC206.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC207.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC208.txt" --arms ORT_M0_WS --delta 0.124 --time-limit-s 60 --warm-start-dir "GVRP_Benchmark/ortools-runner/target/batch60/all,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p1,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p2" --out GVRP_Benchmark/ortools-runner/target/batch60_ws0/p4
```

Existing `ORT_M1_WS` command (`run_ortools.ps1` or `java` directly):

```powershell
.\GVRP_Benchmark\ortools-runner\run_ortools.ps1 `
  -TimeLimitS 60 `
  -Arms ORT_M1_WS `
  -WarmStartDir GVRP_Benchmark\ortools-runner\target\batch60\all,GVRP_Benchmark\ortools-runner\target\batch60_fallback\p1,GVRP_Benchmark\ortools-runner\target\batch60_fallback\p2 `
  -OutDir GVRP_Benchmark\ortools-runner\target\batch60_ws `
  -SkipBuild
```

Or invoking `java` directly from repository root (after building with `mvnw.cmd -o -q package`):

```powershell
$allInstances = (Get-ChildItem GVRP_Benchmark\datasets\solomon\raw\instances\*.txt | Sort-Object Name | ForEach-Object { $_.FullName }) -join ","
& "$env:JAVA_HOME\bin\java.exe" `
  -cp "GVRP_Benchmark\ortools-runner\target\ortools-runner-0.1.0.jar;GVRP_Benchmark\ortools-runner\target\lib\*" `
  org.truong.gvrp.benchmark.SolomonOrToolsRunner `
  --instances $allInstances `
  --arms ORT_M1_WS --delta 0.124 --time-limit-s 60 `
  --warm-start-dir "GVRP_Benchmark/ortools-runner/target/batch60/all,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p1,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p2" `
  --out GVRP_Benchmark/ortools-runner/target/batch60_ws
```

### Tight-Window Fallback Rule (7 Instances)

Under finite fleet and mandatory customers (no disjunctions), `PATH_CHEAPEST_ARC` fails to find a first feasible solution within 60 s (`ROUTING_FAIL_TIMEOUT`) on 7 tight-window Solomon instances: `R101`, `R102`, `R103`, `R105`, `R106`, `RC101`, `RC105`.

1. **Fallback strategy:** `PARALLEL_CHEAPEST_INSERTION` solves all 7 instances (`14/14` runs across `ORT_M0` and `ORT_M1`) to `ROUTING_SUCCESS` with `100/100` served and `feasible = True` in `gvrp_eval` (verified at `time_limit_s = 5`).
2. **Paired parity rule:** Both arms (`ORT_M0` and `ORT_M1`) of an instance **must** use the same `first_solution` strategy. The strategy is recorded per row in `results.csv` and in route-set `meta.first_solution`.
3. **Multi-directory analysis (`ortools_compare.py`):**
   - Pass one or more OR-Tools output directories; when `(instance, arm)` appears multiple times, `ortools_compare.py` prefers feasible and complete (`unserved == 0`) rows and keeps both arms of a pair on the same strategy (preferring `PATH_CHEAPEST_ARC` when both arms succeed with it, otherwise a common complete fallback strategy).
   - If the selected `ORT_M0` and `ORT_M1` runs for an instance used different strategies, `ortools_compare.py` flags the pair loudly (`WARNING: STRATEGY MISMATCH ...`) and excludes it from paired statistics and 4-way tables. It also reports how many included pairs used the fallback.

Exact command for the supervisor to rerun the 7 instances at 60 s into `target/batch60_fallback`:

```powershell
.\GVRP_Benchmark\ortools-runner\run_ortools.ps1 -TimeLimitS 60 -FirstSolution PARALLEL_CHEAPEST_INSERTION -Instances R101,R102,R103,R105,R106,RC101,RC105 -OutDir GVRP_Benchmark\ortools-runner\target\batch60_fallback -SkipBuild
```

Or invoking `java` directly from repository root:

```powershell
& "$env:JAVA_HOME\bin\java.exe" `
  -cp "GVRP_Benchmark\ortools-runner\target\ortools-runner-0.1.0.jar;GVRP_Benchmark\ortools-runner\target\lib\*" `
  org.truong.gvrp.benchmark.SolomonOrToolsRunner `
  --instances "GVRP_Benchmark/datasets/solomon/raw/instances/R101.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R102.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R103.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R105.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R106.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC101.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC105.txt" `
  --arms ORT_M0,ORT_M1 --delta 0.124 --time-limit-s 60 --first-solution PARALLEL_CHEAPEST_INSERTION `
  --out GVRP_Benchmark/ortools-runner/target/batch60_fallback
```

### Independent verification and 4-way comparison (`ortools_compare.py`)

```powershell
python `
  GVRP_Benchmark/results/load-emission-2026-12-15/ortools_compare.py `
  GVRP_Benchmark/ortools-runner/target/batch60/all `
  GVRP_Benchmark/ortools-runner/target/batch60_fallback/p1 `
  GVRP_Benchmark/ortools-runner/target/batch60_fallback/p2 `
  GVRP_Benchmark/ortools-runner/target/batch60_ws/p1 `
  GVRP_Benchmark/ortools-runner/target/batch60_ws/p2 `
  GVRP_Benchmark/ortools-runner/target/batch60_ws/p3 `
  GVRP_Benchmark/ortools-runner/target/batch60_ws/p4 `
  GVRP_Benchmark/ortools-runner/target/batch60_ws0/p1 `
  GVRP_Benchmark/ortools-runner/target/batch60_ws0/p2 `
  GVRP_Benchmark/ortools-runner/target/batch60_ws0/p3 `
  GVRP_Benchmark/ortools-runner/target/batch60_ws0/p4
```

This checks every route set against `GVRP_Engine_API/target/exp/e1/bundles/` with `gvrp_eval`, verifies all rounding bounds and warm-start guarantees, computes the primary equal-budget comparison (`ORT_M1_WS` vs `ORT_M0_WS`) alongside `ORT_M1_WS` vs `ORT_M0`, `ORT_M0_WS` vs `ORT_M0`, `ORT_M1` vs `ORT_M0`, per-arm `ws_objective` improvement, and the multi-arm comparison against `jsprit` (2k and 10k), and writes `ortools_summary.json`, `ortools_summary.md`, and `fig5_ortools.{png,pdf}`.

## 4. Smoke-Test Verification Results (`delta = 0.124`, `time_limit_s = 10`, `K = 20`)

All 6 runs returned `ROUTING_SUCCESS`, `100/100` served, `feasible = True` in `gvrp_eval`, `max_rel_diff = 1.311e-12` (`<< 1e-6`), and passed both exact integer objective self-check and rounding bounds:

| Instance | Arm | Routes | Dist (km) | EM1 CO2 (kg) | Scaled Obj | Abs Diff vs Eval | Tight Bound | Wall (s) |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| `C101` | `ORT_M0` | 10 | 828.9369 | 284.7886 | 828.937000 km | 0.000133 km | 0.055000 km | 10.011 |
| `C101` | `ORT_M1` | 10 | 828.9369 | 284.7886 | 284.814740 kg | 0.026091 kg | 0.138571 kg | 10.000 |
| `R201` | `ORT_M0` | 7 | 1160.9205 | 366.6041 | 1160.920000 km | 0.000528 km | 0.053500 km | 10.000 |
| `R201` | `ORT_M1` | 8 | 1180.3483 | 371.8544 | 371.841857 kg | 0.012529 kg | 0.259357 kg | 10.001 |
| `RC201` | `ORT_M0` | 9 | 1290.1676 | 409.0342 | 1290.167000 km | 0.000643 km | 0.054500 km | 10.000 |
| `RC201` | `ORT_M1` | 8 | 1299.0042 | 411.4911 | 411.467239 kg | 0.023851 kg | 0.273524 kg | 10.001 |

## 5. Warm-Start Smoke-Test Results (`R201`, `RC207`, `delta = 0.124`, `time_limit_s = 20`, `K = 20`)

Warm-started from the 60 s `ORT_M0` routes in `target/batch60/all/routes/`:

| Instance | `ORT_M0` Dist / EM1 | Cold `ORT_M1` (60 s) EM1 | `ORT_M0_WS` `ws_objective` (int / km) | Final `ORT_M0_WS` (int / km) | `ORT_M0_WS` Dist / EM1 (20 s) | `ORT_M1_WS` `ws_objective` (int / kg) | Final `ORT_M1_WS` (int / kg) | `ORT_M1_WS` Dist / EM1 (20 s smoke) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| `R201` | 1158.5133 km / 365.4922 kg | 371.8544 kg | `1158514` / 1158.514 km | `1147806` / 1147.806 km | 1147.8038 km / 361.2084 kg | `7309707140` / 365.485357 kg | `7282281752` / 364.114088 kg | 1156.4812 km / 364.1243 kg |
| `RC207` | 983.2209 km / 317.5703 kg | 329.9340 kg | `983223` / 983.223 km | `970853` / 970.853 km | 970.8534 km / 313.5960 kg | `6350927447` / 317.546372 kg | `6344288403` / 317.214420 kg | 991.3994 km / 317.2441 kg |
