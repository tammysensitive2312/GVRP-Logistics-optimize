# Load-Dependent Emission Experiment (`load-emission-2026-12-15`)

## 1. Research Question and Hypotheses

**Question:** Under an identical finite homogeneous fleet, equal 100% service parity, and independent evaluation using the linear load-dependent emission model (`EM1-load-linear-v1`), does optimizing with the load-dependent emission core (`M1`) reduce CO2 emissions compared with the distance-based baseline (`M0`), how does the effect scale with the load-asymmetry parameter $\delta$, and what money-versus-carbon trade-off arises under a joint objective $C_{\text{money}} + \lambda \cdot P \cdot E$?

**Hypotheses:**
- **H1 (Primary E1):** Replacing `M0` with `M1` ($\delta = 0.124$) reduces independently evaluated `EM1` CO2 across Solomon VRPTW instances at 100% service parity, with larger relative reductions on looser-time-window / longer-route instances (`2`-series) than on tight-time-window instances (`1`-series).
- **H2 (Sensitivity E1s):** Load-dependent emission savings (especially pure load-ordering emission intensity $\Delta(\mathrm{CO}_2/\mathrm{km})$) grow monotonically in magnitude as $\delta$ increases over $\{0.067, 0.124, 0.197, 0.246\}$.
- **H3 (Trade-off E2):** Under $C_{\text{money}} + \lambda \cdot P \cdot E$ ($c_{\mathrm{km}} = 5000\text{ VND/km}$), increasing $\lambda \in \{1, 10, 30, 100, 300, 1000\}$ leaves `M0_MIX` invariant up to solver stochasticity (both terms proportional to distance), while `M1_MIX` progressively trades small distance/money increases for lower `EM1` CO2 once $\lambda$ scales the load-emission term near or above $c_{\mathrm{km}}$.

---

## 2. Protocol

- **Instances:**
  - `E1`: all 56 classic Solomon VRPTW instances (`C1` 9, `C2` 8, `R1` 12, `R2` 11, `RC1` 8, `RC2` 8; 100 orders each) from `GVRP_Benchmark/datasets/solomon/raw/instances/`.
  - `E1s` and `E2`: 12-instance subset (`C101`, `C105`, `C201`, `C205`, `R101`, `R105`, `R201`, `R205`, `RC101`, `RC105`, `RC201`, `RC205`).
- **Coordinate & Time Mapping:** 1 benchmark distance unit = 1 km (`1000.0 * Euclidean` metres, double precision, untruncated); travel time = Euclidean distance (1 benchmark time unit = 1 s); service time and customer time windows (`STRICT`) as given; depot due date = vehicle shift end; finite fleet equal to the instance vehicle count; capacity and integer demands as given.
- **Vehicle Parameters (Homogeneous Fleet):** `xe tai 5 tan` (`gvrp_db` `vehicle_type.id = 9003`, `GVRP_Benchmark/datasets/vn6183/DATASET.md`, `docs/research/LITERATURE.md` §5.3):
  - $e_{\text{ref}} = 350.0\text{ g CO}_2/\text{km}$ (anchored as 50%-laden)
  - $c_{\mathrm{km}} = 5000.0\text{ VND/km}$ (in `MIX` arms; $0$ in `CO2` arms), fixed cost $= 0$, time cost $= 0$
  - Carbon price $P = 150{,}000\text{ VND/t CO}_2$
  - Primary $\delta = 0.124$ (`DESNZ 2025 v1` `Rigid >7.5-17t`, exact $0.1237$); sensitivity $\delta \in \{0.067, 0.197, 0.246\}$ (`Van` midpoint, `Artic <=33t`, `Artic >33t`).
- **Solver & Budget:** `jsprit` 1.8 (`FAST_REGRET`, `REGRET_INSERTION` construction, `THREADS = 1`), `iterations = 2000`, `seeds = 1..5`, using `LoadAwareSolutionCostCalculator` for every arm ($\kappa = 0$ for `M0` arms, $\kappa > 0$ for `M1` arms).
- **Arms:**
  - `M0_CO2`, `M1_CO2`: CO2-only ($c_{\mathrm{km}} = 0, \lambda = 1$).
  - `M0_MIX_l<x>`, `M1_MIX_l<x>`: $c_{\mathrm{km}} = 5000\text{ VND/km}$, $\lambda \in \{1, 10, 30, 100, 300, 1000\}$.
