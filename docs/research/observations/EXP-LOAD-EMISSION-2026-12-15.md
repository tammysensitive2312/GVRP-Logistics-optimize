# EXP-LOAD-EMISSION-2026-12-15: Evaluation of Load-Dependent Emission Core (`M1` vs `M0`) on Solomon VRPTW

Date: 2026-12-15.
Author: Antigravity (Phase 3 analysis under supervisor delegation).
Related implementation: [`OBJ-003-load-dependent-emission-core-2026-12-15.md`](OBJ-003-load-dependent-emission-core-2026-12-15.md).
Artifact directory: [`GVRP_Benchmark/results/load-emission-2026-12-15/`](../../../GVRP_Benchmark/results/load-emission-2026-12-15/README.md).
Runner: [`LoadEmissionExperiment.java`](../../../GVRP_Engine_API/src/test/java/org/truong/gvrp_engine_api/experiment/LoadEmissionExperiment.java).
Analyzer: [`analyze.py`](../../../GVRP_Benchmark/results/load-emission-2026-12-15/analyze.py) (`summary.json`, `summary.md`, `fig1`–`fig4`).

---

## 1. Question

Does optimizing delivery routes with the load-dependent emission core (`M1`, where CO2 depends linearly on carried load via demand-weighted arrival distance $\kappa_v \sum_k q_k A_k$) reduce independently evaluated `EM1-load-linear-v1` CO2 emissions relative to the distance-only baseline (`M0`) at equal 100% service parity, how sensitive is the reduction to the load-asymmetry parameter $\delta$, and what money-versus-CO2 trade-off emerges under $C_{\text{money}} + \lambda \cdot P \cdot E$?

---

## 2. Hypotheses

- **H1 (Primary `E1`):** At $\delta = 0.124$ (`DESNZ 2025 v1` 5-tonne rigid truck), `M1_CO2` reduces `EM1` CO2 relative to `M0_CO2` while maintaining 100% order service parity, with larger gains in `2`-series instances (looser time windows, longer routes) than in `1`-series instances (tight time windows, short routes).
- **H2 (Sensitivity `E1s`):** Relative `EM1` CO2 savings and pure load-ordering emission-intensity reductions ($\Delta(\mathrm{CO}_2/\mathrm{km})$) increase in magnitude with $\delta \in \{0.067, 0.124, 0.197, 0.246\}$.
- **H3 (Trade-off `E2`):** Under $c_{\mathrm{km}} = 5000\text{ VND/km}$ and $\lambda \in \{1, 10, 30, 100, 300, 1000\}$, `M0_MIX` stays invariant up to solver stochasticity (distance-proportional objective), whereas `M1_MIX` begins trading small distance/money increases for lower `EM1` CO2 as $\lambda$ increases.

---

## 3. Protocol (`VERIFIED`)

Full protocol details and exact commands are documented in [`README.md`](../../../GVRP_Benchmark/results/load-emission-2026-12-15/README.md). Summary:

- **Datasets:** `E1` uses all 56 Solomon 100-customer instances (`C1`: 9, `C2`: 8, `R1`: 12, `R2`: 11, `RC1`: 8, `RC2`: 8). `E1s` and `E2` use the 12-instance subset (`C101, C105, C201, C205, R101, R105, R201, R205, RC101, RC105, RC201, RC205`).
- **Mapping & Vehicle (`xe tai 5 tan`, `id=9003`):** `1 unit = 1 km = 1000 m` untruncated double-precision Euclidean distance; `1 time unit = 1 s`; depot due date = shift end; finite fleet = instance vehicle count; `e_ref = 350.0 g/km` (50%-laden), `P = 150,000 VND/t`, `c_km = 5000 VND/km` (`MIX` arms) or `0` (`CO2` arms), fixed/time costs `= 0`.
- **Budget & Solver:** `jsprit` 1.8 (`FAST_REGRET`, `REGRET_INSERTION`, `THREADS = 1`), `2000` iterations, `seeds = 1..5`, `LoadAwareSolutionCostCalculator` in all arms (`kappa = 0` for `M0`), shared penalty base `2 * maxDistMeters * maxCostPerMeter(e_full)`.
- **Independent Evaluation:** All 1,640 route sets (`560` in `e1`, `360` in `e1s`, `720` in `e2`) were re-evaluated in-process by `gvrp_eval` (`EM1-load-linear-v1`) against their frozen instance bundles. Confidence intervals use exact two-sided Student-$t$ critical values (`T_CRIT_95` hard-coded in `analyze.py`), and sign tests use exact two-sided binomial p-values via `math.comb`.

