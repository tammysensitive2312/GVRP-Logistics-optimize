# D01 — Authentication and session

Who may enter, how identity is established, and what the client does with the answer.

Screens: `/login` only. Everything else is gated by the session this domain creates.
Diagram: [sequence-login.svg](diagrams/sequence-login.svg) ([source](diagrams/sequence-login.puml)),
[class-auth.svg](diagrams/class-auth.svg) ([source](diagrams/class-auth.puml)).

Use cases: UC-D01-01 (log in to a branch), UC-D01-02 (register a user — disabled `403`), UC-D01-03 (role-based
access), UC-D01-04 (a disabled user's access is revoked). Requirement sources: BR-001…BR-010
(`01-requirements/03-business-rules.md`), NFR-SEC-01…05.

---

## 1. Screens

| Route | Component | Guard | Purpose |
|---|---|---|---|
| `/login` | `LoginComponent` | none | branch name + username + password + "remember me" |
| every other route | — | `AuthGuard` | redirects to `/login?returnUrl=…` and remembers the attempted URL |
| `/driver`, `/driver/**` | `DriverViewComponent` | `DriverGuard` | `DRIVER` only; an authenticated `PLANNER` is sent to `/main`, an anonymous user to `/login` |
| `/main` | dashboard | `setupGuard` | if the branch has no depot, no vehicle type or no vehicle, the guard redirects into `/setup/…` instead |

The setup guard is not an authentication check: it runs after `AuthGuard`, calls three read endpoints, and
**lets the navigation through when the call fails** rather than trapping the user in a redirect loop.

### Screen flow

```
anonymous ──open any guarded route──> AuthGuard ──> /login?returnUrl=<url>
                                                        │
                    login ok ───────────────────────────┘
                        │
                        ├── role DRIVER, target not /driver ──> /driver
                        ├── stored lastUrl (deep link, guard, 401) ──> that URL
                        └── otherwise ──> /main   (then setupGuard may redirect to /setup/*)
```

`lastUrl` is written in three places — the auth guard, the driver guard and the 401 interceptor — and is
consumed once by `getRedirectUrl()`, which clears it. `returnUrl` in the query string is display-only: the
login component reads `lastUrl` from storage, not the parameter.

---

## 2. API

Two endpoints under `/api/v1/auth/**` (`permitAll`).

| Method | Path | Request | Response | Notes |
|---|---|---|---|---|
| POST | `/api/v1/auth/login` | `LoginRequest` | `200 LoginResponse` | the only way to obtain a token |
| POST | `/api/v1/auth/register` | none (`register()` takes no parameters) | `403` `0040301` `"Self-registration is disabled. Accounts are provisioned by an administrator."` | refused uniformly (`SEC-AUTH-002`) |

### `POST /api/v1/auth/login`

```json
{ "branch_name": "…", "username": "…", "password": "…" }
```

All three fields are `@NotBlank`, so an empty field returns `400` + `0040001` with the Java field name (`branchName`, `username`, `password`).

Response:

```json
{
  "access_token": "eyJ…",
  "user_id": 42,
  "username": "planner1",
  "branch_id": 7,
  "branch_name": "…",
  "role": "PLANNER"
}
```

The token is signed with `spring.gvrp.jwt.secret-key` and carries `userId`, `branchId` and `role` as claims;
lifetime is `spring.gvrp.jwt.expiration-ms` = 24 h. Claims are taken from the **user row**, not from the
request, so they cannot be chosen by the client. On every request `JwtAuthenticationFilter` reloads the
user and refuses the token (`401`) unless `userId`, `branchId` and `role` still match that user; the tenant
scope is taken from the reloaded user (`SEC-AUTH-002`).

Steps, in order:

1. resolve the branch by name (`branchRepository.findByName`), throwing `ResourceNotFoundException("branches")` (`404`) if missing;
2. authenticate with `BranchUsernamePasswordAuthenticationToken` through a `ProviderManager` holding a
   `DaoAuthenticationProvider` and a `BranchAwareAuthenticationProvider`;
3. re-read the user by `(username, branchId)` — the branch that authenticated, not a token claim;
4. issue the token via `JwtTokenProvider.generateTokenWithClaims(...)` and return `LoginResponse`.

### `POST /api/v1/auth/register`

Since `SEC-AUTH-002`, `AuthController.register()` takes **no parameters**, does not deserialize any body or
query `UserRepository`, and unconditionally throws `ForbiddenException` (`403`, `0040301`). Accounts must be
provisioned by an administrator.

---

## 3. Errors

| Situation | Status | Body |
|---|---|---|
| blank field in `LoginRequest` | `400` | `0040001`, one detail per field |
| unknown branch name | **`404`** | `0040402`, `resource: branches` (`ResourceNotFoundException`) |
| wrong password, disabled user, or locked account | **`401`** | `0040101`, `"Incorrect login information."` (`BadCredentialsException` / `AccountStatusException`) |
| user row missing after authentication | `400` | `0040101`, `resource: users` (`DataInvalidException`) |
| `POST /api/v1/auth/register` | `403` | `0040301` (`ForbiddenException`) |
| any protected request without/invalid JWT | `401` | `0040102` unified envelope (`JwtAuthenticationEntryPoint` → `HandlerExceptionResolver`) |
| `POST /api/v1/auth/logout` (unmapped path) | **`404`** | `0040402` unified envelope (`NoResourceFoundException`) |

`GlobalExceptionHandler.handleAuthenticationException` handles `BadCredentialsException` and
`AccountStatusException` cleanly and returns `401` + `0040101` (`INCORRECT_LOGIN_INFORMATION`), so mistyped
passwords surface a real `401` instead of `500`.

---

## 4. Session on the client

| Concern | Implementation |
|---|---|
| Storage | `rememberMe` checked → `localStorage`; unchecked → `sessionStorage` |
| Shape | `{token, user: {…}, rememberMe, timestamp}` kept as one `auth_session` item |
| Expiry | client-side cap: 7 days with remember-me, 24 h without; the JWT itself always expires at 24 h |
| Attach to requests | `authInterceptor` adds `Authorization: Bearer <token>` to every request to `apiUrl` |
| Cross-branch client state isolation (`SEC-011`, `SEC-CLIENT-002`) | `AuthService` calls `SessionResetService.resetBranchState()` on login success, explicit logout, and `401` auto-logout; explicit logout also clears `lastUrl` so a subsequent user does not inherit another branch's saved route |
| 401 handling | `authInterceptor` saves the current URL as `lastUrl`, calls `SessionResetService.resetBranchState()`, clears the session, and navigates to `/login` |
| Logout | `AuthService.logout()` POSTs `/api/v1/auth/logout`, resets branch state + `lastUrl`, and clears the session in both `tap` and `catchError` |

### Remaining client issues & watchlists

1. **`/api/v1/auth/logout` is unmapped on Entry API.** There is no server-side token revocation blocklist:
   the request returns **`404`** (`NoResourceFoundException` → `0040402`, previously `500`), while
   `AuthService.logout()` clears client state in `catchError` too. A copied JWT remains valid until its
   24 h `exp` claim unless the user is disabled/modified in the database (`SEC-AUTH-002`).
2. **Known defect (`#53`):** `errorInterceptor` (`error.interceptor.ts`) applies `retry({ count: 1, resetOnSuccess: true, delay })` on `GET` requests failing with `status >= 500`, which interacts with `HttpEventType.Sent` emissions and can trigger duplicate/stuck retry behavior.

---

## 5. Server-side session checks

There is no server session object. Each request re-establishes identity from the token via a single parse (`JwtTokenProvider.parseValidClaims(token)`, `R-4` / `R-5`):

| Step | Behaviour |
|---|---|
| signature + expiry | verified once by `JwtTokenProvider.parseValidClaims(token)` |
| user reload | `CustomUserDetailsService.loadUserByUsername(claims.getSubject())` |
| id check | token `userId` must equal the loaded user's `id`, otherwise the token is discarded (`401`) |
| account state | `enabled`, `accountNonLocked` re-checked on every request |
| branch | token `branchId` must equal the loaded user's branch, otherwise discarded; request scope comes from the reloaded user row (`SEC-AUTH-002`) |
| role | token `role` must equal the loaded user's role, otherwise discarded |

A disabled user or a user whose branch or role was changed in the database is cut off immediately on their next request.

---

## 6. Data touched

| Table | Operation |
|---|---|
| `branches` | read by `name` |
| `users` | read by `(username, branch_id)` at login; read by `username` on every authenticated request |

Nothing is written by this domain. `users.last_login` does not exist, so login leaves no trace beyond application logs.

## Sources

`GVRP_Entry_API/src/main/java/org/truong/gvrp_entry_api/controller/AuthController.java`,
`.../config/SecurityConfig.java`,
`.../security/{ApiKeyAuthenticationFilter,JwtAuthenticationEntryPoint,RoleAccessDeniedHandler,CustomUserDetailsService,BranchAwareAuthenticationProvider,BranchUsernamePasswordAuthenticationToken}.java`,
`.../security/jwt/{JwtAuthenticationFilter,JwtTokenProvider}.java`, `.../util/CurrentUserUtil.java`,
`.../exception/GlobalExceptionHandler.java`, `.../util/ErrorCode.java`,
`.../dto/request/LoginRequest.java`, `.../dto/response/LoginResponse.java`,
`.../repository/{UserRepository,BranchRepository}.java`,
`GVRP_Entry_client_v2/src/app/features/auth/login/login.component.{ts,html}`,
`GVRP_Entry_client_v2/src/app/core/services/{auth,storage,session-reset}.service.ts`,
`GVRP_Entry_client_v2/src/app/core/guards/{auth,driver,setup}.guard.ts`,
`GVRP_Entry_client_v2/src/app/core/interceptors/{auth,error}.interceptor.ts`.
