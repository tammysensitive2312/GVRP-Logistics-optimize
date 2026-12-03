# Drift Matrix — `c52bb17` (2026-10-29) → `HEAD` (`a4dbae0`, 2026-12-03)

Generated from `git diff --name-status c52bb17..HEAD` (`23` production code commits across `GVRP_Entry_API`, `GVRP_Engine_API`, and `GVRP_Entry_client_v2`), `docs/security/SECURITY_CHECKLIST.md`, `tools/system-test/`, and `node tools/qa-workflow/doc-integrity-check.mjs`.

## 1. Major Code Drift Clusters

| Cluster | Commits | Summary of Code Changes | Affected Documents & Test Specs |
|---|---|---|---|
| **C1. Engine Auth & Limits (PR #51 + SEC-ENGINE-001)** | `2b1167b`, `ef588c5` | `ServiceKeyFilter` enforces `X-Engine-Key` everywhere except exact `GET /api/v1/optimization/health`; `EngineLimits` `@ConfigurationProperties(prefix="gvrp.limits")` sets `maxOrders=25000`, `maxVehicles=5000`, `maxDepots=500`, `maxVehicleTypes=500`, `maxIterations=20000`, `maxThreads=16`, `maxRuntimeSeconds=7200`; property renamed from `gvrp.solver.max-runtime-seconds` to `gvrp.limits.max-runtime-seconds`; constructor DI cleanup. | `01-requirements/04-non-functional.md`, `02-system-design/{03-integration,04-security-and-tenancy}.md`, `03-basic-design/D08-engine/README.md` + diagrams, `04-test-design/02-system-test-plan.md`, `system-test-cases.csv` (`ST-SEC-014`, `ST-LIM-006`, `ST-LIM-008`) |
| **C2. Unified Error Envelope Entry↔Engine (PR #50 + E-1..E-7)** | `3be997d`, `0f1f56d`, `dd00886`, `92a8444` | Engine API `ErrorResponse` unified with Entry API `{ "errors": [ { code, message, field, resource, ... } ] }`; `ServiceKeyFilter` 401 returns `{"errors":[{"code":"0040102","message":"Unauthorized."}]}`; Entry `ResourceNotFoundException` (`404 0040402`), `ResourceConflictException` (`409 0040901`), `GlobalExceptionHandler`, `PaginationUtils` (`400 0040002`), `ErrorDetails`. | `01-requirements/03-business-rules.md`, `02-system-design/03-integration.md`, `03-basic-design/common/README.md`, `D01..D08` error columns, `04-test-design/{01-test-strategy,02-system-test-plan}.md`, `system-test-cases.csv` (`ST-SEC-014`, `ST-LIM-006`, `ST-LIM-007`), `test-cases.csv` (`D08`) |
| **C3. Security & Tenant Isolation (`SEC-001`, `SEC-AUTH-002`, `SEC-CALLBACK-001`, `SEC-ORDERS-001`, `SEC-LOW-001`, `SEC-017..019`)** | `ee6f7ac`, `d4420b4`, `f735b5b`, `e6edc43`, `ea49455`, `09c348b` | Secrets moved to env / `application-local.properties`; `ApiKeyAuthenticationFilter` constant-time check + `ENGINE_SERVICE` role; `CallbackRejectedException` branch scoping; `JwtAuthenticationFilter` DB branch/role reconciliation; `/auth/register` disabled `403`; bulk order failure hides foreign `order_code`; plate `409` after ownership check; import ceilings (`10000` rows, `5000` geocodes); job/route-send premature lock & Jackson leak fixes; `JobCleanupService` full revision-tree cleanup. | `01-requirements/{01-actors-and-roles,03-business-rules,04-non-functional}.md`, `02-system-design/{02-deployment,04-security-and-tenancy}.md` + `sequence-auth.puml`, `03-basic-design/{D01,D02,D03,D04,D06}/README.md`, `04-test-design/test-cases.csv` |
| **C4. Resilience (`R-1..R-6`)** | `888d9ee`, `12ed7ec` | Per-branch 3-job cap (`PENDING`+`PROCESSING`), `PaginationUtils` bounds, `TransactionSynchronization.afterCommit()` for Engine HTTP calls, JWT parsing fixes. | `02-system-design/03-integration.md`, `03-basic-design/D04-planning/README.md` + `sequence-job-submit.puml`, `D02/D03` pagination |
| **C5. Client v2 Security & UX Fixes (`SEC-XSS-001`, `SEC-CLIENT-002`, `DEPOT/ORDERS/LEZ-FIX`)** | `c0cdfd5`, `e814d52`, `ffb53a5`, `6bf4bde`, `6913391`, `5947cce` | `SessionResetService` + `MapService` generation counter; `html.utils.ts` `escapeHtml` across map/marker/zone popups; `DepotService` / `OrderImportService` / `EditOrderDialog` (`clearStaleCoordinates`, `time-window` bounds) / `ZoneMapComponent` drawing crossing detection & rule presets. | `02-system-design/04-security-and-tenancy.md`, `03-basic-design/{D01,D02,D03,D07}/README.md` |
| **C6. System-Test Assets & Known Defects (`#52`–`#61`)** | `139abd6`, `a4dbae0`, user handover | `tools/system-test/` suite now exists on `master`; open GitHub Issues `#52`–`#61` discovered during system testing must be documented accurately in Watchlists & test specs. | `04-test-design/{01-test-strategy,02-system-test-plan}.md`, `03-basic-design/{D02,D03,D04,D05,D06}/README.md`, `test-cases.csv`, `system-test-cases.csv` |

---

## 2. Phase Execution Breakdown

| Phase | Target Scope | Primary Actions |
|---|---|---|
| **Phase 1** | `01-requirements/` (`00`–`04`, `use-case-D01..D09.puml`) & `02-system-design/` (`01`–`05`, 6 diagrams) | Update limits (25k orders, import/pagination ceilings), unified error envelope, Engine auth, callback/afterCommit, security/tenancy (`SEC-*`), apply `_shared/puml-flow-theme.puml` / `_shared/puml-styling.puml` to all 13 non-C4 diagrams, re-render `.svg`. |
| **Phase 2** | `03-basic-design/` (`common/` + `D01`–`D09` in 3 batches: `D01–D03`, `D04–D06`, `D07–D09+common`) | Verify against code at `HEAD`, update API/error/screen/watchlist tables, unify themes on 22 diagrams missing themes, re-render `.svg`. |
| **Phase 3** | `04-test-design/` (`01-test-strategy.md`, `02-system-test-plan.md`, `test-cases.csv`, `system-test-cases.csv`) | Update `01-test-strategy.md` (`tools/system-test/` exists), update `02-system-test-plan.md` & `system-test-cases.csv` for PR #50/#51 & `#52`–`#61`, rewrite 164 `TC-*` titles to `Verify ...`, re-export `GVRP_Test_Cases_Human.xlsx` (`--human`). |
| **Phase 4** | Full repo doc verification + `GVRP_Document/README.md` | Run `doc-integrity-check.mjs --strict-themes`, `build_test_cases.py`, `coverage-audit.mjs`, `check-secrets.mjs`, `node --test`, independent `gvrp-reviewer` audit, update `Inspected revision`, advance `DOC-SYNC-001` to `await_user_test`. |

---

## 3. Baseline `doc-integrity-check.mjs` Findings (Pre-Phase 1)

- **Markdown files:** `48` | **Diagrams:** `42` `.puml` / `42` `.svg` (`0` missing, `0` broken, `0` orphan)
- **Theme compliance:** `7/42` compliant; **`35` diagrams missing standard theme** (`9` in `01-requirements/diagrams/`, `4` in `02-system-design/diagrams/`, `22` in `03-basic-design/D01..D09/diagrams/`)
- **Broken markdown links:** `0` | **Unknown UC references in CSVs:** `0`
