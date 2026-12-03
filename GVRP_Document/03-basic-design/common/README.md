# Common conventions — request and response contract

Everything in this folder describes **one domain** of the running system: its screens, its endpoints,
its errors, its data. This page holds the parts that are identical everywhere, so that D01…D09 do not
repeat them nine times.

Where a domain deviates, the domain README says so and links back here.

---

## 1. Transport

| Aspect | Value |
|---|---|
| Base path | `/api/v1` (fixed in `server.servlet.context-path`-free controllers, i.e. written into each `@RequestMapping`) |
| Media type | `application/json`, UTF-8 |
| Auth header | `Authorization: Bearer <jwt>` on every non-public user request |
| Inbound callback API key | `X-API-Key` (`Entry: engine.api.key` / `Engine: entry.api-key`) on `/api/v1/solutions/callbacks/**` (`ApiKeyAuthenticationFilter`, grants `ROLE_ENGINE_SERVICE`, `SEC-012`) |
| Outbound Engine API key | `X-Engine-Key` (`Entry: engine.inbound-key` → `Engine: gvrp.security.inbound-key`, verified by `ServiceKeyFilter` on all Engine endpoints except exact `GET /api/v1/optimization/health`) |
| CORS | `/api/**` from `localhost`, `127.0.0.1` and any `192.168.*.*` origin, credentials allowed |
| CSRF | disabled |
| API versioning | path only; there is no version negotiation and no second version |

The client is configured with `apiUrl = '/api/v1'`, so in a deployment the SPA must be served from the
same origin as Entry or behind a proxy that forwards `/api`. `proxy.conf.json` does this for the Angular
dev server only.

---

## 2. Naming

| Layer | Convention |
|---|---|
| JSON field names | `snake_case` — `spring.jackson.property-naming-strategy=SNAKE_CASE`, applied globally to requests and responses |
| Java fields | `camelCase` |
| Database columns | `snake_case` (see `02-system-design/05-data-architecture.md`) |
| Enumerations | upper-case tokens (`PROCESSING`, `COMPLIANT`, `ON_ROUTE`) |
| Ids | `bigint`, serialised as JSON numbers |

### Bean-validation `field` naming

Bean-validation failures (`MethodArgumentNotValidException`) report the **Java** `FieldError.getField()`
name, not the JSON `snake_case` name. For example, `@NotBlank` on `branchName` produces `field: "branchName"`.
Most other error producers omit `field` or supply the API field name explicitly.

---

## 3. Success responses & pagination bounds

| Shape | Used for |
|---|---|
| `201 Created` with a DTO | master-data creates: depots, fleets, vehicles, vehicle types, zones, vehicle permits |
| `202 Accepted` with `OptimizationJobDTO` | `POST /api/v1/jobs/plan` (optimization job queued for asynchronous dispatch) |
| `200 OK` with a DTO | reads and updates, including order create/update, `PATCH /api/v1/orders/status` (`BulkUpdateOrderStatusResponse`), and solution revisions |
| `200 OK` with `PageResponse<T>` | paginated lists (orders, vehicles) |
| `204 No Content` | `PUT /api/v1/jobs` (cancel), `DELETE /api/v1/zones/{id}`, `DELETE /api/v1/vehicles/{id}/permits/{permitId}`, and `GET /api/v1/jobs/{id}/progress` when the engine has no live progress |

There is no `Location` header on create and no `ETag` anywhere.

### `PageResponse<T>` & bounded queries (`PaginationUtils`, `@Min`/`@Max`)

| Field | Type | Meaning |
|---|---|---|
| `content` | array of `T` | the page |
| `page_no` | int | zero-based page index |
| `page_size` | int | requested size |
| `total_elements` | long | rows matching the filter |
| `total_pages` | int | `ceil(total_elements / page_size)` |
| `last` | boolean | Spring Data's `Page.isLast()` |

All paginated and list-limit endpoints validate their bounds and reject out-of-range inputs with **`400` + `0040002`** (`UNSUPPORTED_VALUE`):

| Endpoint | Parameters & defaults | Enforced bounds (`PaginationUtils` / Bean validation) |
|---|---|---|
| `GET /api/v1/orders` | `page=0`, `size=10` | `page >= 0`, `1 <= size <= 25 000` (`AppConstant.MAX_ORDER_PAGE_SIZE`) |
| `GET /api/v1/vehicles` | `page=0`, `size=10` | `page >= 0`, `1 <= size <= 1 000` (`AppConstant.MAX_VEHICLE_PAGE_SIZE`) |
| `GET /api/v1/jobs` | `limit=10` | `1 <= limit <= 200` (`AppConstant.MAX_JOB_HISTORY_LIMIT`) |

