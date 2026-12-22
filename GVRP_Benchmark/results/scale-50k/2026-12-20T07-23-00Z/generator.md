# Synthetic Request Generator Specification (`SCALE-50K-001`)

Implementation: `GVRP_Engine_API/src/test/java/org/truong/gvrp_engine_api/bench/ScaleBench.java`.

## Parameters

| Parameter | Value | Notes |
|---|---|---|
| Bounding box | `lat ∈ [20.80, 21.25]`, `lon ∈ [105.55, 106.05]` | Hanoi region (~50 km × 52 km) |
| Snapping validity filter | `DefaultSnapFilter(chGraph.getWeighting(), Subnetwork.key("car"))` via `LocationIndex.findClosest` | Points failing to snap onto the main `car` subnetwork are redrawn (same rule as `ManyToManyBench`) |
| Depots (4 fixed, in-box) | Depot 1 `(21.055, 105.770)` (NW), Depot 2 `(21.045, 105.885)` (NE), Depot 3 `(20.965, 105.765)` (SW), Depot 4 `(20.960, 105.865)` (SE) | Verified valid on `car` subnetwork at startup |
| Orders (`N`) | Uniform `(lat, lon)` in box, `Random(seed)` | `seed` = instance seed (`1..5`); identical request passed to both `MONOLITHIC` and `CLUSTER_PARALLEL` (verified by `request_sha256`) |
| Order demand | Uniform integer in `[1, 5]` units (`mean = 3.0`) | `1 + rng.nextInt(5)` |
| Order service time | Uniform integer in `[3, 5]` minutes (`mean = 4.0`) | `3 + rng.nextInt(3)` |
| Order time windows | `08:00:00` – `20:00:00` (12 hours) | Matches vehicle shift (`earliestStart = 08:00`, `maxDuration = 12.0 h`) so feasible routes are not artificially time-window starved |
| Order priority / skills | `priority = null` (jsprit default `2`), no required/LEZ skills | Standard unconstrained fleet skills |
| Fleet size (`V`) | `ceil(N / 60)` vehicles | Round-robin across the 4 depots (`startDepotId == endDepotId`) and alternating between the 2 vehicle types (`50%` Type 1, `50%` Type 2) |
| Vehicle Type 1 (`SMALL_DIESEL_TRUCK`) | `capacity = 230`, `fixedCost = 120,000 VND`, `costPerKm = 4,500 VND/km`, `costPerHour = 45,000 VND/h`, `emissionFactor = 260.0 g CO2/km`, `maxDistance = 300.0 km`, `maxDuration = 12.0 h` | Higher fuel & CO2 cost, slightly higher capacity & range |
| Vehicle Type 2 (`ELECTRIC_VAN`) | `capacity = 202`, `fixedCost = 140,000 VND`, `costPerKm = 2,200 VND/km`, `costPerHour = 45,000 VND/h`, `emissionFactor = 55.0 g CO2/km`, `maxDistance = 220.0 km`, `maxDuration = 12.0 h` | Lower fuel & CO2 cost, higher fixed cost, shorter range |
| Fleet capacity ratio | Mean capacity = `(230 + 202) / 2 = 216.0` vs mean vehicle demand `60 × 3.0 = 180.0` → **`totalCapacity / totalDemand ≈ 1.20`** | Checked per instance in console output and `runs.csv` |
| Objective weights | `costWeight = 0.7`, `co2Weight = 0.3` | Standard green weighted objective |
| Solver config | `maxIterations = 2000`, `numThreads = 1`, `seed = instanceSeed`, `enableParetoAnalysis = false` | Runtime cap = `7,200 s` (`EngineLimits.DEFAULT_MAX_RUNTIME_SECONDS`) |
| Matrix algorithm | `CH_MANY_TO_MANY` (D2 default), `gvrp.matrix.parallelism = 0` (`11` threads on 6C/12T) | Same matrix path for both modes |
| Cluster solver parallelism | `gvrp.solve.cluster-parallelism = 0` (`11` threads on 6C/12T) | Used by `CLUSTER_PARALLEL` solve and D3 parallel `fillLegGeometry` |

## Limitations

- Synthetic uniform spatial distribution and uniform `[1, 5]` demands do not represent real customer clustering, narrow delivery time windows, or multi-skill/LEZ constraints in production branches.
