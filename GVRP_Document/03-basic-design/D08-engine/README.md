# D08 — Optimisation engine (Engine API)

The separate Spring Boot service that solves the vehicle-routing problem with jsprit over a GraphHopper road
network, reports progress, evaluates manual plans and builds leg geometry. Its only caller is the Entry API,
authenticated inbound via `ServiceKeyFilter` (`X-Engine-Key`, `SEC-ENGINE-001`); it has no UI and no database
(`02-system-design/04-security-and-tenancy.md`).

This document describes the engine **as implemented**. It makes no claim that the cost or emission model, or
the solution quality, is scientifically validated (`AGENTS.md` §4, §9).

Diagrams: [engine-architecture.svg](diagrams/engine-architecture.svg) ([source](diagrams/engine-architecture.puml)),
[sequence-optimize.svg](diagrams/sequence-optimize.svg) ([source](diagrams/sequence-optimize.puml)),
[activity-solve.svg](diagrams/activity-solve.svg) ([source](diagrams/activity-solve.puml)),
[class-domain.svg](diagrams/class-domain.svg) ([source](diagrams/class-domain.puml)),
[class-overview.svg](diagrams/class-overview.svg) ([source](diagrams/class-overview.puml)).

Use cases: UC-D08-01 … UC-D08-04. Rules: BR-041 (Pareto sampling), BR-059 (configuration mapping on the
Entry side).

---

## 1. Screens

None. The planner sees the engine only through D04 (job progress, cancel), D05 (evaluate), and D06 (legs).

---

## 2. Authentication, limits & unified error envelope

* **Inbound authentication (`ServiceKeyFilter`, `SEC-ENGINE-001`):** default-deny on every Engine request using
  constant-time `X-Engine-Key` comparison against `gvrp.security.inbound-key` (fail-closed if blank). Only
  exact `GET /api/v1/optimization/health` (exact `request.getRequestURI()` match — rejects trailing-slash `/health/`, path-parameter `/health;x=1`, double-slash, encoding `/%68ealth`, and non-GET methods; query strings are outside `getRequestURI()`) is exempt. Rejections
  return **`401` + `0040102`** (`UNAUTHORIZED`) in the unified envelope.
* **Outbound callbacks (`CallbackService`):** send `X-API-Key` (`entry.api-key`) to Entry API callbacks (`SEC-012`).
* **Request & runtime ceilings (`EngineLimits`, `gvrp.limits.*`, `ef588c5`):** enforced on `POST /api/v1/optimization` before queuing (never silently clamped):
  * Size ceilings (**`413` + `0041301`** `PAYLOAD_TOO_LARGE`): `maxOrders = 50 000` (raised from 25 000 by SCALE-50K-001), `maxVehicles = 5 000`, `maxDepots = 500`, `maxVehicleTypes = 500`.
  * Solver parameter ceilings (**`400` + `0040001`** `VALIDATION_ERROR`): `maxIterations = 20 000`, `maxThreads = 16`.
  * Solve wall-clock ceiling (`SolverDeadline`): `maxRuntimeSeconds = 7 200` (stops search cleanly with best-so-far solution when reached).
* **Unified error envelope (`92a8444`, PR `#50`):** `GlobalExceptionHandler` (`ErrorResponse`, `ErrorDetail`, `ErrorDetails`, `ErrorCode`) and `ServiceKeyFilter` emit the **exact same `{"errors": [{code, message, field?, resource?}]}` shape** as Entry API (`common/README.md` §4). Legacy `{status: "REJECTED"}` error bodies are gone.
* **Constructor DI (`ef588c5`):** all services and filters use strict constructor injection (`LegsService` is constructor-injected `final`, no longer `@Autowired(required = false)`).

---

## 3. API

Eight endpoints under `/api/v1/optimization` (all except exact `GET /health` require `X-Engine-Key`):

| Method | Path | Request | Success | Errors (unified envelope) |
|---|---|---|---|---|
| POST | `/api/v1/optimization` | `EngineOptimizationRequest` | **`202`** `{external_job_id: "engine-<jobId>", status: ACCEPTED, message}` | `400` (`0040001` missing fields, missing coords, or iterations/threads outside `EngineLimits`); **`413`** (`0041301` orders/vehicles/depots/vehicleTypes above `EngineLimits`); `401` (`0040102`); `500` (`0050001`) |
| GET | `/api/v1/optimization/{jobId}/progress` | — | `200` map | `404` (`0040402`) when absent/evicted from `JobRegistry`; `401` |
| POST | `/api/v1/optimization/{jobId}/cancel` | — | **`202`** `{jobId, status: CANCEL_REQUESTED}` | `404` (`0040402`); `409` (`0040901` `RESOURCE_CONFLICT`) already finished; `401` |
| GET | `/api/v1/optimization/{jobId}/result` | — | `200` spooled callback payload | `404` (`0040402`) nothing spooled; `401` |
| POST | `/api/v1/optimization/{jobId}/resend` | — | `200 {jobId, delivered: true}` | `404` (`0040402`) nothing spooled; `502` (`0050002` `BACKEND_SERVER_ERROR`) Entry did not accept; `401` |
| GET | `/api/v1/optimization/health` | — | `200 {status: UP, service, timestamp}` | public (exact path exemption) |
| POST | `/api/v1/optimization/evaluate` | `RouteEvaluateRequest` | `200 RouteEvaluateResponse` | `400` (`0040001` invalid plan); `413` (`0041301` over `gvrp.evaluate.max-stops`); `401`; `500` |
| POST | `/api/v1/optimization/legs` | `RouteLegsRequest` | `200 RouteLegsResponse` | `400` (`0040001` `< 2` or `> 1001` points); `401`; `500` |

