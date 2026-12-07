# D04 — Route planning (jobs and engine callbacks)

The planner hands a set of orders and vehicles to the optimisation engine; the engine answers later through
callbacks. This domain owns the `optimization_jobs` row from submission to its terminal status, and the
Entry API side of every callback.

Screens: `/jobs`, `/jobs/:id`; the planning and monitoring dialogs open from `/main`.
Diagrams: [sequence-job-submit.svg](diagrams/sequence-job-submit.svg) ([source](diagrams/sequence-job-submit.puml)),
[sequence-engine-callback.svg](diagrams/sequence-engine-callback.svg) ([source](diagrams/sequence-engine-callback.puml)),
[sequence-failure-callback.svg](diagrams/sequence-failure-callback.svg) ([source](diagrams/sequence-failure-callback.puml)),
[state-job-status.svg](diagrams/state-job-status.svg) ([source](diagrams/state-job-status.puml)).
The end-to-end dispatch/callback view is `02-system-design/diagrams/sequence-dispatch-callback.puml`.

Use cases: UC-D04-01 … UC-D04-05. Rules: BR-059 … BR-069 (planning section), BR-082, BR-083.

---

## 1. Screens

| Route | Component | Purpose |
|---|---|---|
| `/jobs` | `JobHistoryComponent` | the branch's jobs, newest first |
| `/jobs/:id` | `JobHistoryComponent` | the same screen focused on one job (deep link) |
| — (from `/main`) | `RoutePlanningDialogComponent` | goal, speed, time-window mode, unassigned flag, Pareto flag for the selected orders and vehicles |
| — (from `/main`) | `JobMonitoringDialogComponent` | progress polling, cancel, result summary, LEZ hint for unserved orders |
| — (from `/main`) | `BackgroundJobDialogComponent` | tells the planner the job keeps running after the dialog is closed |

Both `/jobs` routes use `MainLayoutComponent` and are guarded by `AuthGuard` and `setupGuard`.

---

## 2. API

Nine endpoints. The five job endpoints require `ROLE_PLANNER` and are branch-scoped. The four callback
endpoints require `hasRole("ENGINE_SERVICE")` via `ApiKeyAuthenticationFilter` validating `X-API-Key`
(`SEC-012`; see `02-system-design/04-security-and-tenancy.md` §3).

| Method | Path | Request | Success | Notes |
|---|---|---|---|---|
| POST | `/api/v1/jobs/plan` | `RoutePlanningRequest` | **`202`** `OptimizationJobDTO` (`PENDING`) | engine call happens after commit (`X-Engine-Key`), see §3 |
| GET | `/api/v1/jobs` | `limit` (`1 <= limit <= 200`, default `10`) | `200 OptimizationJobDTO[]` | `ORDER BY created_at DESC`; `PaginationUtils.limitRequest` rejects out-of-range `limit` with `400` (`0040002`) |
| GET | `/api/v1/jobs/{id}` | — | `200 OptimizationJobDTO` | unknown/foreign ID → `404` (`0040402`) |
| GET | `/api/v1/jobs/{id}/progress` | — | `200` map, or **`204`** | proxied to Engine with `X-Engine-Key`; `204` when Engine does not know the job or is unreachable |
| PUT | `/api/v1/jobs` | `BulkEditJobRequest {ids}` | `204` | cancels listed `PROCESSING` jobs, all-or-nothing, forwards cancel after commit |
| POST | `/api/v1/solutions/callbacks/complete` | `EngineCallbackRequest.CompletionCallback` | `200` (or `503`) | `ROLE_ENGINE_SERVICE`; persists the solution after `SEC-013` branch check, see §4 |
| POST | `/api/v1/solutions/callbacks/failed` | `FailureCallback {job_id, error_message}` | `200` | `ROLE_ENGINE_SERVICE`; updates `PROCESSING` jobs |
| POST | `/api/v1/solutions/callbacks/cancelled` | `CancellationCallback {job_id, reason}` | `200` | `ROLE_ENGINE_SERVICE`; updates `PROCESSING` jobs |
| POST | `/api/v1/solutions/callbacks/progress` | `ProgressCallback` | `200` | `ROLE_ENGINE_SERVICE`; stub (logs only, writes nothing) |

### `RoutePlanningRequest`

