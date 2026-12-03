# 04 — Security and tenancy

What the code enforces, in the order a request meets it. This document states behaviour; the
findings derived from it belong to `docs/security/SECURITY_CHECKLIST.md` and are referenced, not
duplicated.

Diagram: [sequence-auth.svg](diagrams/sequence-auth.svg) ([source](diagrams/sequence-auth.puml)).

---

## 1. Model in one paragraph

The API is stateless. A browser posts a branch name, a username and a password to
`/api/v1/auth/login`; the server resolves the branch by name, authenticates the user within that
branch, and returns a JWT carrying `userId`, `branchId` and `role` with a 24-hour lifetime. Every later
request carries `Authorization: Bearer <token>`. The filter parses claims once, reloads the user row,
refuses the token if the account is disabled or locked or if `userId`, `branchId` or `role` disagrees
with the reloaded user (`BR-008`, `SEC-016`), and puts `userId`, `branchId` (from the reloaded user)
and `role` into request attributes. Controllers never accept a branch id from the client: they read
`CurrentUserUtil.getCurrentBranchId()`.

Two separate service-key authentication paths secure internal boundaries: `X-API-Key` on Engine→Entry
callbacks (`ApiKeyAuthenticationFilter` → `ROLE_ENGINE_SERVICE`) and `X-Engine-Key` on Entry→Engine
calls (`ServiceKeyFilter`).

---

## 2. Filter chain

| Order | Filter | Scope | Effect |
|---|---|---|---|
| 1 | `ApiKeyAuthenticationFilter` | runs inside `SecurityFilterChain` only (`apiKeyFilterRegistration.setEnabled(false)`), no raw-URI prefix check (`SEC-012`) | if `X-API-Key` is absent, passes through; if present, constant-time compares with `engine.api.key` (`SEC-004`) → `ENGINE_SERVICE` (`ROLE_ENGINE_SERVICE`) or `401 {"error":"Unauthorized","message":"Invalid API key"}` |
| 2 | `JwtAuthenticationFilter` | every request | parses claims once (`R-5`), reloads user by username, validates `enabled`, `accountNonLocked`, `userId`, `branchId`, `role` (`SEC-016`, `R-6`), and sets request attributes from the reloaded user |
| 3 | `SecurityFilterChain` authorisation | every request | decoded-path rules below |
| 4 | `JwtAuthenticationEntryPoint` | unauthenticated | delegates via `HandlerExceptionResolver` to `GlobalExceptionHandler` → unified `401 {"errors":[{"code":"0040102","message":"Unauthorized."}]}` (`PR #50`, `E-1`) |
| 5 | `RoleAccessDeniedHandler` | authenticated but wrong role | `403 {"errors":[{"code":"0040301","message":"Access forbidden."}]}` in the unified error envelope |

Both custom filters are registered `before(UsernamePasswordAuthenticationFilter)`, so the API key
filter runs first and the JWT filter cannot overwrite its authentication — a callback request carries
no `Authorization` header in any case.

### Token validation details

* Signature and expiry are checked once (`parseValidClaims`) with `spring.gvrp.jwt.secret-key`.
* The user is loaded **by the token's username**, then `userId`, `branchId` and `role` claims are all
  compared with the loaded user (`SEC-016`). Any mismatch leaves the request unauthenticated (`401`).
* `enabled` and `accountNonLocked` are re-checked on every request, so disabling or moving a user is
  effective immediately (`BR-008`, `SEC-016`).
* The **`branchId` request attribute comes from the reloaded user row**, which matches the verified
  token claim. See §5.

### Login

`POST /api/v1/auth/login` resolves the branch by name (`404` when unknown), then authenticates with a
branch-aware provider so that the same username can exist in two branches at the authentication step.
Because `users.username` is globally unique in the schema, that provider's flexibility is not
exercised by real data — see §6.

---

## 3. Authorisation rules

| Rule | Path matcher | Requirement |
|---|---|---|
| Public | `/api/v1/auth/**` | none (`POST /register` always answers `403 0040301`, `SEC-AUTH-002`) |
| Public | `/swagger-ui/**`, `/v3/api-docs/**` | none — but `springdoc` is not a dependency, so these are 404s |
| Public | `/actuator/health` | none — actuator is not a dependency either |
| Engine callback | `/api/v1/solutions/callbacks/**` | `ROLE_ENGINE_SERVICE` enforced on decoded, normalized path (`SEC-012`); granted only by valid `X-API-Key` |
| Driver | `/api/v1/driver/**` | `ROLE_DRIVER` |
| Planner | `/api/v1/**` | `ROLE_PLANNER` |
| Everything else | `anyRequest()` | authenticated |

