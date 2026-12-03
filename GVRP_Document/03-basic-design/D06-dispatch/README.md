# D06 — Dispatch and driver delivery

A planner sends one route of a solution to one driver; the driver reads what was sent. A send is the only way
a driver receives work, and sends are immutable history.

Screens: `/driver`; the send dialog opens from the Route tab of `/main`.
Diagrams: [sequence-route-send.svg](diagrams/sequence-route-send.svg) ([source](diagrams/sequence-route-send.puml)),
[sequence-driver-view.svg](diagrams/sequence-driver-view.svg) ([source](diagrams/sequence-driver-view.puml)),
[state-route-send.svg](diagrams/state-route-send.svg) ([source](diagrams/state-route-send.puml)),
[class-dispatch-domain.svg](diagrams/class-dispatch-domain.svg) ([source](diagrams/class-dispatch-domain.puml)).

Use cases: UC-D06-01 … UC-D06-05. Rules: BR-051 … BR-058, BR-079.

---

## 1. Screens & known watchlists

| Route | Component | Purpose |
|---|---|---|
| `/driver` | `DriverViewComponent` | the driver's sends (current first), stop list, map, leg instructions, zone names per stop |
| — (from `/main`) | `SendRouteDialogComponent` | revision picker (revision chain, D05), route, driver; shows the send history of the route |

`/driver` is guarded by `DriverGuard` only (role `DRIVER`); it does not use the planner layout or `setupGuard`.

Open GitHub defects affecting D06:

* **Known defect (`#52`):** under concurrent `POST /api/v1/routes/{id}/send` transactions in live DB contention, the duplicate-`CURRENT` race is not fully prevented by the current lock/count flow.
* **Known defect (`#54`):** in `SendRouteDialogComponent`, switching revisions/selections can submit a stale `routeId` paired with a different `solution_id`, triggering `404`.

---

## 2. API

Four endpoints. `GET /api/v1/drivers` (the driver picker of the send dialog) is listed in
`D02-master-data/README.md` because it reads users, not sends.

| Method | Path | Role | Request | Success | Notes |
|---|---|---|---|---|---|
| POST | `/api/v1/routes/{id}/send` | PLANNER | `SendRouteRequest {solution_id, driver_user_id}` | `200 RouteSendDTO` | see §3 |
| GET | `/api/v1/routes/{id}/sends` | PLANNER | — | `200 RouteSendDTO[]` | newest first; foreign route answers `404` like missing |
| GET | `/api/v1/driver/routes` | DRIVER | — | `200 RouteSendDTO[]` | the caller's sends, `CURRENT` first, then `SUPERSEDED` |
| GET | `/api/v1/driver/routes/{sendId}` | DRIVER | — | `200 DriverRouteDTO` | only the caller's own send (BR-057) |

`RouteSendDTO` = `{id, solution_id, route_id, vehicle_license_plate, driver_id, driver_name, sender_name,
sent_at, status}`.
`DriverRouteDTO` = `{send_id, solution_id, route_id, vehicle_license_plate, status, stops[]}`; each stop has
`sequence_number, type (ORDER|DEPOT), order_id, location_name, address, latitude, longitude, arrival_time,
departure_time, customer_name, customer_phone, delivery_notes, demand, geometry_to_next,
instructions_to_next, zone_names`. Zone **names** only; no zone polygon leaves the server.

Besides the URL rule (`/api/v1/driver/**` → `ROLE_DRIVER`), `RouteSendService` checks the role again in code
(`requireRole`, `requireDriver`).

---

## 3. Sending a route (`SEC-018`)

`RouteSendService.sendRoute`, one transaction with `noRollbackFor = UnprocessablePlanException`
(see `sequence-route-send.puml`):