- **Unassigned-Job Penalty Rule:** `armPenaltyBase = 2 * maxDistMeters * maxCostPerMeter`, where `maxCostPerMeter = c_km/1000 + lambda * P * e_full / 1e9`, identical between `M0` and `M1` of the same $(c_{\mathrm{km}}, \lambda)$ (`LoadEmissionExperiment.java:158-165`).
- **Independent Evaluation:** Every route set (560 in `e1`, 360 in `e1s`, 720 in `e2`; 1,640 total) is independently re-evaluated in-process with `gvrp_eval` (`EM1-load-linear-v1`) against its frozen instance bundle (`GVRP_Engine_API/target/exp/{e1,e1s,e2}/bundles/`).

---

## 3. How to Reproduce

### 3.1 Java Solver Runs (already executed by supervisor; produces `GVRP_Engine_API/target/exp/{e1,e1s,e2}`)

From `GVRP_Engine_API/` (after `.\mvnw.cmd -q dependency:build-classpath "-Dmdep.outputFile=target/cp.txt"` and `.\mvnw.cmd -q test-compile`):

```powershell
# E1 (56 Solomon instances, delta 0.124)
java -cp <cp> org.truong.gvrp_engine_api.experiment.LoadEmissionExperiment `
  --instances <56 Solomon paths> --arms M0_CO2,M1_CO2 --seeds 1..5 --iterations 2000 `
  --delta 0.124 --out target/exp/e1

# E1s (12 instances, sensitivity deltas)
java -cp <cp> org.truong.gvrp_engine_api.experiment.LoadEmissionExperiment `
  --instances <12 paths> --arms M0_CO2,M1_CO2 --seeds 1..5 --iterations 2000 `
  --delta 0.067,0.197,0.246 --out target/exp/e1s

# E2 (12 instances, MIX lambda grid, delta 0.124)
java -cp <cp> org.truong.gvrp_engine_api.experiment.LoadEmissionExperiment `
  --instances <12 paths> --arms MIX --seeds 1..5 --iterations 2000 `
  --delta 0.124 --out target/exp/e2
```

### 3.2 Independent Python Re-Evaluation, Analysis, and Figures

From the repository root:

```powershell
python GVRP_Benchmark/results/load-emission-2026-12-15/analyze.py
```

---

## 4. Files in This Directory

| File | Description |
|---|---|
| `e1_results.csv`, `e1s_results.csv`, `e2_results.csv` | Raw Java experiment CSVs copied from `GVRP_Engine_API/target/exp/` (route sets and bundles remain in `target/exp/`). |
| `analyze.py` | Deterministic re-evaluation (`gvrp_eval`), statistical analysis, and figure generator (`stdlib` + `numpy` + `matplotlib`). |
| `summary.json` | Machine-readable record of all verification checks, E0 anchor, E1, sensitivity, and E2 statistics. |
| `summary.md` | Human-readable summary tables generated by `analyze.py`. |
| `fig1_e1_dco2_by_class.{png,pdf}` | Boxplot + strip plot of E1 per-instance mean $\Delta \mathrm{CO}_2$ (%) across Solomon classes. |
| `fig2_sensitivity_delta.{png,pdf}` | Mean $\Delta \mathrm{CO}_2$ (%) and load-intensity change vs $\delta$ with 95% $t$-CIs ($n=12$). |
| `fig3_e2_tradeoff.{png,pdf}` | Money cost vs EM1 CO2 across $\lambda \in \{1..1000\}$ by Solomon class. |
| `fig4_e1_ddistance_vs_dco2.{png,pdf}` | $\Delta \mathrm{Distance}$ (%) vs $\Delta \mathrm{CO}_2$ (%) scatter across all 56 instances. |
| `README.md` | This experiment protocol and reproduction guide. |

---

## 5. Limitations

