# D02 — Master data

The rows a plan is built from: depots, fleets, vehicles, vehicle types, vehicle permits, and the driver directory. Every
row here belongs to the caller's branch and is the input the planner job later snapshots.

Screens: `/setup/depot`, `/setup/vehicle-types`, `/setup/fleet`, `/admin/depots`,
`/admin/vehicle-types`, `/admin/vehicles`.
Diagrams: [class-master-data.svg](diagrams/class-master-data.svg)
([source](diagrams/class-master-data.puml)), [sequence-vehicle-create.svg](diagrams/sequence-vehicle-create.svg)
([source](diagrams/sequence-vehicle-create.puml)).

Use cases: UC-D02-01 … UC-D02-07. Rules: BR-010 … BR-015, BR-001, BR-002.

---

## 1. Screens

| Route | Component | Purpose |
|---|---|---|
| `/setup/depot` | `DepotSetupComponent` | first wizard step; **create only**, then link to `/setup/vehicle-types` |
| `/setup/vehicle-types` | `VehicleTypeSetupComponent` | create and edit types |
| `/setup/fleet` | `FleetSetupComponent` | create a fleet together with its vehicles in one submit |
| `/admin/depots` | `DepotsAdminComponent` | list + create; the screen states in its own header that full CRUD needs `PUT`/`DELETE /depots` |
| `/admin/vehicle-types` | `VehicleTypesAdminComponent` | list, create, edit, and a Delete button |
| `/admin/vehicles` | `VehiclesAdminComponent` | paginated list, create, edit, and vehicle permits (`VehiclePermitsDialogComponent`) |

The wizard exists because a branch with no depot, type or vehicle cannot plan anything: `setupGuard`
redirects `/main` into the missing step (`D01` §1). The guard counts vehicles by summing
`fleet.vehicle_count` across fleets, so a branch whose vehicles are not in a fleet is treated as incomplete.

### Known dead action & client defect

* **`deleteVehicleType(id)`:** `api.service.ts` exposes `deleteVehicleType(id)` → `DELETE /api/v1/vehicle-types/{id}`. The server has no such mapping (three vehicle-type routes: `POST`, `GET`, `PUT`). The click reaches an existing path with an unsupported verb and `GlobalExceptionHandler` answers **`405 Method Not Allowed` (`0040501`)** (previously `500` before `E-6` / `PR #50`); nothing is deleted. BR-015.
* **Known defect (`#58`):** on `/setup/vehicle-types`, submitting the form with a blank `emission_factor` produces `400` (`@NotNull` / `@DecimalMin` rejection rather than client-side pre-validation or default handling).

---

## 2. API

Sixteen endpoints, all `ROLE_PLANNER`, all branch-scoped from the token (twelve master-data rows, the driver
list read by D06, and the four vehicle-permit rows).

| Method | Path | Body / query | Success | Notes |
|---|---|---|---|---|
| GET | `/api/v1/depots` | — | `200 DepotDTO[]` | unpaginated; a branch with many depots gets all of them |
| POST | `/api/v1/depots` | `DepotInputDTO` | `201 DepotDTO` | `GeometryMapper` coordinate ordering fixed in `DEPOT-FIX-001` |
| GET | `/api/v1/vehicle-types` | — | `200 VehicleTypeDTO[]` | unpaginated |
| POST | `/api/v1/vehicle-types` | `VehicleTypeInputDTO` | `201 VehicleTypeDTO` | |
| PUT | `/api/v1/vehicle-types/{id}` | `VehicleTypeInputDTO` | `200 VehicleTypeDTO` | full replacement |
| GET | `/api/v1/vehicles` | `page=0`, `size=10` | `200 PageResponse<VehicleDTO>` | `PaginationUtils` enforces `page >= 0`, `1 <= size <= 1 000` (`400 0040002`) |
| POST | `/api/v1/vehicles` | `VehicleInputDTO` + `?fleetId=` | `201 VehicleDTO` | the fleet is a **query parameter**, not part of the body |
| PUT | `/api/v1/vehicles/{id}` | `VehicleUpdateDTO` | `200 VehicleDTO` | the fleet cannot be changed; the body has no `fleetId` |
| GET | `/api/v1/fleets` | — | `200 FleetDTO[]` | unpaginated; includes `vehicle_count` per fleet |
| POST | `/api/v1/fleets` | `FleetInputDTO` | `201 FleetDTO` | creates the fleet and its vehicles in one transaction |
| GET | `/api/v1/fleets/{fleetId}` | — | `200 FleetDTO` | |
| GET | `/api/v1/drivers` | — | `200 DriverDTO[]` | enabled `DRIVER` users of the branch; used by the send dialog (D06) |
| GET | `/api/v1/vehicles/{vehicleId}/permits` | — | `200 VehiclePermitDTO[]` | permits of one vehicle of the branch |
| POST | `/api/v1/vehicles/{vehicleId}/permits` | `VehiclePermitInputDTO` | `201 VehiclePermitDTO` | at most 50 permits per vehicle (`409` when exceeded) |
| PUT | `/api/v1/vehicles/{vehicleId}/permits/{permitId}` | `VehiclePermitInputDTO` | `200 VehiclePermitDTO` | full replacement |
| DELETE | `/api/v1/vehicles/{vehicleId}/permits/{permitId}` | — | `204` | |

