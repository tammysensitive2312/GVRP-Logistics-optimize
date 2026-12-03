# SEC-LOW-001 — Plate conflict neutrality, order import ceilings, and revision-tree cleanup

**Problem.** Duplicate vehicle license plates risked `500`/oracle leaks (`SEC-007`), order import lacked row/geocode ceilings, and job cleanup did not clean full revision trees.

**Decision.**

- Enforced own-branch ownership checks before global plate uniqueness check, returning neutral `409 0040901 RESOURCE_CONFLICT` (`VehicleServicePlateTest`, `GlobalExceptionHandlerConflictTest`).
- Enforced order import row/geocode ceilings before geocoding (`OrderImportLimitsTest`).
- Extended `JobCleanupService` to delete full solution revision trees (`JobCleanupRevisionTreeTest`).
- Closes `SEC-007` in `docs/security/SECURITY_CHECKLIST.md`.

**Date.** Closed 2026-11-11 (fix commit `e6edc43`, state `done` rev 7, last work-item commit `e4c3ed2`).

**Source.** `work-items/SEC-LOW-001/` (deleted): `closure.md`, `verification.md`, `design.md`.

**Still valid in this documentation.** `02-system-design/04-security-and-tenancy.md`, `03-basic-design/D02-master-data/README.md`, `03-basic-design/D03-orders/README.md`, `TC-D02-014`, `ST-RES-008`, `ST-LIM-004`.

**Limitations recorded at closure.** License plates remain globally unique in the schema (a planner with valid own references can infer a plate exists elsewhere via `409`; per-branch uniqueness requires a future SQL migration). Cleanup with dry-run off was not run at runtime.