`progress` fields: `jobId, status, phase, startedAt, finishedAt`, and when a snapshot exists `iteration,
maxIterations, percent, bestCost, routes, unassigned, elapsedSeconds, updatedAt`; Pareto runs add
`scenario` (1-based) and `scenarioCount`, and `percent` spans all scenarios.

---

## 4. Processing a job

See `sequence-optimize.puml` and `activity-solve.puml`.

1. `POST /api/v1/optimization` validates inputs + `EngineLimits` and dispatches `OptimizationService.optimizeAsync`; the job is registered in `JobRegistry` (`status`, `phase`, `cancelRequested`, progress snapshot, 30 min TTL eviction) with a `SolverDeadline` (`maxRuntimeSeconds = 7200`).
2. **Pre-processing:** with at least `CLUSTER_FIRST_ORDER_THRESHOLD` = `1 000` orders (and `> 1` cluster) orders are clustered via K-means (seed `42`), small clusters merged (`ClusterMergeService`), vehicles assigned by demand quota (`VehicleClusterAssigner`), and a sparse block-diagonal `BlockDiagonalCostMatrix` built from `MatrixMask`. The same cluster assignment is used by single-objective and Pareto runs (PAR-001). Smaller jobs use `DenseCostMatrix`.
3. **Distance matrix:** GraphHopper computes needed pairs (`DistanceMatrixService`), by default with the exact edge-based CH many-to-many algorithm (`gvrp.matrix.algorithm=CH_MANY_TO_MANY`, MATRIX-M2M-001; same distances/times as per-pair routing; `PAIRWISE` selectable); failed pairs receive sentinel `MatrixMask.PRUNED_METERS` = `1e9` m (never `0`), forbidden by hard constraint `NoPrunedEdgeConstraint` plus final assertion `assertNoSentinelEdgeTraversed()`.
4. **Solve:** with a cluster assignment (`C > 1`) and `gvrp.solve.mode=CLUSTER_PARALLEL` (default, SCALE-50K-001) each cluster is solved as its own jsprit problem (its vehicles and orders, same costs and hard constraints, `maxIterations` per cluster, single-threaded, seed `s + clusterId`) on `gvrp.solve.cluster-parallelism` threads, then the routes and unassigned orders are merged before the unchanged post-processing (see `activity-solve-decomposed.puml`); `MONOLITHIC` keeps one problem with `ClusterRouteConstraint`. jsprit ruin-and-recreate evaluates `SolverDeadline.shouldStop()` (cancelled or runtime cap) and updates `JobRegistry` snapshots every `50` iterations. With Pareto enabled, `ParetoWeightSampler` solves weightings (`N = 4`, `p = 2.0`, BR-041) and builds the frontier.
5. **Return & retry spool:** completion payload is persisted to `.data/results/pending/` **before** POSTing to Entry with `X-API-Key`. `CallbackRetryScheduler` scans every `120 s` (initial delay `60 s`) with exponential backoff `min(60, 2^attempts)` minutes up to `gvrp.result-spool.max-attempts` (`20` default): `2xx` → `sent/`, `4xx` / exhausted retries → `poison/`, `5xx`/timeout stays `pending/`. Failure and cancellation callbacks are fire-and-forget (not spooled).

---

## 5. Configuration (property names only)

`gvrp.security.inbound-key`, `spring.optimization.entry.url`, `entry.api-key`,
`entry.callback.connect-timeout-ms`, `entry.callback.read-timeout-ms`, `gvrp.limits.max-iterations`,
`gvrp.limits.max-threads`, `gvrp.limits.max-orders`, `gvrp.limits.max-vehicles`, `gvrp.limits.max-depots`,
`gvrp.limits.max-vehicle-types`, `gvrp.limits.max-runtime-seconds`, `graphhopper.osm.file`,
`graphhopper.graph.location`, `gvrp.matrix.parallelism`, `gvrp.matrix.algorithm`, `gvrp.solve.mode`, `gvrp.solve.cluster-parallelism`, `gvrp.evaluate.max-stops`, `gvrp.result-spool.dir`,
`gvrp.result-spool.max-attempts`, `gvrp.result-spool.retry.initial-delay-ms`,
`gvrp.result-spool.retry.interval-ms`, `gvrp.result-spool.sent-retention-days`,
`gvrp.result-spool.poison-retention-days`. Values are externalized outside tracked defaults (`SEC-ENGINE-001`).

---

## 6. Data touched

No database. State lives in memory (`JobRegistry`), in the gzipped result spool on disk
(`pending/`, `sent/`, `poison/` swept by `SpoolRetentionSweeper`), and in the GraphHopper routing graph cache.

## Sources

`GVRP_Engine_API/src/main/java/org/truong/gvrp_engine_api/controller/OptimizationController.java`,
`.../security/ServiceKeyFilter.java`, `.../config/{EngineLimits,SecurityFilterConfig,WebConfig}.java`,
`.../exception/{GlobalExceptionHandler,ErrorCode,ErrorDetail,ErrorDetails,ErrorResponse}.java`,
`.../service/{OptimizationService,SolverDeadline,CallbackService,CallbackRetryScheduler,RouteEvaluationService,LegsService,GreenVRPCostCalculator,ResultSpool,SpoolRetentionSweeper}.java`,
`.../clustering/KMeansClusterer.java`, `.../distance_matrix/MatrixMask.java`, `.../utils/AppConstant.java`,
`.../job/JobRegistry.java`, `02-system-design/03-integration.md`.
