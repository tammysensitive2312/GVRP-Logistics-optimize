# MATRIX-TIMING-001 Report — Where Does the GraphHopper Matrix Build Spend Its Time?

**Run UTC timestamp:** `2026-12-19T18:17:05Z`  
**Git revision:** `claude/local-optimization-algorithms-61ca4f` @ `55bcc523b87e45745438bae46894f16dfe6611c4` (`git_dirty=true`; untracked benchmark/work-item paths only, zero modifications to `src/main/`, existing tests, or build files)  
**Benchmark harness:** `GVRP_Engine_API/src/test/java/org/truong/gvrp_engine_api/distance_matrix/bench/MatrixTimingBench.java`  
**Raw artifacts:** `results.csv`, `equivalence.csv`, `env.txt` (this directory)

---

## 1. Executive Summary & Hypothesis Verdicts

On the production `car` profile (edge-based Contraction Hierarchies with turn costs, 60 s U-turn cost, `CustomModel` speed limit 50 km/h and `road_access == DESTINATION` 0.5× multiplier, Vietnam OSM graph of 5,432,575 nodes / 6,273,238 edges), **~92.0% of single-threaded `GraphHoperDistanceProvider.fetch()` wall time at `n = 200` is spent inside the edge-based CH shortest-path search (`AStarBidirectionEdgeCHNoSOD.calcPath`)**, not in post-processing or per-pair snapping/QueryGraph construction.

| Hypothesis | Verdict | Epistemic Status | Quantitative Evidence (`n = 200`, 39,800 ordered pairs, 3 reps) |
|---|---|---|---|
| **H1:** A large share of each `fetch()` call is post-processing (path points, turn instructions) that `fetch()` throws away. | **Refuted as a "large share"** (effect is real but small: **6.13%**) | `VERIFIED` (within tested scope) | `V0 - V1` = `11,145.175 ms` mean (`11,192.3 / 10,965.2 / 11,278.0 ms`) = **6.13%** of V0 (`6.14% / 6.03% / 6.20%`). At `n = 50`: `5.65%` (`6.17% / 5.64% / 5.12%`). Disabling `instructions` and `calc_points` is exact (`0` mismatches, `0.000000 m`, `0 ms`) and saves ~6%. |
| **H2:** Re-snapping both points and building a new `QueryGraph` per pair is a significant share. | **Refuted** (**1.90%** total; shared `QueryGraph` actually **slows down** CH by **8.99%** vs V1) | `VERIFIED` (within tested scope) | Direct micro-timing: `SNAP_ONLY` (`79,600` snaps) = `3,181.443 ms` (**1.75%** of V0); `SNAP_AND_QG` (`39,800` × (2 snaps + `QueryGraph` + `QueryRoutingCHGraph`)) = `3,452.441 ms` (**1.90%** of V0; `QueryGraph`+`QueryRoutingCHGraph` alone = `0.15%`). Furthermore, `V1 - V2` is **negative** (`-15,350.996 ms`, `-8.44%` of V0, `-8.99%` of V1): sharing one `QueryGraph` across all 200 snaps makes V2 **slower than V1 and slower than V0** (`+2.31%` vs V0) because 171 `Integer.MAX_VALUE`-level virtual nodes inflate CH search space (`+11.98%` visited nodes over first 100 pairs). |
| **H3:** Snapping once and calling the CH routing algorithm directly on a shared `QueryGraph` gives **exactly** the same distance and time as `fetch()`. | **Refuted for strict bit-exactness at `n = 200`** (`21 / 39,800` pairs differ by `2 ms` and `< 0.001 m`; exact at `n = 50`) | `VERIFIED` (mechanism proven from source + runtime trace) | `n = 50`: `0 / 2,450` mismatches (`max\|Δdist\| = 0.000000 m`, `max\|Δtime\| = 0 ms`). `n = 200`: **`21 / 39,800` mismatches** (`0.053%`) exceeding `\|Δtime\| > 1 ms`, all with `\|Δtime\| = 2 ms` and `\|Δdist\| ∈ [0.0003, 0.000901] m` (`< 1 mm`), `0` failures. Root cause verified: identical physical routes, but unrelated snaps split intermediate base edges into virtual edges whose lengths are recomputed via `DIST_PLANE` (vs `BaseGraph` `DIST_EARTH`) and whose per-edge millisecond rounding splits across extra virtual edges (Section 4). |

---

## 2. Method

