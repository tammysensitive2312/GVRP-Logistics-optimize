# Quality Assurance Node Contracts & Quality Gates

Shared rules:
- Every QA run binds to a fixed `target_commit` at `init`. Never silently drift across commits during a run.
- `qa-runs/<QA-ID>/` holds compact auditable JSON/Markdown evidence only — never secrets, credentials, real PII, or multi-MB raw logs (`AGENTS.md` §15, `L-2026-017`).
- Within any active node, save progress with `checkpoint` before yielding; resume fresh sessions with `recover`.

## 1. Node Contracts

| Node | Allowed work & boundaries | Required exit artifacts & Quality Gates |
|---|---|---|
| `intake` | Define QA `mode` (`TARGETED`, `REGRESSION`, `FULL`, `AUDIT`), `target_commit`, target `work_item_ids`/`domains`, and `dirty_tree_policy` | `qa_scope` (JSON/MD): declares `mode`, `target_commit`, scope paths/domains, and whether working tree has uncommitted changes. |
| `discover` | Read `work-item.json` contracts, `GVRP_Document/`, `test-cases.csv`, `system-test-cases.csv`, `git diff` since last QA, and verify `automated_by` links exist | `system_snapshot`: lists pending/stale work items, affected `D01`–`D09` domains, cross-feature interaction risks, and pre-existing test failures (`AGENTS.md` §14). |
| `strategy` | Select test levels (`UNIT`, `WEB`, `CLIENT`, `E2E_API` Newman, `E2E_UI` Playwright, `MANUAL`), risk ranking, and exit criteria; OR execute read-only audit (`audit_only`) | `test_strategy`: must cover tenant isolation & role matrix for all touched branch-owned domains and state unavailable checks honestly. Or `audit_report` when transitioning via `audit_only`. |
| `design` | Map `REQ/AC` to `TC-*`/`ST-*` (reusing or adding rows in `04-test-design/*.csv` with `Verify ...` titles and `Normal`/`Abnormal` classification per `docs/contracts/human-test-case-format.md`), author fictional test data, define exact API/DB/UI assertions | `test_plan` + `traceability`: every in-scope `AC-*` maps to >= 1 `TC-*`/`ST-*` (or an explicit justified exclusion) with concrete expected results. Export human 2-sheet preview with `build_test_cases.py --human`. |
| `review_design` | **Independent Gate** (Planner or `gvrp-reviewer.md`) reviews completeness, traceability, tenant isolation coverage, and testability before execution | `design_review`: routes `approved_need_auto -> automate` (when scripts/specs need creation or update), `approved_run_only -> execute` (when automation is ready), or `rework -> design` (`review_findings`). |
| `automate` | Write or update tests ONLY under `tools/system-test/**`, `GVRP_Document/04-test-design/*.csv`, and `qa-runs/**`. **Forbidden:** editing `src/main`, `src/app`, or weakening existing tests (`AGENTS.md` §14) | `automation_changes`: modified test/CSV paths, `build_test_cases.py --validate-only` pass output, and confirmation no existing test assertions were weakened. |
| `execute` | Run clean Java builds (`mvnw.cmd -B clean test` per `L-2026-003`), Angular tests, Newman/Postman, concurrency races, and Playwright E2E; inspect `entry-api.log`/`engine-api.log` for hidden 500s; record DB rows created (`L-2026-012`) | `execution_report`: exact commands, exit codes, pass/fail/skip counts, sanitized error-log excerpts (no PII/secrets), and `gvrp_db` mutation inventory. |
| `assess` | Evaluate execution against `test_strategy` + `01-test-strategy.md`; verify `HEAD === target_commit` (`same_commit: true` for `pass`/`conditional_pass`); classify defects `P0`–`P3`; export final 2-sheet human workbook (`build_test_cases.py --human`) | `qa_verdict` (JSON) + `coverage_report` (JSON/MD from `coverage-audit.mjs`):<br>- `pass`: 0 `P0`/`P1` defects, 100% in-scope `H`-priority cases passed, `HEAD === target_commit`.<br>- `conditional_pass`: 0 `P0` defects + `accepted_risks` (JSON) citing an **actual user message** accepting the remaining risks.<br>- `fail`: `defect_list` with reproducible steps, expected vs actual, severity, and issue links. |
| `closed` | Terminal read-only QA record | Update referenced `work-item.json` `qa` metadata (`last_qa_run_id`, `last_qa_commit`, `verdict`, `open_defects`) after `closed`. |
| `await_decision` | Paused for material user scope/risk decision | `question` -> `user_decision` resumes saved node. |
| `cancelled` | Stopped run without altering product code | `cancellation` reason. |

## 2. Artifact JSON Schemas (`qa_verdict` and `accepted_risks`)

### `qa_verdict` (`qa-verdict.json`)
```json
{
  "run_id": "QA-2026-001",
  "target_commit": "86b4ced...",
  "verdict": "PASS",
  "summary": "All in-scope checks passed on target_commit."
}
```
(`verdict` must match the transition event upper-cased: `PASS`, `CONDITIONAL_PASS`, or `FAIL`.)

### `accepted_risks` (`accepted-risks.json` — required for `conditional_pass`)
```json
{
  "decision": "conditional_pass",
  "run_id": "QA-2026-001",
  "target_commit": "86b4ced...",
  "source": "Reference to the actual user message accepting these risks",
  "risks": [
    {
      "id": "RISK-001",
      "severity": "P2",
      "summary": "Known non-blocking issue description",
      "mitigation": "Planned follow-up issue"
    }
  ]
}
```
The ledger CLI rejects `conditional_pass` if `source` is empty, `risks` is empty, or any risk has `severity: "P0"`.

## 3. On-Demand Skill Mapping (`AGENTS.md` §13)

| QA Node | Audited Skill(s) in `.agents/skills/` |
|---|---|
| `discover` | `qa-project-context` |
| `strategy` | `test-strategy`, `risk-based-testing` |
| `design` | `ai-test-generation` |
| `review_design` | `ai-qa-review` (+ `security-audit` when auth/tenant is in scope) |
| `automate` | `api-testing`, `playwright-automation` |
| `execute` | `test-reliability` *(diagnosis only; quarantine/`test.skip` prohibited per `AGENTS.md` §14)* |
| `assess` | `ai-bug-triage` |