---

## 4. Evidence

### 4.1 Independent Re-Evaluation and Parity (`VERIFIED`)

| Dataset | Route Sets | Feasible | 100% Served (100/100) | CSV Count Mismatches | Diff `> 1e-6` | Max Rel Diff (`distance_km` / `co2_em0` / `co2_em1`) |
|---|---:|---:|---:|---:|---:|---|
| `e1` | 560 | 560 / 560 | 560 / 560 | 0 | 0 | `8.429e-13` / `1.852e-12` / `2.184e-12` |
| `e1s` | 360 | 360 / 360 | 360 / 360 | 0 | 0 | `8.429e-13` / `1.464e-12` / `2.134e-12` |
| `e2` | 720 | 720 / 720 | 720 / 720 | 0 | 0 | `8.429e-13` / `1.464e-12` / `1.783e-12` |

- **Loud warnings:** `0` across all `1,640` route sets.
- **Leg sanity warnings:** Every run triggers expected `LEG_SPEED` warnings (`3600.0 km/h`) solely due to the planar benchmark time mapping (`1 km / 1 s`).
- **Service parity (`VERIFIED`):** Every run across `e1`, `e1s`, and `e2` is feasible and serves `100 / 100` orders (`unserved_orders = 0`).
- **EM0 check (`VERIFIED`):** Across all 280 `E1` pairs, `max |dCO2_em0 - dDistance| < 1e-12` percentage points (confirming `EM0` carries zero routing signal beyond distance under a homogeneous fleet).

### 4.2 `E0` Solomon Anchor (`VERIFIED`)

Published CVRPLIB solutions minimize **vehicles first, then `trunc1` distance** (1-decimal truncated legs), whereas our `M0_CO2` arm minimizes **distance only** under `exact` untruncated Euclidean legs:

- **`C101`:** Published `827.3` (`trunc1`, `10` routes) evaluates to `828.9369` (`exact`, feasible, `10` routes). Our `M0_CO2` achieves `828.9369` (`10` routes) on **all 5 seeds** (`+0.00%` gap vs `exact`, `+0.20%` vs `trunc1`).
- **`RC101`:** Published `1619.8` (`trunc1`, `15` routes) evaluates to `1623.5571` (`exact`, `1` time-window violation of `0.070 s` on order `46` due to untruncated legs, `EVAL-E4`). Our `M0_CO2` achieves `1648.8139` best-of-5 (`17` routes; mean `1661.4782`, `16.4` routes), `+1.56%` above the `exact`-evaluated published distance (`+1.79%` above `trunc1`) at `2,000` iterations.

### 4.3 `E1` Primary Results (`delta = 0.124`, 56 Instances × 5 Seeds, `VERIFIED` within tested scope)

Each statistic below reports `(M1_CO2 - M0_CO2) / M0_CO2` in percent. Primary inference treats each instance's 5-seed mean as one independent unit (`n = 56`, `df = 55`); **Best-of-5** picks each arm's best seed by its own objective (`distance_km`/`EM0` for `M0_CO2`, `EM1` for `M1_CO2`).