### 2.1 Graph & Provider Initialization
- Instantiated production `GraphHoperDistanceProvider` directly, injected private fields `osmFilePath` (`vietnam-251213.osm.pbf`, read-only) and `graphLocation` (isolated copy at `...\scratchpad\gh-graph-copy`) via `org.springframework.test.util.ReflectionTestUtils.setField`, invoked `init()`, and obtained the loaded `GraphHopper` via `getGraphHopper()`.
- Verified at startup: `GraphHopper 11.0`, `nodes = 5,432,575`, `edges = 6,273,238`, profile `car` with CH loaded, `chEdgeBased = true`, `chHasTurnCosts = true`.

### 2.2 Synthetic Points
- Generated with `java.util.Random(20261220L)` uniformly in the Hanoi bounding box `lat ∈ [20.95, 21.10]`, `lon ∈ [105.75, 105.90]`.
- Point acceptance filter: first point accepted iff `provider.fetch(c0, c0)` succeeds; each subsequent point accepted iff both `provider.fetch(c0, c)` and `provider.fetch(c, c0)` succeed.
- Redrawn points: `0` for `n = 50`, `0` for `n = 200`.
- Ordered pairs `(i, j)` with `i ≠ j` traversed in identical row-major order (`i = 0..n-1`, `j = 0..n-1`, `i ≠ j`): `2,450` pairs for `n = 50`, `39,800` pairs for `n = 200`.
- Single-threaded execution; no individual coordinates logged anywhere.

### 2.3 Variants & Timing Boundaries
- **V0 (Baseline, production path):** `provider.fetch(from, to)` unchanged; extracts `e.distanceMeters()` (`m`) and `e.time().toMillis()` (`ms`).
- **V1 (Representation-preserving — disables post-processing):** Identical `GHRequest` to `fetch()` (`profile="car"`, `locale=Locale.ENGLISH`) plus `putHint("instructions", false)` and `putHint("calc_points", false)`; extracts `best.getDistance()` (`m`) and `best.getTime()` (`ms`).
- **V2 (Shared `QueryGraph` + direct edge-based CH):** Timed end-to-end per repetition: (1) snap all `n` points once via `LocationIndex.findClosest` with `DefaultSnapFilter(routingCHGraph.getWeighting(), encodingManager.getBooleanEncodedValue(Subnetwork.key("car")))` (exact filter used by `Router.CHSolver`); (2) build one `QueryGraph.create(baseGraph, snaps)`; (3) build one `CHRoutingAlgorithmFactory(routingCHGraph, queryGraph)` (which wraps `QueryRoutingCHGraph`); (4) for every ordered pair `(i, j)`, instantiate `algoFactory.createAlgo(algoOpts)` (`AStarBidirectionEdgeCHNoSOD`, matching `CHPathCalculator`) with `RouterConfig` defaults and call `calcPath(snapNodes[i], snapNodes[j])`, reading `p.getDistance()` (`m`) and `p.getTime()` (`ms`).
- **V3 (Problem approximation — existing unwired batch provider):** `new BatchGraphHopperMatrixProvider(hopper, "car").computeMatrix(coords, null, null)`. Uses node-based `DijkstraOneToMany` on the base graph (no CH, no turn costs, no turn restrictions). Classified explicitly as a **problem approximation** per `AGENTS.md` §9, not a representation optimization.
- **SNAP_ONLY (Direct H2 snapping micro-benchmark):** For every ordered pair `(i, j)` (`i ≠ j`), calls `locationIndex.findClosest` twice (for `from` and `to`) with the router's `DefaultSnapFilter` (`2 * pairs` calls total, matching V0's exact call count and access order), accumulating a node-ID blackhole to prevent dead-code elimination.
- **SNAP_AND_QG (Direct H2 snap + per-pair `QueryGraph`/`QueryRoutingCHGraph` micro-benchmark):** For every ordered pair `(i, j)` (`i ≠ j`), snaps both endpoints and constructs `QueryGraph.create(baseGraph, Arrays.asList(sFrom, sTo))` and `new QueryRoutingCHGraph(routingCHGraph, qg)` (the full per-pair graph setup V1 performs prior to CH search).
- **SNAP_N_ONCE (Post-run diagnostic, non-CSV):** Snaps all `n` points once (3 reps) and scales by `2 * (n - 1)` to cross-check `SNAP_ONLY` against cache-hot effects.
- **Warmup & repetitions:** All 6 timed routines warmed up once on the first `20` points (`380` ordered pairs) and discarded. Then `3` interleaved repetitions (`rep 1..3`: V0 → V1 → V2 → V3 → SNAP_ONLY → SNAP_AND_QG) timed with `System.nanoTime()`.

