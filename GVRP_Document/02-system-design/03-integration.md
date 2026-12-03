# 03 — Integration

Every boundary the system crosses, with the contract that is actually implemented: the endpoint, the
payload, the error mapping, and what happens when the other side is unavailable.

Diagram: [sequence-dispatch-callback.svg](diagrams/sequence-dispatch-callback.svg)
([source](diagrams/sequence-dispatch-callback.puml)),
[sequence-auth.svg](diagrams/sequence-auth.svg) ([source](diagrams/sequence-auth.puml)).

---

## 1. Integration inventory

| # | Boundary | Direction | Protocol | Authenticated | Failure mode |
|---|---|---|---|---|---|
| I-1 | Entry → Engine: run an optimisation | outbound | HTTP JSON | `X-Engine-Key` | job marked `FAILED` immediately, no retry |
| I-2 | Entry → Engine: read progress | outbound | HTTP JSON | `X-Engine-Key` | answer degrades to `204 No Content` |
| I-3 | Entry → Engine: cancel | outbound | HTTP JSON | `X-Engine-Key` | warning logged; DB stays `CANCELLED` |
| I-4 | Entry → Engine: evaluate / legs | outbound | HTTP JSON | `X-Engine-Key` | `502` on 401/5xx/timeout; `400` on other 4xx; nothing written |
| I-5 | Engine → Entry: completion / failure / cancelled | inbound | HTTP JSON + `X-API-Key` | shared callback key (`ROLE_ENGINE_SERVICE`) | spool retry (complete only), then poison |
| I-6 | Engine → Entry: progress | inbound | HTTP JSON + `X-API-Key` | shared callback key (`ROLE_ENGINE_SERVICE`) | no-op endpoint, never called |
| I-7 | Entry → Goong: geocode | outbound | HTTPS JSON | API key in query | order rejected with a `400` on `address` |
| I-8 | Entry → SMTP: mail | outbound | SMTP | username/password | logged error; the job is unaffected |
| I-9 | Entry → Slack: completion notice | outbound | HTTPS webhook | webhook secret URL | logged warning; the job is unaffected |
| I-10 | Client → OSRM: fallback geometry | outbound (browser) | HTTPS JSON | none | manoeuvres missing, map still drawn |
| I-11 | Client → Google tiles | outbound (browser) | HTTPS | none | blank map background |

Both Entry↔Engine directions are now key-authenticated with separate secrets:

* Entry→Engine requests carry `X-Engine-Key` (`engine.inbound-key`), validated by Engine's
  `ServiceKeyFilter` against `gvrp.security.inbound-key` (constant-time compare, fail-closed; only
  exact `GET /api/v1/optimization/health` is exempt, `SEC-ENGINE-001`). Unauthorized calls answer
  `401` with the unified `{"errors":[{"code":"0040102","message":"Unauthorized."}]}` envelope (`PR #50`).
* Engine→Entry callbacks carry `X-API-Key` (`entry.api-key`), validated in constant time by
  `ApiKeyAuthenticationFilter` (`SEC-004`), which grants `ROLE_ENGINE_SERVICE`. `SecurityConfig`
  enforces `hasRole("ENGINE_SERVICE")` on `/api/v1/solutions/callbacks/**` on the decoded path
  (`SEC-012`), replacing the former `permitAll` rule.

---

## 2. Entry → Engine

### I-1 Dispatch

`POST {spring.optimization.engine.url}/optimization`, body `EngineOptimizationRequest`:

