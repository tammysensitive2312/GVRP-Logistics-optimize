# Design — LEZ-002: time-of-day zone restrictions in the route solver

Status: DRAFT for implementation, 2026-12-17. Linked run: LEZ-001 (design accepted 2026-10-26, §5.5 is the
starting point; this document refines it). Requirements: `request.md`, `work-item.json` (REQ-001…006,
BR-084…086, AC-001…011). Evidence: `context.md` (F1–F13, G1–G6).

Diagrams (PlantUML source and rendered SVG, next to the D07 basic design):

- `GVRP_Document/03-basic-design/D07-lez/diagrams/sequence-lez-time-solver.puml` / `.svg`: data flow
  from job submission to the callback.
- `GVRP_Document/03-basic-design/D07-lez/diagrams/activity-lez-departure-search.puml` / `.svg`: the
  earliest-compliant-departure search used by the constraint, the repair and the post-solve step.

## 1. Principles

1. **The Entry `ComplianceChecker` stays the verdict** (LEZ-001 §16.2). The engine enforces a model that is
   *at least as strict* as the checker for every element it can see (§3), so a solver route never
   produces a finding the engine could have prevented.
2. **The engine stays law-free.** It receives zone keys, membership and forbidden intervals in minutes.
   It never receives vehicle attributes, rules or permits.
3. **There is no behaviour change without time restrictions.** A job without `PARTIAL` verdicts sends the
   previous payload, and the engine installs nothing (AC-010).
4. **Fail closed.** When a time cannot be judged (presence past midnight), the solver treats the element
   as a violation, as the checker does.

## 2. Data contract (REQ-001, REQ-003)

### 2.1 Entry predicate

`CompiledRestrictions.VehicleRestriction#mayEnter()` (`@JsonIgnore`, so the snapshot JSON and its hash do
not change) is:

```
!isAllDay() && !(forbidden non-empty && missingAttributes non-empty)
```

This mirrors the checker. `restricted(r)` is ALL_DAY or a non-empty `forbidden` list. A restricted verdict
with missing attributes is `LEZ_DATA_MISSING` at any hour (`ComplianceChecker` lines 90, 132). The
following use this predicate:

- LEZ skills: `LEZ_<key>` is given only when `mayEnter()` (BR-085). Before, the test was `!isAllDay()`.
- `RouteComplianceService.noCompliantVehicle` uses the same predicate. A zone whose only candidate is
  `PARTIAL` with missing data therefore leads to `LEZ_NO_COMPLIANT_VEHICLE` (AC-007).

### 2.2 New engine request fields (all `@JsonInclude(NON_EMPTY)`, snake_case)

| DTO (Entry) → model (Engine) | Field | Content |
|---|---|---|
| `EngineVehicleDTO` → `Vehicle` | `lez_forbidden` | `{zoneKey: [[startMin, endMin], …]}` for every zone where the vehicle's verdict is `PARTIAL` and `mayEnter()`. Intervals are copied from the compiled verdict: `[start, end)`, minutes of the service date. |
| `EngineOrderDTO` → `Order` | `lez_zones` | The order's zone keys ∩ *time-restricted zones*. |
| `EngineDepotDTO` → `Depot` | `lez_zones` | The depot's zone keys ∩ *time-restricted zones*. |

*Time-restricted zones* are the zone keys that appear in some vehicle's `lez_forbidden` in this request.
A job with no such zone therefore sends none of the new fields, and the payload is byte-identical to
before (AC-001, AC-010). The logic lives in one pure helper, `service/lez/LezEnginePayload`, which
`OptimizationJobService.buildEngineRequest` calls.

Example:
```json
{"vehicles":[{"id":7,"lez_skills":["LEZ_Z3"],"lez_forbidden":{"Z3":[[360,540],[960,1170]]}}],
 "orders":[{"id":41,"lez_skills":["LEZ_Z3"],"lez_zones":["Z3"]}],
 "depots":[{"id":2,"lez_zones":["Z3"]}]}
```