### Payloads

`DepotInputDTO` — `name` 2…100, `address` 5…255, `latitude` −90…90, `longitude` −180…180; all required.

`VehicleTypeInputDTO` — `typeName` required, `capacity` ≥ 1, `fixed_cost` / `cost_per_km` / `cost_per_hour` /
`max_distance` / `max_duration` ≥ 0, `features` (`category`, `emission_factor` required and ≥ 0, `skills[]`),
and the four LEZ attributes `legal_class`, `gross_weight_kg`, `energy_type`, `emission_standard`.

The emission factor is **not** a column: it lives inside `vehicle_features.emissionFactor` and is read by
`VehicleFeaturesService`. Every consumer of "the vehicle's emission factor" goes through that path, which is
why the master-data screen writes it as a nested object.

`VehicleInputDTO` — `vehicle_license_plate` ≤ 20, `vehicle_type_id`, `start_depot_id`, `end_depot_id`, all
required. `VehicleUpdateDTO extends` it and adds `status`.

`FleetInputDTO` — `fleet_name` ≤ 100 required, `vehicles` non-empty list of `VehicleInputDTO`.

`VehiclePermitInputDTO` — `branch_zone_id` (required, a zone of the branch), `permit_no` ≤ 100,
`schedule` (optional JSON; absent = whole day), `valid_from` and `valid_to` (both required, from ≤ to), `note`.
Unknown or foreign vehicle, permit, or zone returns **`404` + `0040402`** (`ResourceNotFoundException`); invalid input returns `400` + `0040001`.

### Cross-field checks & branch ordering (`SEC-007`)

| Check | Where | Result |
|---|---|---|
| fleet, vehicle type, start depot and end depot must belong to the branch (**runs before plate uniqueness**) | `VehicleService`, `FleetService` | **`404`** + `0040402` with `resource` (`fleet`, `vehicle_type`, `depot`) and `field` (`startDepotId` / `endDepotId` when depot misses) |
| license plate uniqueness (`existsByVehicleLicensePlate` + `DataIntegrityViolationException` catch) | `VehicleService` | **`409`** + `0040901` (`"License plate is not available."`, `ResourceConflictException`) |
| legal attribute bounds (`gross_weight_kg < 0`, `emission_standard < 0`) | `VehicleTypeService.validateLegalAttributes` | `400` + `0040001` with `field` `grossWeightKg` / `emissionStandard` (attributes themselves are optional per `LEZ-R04`) |

---

## 3. Errors

