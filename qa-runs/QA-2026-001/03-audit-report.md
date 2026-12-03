# GVRP 5-Tier QA Coverage Audit Report (`QA-2026-001`)

**Target Commit:** `55c41b6660cfa68bbbc854a58c2242dd94195aee`

## 1. 5-Tier Coverage Summary (from `coverage-audit.mjs`)

- **Tier 1 (Spec linked):** `48/48` use cases linked (`TC: 48`, `ST: 48`); unlinked: `0`
- **Tier 2 (Condition covered):** `164` `TC-*` cases + `54` `ST-*` cases
  - `TC-*` levels: `UNIT: 84`, `WEB: 30`, `CLIENT: 22`, `MANUAL: 28`
  - `ST-*` pillars: `E2E: 16`, `SEC: 14`, `RES: 14`, `LIM: 10`
  - `ST-*` execution modes: `API_AUTO_TARGET: 37`, `BROWSER_E2E: 17`
- **Tier 3 (Automated):**
  - `TC-*` `automated_by` links resolved on disk: `136/136` (manual: `28`, broken links: `0`)
  - `ST-*` IDs referenced in `tools/system-test/`: `44/54` (`10` unreferenced)
- **Tier 4 (Executed in catalogue):** `TC: 0/164`, `ST: 0/54` (all rows are `NOT_RUN` on `55c41b6`)
- **Tier 5 (Passed in catalogue):** `TC: 0/164`, `ST: 0/54`

## 2. Unreferenced `ST-*` `API_AUTO_TARGET` Cases (10 / 54)

### Priority `H` (5 cases)
- `ST-RES-001`: Engine unreachable during `POST /jobs/plan` marks job `FAILED` asynchronously without holding HTTP thread
- `ST-RES-003`: Engine completion outbox spool and automatic retry on Entry 503/5xx unavailability
- `ST-LIM-001`: Vehicles pagination boundary enforcement (`size 1..1000 UNSUPPORTED_VALUE 0040002`)
- `ST-LIM-002`: Orders pagination boundary enforcement (`size 1..10000 UNSUPPORTED_VALUE 0040002`)
- `ST-LIM-003`: Job history limit boundary enforcement (`limit 1..200 UNSUPPORTED_VALUE 0040002`)

### Priority `M` (5 cases)
- `ST-E2E-004`: Order create and update without coordinates via live Goong geocoding
- `ST-RES-004`: Engine callback poisoning on 4xx rejection plus `/result` inspection and `/resend` recovery
- `ST-LIM-005`: LEZ geometry rules schedules permits and membership ceilings
- `ST-LIM-008`: Engine solver wall-clock deadline cleanly caps runtime and returns best solution so far
- `ST-LIM-010`: Duplicate `order_code` within branch boundary probe (`POST /orders` vs `POST /orders/import`) — related to open defect Issue `#57`