### 2.4 Equivalence Metric Definitions
Compared against V0 on every ordered pair `(i, j)` (`i ≠ j`):
- `|Δdistance| = |dist_Vx - dist_V0|` (meters); `|Δtime| = |time_Vx - time_V0|` (milliseconds).
- Pair counted as a mismatch if `|Δdistance| > 0.01 m` or `|Δtime| > 1 ms` or failure status differs.
- Relative deviations averaged over all pairs where both V0 and Vx succeeded (`|Δd| / d_V0` for `d_V0 > 0`, `0` if both `0`; identically for time in `ms`).

---

## 3. Raw Measurements & Time Decomposition

### 3.1 Smoke Test: `n = 50` (2,450 ordered pairs)

Every repetition from `results.csv` (all `failures = 0`; V0/V1/V2 time checksum = `1763617753` across all 3 reps; V3 checksum = `1759617408`):

| Variant | Rep 1 (ms) | Rep 2 (ms) | Rep 3 (ms) | Mean (ms) | Mean (ms/pair) | Share of V0 |
|---|---:|---:|---:|---:|---:|---:|
| **V0** (`fetch()`) | 12,764.367 | 12,597.291 | 12,501.418 | 12,621.025 | 5.151439 | 100.00% |
| **V1** (`instructions=false, calc_points=false`) | 11,977.350 | 11,886.909 | 11,860.835 | 11,908.365 | 4.860557 | 94.35% |
| **V2** (shared `QueryGraph` + edge CH) | 12,046.254 | 12,000.732 | 12,009.263 | 12,018.750 | 4.905612 | 95.23% |
| **V3** (`BatchGraphHopperMatrixProvider`, **approx**) | 2,075.606 | 2,055.440 | 2,080.299 | 2,070.448 | 0.845081 | 16.40% |
| **SNAP_ONLY** (`4,900` snaps) | 226.932 | 226.360 | 227.304 | 226.865 | 0.092598 | 1.80% |
| **SNAP_AND_QG** (`2,450` × (2 snaps + QG + QCH)) | 245.164 | 243.672 | 244.417 | 244.418 | 0.099762 | 1.94% |

V2 internal phase breakdown (`n = 50`):
- Rep 1: `snapN = 2.774 ms`, `qg = 0.128 ms`, `chFactory = 0.122 ms`, `route = 12,043.230 ms`
- Rep 2: `snapN = 2.846 ms`, `qg = 0.111 ms`, `chFactory = 0.125 ms`, `route = 11,997.651 ms`
- Rep 3: `snapN = 2.905 ms`, `qg = 0.095 ms`, `chFactory = 0.119 ms`, `route = 12,006.144 ms`

`SNAP_N_ONCE` diagnostic (`n = 50`, scaled × `2*(50-1) = 98`):
- Rep 1: `2.872 ms` → `281.466 ms` (`2.23%` of V0)
- Rep 2: `2.774 ms` → `271.842 ms` (`2.15%` of V0)
- Rep 3: `2.522 ms` → `247.195 ms` (`1.96%` of V0)

Derived deltas (`n = 50`):
- **Post-processing (`V0 - V1`):** Rep 1 `787.017 ms` (`6.17%`), Rep 2 `710.382 ms` (`5.64%`), Rep 3 `640.583 ms` (`5.12%`); **mean `712.661 ms` (`5.65%` of V0)**.
- **Shared QueryGraph delta (`V1 - V2`):** Rep 1 `-68.904 ms` (`-0.54%`), Rep 2 `-113.823 ms` (`-0.90%`), Rep 3 `-148.428 ms` (`-1.19%`); **mean `-110.385 ms` (`-0.87%` of V0, `-0.93%` of V1 — V2 is slower)**.
- **Residual CH routing (`V1 - SNAP_AND_QG`):** mean `11,663.947 ms` (**`92.42%` of V0**).
- **Visited-nodes diagnostic (first 100 pairs, `astarbi|ch|edge_based|no_sod`):** V1 avg `1,509.1` vs V2 avg `1,578.7` (**`1.0461×`**, `+4.61%`, `47` virtual nodes in `qgAll`).

---

### 3.2 Primary Run: `n = 200` (39,800 ordered pairs)

Every repetition from `results.csv` (all `failures = 0`; V0/V1 time checksum = `29971697178` across all 3 reps; V2 checksum = `29971696567` across all 3 reps; V3 checksum = `29922721624` across all 3 reps):

