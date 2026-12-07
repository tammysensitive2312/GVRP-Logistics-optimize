# SEC-CALLBACK-001 — Engine callback authentication and branch-scoped completion

**Problem.** Entry callback endpoints (`/api/v1/solutions/callbacks/**`) needed strict `ENGINE_SERVICE` role enforcement, constant-time API-key verification, and branch scoping on completion payloads (`SEC-004`, `SEC-012`, `SEC-013`).

**Decision.**

- Enforced `ENGINE_SERVICE` role on callback paths and constant-time comparison in `ApiKeyAuthenticationFilter` (`CallbackAuthenticationTest`), blocking encoded path-traversal attempts without the key (`401`).
- Enforced branch ownership on every order and vehicle referenced inside completion callbacks (`OptimizationCallbackBranchScopeTest`), rejecting foreign IDs with `422` without persisting state.
- Closes `SEC-004`, `SEC-012`, and `SEC-013` in `docs/security/SECURITY_CHECKLIST.md`.

**Date.** Closed 2026-11-04 (version `1dd8312`, state `done` rev 9, last work-item commit `5d9251c`).

**Source.** `work-items/SEC-CALLBACK-001/` (deleted): `closure.md`, `verification.md`, `design.md`.

**Still valid in this documentation.** `02-system-design/03-integration.md`, `02-system-design/04-security-and-tenancy.md`, `03-basic-design/D04-planning/README.md`, `TC-D04-018`, `ST-SEC-012`, `ST-SEC-013`.

**Limitations recorded at closure.** Fixture-only edits were made in three existing callback tests with explicit user approval. (`SEC-010` was open at closure and later closed by `SEC-ENGINE-001`.)
