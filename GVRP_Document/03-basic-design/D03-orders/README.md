# D03 — Orders

The demand side of the problem: what has to be delivered, where, when, and what state it is in. This is
also the only domain with a bulk import and a bulk status change.

Screens: `/main` (orders table, filters, toolbars, edit/search dialogs) — there is no dedicated orders route.
Diagrams: [state-order-status.svg](diagrams/state-order-status.svg)
([source](diagrams/state-order-status.puml)), [sequence-order-import.svg](diagrams/sequence-order-import.svg)
([source](diagrams/sequence-order-import.puml)).

Use cases: UC-D03-01 … UC-D03-06. Rules: BR-020 … BR-034.

---

## 1. Screens

| Route | Component | Purpose |
|---|---|---|
| `/main` | `MainComponent` → `OrdersSectionComponent` | the orders table, filters, selection and toolbars |
| — | `OrdersFiltersComponent` | `date`, `status`, free-text `search` |
| — | `OrdersTableComponent` | rows, selection, paging |
| — | `EditOrderDialogComponent` | create and edit, including `MapPickerDialogComponent` for coordinates |
| — | `ImportOrdersDialogComponent` | file or pasted text, delivery date, overwrite/skip switches |
| — | `BulkStatusDialogComponent` | `PATCH /orders/status` with a target status |
| — | `RoutePlanningDialogComponent` | hands the selected orders to D04 |

Client payload preparation (`order-payload.utils.ts`, `ORDERS-FIX-001`): `buildOrderPayload` trims string
fields and converts blank optional strings (`address`, `customer_phone`, `delivery_notes`, time windows)
to `null`; `clearStaleCoordinates` clears stale `latitude`/`longitude` on edit whenever the address text
changed without re-picking coordinates on the map.

The table and the dialogs live inside the main layout rather than on their own route, so an order cannot be
linked to directly. The only deep links in the client are `/jobs/:id` (D04) and `/?solution=<id>` (D09).

---

## 2. API

Six endpoints, `ROLE_PLANNER`, all branch-scoped.

| Method | Path | Request | Success | Notes |
|---|---|---|---|---|
| POST | `/api/v1/orders` | `OrderInputDTO` (group `OnCreate`) | `200 OrderDTO` | geocodes when coordinates are absent |
| GET | `/api/v1/orders` | `page=0`, `size=10`, `date`, `status`, `search` | `200 PageResponse<OrderDTO>` | `PaginationUtils` enforces `page >= 0`, `1 <= size <= 25 000` (`400 0040002`); ordered by `created_at` descending, then `id` descending |
| GET | `/api/v1/orders/{orderId}` | — | `200 OrderDTO` | foreign/unknown ID returns `404` (`0040402`) |
| PUT | `/api/v1/orders/{orderId}` | `OrderInputDTO` (group `OnUpdate`) | `200 OrderDTO` | full replacement of editable fields; branch lookup runs before geocoding |
| POST | `/api/v1/orders/import` | `multipart/form-data`, `@ModelAttribute OrderImportRequest` | `200 ImportResultDTO` | `FileValidationUtils` + `SEC-LOW-001` ceilings; see §4 |
| PATCH | `/api/v1/orders/status` | `BulkUpdateOrderStatusRequest` | `200 BulkUpdateOrderStatusResponse` | lenient batch (`SEC-014` non-disclosure); see §5 |

### `OrderInputDTO`

| Field | Constraint |
|---|---|
| `id` | must be **null** on create (`@Null(groups = OnCreate)`) |
| `order_code` | `@NotBlank`, ≤ 50 |
| `customer_name` | `@NotBlank`, ≤ 100 |
| `customer_phone` | ≤ 20, `^[0-9+\-\s()]+$`, optional |
| `address` | ≤ 255; required when coordinates are absent |
| `latitude` / `longitude` | −90…90 / −180…180, both or neither |
| `demand` | `@NotNull`, ≥ 0.01 |
| `service_time` | ≥ 0, optional |
| `time_window_start` / `time_window_end` | `LocalTime`, optional; must specify both or neither (`ORDERS-FIX-001`), and start must not be after end |
| `priority` | ≥ 1, optional |
| `delivery_notes` | ≤ 1000 |
| `required_skills` | set of `VehicleSkill` |
| `delivery_date` | `@NotNull` |
| `status` | must be **null** on create (`@Null(groups = OnCreate)`); ignored on update |