1. **Tenant & membership check BEFORE locking (`SEC-018`):** load `solution` (`findWithDetailsById`), verify
   `SolutionService.belongsTo(found, branchId)`, and verify `routeId` belongs to `solution.getRoutes()` — if
   any check fails, throw **`404` + `0040402`** (`ResourceNotFoundException`) immediately without acquiring a
   database row lock (resolving the prior foreign-solution existence oracle and pre-auth lock acquisition).
2. **Acquire lock & validate route/solution state:** call `routeRepository.findWithLockById(routeId)`; verify
   `solution.status` is `SUCCESS` or `PARTIAL_SUCCESS` (BR-051) and `route` has at least one `ORDER` stop
   (BR-052) — failures throw `400` + `0040001`.
3. **Driver verification:** load `driverUserId` and require `role == DRIVER`, `enabled == true`, and matching
   `branchId` — missing, foreign, or ineligible drivers all throw identical **`404` + `0040402`**
   (`ResourceNotFoundException`, BR-053, `SEC-018`).
4. **LEZ guard (BR-079):** several delivery dates → `422` `LEZ_MIXED_DATES`; for any single-date solution (`currentFor(solution)` is non-null even when the branch has zero zones), whenever a leg lacks stored geometry/instructions, Entry calls Engine `POST /api/v1/optimization/legs` carrying `X-Engine-Key` (engine down / `401` / 5xx → **`502`**, fail-closed, BR-056), checks and certifies the route against **current** branch rules, and throws `422` naming violation code, stop position, and zone on violations (verdict and fetched legs commit due to `noRollbackFor`, no send row created).
5. **Flip & insert:** flip existing `CURRENT` sends of the route to `SUPERSEDED`, `saveAndFlush` new `CURRENT`
   send, re-count `CURRENT` sends; count != 1 → `409` (`RevisionConflictException`, latest send ID, BR-054,
   BR-055; see open defect `#52`).

---

## 4. Errors

| Situation | Status | Code |
|---|---|---|
| missing or foreign solution, route, driver (incl. non-`DRIVER` / disabled / foreign driver), or unknown `sendId` | **`404`** | `0040402` (`ResourceNotFoundException`, `SEC-018`) |
| `solution` not `SUCCESS`/`PARTIAL_SUCCESS`, or route has no delivery stop | `400` | `0040001` (`DataInvalidException`) |
| another driver's `sendId` on `GET /api/v1/driver/routes/{sendId}` | `403` | `0040301` (`ForbiddenException`) |
| mixed delivery dates or LEZ violation | `422` | `0042201` (`UnprocessablePlanException`) |
| engine unavailable / rejected `X-Engine-Key` while filling legs | `502` | `0050002` (`EngineUnavailableException`) |
| concurrent send lost (`currentCount != 1`) | `409` | `0040901`, message carries the latest send ID |

---

## 5. Data touched

`route_sends` (insert, status flip), `routes` (row lock after `SEC-018` checks; LEZ fields and leg geometry
written by guard), `route_stops` (`geometry_to_next`, `instructions_to_next` filled), `solutions`, `orders`,
`users` (read). Nothing in this domain changes an order's status: delivery progress is not recorded (BR-058).

## Sources

`GVRP_Entry_API/src/main/java/org/truong/gvrp_entry_api/controller/{RouteSendController,DriverController}.java`,
`.../service/RouteSendService.java`, `.../service/lez/RouteComplianceService.java`,
`.../service/integration/external_api/EngineApiClientImpl.java`,
`.../dto/request/SendRouteRequest.java`, `.../dto/response/{RouteSendDTO,DriverRouteDTO,DriverStopDTO}.java`,
`.../entity/{RouteSend}.java`, `.../entity/enums/SendStatus.java`,
`.../exception/{GlobalExceptionHandler,ResourceNotFoundException,ForbiddenException,RevisionConflictException,UnprocessablePlanException}.java`,
`GVRP_Entry_client_v2/src/app/features/driver/driver-view/**`,
`.../features/main/orders/route-view/send-route-dialog/**`, `.../core/guards/driver.guard.ts`,
`01-requirements/03-business-rules.md`.
