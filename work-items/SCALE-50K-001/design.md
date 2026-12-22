# SCALE-50K-001 — Design

Diagram: `GVRP_Document/03-basic-design/D08-engine/diagrams/activity-solve-decomposed.puml` (+ `.svg`).
Product documentation: `GVRP_Document/03-basic-design/D08-engine/README.md` §4 (updated in this run).

## D1. Cluster-parallel solve (REQ-001, REQ-002, REQ-005)

When cluster-first produced an assignment with `C > 1` clusters, the Engine solves **one jsprit problem per cluster**
instead of one problem with a `ClusterRouteConstraint`:

1. Partition vehicles and orders by their cluster id (every vehicle and every order has one; see context.md).
2. For each cluster `c` with at least one order: build `VRP_c` with the cluster's vehicles and orders, the **same**
   `MatrixBasedTransportCosts` (global location indices), the same vehicle types / green cost weights, FINITE fleet,
   the same hard constraints (`NoPrunedEdgeConstraint` CRITICAL, `MaxDistanceConstraint` HIGH, `ClusterRouteConstraint`
   kept as a redundant guard). A cluster with orders but no vehicle yields all its orders unassigned without solving
   (the monolithic problem cannot serve them either).
3. Solve clusters concurrently on a dedicated pool (`gvrp.solve.cluster-parallelism`, default `cores − 1`, at least 1);
   each cluster's jsprit runs single-threaded with `ITERATIONS = maxIterations` (the configured value, per cluster),
   same construction/FAST_REGRET settings. Seed: when the request has seed `s`, cluster `c` uses `s + c` (reproducible
   for a fixed cluster assignment); no seed → random as today.
4. One `SolverDeadline` for the whole job: every cluster algorithm checks `deadline.shouldStop()`; cancellation stops
   all clusters and still throws `JobCancelledException`; at the runtime cap each cluster returns its best solution.
5. Merge: the job solution is the union of cluster routes and unassigned jobs (cost = sum of cluster costs). All
   downstream steps (sentinel assertion, max-distance assertion, metrics, route extraction, unassigned diagnosis)
   run unchanged on the merged solution and on the **global** VRP (built as today, used for diagnosis/metrics).
6. Progress snapshot: iterations aggregated over clusters, percent = Σ iterations / (C × maxIterations); best cost =
   Σ current best per cluster.
7. Pareto mode: each weight point uses the same decomposed solve.
8. Below the threshold or `C = 1`: unchanged monolithic solve.
9. Switch `gvrp.solve.mode` = `CLUSTER_PARALLEL` (new default) | `MONOLITHIC` (previous behaviour, retained for
   comparison and rollback).

Why this is not an approximation of the current clustered problem: the feasible set of the clustered problem is the
Cartesian product of the per-cluster feasible sets and the objective is a sum over routes and jobs. Known difference:
jsprit's unassigned-job penalty is computed per problem from its maximum transport cost, so penalty magnitudes differ
from the monolithic run (where cross-cluster sentinel costs can inflate it). Served-order parity is therefore an
explicit acceptance measurement (AC-002), not an assumption.

## D2. Matrix (REQ-003)

`gvrp.matrix.algorithm` default becomes `CH_MANY_TO_MANY` (MATRIX-M2M-001: 0 weight mismatches over 626 752 pairs,
identical stored seconds; ties ≤ 1 cm on 0.009 %). `PAIRWISE` remains selectable.

Amendment 2026-12-20 (verification): when the many-to-many provider is not ready (routing graph not loaded,
`BlockMatrixProvider.isReady() == false`) the service uses the PAIRWISE path for that matrix, as it did before this
change (per-pair failures become SENTINEL). Without this, four existing GraphHopper-dependent tests that passed on the
PAIRWISE default failed with `IllegalStateException` in an environment without the OSM file.

## D3. Leg geometry (REQ-001)

`fillLegGeometry` processes routes in parallel (GraphHopper routing is thread-safe for reads; each route's stops are
written by one thread). Route order and results are unchanged.

## D4. Ceilings (REQ-004)

Engine `EngineLimits.DEFAULT_MAX_ORDERS` and `gvrp.limits.max-orders` → 50 000. Entry `gvrp.import.max-rows` /
`DEFAULT_MAX_IMPORT_ROWS` → 50 000 and any Entry ceiling that caps orders sent to one optimization (to be confirmed
in implementation: `AppConstant.MAX_ORDER_PAGE_SIZE`). Recorded in `SECURITY_CHECKLIST.md` with measured peak heap and
runtime. If an existing test asserts the old value, stop and ask the user (AGENTS.md §14).

## D5. Unit-consistent unassigned penalty per cluster (REQ-002) — amendment 2026-12-20

Measured in the first benchmark (2026-12-20T07-23-00Z): with jsprit's default objective the per-cluster solve served
0.05–0.25 % fewer orders than MONOLITHIC at 2k and 10k (AC-002 not met). Cause (source-verified, KI-035): jsprit's
unassigned penalty is `2 (11 − priority) maxCosts` with `maxCosts` in metres, while route costs are in VND, so a
tight packing that drops an order can score cheaper than a feasible full packing. MONOLITHIC hid this because its
`maxCosts` was the 1e9 sentinel (KI-034), which also corrupted its search noise.

Each per-cluster problem therefore gets its own objective (`ClusterParallelSolver.unitConsistentObjective`): route
cost terms identical to jsprit's default; penalty per unassigned job `(F + 2L)(11 − priority)` with `F` the largest
vehicle fixed cost and `L` the largest leg cost in VND among the cluster's vehicle ends and jobs (sentinel legs
excluded). Any feasible single insertion costs ≤ 2L and a dedicated route ≤ F + 2L, so a serviceable order is never
dropped to save cost. Search noise keeps jsprit's own `maxCosts` (unchanged from the first benchmark). MONOLITHIC is
unchanged.

## Failure cases

- A cluster solve throws → the job fails as today (no partial result is reported as success).
- Cancellation during matrix or solve → `JobCancelledException` as today.
- Runtime cap hit → best solution per cluster, merged; warning logged once.
- OOM risk at 50 000: measured and reported; recommended `-Xmx` documented.

## Acceptance cases

- AC-001: synthetic 50 000-order request completes; per-phase time and peak heap reported.
- AC-002: on identical synthetic instances (N = 2 000 and 5 000, 5 seeds each per GVRP_Benchmark rules; N = 10 000 as
  far as the monolithic run finishes within the runtime cap), CLUSTER_PARALLEL is not worse than MONOLITHIC on served
  orders and not worse on cost and CO2 beyond seed variation; all feasibility checks pass on both.
- AC-003: existing tests pass unchanged; small jobs and Pareto behave as before.

## Assumptions

- Synthetic instances (no customer data): documented generator, Hanoi-region coordinates, multiple depots, vehicle
  capacity sized so total capacity ≈ 1.2 × demand. Not verified to resemble production distributions.