---

## 4. Error envelope (Entry API & Engine API)

Following the unified error standardization (`PR #50`), **both** Entry API and Engine API emit the same JSON envelope:

```json
{
  "errors": [
    {
      "code": "0040402",
      "message": "Resource not found.",
      "resource": "orders",
      "field": "address"
    }
  ]
}
```

| Field | Presence | Content |
|---|---|---|
| `code` | always | one of the `ErrorCode` tokens (table below) |
| `message` | always | English sentence; neutral message for malformed bodies (`SEC-019`) |
| `resource` | when applicable (e.g. `0040402`) | logical resource name: `orders`, `solutions`, `branches`, `pareto_candidates`, `vehicles`, `fleets`, `depots`, `types` (`AppConstant`), `Driver` (`RouteSendService`), … |
| `field` | only for field-level validation/type errors | see §2 for bean-validation naming |

`ErrorDetail` uses `@JsonInclude(NON_NULL)`, so absent optional keys are omitted rather than serialised as `null`. Empty `errors[]` arrays are never emitted.

### Entry `ErrorCode` table

| Code | Default message | Meaning |
|---|---|---|
| `0040001` | Invalid data validation. | bean validation failure, malformed body (`SEC-019`), import ceilings (`SEC-LOW-001`), callback ownership mismatch (`SEC-013`) |
| `0040002` | Unsupported value. | enum/option outside accepted set, pagination/limit out of range, `ConstraintViolationException`, `IllegalArgumentException` |
| `0040003` | File size exceed limit. | import file exceeds `10 MB` (`FileValidationUtils`) |
| `0040004` | Empty required field. | missing required servlet request parameter or empty uploaded file (`FileValidationUtils`) |
| `0040005` | Invalid value type. | path/query parameter type mismatch (`MethodArgumentTypeMismatchException`) |
| `0040101` | Incorrect login information. | `BadCredentialsException`, `AccountStatusException`, or missing user row after auth |
| `0040102` | Unauthorized. | missing/invalid JWT or missing `X-API-Key` (`JwtAuthenticationEntryPoint`), or invalid Engine `X-Engine-Key` (`ServiceKeyFilter`) |
| `0040301` | Access forbidden. | role, method-security (`@PreAuthorize`), or ownership rejection (`ForbiddenException`, `RoleAccessDeniedHandler`) |
| `0040402` | Resource not found. | no such row *within the branch* (`ResourceNotFoundException`), or unmapped path (`NoResourceFoundException`) |
| `0040501` | Method not allowed. | supported URL, wrong HTTP verb |
| `0040601` | Not acceptable. | declared (`406` handler returns empty body to avoid converter error) |
| `0040901` | Resource conflict. | duplicate plate, wrong entity state, stale revision base, LEZ conflict (`ResourceConflictException`, `RevisionConflictException`) |
| `0040902` | Invalid order status transition. | order status machine violation |
| `0040903` | Branch reached job limit. | branch already has 3 active (`PENDING` + `PROCESSING`) jobs |
| `0041301` | Payload too large. | Engine `EngineLimits` exceeded (`maxOrders=25000`, `maxVehicles=5000`, `maxDepots=500`, `maxVehicleTypes=500`) or `gvrp.evaluate.max-stops` (`200`) |
| `0041501` | Unsupported media type. | wrong `Content-Type` |
| `0042201` | Route plan violates hard constraints. | infeasible/violating plan on save (`UnprocessablePlanException`) |
| `0050001` | Internal server error. | unexpected failure; also used on `503` (`JobNotReadyException`) |
| `0050002` | Backend server error. | engine unavailable / upstream failure (`502`) |
| `0050003` | Database access error. | declared in enum, not thrown by any handler |

Engine `ErrorCode` defines the 12 codes used by Engine (`0040001`, `0040002`, `0040004`, `0040005`, `0040102`, `0040402`, `0040501`, `0040901`, `0041301`, `0041501`, `0050001`, `0050002`).

---

## 5. Exception-to-HTTP mapping (`GlobalExceptionHandler`)

