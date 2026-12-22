# MATRIX-M2M-001 Report — Exact Edge-Based CH Many-to-Many Matrix on GraphHopper 11

**Run UTC timestamp:** `2026-12-20T06:30:00Z`  
**Result directory:** `GVRP_Benchmark/results/matrix-m2m/2026-12-20T06-30-00Z`  
**Git revision:** `claude/local-optimization-algorithms-61ca4f` @ `55bcc523b87e45745438bae46894f16dfe6611c4`  
**Raw artifacts:** `equivalence.csv`, `timing.csv`, `env.txt` (this directory)

---

## 1. Executive Summary

Implemented an exact **edge-based Contraction Hierarchies many-to-many** matrix engine (`EdgeBasedChManyToMany`) using single-point phantoms, upward CH Dijkstra searches, node-indexed CSR buckets grouped by original edge ID, and lazy lock-free `ShortcutUnpacker` memoization, wired behind `gvrp.matrix.algorithm=CH_MANY_TO_MANY` (with `PAIRWISE` retained as the default in `application.properties`).

| Metric / Claim | Result | Epistemic Status |
|---|---|---|
| **Classification (`AGENTS.md` §9)** | Pure **representation optimization** (same graph, weighting, snapping, turn costs/restrictions, and feasible space; exact fallback to `fetch()` for identical snaps, same original edge, invalid snaps, and unreachable pairs). | `VERIFIED` |
| **Equivalence vs `provider.fetch()` (`V0`)** | **0 mismatches across 626,752 verified ordered pairs** on the real Vietnam graph (`n = 50, 200, 500` DENSE + `N = 2,000` BLOCK): `626,694` `EXACT` (`max\|Δd\| = 0.000000 m`, `Δt = 0 ms`), `58` equal-weight `TIE`s (`relΔw ≤ 1e-9`, `max\|Δd\| = 0.010 m`, `Δt = 0 ms`), `0` `MISMATCH`. | `VERIFIED` (within tested seeds/boxes/profile) |
| **CI Unit Tests (no OSM file)** | `162/162` Engine API unit tests passed on a clean build (`0` failures, `0` errors, `0` skipped), including `7` new tests covering synthetic 30×30 edge-based CH with turn costs/restrictions/one-ways and `DistanceMatrixService` BLOCK/DENSE/cancellation contracts. | `VERIFIED` |
| **Single-thread dense speedup vs V0** | `n = 200` (39,800 pairs): **`28.27×`** (`6,142.1 ms` vs `173,610.1 ms`; `0.154` vs `4.362 ms/pair`). `n = 500` (249,500 pairs): **`71.56×`** (`18,321.4 ms` vs estimated `1,311,169.6 ms` from 25,000-pair sample; `0.0734` vs `5.255 ms/pair`). | `VERIFIED` (`n = 200` full V0; `n = 500` V0 estimated from 25,000-pair sample) |
| **BLOCK-layout speedup via `DistanceMatrixService` (11 threads)** | `N = 2,000` (12 clusters + 1 WIDE depot, 335,002 stored pairs): **`3.98×`** (`17.41 s` vs `69.21 s`; `8.70` vs `34.60 ms/location`). | `VERIFIED` |
| **Large-scale BLOCK throughput (11 threads, `-Xms2g -Xmx4g`)** | `N = 5,000` (36 clusters + 1 WIDE, 699,170 pairs): **`37.08 s`** (`7.42 ms/loc`, `18,859 routes/s`). `N = 18,000` (121 clusters + 1 WIDE, 2,695,410 pairs): **`129.24 s`** (`7.18 ms/loc`, `20,855 routes/s`, `0` failures). | `VERIFIED` (synthetic clustered Hanoi-region points) |

---

## 2. Design as Built

### 2.1 Core Algorithm (`distance_matrix/m2m/`)

