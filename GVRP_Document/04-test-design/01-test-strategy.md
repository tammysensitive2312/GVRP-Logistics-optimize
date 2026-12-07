# Test strategy

How the system is tested today, and how the test-case catalogues ([test-cases.csv](test-cases.csv) and [system-test-cases.csv](system-test-cases.csv)) are organised and kept true. The catalogues describe tests; they do not claim that a test passed. Every row starts with `status = NOT_RUN`.

---

## 1. Levels

| Level | What it covers | Tooling (as present in the repository) | Runs where |
|---|---|---|---|
| `UNIT` | services, mappers, parsers, pure helpers; repositories and the engine client are Mockito substitutes; no database | JUnit 5, Mockito, AssertJ (`spring-boot-starter-test`) | `mvnw.cmd test` in `GVRP_Entry_API` / `GVRP_Engine_API`; CI |
| `WEB` | controller contract and security: status codes, error envelope, role rules, request binding | `MockMvcBuilders.standaloneSetup(...)` with `GlobalExceptionHandler`, or the security chain with mocked services | same as `UNIT` |
| `CLIENT` | Angular components, services, guards and pure utilities with spies; no real HTTP (`HttpTestingController` where a request is checked) | Jasmine + Karma, `ChromeHeadless` | `npx ng test --watch=false --browsers=ChromeHeadless` in `GVRP_Entry_client_v2`; CI |
| `MANUAL` | domain-level scenarios in a browser or HTTP client against the local stack not yet linked to a unit/web/client test | the running client (port 4200), Entry API (8080), Engine API (8081), local MySQL | a person, with the scenarios in [test-cases.csv](test-cases.csv) |
| `SYSTEM` | full-stack end-to-end business flows, cross-branch security/tenancy, cross-service resilience, and boundary/resource limits (`API_AUTO_TARGET` + `BROWSER_E2E`) | `tools/system-test/`: isolated Docker MySQL 8 (`gvrp_test_db` on `:3307`), Postman/Newman API suite, Node race runner (`run-concurrency-races.mjs`), and Playwright E2E suite (6 specs) against `:4200` / `:8080` / `:8081` | local system-test harness (`system-test-cases.csv`; `tools/system-test/` implements `49/54` `ST-*` cases — `18` Playwright, `30` Postman, `2` race runner, `1` overlap `ST-SEC-009` — with `5` manual/targeted: `ST-E2E-004`, `ST-RES-001`, `ST-RES-003`, `ST-RES-004`, `ST-LIM-008`; `coverage-audit.mjs` strict `\b` regex reports `44/54` by excluding 5 letter-suffixed Postman variants) |

[02-system-test-plan.md](02-system-test-plan.md) defines the integrated system-test plan and hybrid execution model (`API_AUTO_TARGET` + `BROWSER_E2E`); the local harness lives under `tools/system-test/` (`tools/system-test/README.md`). The two `@SpringBootTest` context tests need a MySQL instance; CI has none (`docs/engineering/LESSONS.md` L-2026-001).

## 2. Environments and data

* Local development stack only; system tests prefer the isolated `gvrp_test_db` schema (`tools/system-test/db/setup-test-db.ps1` on port `3307`; fallback: `gvrp_db` with `ST-` prefixed entities and cleanup ledger).
* Test data is **fictional**: branch names such as *Branch A* / *Branch B* (`ST-BRANCH-A` / `ST-BRANCH-B`), order codes such as `ORD-T001` / `ST-ORD-001`, addresses such as *1 Example Street Ha Noi*, city-centre coordinates. No row is copied from `gvrp_db`.
* Two branches are needed for every tenant-isolation case: the caller's branch (A) and another branch (B) owning the resource.
* Credentials are referred to as `<test password>` / `<test-password>`; no secret appears in the catalogues.
* A live verification run that writes data (orders, jobs, sends, zones) records every row it created and cleans up per `docs/engineering/LESSONS.md` L-2026-012.

## 3. What every use case gets

| Kind | Rule |
|---|---|
| Main path | at least one case per use case (`DS-V4`) |
| Error path | the validation or refusal that the basic design lists for the use case |
| Tenant isolation | for every branch-owned resource (depots, vehicle types, vehicles, fleets, permits, orders, jobs, solutions, routes and sends, zones, compliance) a case where branch A addresses branch B's id; the expected result across `D01`–`D07` and `D09` is uniformly `404` + `0040402` (`docs/engineering/EXCEPTION_CONVENTIONS.md`), with *nothing read or written* |
| Role rule | planner/driver/customer/anonymous access for the domains with a role boundary (D01, D06, D07) |

