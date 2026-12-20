# LEZ-002 implementation

Base: `070f12e` plus uncommitted working-tree changes (not committed, by request).

## Changes by requirement

| Req | Change |
|---|---|
| REQ-001 | Entry: `service/lez/LezEnginePayload` (new) replaces `OptimizationJobService.applyOrderLezSkills/applyVehicleLezSkills`. `EngineVehicleDTO.lezForbidden`, `EngineOrderDTO.lezZones` and `EngineDepotDTO.lezZones` are `NON_EMPTY`. Engine: `model/Vehicle.lezForbidden`, `Order.lezZones`, `Depot.lezZones` (plus the legacy 5-argument constructor), `lez/LezTimeRules` (validation and windows in seconds), and `OptimizationController.validateRequest` → `LezTimeRules.validate` (400). |
| REQ-002 | Engine `lez/LezRouteScheduler` (earliest compliant departure, exact jumps, cap 10 000), `lez/LezTimeWindowConstraint` (hard activity constraint, priority LOW), `lez/LezRouteRepair` (InsertionStarts listener added after `buildAlgorithm()`), `lez/LezPostSolve` (applies departures with `UpdateActivityTimes`, then checks independently). Wired in `OptimizationService.optimize` → both optimize paths → `createAlgorithm(…, lezRules)`. Nothing is installed when `LezTimeRules.isActive()` is false. |
| REQ-003 | `CompiledRestrictions.VehicleRestriction.mayEnter()/timeRestricted()`; `RouteComplianceService.noCompliantVehicle` uses `mayEnter()`. |
| REQ-004 | Engine: `UnassignedOrderDiagnosticService.Diagnoses` and `diagnose(…, LezTimeRules)` (the old signature keeps its output), `UnassignedOrder.reasonCode` (`NON_NULL`, legacy 3-argument constructor), `OptimizationResultExtractor.extractUnassignedOrders(…, codes)`. Entry: `UnassignedOrderData.reasonCode`, `EnginePlanMaterializer.knownEngineReasonCode` (allow-list `RouteComplianceService.ENGINE_REASON_CODES`), `OptimizationCallbackService.applyLezUnassignedReasons` rewrites the reason with `timeRestrictedReason`. |
| REQ-005 | `LezPostSolve.applyAndAssert` runs before `assertNoSentinelEdgeTraversed` in the single path and at every Pareto weight point. |
| REQ-006 | D07 README §3.1, BR-084..086, TC-D07-034..043, and the two diagrams under `D07-lez/diagrams/`. |

## Deviation from design

`OptimizationService.createAlgorithm` keeps its previous 5-argument signature as an overload that delegates with
`LezTimeRules.none()`. Reason: `LoadEmissionProductionWiringTest` and `MaxDistanceRegressionTest` call it by
reflection. Changing it broke them in the first full run, and the tests must not be edited (AGENTS.md §14).

## Tests

New only, no existing test file modified:

* Engine: `lez/LezTestSupport` (helper), `lez/LezTimeRulesTest`, `lez/LezRouteSchedulerTest`,
  `lez/LezConstraintAndRepairTest`, `lez/LezPostSolveTest`, `service/LezTimeEnforcementTest`.
* Entry: `service/lez/LezEnginePayloadTest`, `service/LezTimeReasonCallbackTest`.

The planned names `LezRouteRepairTest` and `RouteComplianceLezTimeTest` were merged into
`LezConstraintAndRepairTest` and `LezEnginePayloadTest`.

No new dependency, endpoint, `permitAll`, query or migration. Logs and exception texts contain vehicle ids, job ids
and zone keys only.

## Remaining work

* D04 README step 5 and D08 processing are not updated (REQ-006 partially).
* Known limitations: design §9.