| Variant | Rep 1 (ms) | Rep 2 (ms) | Rep 3 (ms) | Mean (ms) | Mean (ms/pair) | Share of V0 |
|---|---:|---:|---:|---:|---:|---:|
| **V0** (`fetch()`) | 182,258.436 | 181,778.803 | 181,843.856 | 181,960.365 | 4.571868 | 100.00% |
| **V1** (`instructions=false, calc_points=false`) | 171,066.111 | 170,813.610 | 170,565.849 | 170,815.190 | 4.291839 | 93.87% |
| **V2** (shared `QueryGraph` + edge CH) | 185,607.077 | 186,338.359 | 186,553.123 | 186,166.186 | 4.677542 | 102.31% |
| **V3** (`BatchGraphHopperMatrixProvider`, **approx**) | 10,269.203 | 10,306.363 | 10,290.525 | 10,288.697 | 0.258510 | 5.65% |
| **SNAP_ONLY** (`79,600` snaps) | 3,171.479 | 3,183.661 | 3,189.188 | 3,181.443 | 0.079936 | 1.75% |
| **SNAP_AND_QG** (`39,800` × (2 snaps + QG + QCH)) | 3,451.888 | 3,444.312 | 3,461.124 | 3,452.441 | 0.086745 | 1.90% |

V2 internal phase breakdown (`n = 200`):
- Rep 1: `snapN = 9.111 ms`, `qg = 0.470 ms`, `chFactory = 0.515 ms`, `route = 185,596.981 ms`
- Rep 2: `snapN = 9.155 ms`, `qg = 0.322 ms`, `chFactory = 0.526 ms`, `route = 186,328.356 ms`
- Rep 3: `snapN = 9.501 ms`, `qg = 0.331 ms`, `chFactory = 0.526 ms`, `route = 186,542.765 ms`

`SNAP_N_ONCE` diagnostic (`n = 200`, scaled × `2*(200-1) = 398`):
- Rep 1: `10.038 ms` → `3,995.004 ms` (`2.20%` of V0)
- Rep 2: `9.832 ms` → `3,913.295 ms` (`2.15%` of V0)
- Rep 3: `9.449 ms` → `3,760.821 ms` (`2.07%` of V0)

Derived time decomposition of **V0** (`n = 200`, mean `181,960.365 ms` = `100.00%`):
1. **Post-processing (`V0 - V1`):**
   - Rep 1: `11,192.325 ms` (`6.14%`), Rep 2: `10,965.193 ms` (`6.03%`), Rep 3: `11,278.007 ms` (`6.20%`)
   - **Mean: `11,145.175 ms` (`0.280029 ms/pair`, `6.13%` of V0)**
2. **Per-pair snapping (`SNAP_ONLY`, `79,600` calls to `LocationIndex.findClosest`):**
   - **Mean: `3,181.443 ms` (`0.079936 ms/pair`, `1.75%` of V0)** (upper bound via `SNAP_N_ONCE × 398`: `2.07%–2.20%`)
3. **Per-pair `QueryGraph` + `QueryRoutingCHGraph` creation (`SNAP_AND_QG - SNAP_ONLY`):**
   - **Mean: `270.999 ms` (`0.006809 ms/pair`, `0.15%` of V0)**
   - Combined snap + `QueryGraph` + `QueryRoutingCHGraph` (`SNAP_AND_QG`): **`3,452.441 ms` (`1.90%` of V0)**
4. **Core edge-based CH routing + `Router`/`GHRequest` wrapper (`V1 - SNAP_AND_QG`):**
   - **Mean: `167,362.749 ms` (`4.205094 ms/pair`, `91.98%` of V0)**
5. **Effect of sharing one `QueryGraph` across all 200 points (`V1 - V2`):**
   - Rep 1: `-14,540.966 ms` (`-7.98%` of V0), Rep 2: `-15,524.749 ms` (`-8.54%`), Rep 3: `-15,987.274 ms` (`-8.79%`)
   - **Mean: `-15,350.996 ms` (`-8.44%` of V0, `-8.99%` of V1)** — **net slowdown**, making V2 `2.31%` slower than V0 (`V0 - V2 = -4,205.821 ms`).
   - **Visited-nodes diagnostic (first 100 pairs, `astarbi|ch|edge_based|no_sod`):** V1 avg `1,207.2` vs V2 avg `1,351.9` (**`1.1198×`**, `+11.98%`, `171` virtual nodes in `qgAll`).

