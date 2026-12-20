# Request — LEZ-002 (LEZ P2: time-of-day restrictions in the solver)

Source: Claude Code session of 2026-12-17 (+07:00, Vietnamese). Artifact in English (AGENTS.md §2).
Linked run: `work-items/LEZ-001` (P1, cancelled administratively on 2026-12-02; its design was accepted on
2026-10-26 and P1 is implemented in the code base). Its decision **D3** made P2 a separate linked run.

## 1. Source messages

| When (+07:00) | Message | Recorded meaning |
|---|---|---|
| 2026-12-17 | The user asked Claude to judge how practical the thesis topic is, using Exa search. | Claude's assessment found that `PARTIAL` (time-of-day) LEZ restrictions do not reach the solver: they are only checked after solving, so plans for time-restricted vehicles can come back as `VIOLATION` and be refused at send. Claude proposed a task card "Đưa khung giờ cấm LEZ vào bộ giải tuyến" (put the LEZ forbidden hours into the route solver). |
| 2026-12-17 | "Do this task here: “Đưa khung giờ cấm LEZ vào bộ giải tuyến”" | The user accepted the card and asked for the work in this session. The card's brief asked for a business feature run, the forbidden windows passed to the engine, a jsprit hard constraint, documented handling of leg transit, new tests only (no change to existing tests) and **no commit**. This authorizes implementation within that scope (AGENTS.md §6). |

## 2. Goal

The optimiser must not produce a plan in which a vehicle with a time-of-day LEZ restriction is in a zone
during its forbidden hours, as judged by the existing `ComplianceChecker` (stops and the legs into and out
of in-zone stops). Today the solver only knows all-day bans (skills); time-of-day conflicts are caught after
solving and block the send (LEZ-001 design §5.3 phase note, §5.5).

## 3. Requirements

| ID | Requirement | Origin |
|---|---|---|
| REQ-001 | Entry passes the compiled time-of-day restrictions to the engine: per vehicle, the forbidden minute intervals of every zone where it is `PARTIAL`; per order and per depot, the zone keys it lies in. Jobs without zones send exactly the previous payload. | LEZ-R07; LEZ-001 design §5.5, §7 |
| REQ-002 | The solver never returns a route in which a time-restricted vehicle is in a zone during a forbidden interval, using the checker's presence model: an in-zone stop from arrival to departure, the leg into and the leg out of an in-zone stop, and a depot inside the zone at the route start and end. | LEZ-R07, LEZ-R09; design §5.3, §5.5 |
| REQ-003 | A vehicle whose verdict in a zone depends on a missing legal attribute is not allowed in that zone by the solver, because the checker reports `LEZ_DATA_MISSING` for it at any time of day. | LEZ-R04; checker behaviour |
| REQ-004 | An order left unassigned because every vehicle that could carry it is time-restricted in its zone gets a reason that says so (code `LEZ_TIME_RESTRICTED`, zone named). | Request §2 of LEZ-001 ("say why an order could not be planned") |
| REQ-005 | The solve fails loudly rather than returning a plan that breaks REQ-002 (post-solve assertion), like the existing distance and sentinel assertions. | design §5.5 |
| REQ-006 | The documentation states how leg transit is handled: which legs the solver guards and which remain a post-solve finding (`ZONE_TRANSIT`). | card brief |

## 4. Exclusions

- Avoidance routing around zones (LEZ-R17, P3) and leg geometry inside the solver: a leg between two
  stops outside the zone that crosses it is still only detected after solving (`ZONE_TRANSIT`).
- Compliance reporting and the LEZ on/off experiment (LEZ-R18, P4).
- Changes to the `ComplianceChecker` verdict, to the send guard, to the evaluate endpoint used by manual
  edits, or to the client. No database migration.
- Changing or deleting existing tests (AGENTS.md §14). New tests only.
- Committing, pushing or opening a pull request (card brief).
- Performance optimisation beyond what is needed for correctness (workflow: only after user acceptance).

## 5. Acceptance expectations

- A time-restricted vehicle is planned in its zone only outside its forbidden hours; if no compliant plan
  exists for an order, the order is unassigned with a reason naming the zone.
- Jobs without zones, and zones without time-of-day restrictions, produce the same engine payload and the
  same plans as before.
- The Entry `ComplianceChecker` reports no `ZONE_ACCESS` violation and no `ZONE_TRANSIT` violation on a leg
  touching an in-zone stop for solver-generated routes.

## 6. Open questions (do not block design)

- Q1. jsprit departs every route at the vehicle's earliest start (08:00) and waits at the destination. A
  vehicle that must wait for a forbidden period to end therefore needs a later departure. Proposed: the
  route may leave the depot later (the vehicle waits at its depot); waiting at an intermediate stop
  outside the zone is not modelled. Resolved in design as an implementation choice consistent with the
  checker (the start depot counts as presence only at the departure instant, LEZ-R09).
