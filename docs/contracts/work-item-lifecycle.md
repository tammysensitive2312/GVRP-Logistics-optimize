# Work-Item Contract & Lifecycle

This contract connects **Feature Development** (`work-items/<ID>/`) with **On-Demand QA** (`qa-runs/<QA-ID>/`) and the **Durable Baseline** (`GVRP_Document/`) without creating competing ledgers.

## 1. When a Work Item Is Created vs. Skipped (`AGENTS.md` §7)

| Task Class | Create `work-items/<ID>/` + `work-item.json`? | QA Mode |
|---|---|---|
| **Fast task** (cosmetic label/color/padding, syntax lookup, formatting) | **No** | Lightweight (build/targeted unit checks only) |
| **Engineering bug fix** that enforces an *already-accepted* spec without changing business behavior | **No** (unless tracked separately) | Targeted re-test of affected test cases |
| **Business feature** or change to accepted behavior, API/DB contracts, security, or architecture | **Yes** | `qa_tier`: `lightweight`, `targeted`, or `full` |

## 2. Selecting `profile` (`standard` vs. `full`)

* **`standard`:** UI/UX or single-module change with no API/DB contract change and no new security boundary (`qa_tier`: `lightweight` or `targeted`).
* **`full`:** Significant business logic, API/DB contract change, cross-module integration, security/tenant-isolation change, or architecture change (`qa_tier`: `targeted` or `full`). Requires non-empty `intended.business_rules`, `doc_targets`, and `tenant_isolation.notes`.

## 3. Lifecycle Across the Two Independent Loops

1. **Intake & Design (`work-items/<ID>/`):**
   * Create `work-items/<ID>/work-item.json` conforming to `docs/contracts/work-item.schema.json`.
   * Validate structure and references:
     ```powershell
     node tools/qa-workflow/validate-work-item.mjs validate work-items/<ID>/work-item.json
     ```
   * Once `design` is finalized, lock the `intended` specification hash so code cannot silently rewrite requirements:
     ```powershell
     node tools/qa-workflow/validate-work-item.mjs lock-spec work-items/<ID>/work-item.json --revision 3
     ```
2. **Implementation & Feature Finish:**
   * Engineering Executor implements, runs unit/client/build checks (`mvnw.cmd -B clean test`, `npm test`), and updates `implementation` (`status: "completed"`, `commit`, `basic_test_evidence`, `linked_test_cases`).
   * Keep `qa.status = "pending"` (unless `qa_tier === "lightweight"`, in which case `qa.status = "not_required"`).
   * If `intended` must change after `spec_lock` is set, append an entry to `spec_lock.change_approvals` citing the actual user message (`user_source`) and reason before updating `spec_sha256`.
3. **Closure & Archival (`done`):**
   * Merge accepted specs and `TC-*`/`ST-*` updates into `GVRP_Document/` (`01-requirements`, `03-basic-design`, `04-test-design`).
   * Copy the compact `work-item.json` (~2–4 KB) to `GVRP_Document/_history/work-items/<ID>.json` and add a decision note in `GVRP_Document/_history/decisions/<ID>.md` + `_history/work-item-index.md`.
   * Intermediate `work-items/<ID>/` proof/checkpoint artifacts may then be removed without losing QA traceability, dependency graphs, or `affected_paths` for regression detection.
4. **On-Demand Batch QA & Staleness (`qa-runs/<QA-ID>/`):**
   * `tools/qa-workflow/qa-queue.mjs` (and `tools/session-brief.mjs`) scans both `work-items/*/work-item.json` and `GVRP_Document/_history/work-items/*.json`.
   * Any item with `qa.status = "verified"` whose `affected_paths` have changed in git since `qa.last_qa_commit` (`git diff --name-only <last_qa_commit>..HEAD -- <affected_paths>`) is automatically flagged **STALE** without mutating historical files.
   * When an on-demand QA run completes on `target_commit`, update the archived/active contract's `qa` block (`status`, `last_qa_run_id`, `last_qa_commit`, `verdict`, `open_defects`) via an explicit post-QA update.