**Why V2 is slower than V1 (and gets progressively worse as `n` grows):**
In `QueryRoutingCHGraph.getLevel(int node)` (`QueryRoutingCHGraph.java:113-117`), every virtual node is assigned level `Integer.MAX_VALUE`. Putting all `n` snaps into a single `QueryGraph` inserts `171` maximum-rank virtual nodes (`n = 200`; `47` at `n = 50`) across the Hanoi road network and wraps all adjacent real nodes in `VirtualCHEdgeIterator` (`IntObjectHashMap` lookups + object list iteration instead of primitive array access). During any CH upward search between `(i, j)`, touching a real node adjacent to an unrelated virtual node `k` allows upward transitions into `k` (since `Integer.MAX_VALUE >= level(u)`), expanding extra states (`+4.61%` visited nodes at `n = 50`, `+11.98%` at `n = 200`). That ~10–12% routing overhead completely overwhelms the `1.90%` saved by snapping and building `QueryGraph` once.

### 3.3 Equivalence vs V0 (`equivalence.csv`)

| Variant | `n` | Pairs | Mismatches (`\|Δd\|>0.01 m` or `\|Δt\|>1 ms`) | `max \|Δdist\|` (m) | `max \|Δtime\|` (ms) | `mean rel \|Δdist\|` | `mean rel \|Δtime\|` | Failures | Classification (`AGENTS.md` §9) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---|
| **V1** | 50 | 2,450 | 0 | 0.000000 | 0 | 0.00000000 | 0.00000000 | 0 | Representation optimization (exact) |
| **V2** | 50 | 2,450 | 0 | 0.000000 | 0 | 0.00000000 | 0.00000000 | 0 | Shared-QueryGraph edge CH (0 mismatches at `n=50`) |
| **V3** | 50 | 2,450 | 792 (32.33%) | 349.059000 | 25,129 | 0.00241625 | 0.00240058 | 0 | **Problem approximation** (node-based, no turn costs) |
| **V1** | 200 | 39,800 | 0 | 0.000000 | 0 | 0.00000000 | 0.00000000 | 0 | Representation optimization (exact) |
| **V2** | 200 | 39,800 | **21** (0.053%) | 0.000901 | **2** | 0.00000000 | 0.00000003 | 0 | Shared-QueryGraph edge CH (sub-mm / 2 ms edge-split drift) |
| **V3** | 200 | 39,800 | 10,886 (27.35%) | 438.988000 | 45,449 | 0.00173659 | 0.00174161 | 0 | **Problem approximation** (node-based, no turn costs) |

---

## 4. Investigation of the 21 V2 Mismatches at `n = 200`

At `n = 200`, V2 produced `21` pairs exceeding `|Δtime| > 1 ms` (all with `|Δtime| = 2 ms` and `|Δdist| ≤ 0.000901 m`, zero failures):

- **19 pairs involving point `137`:** `(36→137)`, `(48→137)`, `(50→137)`, `(108→137)`, `(147→137)`, `(160→137)`, `(180→137)`, `(188→137)`, `(192→137)`, and reverse pairs `(137→36)`, `(137→48)`, `(137→50)`, `(137→108)`, `(137→147)`, `(137→151)`, `(137→160)`, `(137→180)`, `(137→188)`, `(137→192)` — all `V2 = V0 - 2 ms`, `|Δdist| = 0.0004 m` (except `(137→36)` with `|Δdist| = 0.0009 m`).
- **2 pairs between points `75` and `87`:** `(75→87)` and `(87→75)` — both `V2 = V0 - 2 ms`, `|Δdist| = 0.0003 m`.

Note also that V2's sum of all `39,800` pair times (`29971696567 ms`) differed from V0 (`29971697178 ms`) by `-611 ms` total across 39,800 pairs — indicating ~569 additional pairs also had `|Δtime| = 1 ms` (within the `≤ 1 ms` tolerance).

### Root-Cause Verification (`VERIFIED`)
Inspected GraphHopper 11.0 source (`QueryOverlayBuilder.java:228`, `DefaultBidirPathExtractor.java:111-116`) and ran a read-only diagnostic (`CheckMismatch.java` in scratchpad) comparing the 2-point `QueryGraph` path (`p2`) against the 200-point `QueryGraph` path (`pAll`) on five mismatching pairs:

