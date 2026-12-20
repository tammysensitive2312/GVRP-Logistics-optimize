# Feature traceability

Feature ID: LEZ-002
Inspected source revision: `070f12e` (branch `claude/antigravity-gemini-cli-059012`), working tree with this run's changes
Request source: `work-items/LEZ-002/request.md` (Claude Code session, 2026-12-17)

| Requirement ID | Accepted behavior and source | Design section | Code file / symbol | Test / manual case | Evidence and version | Status |
|---|---|---|---|---|---|---|
| REQ-001 | Entry sends forbidden minutes per PARTIAL zone and zone keys of orders/depots; unchanged payload without time restrictions (request §3, LEZ-R07) | design §2.2, §2.3 | `LezEnginePayload.apply`, `OptimizationJobService.buildEngineRequest`, `EngineVehicleDTO.lezForbidden`, `EngineOrderDTO/EngineDepotDTO.lezZones`; engine `Vehicle/Order/Depot`, `LezTimeRules.validate/from`, `OptimizationController.validateRequest` | `LezEnginePayloadTest` (ac001, withoutTimeOfDayVerdicts, withoutZones, JSON names), `LezTimeRulesTest` | verification.md | VERIFIED |
| REQ-002 | No time-restricted vehicle in a zone during a forbidden interval under the checker's presence model; delayed depot departure allowed (BR-084) | design §3, §4, §5 | `LezRouteScheduler`, `LezTimeWindowConstraint`, `LezRouteRepair`, `LezPostSolve`, `OptimizationService.createAlgorithm/optimizeSingleObjective/optimizeMultiObjective` | `LezRouteSchedulerTest` (incl. brute force), `LezConstraintAndRepairTest`, `LezTimeEnforcementTest` ac002, ac003, ac005, ac006 (single and Pareto) | verification.md | VERIFIED |
| REQ-003 | Restricted verdict with missing attributes is not allowed to enter (BR-085) | design §2.1 | `CompiledRestrictions.VehicleRestriction#mayEnter/timeRestricted`, `LezEnginePayload`, `RouteComplianceService.noCompliantVehicle` | `LezEnginePayloadTest.ac007_*`, `verdictTruthTable`, `partialVehicleWithCompleteData_isACompliantVehicle` | verification.md | VERIFIED |
| REQ-004 | Unassigned in-zone order gets `LEZ_TIME_RESTRICTED` naming the zone (BR-086) | design §6 | `UnassignedOrderDiagnosticService.diagnose(…, LezTimeRules)`, engine `UnassignedOrder.reasonCode`, `OptimizationResultExtractor.extractUnassignedOrders(…, codes)`, Entry `UnassignedOrderData.reasonCode`, `EnginePlanMaterializer.knownEngineReasonCode`, `OptimizationCallbackService.applyLezUnassignedReasons`, `RouteComplianceService.timeRestrictedReason` | `LezTimeEnforcementTest.ac004_*`, `ordersUnassignedForOtherReasons_carryNoCode`, `LezTimeReasonCallbackTest`, `LezEnginePayloadTest.timeRestrictedReason_*` | verification.md | VERIFIED |
| REQ-005 | Fail loudly instead of returning a non-compliant plan | design §5 (`LezPostSolve`), §8 | `LezPostSolve.applyAndAssert/assertCompliant` | `LezPostSolveTest` (AC-009 and failure paths) | verification.md | VERIFIED |
| REQ-006 | Documentation of guarded legs vs post-solve `ZONE_TRANSIT` | design §3 "Not modelled", §9 | `GVRP_Document/03-basic-design/D07-lez/README.md` §3.1; BR-084..086 in `01-requirements/03-business-rules.md`; TC-D07-034..043 | Manual review (AC-011) | verification.md | PARTIALLY_VERIFIED (D07 done; D04/D08 READMEs not updated) |

Changed files without requirement coverage: none. Diagrams `D07-lez/diagrams/sequence-lez-time-solver.*` and `activity-lez-departure-search.*` support REQ-002/REQ-006.

## Decision log

| Decision | User source or existing authority | Affected requirements | Follow-up |
|---|---|---|---|
| P2 is a separate linked run | LEZ-001 `user-decision-01.md` D3 | all | — |
| Implement here, new tests only, no commit | User 2026-12-17 "Do this task here: …" on Claude's card whose brief stated these limits | all | Handoff lists every test file |
| Delay only the depot departure; no waiting at intermediate stops (request Q1) | Implementation choice inside the accepted verdict: the checker counts the start depot only at departure (LEZ-R09); intermediate waiting would need a new schedule model | REQ-002 | Limitation 2 in design §9 |
| Restricted verdict with missing data = may not enter | LEZ-R04 ("missing attribute = non-compliant"); checker `LEZ_DATA_MISSING` | REQ-003 | — |
| Engine stays law-free; Entry names zones in texts | LEZ-001 design §16.2 | REQ-004 | Pareto apply path keeps engine text (design §9.6) |
| Deploy engine before Entry | KI-037 (OPEN) | REQ-004 | Handoff note |

## Synchronization review

- Requirements versus implementation: every REQ has code and a passing test (verification.md, 2026-12-17).
- Design versus implementation: as designed, plus one deviation: `OptimizationService.createAlgorithm` keeps its 5-argument overload (delegating with `LezTimeRules.none()`) because two existing tests call it by reflection.
- Test and documentation coverage: AC-001..AC-010 covered by new tests; AC-011 by D07 §3.1. D04 step 5 and D08 processing not updated (remaining).
- Stale links or changed assumptions: LEZ-001 design §5.5 checked only stop windows; this design extends it to legs and depot points (context G2) and adds the repair (G3).
- Remaining limitations: design §9.