### 2.3 Engine validation (400 before queueing)

`LezTimeRules.validate(request)` is called from `OptimizationController.validateRequest`. It refuses:

- an interval that is not exactly two integers with `0 ≤ start < end ≤ 1440`;
- a blank zone key or one longer than 64 characters;
- more than 48 intervals per zone, or more than 100 zones per vehicle, order or depot (§15 input bounds).

Errors are `IllegalArgumentException`, which the existing `GlobalExceptionHandler` turns into `400`.

## 3. Presence model (REQ-002)

For vehicle *v*, let *W(loc)* be the union of *v*'s forbidden intervals over the time-restricted zones
that contain location *loc*, in seconds (`[60·s, 60·e)`). Times follow jsprit (F5): *dep₀* is the route
departure, *arrₖ* and *endₖ* are the arrival and departure at stop *k*, and *arrₑ* is the arrival at the
end depot. All routes return to the depot (`setReturnToDepot(true)`, verified).

| Element | Presence interval | Checked against |
|---|---|---|
| Start depot | point `[dep₀, dep₀]` | *W(start depot)* |
| Stop *k* | `[arrₖ, endₖ]` (waiting for its time window counts) | *W(stop k)* |
| Leg *i → i+1* (depot legs included) | `[dep(i), arr(i+1)]` | *W(i) ∪ W(i+1)* |
| End depot | point `[arrₑ, arrₑ]` | *W(end depot)* |

**Overlap (engine):** presence `[A, D]` violates the window `[S, E)` when `A < E && S ≤ D`.

**Strictness proof sketch:** the checker floors the times to minutes, `a = ⌊A/60⌋` and `d = ⌊D/60⌋`. The
extractor's truncation of seconds does not change the floor. The checker flags `a < e && s < d`, or
`s ≤ a < e` when `a = d`.
- If the engine passes because `A ≥ 60e`, then `a ≥ e` and the checker passes.
- If it passes because `D < 60s`, then `d ≤ s−1`, so `a ≤ d < s` and the checker passes.

So engine-compliant implies checker-compliant for every element above.

**Fail closed:** a relevant element with `D ≥ 86400 s` is a violation. The extractor would print such a
time modulo 24 h, and the checker then fails closed on `end < start`. Note that `latestArrival` can reach
32:00, because the start is 08:00 and `maxDuration` can be up to 24 h.

**Not modelled (documented limitation, REQ-006):** a leg between two locations that are both outside a
zone but whose road geometry crosses it. The solver has no leg geometry, so such a leg is still only
found after solving (`ZONE_TRANSIT`), as in P1. Avoiding it is P3 (LEZ-R17).

## 4. Timing model: delayed departure (BR-084, request Q1)

jsprit departs every route at the vehicle's earliest start, 08:00, and waits at the destination (F4, F5).
A vehicle can wait out a ban only if the route may leave later. Design:

- A route's departure *d* is any time in `[earliestStart, latestArrival]`. The vehicle waits **at its
  depot**, which the checker counts as presence only at the departure instant (start-depot point). The
  route does not wait at intermediate stops; this is not modelled (exclusion).
- *Earliest compliant departure* `d*(route)` is the smallest *d* at which three conditions hold:
  1. every element of §3 is compliant;
  2. every arrival is no later than its time-window end, which is jsprit's own rule: arrival ≤ the
     theoretical latest operation start;
  3. the arrival at the end depot is no later than `latestArrival`.

  If there is no such *d*, the route is *LEZ-infeasible*.
- Leaving as early as possible keeps jsprit's standard schedule (`d* = earliestStart`) for every route that
  is already compliant. Routes without restricted elements are therefore unchanged.

### 4.1 Search (activity diagram)

Simulate the route at *d* with jsprit's exact arithmetic, the same as `ActivityTimeTracker`:

