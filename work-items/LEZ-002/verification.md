# LEZ-002 verification

Date: 2026-12-17. Environment: Windows 11, JDK 21 (`C:\Program Files\Java\jdk-21`), Maven wrapper offline (`-o`).
Version: `070f12e` plus the uncommitted working tree of branch `claude/antigravity-gemini-cli-059012`.

## Commands and outcomes

| Command (module directory) | Outcome |
|---|---|
| Engine `mvnw.cmd -o -B verify -Dsurefire.failIfNoSpecifiedTests=false "-Dtest=!GvrpEngineApiApplicationTests,!KMeansClustererTest,!VehicleClusterAssignerTest,!BridgeCrossingWorstCaseTest,!CircuityFactorMeasurementTest,!GeoUtilsTest,!JspritConvergenceBenchmarkTest,!JspritPerformanceBenchmarkTest"` (the CI selection in `.github/workflows/ci.yml`) | First run: 212 tests, 2 errors (`LoadEmissionProductionWiringTest`, `MaxDistanceRegressionTest`: `NoSuchMethodException` on `createAlgorithm` by reflection, caused by this change). After restoring the 5-argument overload: **212 tests, 0 failures, 0 errors, 2 skipped** (`RoadMatrixBuilderTest`, assumption without local data); BUILD SUCCESS. |
| Entry `mvnw.cmd -o -B verify -Dsurefire.failIfNoSpecifiedTests=false "-Dtest=!GvrpEntryApiApplicationTests,!DepotMapperTest"` (CI selection) | **430 tests, 0 failures, 0 errors**; BUILD SUCCESS. |
| New tests alone (surefire reports) | Engine: `LezTimeRulesTest` 8, `LezRouteSchedulerTest` 12, `LezConstraintAndRepairTest` 5, `LezPostSolveTest` 5, `LezTimeEnforcementTest` 8. Entry: `LezEnginePayloadTest` 9, `LezTimeReasonCallbackTest` 3. All pass. |

Not run: the tests that the CI selection excludes. They need GraphHopper `.osm.pbf` data (Engine) or MySQL (Entry),
and they include the long benchmarks (LESSONS L-2026-008). The full local suites without exclusions were not run.

## Requirement coverage

| AC | Evidence |
|---|---|
| AC-001 | `LezEnginePayloadTest.ac001_*`, `withoutTimeOfDayVerdicts_noNewFieldIsSet`, `newFieldsUseSnakeCase_andAreOmittedWhenEmpty` |
| AC-002 | `LezTimeEnforcementTest.ac002_*`: departure `10:00:00`, independent oracle on the reported times |
| AC-003 | `ac003_*` with a control: without the ban, the cheaper vehicle 1 serves the order; with the ban, vehicle 2 does |
| AC-004 | `ac004_*` (code `LEZ_TIME_RESTRICTED`, reason names Z1); `ordersUnassignedForOtherReasons_carryNoCode` |
| AC-005 | `ac005_*`: departure `09:00:00` |
| AC-006 | `ac006_fullSearch_*` (300 iterations; all 12 orders served; a banned vehicle visits the zone) and `ac006_paretoSearch_*` (raw jsprit times of every frontier candidate) |
| AC-007 | `LezEnginePayloadTest.ac007_*` |
| AC-008 | `LezTimeReasonCallbackTest` (code kept with the zone name; `LEZ_NO_COMPLIANT_VEHICLE` wins; unknown code dropped) |
| AC-009 | `LezPostSolveTest.routeInsideABan_failsTheAssertion_namingVehicleAndZone` |
| AC-010 | `LezTimeEnforcementTest.ac010_*` (same routes and times with a ban in a zone that has no location); existing suites green |
| AC-011 | D07 README §3.1 (manual review) |
| §4.1 exactness | `LezRouteSchedulerTest.earliestDepartureEqualsBruteForceOverEverySecond`: 250 seeded random routes against a per-second brute force that assumes no monotonicity |

## Independent inspection

* `git status` shows that no existing test file is modified; all test files are new (untracked).
* The extractor reads stored activity times (`OptimizationResultExtractor` lines 196, 292, 348). Post-solve runs
  before metrics and extraction, so reported times include the delay.

## Limitations

* No live run against the real GraphHopper matrix or an end-to-end Entry↔Engine callback. Not verified.
* The jsprit objective and `jspritCost` use the 08:00 schedule (design §9). Not measured.
* There is no performance measurement of the constraint on large jobs (O(route length × jumps) per insertion
  check). Not verified.