Coordinates and geocoding, in the implemented order:

1. both coordinates present → used as given, no geocoding;
2. exactly one present → `400` + `0040001`, `field: latitude`;
3. neither present → `address` is required and is geocoded; a miss is `400` + `0040001` with
   `field: address` and the message *Could not find coordinates for this address. Pick the location on the
   map or enter latitude and longitude.*

On **update**, `validateBusinessLogic` and the branch-scoped lookup (`findByIdAndBranchId`) run before
`resolveCoordinates`, so a foreign ID (`404`) never triggers a geocoding call (BR-024).

### Listing

`search` matches `order_code`, `customer_name` and `address` case-insensitively via repository query.
Filters are applied in SQL/JPQL so totals and pages stay consistent. An unparseable `date` (`yyyy-MM-dd`)
or unknown `status` produces `400` + `0040001` (`DataInvalidException`, `field: date` / `field: status`), and out-of-range `page` or `size`
(`page < 0`, `size < 1`, or `size > 25 000`) answers `400` + `0040002` (`PaginationUtils`).

---

## 3. Errors & open defects

| Situation | Status | Body |
|---|---|---|
| invalid field, half-specified time window (`ORDERS-FIX-001`), `status`/`id` on create | `400` | `0040001`, detail naming field or `resource: orders` |
| one coordinate without the other | `400` | `0040001`, `field: latitude` |
| no coordinates and no address, or time window start after end | `400` | `0040001`, `resource: orders` |
| geocoding miss | `400` | `0040001`, `field: address` |
| out-of-range `page` / `size` | `400` | `0040002` (`PaginationUtils`, `1 <= size <= 25 000`) |
| import file > `10 MB` (`FileValidationUtils`) | `400` | `0040003` (`FILE_SIZE_EXCEEDED`) |
| import > `25 000` rows or > `5 000` geocode rows (`SEC-LOW-001`, `PR #51`) | `400` | `0040001`, `field: file` |
| unknown or foreign order/branch ID | **`404`** | `0040402`, `resource: orders` or `branches` (`ResourceNotFoundException`) |
| duplicate `order_code` in the branch | **`500`** | `0050001` — **known defect `#57`** (DB unique index rejects insert, unhandled) |
| illegal transition inside `PATCH` | `200` | row appears in `failed[]`, not an error response |

### Resolved vs open defects

