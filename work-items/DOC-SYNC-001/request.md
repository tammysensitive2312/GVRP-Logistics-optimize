# Request — DOC-SYNC-001 (Standardize System Design, Diagrams & Test Specifications)

- **Source:** User request & `/grill-me` interview (`2026-12-03`), confirmed with `"Xác nhận"`.
- **Target Branch:** `docs/standardize-specs` (branched from merged local `master` @ `a4dbae0`).
- **Baseline → Current Code Drift:** `c52bb17` (2026-10-29) → `a4dbae0` (`23` production code commits across Entry API, Engine API, Client v2).
- **Authorization:** User explicitly authorized full Phase 0–4 execution (with stops after each Phase for review).

## Requirements

| ID | Requirement |
|---|---|
| `DS2-R1` | Keep the 4-level English `GVRP_Document/` architecture and synchronize all drifted content across `01-requirements/`, `02-system-design/`, `03-basic-design/D01..D09`, and `04-test-design/` against `HEAD`, preserving `ASSUMPTION:` markers and `Sources:` footers. |
| `DS2-R2` | Document all 10 open GitHub Issues (`#52`–`#61`) accurately as known defects/limitations in Watchlists and test specs without altering product code. |
| `DS2-R3` | Standardize PlantUML diagrams: update outdated logic and apply `_shared/puml-flow-theme.puml` to all sequence/state/activity/use-case diagrams and `_shared/puml-styling.puml` to class/ER diagrams (keep C4 includes), re-rendering every `.svg` via `plantuml.jar`. |
| `DS2-R4` | Standardize `04-test-design/`: sync `01-test-strategy.md`, `02-system-test-plan.md`, and `system-test-cases.csv` with PR #50/#51, `tools/system-test/`, and `#52`–`#61`; rewrite all 164 `title` fields in `test-cases.csv` to the `Verify ...` convention; export the 2-sheet `GVRP_Test_Cases_Human.xlsx` (`--human`). Do NOT modify `tools/system-test/` code. |
| `DS2-R5` | Supersede `DOC-SYSTEM-001`, migrate the 8 completed `work-items/SEC-*` folders into `GVRP_Document/_history/decisions/` and `_history/work-item-index.md`, and remove the 8 migrated `SEC-*` folders from `work-items/`. |
| `DS2-R6` | Enforce automated doc-integrity checks (`tools/qa-workflow/doc-integrity-check.mjs`), CSV/Python/Node/secret gates, and an independent `gvrp-reviewer.md` cross-check before final handoff. |

## Exclusions

- No changes to product source code (`GVRP_Entry_API/src/main`, `GVRP_Engine_API/src/main`, `GVRP_Entry_client_v2/src/app`) or `tools/system-test/`.
- No changes to `docs/workflows/business-development/graph.json`.
- No modification/weakening of existing automated tests (`AGENTS.md` §14).
- No secrets, credentials, or real customer PII in any artifact (`AGENTS.md` §15, `L-2026-017`).