| Field | Constraint / default |
|---|---|
| `order_ids` | `@NotEmpty` + `@Size(min = 1)` (`400` + `0040001` if missing or empty) |
| `vehicle_ids` | `@NotEmpty` + `@Size(min = 1)` (`400` + `0040001` if missing or empty) |
| `preferences.goal` | `MINIMIZE_COST` (default), `MINIMIZE_DISTANCE`, `MINIMIZE_CO2`, `BALANCED` |
| `preferences.speed` | `FAST`, `NORMAL` (default), `HIGH_QUALITY` |
| `preferences.allow_unassigned_orders` | default `false` |
| `preferences.time_window_mode` | `STRICT` (default), `FLEXIBLE` |
| `preferences.enable_pareto_analysis` | default `null` (off) |
| `preferences.seed` | optional; `null` = random |

The mapping of goal/speed to engine weights and iterations is in `OptimizationConfigMapper` (BR-059).

### `OptimizationJobDTO`

`id, branch_id, user_id, user_name, status, external_job_id, estimated_duration_minutes, error_message,
created_at, completed_at, cancelled_at, elapsed_seconds, remaining_seconds, can_be_cancelled, solution_id`.

---

## 3. Submission

`OptimizationJobService.submitJob`, one transaction, in this order (see `sequence-job-submit.puml`):

1. **Active-job cap (`R-1`):** at most 3 jobs of the branch in `ACTIVE_JOB_STATUSES` (`PENDING` + `PROCESSING`, BR-060), else `400` + `0040903`.
2. **Orders (`SEC-017`):** missing or foreign-branch IDs throw identical **`404` + `0040402`** without `field` (`requireAllInBranch`); non-`SCHEDULED` orders throw **`409` + `0040901`** (`ResourceConflictException`, BR-061, message names up to 10 codes and `field` carries all codes); missing coordinates throw `400` + `0040001` (`field: location`).
3. **Vehicles (`SEC-017`):** missing or foreign-branch IDs throw identical **`404` + `0040402`** without `field`; non-`AVAILABLE` vehicles or vehicles missing `startDepot`/`endDepot` throw **`409` + `0040901`** (`ResourceConflictException`).
4. **One delivery date (BR-062):** two or more delivery dates throw `400` + `0040001` (`field: deliveryDate`) before LEZ compilation.
5. **LEZ:** `RestrictionCompiler.compile(branch, date, vehicles, orders)` drops vehicles banned all day at their depot; if none remain, throws `400` + `0040001` naming zones and vehicles (BR-083). Allowed vehicles and in-zone orders receive `LEZ_<key>` skills.
6. **Persist:** inserts `optimization_jobs` row (`PENDING`, serialised input, `lez_snapshot`, estimated duration BR-063).
7. **Dispatch after commit:** `EngineApiClientImpl.submitOptimizationAsync` runs in `TransactionSynchronization.afterCommit`, calling Engine `POST /api/v1/optimization` with `X-Engine-Key`, setting `PROCESSING` on `202` or `FAILED` on failure (BR-065).

The response is `202 Accepted` with the `PENDING` job; the client polls `GET /jobs/{id}` and
`GET /jobs/{id}/progress`.

---

## 4. Callbacks (`SEC-012`, `SEC-013`)

Callback processing is described end-to-end in `02-system-design/03-integration.md` (§3).