```
arr = prevEnd + T(prev, act, prevEnd)
start = max(arr, twStart)
end = start + duration(act, arr)
```

Alongside it, track the no-wait clock *nw*, which is *d* plus the travel and service durations, without
waits.

1. Start with `d = earliestStart`.
2. Simulate. A time-window or latest-arrival failure, or a fail-closed element, makes the route
   **infeasible**. Arrivals never decrease as *d* grows, so a later *d* cannot cure the failure.
3. For every violating element *x* with window `[S, E)`, take the lower bound `d + (E − nw(x))`.
4. If there is no violation, **feasible** with `d* = d`. Otherwise set
   `d ← max(⌈max bound⌉, d + 1)`. If `d > latestArrival` or the iteration cap is reached, the route is
   **infeasible**. Otherwise go back to step 2.

**Why the jump is exact.** Durations are constant: `MatrixBasedTransportCosts.getTransportTime` ignores the
departure time, and the activity costs are jsprit's default `WaitingTimeCosts`, whose duration is the
operation time. So the start of element *x* is `A(d) = max(d + off(x), K(x))`, where `off(x) = nw(x) − d`
and *K(x)* does not depend on *d*.
- For every `d' < d + E − nw(x)`, `A(d') < E`.
- `D(d') ≥ D(d) ≥ S`.

So no compliant departure is skipped. Each (element, window) pair causes at most one jump, so the search
ends after at most `#elements × #windows` steps, or the cap of 10 000. Rounding up to whole seconds can
skip only less than 1 s of fractional departures. The reported times are truncated to seconds anyway.

If durations ever become time-dependent, the jump bound stays a bound only for FIFO travel times. The
final simulation still verifies the result, so soundness does not depend on the jump.

### 4.2 Where the departure lives (lazy application)

During the search, jsprit keeps every route at `earliestStart`. Its own states, time-window constraint and
insertion costs see the 08:00 schedule, which is a valid *necessary* condition for time-window
feasibility. The LEZ constraint supplies the *sufficient* condition by searching `d*`.

After the search, the post-solve step (§5.3) sets `d*` on every route of the returned solution(s) and
recomputes the activity times with jsprit's `UpdateActivityTimes`. The extractor, the metrics and the
assertion then all read the delayed schedule.

Consequences:

- `SolutionMetrics.jsprit_cost` remains the search objective, computed on the 08:00 schedule. It can
  overstate waiting at time-window stops for delayed routes. It is an engine-internal metric, unused by
  Entry (grep, 2026-12-17). The reported distance, time, cost and CO₂ come from the delayed schedule.
- Manual edits are re-evaluated from the stored departure of the start depot (F9), which is `d*`. Their
  arrivals therefore follow the solver's schedule, but the evaluate endpoint does not enforce LEZ times
  (the checker reports violations, as before).

## 5. Solver integration (engine, package `org.truong.gvrp_engine_api.lez`)

| Class | Role |
|---|---|
| `LezTimeRules` | Validated, immutable rules. Maps vehicle id (`vehicle-<id>`) → location id (`order-<id>`, `depot-<id>`) → forbidden windows (seconds, with zone key). `isActive()` is true when some vehicle has a window at some location. |
| `LezRouteScheduler` | The search of §4.1 over `(Vehicle, Driver, List<TourActivity>)`, using `vrp.getTransportCosts()` and `vrp.getActivityCosts()`. It returns `Feasible(d*)` or `Infeasible(reason, offending job)`. It is stateless and thread-safe (jsprit may evaluate insertions concurrently). |
| `LezTimeWindowConstraint` | `HardActivityConstraint`, priority LOW. For a vehicle without windows it returns `FULFILLED` immediately. Otherwise it builds the candidate route (current activities with `newAct` before `nextAct`) and returns `FULFILLED` only if the scheduler finds `d*`; else `NOT_FULFILLED`. It checks the whole candidate route, so vehicle switches are covered. |
| `LezRouteRepair` | `InsertionStartsListener`, added after `buildAlgorithm()` so it runs after `StateManager` (F8). For each route of a restricted vehicle that is LEZ-infeasible (§5.2), it removes the offending job, adds it to the jobs to insert, and repeats until the route is feasible or empty. It then calls `stateManager.reCalculateStates(route)`. |
| `LezPostSolve` | Applies `d*` to every restricted route (`setVehicleAndDepartureTime` + `UpdateActivityTimes`). It then asserts §3 on the **recomputed jsprit times**, independently of the scheduler's search, and throws `IllegalStateException` naming the vehicle, element and zone (REQ-005). |

