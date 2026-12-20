# Context — LEZ-002

Inspected revision: `070f12e` (branch `claude/antigravity-gemini-cli-059012`), 2026-12-17, by static reading.
No code index was used; facts come from repository search and the jsprit 1.8 sources jar in the local Maven
cache (`com/graphhopper/jsprit-core/1.8/jsprit-core-1.8-sources.jar`). Labels follow AGENTS.md §5.

## 1. Current behaviour (VERIFIED by static reading; not executed)

| # | Fact | Source |
|---|---|---|
| F1 | The engine receives LEZ data only as skills: `Order.lezSkills` and `Vehicle.lezSkills` are added with `addRequiredSkill`/`addSkill`. Nothing else about zones or times reaches the solver. | `OptimizationService.buildJspritVehicle` (line 622), `buildJspritService` (675) |
| F2 | Entry gives a vehicle the skill `LEZ_<key>` unless it is `ALL_DAY` restricted in that zone. A `PARTIAL` vehicle gets the skill, including one whose verdict has missing attributes. | `OptimizationJobService.applyVehicleLezSkills` (397–409) |
| F3 | The checker is the verdict. A stop in zone Z is checked on `[arrival, departure]`. A leg is checked on `[departure of from, arrival of to]` when its stored polyline intersects Z. Times are floored to minutes. `end < start` (midnight wrap) fails closed. A restricted verdict with missing attributes gives `LEZ_DATA_MISSING` at any time. | `ComplianceChecker.check`, `window`, `overlaps` |
| F4 | Every jsprit vehicle starts at 08:00 (`earliestStart = 8*3600`). Latest arrival is the start plus `maxDuration` (12 h by default). | `buildJspritVehicle` (619–634) |
| F5 | jsprit departs a route at its departure time and waits at the destination: `start = max(arrival, twStart)`, `end = start + duration`. The insertion calculator uses the same arithmetic with the candidate vehicle's departure time. | jsprit `ActivityTimeTracker.visit`, `ServiceInsertionCalculator.getInsertionData` |
| F6 | Reported times are `HH:mm:ss`, with seconds truncated and hours taken modulo 24. The start depot has arrival = departure = route start. The end depot has an arrival only. | `OptimizationResultExtractor.formatTime` (488–494), stop extraction (183–190, 280–286) |
| F7 | Route time in the metrics is `end.arrTime − start.endTime`. Waiting is costed: `setCostPerWaitingTime(weightedTimeCost)`. | `SolutionMetricsCalculator` (113); `GreenVRPCostCalculator` (128, 169) |
| F8 | Ruin-and-recreate works as follows. `RuinAndRecreateModule` ruins, then calls `insertion.insertJobs(routes, ruinedJobSet)`, where the set is a mutable `HashSet`. `AbstractInsertionStrategy.insertJobs` informs `InsertionStartsListener`s before inserting. `StateManager` is registered before any listener added after `buildAlgorithm()`. `StateManager.reCalculateStates(route)` is public. The initial solution is built by a separate insertion strategy on empty routes. | jsprit `RuinAndRecreateModule.runAndGetSolution`, `AbstractInsertionStrategy.insertJobs`, `PrettyAlgorithmBuilder.build`, `StateManager` (579) |
| F9 | Manual route edits are evaluated from the stored departure time of the route's first stop. | `RouteCustomizationService.resolveBaseStartTime` |
| F10 | Unassigned reasons from the engine are text only. Entry adds the code `LEZ_NO_COMPLIANT_VEHICLE` when no usable vehicle may enter the order's zones (the test is `!isAllDay()` per zone). The compliance panel lists unassigned rows whose code starts with `LEZ_`. `unassigned_orders.reason_code` is limited to 40 characters. | `OptimizationCallbackService.applyLezUnassignedReasons`; `RouteComplianceService.noCompliantVehicle`; `ComplianceReadService.lezUnassignedOf`; `UnassignedOrder.reasonCode` |
| F11 | JSON on both services uses the global `SNAKE_CASE` naming. | `WebConfig` of both modules |
| F12 | The Pareto path builds one jsprit algorithm per weight point and calls the same assertions for each. Frontier candidates are extracted and diagnosed one by one. | `OptimizationService.optimizeMultiObjective` |
| F13 | No existing Entry or Engine test of skills, callbacks or compliance reads uses a `PARTIAL` verdict. Only the rule-evaluator and zone-controller tests and `LezFixtures` mention `PARTIAL`. | `grep PARTIAL GVRP_Entry_API/src/test` |

## 2. Gaps and contradictions

- **G1 (the defect behind this run):** the solver never sees `PARTIAL` restrictions. Routes of time-restricted
  vehicles can be certified as `VIOLATION` and refused at send (`ZONE_ACCESS`/`ZONE_TRANSIT`), and the
  planner must fix them by hand. KNOWN_ISSUES has no entry for this; LEZ-001 design §5.3 records it as the
  accepted P1 phase split.
- **G2 (design §5.5 is narrower than the verdict):** §5.5 proposed checking only `[arrival, departure]` of
  in-zone stops. The checker (F3) also tests the leg into and the leg out of an in-zone stop, because their
  polylines touch the zone. A solver that guards only the stop window would still produce `ZONE_TRANSIT`
  findings.
- **G3 (§5.5 does not cover removal):** insertion-time checks are not enough. Removing a job during ruin
  moves later stops earlier, and with forbidden intervals that can push an in-zone stop *into* forbidden
  time without any constraint being consulted (F8). jsprit's own constraints are monotone under removal;
  this one is not.
- **G4 (departure is fixed):** with F4 and F5, a vehicle restricted 06:00–09:00 that starts at 08:00 can only
  enter after 09:00 by serving other stops first. Waiting at an in-zone stop counts as presence (F3).
  Without a later departure, such vehicles can rarely serve in-zone orders in the morning.
- **G5 (missing data):** a `PARTIAL` vehicle with missing attributes gets the skill (F2), but the checker
  blocks it at any hour (F3).
- **G6 (documentation):** D07 basic design does not describe what the solver does with time-of-day rules.

## 3. Affected areas

- Engine: request model (`Order`, `Depot`, `Vehicle`), algorithm wiring (`OptimizationService.createAlgorithm`,
  single and Pareto paths), post-solve assertions, unassigned diagnosis and the callback model
  (`UnassignedOrder`).
- Entry: engine DTOs (`EngineOrderDTO`, `EngineDepotDTO`, `EngineVehicleDTO`), payload construction
  (`OptimizationJobService`), the callback DTO `EngineCallbackRequest.UnassignedOrderData`,
  `EnginePlanMaterializer.buildUnassignedOrder`, `OptimizationCallbackService.applyLezUnassignedReasons` and
  `RouteComplianceService`.
- Docs: D07, D04 (submission step 5), D08 (processing), business rules, test-case catalogue.

## 4. Decisions needed (resolved in design, no business-policy change)

- Q1 (G4): allow a later depot departure, and do not model waiting at intermediate stops. Both choices
  stay consistent with the checker and with F9.
- G5: treat a restricted verdict with missing attributes as "may not enter" in the solver, following
  LEZ-R04 ("missing attribute = non-compliant").