Consequences of this shape:

* `CUSTOMER` can authenticate but reaches nothing: it matches neither role rule.
* A `DRIVER` cannot read any planner endpoint, including the send history of their own route; the
  driver view uses `/api/v1/driver/**` only.
* Callback endpoints are no longer `permitAll`: encoded path variants such as `/api/v1/solutions/%63allbacks/`
  are normalized by Spring Security before evaluating `hasRole("ENGINE_SERVICE")`, so missing or invalid
  `X-API-Key` fails closed (`SEC-012`).
* `hasRole("PLANNER")` means authority `ROLE_PLANNER`; the role column value `PLANNER` is mapped
  accordingly by the user-details adapter.

Error-envelope consistency (`PR #50`, `E-1`): `JwtAuthenticationEntryPoint` (`401`),
`RoleAccessDeniedHandler` (`403`), and Engine's `ServiceKeyFilter` (`401`) all emit the unified
`{"errors":[{code, message}]}` envelope. Only Entry's `ApiKeyAuthenticationFilter` invalid-key `401`
still writes `{"error": "Unauthorized", "message": "Invalid API key"}`.

---

## 4. Two authentication schemes, two service keys

| Direction | Header | Expected secret properties (Entry / Engine) | Shared env var |
|---|---|---|---|
| Engine → Entry callback | `X-API-Key` | Entry: `engine.api.key` · Engine: `entry.api-key` | `GVRP_ENGINE_CALLBACK_KEY` |
| Entry → Engine request | `X-Engine-Key` | Entry: `engine.inbound-key` · Engine: `gvrp.security.inbound-key` | `GVRP_ENGINE_INBOUND_KEY` |

Both boundaries verify keys in constant time (`MessageDigest.isEqual`) and fail closed when unset.
On Engine (`SEC-010`, `SEC-ENGINE-001`), `ServiceKeyFilter` rejects every request without a valid
`X-Engine-Key` using unified `401 0040102`, with a single exact exemption for
`GET /api/v1/optimization/health`. Rotating either key requires updating both services and restarting
them; rotating `X-API-Key` mid-flight parks callbacks in Engine `poison/` with `401`, while
misconfiguring `X-Engine-Key` surfaces as `502 EngineUnavailableException` on interactive Entry
evaluate/legs calls. Residual on Engine: port 8081 may still be network-reachable (calls fail `401`
without key), and GraphHopper matrix building runs outside `SolverDeadline`.

---

## 5. Tenant isolation

A branch is the tenant. The enforcement pattern is uniform and mechanical:

1. The branch id is taken from the token, never from the body, path or query.
2. Branch-owned rows are loaded with a branch predicate in the repository where one exists
   (`findByIdAndBranchId`, `findAllByBranchId…`), or loaded and checked
   (`findById(...).filter(found -> belongsTo(found, branchId))`).
3. Another branch's id produces **404**, not 403, so the caller cannot tell the row exists.
4. Batch operations resolve each id inside the branch and report foreign ids as failures rather than
   silently skipping them.
5. Rows that hang off a branch-owned parent are reached through the parent: a solution through its job,
   a route through its solution, a stop through its route.

Repositories with branch-scoped finders: `DepotRepository`, `VehicleRepository`, `VehicleTypeRepository`,
`FleetRepository`, `OrderRepository`, `OptimizationJobRepository`, `VehiclePermitRepository`,
`BranchZoneRepository`, `BranchZoneRuleRepository`, `ParetoCandidateRepository`, `UserRepository`.
Repositories **without** one: `SolutionRepository`, `RouteRepository`, `RouteStopRepository`,
`RouteSendRepository`, `ZoneTemplateRepository`, `ZoneRuleTemplateRepository`, `BranchRepository`. For
the first four, isolation rests on the load-then-check pattern in the service; a new query added to
those repositories has no compile-time reminder to scope it, which is how the pattern is usually
broken.

### Where isolation depends on the token rather than the row

Since 2026-11-10 ([`SEC-AUTH-002`](../_history/decisions/SEC-AUTH-002.md), SEC-016) `JwtAuthenticationFilter`
refuses a token whose `branchId` or `role` claim differs from the user reloaded at request time (the
request stays unauthenticated, `401`), and takes the `branchId` request attribute from the reloaded
user. A user moved to another branch must log in again. Covered by `JwtClaimBindingTest` and
`TenantBindingAccessTest`. There is still no revocation: a token stays valid while its claims match.

Additional tenant-oracle and boundary hardening implemented across `SEC-013`, `SEC-014`, `SEC-017`,
`SEC-018`, and `SEC-007`:

