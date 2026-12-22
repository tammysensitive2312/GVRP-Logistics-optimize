# SCALE-50K-001 — Engine solves 50 000-order jobs, solution quality unchanged or better

## Source

User, Claude Code session 2026-12-20 (Vietnamese, quoted):

> "bây giờ, tôi muốn engine phải giải được bài toán với 50k orders trong thời gian chấp nhận được, chất lượng
> nghiệm không đổi hoặc tốt hơn. Bạn làm được thì báo với tôi"

Answers to clarifying questions, same session:

- Time budget: "có thể trên 2 giờ, bạn chạy thử nghiệm nếu hợp lý thì tôi chấp nhận" (may exceed 2 h; the user
  judges reasonableness from the measured runs).
- Order ceiling: "Cho nâng lên 50.000" — raise `gvrp.limits.max-orders` (Engine) and the matching Entry import
  ceiling to 50 000, once measurements show memory and time suffice.
- Quality proof: "So ở quy mô cả hai chạy được" — compare current vs new engine on the same instances at sizes both
  can run (e.g. N = 2k, 5k, 10k, several seeds, same independent cost/CO2 model), then run 50k with the new engine.

Prior authorization in the same session: "tôi giao quyền điều khiển cho bạn, làm sao để chạy được bài toán lớn, cải
thiện performance, quyền điều khiển agy giờ nằm dưới sự điều khiển của bạn".

## Goal

One optimization job with 50 000 orders completes end to end in the Engine (matrix, solve, result extraction,
leg geometry) on the user's machine class (i5-11400H, 16 GB RAM), with solution quality not worse than the current
engine on instances both can solve.

## Requirements

- S50-R1: The Engine accepts and completes a 50 000-order job (no OOM, no failure) within a runtime the user accepts
  after seeing measurements; the job-wide runtime cap still applies and still returns the best solution found.
- S50-R2: Quality not worse than the current engine on the same instances: served/unserved orders, delivered demand,
  feasibility (no sentinel edges, max distance, capacity, time windows, skills), total distance, CO2, cost, vehicles
  used, all recomputed with the same independent model (AGENTS.md §9 service parity).
- S50-R3: The distance/time matrix stays the same logical routing problem (representation optimization only, §9).
  The exact CH many-to-many matrix of MATRIX-M2M-001 is the intended matrix path.
- S50-R4: Raise `gvrp.limits.max-orders` (Engine) and the Entry ceilings tied to it to 50 000, with the rationale and
  measured memory/time recorded in `docs/security/SECURITY_CHECKLIST.md` (SEC-ENGINE-001 / SEC-LOW-001 context).
- S50-R5: Cancellation, the runtime cap, progress reporting, Pareto mode and small jobs (below cluster-first
  threshold) keep their current behaviour.
- S50-R6: Tenant isolation and logging rules unchanged (§15): no new endpoint, no coordinates or PII in logs.

## Exclusions

- Entry API end-to-end performance (DB writes, UI rendering of 50k orders) beyond the order ceiling itself.
- Changing the cluster-first policy itself (K-means, merge, vehicle quota) beyond what correctness needs.
- jsprit upgrade (JSPRIT-UPG-001) and adaptive operator weights (ALNS-001).

## Acceptance expectations

- Measured comparison table current vs new at N where both run, several seeds, with the evidence files.
- A measured 50k run (time per phase, peak memory, served orders, metrics) on synthetic data (no customer data).
- User decides whether the measured 50k runtime is acceptable.

## Open questions

- Fleet shape for the synthetic 50k instance (vehicles, types, depots) is not specified by the user; the
  experiment will use a documented synthetic generator and report the assumption.
