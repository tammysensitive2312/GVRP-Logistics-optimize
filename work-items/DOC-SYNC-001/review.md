# Independent Review Record — DOC-SYNC-001

- **Reviewer Role:** Independent `research` subagent instructed under `docs/agent-roles/gvrp-reviewer.md` and `AGENTS.md` (§4, §5, §8, §14, §15).
- **Code Baseline Inspected:** `master @ a4dbae0` (`CURRENT_SOURCE` and tracked `CURRENT_CONFIG` across `GVRP_Entry_API`, `GVRP_Engine_API`, `GVRP_Entry_client_v2`, and `tools/system-test/`).

---

## 1. Round 1 Audit (Baseline Commit `91febb4` — Clean Tree)

- **Verdict:** `review_status: REQUIRES_RERUN` | `evidence_strength: MODERATE` | `knowledge_promotion_allowed: false`
- **Subclaim Breakdown (`C1`–`C4`):**
  - `C1` (Security & Tenant Isolation): accurately documented except **B1** and **B2**.
  - `C2` (Limits, Contracts & Unified Error Envelope): accurately documented except **B3a** and **B3b**.
  - `C3` (Level 4 Test Design & Cross-Level Consistency): accurately documented except **B2** (`ST-SEC-014`), **B3b** cross-level contradiction, and `N2`/`N3` harness notes.
  - `C4` (Tooling & Governance Integrity): `0` modified/weakened existing tests (`AGENTS.md` §14), `0` leaked secrets/PII (`AGENTS.md` §15), no fake-success stubs; noted narrow unit-test isolation of `strictThemes` (`N12`).
- **4 Blocking Factual Mismatches Identified & Fixed in Stage 4A:**
  1. **`B1` (`D04-planning/README.md:97`):** Said `/cancelled` callback sets `cancelled_at`; `OptimizationCallbackService.java:236-239` sets `completedAt` and `errorMessage` (`cancelledAt` is set only by `PUT /api/v1/jobs`).
  2. **`B2` (`D08-engine/README.md:32` & `system-test-cases.csv:31` `ST-SEC-014`):** Claimed `GET /api/v1/optimization/health?ignored` returns `401`; `ServiceKeyFilter.java:65-67` uses `request.getRequestURI()`, which strips query strings (so `?ignored` returns `200 UP`, while `/health/`, `/health;x=1`, `/%68ealth`, and non-`GET` return `401`).
  3. **`B3a` (`D03-orders/README.md:84`):** Listed `0040005` alongside `0040001` for `GET /api/v1/orders` `date`/`status` parsing errors; `OrderController.java:65-93` throws `DataInvalidException` (`0040001`) for both.
  4. **`B3b` (`D03-orders/README.md:114-144`):** Documented `@ModelAttribute OrderImportRequest` multipart form fields in `snake_case`; Spring DataBinder requires `camelCase` (`deliveryDate`, `serviceTime`, `textData`, `overwriteExisting`, `skipValidationErrors` per `OrderImportRequest.java:18-30` and `OrderImportBindingTest.java:46-51`).
- **11 Non-Blocking Accuracy Items Fixed in Stage 4A (`N2`–`N12`):** Harness count clarification (`49/54` implemented vs `44/54` strict-regex `coverage-audit.mjs`), accurate Postman drift mapping (`ST-LIM-002` `10001` ceiling vs `ST-LIM-006/007` & `ST-SEC-014` legacy Engine bodies), `created_at DESC, id DESC` sort order, single-date `currentFor(solution)` leg check even with `0` zones (`D06-dispatch` + re-rendered `sequence-route-send.{puml,svg}`), `http://192.168.*.*:*` + explicit CORS methods, `ServiceKeyFilter` startup-only logging, `createVehicle` vs `updateVehicle` order, Engine `/cancel` / `/resend` / `/progress` JSON keys, `common/README.md` resource/detail codes, source footer package paths, `_history/decisions/SEC-ENGINE-001.md` property names, and active-line `!include` check + additive Test 3 in `doc-integrity-check*.mjs`.

---

## 2. Round 2 Re-Verification (Post-Stage 4A 19-File Diff on `91febb4`)

- **Verdict:** `review_status: ACCEPTED_WITH_LIMITATIONS` | `evidence_strength: STRONG` (within static source/config parity & automated doc/CSV/secret validation scope) | `knowledge_promotion_allowed: true` (subject to committing the reviewed diff cleanly and preserving stated limitations).
- **Resolution Status:** `B1`, `B2`, `B3a`, `B3b`, `N2`–`N12`, and `GVRP_Document/README.md` Phase 4 updates all confirmed **RESOLVED** against `CURRENT_SOURCE` and automated `TEST_EXECUTION`.
- **Two Micro-Nits Reported in Round 2 (Both Applied & Re-verified in Stage 4B):**
  1. `GVRP_Document/04-test-design/02-system-test-plan.md:12`: changed `010a..d` → `010a..c` (matches 3 sub-cases in `generate-postman-collection.mjs:1289-1328`).
  2. `GVRP_Document/README.md:22-25`: replaced `application*.properties*` with explicit `{application.properties,application-local.properties.example}` (`L-2026-017` hygiene).

---

## 3. Limitations & Out-of-Scope Housekeeping Follow-Ups

- **Maximum Defensible Scope:** `GVRP_Document/` Levels 1–4 accurately reflect static source/configuration contracts of `master @ a4dbae0` (`SUPPORTED_BY_STATIC_TRACE`) and pass all automated PUML/SVG/theme/link/UC/CSV/secret checks (`VERIFIED_BY_TEST`), with zero modifications to product source or existing tests.
- **Explicit Limitations (`NOT_VERIFIED` at runtime):**
  - Live runtime execution of the `54` `ST-*` system cases and `28` `MANUAL` `TC-*` rows was not run (`status = NOT_RUN`).
  - Does not claim scientific validity of the GVRP optimization or emission models (`AGENTS.md` §4, §9).
  - Pre-existing tool limitations remain documented rather than altered outside scope: `doc-integrity-check.mjs` skips UC checks if `02-use-case-catalogue.md` or CSVs are absent; `doc-integrity-check.test.mjs` Tests 1–2 leave temp dirs; `coverage-audit.mjs:50` `\b` regex excludes letter-suffixed `ST-*` variants.
- **Tracked Out-of-Scope Housekeeping Follow-ups (For Separate User Confirmation):**
  1. `docs/security/SECURITY_CHECKLIST.md` still has 4 pre-existing stale notes intentionally untouched outside `DOC-SYNC-001`'s locked scope: `SEC-008` still says `TC-D01-005` expects `200`, `SEC-017`–`019` still cite branch `fix/sec-pr1-tenant-and-errors` (now merged on `master`), Audit lead #10 cites `10,000` rows (now `25,000`), and migrated findings cite deleted `work-items/SEC-*` paths.
  2. `tools/system-test/scripts/generate-postman-collection.mjs` retains pre-PR-#50/#51 assertions on `ST-LIM-002/006/007` and `ST-SEC-014` (`02-system-test-plan.md` §2.2).
