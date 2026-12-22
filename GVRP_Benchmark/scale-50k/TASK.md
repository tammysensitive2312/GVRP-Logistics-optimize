# Task — SCALE-50K-001: solve 50 000-order jobs, quality unchanged or better

Assigned to: Antigravity agent (`agy`, model `gemini-4-neon-high`), 2026-12-20.
Authorized by the user in the Claude Code session of 2026-12-20 (see `work-items/SCALE-50K-001/request.md`).
Reviewer: Claude Code. It will re-read the code, re-run tests and part of the benchmarks, and re-check every number.

Read first, in this order: `AGENTS.md`, `work-items/SCALE-50K-001/request.md`, `context.md`, `design.md`,
`traceability.md`, `GVRP_Document/03-basic-design/D08-engine/README.md` §4, `GVRP_Benchmark/README.md`
(5 seeds per configuration), `docs/research/EXPERIMENT_PROTOCOL.md` §20–22, and the MATRIX-M2M-001 report
`GVRP_Benchmark/results/matrix-m2m/2026-12-20T06-30-00Z/REPORT.md` plus its bench class for how to load GraphHopper.
The design in `design.md` is locked (spec lock in `work-item.json`). Implement it; if the code proves a design point
wrong, stop that point, write why in your REPORT.md and continue with the rest.

Do **not** run `tools/feature-workflow/workflow.mjs` (the reviewer owns the run). Do not edit files under `work-items/`.

## Hard rules (security and scope)

1. Work only inside this worktree: `E:\OR-tools java example\GVRP-Logistics_Optimize\.claude\worktrees\local-optimization-algorithms-61ca4f`.
2. Do **not** read, print or copy: `application*.properties` keys other than `graphhopper.*`, `gvrp.limits.*`,
   `gvrp.matrix.*`, `gvrp.solve.*`, `gvrp.import.*`; any `.env*`, `00_env.bat`, `.mcp.json`; anything under
   `GVRP_Benchmark/datasets/` or `GVRP_Benchmark/instances/`; files under `C:\Users\ACER` other than
   `C:\Users\ACER\.m2\repository` (read-only) and the scratchpad below.
3. No database, no starting the Engine/Entry API as servers, no network except Maven resolving declared dependencies.
4. **May modify:** `GVRP_Engine_API/src/main/**`, `GVRP_Engine_API/src/main/resources/application.properties`
   (only the keys named in this task), `GVRP_Entry_API/src/main/resources/application.properties` (only
   `gvrp.import.max-rows`). **May add:** new tests and bench classes under `GVRP_Engine_API/src/test/java`, files under
   `GVRP_Benchmark/scale-50k/` and `GVRP_Benchmark/results/scale-50k/`.
   **Must not:** modify, rename, skip, exclude or weaken any existing test (AGENTS.md §14); change code default
   constants that existing tests assert (`EngineLimits.DEFAULT_MAX_ORDERS`, `OrderImportService.DEFAULT_MAX_IMPORT_ROWS`,
   `AppConstant.MAX_ORDER_PAGE_SIZE`); change `pom.xml`, add dependencies or plugins; touch security, controllers,
   Entry Java code.
5. No commit, push, branch switch or `git stash`.
6. Synthetic data only. Never log coordinates or customer-like data (§15). Logs may carry counts, ids, timings.
7. Never write into `E:\OR-tools java example\GVRP-Logistics_Optimize\GVRP_Engine_API\.cache`. Use the graph copy.
8. Do not swallow exceptions that must propagate; no fake-success fallbacks; `JobCancelledException` must still stop
   the job; a failed cluster solve fails the job.

## Environment

- `JAVA_HOME=C:\Program Files\Java\jdk-21` for every Maven/Java command (LESSONS L-2026-007).
- Maven wrapper `GVRP_Engine_API\mvnw.cmd`, run inside `GVRP_Engine_API`.
- Graph copy: `C:\Users\ACER\AppData\Local\Temp\claude\s\129131206038\scratchpad\gh-graph-copy`
- OSM file (existence check only): `E:\OR-tools java example\GVRP-Logistics_Optimize\GVRP_Engine_API\.data\vietnam-251213.osm.pbf`
- Dependency classpath used before: `...\scratchpad\test-cp.txt` (regenerate with `mvnw dependency:build-classpath`
  into the scratchpad if stale).
