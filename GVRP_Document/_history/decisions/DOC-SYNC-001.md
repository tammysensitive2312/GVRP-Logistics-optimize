# DOC-SYNC-001 — Standardize GVRP_Document, PlantUML diagrams & Level 4 test specs to HEAD

**Problem.** `GVRP_Document/` was last verified against `c52bb17` (2026-10-29). Subsequent security fixes (`SEC-001`, `SEC-AUTH-002`, `SEC-CALLBACK-001`, `SEC-CLIENT-002`, `SEC-ENGINE-001`, `SEC-LOW-001`, `SEC-ORDERS-001`, `SEC-XSS-001`, `SEC-017`–`019`), PR `#50` (unified Entry/Engine error envelope), PR `#51` (`EngineLimits` 25k orders / constructor DI), `tools/system-test/` findings (`#52`–`#61`), and unstandardized PlantUML diagram themes introduced documentation drift across Levels 1–4.

**Decision.**

- Synchronized Levels 1–4 of `GVRP_Document/` (`01-requirements/`, `02-system-design/`, `03-basic-design/D01..D09`, `common/`, `04-test-design/`) and `GVRP_Document/README.md` against `master @ a4dbae0` without modifying product source code or `tools/system-test/`.
- Standardized all `42` PlantUML diagrams using `_shared/puml-flow-theme.puml` (behavioral/use-case/deployment) and `_shared/puml-styling.puml` (class/ER), preserving C4 stdlib includes (`<C4/...>`) and re-rendering sibling SVGs, enforced by the new `tools/qa-workflow/doc-integrity-check.mjs --strict-themes` gate (`3` unit tests).
- Updated `01-test-strategy.md`, `02-system-test-plan.md`, and `system-test-cases.csv` (`54` `ST-*` rows for PR `#50`/`#51` and Issues `#52`–`#61`), rewrote all `164/164` `TC-*` titles in `test-cases.csv` to the `Verify ...` format, and exported the gitignored 2-sheet human workbook (`GVRP_Test_Cases_Human.xlsx`, `--human`).
- Superseded `DOC-SYSTEM-001` (`cancelled` rev 11) and migrated `8` completed `work-items/SEC-*` records into `GVRP_Document/_history/decisions/` and `_history/work-item-index.md`.

**Date.** Closed `2026-12-07` (`state: done` rev 12 on `docs/standardize-specs`, handoff commit `4fe8053`, code baseline `master @ a4dbae0`).

**Source.** `work-items/DOC-SYNC-001/` (`retained`): `request.md`, `design.md`, `traceability.md`, `implementation.md`, `review.md`, `verification.md`, `handoff.md`, `closure.md`, `user-acceptance.json`.

**Still valid in this documentation.** Whole of `GVRP_Document/` Levels 1–4, `_shared/puml-flow-theme.puml`, `_shared/puml-styling.puml`, `_history/decisions/SEC-*.md`, and `tools/qa-workflow/doc-integrity-check.mjs`.

**Limitations recorded at closure.** Live runtime execution of the `54` `ST-*` and `28` `MANUAL` `TC-*` cases was not run (`NOT_RUN` / `qa.status = "pending"`); documentation describes software behavior only (`AGENTS.md` §4, §9); `docs/security/SECURITY_CHECKLIST.md` (4 stale status/path notes) and `tools/system-test/scripts/generate-postman-collection.mjs` (pre-PR-#50/#51 assertions) remain deferred outside `DOC-SYNC-001` scope.