* `OptimizationCallbackService` verifies all order and vehicle IDs against the job's branch before
  any status transition or write; mismatches raise `422 CallbackRejectedException` (`SEC-013`).
* `OrderService.bulkUpdateStatus` echoes `orderCode: null` for missing or foreign IDs (`SEC-014`).
* `OptimizationJobService.submitJob` returns identical `404` (`0040402`, no `field`) for missing and
  foreign orders/vehicles (`SEC-017`).
* `RouteSendService.sendRoute` validates solution ownership and route membership *before* acquiring
  `findWithLockById`, and returns identical `404` for missing, foreign, or ineligible solutions,
  routes, and drivers (`SEC-018`).
* `VehicleService` validates branch ownership of fleet, depots, and vehicle type before checking global license
  plate uniqueness on `createVehicle` (`409 "License plate is not available."`, `SEC-007`), and on
  `updateVehicle` verifies `findByIdAndFleetBranchId` → global plate uniqueness → optional new
  depot/type ownership.

### Client-side tenant isolation and XSS hardening

* `SessionResetService.resetBranchState()` runs on every login, logout, and `401` interception to
  clear root singleton stores and lazy `MapService` reset hooks, while generation counters drop late
  responses from previous sessions (`SEC-011`, `SEC-CLIENT-002`).
* `escapeHtml` (`shared/utils/html.utils.ts`) escapes untrusted strings interpolated into Leaflet
  popups, tooltips, and `divIcon.html` (`SEC-015`, `SEC-XSS-001`; `index.html` still has no CSP header).

### Cross-tenant tests

Isolation is exercised by repository and service tests for master data, orders, jobs, solutions, routes
and sends (`FleetServiceTest`, `OrderServiceTest`, `OptimizationJobTenantIsolationTest`,
`RouteSendTenantIsolationTest`, `SecurityPr1ApiTest`, and the classes named in `04-test-design/test-cases.csv`).

---

## 6. Identity model problems visible in the schema

| Observation | Consequence |
|---|---|
| `users.username` is globally `UNIQUE` | BR-009 says a username is unique per branch. The schema is stricter, so two branches cannot reuse a username, and the branch-aware login provider has nothing to disambiguate. Contradiction between rule and schema — unresolved. |
| `users.email` and `users.slack_user_id` are globally `UNIQUE` | The same person cannot exist in two branches with the same e-mail. |
| `users.slack_user_id` is never read | Stored, unique, unused. |
| `branches.branch_webhook_url` has no writer | Slack routing is configured by direct SQL. |
| No `@Version` on any entity | Two planners editing the same solution or order produce last-write-wins; there is no optimistic locking anywhere, and only the route-send path has an explicit concurrency guard. |

---

## 7. Secrets

Since 2026-11-04 (`SEC-001` partially fixed), tracked `application.properties` files contain `${ENV:}`
placeholders only and activate `application-local.properties` (gitignored, templated via
`application-local.properties.example`), enforced in CI by `tools/check-secrets.mjs`. Secret values are
never reproduced here; the property/env names are:

| File | Property / env var |
|---|---|
| Entry `application.properties` | `spring.datasource.password` (`GVRP_DB_APP_PASSWORD`), `spring.gvrp.jwt.secret-key` (`GVRP_JWT_SECRET`), `spring.mail.username` / `spring.mail.password` (`GVRP_MAIL_USERNAME`, `GVRP_MAIL_PASSWORD`), `engine.api.key` (`GVRP_ENGINE_CALLBACK_KEY`), `engine.inbound-key` (`GVRP_ENGINE_INBOUND_KEY`), `geocoding.goong.api-key` (`GVRP_GOONG_API_KEY`) |
| Engine `application.properties` | `entry.api-key` (`GVRP_ENGINE_CALLBACK_KEY`), `gvrp.security.inbound-key` (`GVRP_ENGINE_INBOUND_KEY`) |
| Local profiles (gitignored) | `GVRP_{Entry,Engine}_API/src/main/resources/application-local.properties` (copy of `*.example`) |

Historical credentials remain in git history (`SEC-001`), and MySQL `root` user / Gmail app password /
Goong key rotation plus `SEC-005` test passwords remain open in `docs/security/SECURITY_CHECKLIST.md`.
`AGENTS.md` §15 forbids history rewriting without a user decision; CI's `gitleaks` job scans new push/PR
commits only.

Handling rules the code already follows:

* Geocoding logs only the exception class, because the message can contain the URL with the key.
* `ApiKeyAuthenticationFilter` logs rejection warnings without key values; Engine `ServiceKeyFilter` logs startup key-configuration warnings only (no per-request rejection log).
* `GlobalExceptionHandler.handleHttpMessageNotReadable` answers `"Malformed request body."` and logs
  only the cause simple class name (`SEC-019`); `handleTypeMismatch` omits `ex.getValue()`;
  `JobCleanupService` logs job ID and exception class only (`SEC-LOW-001`).