1. **Indicative runtime only:** `e1`, `e1s`, and `e2` were run as three concurrent processes, so `runtime_s` is confounded by CPU contention.
2. **2,000-iteration convergence noise on loose-window instances:** At 2,000 iterations, `jsprit` has non-zero seed-to-seed variance on `C2` (`C207`, `C204`), `R2`, and `RC2` (up to `7.86%` CV on `C207` under `M0_CO2`), causing `M1_CO2` to occasionally find shorter routes than `M0_CO2` (`dDistance < 0`) even though `M0_CO2` minimizes distance alone. Separating `dCO2` into `dDistance` and `dLoadIntensity` plus reporting `best_of_5_seeds` is essential.
3. **`jsprit` internal noise scaling in `M0_CO2` and `E2`:** `Jsprit.java:440-462,495-500` scales `InsertionNoiseMaker` and `RuinWorst` noise using raw `maxCosts` (metres from `AvgServiceAndShipmentDistance`), not VND cost units. This affects convergence behavior between low-scale `CO2` arms (`0.0525 VND/m`) and `MIX` arms (`5.05–57.5 VND/m`), and explains why `M0_MIX` varies across $\lambda$ on 8/12 instances despite distance proportionality.
4. **Synthetic planar benchmark mapping:** Solomon coordinates are planar Euclidean with `speed = 1` (`1 km / 1 s = 3600 km/h`, triggering expected `LEG_SPEED` sanity warnings in `gvrp_eval`), rather than real road-network GraphHopper matrices.
5. **Model scope:** Homogeneous 5t truck fleet (`id=9003`), delivery-only routes, and load-independent monetary fuel cost ($c_{\mathrm{km}}$).

## 6. Long-Search Check (supervisor addition)

`e1long_{c2,r2,rc2}_results.csv`: E1 re-run on all 27 Solomon 2-series instances with 10,000
iterations (same arms, delta 0.124, seeds 1..5), command as above with `--iterations 10000`.
`check_long_search.py` re-evaluates those route sets (and the matching 2,000-iteration E1 rows)
with `gvrp_eval` and writes `long_search.json`. Result: on loose-window instances M1 lowers EM1
CO2 by 0.42 % (95 % CI 0.20-0.65 %) and CO2 per km by 0.30 % (95 % CI 0.21-0.38 %); the larger
2,000-iteration differences were partly search noise (see EXP-LOAD-EMISSION section 6a).

---

## 7. OR-Tools Independent Solver Experiment (Phase 4B)

### 7.1 Files

| File / Path | Description |
|---|---|
| `GVRP_Benchmark/ortools-runner/` | Standalone Java 21 Maven project (`com.google.ortools:ortools-java:9.12.4544`, `SolomonOrToolsRunner.java`, `run_ortools.ps1`, `README.md`). |
| `ortools_compare.py` | Independent `gvrp_eval` re-evaluation, rounding-bound & monotonicity checks, paired statistics (`ORT_M1_WS` vs `ORT_M0_WS` primary), 4-way `jsprit` vs OR-Tools comparison, and figure generator. |
| `ortools_summary.json`, `ortools_summary.md` | Machine-readable and Markdown summaries across all 224 runs (56 Solomon instances × 4 arms). |
| `fig5_ortools.{png,pdf}` | Multi-arm Solomon comparison figure generated by `ortools_compare.py`. |

### 7.2 Four-Shard Instance Groups

For parallel 60 s execution across 4 processes, the 56 Solomon instances were partitioned into:
- `p1` (14): `C101 C102 C103 C104 C105 C106 C107 C108 C109 C201 C202 C203 C204 C205`
- `p2` (14): `C206 C207 C208 R101 R102 R103 R104 R105 R106 R107 R108 R109 R110 R111`
- `p3` (14): `R112 R201 R202 R203 R204 R205 R206 R207 R208 R209 R210 R211 RC101 RC102`
- `p4` (14): `RC103 RC104 RC105 RC106 RC107 RC108 RC201 RC202 RC203 RC204 RC205 RC206 RC207 RC208`

### 7.3 Exact Reproduction Commands

1. **Build standalone runner offline:**
```powershell
Set-Location GVRP_Benchmark\ortools-runner
.\mvnw.cmd -o -q package
```