`GlobalExceptionHandler` maps each exception class cleanly to an HTTP status and envelope:

| Exception thrown | HTTP status | `code` in body | Notes |
|---|---|---|---|
| `DataInvalidException` | `400` | detail code (usually `0040001`, `0040002`, `0040003`, `0040004`, `0040903`, `0041301`, `0050002`) | explicit service-built `ErrorDetail` list |
| `MethodArgumentNotValidException` | `400` | `0040001` | one detail per violated bean constraint |
| `HttpMessageNotReadableException` | `400` | `0040001` | fixed neutral message `"Malformed request body."` (`SEC-019`) |
| `MethodArgumentTypeMismatchException` | `400` | `0040005` | parameter `field` included; input value never echoed/logged |
| `MissingServletRequestParameterException` | `400` | `0040004` | missing parameter `field` |
| `ConstraintViolationException` / `HandlerMethodValidationException` / `IllegalArgumentException` | `400` | `0040002` | includes pagination/limit violations (`PaginationUtils`, `@Min`/`@Max`) |
| `BadCredentialsException` / `AccountStatusException` | `401` | `0040101` | incorrect login credentials / disabled or locked account |
| `AuthenticationException` (other, incl. via `JwtAuthenticationEntryPoint`) | `401` | `0040102` | missing/invalid JWT or missing `X-API-Key` |
| `ForbiddenException` / `AccessDeniedException` | `403` | `0040301` | includes `@PreAuthorize` denials and `RoleAccessDeniedHandler` |
| `ResourceNotFoundException` | `404` | `0040402` | uniform across all domains D01–D07 (`LezNotFoundException` deleted) |
| `NoResourceFoundException` | `404` | `0040402` | unmapped paths (e.g. `/api/v1/auth/logout`, `/actuator/health`) |
| `HttpRequestMethodNotSupportedException` | `405` | `0040501` | wrong HTTP method on an existing route (e.g. `DELETE /api/v1/vehicle-types/{id}`) |
| `HttpMediaTypeNotAcceptableException` | `406` | *(empty body)* | prevents converter loop |
| `ResourceConflictException` | `409` | `0040901` | uniform conflict exception across domains (`LezConflictException` deleted) |
| `RevisionConflictException` | `409` | `0040901` | message suffixed `Latest revision id: <id>` |
| `HttpMediaTypeNotSupportedException` | `415` | `0041501` | unsupported `Content-Type` |
| `UnprocessablePlanException` | `422` | `0042201` | hard route constraint violation on save/apply |
| `CallbackRejectedException` | `422` | `0040001` | callback payload references foreign/missing orders or vehicles (`SEC-013`) |
| `EngineUnavailableException` | `502` | `0050002` | Engine unreachable / timeout / 401/5xx |
| `JobNotReadyException` | `503` | `0050001` | callback arrived while job still `PENDING` (engine retries) |
| any other `Exception` | `500` | `0050001` | unexpected error |

---

## 6. Filter-chain authentication errors

* **`JwtAuthenticationEntryPoint` (Entry) & `RoleAccessDeniedHandler` (Entry):** forward directly to Spring MVC's `HandlerExceptionResolver`, so unauthenticated (`401 0040102`) and forbidden (`403 0040301`) security rejections emit the **exact same unified envelope** as controller exceptions.
* **Engine `ServiceKeyFilter`:** rejects missing or invalid `X-Engine-Key` with **`401` + `0040102`** in the **unified `errors[]` envelope** (`PR #50`).
* **The single remaining non-envelope error body:** `ApiKeyAuthenticationFilter` (Entry) when `X-API-Key` is **present but invalid** — writes `401` with `{"error": "Unauthorized", "message": "Invalid API key"}`. When `X-API-Key` is **absent**, the request passes through to `SecurityConfig` (`.requestMatchers("/api/v1/solutions/callbacks/**").hasRole("ENGINE_SERVICE")`), which triggers `JwtAuthenticationEntryPoint` → unified `401` + `0040102`.

Authentication is evaluated **before** routing: an unauthenticated request to a nonexistent path returns `401` (`0040102`), not `404`.

---

## 7. Request validation

| Mechanism | Where | Failure |
|---|---|---|
| Bean validation (`@Valid`, `@Validated(Groups)`, `@Min`/`@Max`) | request bodies and controller params | `400`, one error detail per violated constraint (`0040001` or `0040002`) |
| Hand-written checks in services & `PaginationUtils` | business rules, limits, ownership, conflicts | `400` (`DataInvalidException`, `IllegalArgumentException`), `404` (`ResourceNotFoundException`), or `409` (`ResourceConflictException`) |