| Callback | Accepted when job is | Effect | Otherwise |
|---|---|---|---|
| complete | `PROCESSING` or `FAILED` | checks branch ownership of all payload orders & vehicles (`SEC-013`); inserts solution, routes, stops, unassigned rows, Pareto candidates; served orders → `ON_ROUTE`, unassigned → `UNASSIGNED`; certifies routes with LEZ snapshot (BR-082); job → `COMPLETED`; publishes completion event → `EmailService.sendOptimizationSuccessEmail` | unknown `job_id` → **`404`** (`0040402`); foreign/missing orders/vehicles → **`422`** (`CallbackRejectedException`, `0040001`, nothing written, job NOT marked `FAILED`); `PENDING` → `503` (engine retries, BR-067); `COMPLETED`/`CANCELLED` → `200` ignored (BR-066, BR-068) |
| failed | `PROCESSING` | job → `FAILED`, `completed_at`, `error_message`; calls `EmailService.sendOptimizationFailureEmail` directly (email failures logged/swallowed) | unknown `job_id` → **`404`** (`0040402`); any non-`PROCESSING` status → `200` ignored |
| cancelled | `PROCESSING` | job → `CANCELLED`, `completed_at`, `error_message` (`reason` or `"Cancelled"`; **no e-mail sent** — `EmailService`'s cancellation mail method is never invoked; note `cancelled_at` is set by `PUT /api/v1/jobs`, not by the callback) | unknown `job_id` → **`404`** (`0040402`); any non-`PROCESSING` status → `200` ignored |
| progress | any | logged only, nothing persisted | — |

Note: Engine's `CallbackService` only spools & retries completion callbacks (`ResultSpool` + `CallbackRetryScheduler`); failure and cancellation callbacks are fire-and-forget.

---

## 5. Cancellation & open defect `#56`

`PUT /api/v1/jobs` with `{ids: [...]}`:

* the whole list is loaded; any missing or foreign-branch ID throws **`404` + `0040402`** (`requireAllInBranch`, `ResourceNotFoundException`) — nothing is cancelled;
* any job where `!job.canBeCancelled()` (i.e. `status != PROCESSING`, including `PENDING`, `COMPLETED`, `FAILED`, `CANCELLED`) throws **`409` + `0040901`** (`ResourceConflictException`, `"Job can't be cancelled"`) — nothing is cancelled;
* otherwise every job is updated to `CANCELLED` with `cancelled_at` and saved; cancel calls (`engineApiClient::requestCancel` with `X-Engine-Key`) run **after commit (`afterCommit()`)** and are best-effort.
* **Known defect (`#56`):** `EngineApiClientImpl.updateJobStatus` can overwrite a `CANCELLED` job back to `PROCESSING` on a race with dispatch if `PUT /api/v1/jobs` ran while dispatch was in flight.

---

## 6. Errors

| Situation | Status | Code |
|---|---|---|
| `@NotEmpty`/`@Size(min=1)` violation on `order_ids` / `vehicle_ids`, two delivery dates, all vehicles LEZ-banned, order without location | `400` | `0040001` |
| out-of-range `limit` on `GET /api/v1/jobs` (`limit < 1` or `> 200`) | `400` | `0040002` (`PaginationUtils`) |
| branch already has 3 active (`PENDING` + `PROCESSING`) jobs | `400` | `0040903` (`JOB_LIMIT_EXCEEDED`) |
| missing or foreign order, vehicle, or job ID (incl. callback unknown `job_id`) | **`404`** | `0040402` (`ResourceNotFoundException`, no `field` on `SEC-017`) |
| order not `SCHEDULED`, vehicle not `AVAILABLE`, vehicle missing depots, or job `!canBeCancelled()` (`status != PROCESSING`) | **`409`** | `0040901` (`ResourceConflictException`) |
| completion callback referencing foreign/missing order or vehicle (`SEC-013`) | **`422`** | `0040001` (`CallbackRejectedException`) |
| completion callback while job is still `PENDING` | `503` | `0050001` (`JobNotReadyException`) |
| callback missing `X-API-Key` | `401` | `0040102` unified envelope (`JwtAuthenticationEntryPoint`) |
| callback with present-but-invalid `X-API-Key` | `401` | non-envelope JSON (`ApiKeyAuthenticationFilter`) |

---

## 7. Data touched

`optimization_jobs` (all), `orders` and `vehicles` (read at submission; orders' status written by completion callback),
`solutions`, `routes`, `route_stops`, `unassigned_orders`, `pareto_candidates` (written by completion callback),
LEZ tables (read by compiler). `input_data` and `lez_snapshot` are JSON text columns on `optimization_jobs`.

## Sources

`GVRP_Entry_API/src/main/java/org/truong/gvrp_entry_api/controller/{OptimizationJobController,OptimizationCallbackController}.java`,
`.../service/{OptimizationJobService,OptimizationCallbackService,EmailService}.java`,
`.../service/integration/external_api/EngineApiClientImpl.java`, `.../repository/OptimizationJobRepository.java`,
`.../dto/request/{RoutePlanningRequest,BulkEditJobRequest,EngineCallbackRequest}.java`,
`.../dto/response/OptimizationJobDTO.java`, `.../entity/OptimizationJob.java`,
`.../entity/enums/OptimizationJobStatus.java`, `.../util/{PaginationUtils,AppConstant}.java`,
`.../exception/{GlobalExceptionHandler,ResourceNotFoundException,ResourceConflictException,CallbackRejectedException}.java`,
`GVRP_Entry_client_v2/src/app/app.routes.ts`, `.../features/jobs/job-history/**`, `.../features/main/jobs/**`,
`01-requirements/03-business-rules.md`.
