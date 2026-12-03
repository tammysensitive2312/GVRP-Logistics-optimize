# Human-Readable Two-Sheet Test Case Deliverable Format

This specification defines the **official human-readable test case deliverable** for GVRP (`GVRP_Test_Cases_Human.xlsx` + `exports/*.csv`).

## 1. Two-Layer Principle

1. **Canonical Intermediate Source (tracked in Git):**
   - [test-cases.csv](../../GVRP_Document/04-test-design/test-cases.csv) (`TC-*`, unit/web/client/manual API & component cases)
   - [system-test-cases.csv](../../GVRP_Document/04-test-design/system-test-cases.csv) (`ST-*`, full-stack E2E/security/resilience/limit system tests)
   - Agents read, diff, validate (`build_test_cases.py --validate-only`), audit (`coverage-audit.mjs`), and link (`validate-work-item.mjs`) against these canonical CSVs.
2. **Final Human Deliverable (generated, gitignored):**
   - Generated deterministically with zero external dependencies via:
     ```powershell
     py GVRP_Document/04-test-design/tools/build_test_cases.py --human
     ```
   - Outputs:
     - `GVRP_Document/04-test-design/GVRP_Test_Cases_Human.xlsx` (2 sheets: `API Test` and `System Test`)
     - `GVRP_Document/04-test-design/exports/GVRP_API_Test_Cases_Human.csv`
     - `GVRP_Document/04-test-design/exports/GVRP_System_Test_Cases_Human.csv`
   - Generated `.xlsx` and `exports/` files are gitignored (`AGENTS.md` §16 — never store derivable artifacts in Git).

---

## 2. Two-Sheet Workbook Layout

Both sheets (`API Test` and `System Test`) use an identical top summary block and 13-column (`A`–`M`) table structure:

### Summary Block (`G1:H8`)

| Row | Column `G` | Column `H` | Excel Formula (for last data row `N`) |
|---|---|---|---|
| `1` | `TEST SUMMARY` | *(merged `G1:H1`)* | — |
| `2` | `Metric` | `Count` | — |
| `3` | `Total test cases` | integer | `=COUNTA(A11:A<N>)` |
| `4` | `OK` | integer | `=COUNTIF(M11:M<N>,"OK")` |
| `5` | `NG` | integer | `=COUNTIF(M11:M<N>,"NG")` |
| `6` | `NA` | integer | `=COUNTIF(M11:M<N>,"NA")` |
| `7` | `Normal` | integer | `=COUNTIF(H11:H<N>,"Normal")` |
| `8` | `Abnormal` | integer | `=COUNTIF(H11:H<N>,"Abnormal")` |

Row `9` is a blank separator row. Row `10` holds the frozen column headers (`A10:M10`) with AutoFilter enabled (`A10:M<N>`). Data rows begin at Row `11`.

### Column Mapping (`A10:M10`)

| Col | Sheet 1: `API Test` | Sheet 2: `System Test` | Notes |
|---|---|---|---|
| `A` | `ID` | `ID` | `TC-*` or `ST-*` |
| `B` | `level` | `pillar` | `UNIT`/`WEB`/`CLIENT`/`MANUAL` vs `E2E`/`SEC`/`RES`/`LIM` |
| `C` | `automated_by` | `execution_mode` | Test class/spec path vs `API_AUTO_TARGET`/`BROWSER_E2E` |
| `D` | `domain` | `domains` | `D01`–`D09` / `CROSS` |
| `E` | `use_case_id` | `use_case_ids` | `UC-*` IDs |
| `F` | `requirement_ref` | `requirement_ref` | `BR-*`, `SEC-*`, `R-*`, etc. |
| `G` | `Test Item` | `Test Item` | Clear `Verify ...` statement |
| `H` | `Test classification` | `Test classification` | `Normal` or `Abnormal` |
| `I` | `Precondition` | `Precondition` | Single line or `- ` bullets |
| `J` | `Test data` | `Test data` | Single line or `- ` bullets (fictional data only) |
| `K` | `Test procedure` | `Test procedure` | Numbered `1. ...\n2. ...` |
| `L` | `Expected` | `Expected` | `API:` / `DB:` / `UI:` blocks (System) or bullets (API) |
| `M` | `Test result` | `Test result` | `OK`, `NG`, or `NA` |

---

## 3. Authoring Rules for Future Test Cases

1. **`Test Item`:** Always write a concise verification sentence starting with `Verify ` (e.g., `Verify a planner cannot read or modify another branch's orders...`).
2. **`Test classification`:** Must be `Normal` (valid happy-path / standard flow) or `Abnormal` (validation error, auth/RBAC refusal, cross-branch isolation, concurrency race/conflict, resilience/outage, or boundary limit breach).
3. **`Precondition` & `Test data`:** Single item on one line; `>= 2` items as `- <item>` multiline bullets. Never split inside `(...)`, `[...]`, or `{...}`.
4. **`Test procedure`:** Always numbered `1. <step>`, `2. <step>`, ... separated by newlines.
5. **`Expected`:**
   - **System Test:** Group into `API:`, `DB:`, `UI:` lines. Use `<LABEL>: <value>` for a single assertion, or `<LABEL>:\n- <item 1>\n- <item 2>` for multiple assertions.
   - **API Test:** Single line for 1 assertion, or `- <item>` multiline bullets for multiple assertions.
6. **`Test result`:** Mapped strictly from canonical `status`: `PASS` -> `OK`, `FAIL` -> `NG`, `NOT_RUN` / `BLOCKED` -> `NA`. Never mark `PASS` / `OK` in canonical CSVs without verified execution against the target commit.
