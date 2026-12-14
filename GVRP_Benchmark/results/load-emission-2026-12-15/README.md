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
C:\Users\ACER\AppData\Local\Programs\Python\Python312\python.exe GVRP_Benchmark/results/load-emission-2026-12-15/analyze.py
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