| Class | n | Inst-Mean $\Delta\mathrm{CO}_2$ (%) | 95% $t$-CI (%) | Better/Worse/Eq | Sign $p$ | Inst-Mean $\Delta\mathrm{Dist}$ (%) | Inst-Mean $\Delta\mathrm{LoadInt}$ (%) | Best-of-5 $\Delta\mathrm{CO}_2$ (%) | Best-of-5 $\Delta\mathrm{Dist}$ (%) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `C1` | 9 | `-0.150%` | `[-0.377%, +0.078%]` | `4 / 0 / 5` | `0.125` | `+0.031%` | `-0.180%` | `-0.139%` | `+0.023%` |
| `C2` | 8 | `-1.222%` | `[-3.501%, +1.057%]` | `3 / 0 / 5` | `0.25` | `-1.308%` | `+0.098%` | `+0.000%` | `+0.000%` |
| `R1` | 12 | `-0.248%` | `[-0.417%, -0.079%]` | `10 / 2 / 0` | `0.0386` | `+0.306%` | `-0.551%` | `-0.180%` | `+0.384%` |
| `R2` | 11 | `-1.352%` | `[-2.216%, -0.488%]` | `10 / 1 / 0` | `0.0117` | `-0.745%` | `-0.611%` | `-0.897%` | `-0.441%` |
| `RC1` | 8 | `+0.001%` | `[-0.413%, +0.415%]` | `2 / 6 / 0` | `0.289` | `+0.193%` | `-0.189%` | `+0.144%` | `+0.368%` |
| `RC2` | 8 | `-0.887%` | `[-1.659%, -0.114%]` | `6 / 2 / 0` | `0.289` | `-0.599%` | `-0.296%` | `-0.969%` | `-0.487%` |
| **`ALL`** | **56** | **`-0.644%`** | **`[-0.994%, -0.294%]`** | **`35 / 11 / 10`** | **`0.00054`** | **`-0.321%`** | **`-0.322%`** | **`-0.355%`** | **`-0.018%`** |

- Across all **280 paired `(instance, seed)` runs**: mean $\Delta\mathrm{CO}_2 = -0.644\%$ (`SD = 2.061%`, 95% CI `[-0.886%, -0.401%]`, `149` better / `67` worse / `64` equal, sign $p = 2.44 \times 10^{-8}$); mean $\Delta\mathrm{LoadInt} = -0.322\%$ (`168 / 48 / 64`, sign $p = 8.44 \times 10^{-17}$); mean $\Delta\mathrm{Routes} = +0.175$ (`24` fewer / `65` more / `191` equal, sign $p = 1.61 \times 10^{-5}$).
- Cross-check on Best-of-5: selecting `M0_CO2`'s best seed by `min co2_kg_em1` instead of `min distance_km` gives `-0.321%` (95% CI `[-0.588%, -0.055%]`, `31 / 10 / 15`, $p = 0.00145$).

### 4.4 Sensitivity to $\delta$ (`12` Instances × `5` Seeds, `VERIFIED` within tested scope)

| $\delta$ | Source Anchor | Inst-Mean $\Delta\mathrm{CO}_2$ (%) | 95% $t$-CI ($n=12$) | Better/Worse/Eq | Sign $p$ | Best-of-5 $\Delta\mathrm{CO}_2$ (%) | Inst-Mean $\Delta\mathrm{LoadInt}$ (%) |
|---:|---|---:|---:|---:|---:|---:|---:|
| `0.067` | Van midpoint | `-0.415%` | `[-0.771%, -0.060%]` | `7 / 1 / 4` | `0.0703` | `-0.383%` | `-0.044%` |
| `0.124` | 5t rigid truck | `-0.356%` | `[-0.784%, +0.073%]` | `6 / 2 / 4` | `0.289` | `-0.156%` | `-0.182%` |
| `0.197` | Artic $\le 33\text{t}$ | `-0.654%` | `[-1.308%, -0.000%]` | `6 / 2 / 4` | `0.289` | `-0.261%` | `-0.403%` |
| `0.246` | Artic $> 33\text{t}$ | `-0.859%` | `[-1.592%, -0.126%]` | `8 / 0 / 4` | `0.0078` | `-0.488%` | `-0.672%` |

