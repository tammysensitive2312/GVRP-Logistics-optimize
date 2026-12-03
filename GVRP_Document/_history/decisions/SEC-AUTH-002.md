# SEC-AUTH-002 — JWT branch/role re-binding and disabled self-registration

**Problem.** JWT authentication needed strict reconciliation against the user's current database branch and role, and `POST /api/v1/auth/register` still behaved as a permissive stub (`SEC-008`, `SEC-016`).

**Decision.**

- Bound `JwtAuthenticationFilter` to reload user state and validate branch/role claims against the database (`JwtClaimBindingTest`, `TenantBindingAccessTest`).
- Disabled `POST /api/v1/auth/register` uniformly with `403 0040301 FORBIDDEN` without reading or creating user records (`RegisterEndpointTest`).
- Closes `SEC-008` and `SEC-016` in `docs/security/SECURITY_CHECKLIST.md`.

**Date.** Closed 2026-11-11 (fix commit `ea49455`, state `done` rev 8, last work-item commit `701e29e`).

**Source.** `work-items/SEC-AUTH-002/` (deleted): `closure.md`, `verification.md`, `design.md`.

**Still valid in this documentation.** `02-system-design/04-security-and-tenancy.md`, `03-basic-design/D01-auth/README.md`, `TC-D01-005`, `TC-D01-011`, `ST-SEC-002`, `ST-SEC-003`.

**Limitations recorded at closure.** Live branch reassignment while a JWT is active was not exercised at runtime (requires a DB write); a user without a branch retains the token claim.