| Pair | `p2` (2-pt QG) | `pAll` (200-pt QG) | Real edges on `p2` split by unrelated snaps in `pAll` |
|---|---|---|---|
| `36 → 137` | 98 edges (2 virt), `11451.660601 m`, `824522 ms` | 100 edges (6 virt), `11451.660186 m`, `824520 ms` | Edge `2705296` (snapped by pt `75`, `realDist=127.122 m`), Edge `2705294` (snapped by pt `153`, `realDist=190.567 m`) |
| `137 → 36` | 115 edges (2 virt), `11402.483565 m`, `820976 ms` | 118 edges (8 virt), `11402.482665 m`, `820974 ms` | Edges `2705294` (pt `153`), `2705296` (pt `75`), `2672340` (pt `192`, `realDist=409.26 m`) |
| `50 → 137` | 44 edges (2 virt), `3216.429200 m`, `231582 ms` | 46 edges (6 virt), `3216.428784 m`, `231580 ms` | Edges `2705296` (pt `75`), `2705294` (pt `153`) |
| `75 → 87` | 15 edges (2 virt), `1543.764705 m`, `111152 ms` | 17 edges (6 virt), `1543.764409 m`, `111150 ms` | Edges `2705294` (pt `153`), `2733889` (pt `133`, `realDist=148.679 m`) |
| `87 → 75` | 15 edges (2 virt), `1543.764705 m`, `111152 ms` | 17 edges (6 virt), `1543.764409 m`, `111150 ms` | Edges `2733889` (pt `133`), `2705294` (pt `153`) |

**Mechanism:**
1. Every physical route is identical (`edgeCount` increases by exactly `1` per split real edge, and `virt` increases by `2` per split real edge).
2. In `QueryOverlayBuilder.createEdges()` (`QueryOverlayBuilder.java:228`), virtual sub-edge lengths are computed with `DistancePlaneProjection.DIST_PLANE.calcDistance(basePoints)` (flat-plane projection), whereas `BaseGraph` real edge distances are stored from OSM import using `DIST_EARTH` (spherical projection, millimeter-quantized). Replacing 1 real edge with 2 virtual edges shifts its distance by `~0.0002–0.0005 m`.
3. In `DefaultBidirPathExtractor.onEdge()` (`DefaultBidirPathExtractor.java:114`), each traversed edge adds integer milliseconds (`GHUtility.calcMillisWithTurnMillis(...)`). Splitting 1 real edge into 2 virtual edges replaces one integer-millisecond conversion with two (plus the ~0.2 mm distance change), introducing up to `-1 ms` per split edge. When a route crosses **2 or 3** unrelated snapped edges (such as `2705296` + `2705294` along the corridor serving point `137`), those `1 ms` rounding shifts accumulate to `2 ms`, crossing the `> 1 ms` threshold.

---

## 5. Practical Implications (Not Extrapolated Beyond Scope)

- **Easy exact win (V1):** Passing `instructions=false` and `calc_points=false` in `GraphHoperDistanceProvider.fetch()` is strictly exact (`0` mismatches across `39,800` pairs) and recovers `~6.1%` runtime (`VERIFIED` on this dataset/hardware).
- **Do NOT use a single shared `QueryGraph` for edge-based CH (V2):** It saves `< 2%` setup while adding `+9%` routing cost at `n = 200` (and worsening with `n` as more `Integer.MAX_VALUE`-level virtual nodes pollute the CH graph), plus introduces minor `1–2 ms` / sub-millimeter edge-splitting drift (`VERIFIED` at `n = 50, 200`; worse penalty at larger `n` is an `EXTRAPOLATION` supported by the `+4.6% → +12.0%` visited-node trend).
- **Why edge-based CH costs ~4.2–4.8 ms/pair here:** Each pair visits `~1,200–1,500` edge-based CH states (`AStarBidirectionEdgeCHNoSOD`). Any substantial speedup for exact matrix construction would need to reduce CH query work itself (e.g., many-to-many CH bucket/PHAST/hub-labeling algorithms, or investigating why the `car` CH profile visits ~1,200+ nodes per pair — `HYPOTHESIS`, `NOT_VERIFIED`).
- **V3 (`BatchGraphHopperMatrixProvider`):** Because one-to-many Dijkstra scales as `O(n)` searches rather than `O(n²)`, V3 was `6.10×` faster than V0 at `n = 50` (`0.845 ms/pair`) and `17.69×` faster at `n = 200` (`0.259 ms/pair`). However, it is a **problem approximation** (`27.35%` of pairs deviate at `n = 200`, up to `439 m` and `45.4 s` because it ignores turn costs and turn restrictions); its downstream effect on VRP solution quality and feasibility is `NOT_VERIFIED`.

---

## 6. Limitations