2. **Cold-start 56-instance batch (`ORT_M0`, `ORT_M1`, `delta = 0.124`, `60 s`, `K = 20`, `PATH_CHEAPEST_ARC`):**
```powershell
.\GVRP_Benchmark\ortools-runner\run_ortools.ps1 -TimeLimitS 60 -OutDir GVRP_Benchmark\ortools-runner\target\batch60\all -SkipBuild
```

3. **Tight-window fallback (`R101`, `R102`, `R103`, `R105`, `R106`, `RC101`, `RC105`) with `PARALLEL_CHEAPEST_INSERTION`:**
(The supervisor ran these 7 instances in two shards into `target/batch60_fallback/p1` and `target/batch60_fallback/p2`.)
```powershell
.\GVRP_Benchmark\ortools-runner\run_ortools.ps1 -TimeLimitS 60 -FirstSolution PARALLEL_CHEAPEST_INSERTION -Instances R101,R102,R103,R105,R106,RC101,RC105 -OutDir GVRP_Benchmark\ortools-runner\target\batch60_fallback -SkipBuild
```

4. **Warm-started `ORT_M1_WS` 4-shard commands (`60 s` GLS from `ORT_M0` routes into `target/batch60_ws/p1..p4`):**
```powershell
# Shard p1 (14 instances: C101-C109, C201-C205)
java -cp "GVRP_Benchmark\ortools-runner\target\ortools-runner-0.1.0.jar;GVRP_Benchmark\ortools-runner\target\lib\*" org.truong.gvrp.benchmark.SolomonOrToolsRunner --instances "GVRP_Benchmark/datasets/solomon/raw/instances/C101.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C102.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C103.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C104.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C105.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C106.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C107.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C108.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C109.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C201.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C202.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C203.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C204.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C205.txt" --arms ORT_M1_WS --delta 0.124 --time-limit-s 60 --warm-start-dir "GVRP_Benchmark/ortools-runner/target/batch60/all,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p1,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p2" --out GVRP_Benchmark/ortools-runner/target/batch60_ws/p1

# Shard p2 (14 instances: C206-C208, R101-R111)
java -cp "GVRP_Benchmark\ortools-runner\target\ortools-runner-0.1.0.jar;GVRP_Benchmark\ortools-runner\target\lib\*" org.truong.gvrp.benchmark.SolomonOrToolsRunner --instances "GVRP_Benchmark/datasets/solomon/raw/instances/C206.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C207.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C208.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R101.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R102.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R103.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R104.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R105.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R106.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R107.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R108.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R109.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R110.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R111.txt" --arms ORT_M1_WS --delta 0.124 --time-limit-s 60 --warm-start-dir "GVRP_Benchmark/ortools-runner/target/batch60/all,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p1,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p2" --out GVRP_Benchmark/ortools-runner/target/batch60_ws/p2

# Shard p3 (14 instances: R112, R201-R211, RC101-RC102)
java -cp "GVRP_Benchmark\ortools-runner\target\ortools-runner-0.1.0.jar;GVRP_Benchmark\ortools-runner\target\lib\*" org.truong.gvrp.benchmark.SolomonOrToolsRunner --instances "GVRP_Benchmark/datasets/solomon/raw/instances/R112.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R201.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R202.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R203.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R204.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R205.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R206.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R207.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R208.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R209.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R210.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R211.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC101.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC102.txt" --arms ORT_M1_WS --delta 0.124 --time-limit-s 60 --warm-start-dir "GVRP_Benchmark/ortools-runner/target/batch60/all,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p1,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p2" --out GVRP_Benchmark/ortools-runner/target/batch60_ws/p3

# Shard p4 (14 instances: RC103-RC108, RC201-RC208)
java -cp "GVRP_Benchmark\ortools-runner\target\ortools-runner-0.1.0.jar;GVRP_Benchmark\ortools-runner\target\lib\*" org.truong.gvrp.benchmark.SolomonOrToolsRunner --instances "GVRP_Benchmark/datasets/solomon/raw/instances/RC103.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC104.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC105.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC106.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC107.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC108.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC201.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC202.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC203.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC204.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC205.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC206.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC207.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC208.txt" --arms ORT_M1_WS --delta 0.124 --time-limit-s 60 --warm-start-dir "GVRP_Benchmark/ortools-runner/target/batch60/all,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p1,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p2" --out GVRP_Benchmark/ortools-runner/target/batch60_ws/p4
```

