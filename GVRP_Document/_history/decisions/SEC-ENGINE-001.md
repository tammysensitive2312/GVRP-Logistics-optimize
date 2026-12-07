# SEC-ENGINE-001 — Engine inbound X-Engine-Key authentication and solver work limits

**Problem.** `GVRP_Engine_API` had no inbound authentication layer (`SEC-010`) and accepted unbounded iteration, thread, and entity-list sizes (`EN-R1`…`EN-R8`).

**Decision.**

- Added `ServiceKeyFilter` requiring `X-Engine-Key` (Engine property `gvrp.security.inbound-key`, sent by Entry via `engine.inbound-key`) with constant-time comparison across all Engine endpoints except exact `GET /api/v1/optimization/health` (`ServiceKeyFilterTest`, `ServiceKeyFilterMockMvcTest`, `EngineApiClientKeyTest`). Fail-closed when the configured key is blank.
- Bounded `max_iterations`, `num_threads`, entity counts (`400` / `413` via `OptimizationControllerLimitsTest`), and enforced `SolverDeadline` (`SolverDeadlineTest`).
- Closes `SEC-010` in `docs/security/SECURITY_CHECKLIST.md`.

**Date.** Closed 2026-11-10 (fix commit `2b1167b`, state `done` rev 7, last work-item commit `82ecc6a`).

**Source.** `work-items/SEC-ENGINE-001/` (deleted): `closure.md`, `verification.md`, `design.md`.

**Still valid in this documentation.** `02-system-design/03-integration.md`, `02-system-design/04-security-and-tenancy.md`, `03-basic-design/D08-engine/README.md`, `ST-SEC-014`, `ST-LIM-006`, `ST-LIM-008`. (Note: later PR `#51` `ef588c5` externalized entity limits into `EngineLimits` `@ConfigurationProperties` up to 25k orders.)

**Limitations recorded at closure.** Async job concurrency was not verified; matrix build is outside `SolverDeadline`; no pre-Jackson body-size limit; port 8081 host exposure unchanged; `RestTemplate` request timeout not wired.