| Situation | Status | Body |
|---|---|---|
| invalid field or negative `grossWeightKg` / `emissionStandard` | `400` | `0040001`, one detail per field |
| out-of-range `page` / `size` on `GET /api/v1/vehicles` | `400` | `0040002` (`PaginationUtils`, `page >= 0`, `1 <= size <= 1 000`) |
| branch, fleet, type, depot, vehicle, or permit unknown or foreign | **`404`** | `0040402` (`ResourceNotFoundException`) |
| duplicate license plate (create or update) | **`409`** | `0040901` `"License plate is not available."` (`ResourceConflictException`, `SEC-007`) |
| > 50 permits on a vehicle | `409` | `0040901` (`ResourceConflictException`) |
| `DELETE /api/v1/vehicle-types/{id}` | **`405`** | `0040501` (`HttpRequestMethodNotSupportedException`) |
| duplicate `(branch_id, type_name)` or `(branch_id, fleet_name)` | `500` | `0050001` — DB unique index rejects insert (`DataIntegrityViolationException` unhandled on these two services) |

Two important fixes over pre-`PR #50` behaviour:

1. **Duplicate license plates (`SEC-007`, `PR #50`):** `VehicleService` now checks branch ownership of `fleet`, `startDepot`, `endDepot`, and `vehicleType` first (preventing cross-branch plate probing), and throws **`ResourceConflictException` (`409 0040901`, `"License plate is not available."`)** instead of unhandled `ValidationException` (`500`). Concurrent inserts hitting the unique constraint also translate to `409`.
2. **Branch scoping (`E-2`):** All unknown or foreign-branch IDs across `DepotService`, `FleetService`, `VehicleService`, `VehicleTypeService`, and `VehiclePermitService` now throw `ResourceNotFoundException` (`404 0040402`), satisfying BR-002 consistently.

---

## 4. What a save writes

| Action | Rows |
|---|---|
| depot create | `depots` (branch from token, `location` from lat/long via `GeometryMapper`) |
| vehicle type create/update | `vehicle_types`, with `vehicle_features` JSON merged from `features` |
| fleet create | `fleets` + one `vehicles` row per element of `vehicles[]` |
| vehicle create | `vehicles` (fleet, type, start and end depot verified before plate check) |
| vehicle update | `vehicles`; plate uniqueness checked, depots/type/status updated |

No deletes exist for depots, fleets, vehicles or vehicle types. A typo in a depot is permanent; the workaround
is to create another one and stop using the first.

---

## 5. Data touched

`branches` (read), `depots`, `vehicle_types`, `fleets`, `vehicles`, `vehicle_permits`, `users` (read, driver directory).

Column-level detail is in `02-system-design/05-data-architecture.md` §2. Unique constraints:
`vehicle_types (branch_id, type_name)`, `fleets (branch_id, fleet_name)`, `vehicles.vehicle_license_plate`
(note: two identical indexes exist in legacy schema on `vehicle_license_plate`).

## Sources

`GVRP_Entry_API/src/main/java/org/truong/gvrp_entry_api/controller/{DepotController,FleetController,VehicleController,VehicleTypeController,VehiclePermitController,DriverController}.java`,
`.../service/{DepotService,FleetService,VehicleService,VehicleTypeService,VehicleFeaturesService,RouteSendService}.java`,
`.../service/lez/VehiclePermitService.java`, `.../mapper/GeometryMapper.java`, `.../util/PaginationUtils.java`,
`.../dto/request/{DepotInputDTO,VehicleTypeInputDTO,VehicleInputDTO,VehicleUpdateDTO,FleetInputDTO,VehicleFeaturesDTO,VehiclePermitInputDTO}.java`,
`.../dto/response/{DepotDTO,FleetDTO,VehicleDTO,VehicleTypeDTO,DriverDTO,VehiclePermitDTO}.java`,
`.../repository/{DepotRepository,FleetRepository,VehicleRepository,VehicleTypeRepository,UserRepository}.java`,
`.../exception/{GlobalExceptionHandler,ResourceNotFoundException,ResourceConflictException}.java`,
`GVRP_Entry_client_v2/src/app/app.routes.ts`,
`GVRP_Entry_client_v2/src/app/features/{depot,vehicle-type,fleet,admin}/**`,
`GVRP_Entry_client_v2/src/app/core/services/api.service.ts`,
`GVRP_Entry_client_v2/src/app/core/guards/setup.guard.ts`,
`01-requirements/03-business-rules.md` (BR-010…BR-015).