1. **Single machine & OS:** Windows 11 laptop (`Intel Core i5-11400H`, 6C/12T, 16 GB RAM, JDK 21.0.1); absolute latencies and cache behavior may differ on server hardware.
2. **Single thread:** Production `DistanceMatrixService` runs in a multi-threaded `ForkJoinPool`; thread contention, memory-bandwidth saturation, and GC behavior under parallel load are `NOT_VERIFIED` here.
3. **Synthetic uniform points:** Uniformly sampled inside a single `0.15° × 0.15°` Hanoi box (`~16 km × 16 km`), not real depot/order spatial clusters or inter-city distances. Short intra-city trips vs long cross-city trips affect CH search depth and relative post-processing share.
4. **Small `n` relative to production:** Tested `n = 50` (`2,450` pairs) and `n = 200` (`39,800` pairs), whereas production jobs reach `n = 1,000–50,000` (with block-diagonal clustering). Scaling of V2's virtual-node penalty and V3's one-to-many cost to `n ≥ 1,000` is `EXTRAPOLATION` / `NOT_VERIFIED`.
5. **Single seed and single GraphHopper profile:** Seed `20261220` only, and only the current `car` CH profile (`turnCostsConfig` u-turn = 60 s, `CustomModel` speed cap 50 km/h).
6. **Shared-QueryGraph CH correctness at higher density:** Zero routing failures occurred at `n = 200`, but whether high virtual-node density (`n ≫ 200`) could ever cause suboptimal paths or failures in `QueryRoutingCHGraph` is `NOT_VERIFIED`.

---

## 7. Commands Executed

All commands were executed from the worktree root `E:\OR-tools java example\GVRP-Logistics_Optimize\.claude\worktrees\local-optimization-algorithms-61ca4f` in Windows PowerShell 5.1 with `JAVA_HOME=C:\Program Files\Java\jdk-21`:

1. **Session brief (read-only):**
   ```powershell
   node tools/session-brief.mjs
   ```
2. **Extract GraphHopper 11.0 sources to scratchpad for API verification:**
   ```powershell
   $env:JAVA_HOME = 'C:\Program Files\Java\jdk-21'
   $srcDir = 'C:\Users\ACER\AppData\Local\Temp\claude\s\129131206038\scratchpad\gh-src'
   New-Item -ItemType Directory -Force -Path $srcDir | Out-Null
   Push-Location $srcDir
   & "$env:JAVA_HOME\bin\jar.exe" xf 'C:\Users\ACER\.m2\repository\com\graphhopper\graphhopper-core\11.0\graphhopper-core-11.0-sources.jar' `
     com/graphhopper/GraphHopper.java com/graphhopper/routing/Router.java com/graphhopper/routing/ViaRouting.java `
     com/graphhopper/routing/CHPathCalculator.java com/graphhopper/routing/PathCalculator.java com/graphhopper/routing/FlexiblePathCalculator.java `
     com/graphhopper/routing/ch/CHRoutingAlgorithmFactory.java com/graphhopper/routing/ch/RoutingCHGraphImpl.java `
     com/graphhopper/routing/querygraph/QueryGraph.java com/graphhopper/routing/querygraph/QueryRoutingCHGraph.java `
     com/graphhopper/routing/Path.java com/graphhopper/util/PathMerger.java `
     com/graphhopper/routing/AStarBidirectionEdgeCHNoSOD.java com/graphhopper/routing/AbstractBidirectionEdgeCHNoSOD.java `
     com/graphhopper/routing/AbstractBidirCHAlgo.java com/graphhopper/routing/AbstractBidirAlgo.java `
     com/graphhopper/routing/RouterConfig.java com/graphhopper/routing/querygraph/QueryOverlayBuilder.java `
     com/graphhopper/routing/ch/EdgeBasedCHBidirPathExtractor.java com/graphhopper/routing/DefaultBidirPathExtractor.java `
     com/graphhopper/routing/weighting/custom/CustomWeighting.java
   Pop-Location
   ```
3. **Compile test classes and export test classpath to scratchpad:**
   ```powershell
   $env:JAVA_HOME = 'C:\Program Files\Java\jdk-21'
   $cpFile = 'C:\Users\ACER\AppData\Local\Temp\claude\s\129131206038\scratchpad\test-cp.txt'
   Push-Location 'GVRP_Engine_API'
   & '.\mvnw.cmd' -q test-compile
   & '.\mvnw.cmd' -q dependency:build-classpath -DincludeScope=test "-Dmdep.outputFile=$cpFile"
   Pop-Location
   ```
