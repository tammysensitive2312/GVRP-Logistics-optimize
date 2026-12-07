# Design — DOC-SYNC-001 (Standardize GVRP Documentation, Diagrams & Test Specs)

- **Work Item:** `DOC-SYNC-001` (`docs/standardize-specs`, code baseline `master @ a4dbae0`)
- **Predecessor:** `work-items/DOC-SYSTEM-001` (`cancelled` rev 11, superseded by `DOC-SYNC-001`)
- **Source Request:** `work-items/DOC-SYNC-001/request.md`
- **Discovery Context & Drift Analysis:** `work-items/DOC-SYNC-001/context.md`, `work-items/DOC-SYNC-001/drift-matrix.md`

---

## 1. Locked Design Decisions (`/grill-me`, Confirmed `2026-12-03`)

1. **Code Baseline & Open Defect Policy (`DS2-R1`, `DS2-R2`):** Standardize documentation strictly against `master @ a4dbae0` (`23` production commits since `c52bb17`). Record all `10` open GitHub Issues (`#52`–`#61`) accurately in Watchlists and test specifications without modifying product source code.
2. **Work-Item Consolidation (`DS2-R5`):** Supersede stale `DOC-SYSTEM-001`; migrate `8` completed `work-items/SEC-*` work items (`SEC-AUDIT-001`, `SEC-AUTH-002`, `SEC-CALLBACK-001`, `SEC-CLIENT-002`, `SEC-ENGINE-001`, `SEC-LOW-001`, `SEC-ORDERS-001`, `SEC-XSS-001`) into `GVRP_Document/_history/decisions/<ID>.md` and `GVRP_Document/_history/work-item-index.md`, removing the redundant folders via `git rm`.
3. **Preserved 4-Level English Structure (`DS2-R1`):** Keep the 4-level English hierarchy under `GVRP_Document/` (`01-requirements/`, `02-system-design/`, `03-basic-design/`, `04-test-design/`, `_history/`, `_shared/`), preserving inline `ASSUMPTION:` markers, epistemic labels (`VERIFIED`, `PARTIALLY_VERIFIED`, `NOT_VERIFIED`), and explicit `Sources` footers.
4. **PlantUML Theme Unification (`DS2-R3`):** Standardize every diagram under `GVRP_Document/`:
   - `_shared/puml-flow-theme.puml` for sequence, state, activity, deployment, component, and use-case diagrams;
   - `_shared/puml-styling.puml` for `class-*.puml` and `er-*.puml` diagrams;
   - C4-PlantUML stdlib (`!include <C4/...>`) retained for `c4-context.puml` and `c4-container.puml`;
   - Re-render all sibling `.svg` files with `plantuml.jar` and enforce active `!include` compliance via `tools/qa-workflow/doc-integrity-check.mjs --strict-themes`.
5. **Level 4 Test Catalogue Standardization (`DS2-R4`):** Synchronize `04-test-design/01-test-strategy.md`, `04-test-design/02-system-test-plan.md`, and `04-test-design/system-test-cases.csv` (`54` `ST-*` cases) to PR #50, PR #51, `tools/system-test/`, and `#52`–`#61`. Rewrite all `164` `title` cells in `04-test-design/test-cases.csv` to begin with `Verify ...` (preserving all other columns except verified factual updates such as `TC-D01-005` `403 0040301`). Export the gitignored 2-sheet deliverable `GVRP_Test_Cases_Human.xlsx` (`--human`). Do **not** modify `tools/system-test/` code.
6. **Phased Gate & Review Governance (`DS2-R6`):** Execute in Phases 0–4 with user checkpoints after each Phase, automated validation gates, and an independent `docs/agent-roles/gvrp-reviewer.md` audit before handoff. Never push unasked.

---

## 2. Structural & Behavioral Sync Design

| Cluster | Baseline Drift (`c52bb17..a4dbae0`) | Documentation Targets Updated |
|---|---|---|
| **Engine Auth & Limits** | `ServiceKeyFilter` (`X-Engine-Key`, exact `getRequestURI()` match on `/api/v1/optimization/health`), `EngineLimits` (`25,000` orders, `5,000` vehicles, `500` depots/types, `20,000` iterations, `16` threads, `7,200 s` `gvrp.limits.max-runtime-seconds`), constructor DI | `01-requirements/04-non-functional.md`, `02-system-design/{03-integration,04-security-and-tenancy}.md`, `03-basic-design/D08-engine/README.md` + diagrams, `04-test-design/system-test-cases.csv` (`ST-SEC-014`, `ST-LIM-006`, `ST-LIM-008`) |
| **Unified Error Envelope** | Shared `{ "errors": [{ code, message, field?, resource? }] }` across Entry (`20` `ErrorCode` values) & Engine (`12` values), `ResourceNotFoundException` (`404 0040402`), `ResourceConflictException` (`409 0040901`), `PaginationUtils` (`400 0040002`) | `01-requirements/03-business-rules.md`, `02-system-design/03-integration.md`, `03-basic-design/common/README.md`, `D01..D08` error tables, `04-test-design/{01-test-strategy,02-system-test-plan}.md`, `system-test-cases.csv`, `test-cases.csv` |
| **Tenant & Secret Hardening** | `SEC-001` `${ENV:}` placeholders + `check-secrets.mjs`, `SEC-012..019` (`ApiKeyAuthenticationFilter`, `CallbackRejectedException` `422`, `JwtAuthenticationFilter` claim binding, `/auth/register` `403`, `SEC-014` bulk order non-disclosure, `SEC-017` job not-found parity, `SEC-018` route send lock order, `SEC-019` malformed JSON neutrality), `SEC-LOW-001` (`25,000`/`5,000` import caps) | `01-requirements/{01-actors-and-roles,03-business-rules,04-non-functional}.md`, `02-system-design/{02-deployment,04-security-and-tenancy}.md`, `sequence-auth.puml`, `03-basic-design/{D01,D02,D03,D04,D06}/README.md`, `test-cases.csv`, `_history/decisions/SEC-*.md` |
| **Resilience & Client v2** | `3` active jobs cap (`0040903`), `TransactionSynchronization.afterCommit()` dispatch/cancel, `SessionResetService` + `MapService` generation counter, `escapeHtml` XSS escaping, `OrderImportRequest` `camelCase` binding | `02-system-design/{03-integration,04-security-and-tenancy}.md`, `03-basic-design/{D01,D02,D03,D04,D05,D06,D07}/README.md` + diagrams |
| **Harness & Known Defects** | `tools/system-test/` harness (`49/54` `ST-*` cases across Playwright/Postman/races; `44/54` strict-regex `coverage-audit.mjs` match), `#52`–`#61`, `EmailService` PII logging & missing failure/cancel template paths | `03-basic-design/{D02,D03,D04,D05,D06}/README.md`, `04-test-design/{01-test-strategy,02-system-test-plan,system-test-cases.csv}`, `GVRP_Document/README.md` |

---

## 3. Out-of-Scope Boundaries & Exclusions

- No changes to `GVRP_Entry_API/src/`, `GVRP_Engine_API/src/`, `GVRP_Entry_client_v2/src/`, `tools/system-test/`, or `docs/workflows/business-development/graph.json`.
- No modification or disabling of pre-existing automated tests (`AGENTS.md` §14). Only new validator unit tests were added in `tools/qa-workflow/doc-integrity-check.test.mjs`.
- `docs/security/SECURITY_CHECKLIST.md` updates require a dedicated planner/user decision outside `DOC-SYNC-001` and are logged as an explicit follow-up.
- No secrets, credentials, or real customer PII appear in tracked files (`AGENTS.md` §15, `L-2026-017`).