Expected results state what the code does at **`master @ a4dbae0`** (post PR #43–#51): Entry API and Engine API share the unified `{"errors":[...]}` error envelope, unknown/foreign lookups return `404 + 0040402`, wrong password returns `401 + 0040101`, conflicts return `409 + 0040901`, self-register returns `403 + 0040301`, pagination/limit violations return `400 + 0040002` (`orders <= 25 000`, `vehicles <= 1 000`, `jobs <= 200`), order imports cap at `10 MB` / `25 000` rows / `5 000` geocodes, Engine endpoints require `X-Engine-Key` except exact `GET /api/v1/optimization/health`, and `EngineLimits` enforces `25 000` orders / `7 200 s` `SolverDeadline`. Where an implemented behavior still exhibits an open defect (`#52`–`#61`, e.g., `#57` duplicate `order_code` returning `500` on `TC-D03-008`, or dead UI Delete returning `405` on `TC-D02-007`), the row says *Implemented:* and cites the defect.

## 4. Linking to automated tests

`automated_by` holds either `TestClass#method` (Java) or the repository path of a client spec file. A value is written only when that test exists; the catalogue was re-verified against the source tree on `2026-12-03` (`node tools/qa-workflow/coverage-audit.mjs`: **`136/136` automated links resolved, `0` broken links**; **`28` manual** `TC-*` cases). An empty `automated_by` means the case is manual or not yet automated. The Java test level (`UNIT` vs `WEB`) follows how the test is built, not what it is named.

## 5. Entry and exit criteria

| | Criterion |
|---|---|
| Entry | the modules build cleanly (JDK 21 / Node 22); the automated suites pass on the branch under test (`mvnw.cmd clean verify`, `npx ng test`); CSV validation (`--validate-only`) and secret scan pass; the local stack starts |
| Exit, automated | every `UNIT`/`WEB`/`CLIENT` case's linked test passes in CI |
| Exit, manual / system | every `H`-priority `MANUAL` and `SYSTEM` (`ST-*`) case executed on the release candidate with result recorded (`PASS`, `FAIL`, `BLOCKED`), 0 open tenant-isolation/security defects, and created DB rows cleaned per `L-2026-012` |

## 6. The workbook

Both canonical catalogues — [test-cases.csv](test-cases.csv) (`164` `TC-*` rows) and [system-test-cases.csv](system-test-cases.csv) (`54` `ST-*` rows), UTF-8 — are reviewed in Git diffs. Every row in both CSVs carries an explicit `Verify ...` title and `classification` (`Normal` or `Abnormal`) per `docs/contracts/human-test-case-format.md`. `tools/build_test_cases.py` validates both catalogues (`--validate-only`, zero external dependencies) and exports the **official 2-sheet human-readable deliverable** (`--human`, zero external dependencies): `GVRP_Test_Cases_Human.xlsx` (`API Test` + `System Test` sheets with `TEST SUMMARY` formulas, `Normal`/`Abnormal` classification, bulleted preconditions/data, numbered procedures, grouped `API:`/`DB:`/`UI:` expected results, and `OK`/`NG`/`NA` results) plus CSV mirrors under `exports/`. Legacy per-domain/pillar workbooks (`GVRP_Test_Cases.xlsx` / `GVRP_System_Test_Cases.xlsx`) remain available when `openpyxl` is installed. Generated `.xlsx` and `exports/` files are gitignored (`AGENTS.md` §16).

```powershell
py GVRP_Document/04-test-design/tools/build_test_cases.py --validate-only
py GVRP_Document/04-test-design/tools/build_test_cases.py --human
py GVRP_Document/04-test-design/tools/build_test_cases.py
py GVRP_Document/04-test-design/tools/build_test_cases.py --system
```

## 7. Catalogue at a glance

* [test-cases.csv](test-cases.csv) (**164 cases**): `D01` 12, `D02` 23, `D03` 24, `D04` 21, `D05` 16, `D06` 19, `D07` 33, `D08` 13, `D09` 3 — **136 linked to an existing automated test, 28 manual**. Every use case satisfies `DS-V4` (at least one positive main-path case).
* [system-test-cases.csv](system-test-cases.csv) (**54 cases**): `E2E` 16, `SEC` 14, `RES` 14, `LIM` 10 (`API_AUTO_TARGET` 37, `BROWSER_E2E` 17; `H` 39, `M` 15, `L` 0; `49/54` implemented in `tools/system-test/`, `44/54` matched by strict-regex `coverage-audit.mjs` + `5` manual/targeted).
* All **48 use cases** of [02-use-case-catalogue.md](../01-requirements/02-use-case-catalogue.md) have coverage across both catalogues.

## Sources

`GVRP_Entry_API/src/test/java/**`, `GVRP_Engine_API/src/test/java/**`, `GVRP_Entry_client_v2/src/**/*.spec.ts`,
`tools/system-test/**`, `tools/qa-workflow/coverage-audit.mjs`,
`.github/workflows/ci.yml`, `docs/contracts/human-test-case-format.md`,
`docs/engineering/EXCEPTION_CONVENTIONS.md`, `docs/security/SECURITY_CHECKLIST.md`,
`03-basic-design/*/README.md`, `docs/engineering/LESSONS.md`.