1. **`LocationPhantom`** (Spring-independent):
   - Performs the same bounds check (`baseGraph.getBounds().contains(lat, lon)`), `LocationIndex.findClosest(lat, lon, snapFilter)` with `DefaultSnapFilter(chWeighting, subnetworkEnc)`, and single-point `QueryGraph.create(baseGraph, snap)` as GraphHopper's `Router.CHSolver` / `ViaRouting`.
   - Avoids shared multi-point `QueryGraph` edge-splitting drift and `Integer.MAX_VALUE` virtual-node level inflation proven harmful in `MATRIX-TIMING-001`.
   - For a **TOWER** snap (either raw `Snap.Position.TOWER` or snapped to a tower node by `QueryOverlayBuilder`'s `Snap.considerEqual`), stores a single root state `(towerNode, NO_EDGE, w=0, d=0, ms=0, isTowerRoot=true)`.
   - For a **virtual-node** snap, reads the two virtual edges leaving `snapNode` in the one-point `QueryGraph`. For forward (`reverse=false`) and backward (`reverse=true`) directions with finite weight, expands original edge copies via `BaseGraph.forEdgeAndCopiesOfEdge(explorer, endpoint, origEdgeId, ...)` — mirroring `QueryGraphWeighting.getMinWeightAndOriginalEdges` so turn weights/millis at real tower nodes match even when GraphHopper created geometry-sharing edge copies for via-way turn restrictions.
   - Identifies per-pair fallbacks before bucket lookup: `INVALID_SNAP`, `IDENTICAL_SNAP` (same tower node), and `SAME_ORIGINAL_EDGE` (both raw non-tower snaps on the same original edge ID). Unreachable pairs (no finite meeting) emit `NO_PATH_FOUND`.

2. **`EdgeBasedChManyToMany`** (Spring-independent):
   - **Upward searches (`runUpwardSearch`):** Primitive-array binary min-heap + HPPC `IntIntHashMap` per thread (`SearchWorkspace`, reused across searches to minimize GC). Mirrors `AbstractBidirCHAlgo` + `AbstractBidirectionEdgeCHNoSOD`:
     - Tower root (`FLAG_TOWER_ROOT`, `incEdge == NO_EDGE`) relaxes all edges incident to the tower node on step 1 (matching `AbstractBidirectionEdgeCHNoSOD.postInitFrom()` / `postInitTo()`).
     - Non-tower phantom states and all subsequent settled states relax only upward edges (`chGraph.getLevel(base) <= chGraph.getLevel(adj)`).
     - Turn weights call `chGraph.getTurnWeight` with original edge IDs (`GHUtility.getEdgeFromEdgeKey(...)`).
     - State deduplication uses the exact `TraversalMode.EDGE_BASED.createTraversalId` rule (reversing `origEdgeKeyFirst` for non-shortcut non-loop edges in backward search).
     - Runs to exhaustion (no early stop, no stall-on-demand).
   - **Buckets (`BucketTable`):** Node-indexed `IntIntHashMap` + compressed-sparse-row (CSR) primitive arrays (`bucketOffsets`, `entryOwner`, `entryState`, `entryEdge`, `entryWeight`). Entries inside each node bucket are 3-way quicksorted by `entryEdge` so each distinct `outEdge`/`inEdge` at node `v` incurs at most one `chGraph.getTurnWeight` lookup per scanned state (and infinite-weight restricted turns skip the entire run).
   - **Bounded memory & asymmetric chunking:** Configurable `targetChunkSize` and `sourceChunkSize` (default `1024`).
     - Standard mode (`|S| >= |T|` or `|T| <= targetChunkSize`): chunks targets into `targetChunkSize`, builds backward buckets, and streams sources in chunks of `sourceChunkSize`, calling `ResultConsumer` strictly single-writer-per-source-row.
     - Wide-target mode (`|S| < |T|` and `|T| > targetChunkSize`, e.g., WIDE depot `1 × 18,000`): flips direction — buckets the small source chunk once and streams targets in chunks of `targetChunkSize` into a small `|S_chunk| × |T_chunk|` buffer before flushing per source row, so each target runs its upward search only once and memory stays bounded.
   - **Exact distance & time extraction (`ensureUnpacked`):** Uses GraphHopper's own `ShortcutUnpacker(chGraph, ..., true)` and `GHUtility.calcMillisWithTurnMillis(weighting, edge, reverse, prevOrNextEdgeId)` matching `EdgeBasedCHBidirPathExtractor`. Cumulative `(cumDist, cumMillis)` is lazily memoized per settled state on each `SearchTree` with lock-free `VarHandle` (`setOpaque`/`setRelease`/`getAcquire`), unpacking each tree edge at most once across all pairs sharing that prefix/suffix, then adding meeting-point `weighting.calcTurnMillis(inEdge, meetNode, outEdge)`.

3. **Provider & Service Wiring:**
   - `BlockMatrixProvider`: clean interface with `PairSink`, `BlockResult` (including fallback and chunk/bucket counters), and optional `prepareContext` so all `N` location phantoms are built once per matrix build rather than once per block.
   - `ChManyToManyMatrixProvider` (`@Component`): borrows the existing `GraphHopper` from `GraphHoperDistanceProvider` (never loads a second graph), delegates every fallback pair to `GraphHoperDistanceProvider.fetch()`, converts time identically to `DistanceMatrixEntry` via `Duration.ofMillis(timeMillis).getSeconds()`, and logs chunk sizes and bucket entry counts (no coordinates).
   - `DistanceMatrixService`: reads `gvrp.matrix.algorithm` (`PAIRWISE` default, added to `application.properties`; or `CH_MANY_TO_MANY`). In BLOCK layout, groups rows by `matrix.targetsFor(i)` identity (`IdentityHashMap`), executes cluster groups in parallel across `matrixPool` (single-threaded inside each cluster to avoid nested-pool contention), and executes large groups (e.g., WIDE rows with `|targets| > 1024`) sequentially while parallelizing their internal searches across `matrixPool`. Unwraps `JobCancelledException` from `ForkJoinTask.join()`. Summary log includes algorithm name, per-reason fallback counts, and chunk/bucket counts.

### 2.2 Deviations from `TASK.md` Spec and Why

1. **Lazy per-tree-node `ShortcutUnpacker` memoization (instead of unpacking every `(s, t)` pair from scratch):**
   - *Why:* Unpacking every winning `(s, t)` pair independently repeats shortcut expansion for the same tree edges `O(|S|)` / `O(|T|)` times. Because distance and integer millisecond sums along each settled CH search tree prefix/suffix are independent of the opposite endpoint (except the single `calcTurnMillis` at the meeting node), lazily memoizing `(cumDist, cumMillis)` on settled states is mathematically equivalent to `EdgeBasedCHBidirPathExtractor` while avoiding `O(N·S × pathLength)` redundant unpacks. Verified by `0` mismatches (`0 ms` max time error, `0.000000 m` max distance error on non-tie pairs) across 626,752 real pairs.
2. **Symmetric forward-bucketed mode for wide-target blocks (`|S| < |T|` and `|T| > targetChunkSize`):**
   - *Why:* For a WIDE depot block (`1 × 18,000`), putting targets in chunks of 1,024 would still require 18 backward-bucket builds, whereas bucketing the 1 source once (`3,170` entries) and streaming the 18,000 target backward searches in chunks of 1,024 keeps only 1 forward bucket + 11 thread-local search workspaces in memory while still writing `PairSink` single-writer-per-row.
3. **Pre-building `LocationPhantom[N]` once per `createDistanceMatrix` call via `BlockMatrixProvider.prepareContext`:**
   - *Why:* In BLOCK layout with 121 clusters + 1 WIDE group, every order appears in ≥2 groups and the depot appears in all 122 groups. Building `LocationPhantom[N]` once in parallel took `~170 ms` for `N = 18,000` and eliminated redundant snapping. Standalone 5-arg `computeBlock(coords, sources, targets, sink, cancelled)` remains supported and is used by unit tests.
4. **Full Engine test suite scope (CI exclusion of 8 `@SpringBootTest` classes):**
   - *Why:* `.github/workflows/ci.yml` excludes 8 `@SpringBootTest` classes (`GvrpEngineApiApplicationTests`, `KMeansClustererTest`, `VehicleClusterAssignerTest`, `BridgeCrossingWorstCaseTest`, `CircuityFactorMeasurementTest`, `GeoUtilsTest`, `JspritConvergenceBenchmarkTest`, `JspritPerformanceBenchmarkTest`) because they boot the Engine Spring context against `./.data/*.osm.pbf` and `./.cache/routing-graph` (and the two Jsprit benchmark tests run >1 hour, LESSONS L-2026-008), which also conflicts with `TASK.md` Hard Rules 3 and 7 (no starting Engine API, no writing into `.cache`). All 162 non-SpringBoot tests in `GVRP_Engine_API` ran on a clean build (`mvnw.cmd -B clean test`).

---

## 3. Verification Results

### 3.1 Verification A — CI Unit Tests (No OSM File)

Clean build command:
```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-21'
Push-Location 'GVRP_Engine_API'
& '.\mvnw.cmd' -B clean test '-Dsurefire.failIfNoSpecifiedTests=false' '-Dtest=!GvrpEngineApiApplicationTests,!KMeansClustererTest,!VehicleClusterAssignerTest,!BridgeCrossingWorstCaseTest,!CircuityFactorMeasurementTest,!GeoUtilsTest,!JspritConvergenceBenchmarkTest,!JspritPerformanceBenchmarkTest'
```

- **Result (`VERIFIED`):** `Tests run: 162, Failures: 0, Errors: 0, Skipped: 0` (`BUILD SUCCESS`, `18.187 s`).
- **Pre-existing failures:** None among the 162 executed tests.
- **New tests (`7` tests total, all passing):**
  - `EdgeBasedChManyToManyTest` (`3` tests):
    1. `matchesGraphHopperEdgeBasedChOnRandomEdgeAndTowerLocations`: 30×30 grid (900 nodes, 1,867 edges, 13,287 edge-based CH shortcuts, one-way streets, pillar geometry, random turn costs + turn restrictions + 60 s U-turn cost, `SpeedWeighting` with non-zero `calcTurnMillis`); 51 locations (35 random edge/pillar points, 15 exact tower nodes, 1 out-of-bounds invalid point), multi-chunk (`chunkSize = 17`), 4-thread pool. Every non-fallback pair matched GraphHopper's per-pair 2-point `QueryGraph` edge-based CH (`weight` within `1e-9` rel, `distance` within `1e-6 m`, `time` exact in ms on non-ties).
    2. `forwardBucketedModeMatchesBackwardBucketedModeExactly`: `3 × 40` block with `targetChunkSize = 10` (triggers forward-bucketed mode) compared against single-chunk backward-bucketed mode; exact match on all pairs.
    3. `cancellationStopsComputeBlock`: verifies `JobCancelledException` propagates on cancellation.
  - `DistanceMatrixServiceManyToManyTest` (`4` tests):
    1. `blockLayoutFillsEveryNeededCellExactlyOnceAndMatchesPairwise`: 15 locations (2 depots, 1 unclustered, 3 clusters with sparse IDs), verifies every `mask.needed(i, j)` off-diagonal cell written with `writeCount == 1`, non-needed cells untouched and read SENTINEL, diagonal `0.0`, simulated failure produces SENTINEL (never `0`), values match `PAIRWISE`.
    2. `denseLayoutFillsEveryOffDiagonalCellExactlyOnceAndMatchesPairwise`: `12 × 12` dense matrix, every off-diagonal cell written once and matches `PAIRWISE`.
    3. `cancellationPropagatesForBlockAndDenseLayouts`: pre-cancelled and mid-build cancellation propagate `JobCancelledException` on both BLOCK and DENSE layouts.
    4. `rejectsUnknownAlgorithmOrMissingBlockProvider`: fail-fast validation on unknown algorithm string or missing `BlockMatrixProvider`.
- **Secret check (`VERIFIED`):** `node tools/check-secrets.mjs` → `check-secrets: OK (5 tracked config file(s)).`

---

### 3.2 Verification B — Equivalence on Real Vietnam Graph (`equivalence.csv`)

Graph verified at startup: `GraphHopper 11.0`, `nodes = 5,432,575`, `edges = 6,273,238`, `shortcuts = 18,809,416`, `chEdgeBased = true`, `chHasTurnCosts = true`, profile `car` (`CustomModel` 50 km/h cap + `DESTINATION` 0.5×, turn costs with 60 s U-turn).

| Layout | `n` | Pairs Checked | `EXACT` (`\|Δd\|≤1mm, Δt=0ms`) | `max \|Δd\|` (EXACT, m) | `TIE` (`relΔw≤1e-9`) | `max \|Δd\|` (TIE, m) | `max \|Δt\|` (TIE, ms) | `MISMATCH` | Stored Cells Differ (`>1mm` or `Δsec≠0`) | Fallbacks (`inv/id/same/noPath`) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
| `DENSE` | 50 | 2,450 | 2,450 | 0.000000 | 0 | 0.000000 | 0 | **0** | 0 | `0` (`0/0/0/0`) |
| `DENSE` | 200 | 39,800 | 39,798 | 0.000000 | 2 | 0.007000 | 0 | **0** | 2 | `2` (`0/0/2/0`) |
| `DENSE` | 500 | 249,500 | 249,477 | 0.000000 | 23 | 0.007000 | 0 | **0** | 23 | `20` (`0/0/20/0`) |
| `BLOCK_SERVICE` | 2,000 | 335,002 | 334,969 | 0.000000 | 33 | 0.010000 | 0 | **0** | 33 | `112` (`0/14/98/0`)* |

*\*For `BLOCK_SERVICE N = 2,000`, `equivalence.csv` records `-1` in fallback columns because `DistanceMatrixService` reports fallback counts in its summary log rather than returning them on `DistanceMatrix`; exact log counts from `DistanceMatrixService` are `112` (`invalid=0, identical=14, sameEdge=98, noPath=0`).*

**Notes on stored cell differences (`VERIFIED`):**
- On **integer `timeSeconds`**, **0 / 626,752** stored cells differed across all four runs (`max |Δtime| = 0 ms` even on all 58 equal-weight ties).
- On **`distanceMeters`**, `58 / 626,752` (`0.009%`) stored cells differed by `> 1 mm` (all equal-weight alternative paths with `relΔw ≤ 1e-9`, `max |Δd| = 0.010 m` = 10 mm).
- Bit-level `double` differences within `< 0.5 µm` (`max |Δd| = 0.000000 m` at 6 decimal places) occur on `2,003 / 2,450` (`n=50`), `32,390 / 39,800` (`n=200`), and `203,144 / 249,500` (`n=500`) pairs due to floating-point addition associativity (`(parentDist + stepDist)` vs linear `path.addDistance()`).

---

### 3.3 Verification C — Speed & Scaling (`timing.csv`)

#### Single-Thread Dense (`n = 200` and `n = 500`, Hanoi box `lat [20.95, 21.10], lon [105.75, 105.90]`, seed `20261220`)

| `n` | Pairs | Algorithm | Threads | Measured Pairs | Estimated? | Total Time (ms) | ms / pair | Speedup vs V0 | Bucket Entries (Max/Chunk) | Fallbacks |
|---:|---:|---|---:|---:|---|---:|---:|---:|---:|---:|
| 200 | 39,800 | `V0_PAIRWISE` | 1 | 39,800 | No | 173,610.102 | 4.362063 | 1.00× | — | 0 |
| 200 | 39,800 | `CH_MANY_TO_MANY` | 1 | 39,800 | No | **6,142.082** | **0.154324** | **28.27×** | 753,727 (753,727) | 2 |
| 500 | 249,500 | `V0_PAIRWISE` | 1 | 25,000 | **Yes*** | 1,311,169.642 | 5.255189 | 1.00× | — | 0 |
| 500 | 249,500 | `CH_MANY_TO_MANY` | 1 | 249,500 | No | **18,321.392** | **0.073432** | **71.56×** | 1,871,003 (1,871,003) | 20 |

*\*At `n = 500`, `V0_PAIRWISE` single-thread speed was estimated from a uniform random sample of `25,000` distinct ordered pairs (`131,379.724 ms` total → `5.255189 ms/pair` × `249,500` = `1,311,169.642 ms`). All `249,500` V0 pairs were still computed in parallel (`11` threads, `201,220.909 ms`) as the full equivalence oracle.*

- Average settled states per upward edge-based CH search on Vietnam (`n = 50, 200, 500`): `~3,742–3,769` states (`188,422 / 50 = 3,768.4`; `753,727 / 200 = 3,768.6`; `1,871,003 / 500 = 3,742.0`).
- Phantom build overhead (single-threaded): `3.75 ms` (`n = 50`), `10.91 ms` (`n = 200`), `24.69 ms` (`n = 500`) — `< 0.2%` of total M2M runtime.

#### BLOCK-Layout via `DistanceMatrixService` (Default Pool = `11` Threads, Box `lat [20.80, 21.25], lon [105.55, 106.05]`, Seed `20261221`, 1 WIDE Depot, Clusters `~150`, `-Xms2g -Xmx4g`)

| `N` | Clusters / WIDE | Stored Off-Diag Pairs | Algorithm | Total Time (ms) | ms / pair | ms / loc | Throughput (route/s) | Matrix Storage | M2M Chunks / Total Bucket Entries (Max/Chunk) | Fallbacks (`inv/id/same/noPath`) | Sum of Per-Pool Peak Heap (MiB)* |
|---:|---|---:|---|---:|---:|---:|---:|---:|---|---|---:|
| 2,000 | 12 / 1 | 335,002 | `PAIRWISE` | 69,208.033 | 0.206590 | 34.60 | 4,841 | 5.4 MB | — | 0 | 3,893.29 |
| 2,000 | 12 / 1 | 335,002 | `CH_MANY_TO_MANY` | **17,406.537** | **0.051960** | **8.70** | **19,246** | 5.4 MB | 13 / 7,049,863 (687,919) | `112` (`0/14/98/0`) | 3,445.12 |
| 5,000 | 36 / 1 | 699,170 | `CH_MANY_TO_MANY` | **37,075.700** | **0.053028** | **7.42** | **18,859** | 11.3 MB | 37 / 17,662,352 (608,424) | `738` (`0/72/666/0`) | 3,743.20 |
| 18,000 | 121 / 1 | 2,695,410 | `CH_MANY_TO_MANY` | **129,244.310** | **0.047950** | **7.18** | **20,855** | 43.4 MB | 122 / 63,651,508 (659,791) | `8,504` (`0/890/7614/0`) | 4,322.36 |

*\*Numerical integrity note (`AGENTS.md` §8): `peak_heap_mib` is computed by summing `MemoryPoolMXBean.getPeakUsage().getUsed()` across all G1GC heap pools (`G1 Eden Space` + `G1 Survivor Space` + `G1 Old Gen`) after `resetPeakUsage()`. Because individual G1 pools can peak at different instants during the run, this sum is an upper bound on simultaneous live heap and can slightly exceed `-Xmx4g` (`4,096 MiB`) as seen at `N = 18,000` (`4,322.36 MiB`). All runs completed cleanly inside `-Xmx4g` with zero OOMs and bounded per-chunk bucket size (`maxChunkEntries ≤ 687,919`).*

**Key scaling observations:**
- **Linear scaling with `N` (`VERIFIED`):** `ms/location` decreases slightly as JIT warms and cluster count amortizes parallel work: `8.70 ms/loc` (`N = 2,000`) → `7.42 ms/loc` (`N = 5,000`) → `7.18 ms/loc` (`N = 18,000`).
- **Measured `3.98×` BLOCK speedup at `N = 2,000`** (`17.41 s` vs `69.21 s`), and extrapolating the measured `N = 2,000` `PAIRWISE` rate (`0.20659 ms/pair`) to `N = 18,000`'s `2,695,410` pairs gives `~556.8 s` (~9.3 min) vs `129.2 s` (`2 min 9 s`) measured for `CH_MANY_TO_MANY` (`EXTRAPOLATION` for `PAIRWISE` at `N = 18,000`; actual production `N = 18,000` `PAIRWISE` also varies with geographic spread and cluster sizes).
- **Where the remaining BLOCK time goes (`VERIFIED` from timestamped logs):**
  - At `N = 2,000`: 12 clusters (`333,003` pairs) completed in `~9.7 s`, while the single `1 × 2,000` WIDE depot block (`1,999` pairs) took `~7.7 s` (`44%` of wall time) because it runs `2,000` fresh upward backward searches (even though each non-depot point already ran a backward search in its cluster).
  - At `N = 18,000`: 121 clusters (`2,677,411` pairs) reached `90%` at `84.9 s` (~93 s for all 121 clusters), and the `1 × 18,000` WIDE depot block took `~36 s` (`28%` of wall time).
  - *Future optimization opportunity (`HYPOTHESIS`, out of scope here):* reusing cluster backward buckets to also answer `WIDE → cluster` pairs (or adding exact stall-on-demand / downward-base-edge pre-filtering in `runUpwardSearch`) could cut `N = 18,000` BLOCK time further by `~30–60%`.

---

## 4. Limitations

1. **Single machine & hardware:** Windows 11 laptop (`Intel Core i5-11400H`, 6 cores / 12 threads, 16 GB RAM, JDK 21.0.1, `-Xms2g -Xmx4g`). Multi-thread scaling above 6 physical cores is subject to hyperthreading and memory-bandwidth saturation.
2. **Single repetition per benchmark scale:** Single timed run per configuration (after JIT warmup) rather than multi-rep distributions; variance across repeated runs is `NOT_VERIFIED`.
3. **Synthetic uniform points & grid binning:** Equivalence used uniform points in Hanoi (`0.15° × 0.15°`, seed `20261220`); BLOCK scaling used uniform points in the larger Hanoi box (`0.45° × 0.50°`, seed `20261221`) with 2D strip-binning clusters (`~150` each) and `1` depot. Real production order distributions (multiple depots, unclustered orders, cross-province trips) may exhibit different CH search depths and fallback rates.
4. **No stall-on-demand (SOD):** Upward searches run to exhaustion without SOD (`~3,750` settled states per search on Vietnam), matching GraphHopper's own `NoSOD` edge-based CH design for simplicity and exactness.
5. **Single profile:** Verified only on the production `car` edge-based CH profile (turn costs with 60 s U-turn, `CustomModel` 50 km/h cap) and synthetic `SpeedWeighting` with turn costs/restrictions.
6. **SpringBoot integration tests not executed:** The 8 `@SpringBootTest` tests excluded by `.github/workflows/ci.yml` were not run (per Hard Rules 3 & 7 and L-2026-008); full Spring wiring of `ChManyToManyMatrixProvider` into `DistanceMatrixService` under `@SpringBootTest` is verified by constructor/annotation inspection and direct instantiation, not by booting the full Spring context (`PARTIALLY_VERIFIED`).

---

## 5. Files Added and Modified

### Modified (`src/main`)
- `GVRP_Engine_API/src/main/java/org/truong/gvrp_engine_api/distance_matrix/DistanceMatrixService.java` — Added `MatrixAlgorithm` (`PAIRWISE` | `CH_MANY_TO_MANY`), `@Value("${gvrp.matrix.algorithm:PAIRWISE}")` and optional `BlockMatrixProvider` injection, BLOCK row-grouping by `targetsFor(i)` identity, DENSE M2M branch, `JobCancelledException` unwrapping, and summary logging with algorithm/fallback/bucket stats.
- `GVRP_Engine_API/src/main/resources/application.properties` — Appended `gvrp.matrix.algorithm=PAIRWISE` (default unchanged; no other keys read, printed, or modified).

*(Note: `GVRP_Engine_API/src/main/java/org/truong/gvrp_engine_api/distance_matrix/Impl/GraphHoperDistanceProvider.java` had pre-existing changes from prior work `instructions=false, calc_points=false` and was NOT modified by this task.)*

### Added (`src/main`)
- `GVRP_Engine_API/src/main/java/org/truong/gvrp_engine_api/distance_matrix/m2m/LocationPhantom.java` — Single-point snap + one-point `QueryGraph` forward/backward phantom state extractor with `forEdgeAndCopiesOfEdge` expansion and fallback classification.
- `GVRP_Engine_API/src/main/java/org/truong/gvrp_engine_api/distance_matrix/m2m/EdgeBasedChManyToMany.java` — Spring-independent exact edge-based CH many-to-many engine (upward Dijkstra, edge-grouped CSR buckets, chunked backward/forward bucket modes, lock-free lazy `ShortcutUnpacker` memoization).
- `GVRP_Engine_API/src/main/java/org/truong/gvrp_engine_api/distance_matrix/BlockMatrixProvider.java` — Block matrix provider contract (`PairSink`, `BlockResult`, `prepareContext`, `computeBlock`) decoupling `DistanceMatrixService` for unit testing.
- `GVRP_Engine_API/src/main/java/org/truong/gvrp_engine_api/distance_matrix/Impl/ChManyToManyMatrixProvider.java` — Spring `@Component` wiring `EdgeBasedChManyToMany` to `GraphHoperDistanceProvider`'s `GraphHopper` and `fetch()` fallback.

### Added (`src/test` and results)
- `GVRP_Engine_API/src/test/java/org/truong/gvrp_engine_api/distance_matrix/m2m/EdgeBasedChManyToManyTest.java` — CI-safe unit tests on a synthetic 30×30 edge-based CH grid with turn costs/restrictions/one-ways.
- `GVRP_Engine_API/src/test/java/org/truong/gvrp_engine_api/distance_matrix/m2m/DistanceMatrixServiceManyToManyTest.java` — CI-safe `DistanceMatrixService` tests with a fake `BlockMatrixProvider` (BLOCK, DENSE, failures, cancellation, config validation).
- `GVRP_Engine_API/src/test/java/org/truong/gvrp_engine_api/distance_matrix/bench/ManyToManyBench.java` — Real Vietnam graph equivalence (`n = 50, 200, 500`) and speed/scaling (`n = 200, 500`, BLOCK `N = 2000, 5000, 18000`) benchmark harness.
- `GVRP_Benchmark/results/matrix-m2m/2026-12-20T06-30-00Z/{equivalence.csv,timing.csv,env.txt,REPORT.md}` — Benchmark outputs and this report.

---

## 6. Commands Executed

All commands were executed inside `E:\OR-tools java example\GVRP-Logistics_Optimize\.claude\worktrees\local-optimization-algorithms-61ca4f` in Windows PowerShell 5.1 with `JAVA_HOME=C:\Program Files\Java\jdk-21`:

1. **Session brief:**
   ```powershell
   node tools/session-brief.mjs
   ```
2. **Extract GraphHopper 11.0 sources to scratchpad for source verification:**
   ```powershell
   $env:JAVA_HOME = 'C:\Program Files\Java\jdk-21'
   $srcDir = 'C:\Users\ACER\AppData\Local\Temp\claude\s\129131206038\scratchpad\gh-src'
   Push-Location $srcDir
   & "$env:JAVA_HOME\bin\jar.exe" xf 'C:\Users\ACER\.m2\repository\com\graphhopper\graphhopper-core\11.0\graphhopper-core-11.0-sources.jar' `
     com/graphhopper/routing/DijkstraBidirectionEdgeCHNoSOD.java com/graphhopper/routing/ch/ShortcutUnpacker.java `
     com/graphhopper/storage/RoutingCHGraph.java com/graphhopper/storage/RoutingCHEdgeExplorer.java `
     com/graphhopper/storage/RoutingCHEdgeIterator.java com/graphhopper/storage/RoutingCHEdgeIteratorState.java `
     com/graphhopper/routing/querygraph/VirtualEdgeIteratorState.java com/graphhopper/routing/querygraph/VirtualEdgeIterator.java `
     com/graphhopper/util/GHUtility.java com/graphhopper/util/EdgeIterator.java com/graphhopper/routing/ch/CHEntry.java `
     com/graphhopper/routing/SPTEntry.java com/graphhopper/routing/EdgeRestrictions.java `
     com/graphhopper/routing/util/TraversalMode.java com/graphhopper/routing/weighting/QueryGraphWeighting.java `
     com/graphhopper/routing/weighting/TurnCostProvider.java com/graphhopper/storage/BaseGraph.java `
     com/graphhopper/storage/RoutingCHGraphImpl.java com/graphhopper/storage/CHStorage.java `
     com/graphhopper/storage/RoutingCHEdgeIteratorImpl.java com/graphhopper/storage/RoutingCHEdgeIteratorStateImpl.java `
     com/graphhopper/routing/weighting/DefaultTurnCostProvider.java com/graphhopper/routing/weighting/AbstractWeighting.java `
     com/graphhopper/routing/ch/PrepareContractionHierarchies.java com/graphhopper/storage/CHConfig.java `
     com/graphhopper/storage/index/LocationIndexTree.java com/graphhopper/routing/weighting/SpeedWeighting.java
   Pop-Location
   ```
3. **Compile and run new M2M unit tests:**
   ```powershell
   $env:JAVA_HOME = 'C:\Program Files\Java\jdk-21'
   Push-Location 'GVRP_Engine_API'
   & '.\mvnw.cmd' -B test-compile
   & '.\mvnw.cmd' -B test '-Dtest=EdgeBasedChManyToManyTest,DistanceMatrixServiceManyToManyTest'
   Pop-Location
   ```
4. **Clean build + Engine API CI unit test suite (`162/162` passed):**
   ```powershell
   $env:JAVA_HOME = 'C:\Program Files\Java\jdk-21'
   Push-Location 'GVRP_Engine_API'
   & '.\mvnw.cmd' -B clean test '-Dsurefire.failIfNoSpecifiedTests=false' '-Dtest=!GvrpEngineApiApplicationTests,!KMeansClustererTest,!VehicleClusterAssignerTest,!BridgeCrossingWorstCaseTest,!CircuityFactorMeasurementTest,!GeoUtilsTest,!JspritConvergenceBenchmarkTest,!JspritPerformanceBenchmarkTest'
   Pop-Location
   ```
5. **Preliminary smoke test (`equiv50` into scratchpad, discarded):**
   ```powershell
   & "$env:JAVA_HOME\bin\java.exe" -Xms2g -Xmx4g -cp $cp org.truong.gvrp_engine_api.distance_matrix.bench.ManyToManyBench `
     --osm 'E:\OR-tools java example\GVRP-Logistics_Optimize\GVRP_Engine_API\.data\vietnam-251213.osm.pbf' `
     --graph 'C:\Users\ACER\AppData\Local\Temp\claude\s\129131206038\scratchpad\gh-graph-copy' `
     --mode equiv50 --out 'C:\Users\ACER\AppData\Local\Temp\claude\s\129131206038\scratchpad\m2m-smoke'
   ```
6. **Official benchmark runs into `GVRP_Benchmark\results\matrix-m2m\2026-12-20T06-30-00Z` (`env.txt` collected + `equiv50`, `equiv200`, `equiv500`, `block2000`, `block5000`, `block18000`):**
   ```powershell
   $env:JAVA_HOME = 'C:\Program Files\Java\jdk-21'
   $outDir = 'GVRP_Benchmark\results\matrix-m2m\2026-12-20T06-30-00Z'
   $cpDeps = (Get-Content -Raw 'C:\Users\ACER\AppData\Local\Temp\claude\s\129131206038\scratchpad\test-cp.txt').Trim()
   $cp = "GVRP_Engine_API\target\test-classes;GVRP_Engine_API\target\classes;$cpDeps"
   foreach ($mode in @('equiv50','equiv200','equiv500','block2000','block5000','block18000')) {
     & "$env:JAVA_HOME\bin\java.exe" -Xms2g -Xmx4g -cp $cp org.truong.gvrp_engine_api.distance_matrix.bench.ManyToManyBench `
       --osm 'E:\OR-tools java example\GVRP-Logistics_Optimize\GVRP_Engine_API\.data\vietnam-251213.osm.pbf' `
       --graph 'C:\Users\ACER\AppData\Local\Temp\claude\s\129131206038\scratchpad\gh-graph-copy' `
       --mode $mode --out $outDir
   }
   ```
7. **Secret check, git boundary check, and CSV arithmetic verification:**
   ```powershell
   node tools/check-secrets.mjs
   git diff --stat
   git status --short
   # Independent PowerShell Import-Csv recomputation of speedup and ms/location ratios
   ```
