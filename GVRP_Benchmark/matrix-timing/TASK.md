# Task — MATRIX-TIMING-001: where does the GraphHopper matrix build spend its time?

Assigned to: Antigravity agent (`agy`, model `gemini-4-neon-high`), 2026-12-20.
Authorized by the user in the Claude Code session of 2026-12-20 ("bạn có thể sử dụng agy để làm các thí nghiệm"; skip-permissions approved for this run).
Reviewer: Claude Code (will independently re-check your code and numbers; do not summarize instead of measuring).

Follow `AGENTS.md` in full, especially §8 (numerical integrity), §9 (representation vs approximation), §10 (never claim
unperformed verification), §14 (do not touch existing tests) and §15 (security). Communication language for files: English.

## Question

The Engine builds its distance/time matrix by calling `GraphHoperDistanceProvider.fetch(from, to)` once per pair
(`GVRP_Engine_API/src/main/java/org/truong/gvrp_engine_api/distance_matrix/DistanceMatrixService.java`), and each call is a
full `GraphHopper.route(GHRequest)` (`.../distance_matrix/Impl/GraphHoperDistanceProvider.java`). Hypotheses to test:

- H1: a large share of each call is post-processing that `fetch()` throws away (path points, turn instructions).
- H2: re-snapping both points and building a new `QueryGraph` per pair is a significant share.
- H3: snapping once and calling the CH routing algorithm directly gives **exactly the same** distance and time as `fetch()`.

## Hard rules (security and scope)

1. Work only inside this worktree: `E:\OR-tools java example\GVRP-Logistics_Optimize\.claude\worktrees\local-optimization-algorithms-61ca4f`.
2. Do **not** read, print or copy: any `application*.properties` beyond the two keys named below, any `.env*`, `00_env.bat`,
   anything under `GVRP_Benchmark/datasets/`, `.mcp.json`, or files under `C:\Users\ACER` other than the Maven repository
   (`C:\Users\ACER\.m2\repository`, read-only, for library sources) and the scratchpad paths given below.
3. Do **not** connect to MySQL or any database. Do not start the Engine or Entry API. No network access except what Maven
   needs to resolve already-declared dependencies.
4. Do **not** modify anything under `GVRP_Engine_API/src/main/`, any existing test file, `pom.xml`, or any build/CI config.
   Do not add dependencies or Maven plugins.
5. Do not commit, push, switch branches, or use `git stash`.
6. Use **synthetic coordinates only** (see Points). Never use customer data. Do not log coordinates beyond the seed and
   bounding box.
