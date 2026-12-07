# Discovery Context — DOC-SYNC-001 (Phase 0 Baseline)

- **Inspected Branch & Baseline Commit:** `docs/standardize-specs` branched from local `master` @ `a4dbae0`.
- **Previous Documentation Revision:** `c52bb17` (2026-10-29).
- **Predecessor Work Item:** `work-items/DOC-SYSTEM-001/` (`cancelled` rev 11 on `2026-12-03`, superseded by `DOC-SYNC-001`).
- **Migrated Security Work Items (`8`):** `SEC-AUDIT-001`, `SEC-AUTH-002`, `SEC-CALLBACK-001`, `SEC-CLIENT-002`, `SEC-ENGINE-001`, `SEC-LOW-001`, `SEC-ORDERS-001`, `SEC-XSS-001` migrated to `GVRP_Document/_history/decisions/<ID>.md` + `_history/work-item-index.md`, folders removed from `work-items/`.
- **Tooling Added in Phase 0:**
  - `tools/qa-workflow/doc-integrity-check.mjs` + `doc-integrity-check.test.mjs`
  - PlantUML CLI verified present at `.agents/skills/architecture-diagrams/.temp/plantuml.jar`.
- **Key Verified Code Deltas (see `drift-matrix.md` for full table):**
  - `EngineLimits` (`ef588c5`): `DEFAULT_MAX_ORDERS = 25_000`, `gvrp.limits.max-runtime-seconds=7200`.
  - `ServiceKeyFilter` & `ErrorResponse` (`92a8444`): Engine API uses unified `{ "errors": [ ErrorDetail... ] }` envelope (`0040102` on 401), replacing `{status: UNAUTHORIZED}` / `{status: REJECTED}`.
  - Baseline `doc-integrity-check.mjs`: `42/42` SVGs present & error-free, `0` broken links, `0` unknown UCs, `7/42` theme-compliant (`35` diagrams queued for theme standardization in Phases 1–2).