- jsprit 1.8 sources: `C:\Users\ACER\.m2\repository\com\graphhopper\jsprit-core\1.8\` (sources jar if present; a partial
  extraction is in `...\scratchpad\jsprit-src`).
- Machine: i5-11400H 6C/12T, 16 GB RAM. Run benchmarks one at a time, nothing else heavy in parallel.

## Implementation (design.md D1–D4)

1. **D1 cluster-parallel solve.** New property `gvrp.solve.mode` (`CLUSTER_PARALLEL` default | `MONOLITHIC`) and
   `gvrp.solve.cluster-parallelism` (default `availableProcessors − 1`, min 1). Add both keys to Engine
   `application.properties`. Implement exactly D1 items 1–9 (partition, per-cluster VRP sharing the global
   `MatrixBasedTransportCosts`, same constraints, single-threaded jsprit per cluster with `maxIterations`, seed `s + c`,
   shared `SolverDeadline`, merge into one `VehicleRoutingProblemSolution`, unchanged post-processing on the merged
   solution with the global VRP, aggregated progress, Pareto per weight point, monolithic path for small jobs).
   Put the orchestration in its own class (e.g. `service/ClusterParallelSolver`) so it is unit-testable; keep
   `OptimizationService` changes minimal. Use a dedicated pool (not the common pool), shut it down with the bean.
   Check jsprit 1.8 for how the unassigned-job penalty / max transport cost is derived and document in REPORT.md how
   it differs between MONOLITHIC and per-cluster problems (no behaviour change for this beyond what D1 states).
2. **D2.** `gvrp.matrix.algorithm=CH_MANY_TO_MANY` in Engine `application.properties` and as the `@Value` default.
3. **D3.** `fillLegGeometry` processes routes in parallel on a bounded pool; output identical to sequential.
4. **D4.** Set `gvrp.limits.max-orders=50000` (Engine) and `gvrp.import.max-rows=50000` (Entry) in the properties files
   only. Search the Entry code path that builds the optimization request for any other cap below 50 000 on the
   number of orders sent to the Engine and report it (do not change Entry Java code).

## Tests (must run in normal CI, no OSM file)

New tests for `ClusterParallelSolver` with small synthetic VRPs and a simple matrix (no GraphHopper): merged
solution contains every job exactly once (routed or unassigned); no route mixes clusters; a cluster with orders but no
vehicle makes those orders unassigned; cancellation throws `JobCancelledException`; a pre-expired deadline returns
quickly with a valid (possibly all-unassigned) merged solution; seed reproducibility for a fixed seed; MONOLITHIC mode
still calls the old path. Then run the **whole** Engine suite (`mvnw.cmd test`, no exclusions; it took ~4 min on this
machine) and the Entry `OrderImportLimitsTest` + `PaginationValidationApiTest`; report counts and any failure by name.

## Benchmarks (bench classes with `main`, real Vietnam graph, synthetic requests)

Harness `src/test/java/.../bench/ScaleBench.java` that builds a synthetic `EngineOptimizationRequest` and calls the real
`OptimizationService.optimize(request, handle)` pipeline (cluster-first, matrix, solve, metrics, extraction, leg
geometry) with GraphHopper loaded as in `ManyToManyBench`, stub/no-op callback, and `gvrp.solve.mode` switchable.

**Generator (document every parameter in REPORT.md):** box lat 20.80–21.25, lon 105.55–106.05; 4 depots at fixed
in-box positions; orders uniform in the box with demand 1–5 units; service time 3–5 min; vehicles = ceil(N / 60),
2 vehicle types (e.g. small diesel truck and EV/van with different emission factors), capacities chosen so total
capacity ≈ 1.2 × total demand; vehicle shifts and order time windows wide enough that most orders are feasible
(state the values). Generator seed = instance seed. Identical requests for both modes.

**Runs (sequential, one at a time; per-run runtime cap = default 7 200 s; maxIterations = 2 000; request
`numThreads` = 1):**

| Stage | N | Instance seeds | Modes |
|---|---|---|---|
| A | 2 000 | 1–5 | MONOLITHIC, CLUSTER_PARALLEL |
| B | 5 000 | 1–5 | MONOLITHIC, CLUSTER_PARALLEL |
| C | 10 000 | 1 (more if MONOLITHIC at 5 000 averaged < 30 min) | both |
| D | 50 000 | 1 | CLUSTER_PARALLEL (and MONOLITHIC only if stage C MONOLITHIC finished < 1 h; otherwise skip and say so) |

Use `-Xmx10g` for stage D (state the heap used for every stage). If a MONOLITHIC run hits the runtime cap, record it
as `capped` with the best solution at the cap — do not drop it (failure is evidence, protocol §22).

**Per run record** (`runs.csv`): stage, N, seed, mode, status (ok/capped/failed + reason), times per phase
(cluster-first, matrix, solve, post-processing incl. leg geometry, total), peak heap, clusters, vehicles, orders served
/ unserved, delivered demand, total distance km, CO2 kg, total cost VND, vehicles used (all from
`SolutionMetricsCalculator` — the same model for both modes), sentinel/max-distance assertions passed.

**Analysis** (`REPORT.md`): per N, mean ± sd per mode, paired per-seed differences (CLUSTER_PARALLEL − MONOLITHIC) for
served orders, distance, CO2, cost, vehicles; state with epistemic labels whether AC-002 holds ("not worse on served
orders; not worse on cost/CO2 beyond seed variation"). Keep measured and extrapolated values separate (protocol §21).
Stage D: the 50k result with per-phase times and peak heap; recommended `-Xmx`.

## Outputs

`GVRP_Benchmark/results/scale-50k/<UTC timestamp>/`: `runs.csv`, `env.txt` (git HEAD, `git status --short`, JDK, CPU,
RAM, GH/jsprit versions, JVM flags), `generator.md`, `REPORT.md` (design as built, deviations and why, every file
added/modified with reason, test results, raw numbers, analysis, limitations, every command run).
Write `runs.csv` incrementally after each run so partial progress survives an interruption.

## When done

Reply with exactly one line: the result directory and `OK` or `BLOCKED: <reason>`. If blocked, keep the code compiling,
write what you tried and the exact error into `REPORT.md`, and stop.