4. **Collect environment metadata (`env.txt`):**
   ```powershell
   git rev-parse HEAD; git branch --show-current; git status --short
   & 'C:\Program Files\Java\jdk-21\bin\java.exe' -version
   Get-CimInstance Win32_Processor | Select-Object Name, NumberOfCores, NumberOfLogicalProcessors, MaxClockSpeed
   Get-CimInstance Win32_OperatingSystem | Select-Object Caption, Version, TotalVisibleMemorySize, FreePhysicalMemory
   Get-CimInstance Win32_ComputerSystem | Select-Object TotalPhysicalMemory
   ```
5. **Preliminary smoke test in scratchpad (`n = 50`, discarded; verified harness before official run):**
   ```powershell
   & "$env:JAVA_HOME\bin\java.exe" -cp $cp org.truong.gvrp_engine_api.distance_matrix.bench.MatrixTimingBench `
     --osm 'E:\OR-tools java example\GVRP-Logistics_Optimize\GVRP_Engine_API\.data\vietnam-251213.osm.pbf' `
     --graph 'C:\Users\ACER\AppData\Local\Temp\claude\s\129131206038\scratchpad\gh-graph-copy' `
     --n 50 --seed 20261220 --out 'C:\Users\ACER\AppData\Local\Temp\claude\s\129131206038\scratchpad\smoke-out'
   ```
6. **Official `n = 50` benchmark run (wrote `n = 50` rows to `results.csv` and `equivalence.csv`):**
   ```powershell
   $env:JAVA_HOME = 'C:\Program Files\Java\jdk-21'
   Push-Location 'GVRP_Engine_API'; & '.\mvnw.cmd' -q test-compile; Pop-Location
   $outDir = 'GVRP_Benchmark\results\matrix-timing\2026-12-19T18-17-05Z'
   $cpDeps = (Get-Content -Raw 'C:\Users\ACER\AppData\Local\Temp\claude\s\129131206038\scratchpad\test-cp.txt').Trim()
   $cp = "GVRP_Engine_API\target\test-classes;GVRP_Engine_API\target\classes;$cpDeps"
   & "$env:JAVA_HOME\bin\java.exe" -Xms2g -Xmx4g -cp $cp org.truong.gvrp_engine_api.distance_matrix.bench.MatrixTimingBench `
     --osm 'E:\OR-tools java example\GVRP-Logistics_Optimize\GVRP_Engine_API\.data\vietnam-251213.osm.pbf' `
     --graph 'C:\Users\ACER\AppData\Local\Temp\claude\s\129131206038\scratchpad\gh-graph-copy' `
     --n 50 --seed 20261220 --out $outDir
   ```
7. **Official `n = 200` benchmark run (appended `n = 200` rows to `results.csv` and `equivalence.csv`):**
   ```powershell
   $env:JAVA_HOME = 'C:\Program Files\Java\jdk-21'
   $outDir = 'GVRP_Benchmark\results\matrix-timing\2026-12-19T18-17-05Z'
   $cpDeps = (Get-Content -Raw 'C:\Users\ACER\AppData\Local\Temp\claude\s\129131206038\scratchpad\test-cp.txt').Trim()
   $cp = "GVRP_Engine_API\target\test-classes;GVRP_Engine_API\target\classes;$cpDeps"
   & "$env:JAVA_HOME\bin\java.exe" -Xms2g -Xmx4g -cp $cp org.truong.gvrp_engine_api.distance_matrix.bench.MatrixTimingBench `
     --osm 'E:\OR-tools java example\GVRP-Logistics_Optimize\GVRP_Engine_API\.data\vietnam-251213.osm.pbf' `
     --graph 'C:\Users\ACER\AppData\Local\Temp\claude\s\129131206038\scratchpad\gh-graph-copy' `
     --n 200 --seed 20261220 --out $outDir
   ```
8. **Root-cause diagnostic for the 21 V2 mismatches (`CheckMismatch.java`, compiled and run from scratchpad):**
   ```powershell
   & "$env:JAVA_HOME\bin\javac.exe" -proc:none -cp $cp 'C:\Users\ACER\AppData\Local\Temp\claude\s\129131206038\scratchpad\CheckMismatch.java'
   & "$env:JAVA_HOME\bin\java.exe" -cp $cp CheckMismatch `
     'E:\OR-tools java example\GVRP-Logistics_Optimize\GVRP_Engine_API\.data\vietnam-251213.osm.pbf' `
     'C:\Users\ACER\AppData\Local\Temp\claude\s\129131206038\scratchpad\gh-graph-copy'
   ```
9. **Independent arithmetic recomputation from `results.csv` (PowerShell `Import-Csv`)** and final `git status` / `git diff` boundary verification.
