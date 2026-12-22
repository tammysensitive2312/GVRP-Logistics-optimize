# Task — MATRIX-M2M-001: exact many-to-many matrix on GraphHopper's edge-based CH

Assigned to: Antigravity agent (`agy`, model `gemini-4-neon-high`), 2026-12-20.
Authorized by the user in the Claude Code session of 2026-12-20 ("tôi giao quyền điều khiển cho bạn, làm sao để chạy được
bài toán lớn, cải thiện performance"), which authorizes implementation in `GVRP_Engine_API/src/main` for this task.
Reviewer: Claude Code. It will re-read your code, re-run your harness and re-check every number. Measure; do not summarize.

Follow `AGENTS.md` in full, especially §8 (numerical integrity), §9 (representation vs approximation), §10 (never claim
unperformed verification), §14 (never modify, skip or weaken existing tests) and §15 (security). Files are written in English.

## Background (measured in MATRIX-TIMING-001, read it first)

`GVRP_Benchmark/results/matrix-timing/2026-12-19T18-17-05Z/REPORT.md` and
`GVRP_Engine_API/src/test/java/org/truong/gvrp_engine_api/distance_matrix/bench/MatrixTimingBench.java`.

- The matrix is built by `DistanceMatrixService` calling `GraphHoperDistanceProvider.fetch(from, to)` once per needed pair.
  Each call is a full `GraphHopper.route()`; ~92 % of its 4.5 ms is one edge-based CH query (profile `car`, turn costs,
  U-turn 60 s). Snapping + QueryGraph are ~2 %. `fetch()` now sets `instructions=false, calc_points=false` (already done,
  do not revert).
- Large jobs use the BLOCK layout (`BlockDiagonalCostMatrix`): cells needed = same-cluster pairs (clusters of ~150,
  `AppConstant.CLUSTER_TARGET_SIZE`) plus full rows/columns for WIDE locations (depots, unclustered orders).
  `matrix.targetsFor(i)` returns the same array for every row of a cluster (`targetsByCluster[c]`) and `allTargets` for
  WIDE rows. An 18 000-order job needs ~2.7 M pairs ≈ 25 min on 11 threads today.
- Snapping every point once into one shared QueryGraph (variant V2) was *slower* and changed times by up to 2 ms, because
  extra virtual nodes split edges and get CH level `Integer.MAX_VALUE`. Do not use a shared multi-point QueryGraph.

## Goal

Compute, for a set of sources × a set of targets, **the same distance and time `fetch()` returns**, with
one upward CH search per source and per target instead of one bidirectional query per pair (the classic CH
many-to-many / bucket method, Knopp et al. 2007), adapted to GraphHopper 11's **edge-based** CH with turn costs.
This is a *representation* change (AGENTS.md §9): same graph, same weighting, same snapping, same turn costs. Anything
that changes the feasible space or the cost of a pair is out of scope.

## Hard rules (security and scope)

1. Work only inside this worktree: `E:\OR-tools java example\GVRP-Logistics_Optimize\.claude\worktrees\local-optimization-algorithms-61ca4f`.
2. Do **not** read, print or copy: any `application*.properties` beyond the keys `graphhopper.osm.file`,
   `graphhopper.graph.location` and `gvrp.matrix.*`, any `.env*`, `00_env.bat`, anything under `GVRP_Benchmark/datasets/`
   or `GVRP_Benchmark/instances/`, `.mcp.json`, or files under `C:\Users\ACER` other than `C:\Users\ACER\.m2\repository`
   (read-only, library sources) and the scratchpad below.
3. No database, no starting the Engine/Entry API, no network except Maven resolving already-declared dependencies.
4. **May modify:** `GVRP_Engine_API/src/main/java/org/truong/gvrp_engine_api/distance_matrix/**` and
   `GVRP_Engine_API/src/main/resources/application.properties` (only to add a new `gvrp.matrix.algorithm` key; do not
   touch or print other keys). **May add:** new test files and new bench classes under `src/test/java`.
   **Must not:** modify, rename, skip or weaken any existing test; change `pom.xml`, add dependencies or plugins; touch
   other packages (`service/`, `clustering/`, controllers, security). HPPC (`com.carrotsearch.hppc`) already comes with
   graphhopper-core and may be used.
5. No commit, push, branch switch or `git stash`.
6. Synthetic coordinates only. Never log coordinates (beyond seed and bounding box) or any customer data (§15 logging rule).
7. Never write into `E:\OR-tools java example\GVRP-Logistics_Optimize\GVRP_Engine_API\.cache`. Use the graph copy below.
8. Do not swallow exceptions that must propagate; no fake-success fallbacks. `JobCancelledException` must still stop a build.

## Environment

- `JAVA_HOME=C:\Program Files\Java\jdk-21` for every Maven/Java command (machine default is stale; LESSONS L-2026-007).
- Maven wrapper `GVRP_Engine_API\mvnw.cmd`, run inside `GVRP_Engine_API`. Another Maven run may be using `target/`; if a
  build fails with a locked file, wait and retry rather than deleting `target/`.
- Graph copy: `C:\Users\ACER\AppData\Local\Temp\claude\s\129131206038\scratchpad\gh-graph-copy`
- OSM file (read-only, only checked for existence): `E:\OR-tools java example\GVRP-Logistics_Optimize\GVRP_Engine_API\.data\vietnam-251213.osm.pbf`
- GraphHopper 11.0 sources: `C:\Users\ACER\.m2\repository\com\graphhopper\graphhopper-core\11.0\graphhopper-core-11.0-sources.jar`.
  A partial extraction exists in `...\scratchpad\gh-src`; extract more there as needed, never into the repo.
  Classes to study: `Router`, `ViaRouting` (snap filter and snap preventions), `CHRoutingAlgorithmFactory`,
  `AbstractBidirCHAlgo`, `AbstractBidirectionEdgeCHNoSOD`, `DijkstraBidirectionEdgeCHNoSOD`, `EdgeBasedCHBidirPathExtractor`,
  `ShortcutUnpacker`, `RoutingCHGraph`, `RoutingCHEdgeExplorer`, `QueryGraph`, `QueryRoutingCHGraph`, `GHUtility.calcMillisWithTurnMillis`.

## Design (required unless the sources prove a point wrong — then document why in REPORT.md)

### 1. Core algorithm, independent of Spring: `distance_matrix/m2m/EdgeBasedChManyToMany` (name may vary)

Inputs: `BaseGraph`, `RoutingCHGraph` (edge-based), `Weighting` (the CH graph's), and per location a precomputed
**phantom** (below). Output per (source, target): weight, distance (m, double), time (ms, long), or "not found".

- **Phantoms instead of a shared QueryGraph.** For each location, snap exactly as `ViaRouting`/`Router` do for profile `car`
  (same snap filter, same snap preventions defaults, same `LocationIndex`). Build a QueryGraph containing **only that one
  snap** and read the virtual edges leaving/entering its virtual node. A forward phantom is a list of initial states
  `(baseNode, incomingOrigEdgeKey, weight, distance, millis)`; a backward phantom is
  `(baseNode, outgoingOrigEdgeKey, weight, distance, millis)`. Use the original edge key that `QueryRoutingCHGraph` /
  `QueryGraph` would use for turn costs on that virtual edge. Skip directions with infinite weight. A snap of type TOWER
  yields one state at that node with "no edge" (no turn cost on the first/last edge), mirroring how GraphHopper treats it.
- **Upward searches.** Forward: multi-source Dijkstra from the forward phantom states over the CH graph, relaxing only
  upward edges exactly as GraphHopper's edge-based CH query does (same level filter, same turn weights via
  `RoutingCHGraph.getTurnWeight` with orig edge keys first/last, same handling of shortcuts). Run it to exhaustion (no
  early stop). Backward: the mirror image on the backward/in explorer from the backward phantom. Keep for each settled
  state a parent pointer so the path can be unpacked later. Stall-on-demand is optional; correctness first.
- **Meeting / join.** A path meets at a node `v` where a forward state arrives via orig edge key `a` and a backward state
  leaves via orig edge key `b`: `w = wf + turnWeight(a, v, b) + wb` (with "no edge" ⇒ no turn weight). Mirror exactly how
  `AbstractBidirectionEdgeCHNoSOD.updateBestPath` combines the two directions, including its special cases. Use the bucket
  scheme: put every backward state of every target into `bucket[v]`, then scan buckets for each forward state.
  Keep the best (minimum weight) per (s,t). On equal weight, any choice is valid but count ties (see equivalence).
- **Distance and time.** For the winning (s,t) unpack both halves to original edges with GraphHopper's own
  `ShortcutUnpacker`, summing `edge.getDistance()` and `GHUtility.calcMillisWithTurnMillis(weighting, edge, reverse, prev)`
  in path order exactly as `EdgeBasedCHBidirPathExtractor` does, then add the phantom pieces (virtual-edge distance and
  millis) and the turn millis at the two junctions between virtual and real edges. Compute time as GraphHopper does; the
  matrix stores `Duration.ofMillis(ms).getSeconds()` (integer seconds, truncated) via `DistanceMatrixEntry`.
- **Fall back to `GraphHoperDistanceProvider.fetch()`** (so the result is by construction identical) for: source and target
  snapped onto the same original edge, identical snaps, and pairs with no meeting found (so the existing failure ⇒
  SENTINEL semantics stay exactly as today). Count fallbacks per reason.
- **Memory bound.** Process targets in chunks (configurable, default 1024) and sources in chunks so a block with 18 000
  targets never holds all search spaces at once. Log (no coordinates) chunk sizes and bucket entry counts.
- Thread safety: one search object per thread; GraphHopper's graph/index reads are shared and read-only.

### 2. Provider: `distance_matrix/Impl/ChManyToManyMatrixProvider` (Spring `@Component`)

Gets `GraphHopper` from `GraphHoperDistanceProvider` (do not load a second graph) and uses its `fetch()` for fallbacks.
API (name may vary): `void computeBlock(List<OptCoordinates> coords, int[] sources, int[] targets, PairSink sink,
BooleanSupplier cancelled)` where `sink.put(i, j, distanceMeters, timeSeconds)` / `sink.failed(i, j, reason)`. Check
`cancelled` regularly and throw `JobCancelledException` like the existing code.

### 3. Wiring in `DistanceMatrixService`

- New property `gvrp.matrix.algorithm` = `PAIRWISE` (current behaviour, **default for now**) or `CH_MANY_TO_MANY`.
  Add the key with value `PAIRWISE` to `application.properties` next to the other `gvrp.matrix.*` key if one exists.
- BLOCK layout: group rows by their `targetsFor(i)` array (one group per cluster, one for WIDE rows), call `computeBlock`
  per group on the existing `matrixPool` (groups in parallel; inside large groups parallelize the searches on the same
  pool). Write cells with `matrix.put` respecting its single-writer-per-row rule (BlockDiagonalCostMatrix javadoc).
  Every cell PAIRWISE would compute must be written; `i == j` handled as today.
- DENSE layout: one group, sources = targets = all.
- Keep progress/summary logs; add the algorithm name and fallback counts to the summary line.

## Verification you must perform

### A. Unit tests that run in normal CI (no OSM file)

New test class(es) under `src/test/java/.../distance_matrix/m2m/`: build a small synthetic GraphHopper graph in code
(e.g. a random grid of ~30×30 nodes with some one-way edges and turn restrictions/costs, as GraphHopper's own tests do),
prepare **edge-based CH** for it, then for many random source/target locations (on edges and on tower nodes) assert
that the many-to-many result equals GraphHopper's own edge-based bidirectional CH route (weight, distance within 1e-6 m,
time in ms exactly), except pairs routed through the documented fallback. Also a `DistanceMatrixService` test with a
fake block provider proving every needed cell of a BLOCK and a DENSE matrix is filled exactly once and cancellation
propagates. Run the full Engine test suite and report pass/fail counts; pre-existing failures must be listed by name and
not "fixed".

### B. Equivalence on the real Vietnam graph (bench class with `main`, not a JUnit test)

`src/test/java/.../distance_matrix/bench/ManyToManyBench.java`, obtaining GraphHopper exactly like `MatrixTimingBench`.
Points: same generator as MatrixTimingBench (Hanoi box lat 20.95–21.10, lon 105.75–105.90, seed 20261220, same redraw
rule), n = 50, 200 and 500. Compare every ordered pair against V0 = `provider.fetch()`:

- `EXACT`: |Δdistance| ≤ 0.001 m and Δtime_ms = 0.
- `TIE`: weights equal within 1e-9 relative but distance/time differ (another equally short path). Report count and max Δ.
- `MISMATCH`: anything else. **Target: 0.** If not 0, investigate and fix before reporting success; list examples by pair
  index (no coordinates).
- Also compare the stored values (`distanceMeters`, integer `timeSeconds`) and report how many stored cells differ.

### C. Speed

Single thread at n = 200 and 500: total ms and ms/pair vs V0 (V0 at n = 500 may be estimated from a random sample of
≥ 20 000 pairs; say so). Then a BLOCK-layout run through `DistanceMatrixService` with both algorithms, synthetic
clustered points in a larger box (lat 20.80–21.25, lon 105.55–106.05), clusters of ~150 built by simple k-means or grid
binning in the bench, 1 depot as WIDE, N = 2 000 (PAIRWISE fully, compare every stored cell) and N = 5 000 and 18 000
(CH_MANY_TO_MANY only; report time and peak heap). Use the default pool size; report it.

## Outputs

`GVRP_Benchmark/results/matrix-m2m/<UTC timestamp>/`: `equivalence.csv`, `timing.csv`, `env.txt` (git HEAD, `git status
--short`, JDK, CPU, cores, RAM, GH version, seeds), `REPORT.md` (design as built, deviations from this spec and why,
raw numbers, epistemic labels, limitations, every command run, list of every file added or modified with reason).

## When done

Reply with exactly one line: the result directory and `OK` or `BLOCKED: <reason>`. If blocked, write what you tried and the
exact error into `REPORT.md`, keep the code compiling, and stop.