5. **Equal-budget control `ORT_M0_WS` 4-shard commands (`60 s` GLS from `ORT_M0` routes into `target/batch60_ws0/p1..p4`):**
```powershell
# Shard p1 (14 instances: C101-C109, C201-C205)
java -cp "GVRP_Benchmark\ortools-runner\target\ortools-runner-0.1.0.jar;GVRP_Benchmark\ortools-runner\target\lib\*" org.truong.gvrp.benchmark.SolomonOrToolsRunner --instances "GVRP_Benchmark/datasets/solomon/raw/instances/C101.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C102.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C103.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C104.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C105.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C106.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C107.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C108.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C109.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C201.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C202.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C203.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C204.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C205.txt" --arms ORT_M0_WS --delta 0.124 --time-limit-s 60 --warm-start-dir "GVRP_Benchmark/ortools-runner/target/batch60/all,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p1,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p2" --out GVRP_Benchmark/ortools-runner/target/batch60_ws0/p1

# Shard p2 (14 instances: C206-C208, R101-R111)
java -cp "GVRP_Benchmark\ortools-runner\target\ortools-runner-0.1.0.jar;GVRP_Benchmark\ortools-runner\target\lib\*" org.truong.gvrp.benchmark.SolomonOrToolsRunner --instances "GVRP_Benchmark/datasets/solomon/raw/instances/C206.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C207.txt,GVRP_Benchmark/datasets/solomon/raw/instances/C208.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R101.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R102.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R103.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R104.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R105.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R106.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R107.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R108.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R109.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R110.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R111.txt" --arms ORT_M0_WS --delta 0.124 --time-limit-s 60 --warm-start-dir "GVRP_Benchmark/ortools-runner/target/batch60/all,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p1,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p2" --out GVRP_Benchmark/ortools-runner/target/batch60_ws0/p2

# Shard p3 (14 instances: R112, R201-R211, RC101-RC102)
java -cp "GVRP_Benchmark\ortools-runner\target\ortools-runner-0.1.0.jar;GVRP_Benchmark\ortools-runner\target\lib\*" org.truong.gvrp.benchmark.SolomonOrToolsRunner --instances "GVRP_Benchmark/datasets/solomon/raw/instances/R112.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R201.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R202.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R203.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R204.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R205.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R206.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R207.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R208.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R209.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R210.txt,GVRP_Benchmark/datasets/solomon/raw/instances/R211.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC101.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC102.txt" --arms ORT_M0_WS --delta 0.124 --time-limit-s 60 --warm-start-dir "GVRP_Benchmark/ortools-runner/target/batch60/all,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p1,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p2" --out GVRP_Benchmark/ortools-runner/target/batch60_ws0/p3

# Shard p4 (14 instances: RC103-RC108, RC201-RC208)
java -cp "GVRP_Benchmark\ortools-runner\target\ortools-runner-0.1.0.jar;GVRP_Benchmark\ortools-runner\target\lib\*" org.truong.gvrp.benchmark.SolomonOrToolsRunner --instances "GVRP_Benchmark/datasets/solomon/raw/instances/RC103.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC104.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC105.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC106.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC107.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC108.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC201.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC202.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC203.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC204.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC205.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC206.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC207.txt,GVRP_Benchmark/datasets/solomon/raw/instances/RC208.txt" --arms ORT_M0_WS --delta 0.124 --time-limit-s 60 --warm-start-dir "GVRP_Benchmark/ortools-runner/target/batch60/all,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p1,GVRP_Benchmark/ortools-runner/target/batch60_fallback/p2" --out GVRP_Benchmark/ortools-runner/target/batch60_ws0/p4
```

6. **Independent verification & comparison (`ortools_compare.py`):**
```powershell
python GVRP_Benchmark/results/load-emission-2026-12-15/ortools_compare.py `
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

### 7.4 Limitations

