# Request — ALNS-001 (adaptive operator weights for the jsprit search)

Source: user message in the Claude session of 2026-12-20 (Vietnamese). Communication is Vietnamese; this artifact is English (AGENTS.md §2).

| When | User message | Recorded meaning |
|---|---|---|
| 2026-12-20 | "vậy note lại đây sẽ là một work-items để sau này chúng ta làm nhé : * nâng cấp thuật toán để Adaptive đúng nghĩa * nâng cấp lên bản 2.0" | Record, for later, a work item to make the Engine's search a true *adaptive* LNS (ALNS). Deferred: no implementation is authorized yet. |

Status: **deferred backlog**. Run initialized at `intake`; do not advance it until the user starts the work.

Related run: JSPRIT-UPG-001 (jsprit 2.0.0). Recommended order: after JSPRIT-UPG-001, to use 2.0's independent ruin/insertion operators and event system. Confirm the order at intake.

## Context (as of 2026-12-20)

| Fact | Status | Evidence |
|---|---|---|
| jsprit 1.8 selects search strategies by roulette over **fixed** weights; nothing updates them during the search. | VERIFIED | jsprit-core 1.8 sources: `SearchStrategyManager.getRandomStrategy()`; `informStrategyWeightChanged` is never called inside the library; the Engine does not call it. |
| The Engine runs jsprit's default strategy set; 5 strategies have non-zero weight: `worst_regret` 1.0, `cluster_regret` 1.0, `radial_regret` 0.5, `random_regret` 0.5, `random_best` 0.5 (selection probability 28.6 / 28.6 / 14.3 / 14.3 / 14.3 %). | VERIFIED | jsprit 1.8 `Jsprit.java` defaults; `OptimizationService.createAlgorithm` sets only `ITERATIONS`, `THREADS`, `FAST_REGRET`, `CONSTRUCTION`. |
| Acceptance is Schrimpf threshold acceptance, solution memory 1: accept if `cost_new < cost_current + T(i)`, `T(i) = T0·exp(−ln2·(i/N)/0.15)`, `T0 = 0.03 × initial solution cost`. Best-ever solution is returned. | VERIFIED | jsprit 1.8 `SchrimpfAcceptance`, `Jsprit.java`, `VehicleRoutingAlgorithm` |
| So the current algorithm is ruin-and-recreate LNS with threshold acceptance, **not** ALNS. Docs and the thesis must not call it ALNS. | VERIFIED | Above |
| jsprit 2.0.0 adds independently weighted ruin and insertion operators and an algorithm event system (`StrategySelected`, `AcceptanceDecision`, …). Its changelog lists no adaptive weight update. | VERIFIED (changelog only); absence in source NOT_VERIFIED | `https://github.com/graphhopper/jsprit/blob/master/CHANGELOG.md` |
| Hooks already present in 1.8: `StrategySelectedListener` (gives `strategyId`, `isAccepted()`, the new solution) and `algorithm.getSearchStrategyManager().informStrategyWeightChanged(id, w)`. | VERIFIED | jsprit 1.8 sources |

Research caveat: `docs/research/LITERATURE.md` lists ALNS/LNS as heavily studied ("do NOT propose" as a novelty). Treat this as an engineering improvement of the solver; any claim that it improves results needs a controlled comparison.

## Requirements (draft, confirm at intake)

| ID | Requirement |
|---|---|
| AL-R1 | Adaptive operator weights following Ropke & Pisinger (2006): per-operator scores σ1 (new best), σ2 (better than current), σ3 (accepted but worse); weights updated per segment with reaction factor r. Parameters configurable. |
| AL-R2 | Adaptive mode is opt-in; the static mode stays available unchanged so existing baselines remain reproducible. |
| AL-R3 | With a fixed seed and threads = 1, a run is reproducible. |
| AL-R4 | Optionally record the weight trajectory per segment for analysis (no PII, no customer coordinates in logs; AGENTS.md §15). |
| AL-R5 | Evaluate per `docs/research/EXPERIMENT_PROTOCOL.md`: static vs adaptive on the same instances, iteration budget and runtime cap, multiple seeds; report served/unserved orders, delivered demand, feasibility, distance, independently evaluated emissions and runtime (AGENTS.md §9). |

## Exclusions

- The jsprit version upgrade itself (JSPRIT-UPG-001).
- Changes to the objective function, emission model or acceptance criterion (unless decided at design).

## Acceptance (draft)

- Existing Engine tests pass unchanged; new tests cover weight updates and the opt-in switch.
- A recorded static vs adaptive comparison with the metrics of AL-R5.
