# SEC-CLIENT-002 — Drop late client map callbacks after session reset

**Problem.** Late asynchronous map/zone HTTP callbacks in `GVRP_Entry_client_v2` could render stale branch data on the Leaflet map after logout or branch switching (`session-reset.map-service-stale-zone-callback`).

**Decision.**

- Added a monotonic session generation counter and reset hook (`SessionResetService`, `MapService`) so callbacks captured before a session reset are discarded (`map.service.session.spec.ts`, `session-reset.spec.ts`).

**Date.** Closed 2026-11-11 (fix commit `ffb53a5`, state `done` rev 11, last work-item commit `8f9db15`).

**Source.** `work-items/SEC-CLIENT-002/` (deleted): `closure.md`, `verification.md`, `design.md`.

**Still valid in this documentation.** `02-system-design/04-security-and-tenancy.md`, `03-basic-design/D01-auth/README.md`, `ST-SEC-004`.

**Limitations recorded at closure.** Two-planner throttled browser concurrency test was not executed (requires a second concurrent account).