* No secret is written to the database.

Handling rules the code breaks:

* `EmailService` logs the recipient's address at INFO (`AGENTS.md` §15 forbids PII in logs).

---

## 8. Transport and browser policy

| Aspect | As implemented |
|---|---|
| TLS | not configured in the application; no proxy, no certificate, no redirect in the repository |
| CSRF | disabled — sound, because no cookie session exists and the token is a header |
| CORS | `/api/**` from `http://localhost:*`, `http://127.0.0.1:*`, `http://192.168.*.*:*`; methods `GET, POST, PUT, PATCH, DELETE, OPTIONS`, headers `*`, credentials allowed, preflight cached 3600 s |
| Cookies | none set by the API |
| Session & storage | client-side `StorageService` (SSR-safe wrapper); `SessionResetService` clears branch-owned state on login/logout/401 (`SEC-011`, `SEC-CLIENT-002`) |
| XSS escaping | `escapeHtml` applied to Leaflet map popups, tooltips, and `divIcon.html` (`SEC-015`, `SEC-XSS-001`) |
| CSP / security headers | none configured in `index.html` or the APIs |

The 192.168 pattern admits any host on a typical office LAN as a credentialed origin. Combined with
TLS being absent from the repository, the practical deployment assumption is a trusted internal
network, which is not written down anywhere.

---

## 9. Gaps that a security review must treat as open

*(Closed since `c52bb17`: `SEC-008` self-register stub now returns `403`, `SEC-010` Engine auth via
`X-Engine-Key`, `SEC-011`..`SEC-019`, and import row/geocode ceilings.)*

Open gaps tracked across `docs/security/SECURITY_CHECKLIST.md` and code inspection:

1. Remaining `SEC-001` actions: dedicated `gvrp_app` DB user (`rotate-db-app-user.ps1`), Gmail/Goong
   provider key rotation, and git history decision.
2. `SEC-005`: test-account passwords in `work-items/DRIVER-MAP-004/request.md` must be changed/never reused.
3. No server-side logout or token revocation: a leaked valid token stays accepted until its 24 h expiry.
4. No rate limiting on login or planning submission.
5. No TLS configuration in repo, wide `192.168.*.*` CORS pattern with credentials, and no CSP header.
6. Framework loggers (`org.springframework.security`, `org.springframework.web`) ship at `DEBUG`, and
   `EmailService` logs personal e-mail addresses at `INFO`.
7. `spring.jpa.hibernate.ddl-auto=update` in `application.properties` instead of `validate` + migrations.
8. Schema contradiction between BR-009 (per-branch username) and global unique index `users.username`,
   plus global uniqueness of `vehicles.vehicle_license_plate` (`SEC-007` residual).
9. `spring.servlet.multipart.max-file-size` / `max-request-size` commented out (framework default), and
   GraphHopper matrix build outside `SolverDeadline`.

## Sources

`GVRP_Entry_API/src/main/java/org/truong/gvrp_entry_api/config/SecurityConfig.java`,
`.../security/**` (`jwt/JwtAuthenticationFilter`, `ApiKeyAuthenticationFilter`,
`jwt/JwtAuthenticationEntryPoint`, `RoleAccessDeniedHandler`, `CustomUserDetailsService`,
`BranchAwareAuthenticationProvider`, `CurrentUserUtil.java`),
`.../config/WebConfig.java`, `.../exception/GlobalExceptionHandler.java`,
`.../controller/{AuthController,OptimizationCallbackController}.java`,
`.../service/{SolutionService,OptimizationJobService,OptimizationCallbackService,RouteSendService,VehicleService,JobCleanupService}.java`,
`.../repository/*.java`,
`GVRP_Engine_API/src/main/java/org/truong/gvrp_engine_api/{security/ServiceKeyFilter,config/EngineLimits,exception/GlobalExceptionHandler}.java`,
`GVRP_Entry_API/src/main/resources/application.properties`,
`GVRP_Entry_API/src/main/resources/application-local.properties.example`,
`GVRP_Engine_API/src/main/resources/application.properties`,
`GVRP_Engine_API/src/main/resources/application-local.properties.example`,
`GVRP_Entry_client_v2/src/app/{core/services/session-reset.service.ts,shared/utils/html.utils.ts}`,
`information_schema.statistics` for `gvrp_db.users` (read-only),
`docs/security/SECURITY_CHECKLIST.md`.