* **Resolved (`ORDERS-FIX-001`, `6913391`):** `OrderService.validateBusinessLogic` previously built and discarded the exception on a half-specified time window; it now **throws `DataInvalidException` (`400`, `0040001`)** matching the import path.
* **Known defect (`#57`):** `OrderService.createOrder` / `updateOrdersById` does not pre-check or catch `(branch_id, order_code)` uniqueness, so duplicate `order_code` within a branch fails with `500` instead of `409`.
* **Known defect (`#59`):** `JsonFileParser` / `OrderImportService` expects `camelCase` JSON field names (mismatching the API's `snake_case` convention) and echoes `raw_data` in `ImportError` rows.

---

## 4. Import (`OrderImportService` & `FileValidationUtils`)

`POST /api/v1/orders/import`, `multipart/form-data`, bound with `@ModelAttribute OrderImportRequest` (Spring DataBinder requires Java `camelCase` form field names, not Jackson `snake_case`).

| Form field | Meaning |
|---|---|
| `deliveryDate` | required (`@NotNull`); applied to every row that has none |
| `serviceTime` | applied to every row that has none |
| `file` | a `.csv` **or `.json`** file (`<= 10 MB` checked by `FileValidationUtils`) |
| `textData` | pasted rows, mutually exclusive with `file` |
| `overwriteExisting` | when true, a matching `order_code` is updated instead of skipped |
| `skipValidationErrors` | when true, valid rows are saved and invalid rows are returned in `errors[]` |

Input & format validation:

* Sending both `file` and `textData`, or neither, fails with `400` + `0040002` (`field: file`). (Dead `case 4` debug branch exists in code, unreachable because `getChoice()` only returns `0…3`.)
* Only `.csv`, `.json`, and pasted text are supported (no `.xlsx`, matching BR-025). Any other file extension rejects with `400` + `0040002` (`field: file`; note the error message string in code is currently Vietnamese: *"Định dạng file không hỗ trợ (chỉ CSV/JSON)."*).
* Upload size ceiling: **`10 MB`** (`FileValidationUtils`, `400` + `0040003`).

Pre-geocode & pre-write ceilings (`SEC-LOW-001`, `PR #51`):

* Before calling `GeocodingService` or writing to the database, `enforceImportLimits` checks:
  * total rows (`rawOrders.size() + parseErrors.size()`) `<= gvrp.import.max-rows` (**default `25 000`**);
  * rows requiring geocoding `<= gvrp.import.max-geocode-rows` (**default `5 000`**).
* Exceeding either ceiling throws `DataInvalidException` (`400`, `0040001`, `field: file`).

Row processing once within ceilings:

1. fill `serviceTime` and `deliveryDate` from the request when absent;
2. geocode the address sequentially when coordinates are missing;
3. bean-validate with `OnCreate` (first violation reported);
4. check `OrderImportService.validateBusinessLogic` (address/coords + time windows);
5. if `errors` is non-empty and `!skipValidationErrors`, return `200 ImportResultDTO` (`success: false`, `imported_count: 0`, `requires_confirmation: false`) without writing anything;
6. otherwise persist (insert or overwrite by `(branch_id, order_code)`).

---

## 5. Bulk status change (`SEC-014`)

`PATCH /api/v1/orders/status` with `{ids: [...], status: "ON_ROUTE"}`.

| Outcome | Shape |
|---|---|
| transition legal | element of `updated[]` as `{id, status}` |
| transition illegal | element of `failed[]` as `{id, order_code, reason}` |
| unknown or foreign id | element of `failed[]` as `{id, order_code: null, reason: "Order not found in this branch"}` (`SEC-014` non-disclosure: never echoes a foreign order's `order_code`) |
| request itself invalid (empty list, unknown status) | `400` (`0040001`) |

Every input ID appears in exactly one output list, returning `200 OK`.

---

## 6. Data touched

`orders` (all six endpoints), `branches` (read, for create/import), `route_stops.order_id` (FK `SET NULL` on
order deletion — `02-system-design/05-data-architecture.md` §3.5). Status transitions follow
[state-order-status.svg](diagrams/state-order-status.svg).

## Sources

`GVRP_Entry_API/src/main/java/org/truong/gvrp_entry_api/controller/OrderController.java`,
`.../service/orders/{OrderService,OrderStatusTransitionService,OrderImportService}.java`,
`.../service/integration/file/{CsvFileParser,JsonFileParser,TextDataParser,FileValidationUtils}.java`,
`.../util/{PaginationUtils,AppConstant}.java`,
`.../service/GeocodingService.java`, `.../mapper/OrderMapper.java`,
`.../dto/request/{OrderInputDTO,OrderImportRequest,BulkUpdateOrderStatusRequest}.java`,
`.../dto/response/{OrderDTO,ImportResultDTO,ImportError,BulkUpdateOrderStatusResponse}.java`,
`.../entity/enums/OrderStatus.java`, `.../repository/OrderRepository.java`,
`.../exception/{GlobalExceptionHandler,ResourceNotFoundException}.java`,
`GVRP_Entry_client_v2/src/app/features/main/**`,
`GVRP_Entry_client_v2/src/app/shared/utils/order-payload.utils.ts`,
`01-requirements/03-business-rules.md` (BR-020…BR-034).