### 4.5 `E2` Money-Carbon Trade-off (`lambda in {1..1000}`, `12` Instances × `5` Seeds, `VERIFIED` within tested scope)

| $\lambda$ | Spread / $c_{\mathrm{km}}$ | `M0` Money (VND) | `M0` CO2 (kg) | `M1` Money (VND) | `M1` CO2 (kg) | Paired $\Delta\mathrm{CO}_2$ (%) | Paired $\Delta\mathrm{Money}$ (%) | Aggregate Abatement | Trade-off Pairs (Run / Inst) |
|---:|---:|---:|---:|---:|---:|---:|---:|---|---|
| `1` | `0.0026` | `5,718,207` | `375.161` | `5,704,107` | `374.450` | `-0.084%` | `-0.129%` | `win_win_both_lower` | `0/60` / `0/12` |
| `10` | `0.0260` | `5,708,482` | `374.740` | `5,700,525` | `374.188` | `-0.147%` | `-0.134%` | `win_win_both_lower` | `0/60` / `0/12` |
| `30` | `0.0781` | `5,709,958` | `374.890` | `5,702,920` | `374.184` | `-0.185%` | `-0.108%` | `win_win_both_lower` | `3/60` / `1/12` |
| `100` | `0.2604` | `5,715,792` | `375.098` | `5,685,618` | `373.156` | `-0.475%` | `-0.475%` | `win_win_both_lower` | `2/60` / `1/12` |
| `300` | `0.7812` | `5,708,685` | `374.669` | `5,702,566` | `374.018` | `-0.188%` | `-0.125%` | `win_win_both_lower` | `1/60` / `1/12` |
| `1000` | `2.6040` | `5,705,822` | `374.534` | `5,694,915` | `373.498` | `-0.243%` | `-0.154%` | `win_win_both_lower` | `2/60` / `1/12` |

- **Trade-off pairs where CO2 fell and money rose:** Very rare (`0`–`3` out of `60` runs; `0`–`1` out of `12` instance means; e.g., at $\lambda = 1000$ the single trade-off instance mean has abatement cost `15,509 VND/kg CO2`, and the 2 trade-off runs have `1,424` and `70,029 VND/kg`).
- **Movement along $\lambda$:** Across $\lambda \in \{1..1000\}$, `4/12` instances (`C101, C105, C201, C205`) are strictly invariant (`0.000%` spread) under both arms. On the remaining `8/12` instances, `M0_MIX` spreads up to `2.58%` in distance (`R205`) even though `M0`'s objective is purely proportional to distance (`vs lambda=1` mean shift: `-0.18%` money at $\lambda = 1000$). `M1_MIX` shows a genuine monotonic load-intensity drop as $\lambda$ grows: `dLoadIntensity` moves from `+0.047%` at $\lambda=1$ (`p = 1.0`) to `-0.088%` at $\lambda=1000$ (`n=12`: `8` better / `0` worse / `4` equal, $p = 0.00781$).

---

## 5. Analysis

### 5.1 Why the Effect Size Is Small (`VERIFIED` mathematically & empirically)

The primary `E1` `EM1` CO2 reduction at $\delta = 0.124$ is real but small: **`-0.644%`** across 5-seed instance means (**`-0.355%`** under best-of-5-seeds, and **`-0.322%`** in pure load-ordering emission intensity $\Delta(\mathrm{CO}_2/\mathrm{km})$). Three structural properties explain why:

