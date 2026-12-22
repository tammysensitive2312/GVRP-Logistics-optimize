# Security Checklist and Open Findings

Project rules: `AGENTS.md` section 14 (Test Integrity) and section 15 (Security and Tenant Isolation).

Tenancy model: each `Branch` is a separate company. Cross-branch data exposure is the highest-severity defect class.

Never write secret values into this file. Name the file and property only.

---

## 1. Open findings

| ID | Severity | Finding | Evidence | Status |
|---|---|---|---|---|
| SEC-001 | Critical | Credentials committed to git. `GVRP_Entry_API/src/main/resources/application.properties` holds literal values for `spring.datasource.password`, `spring.gvrp.jwt.secret-key`, `spring.mail.password`, `engine.api.key`, `geocoding.goong.api-key`. `GVRP_Engine_API/src/main/resources/application.properties` holds `entry.api-key`. Remote: GitHub. | File present in git index (checked 2026-10-16); values are literals, not `${...}` placeholders. Impact: with the JWT key anyone can mint a token for any branch, which bypasses every tenant check. | PARTIALLY FIXED 2026-11-04: tracked files now use `${ENV:}` placeholders (no literal secrets at HEAD), skip-worktree removed, `tools/check-secrets.mjs` in CI; JWT secret and Engine↔Entry callback key rotated locally. Still OPEN: DB credential (app uses MySQL `root` of the shared `sembackend` container — run `tools/security/rotate-db-app-user.ps1`), Gmail app password and Goong API key (rotate at the providers), git history (user decision). See actions below. |
| SEC-002 | High | Possible cross-branch access to solutions (IDOR). `SolutionController` endpoints `GET /{id}`, `GET /{id}/latest-revision`, `GET /{id}/revision-chain`, `POST /{id}/evaluate`, `POST /{id}/revisions` load the solution by ID only (`SolutionRepository.findWithDetailsById`, `findById`) and do not compare its branch with the caller's branch. No tenant filter, aspect or interceptor was found. | Static inspection of `SolutionController`, `SolutionService`, `RouteCustomizationService`, `SolutionRepository` (2026-10-16). | FIXED on branch `fix/sec-tenant-001` (`GVRP_Document/_history/decisions/SEC-TENANT-001.md` [git history: `work-items/SEC-TENANT-001`], done 2026-10-16; unit tests + manual cross-branch test) |
| SEC-003 | High | Audit of all Entry API controllers (2026-10-16) found the same pattern in vehicle create/update, fleet create (foreign depots/types) and route send history. | `GVRP_Document/_history/decisions/SEC-TENANT-001.md` (git history: `work-items/SEC-TENANT-001/context.md`) | FIXED on branch `fix/sec-tenant-001` (`GVRP_Document/_history/decisions/SEC-TENANT-001.md`) |
| SEC-004 | Low | Engine callback API key is compared with `String.equals` (not constant-time) in `ApiKeyAuthenticationFilter`. The callback path is `permitAll` in `SecurityConfig` but is protected by this filter. | Static inspection. | FIXED on `master` 2026-11-04 (`d4420b4`, constant-time compare in `GVRP_Document/_history/decisions/SEC-CALLBACK-001.md` [git history: `work-items/SEC-CALLBACK-001`]) |
| SEC-005 | Low | `work-items/DRIVER-MAP-004/request.md` contains local test-account credentials, now tracked in git. | File content (2026-10-16). | OPEN: change those test passwords; never reuse them |
| SEC-006 | Medium | No role checks outside `RouteSendService`: a DRIVER token can call planner endpoints of its own branch (orders with customer data, vehicles, solutions). Conflicts with the intent of DRIVER-DELIVERY-001 DD-022. | Static inspection of all controllers (2026-10-16). | FIXED on branch `fix/sec-role-001` (`GVRP_Document/_history/decisions/SEC-ROLE-001.md` [git history: `work-items/SEC-ROLE-001`], done 2026-10-16; policy: DRIVER only driver API, CUSTOMER blocked) |
| SEC-007 | Low | `VehicleService.createVehicle` checks license-plate uniqueness globally, revealing whether a plate exists in another branch. | Static inspection. | FIXED (partially) on `master` 2026-11-11 (`e6edc43`, `GVRP_Document/_history/decisions/SEC-LOW-001.md` [git history: `work-items/SEC-LOW-001`]): the caller's own fleet, depot and type are checked first; a duplicate plate answers 409 "License plate is not available." on create and update (was 500; update was unchecked). Runtime-verified 2026-11-11. Residual (accepted): plates stay globally unique, so a planner with valid own references can still learn that a plate exists elsewhere; per-branch plates need the SQL in git history `work-items/SEC-LOW-001/design.md` (not applied). |
| SEC-008 | Low | `POST /api/v1/auth/register` (public) returns "User registered successfully" without creating a user. | Static inspection of `AuthController`. | FIXED on `master` 2026-11-11 (`ea49455`, `GVRP_Document/_history/decisions/SEC-AUTH-002.md` [git history: `work-items/SEC-AUTH-002`]): every `POST /api/v1/auth/register` answers the same 403 `0040301` without reading the body or querying users (also closes audit lead #12). Runtime-verified 2026-11-11 (403 ×4 for existing, fresh, empty and malformed input). Closed 2026-12-07 (`DOC-SYNC-001`, `4fe8053`): `TC-D01-005` in `GVRP_Document/04-test-design/test-cases.csv` updated to `403 0040301`. |
| SEC-009 | Medium | `JwtAuthenticationFilter` does not check `UserDetails.isEnabled()`: a disabled user keeps API access until the token expires (24 h). | Static inspection (2026-10-16). | FIXED on branch `fix/sec-session-001` (`GVRP_Document/_history/decisions/SEC-SESSION-001.md` [git history: `work-items/SEC-SESSION-001`], done 2026-10-17) |
| SEC-010 | Medium | Engine API has no request authentication and no rate limit. Every `GVRP_Engine_API` endpoint (`/api/v1/optimization/**`: submit, evaluate, progress, and since LEZ-001 P1b the synchronous `POST /api/v1/optimization/legs`, up to 1,000 routing queries per request) answers anyone who can reach its port, so routing and solver capacity can be consumed by any host on the network. SEC-004 covers only the key check on the Entry callback path, not the engine's inbound API. | Static inspection 2026-10-27: no Spring Security dependency use, no authentication or key filter class under `GVRP_Engine_API/src/main/java`; `work-items/LEZ-001/implementation.md` §P1b Security, `review-p1b.md` §6. | FIXED on `master` 2026-11-10 (`2b1167b`, `GVRP_Document/_history/decisions/SEC-ENGINE-001.md` [git history: `work-items/SEC-ENGINE-001`]): every Engine request needs `X-Engine-Key` (`GVRP_ENGINE_INBOUND_KEY`, separate from the callback key; constant-time; fail closed), only an exact `GET /api/v1/optimization/health` is open; iterations/threads and list sizes have server ceilings (400/413) and each solve has a 7200 s runtime cap (audit leads #6 and #7). Runtime-verified 2026-11-10: all endpoints 401 without key, job 96 end to end with key. Residual: async job concurrency not verified, matrix build outside the cap, port 8081 still reachable on the network (now useless without the key). |
| SEC-011 | High | Client-side cross-branch exposure in `GVRP_Entry_client_v2`. Root singleton stores (`SolutionStore`, `DepotStore`, `VehicleTypeStore`, `StateService`, `VehicleSelectionService`, `JobPollingService`) outlived logout and login: the navbar logout cleared only the stored auth/app-state keys, and login reset nothing. A planner of branch A who loaded solution 92, then signed in as a planner of branch B in the same tab without reload, still saw solution 92. The server was not involved: `SolutionService.getSolutionDetail` filters by the JWT branch (SEC-002). | Reported by the user 2026-11-01; code inspection of `auth.service.ts`, `navbar.component.ts`, `auth.interceptor.ts`, `solution.store.ts`. | FIXED on `master` 2026-11-01: central `SessionResetService.resetBranchState()` called on every logout path, on 401 and on every login; stores ignore responses of requests started before a reset; explicit logout keeps no `lastUrl`. Specs: `core/services/session-reset.spec.ts`, `navbar/navbar-logout.spec.ts`. |
| SEC-012 | Critical | `ApiKeyAuthenticationFilter` decides whether to require the Engine callback key with `request.getRequestURI().startsWith("/api/v1/solutions/callbacks/")` on the raw URI, while `SecurityConfig` permits `/api/v1/solutions/callbacks/**` and Spring decodes the path. A percent-encoded path such as `/api/v1/solutions/%63allbacks/complete` skips the key check and reaches every callback handler unauthenticated. | `SEC-AUDIT-001` (`GVRP_Document/_history/decisions/SEC-AUDIT-001.md`): source trace (Spring Security 6.5.6 / Framework 6.2.12) and runtime 2026-11-04: plain path 401, encoded path 200 with the handler executed (git history: `work-items/SEC-AUDIT-001/runtime-validation.md`). | FIXED on `master` 2026-11-04 (`d4420b4`, `GVRP_Document/_history/decisions/SEC-CALLBACK-001.md`); runtime re-probe passed (git history: `work-items/SEC-AUDIT-001/runtime-validation.md`) |
| SEC-013 | Critical (with SEC-012) / High | `OptimizationCallbackService.saveSolution` resolves order and vehicle IDs from the callback with unscoped `findAllById` and changes order status without checking the job's branch, so a callback for a job of branch A writes and re-statuses orders and vehicles of branch B. Through SEC-012 (or SEC-010 / SEC-001) no credential is needed. | `SEC-AUDIT-001` runtime 2026-11-04: unauthenticated forged completion for job 70 (branch 1000) moved order #1 of branch 1 to `UNASSIGNED` and created solution 77 referencing it. | FIXED on `master` 2026-11-04 (`d4420b4`, `GVRP_Document/_history/decisions/SEC-CALLBACK-001.md`); runtime re-probe passed (git history: `work-items/SEC-AUDIT-001/runtime-validation.md`) |
| SEC-014 | Medium | `OrderService.bulkUpdateStatus` (`PATCH /api/v1/orders/status`) loads ids with unscoped `findAllById` and returns the foreign order's `order_code` in `failed[]`; `null` vs a code also reveals whether an id exists in any branch. | `SEC-AUDIT-001` runtime 2026-11-04: planner of branch 1 received branch-1000 codes `TEST-0331`, `TEST-0423`; no write. | FIXED on `master` 2026-11-04 (`f735b5b`, `GVRP_Document/_history/decisions/SEC-ORDERS-001.md` [git history: `work-items/SEC-ORDERS-001`]); runtime re-probe passed |
| SEC-015 | High | Stored XSS in `GVRP_Entry_client_v2`: depot, order, stop and zone names stored verbatim by the API are interpolated unescaped into Leaflet `bindTooltip` / `bindPopup` HTML strings (`zone-map.component.ts`, `marker.service.ts`, map and driver views); Leaflet assigns them with `innerHTML`; `index.html` has no CSP. Any planner can run script in the browser of every user who views that branch's maps. | `SEC-AUDIT-001` runtime 2026-11-04: depot 9005 named with an `<img onerror>` payload; hovering it on `/admin/zones` executed the handler. | FIXED on `master` 2026-11-04 (`e814d52`, `GVRP_Document/_history/decisions/SEC-XSS-001.md` [git history: `work-items/SEC-XSS-001`]); runtime re-probe passed. CSP not added (hardening follow-up) |
| SEC-016 | Medium | `JwtAuthenticationFilter` trusted the token's `branchId` claim as the tenant scope without comparing it with the reloaded user's branch (audit lead #9, `GVRP_Document/_history/decisions/SEC-AUDIT-001.md` [git history: `work-items/SEC-AUDIT-001/audit/NEEDS-VALIDATION.md` §9]): a user moved to another branch out-of-band kept the former branch's data for up to 24 h (`spring.gvrp.jwt.expiration-ms`). The `role` claim had the same issuance-time binding. | Static inspection 2026-11-10; confirmed by tests failing on unfixed code (`JwtClaimBindingTest`, `TenantBindingAccessTest.staleBranchToken_getOrder_unauthorizedAndServiceNotCalled`: 200 with old branch scope). Reachable only through out-of-band reassignment (no in-app path changes `User.branch`). | FIXED on `master` 2026-11-11 (`ea49455`, `GVRP_Document/_history/decisions/SEC-AUTH-002.md`): a token whose branch or role claim differs from the reloaded user is refused (401); the tenant scope comes from the user. Runtime: normal authenticated use verified 2026-11-11; the branch-move case is covered by tests only (needs a DB write). No revocation/token-version mechanism (out of scope). |
| SEC-017 | Medium | Cross-branch order code leak and existence oracle in `OptimizationJobService.submitJob`: `validateAndLoadOrders` returned foreign `order_code` in `field` while missing orders had no `field`; `validateAndLoadVehicles` returned `missingIds` in `field` while foreign vehicles had no `field`. | Static inspection of `OptimizationJobService` (2026-11-20/21). | FIXED on `master` (`09c348b`, merged via PR #43 `0568b51` / PR #46 `072f37b`; originally fixed 2026-11-22 on `fix/sec-pr1-tenant-and-errors`): both missing and cross-branch orders/vehicles return identical `RESOURCE_NOT_FOUND` without `field`; covered by `OptimizationJobTenantIsolationTest` and `SecurityPr1ApiTest` (unit + MockMvc tests; not yet runtime-tested). |
| SEC-018 | Medium | Cross-branch existence/status oracle and premature pessimistic lock in `RouteSendService.sendRoute`: `findWithLockById` locked the route before branch validation; foreign solutions returned `"belongs to another branch"` (and checked route membership / status beforehand); foreign/ineligible drivers returned `"is not an enabled driver of this branch"` vs not-found. | Static inspection of `RouteSendService` (2026-11-20/21). | FIXED on `master` (`09c348b`, merged via PR #43 `0568b51` / PR #46 `072f37b`; originally fixed 2026-11-22 on `fix/sec-pr1-tenant-and-errors`): branch ownership of solution and route membership are verified before acquiring `findWithLockById`; foreign or missing solutions, routes, and drivers return identical `RESOURCE_NOT_FOUND`; covered by `RouteSendTenantIsolationTest`, `SecurityPr1ApiTest`, and updated `RouteSendServiceLezTest` (unit + MockMvc tests; not yet runtime-tested). |
| SEC-019 | Low | `GlobalExceptionHandler.handleUnreadableBody` returned Jackson's `getMostSpecificCause().getMessage()` to clients (leaking internal class/package names) and logged it (risking logging rejected customer input values, `AGENTS.md` §15). | Static inspection of `GlobalExceptionHandler` (2026-11-20/21). | FIXED on `master` (`09c348b`, merged via PR #43 `0568b51` / PR #46 `072f37b`; originally fixed 2026-11-22 on `fix/sec-pr1-tenant-and-errors`): client always receives neutral `"Malformed request body."`, logs record only the simple cause class name; covered by `GlobalExceptionHandlerClientErrorsTest` and `SecurityPr1ApiTest` (unit + MockMvc tests; not yet runtime-tested). |

### Audit leads closed after SEC-AUDIT-001 (status 2026-11-11)

| Lead | Fingerprint | Outcome |
|---|---|---|
| #6, #7 | `EngineApiController.no-auth-boundary`, `EngineOptimization.unbounded-configured-work` | FIXED with SEC-010 (`GVRP_Document/_history/decisions/SEC-ENGINE-001.md`) |
| #8 | `session-reset.map-service-stale-zone-callback` | Confirmed (5 failing specs) and FIXED on `master` 2026-11-11 (`ffb53a5`, `GVRP_Document/_history/decisions/SEC-CLIENT-002.md` [git history: `work-items/SEC-CLIENT-002`]): late zone/route callbacks of a previous session are dropped and the map is cleared on reset. Two-planner browser check not run |
| #9 | `jwt-branch-claim-current-user-binding` | Confirmed and FIXED as SEC-016 |
| #10 | `OrderImportService:import-row-amplification` | Confirmed and FIXED on `master` 2026-11-11 (`e6edc43`, `GVRP_Document/_history/decisions/SEC-LOW-001.md`): imports above 10,000 rows or 5,000 rows to geocode are refused before any geocoding or DB access (`gvrp.import.max-rows`, `gvrp.import.max-geocode-rows`). Runtime 2026-11-11: 10,001 rows → 400, no write, no Goong call; ceiling later raised to 25,000 rows on `master` via PR #51 (`ef588c5`; `gvrp.import.max-geocode-rows` remains 5,000). Raised again to 50,000 rows (`gvrp.import.max-rows`, property only; code default `DEFAULT_MAX_IMPORT_ROWS` stays 25,000) together with Engine `gvrp.limits.max-orders=50000` by SCALE-50K-001 (2026-12-20, branch `claude/local-optimization-algorithms-61ca4f`, not yet merged). Measured cost of one 50,000-order job on the dev machine (i5-11400H 6C/12T, 16 GB): about 78 min wall time and 3.7 GiB peak heap under `-Xmx10g` (`GVRP_Benchmark/results/scale-50k/2026-12-20T07-23-00Z`); the 7200 s runtime cap still bounds the solve, the matrix build (about 6 min) stays outside it (SEC-010 residual). `gvrp.import.max-geocode-rows` unchanged; `AppConstant.MAX_ORDER_PAGE_SIZE` unchanged (25,000). |
| #11, #12 | plate and register existence oracles | SEC-007, SEC-008 |
| #14 | `JobCleanupService` delete chain | Confirmed and FIXED on `master` 2026-11-11 (`e6edc43`): the whole revision tree is deleted deepest-first, one transaction per job, a failing job is skipped and logged. Live sweep with dry-run off not run |
| #15 | `mcp.json/dbhub/latest-execution` | FIXED on `master` 2026-11-10 (`0b6b759`): dbhub pinned to 1.5.1 in `.mcp.json` and `.opencode/opencode.json` |

### Required actions for SEC-001 (status 2026-11-04)

Exposure as checked on 2026-11-04 (values never printed; hashes compared): the DB password and the then-current JWT secret are in git history (DB password also at HEAD until 2026-11-04); the Gmail app password, Goong key and callback key were never committed but were printed into an audit agent transcript (SEC-AUDIT-001, verifier v3-14), so they count as exposed.

| Credential | Property / env var | Status |
|---|---|---|
| JWT signing key | `spring.gvrp.jwt.secret-key` / `GVRP_JWT_SECRET` | ROTATED locally 2026-11-04 (new 88-char random value in `application-local.properties`; existing tokens are invalid) |
| Engine↔Entry callback key | `engine.api.key` (Entry), `entry.api-key` (Engine) / `GVRP_ENGINE_CALLBACK_KEY` | ROTATED locally 2026-11-04 (new value on both sides; callback with new key 200, without key 401) |
| Entry→Engine inbound key (new) | `engine.inbound-key` (Entry), `gvrp.security.inbound-key` (Engine) / `GVRP_ENGINE_INBOUND_KEY` | CREATED locally 2026-11-10 for SEC-ENGINE-001 (43-char random value in both git-ignored `application-local.properties`; never printed, never tracked). |
| MySQL credential | `spring.datasource.username/password` / `GVRP_DB_APP_PASSWORD` | OPEN — the app uses `root` of container `sembackend-db-1` (another project). User runs `tools/security/rotate-db-app-user.ps1` to move the app to a dedicated `gvrp_app` account with a new random password; rotating `root` itself affects the other project (user decision). |
| Gmail app password | `spring.mail.password` / `GVRP_MAIL_PASSWORD` | OPEN — revoke it in the Google account (App passwords), create a new one, put it in `application-local.properties`. |
| Goong geocoding key | `geocoding.goong.api-key` / `GVRP_GOONG_API_KEY` | OPEN — regenerate it in the Goong console, update `application-local.properties`. |
| Test-account passwords | `work-items/DRIVER-MAP-004/request.md` | see SEC-005 |

Prevention in place (2026-11-04): placeholders in tracked `application.properties` with `spring.profiles.active=${SPRING_PROFILES_ACTIVE:local}`; `application-local.properties.example` for both APIs; `tools/check-secrets.mjs` (+ tests) runs in CI and fails on literal secret values in tracked config; skip-worktree flags removed so local edits can no longer hide from git. Optional and destructive: rewrite history with `git filter-repo` and force-push (user decision; rotation is required either way). Enable GitHub secret scanning and push protection if available.

### Actions taken for SEC-002 and SEC-003

Done in `GVRP_Document/_history/decisions/SEC-TENANT-001.md` (git history: `work-items/SEC-TENANT-001/closure.md` for coverage and limitations). Original plan:

* Add branch-scoped lookups (for example `findWithDetailsByIdAndBranchId`).
* Take the branch from the authenticated principal (`CurrentUserUtil.getCurrentBranchId()`).
* Add tests proving that branch A gets not-found for branch B's solution on every endpoint listed above.
* Audit every controller under `GVRP_Entry_API/.../controller` for the same pattern.

---

## 2. Stage gates

### Gate A: every change (enforced by CI and review)

- [ ] CI green: build, unit tests, gitleaks
- [ ] No existing test modified, disabled or excluded without recorded user approval (AGENTS.md section 14)
- [ ] New endpoints authenticated; no unjustified `permitAll`
- [ ] Branch-owned data scoped to the principal's branch, with a cross-branch test
- [ ] No secrets, tokens or personal data in code, logs or evidence
- [ ] New dependencies named and verified

### Gate B: before any deployment, including staging

- [ ] SEC-001 resolved: credentials rotated and loaded from the environment
- [ ] SEC-002 and SEC-003 fixed, with cross-branch tests for every controller
- [ ] `logging.level.org.springframework.security` and `org.springframework.web` not at `DEBUG`
- [ ] HTTPS everywhere; CORS restricted to known origins
- [ ] Database user for the application has only the privileges it needs; `ddl-auto=update` replaced by migrations
- [ ] Request size limits on bulk upload and optimization inputs; solver time limit verified
- [ ] Rate limiting on login and optimization submission
- [ ] Dependabot alerts reviewed; no known critical vulnerabilities
- [ ] OWASP ASVS Level 1 checklist walked through once

### Gate C: before real users or real customer data

- [ ] Data inventory: which personal data is stored (customer name, phone, address, coordinates, driver data), where, who can read it, retention
- [ ] Legal review against Vietnam's personal data protection rules (Decree 13/2023/ND-CP and the Personal Data Protection Law; confirm current status with a qualified person)
- [ ] Tests and demos use synthetic data only
- [ ] Backup and restore tested; encryption at rest for the database
- [ ] External penetration test, if budget allows

---

## 3. Automated checks

| Check | Where | Notes |
|---|---|---|
| Build and unit tests | `.github/workflows/ci.yml` | Tests needing MySQL or the GraphHopper graph are excluded in CI; see the workflow comments. |
| Secret scanning | `.github/workflows/ci.yml` (gitleaks) | Scans pushed commits. Existing history already contains SEC-001. |
| Dependency updates | `.github/dependabot.yml` | Maven (both APIs), npm (client v2), GitHub Actions. |
| Static security analysis | Not yet configured | Candidate: Semgrep or CodeQL. |