1. **Integer scaling (`K = 20`):** `ortools-java:9.12.4544` rejects single-arc costs above `Integer.MAX_VALUE` (`2,147,483,647`), requiring `K = 20` instead of `K = 1000` (all objectives still verify well within the derived analytical rounding bounds).
2. **Cold `M1` under-convergence & GLS asymmetry:** Soft cumul penalties are not arc costs, so cold `ORT_M1` under-converges (`+0.214%` over `ORT_M0` in 60 s) and warm-started `ORT_M1_WS` incurs `+0.246%` extra distance against equal-budget `ORT_M0_WS`.
3. **Wall-clock GLS sensitivity & fallback:** Time-limited GLS (`60 s`) is sensitive to CPU load across concurrent shards; 7 tight-window instances required `PARALLEL_CHEAPEST_INSERTION` for cold construction.
4. **Planar Solomon scope:** Uses the same synthetic Euclidean `1 km / 1 s` mapping and homogeneous 5 t truck as `E1`.

---

## 8. Hanoi Road-Network Experiment (Phase 4C)

### 8.1 Files

| File / Path | Description |
|---|---|
| `GVRP_Engine_API/src/test/java/org/truong/gvrp_engine_api/experiment/RoadMatrixBuilder.java` | Coordinate-stripping GraphHopper matrix builder (`car`, CH, load-only). |
| `GVRP_Engine_API/src/test/java/org/truong/gvrp_engine_api/experiment/VnRoadEmissionExperiment.java` | Coordinate-free heterogeneous-fleet `jsprit` experiment runner. |
| `GVRP_Engine_API/run_vn.ps1` | PowerShell wrapper for compiling and invoking `VnRoadEmissionExperiment`. |
| `vn_results.csv` | Consolidated raw Java results across all 400 runs (`16` bundles × `25` runs/bundle; 404 lines including 3 `# mapping:` header lines + CSV header). |
| `vn_analyze.py` | Independent `gvrp_eval` re-evaluation, leg-vs-matrix & Java-vs-Python parity checks, paired statistics, and figure generator. |
| `vn_summary.json`, `vn_summary.md` | Machine-readable and Markdown summaries for all 200 paired runs. |
| `fig6_vn.{png,pdf}` | Hanoi road-network comparison figure generated by `vn_analyze.py`. |

### 8.2 Privacy & Horizon Deviation

- **Privacy (`AGENTS.md §15`):** Raw points files contain customer coordinates extracted by the supervisor from the branch-1000 corpus (`vn_n1000_b1000_d21082026`, `data.sql` sha256 `874f1a67...f43d`, depot `1000`) and remain private outside the repository. Only coordinate-free instance JSONs (`GVRP_Engine_API/target/vn/instances/vn_hn_n{100,200}_b{0..3}.json`), bundles, route sets, and aggregate CSV/summary files exist inside the repository.
- **Horizon deviation:** `max_duration_h` was set to `null` for all vehicle types with shift `06:00-22:00` (`21600-79200 s`) so every order is feasible (production hard-codes shift start `08:00` + `8 h` duration, which would make orders with windows ending after `16:00` unservable for trucks).

### 8.3 Exact Reproduction Commands

1. **Build coordinate-free matrices from private points JSON (run by supervisor outside repo):**
From `GVRP_Engine_API/` (after `.\mvnw.cmd -q test-compile` and `.\mvnw.cmd -q dependency:build-classpath "-Dmdep.outputFile=target/cp.txt"`):
```powershell
java -cp "target\test-classes;target\classes;$(Get-Content target\cp.txt -Raw)" `
  org.truong.gvrp_engine_api.experiment.RoadMatrixBuilder `
  --points <private-points.json> `
  --out target/vn/instances/<instance_id>.json `
  --graph-location .cache/routing-graph `
  --osm .data/vietnam-251213.osm.pbf