1. **Moderate physical load slope ($\delta = 0.124$):** Empty-to-full emission factor changes by $\pm 12.4\%$ around the 50%-laden baseline ($306.6 \to 393.4\text{ g/km}$). For a route of total distance $D_r$ serving roughly uniform customer demands, the empty-vehicle term $e_{\text{empty}}$ already accounts for $87.6\%$ of $e_{\text{ref}}$, and the average load along a balanced tour is ~50%, so even an aggressive demand-reordering rarely moves route-averaged factor by more than ~1–2% without incurring extra distance.
2. **Tight time windows suppress re-sequencing freedom (`1`-series vs `2`-series):**
   - In `C1` (`n=9`) and `C2` (`n=8`), clustered time windows largely lock the visit sequence: `5/9` `C1` instances and `5/8` `C2` instances yield `0.000%` difference across all 5 seeds (`C101, C102, C105–C107, C201, C202, C205, C206, C208`). Pure load-intensity gains occur only where windows overlap (`C103: -0.756%`, `C104: -0.864%`, `R112: -0.815%`, `R208: -1.568%`, `R211: -1.434%`).
   - Across classes, pure load-intensity drops are larger on `R2` (`-0.611%`) and `R1` (`-0.551%`) than on `C1` (`-0.180%`) and `RC1` (`-0.189%`), consistent with longer multi-stop tours (`2`-series has ~20–33 stops/route vs ~7–10 stops/route in `1`-series) and looser windows.
3. **Distance penalty quickly offsets load-order gains:** Serving a heavy distant customer earlier increases detour distance at $e_{\text{empty}} = 306.6\text{ g/km}$; thus `M1` only reorders stops where the distance detour is small relative to $s \cdot \Delta(q_k A_k)$.

### 5.2 Separating True Load-Ordering Gains from `2,000`-Iteration Convergence Variance (`PARTIALLY_VERIFIED` attribution; `VERIFIED` mechanism)

A critical check of Figure 4 and Section 4.3 shows that `M1_CO2` achieved **shorter mean distance** than `M0_CO2` (`-0.321%` overall, driven by `C207: -8.15%`, `R211: -3.03%`, `R207: -2.44%`, `C204: -2.20%`). At exact global optimality, `M0_CO2` minimizes distance alone and could never lose on distance to `M1_CO2`. Two concrete mechanisms in the data explain this:

1. **Finite-budget stochastic variance (`2,000` iterations):** On `C207`, `M0_CO2` had a seed-to-seed distance CV of `7.86%` while `M1_CO2` converged stably (`CV = 0.00%`); under **Best-of-5-seeds**, `C207` and all 8 `C2` instances drop to **`+0.000%`** difference (`dDistance` overall shrinks from `-0.321%` to `-0.018%`, while `dCO2` shrinks from `-0.644%` to **`-0.355%`**). Meanwhile, `dLoadIntensity` stays nearly unchanged (`-0.322%` inst-mean vs `-0.337%` best-of-5), proving it cleanly isolates the genuine load-ordering effect.
2. **`jsprit` internal `maxCosts` noise-scaling unit mismatch (`VERIFIED` in `Jsprit.java:440-462, 495-500`):** `Jsprit` initializes `maxCosts` via `AvgServiceAndShipmentDistance` (`getTransportCost(..., null, null)`), which under `MatrixBasedTransportCosts` returns raw **metres** (`~10^4`–`10^5` m). Both `InsertionNoiseMaker` (`0.1 * maxCosts`) and `RuinWorst` (`0.2 * maxCosts`) perturb insertion/ruin scores in those raw metre units, whereas our objective uses **VND** (`costPerMeter = 0.0525 VND/m` in `E1`, `5.05–57.5 VND/m` in `E2`). Thus:
   - In `E1`, noise amplitude is ~`100x` larger relative to cost differences than in `E2` (explaining why `C207` `M0_CO2` fluctuates wildly in `E1`, and why `M0_MIX` varies across $\lambda$ in `E2`: raising $\lambda$ from `1` to `1000` scales VND `costPerMeter` by `11.4x` while raw metre noise stays fixed, improving `M0_MIX` mean distance by `0.18%`!).
   - In `E1`, `M1`'s soft constraint adds a deterministic tie-breaking gradient $\Delta \propto q_k A_k$ inside the noise regime, occasionally helping `jsprit` escape poor local basins on `2`-series instances at 2,000 iterations.