7. Never write into `E:\OR-tools java example\GVRP-Logistics_Optimize\GVRP_Engine_API\.cache` (the user's graph). Use the copy below.

## Environment

- JDK 21: set `JAVA_HOME=C:\Program Files\Java\jdk-21` for every Maven/Java command (the machine's default `JAVA_HOME` is stale;
  see `docs/engineering/LESSONS.md` L-2026-007).
- Maven wrapper: `GVRP_Engine_API\mvnw.cmd`, run inside `GVRP_Engine_API`.
- Graph (copy, safe to use): `C:\Users\ACER\AppData\Local\Temp\claude\s\129131206038\scratchpad\gh-graph-copy`
- OSM file (read-only; the provider only checks that it exists): `E:\OR-tools java example\GVRP-Logistics_Optimize\GVRP_Engine_API\.data\vietnam-251213.osm.pbf`
- Library sources for API lookup: `C:\Users\ACER\.m2\repository\com\graphhopper\graphhopper-core\11.0\graphhopper-core-11.0-sources.jar`
  (extract what you need to the scratchpad, never into the repo).

## What to build

One plain Java class with a `main` method (not a JUnit test, so the normal test run never picks it up):
`GVRP_Engine_API/src/test/java/org/truong/gvrp_engine_api/distance_matrix/bench/MatrixTimingBench.java`

- Obtain GraphHopper **exactly as production does**: instantiate `GraphHoperDistanceProvider`, set its private fields
  `osmFilePath` and `graphLocation` (e.g. with `org.springframework.test.util.ReflectionTestUtils`), call `init()`, then use
  `getGraphHopper()`. Do not re-implement the profile; if loading fails, stop and report the error (do not change the profile).
- Arguments: `--osm <path> --graph <path> --n <int> --seed <long> --out <dir>`.

### Points

`n = 200` (also run `n = 50` first as a smoke test). Uniform random in the Hanoi box lat 20.95–21.10, lon 105.75–105.90,
`java.util.Random(seed)` with seed `20261220`. Discard and redraw any point that variant V0 cannot route to/from the first
accepted point; report how many were redrawn. Ordered pairs (i ≠ j): n·(n−1) = 39,800 for n = 200.

### Variants (single thread, same ordered pairs, same order)

| ID | What | Notes |
|---|---|---|
| V0 | `provider.fetch(from, to)` unchanged | Baseline, the production path |
| V1 | `GHRequest` identical to `fetch()` plus hints `instructions=false`, `calc_points=false` | Tests H1 |
| V2 | Snap every point once (same snap filter GraphHopper's router uses for profile `car`), build one `QueryGraph` for all snaps, then for each pair run the CH algorithm for profile `car` on that query graph and read distance and time only | Tests H2/H3. Must use the same turn-cost/edge-based CH graph the router uses. Find the right GH 11 classes in the sources (e.g. `Router`, `RoutingCHGraph`, `QueryRoutingCHGraph`, `CHRoutingAlgorithmFactory`) and mirror what `Router` does |
| V3 | Existing `BatchGraphHopperMatrixProvider.computeMatrix(coords, null, null)` | Known **approximation** (node-based, no turn costs, no CH). Measure time and deviation only; label it as an approximation |

Also time separately, over all n points: snapping alone (`LocationIndex.findClosest` with the router's snap filter) ×
the number of times V0 implicitly does it (2 per pair), to estimate H2's share.

Warm up the JIT before timing: run each variant once on the first 20 points and discard those timings. Repeat each timed
variant 3 times and report every repetition (no averaging-only reporting). Use `System.nanoTime()`.

### Equivalence check (vs V0, for every pair)

For V1, V2, V3: count pairs where |Δdistance| > 0.01 m or |Δtime| > 1 ms, the maximum |Δdistance| (m) and |Δtime| (ms),
and the mean relative deviation. Count failures (exceptions / not found) per variant. V1 and V2 are expected to match V0
exactly; if they do not, report the mismatches with pair indices and investigate the cause before concluding.

## Outputs

Write everything to `GVRP_Benchmark/results/matrix-timing/<UTC timestamp>/`:

- `results.csv` — one row per (variant, n, repetition): `variant,n,repetition,pairs,total_ms,ms_per_pair,failures`
- `equivalence.csv` — one row per (variant, n): `variant,n,pairs,mismatches,max_abs_ddist_m,max_abs_dtime_ms,mean_rel_ddist,mean_rel_dtime,failures`
- `env.txt` — `git rev-parse HEAD`, `git status --short` (record `git_dirty`), JDK version, CPU model and core count, RAM,
  GraphHopper version, n, seed, box, redrawn-point count.
- `REPORT.md` — method, raw numbers, the share of V0 time attributable to post-processing (V0−V1) and to snapping/QueryGraph
  (V1−V2), H1/H2/H3 verdicts with epistemic labels (`VERIFIED`, `NOT_VERIFIED`, …), limitations (single machine,
  synthetic points, single thread, n small relative to production), and every command you ran.

Do not delete or rewrite any of these after writing them except to add information.

## When done

Reply with exactly one line: the path of the result directory and `OK` or `BLOCKED: <reason>`.
If blocked (e.g. graph fails to load, API unclear), write what you tried and the exact error into `REPORT.md` and stop.
