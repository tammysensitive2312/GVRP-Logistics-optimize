# SEC-ORDERS-001 — Hide foreign order codes in bulk status failure responses

**Problem.** `PATCH /api/v1/orders/status` could reveal another branch's `order_code` or distinguish foreign vs. nonexistent order IDs in `failed[]` (`SEC-014`).

**Decision.**

- Scoped failure reporting so foreign and nonexistent IDs return identical `failed[]` entries (`order_code: null`, neutral reason `"Order not found in this branch"`) and foreign orders are never transitioned (`OrderBulkTenantIsolationTest`).
- Closes `SEC-014` in `docs/security/SECURITY_CHECKLIST.md`.

**Date.** Closed 2026-11-04 (version `5d9251c`, state `done` rev 7, last work-item commit `9de8643`).

**Source.** `work-items/SEC-ORDERS-001/` (deleted): `closure.md`, `verification.md`, `design.md`.

**Still valid in this documentation.** `02-system-design/04-security-and-tenancy.md`, `03-basic-design/D03-orders/README.md`, `TC-D03-021`, `ST-SEC-007`.

**Limitations recorded at closure.** No existing test modified.