### 5.3 Sensitivity & `E2` Interpretation (`VERIFIED`)

- **Sensitivity (`E1s` + `E1`):** While total $\Delta\mathrm{CO}_2$ is slightly non-monotonic between $\delta=0.067$ (`-0.415%`) and $\delta=0.124$ (`-0.356%`) due to `2,000`-iteration distance noise on 12 instances, pure load-intensity $\Delta(\mathrm{CO}_2/\mathrm{km})$ scales cleanly and monotonically: **`-0.044%` $\to$ `-0.182%` $\to$ `-0.403%` $\to$ `-0.672%`**.
- **Weak `E2` trade-off:** At $\lambda = 1$ (real configured carbon price $150{,}000\text{ VND/t}$), the full-vs-empty CO2 spread is only $13.02\text{ VND/km}$ versus $c_{\mathrm{km}} = 5000\text{ VND/km}$ (`0.26%`), far too weak to induce route detours (`dLoadIntensity = +0.047%`, `p = 1.0`). Even at $\lambda = 1000$ (`spread / c_km = 2.604`), `dLoadIntensity` is `-0.088%` (`p = 0.0078`) and only `1/12` instance means (`2/60` runs) enter the `CO2-down / Money-up` trade-off quadrant; the aggregate comparison remains `"win_win_both_lower"` mainly because `M1_MIX` is `-0.154%` shorter in distance due to solver convergence differences.

---

## 6. Limitations

1. **Planar synthetic benchmark:** Solomon coordinates use `1 km / 1 s` (`3600 km/h` `LEG_SPEED` warnings); road-network topology and real congestion speeds (`GVRP_Engine_API` GraphHopper matrices) are untested here.
2. **Homogeneous 5t truck & delivery-only assumption:** Only `xe tai 5 tan` (`id=9003`, $\delta=0.124$) was tested; heterogeneous fleets (mixing vehicles with different $e_{\text{ref}}$ and $\delta$), pickup-and-delivery routes, and load-dependent monetary fuel costs ($c_{\mathrm{km}}(L)$) are outside current scope.
3. **2,000-iteration convergence & `maxCosts` noise mismatch:** At 2,000 iterations on `2`-series instances, `M1` vs `M0` distance differences reflect `jsprit` heuristic convergence and `maxCosts`-in-metres noise scaling rather than an exact-optimum distance penalty.
4. **Parallel execution timing:** `e1`, `e1s`, and `e2` ran concurrently, making `runtime_s` indicative only.

---

## 6a. Long-Search Robustness Check (supervisor addition, 2026-12-15, `VERIFIED` within tested scope)

Section 5.2 attributes part of the 2,000-iteration gap to convergence noise. To test that directly,
the supervisor re-ran `E1` (arms `M0_CO2`/`M1_CO2`, $\delta = 0.124$, seeds 1–5) on all 27
`2`-series instances (`C2`, `R2`, `RC2`, the classes with loose windows where reordering is
possible) with **10,000 iterations** (5x). All 270 route sets were re-evaluated with `gvrp_eval`
(`GVRP_Benchmark/results/load-emission-2026-12-15/check_long_search.py`, output
`long_search.json`): all feasible, 100 % served, Java-vs-Python max relative difference
`2.2e-12`.