Validation groups exist (`OrderInputDTO.OnCreate`, `OnUpdate`), so the same DTO enforces different required fields on create vs update.

---

## 8. Time, numbers, and other scalar formats

| Type | Serialised as | Note |
|---|---|---|
| Dates (`LocalDate`) | `YYYY-MM-DD` | request parameter `date` uses the same form |
| Timestamps (`LocalDateTime`) | ISO-8601 without offset | Spring Boot default format |
| Decimals (demand, cost, emission) | JSON number | `BigDecimal` fields; scale comes from the column, no rounding is applied on output |
| Enumerations | enum token string | `@Enumerated(EnumType.STRING)` end to end |
| Booleans | `true` / `false` | |
| `null` | omitted on `ErrorDetail` only; DTO fields serialise as `null` | no global `NON_NULL` on DTOs |

Coordinates are **not** GeoJSON in standard order/depot APIs: requests and responses use flat `latitude` / `longitude` pairs while `POINT` columns convert at persistence. Zone geometry (D07) travels as GeoJSON or `polygon_points`.

---

## 9. Concurrency

| Mechanism | Where |
|---|---|
| Revision chain (`parent_solution_id`) + `base_revision_id` on edit | solution editing; a stale base raises `RevisionConflictException` → `409` |
| Pessimistic lock (`findWithLockById`) + single `CURRENT` `route_sends` row per route | route sending (note open race defect `#52` under live DB contention) |
| Nothing | orders, depots, fleets, vehicle types — last-write-wins (no `@Version` or `If-Match`) |

---

## 10. Historical runtime baseline (2026-10-30, superseded fixes noted)

The 2026-10-30 local baseline probe (`target/classes`, schema `validate`) predates `SEC-AUTH-002`, `SEC-*`, `E-1..E-7`, and `PR #50`. Outcomes changed since that baseline:

| Historical 2026-10-30 observation | Current `HEAD` (`a4dbae0`) behaviour |
|---|---|
| Unknown branch on login returned `400 + 0040402` | **`404 + 0040402`** (`ResourceNotFoundException`) |
| Wrong password returned `500 + 0050001` | **`401 + 0040101`** (`BadCredentialsException` handler) |
| `GET /orders/1` (no token) returned `{path, error, status}` | **`401 + 0040102`** unified `errors[]` envelope (`JwtAuthenticationEntryPoint` → `HandlerExceptionResolver`) |
| `POST /solutions/callbacks/complete` (no `X-API-Key`) returned non-envelope `{"message":"Missing API key"}` | **`401 + 0040102`** unified envelope (missing header falls through to `ENGINE_SERVICE` role check; only invalid `X-API-Key` writes non-envelope JSON) |
| `GET /actuator/health` returned `500` | **`404 + 0040402`** (`NoResourceFoundException`) |
| Malformed JSON echoed `Malformed request body: <parser cause>` | **`400 + 0040001`** fixed neutral `"Malformed request body."` (`SEC-019`) |
| `POST /auth/register` stub returned `200` (nothing written) | **`403 + 0040301`** disabled (`SEC-AUTH-002`) |

---

## Sources

`GVRP_Entry_API/src/main/java/org/truong/gvrp_entry_api/exception/**`
(`GlobalExceptionHandler`, `ErrorDetail`, `ErrorResponse`, `ErrorDetails`, `DataInvalidException`,
`ForbiddenException`, `ResourceNotFoundException`, `ResourceConflictException`, `CallbackRejectedException`,
`UnprocessablePlanException`, `RevisionConflictException`, `EngineUnavailableException`, `JobNotReadyException`),
`.../util/{ErrorCode,PaginationUtils,AppConstant}.java`,
`.../security/{ApiKeyAuthenticationFilter,RoleAccessDeniedHandler}.java`,
`.../security/jwt/JwtAuthenticationEntryPoint.java`,
`.../config/SecurityConfig.java`, `.../dto/response/PageResponse.java`,
`GVRP_Engine_API/src/main/java/org/truong/gvrp_engine_api/{exception,security,config}/**`,
`GVRP_Entry_client_v2/src/environments/environment.ts`, `GVRP_Entry_client_v2/proxy.conf.json`.
