# LEZ-002 handoff

Version: `070f12e` plus the uncommitted working tree of `claude/antigravity-gemini-cli-059012` (nothing committed).

## Deployment order

Deploy the Engine before Entry.

* **New Engine with old Entry: safe by construction.** The Engine emits `reason_code` only when some vehicle has
  forbidden windows. Those windows come only from `lez_forbidden`, which the old Entry never sends. So the old
  Entry, which rejects unknown callback fields (KI-037), never receives the new field.
* **New Entry with old Engine: not verified.** The new Entry sends `lez_forbidden`/`lez_zones` whenever a
  `PARTIAL` verdict exists. Whether the old Engine rejects or ignores unknown request fields was not checked.

## User test steps

1. In a branch, create a zone with a rule that bans a vehicle class 08:00–10:00 on the service date, so that a
   vehicle gets a `PARTIAL` verdict. Place one order inside the zone without a time window.
   Expected: the route of that vehicle leaves the depot at 10:00 or later, and the compliance view shows
   `COMPLIANT`.
2. Give the in-zone order a time window 08:00–09:00, with only the banned vehicle available.
   Expected: the order is unassigned with reason code `LEZ_TIME_RESTRICTED`, and the reason names the zone.
3. Add a vehicle allowed in the zone all day.
   Expected: that vehicle serves the early order.
4. Make the banned vehicle's verdict depend on a missing legal attribute.
   Expected: it never enters the zone, and an in-zone order with no other vehicle gets
   `LEZ_NO_COMPLIANT_VEHICLE`.
5. Run a job without any time-of-day restriction.
   Expected: the same plan as before this change.

## Known limitations

A leg between two stops outside the zone that only crosses the zone is still a post-solve `ZONE_TRANSIT` finding.
There is no waiting at intermediate stops, and the jsprit objective ignores the departure delay. The Pareto apply
path keeps the engine's reason text. D04 and D08 READMEs are not updated. Design §9 has the full list.

## Modified test files

None modified. New: Engine `lez/LezTestSupport`, `lez/LezTimeRulesTest`, `lez/LezRouteSchedulerTest`,
`lez/LezConstraintAndRepairTest`, `lez/LezPostSolveTest`, `service/LezTimeEnforcementTest`; Entry
`service/lez/LezEnginePayloadTest`, `service/LezTimeReasonCallbackTest`.