| Scope (paired runs) | Iterations | $\Delta\mathrm{CO}_2$ `EM1` mean [95 % CI] | better/worse/equal | $\Delta$distance | $\Delta(\mathrm{CO}_2/\mathrm{km})$ [95 % CI], sign $p$ | best-of-5 $\Delta\mathrm{CO}_2$ |
|---|---:|---|---|---:|---|---:|
| All 2-series (n=135) | 2,000 | `-1.176%` [`-1.643`, `-0.708`] | 77/24/34 | `-0.869%` | `-0.308%` [`-0.432`, `-0.183`], `5.5e-05` | `-0.607%` |
| All 2-series (n=135) | 10,000 | **`-0.422%`** [`-0.645`, `-0.199`] | 66/28/41 | `-0.126%` | **`-0.296%`** [`-0.384`, `-0.208`], `1.2e-09` | `-0.156%` |
| C2 (n=40) | 10,000 | `0.000%` | 0/0/40 | `0.000%` | `0.000%` | `0.000%` |
| R2 (n=55) | 10,000 | `-0.671%` [`-1.083`, `-0.259`] | 39/16/0 | `-0.186%` | `-0.485%` [`-0.645`, `-0.326`], `4.3e-07` | `-0.318%` |
| RC2 (n=40) | 10,000 | `-0.501%` [`-0.995`, `-0.006`] | 27/12/1 | `-0.171%` | `-0.330%` [`-0.503`, `-0.157`], `0.0011` | `-0.090%` |

Reading:
1. The total-CO2 gap shrinks with a longer search (`-1.18%` → `-0.42%` on the same instances) and
   the distance gap nearly vanishes (`-0.87%` → `-0.13%`): most of the 2,000-iteration "M1 is
   also shorter" effect was search noise in the `M0` arm, as 5.2 suspected. On `C2` both arms
   reach identical routes at 10,000 iterations, so the `C2` gains in 4.3 (including `C207`) were
   noise, not load ordering.
2. The load-ordering signal — lower CO2 per km at nearly the same distance — is stable under the
   longer search (`-0.31%` → `-0.30%`, sign $p = 1.2 \times 10^{-9}$). This is the defensible
   effect of `M1` in this setting.
3. Best-of-5 differences become small (`-0.16%`), so even the robust effect is a fraction of a
   percent at $\delta = 0.124$.

## 7. Verdict

> **Supervisor note (2026-12-15):** the headline numbers below are from the 2,000-iteration runs
> and are inflated by `M0` search noise (§6a). The defensible headline is: on loose-window
> instances, with a 10,000-iteration search, `M1` lowers independently evaluated `EM1` CO2 by
> `0.42%` on average (95 % CI `0.20–0.65%`; `R2` `0.67%`, `RC2` `0.50%`, `C2` `0`), mainly by
> lowering CO2 per km by `0.30%` (95 % CI `0.21–0.38%`) at almost unchanged distance; on
> tight-window instances (`C1`, `RC1`) the effect is about zero. The effect grows with $\delta$
> (§5.3). Status: `VERIFIED` within the tested scope (planar Solomon, homogeneous 5 t truck,
> $\delta = 0.124$); not verified on road networks or heterogeneous fleets.

- **Engineering & Evaluator Parity (`VERIFIED`):** All `1,640` route sets across `E1`, `E1s`, and `E2` are feasible, serve `100/100` orders, and reproduce Java `distance_km`, `co2_em0_kg`, and `co2_em1_kg` in Python `gvrp_eval` within `2.2e-12` relative difference.
- **Scientific Effectiveness (`VERIFIED` within tested Solomon scope; small effect size):** At $\delta = 0.124$, `M1_CO2` reduces independently evaluated `EM1` CO2 by **`-0.644%`** (95% CI `[-0.994%, -0.294%]`, sign $p = 0.00054$) across 56 instance means and **`-0.355%`** (95% CI `[-0.627%, -0.082%]`, sign $p = 0.00145$) under best-of-5-seeds, with **`-0.322%`** pure load-ordering emission-intensity gain ($p = 3.10 \times 10^{-7}$). The true load-reordering effect is **modest (< 1%)** because $\delta = 0.124$ is a gentle slope and tight time windows restrict stop permutations. Under realistic carbon pricing ($\lambda = 1$, $P = 150{,}000\text{ VND/t}$) alongside $c_{\mathrm{km}} = 5000\text{ VND/km}$, load-dependent CO2 pricing (`0.26%` of fuel cost) is too small to meaningfully alter routes; measurable load-reordering emerges only when $\lambda \ge 300\text{–}1000$ or $\delta \ge 0.20$.