`OptimizationService.createAlgorithm` installs the constraint (and, after the build, the repair) only when
`LezTimeRules.isActive()`. The single-objective path calls `LezPostSolve` right after the search, before
the existing assertions and the metrics. The Pareto path calls it for every weight point's solution
before the candidate metrics.

### 5.1 Why a repair is needed (G3)

jsprit's own constraints stay satisfied when a job is removed; this one does not. Removing a job moves
later stops earlier, which can put an in-zone stop into a ban. Delaying the departure cures most such
cases, because `d*` is re-searched. It cannot cure the case where an out-of-zone stop with a fixed time
window must come before the ban and an in-zone stop after it, and the removed job was what filled the
gap.

Ruin-and-recreate passes a mutable set of jobs to insert (`HashSet` in `RuinAndRecreateModule` line 83).
Removed jobs are therefore re-inserted wherever they are feasible, or they end as unassigned.

The initial construction only inserts, and every insertion is checked, so the initial solution is
compliant. Every later solution passes through the repair before its insertions. **Every solution the
search can return is therefore LEZ-feasible**, and the post-solve assertion is a safety net only.

### 5.2 Offending job (deterministic)

| Failure | Job removed |
|---|---|
| Time-window end exceeded at stop *k* | the job of stop *k* |
| `latestArrival` exceeded at the end depot | the last job of the route |
| Fail-closed element (presence reaches 24:00) | the element's job: the stop's own job; for a leg, the job end point; for the end depot, the last job |
| Departure past `latestArrival` or iteration cap | the last job of the route |

Each removal shortens the route, so the repair ends. An empty route is feasible.

## 6. Unassigned reason (REQ-004, BR-086)

- **Engine.** `UnassignedOrderDiagnosticService.diagnose(…, LezTimeRules)` is a new overload; the old
  signature keeps its exact output. It returns reasons and codes. For an order whose location has LEZ
  windows for some vehicle, the existing skill, capacity and cluster screening runs first. If at least one
  vehicle is eligible and **every** eligible vehicle has forbidden windows at the order's location, the
  result is:
  - reason: "Every vehicle able to serve this order (N checked) is barred from zone(s) [Z3] during part of
    the day; no schedule outside those hours was found within the order's time window and the vehicles'
    working hours."
  - code: `LEZ_TIME_RESTRICTED`.

  Otherwise the reasons stay unchanged. This remains a screening result, not a proof (class Javadoc).
- **Engine model.** `UnassignedOrder.reasonCode` has `@JsonInclude(NON_NULL)`, so the callback changes
  only when the code is set.
- **Entry.**
  - `EngineCallbackRequest.UnassignedOrderData.reasonCode` is added.
  - `EnginePlanMaterializer.buildUnassignedOrder` copies a code only from the allow-list
    `{LEZ_TIME_RESTRICTED}`. An unknown code is dropped (AC-008).
  - `OptimizationCallbackService.applyLezUnassignedReasons` keeps precedence for
    `LEZ_NO_COMPLIANT_VEHICLE`. Otherwise, for `LEZ_TIME_RESTRICTED`, it rewrites the reason with zone
    names from the job snapshot.
  - The compliance panel already lists every `LEZ_*` code (F10). No client change is needed.