```

2. **Solve Hanoi instances (`5,000` iterations, `seeds 1..5`, `threads = 1`):**
Via `GVRP_Engine_API/run_vn.ps1` (producing the 16 batch directories `GVRP_Engine_API/target/vn/batch/vn_hn_n{100,200}_b{0..3}_{trucks,mixed}`):
```powershell
# Example for trucks (lambdas 1,100,1000) and mixed (lambdas 1,1000) on one instance
.\GVRP_Engine_API\run_vn.ps1 -InstanceGlob "target/vn/instances/vn_hn_n100_b0.json" -Fleet trucks -Lambdas "1,100,1000" -Seeds "1..5" -Iterations 5000 -Threads 1 -OutDir "target/vn/batch/vn_hn_n100_b0_trucks" -SkipCompile
.\GVRP_Engine_API\run_vn.ps1 -InstanceGlob "target/vn/instances/vn_hn_n100_b0.json" -Fleet mixed -Lambdas "1,1000" -Seeds "1..5" -Iterations 5000 -Threads 1 -OutDir "target/vn/batch/vn_hn_n100_b0_mixed" -SkipCompile
```
Or directly from `GVRP_Engine_API/` via `java`:
```powershell
java -cp "target\test-classes;target\classes;$(Get-Content target\cp.txt -Raw)" `
  org.truong.gvrp_engine_api.experiment.VnRoadEmissionExperiment `
  --instances target/vn/instances/<instance_id>.json `
  --fleet <trucks|mixed> `
  --lambdas <1,100,1000|1,1000> `
  --seeds 1..5 `
  --iterations 5000 `
  --threads 1 `
  --out target/vn/batch/<instance_id>_<fleet>
```

3. **Independent `gvrp_eval` analysis across all 16 batch directories:**
From repository root:
```powershell
python GVRP_Benchmark/results/load-emission-2026-12-15/vn_analyze.py `
  --in-dir `
    GVRP_Engine_API/target/vn/batch/vn_hn_n100_b0_mixed `
    GVRP_Engine_API/target/vn/batch/vn_hn_n100_b0_trucks `
    GVRP_Engine_API/target/vn/batch/vn_hn_n100_b1_mixed `
    GVRP_Engine_API/target/vn/batch/vn_hn_n100_b1_trucks `
    GVRP_Engine_API/target/vn/batch/vn_hn_n100_b2_mixed `
    GVRP_Engine_API/target/vn/batch/vn_hn_n100_b2_trucks `
    GVRP_Engine_API/target/vn/batch/vn_hn_n100_b3_mixed `
    GVRP_Engine_API/target/vn/batch/vn_hn_n100_b3_trucks `
    GVRP_Engine_API/target/vn/batch/vn_hn_n200_b0_mixed `
    GVRP_Engine_API/target/vn/batch/vn_hn_n200_b0_trucks `
    GVRP_Engine_API/target/vn/batch/vn_hn_n200_b1_mixed `
    GVRP_Engine_API/target/vn/batch/vn_hn_n200_b1_trucks `
    GVRP_Engine_API/target/vn/batch/vn_hn_n200_b2_mixed `
    GVRP_Engine_API/target/vn/batch/vn_hn_n200_b2_trucks `
    GVRP_Engine_API/target/vn/batch/vn_hn_n200_b3_mixed `
    GVRP_Engine_API/target/vn/batch/vn_hn_n200_b3_trucks `
  --out-dir GVRP_Benchmark/results/load-emission-2026-12-15
```

### 8.4 Limitations

1. **Private input coordinates:** Raw points files are excluded from the repository (`AGENTS.md §15`); exact matrix regeneration requires access to the supervisor's scratch points files and the `vietnam-251213` GraphHopper `car` CH graph.
2. **Horizon deviation:** `max_duration_h = null` and `06:00-22:00` shift differ from production's `08:00 + 8 h` cap to preserve 100% order feasibility.
3. **Seed-level fleet-size & type-mix noise (`5,000` iterations, `KI-036`):** Discrete `500,000 VND` truck fixed costs and vehicle-type substitutions in `mixed` create large seed-to-seed variance, masking sub-1% `M1` effects in paired seed means.
4. **Mixed-fleet parameter caveats & static car matrix:** Van `delta = 0.067` is `PARTIALLY_VERIFIED / EXTRAPOLATION`, motorcycle `delta = 0` is used in primary runs, all vehicle types share the static GraphHopper `car` speed/distance matrix, monetary fuel cost stays load-independent, and `jsprit` prices `transportTime + waitingTime` (`serviceTime = 0`) whereas `money_cost_vnd` and `gvrp_eval` (`E-D1`) price full route duration (`driving + waiting + service`).