| Field group | Content |
|---|---|
| `job_id` | Entry's job id, set immediately before the call |
| depots, orders, vehicles | flattened projections of the branch's master data and the selected orders |
| `config` | weights, iterations, timeout, threads, penalty, Pareto flag (from the planner's preferences) |
| LEZ | compiled zones and vehicle permissions from the job's frozen snapshot |

The call attaches `X-Engine-Key` (`engineHeaders`) and runs from an `@Async` method registered in
an `afterCommit` transaction synchronization, so it executes after the `PENDING` job row is
committed. Engine validates `EngineLimits` (`400`/`413`) and caps solving wall-clock time via
`SolverDeadline` (`gvrp.limits.max-runtime-seconds=7200`). Dispatch is fire and forget:

| Engine answer | Entry state change |
|---|---|
| `202 Accepted` | job → `PROCESSING`, `started_at` set, `external_job_id` taken from the body (`engine-<jobId>`) |
| any other 2xx/3xx | job → `FAILED`, message `Engine returned: <status>` |
| 4xx / 5xx | job → `FAILED`, message `Engine API error: <extracted errors[].message or HTTP status>` (`PR #50`) |
| connection refused / read timeout | job → `FAILED`, message `Cannot connect to optimization engine. Please check if engine is running.` |

*Known defect (`#56`):* `EngineApiClientImpl.updateJobStatus` updates `status` unconditionally without
re-checking for `CANCELLED`, so a slow dispatch response can overwrite an intermediate cancellation.
There is **no retry** on dispatch. A job whose dispatch failed is terminal: the planner must submit it
again. This is the main asymmetry with the callback direction, which retries twenty times.

Because the job row is already committed as `PENDING` when dispatch runs, a process crash inside the
`@Async` method leaves the job `PENDING` forever. Nothing sweeps it.

### I-2 Progress

`GET {engine}/optimization/{jobId}/progress` (with `X-Engine-Key`) → `{job_id, percent, message, phase, ...}` from the
engine's in-memory `JobRegistry`.

| Outcome | Entry behaviour |
|---|---|
| 200 | body returned to the client unchanged |
| 404 | treated as "no progress yet" |
| any other error or timeout | logged at WARN, treated as "no progress" |

Entry's controller answers `200` with the body, or `204 No Content` when progress is unavailable. The
client treats `204` as "keep the last value", not as an error.

Progress is lost on engine restart, and there is no push mechanism: the client polls Entry every
3 s, and Entry polls the engine synchronously inside that request.

### I-3 Cancel

`POST {engine}/optimization/{jobId}/cancel` (with `X-Engine-Key` and no body), dispatched in an
`afterCommit` hook when transaction synchronization is active (`OptimizationJobService.cancelJobs`).
Best effort: the method swallows every exception and logs a warning, because the database already
says `CANCELLED`. The engine cancels the solver handle at the next iteration boundary and posts the
`cancelled` callback.

Consequence: if the engine is unreachable, the job is `CANCELLED` in Entry while the solver keeps
running. The result arrives later, is rejected by the state guard, and the spool marks it sent — the
work is wasted but no data is corrupted.

### I-4 Evaluate and legs

| Entry service call | Engine endpoint | Purpose |
|---|---|---|
| `evaluateRoutes` | `POST {engine}/optimization/evaluate` | totals, violations and per-route metrics for a candidate plan; preview only (max `gvrp.evaluate.max-stops=200`, `413` above) |
| `legs` | `POST {engine}/optimization/legs` | geometry and manoeuvres for a list of points (`MAX_POINTS=1001`, `400` above) |

Error mapping in `EngineApiClientImpl` (`PR #50`, `SEC-ENGINE-001`):

| Engine answer | Entry result |
|---|---|
| 2xx with body | returned |
| `401 Unauthorized` | **`502 EngineUnavailableException`** (`engineKeyRejected`, server key misconfiguration) |
| Other `4xx` | **`400 DataInvalidException`** extracting `errors[].message` (`0041301` on Engine `413`, else `0040001`), prefixed with `Engine rejected route sequences:` / `Engine rejected leg points:` |
| `5xx` / timeout | `502 EngineUnavailableException` with a retry-later message |

The distinction is deliberate: a `4xx` means Entry sent something the engine considers invalid, so the
planner must fix the edits; a `5xx` means try again. For route sending, `502` means the route was **not**
sent.

### Timeouts

One shared `RestTemplate` bean: connect timeout 1 minute, read timeout 3 minutes. These apply to every
Engine call, including `evaluate` and `legs`, which are interactive. A 3-minute read timeout on an
interactive request is far longer than any client-side timeout, so the browser gives up first.

The property `spring.optimization.engine.timeout` (value 900) is declared and never read; it does not
change these values.

---

## 3. Engine → Entry (callbacks)

Base path `/api/v1/solutions/callbacks`. `SecurityConfig` requires `ROLE_ENGINE_SERVICE` on the
decoded, normalized callback path (`SEC-012`, no longer `permitAll`), granted by
`ApiKeyAuthenticationFilter` when header `X-API-Key` matches Entry's `engine.api.key` in constant
time (`SEC-004`).

| Endpoint | Payload | Effect |
|---|---|---|
| `POST /complete` | `job_id`, `external_job_id`, solution with routes, stops, unassigned orders, Pareto candidates | checks order/vehicle branch ownership (`SEC-013`), persists the solution, certifies LEZ, sets job `COMPLETED`, publishes the completion event |
| `POST /failed` | `job_id`, `external_job_id`, `error_message` | if `PROCESSING`: job → `FAILED`, `completed_at`, message stored, failure e-mail |
| `POST /cancelled` | `job_id`, `reason` | if `PROCESSING`: job → `CANCELLED`, `completed_at`, reason stored in `error_message` |
| `POST /progress` | `job_id`, `progress` | loads the job and logs; **nothing is written** |

### Completion rules

| Situation | Answer | Why |
|---|---|---|
| `PROCESSING` or `FAILED`, same branch, and no solution exists | `200`, work done | normal path |
| a solution already exists for the job | `200`, ignored | idempotency: `solutions.job_id` is `UNIQUE` and the service checks `findByJobId` first |
| job still `PENDING` | `503 JobNotReadyException` | the dispatch status update has not completed yet; the engine must retry |
| job `CANCELLED` or `COMPLETED` | `200`, ignored | terminal state guard prevents overwriting cancellation or completed result |
| payload references missing or foreign-branch orders/vehicles | `422 CallbackRejectedException` (`0040001`) | `SEC-013` branch check fails before any order transition or write; job stays unfailed and engine moves payload to `poison/` |
| job `FAILED` | accepted | a retry after a transient failure may still deliver a valid result |

The `503` case is why the engine's retry exists and why a 5xx is retried while a 4xx is poisoned: a
`503` from a race is temporary, a `400`/`422` payload or branch-ownership error is not.

Order status is part of the same transaction: planned orders move to `ON_ROUTE`, unplanned ones to
`UNASSIGNED`, and a business-rule violation aborts the whole callback.

### Failure rules

`/failed` updates a job only while it is in `PROCESSING` (other statuses are ignored) and marks it
`FAILED`. It also sends the failure e-mail **directly**, not through the event: the completion
listener is bound to a successful persistence transaction and a failure has no solution to point at.

`/cancelled` likewise updates only a job still in `PROCESSING` (marking it `CANCELLED`) and sends **no**
notification. `EmailService` contains `sendOptimizationCancelledEmail`, but nothing calls it. The
cancellation is visible in the UI and nowhere else.

`/progress` is a stub. Entry has no progress column, the engine never posts to it, and the handler's
body is three commented-out TODOs. It exists and answers `200`.

### Idempotency and ordering

Callbacks may arrive twice (engine read timeout after Entry committed, spool retry after a partial
success) and out of order (a late `cancelled` after `complete`). The guards are:

1. the job state machine (terminal states ignore most events),
2. `solutions.job_id UNIQUE` plus an explicit existence check,
3. LEZ certification keyed on the job's frozen ruleset hash, so re-certifying is stable.

---

## 4. Engine outbox and retry

The engine has no database. Before posting a completion callback it writes the payload to
`.data/results/pending/job-<id>.json.gz`; the file is the record of a result that has not been
acknowledged.

| Step | Behaviour |
|---|---|
| Write | temp file then atomic move, so a crash never leaves a half-written payload |
| Post | `POST /solutions/callbacks/complete` with `X-API-Key` |
| 2xx | move to `sent/` |
| 4xx | move to `poison/` with the status and body recorded — retrying an identical payload cannot help |
| 5xx, timeout, connection refused | stay in `pending/`, attempt counter incremented |
| Retry schedule | first retry ~60 s after start-up, then fixed 120 s; at most 20 attempts, then poison |
| Retention | `sent/` 7 days, `poison/` 30 days, daily at 03:00; `pending/` never deleted |

Because every retry re-reads from disk, a result survives an engine restart. Because the spool is a
local directory, it does not survive a lost volume and is not shared between replicas.

Operational endpoints exist for the spool: `GET /api/v1/optimization/{jobId}/result` returns the stored
payload and `POST /api/v1/optimization/{jobId}/resend` re-posts it. Entry never calls either; they are
manual recovery tools.

Failure and cancellation callbacks are **not** spooled. If they fail, they are only logged: a job may
therefore stay `PROCESSING` in Entry with no pending spool entry to ever fix it. This is the worst
recovery gap in the system.

---

## 5. Geocoding

`GeocodingService` calls Goong (`geocoding.goong.uri`, default `https://rsapi.goong.io/Geocode`) with
`address` and `api_key` as query parameters.

| Aspect | Behaviour |
|---|---|
| Enabled | `geocoding.enabled=true`; when false, `geocode()` returns `null` without any call |
| Trigger | order create, order update, order import — only when the address is present and coordinates are absent |
| Success | first result's `geometry.location` → latitude/longitude |
| No result | `null` → the order is rejected with a validation error on `address` |
| Exception | `null`, and only the exception class is logged — the message can contain the URL, which carries the key |
| Caching | none; the same address is geocoded again on the next order |

The key is in a query parameter, so it appears in any proxy access log that records URLs. The code's
own log line deliberately avoids it.

---

## 6. Client-side routing and tiles

| Integration | URL | When used | Notes |
|---|---|---|---|
| OSRM | `https://router.project-osrm.org` | only when a stored leg has no geometry or no instruction | driver view and planner map; public demo server, no SLA, no key |
| Google raster tiles | `https://mt1.google.com/vt/lyrs=m&x={x}&y={y}&z={z}` | every Leaflet map | no attribution configured, no key; usage outside Google's terms is a licence question, not a technical one |

Both are hard-coded in five components. There is no configuration property and no environment
override, so a deployment cannot point them at a self-hosted service without a code change.

The server never calls OSRM: stored leg geometry comes from the engine's GraphHopper graph.

---

## 7. Notification integrations

| Channel | Trigger | Recipient | Failure handling |
|---|---|---|---|
| E-mail (success) | `JobCompletionEvent` after commit, `@Async` | the planner who submitted the job | logged; the job stays `COMPLETED` |
| E-mail (failure) | failure callback, direct call | the planner | logged |
| Slack | `JobCompletionEvent` after commit | `branches.branch_webhook_url` | logged warning; skipped when the branch has no URL |

The event is published inside the callback transaction and handled after commit, so a rollback sends
nothing. Slack is one webhook per branch, set out of band — there is no endpoint and no screen to
change it, and `users.slack_user_id` is stored but never read.

Both channels run on the Entry async executor (core 2, max 5, queue 100). Under load, notifications
queue behind dispatch work.

Known template-path defect (`VERIFIED` in `EmailService.java`, live SMTP delivery `NOT_VERIFIED`):
`sendOptimizationSuccessEmail` passes `"optimization-success"` (which resolves cleanly to
`classpath:/templates/optimization-success.html`), whereas `sendOptimizationFailureEmail` passes
`"/resources/templates/optimization-failure"` and the unused `sendOptimizationCancelledEmail` passes
`"/resources/templates/optimization-cancelled"`. With Thymeleaf's default `classpath:/templates/`
prefix, those `/resources/templates/...` names look up non-existent paths, so failure e-mail template
rendering throws, is caught, and logs an error without delivering mail.

## Sources

`GVRP_Entry_API/src/main/java/org/truong/gvrp_entry_api/service/integration/external_api/EngineApiClientImpl.java`,
`GVRP_Entry_API/src/main/java/org/truong/gvrp_entry_api/service/{OptimizationJobService,OptimizationCallbackService,EmailService,GeocodingService}.java`,
`GVRP_Entry_API/src/main/java/org/truong/gvrp_entry_api/service/{notify,event}/**`,
`GVRP_Entry_API/src/main/java/org/truong/gvrp_entry_api/controller/{OptimizationCallbackController,OptimizationJobController}.java`,
`GVRP_Entry_API/src/main/java/org/truong/gvrp_entry_api/config/SecurityConfig.java`,
`GVRP_Entry_API/src/main/java/org/truong/gvrp_entry_api/security/ApiKeyAuthenticationFilter.java`,
`GVRP_Entry_API/src/main/java/org/truong/gvrp_entry_api/config/RestTemplateConfig.java`,
`GVRP_Engine_API/src/main/java/org/truong/gvrp_engine_api/{controller/OptimizationController,config/EngineLimits,security/ServiceKeyFilter,exception/GlobalExceptionHandler,service/CallbackService,service/ResultSpool,service/CallbackRetryScheduler,service/SpoolRetentionSweeper,service/SolverDeadline,service/RouteEvaluationService,service/LegsService,job/JobRegistry}.java`,
`GVRP_Engine_API/src/main/resources/application.properties`,
`GVRP_Entry_API/src/main/resources/application.properties`,
`GVRP_Entry_client_v2/src/app/features/**` (OSRM fallback, tile layers).
