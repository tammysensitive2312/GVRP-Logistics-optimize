# Request — JSPRIT-UPG-001 (upgrade jsprit-core 1.8 → 2.0.0)

Source: user message in the Claude session of 2026-12-20 (Vietnamese). Communication is Vietnamese; this artifact is English (AGENTS.md §2).

| When | User message | Recorded meaning |
|---|---|---|
| 2026-12-20 | "vậy note lại đây sẽ là một work-items để sau này chúng ta làm nhé : * nâng cấp thuật toán để Adaptive đúng nghĩa * nâng cấp lên bản 2.0" | Record, for later, a work item to upgrade the Engine's jsprit dependency to 2.0. Deferred: no implementation is authorized yet. |

Status: **deferred backlog**. Run initialized at `intake`; do not advance it until the user starts the work.

Related run: ALNS-001 (adaptive operator weights). Recommended order: this run first, so ALNS-001 can build on the 2.0 API.

## Context (as of 2026-12-20)

| Fact | Status | Evidence |
|---|---|---|
| Engine uses `com.graphhopper:jsprit-core:1.8`. | VERIFIED | `GVRP_Engine_API/pom.xml` (artifact `jsprit-core`, version `1.8`) |
| `com.graphhopper:jsprit-core:2.0.0` is published on Maven Central (last updated 2026-03-27). | VERIFIED | `https://repo1.maven.org/maven2/com/graphhopper/jsprit-core/maven-metadata.xml` |
| 2.0.0 requires Java 21; the Engine already builds with `java.version` 21 (Spring Boot 4.0.0). | VERIFIED | jsprit `CHANGELOG.md` [2.0.0]; `GVRP_Engine_API/pom.xml` |
| 2.0.0 breaking/behavioural changes: VRP-managed job/vehicle indices (`setIndex` deprecated), `considerFixedCosts()` deprecated, `RuinRadial` now operates on activities in the current solution, regret generalized to regret-k, several bug fixes (time windows, vehicle switch, insertion queue). | VERIFIED (changelog only) | `https://github.com/graphhopper/jsprit/blob/master/CHANGELOG.md` |
| Whether 2.0.0 changes the default strategy weights, ruin shares or Schrimpf acceptance parameters used by `Jsprit.Builder`. | NOT_VERIFIED | Read the 2.0.0 sources before design. |

Current Engine usage to preserve (`GVRP_Engine_API/src/main/java/org/truong/gvrp_engine_api/service/OptimizationService.java`, `createAlgorithm`):
`ITERATIONS` (default 2000), `THREADS` (default 1), `FAST_REGRET=true`, `CONSTRUCTION=REGRET_INSERTION`, optional `setRandom(seed)`,
custom `StateManager`/`ConstraintManager` with `NoPrunedEdgeConstraint` (CRITICAL), `MaxDistanceConstraint` (HIGH), `ClusterRouteConstraint`,
`setPrematureAlgorithmTermination` via `SolverDeadline`, `AlgorithmEndsListener`, the progress `IterationStartsListener`, and green costs encoded in
vehicle-type cost parameters (`GreenVRPCostCalculator.buildGreenVehicleType`). `GVRP_Benchmark/LIMITATIONS.md` also refers to jsprit 1.8 APIs.

## Requirements (draft, confirm at intake)

| ID | Requirement |
|---|---|
| UP-R1 | Upgrade to the verified coordinates `com.graphhopper:jsprit-core:2.0.0` (AGENTS.md §15 dependency check) and name the dependency change in the handoff. |
| UP-R2 | All existing Engine tests pass without modification (AGENTS.md §14). Record pre-existing failures by name before starting. |
| UP-R3 | Constraints, seed reproducibility (threads = 1), runtime cap / cancellation, progress reporting and the green cost model behave as before. |
| UP-R4 | Make an explicit, recorded decision: keep a 1.8-equivalent strategy set and parameters, or adopt the 2.0 defaults. |
| UP-R5 | Re-baseline with `GVRP_Benchmark` (RUNBOOK): 1.8 vs 2.0 on the same instances, iteration budget and seeds; compare served/unserved orders, delivered demand, feasibility, distance, independently evaluated emissions and runtime (AGENTS.md §9). |
| UP-R6 | Update docs that state the jsprit version or its APIs (`GVRP_Benchmark/LIMITATIONS.md`, `RUNBOOK.md`, Engine design in `GVRP_Document/03-basic-design/D08-engine`). |

## Exclusions

- Adaptive operator weighting (ALNS-001).
- Changes to the objective function or the emission model.

## Acceptance (draft)

- Engine builds and its full test suite passes on 2.0.0 with no test changes.
- A recorded 1.8 vs 2.0 comparison exists; results recorded on 1.8 are not compared directly with 2.0 results without that re-baseline.
