# On-Demand Quality Assurance Workflow

This workflow orchestrates **Risk-Adaptive, On-Demand QA** across GVRP (`GVRP_Entry_API`, `GVRP_Engine_API`, `GVRP_Entry_client_v2`, `GVRP_Document/04-test-design/`, and `tools/system-test/`). It is independent from per-feature `business-development` runs and binds each QA campaign to a specific `target_commit`.

## Flow

```mermaid
flowchart TD
  intake -->|ready| discover
  discover -->|ready| strategy
  strategy -->|ready| design
  strategy -->|audit_only| assess
  design -->|ready| review_design
  review_design -->|approved_need_auto| automate
  review_design -->|approved_run_only| execute
  review_design -->|rework| design
  automate -->|ready| execute
  execute -->|ready| assess
  assess -->|retest| execute
  assess -->|pass| closed
  assess -->|conditional_pass| closed
  assess -->|fail| closed
```

## Modes & Activation Rules

| Mode | When to trigger | What it covers |
|---|---|---|
| `TARGETED` | 1–4 `pending` work items, single-domain behavior change, or bug-fix verification | Affected `REQ/AC`, linked `TC-*`/`ST-*`, and immediate dependencies |
| `REGRESSION` | Shared component, auth/tenant, DB migration, or cross-module change | Touched `D01`–`D09` domains + transitive dependency graph |
| `FULL` | `>= 5` pending work items, `>= 3` domains, milestone/release gate, or architecture/security change | Full `test-cases.csv` + `system-test-cases.csv` + `E2E/SEC/RES/LIM` suites |
| `AUDIT` | Catalogue health, broken `automated_by` links, or 5-tier coverage check | Read-only via `strategy --audit_only--> assess` |

Check the live queue and git-diff staleness at any time:

```powershell
node tools/qa-workflow/qa-queue.mjs
node tools/qa-workflow/coverage-audit.mjs
node tools/session-brief.mjs
```

## Operating the Ledger CLI (`tools/qa-workflow/qa-workflow.mjs`)

```powershell
New-Item -ItemType Directory -Force qa-runs/QA-2026-001
node tools/qa-workflow/qa-workflow.mjs init qa-runs/QA-2026-001/run.json . QA-2026-001 AUDIT HEAD
node tools/qa-workflow/qa-workflow.mjs status qa-runs/QA-2026-001/run.json
node tools/qa-workflow/qa-workflow.mjs step qa-runs/QA-2026-001/run.json ready qa-runs/QA-2026-001/01-proof.json
node tools/qa-workflow/qa-workflow.mjs checkpoint qa-runs/QA-2026-001/run.json qa-runs/QA-2026-001/checkpoint-input.json
node tools/qa-workflow/qa-workflow.mjs recover qa-runs/QA-2026-001/run.json
node tools/qa-workflow/qa-workflow.mjs diagram
```

## Integration with GVRP Test Assets

- **Governance & Policy Gate:** `GVRP_Document/04-test-design/01-test-strategy.md`
- **System Test Specification:** `GVRP_Document/04-test-design/02-system-test-plan.md`
- **Human Deliverable Standard:** `docs/contracts/human-test-case-format.md` (2-sheet `API Test` + `System Test` workbook)
- **Catalogues:** `GVRP_Document/04-test-design/test-cases.csv` (`TC-*`) and `system-test-cases.csv` (`ST-*`)
- **CSV Validator & Exporter:** `py GVRP_Document/04-test-design/tools/build_test_cases.py --validate-only` and `--human`
- **System Test Runners:** `tools/system-test/README.md` (`db/`, `postman/`, `scripts/run-concurrency-races.mjs`, `playwright/`)
- **Role Spec:** `docs/agent-roles/gvrp-qa-engineer.md` (with independent review escalation to `gvrp-reviewer.md` / `gvrp-challenger.md`)