## 7. Compatibility and deployment

- KI-037 (OPEN): Entry rejects unknown callback fields. The engine sends `reason_code` only for
  `LEZ_TIME_RESTRICTED`. That code needs `lez_forbidden` in the request, and only the new Entry sends
  `lez_forbidden`. **Deploy the engine first, then Entry:**
  - old Entry with new engine: unchanged traffic;
  - new Entry with old engine: the old engine may reject the new request fields, so it must not happen.
- No database migration: `unassigned_orders.reason_code` exists (40 characters;
  `LEZ_TIME_RESTRICTED` has 19).

## 8. Failure cases

| Case | Behaviour |
|---|---|
| Malformed `lez_forbidden` or `lez_zones` | `400` from the engine before queueing (§2.3). Entry's existing failure handling applies. |
| A zone forbids a vehicle the whole working day | Its in-zone orders are never inserted for it. They go to other vehicles or end unassigned with `LEZ_TIME_RESTRICTED`. |
| The depot is inside a zone with a ban, and the time windows make every departure impossible | The route stays empty. Orders go to other vehicles or end unassigned. |
| Post-solve assertion fires (defect) | `IllegalStateException`. The job fails like the existing distance and sentinel assertions; no plan is returned. |
| Presence past 24:00 in a restricted zone | Treated as a violation (fail closed). |

## 9. Limitations (to be documented in D07)

1. Through-zone legs between two stops outside the zone are not prevented (P3).
2. No waiting at intermediate stops outside a zone: only the depot departure moves. This is a heuristic
   restriction: some compliant schedules that wait mid-route are not found.
3. During the search jsprit keeps every route at 08:00. The constraint re-searches `d*` from 08:00 for
   each candidate, so no insertion is refused because of a departure chosen earlier. jsprit's insertion
   *costs* ignore the delay, so the search does not prefer routes that need shorter delays.
4. `jsprit_cost` is the search objective on the 08:00 schedule (§4.2).
5. Performance: for restricted vehicles, each insertion check simulates the whole candidate route,
   `O(route length × jumps)`, like the existing `MaxDistanceConstraint`. There is no tuning before user
   acceptance.
6. Applying a stored Pareto candidate keeps the engine's text for `LEZ_TIME_RESTRICTED`, which names zone
   keys. The callback path rewrites it with zone names. This is pre-existing: that path also never
   applied `LEZ_NO_COMPLIANT_VEHICLE`.

## 10. Acceptance cases → planned tests

| AC | Planned test |
|---|---|
| AC-001, AC-007 | Entry `LezEnginePayloadTest` (pure helper). `RouteComplianceLezTimeTest#noCompliantVehicle_partialWithMissingData_isTrue`. JSON naming test. |
| AC-002…AC-006 | Engine `LezTimeEnforcementTest`, end to end through `OptimizationService.optimize` with a mocked matrix (`LezSkillAssignmentTest` pattern). AC-006 uses an independent checker-style oracle in minutes on the *reported* `HH:mm:ss` times. |
| AC-004 (code), AC-008 | Engine e2e reason code. Entry `LezTimeReasonCallbackTest` for the allow-list, the precedence and the zone-name rewrite. |
| AC-009 | Engine `LezPostSolveTest`: a hand-built jsprit route in a ban must throw. |
| AC-010 | Engine e2e: a request whose `lez_forbidden` names a zone with no location gives the same routes as without it. The full existing engine and Entry suites must stay green. |
| AC-011 | D07 basic design section "Solver enforcement of time-of-day restrictions". |
| §4.1 exactness | Engine `LezRouteSchedulerTest`: multiple windows, time-window infeasibility, fail-closed, jump exactness against brute force over a minute grid. |
| §5.1 repair | Engine `LezRouteRepairTest`: an infeasible route after removal loses the offending job, which is added to the jobs to insert. |
