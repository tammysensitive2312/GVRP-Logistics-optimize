# SCALE-50K-001 — Traceability

| Requirement | Design | Documents | Planned code | Planned tests / evidence |
|---|---|---|---|---|
| REQ-001 (S50-R1) 50k completes | D1, D2, D3 | D08 README §4.3–4.4, `activity-solve-decomposed.puml` | `service/OptimizationService.java`, new `service/ClusterParallelSolver.java` (name may vary), `fillLegGeometry` | 50k bench run: per-phase time, peak heap (`GVRP_Benchmark/results/scale-50k/`) |
| REQ-002 (S50-R2) quality not worse | D1 | design.md AC-002 | same | MONOLITHIC vs CLUSTER_PARALLEL comparison, N=2k/5k ×5 seeds, N=10k as feasible |
| REQ-003 (S50-R3) exact matrix | D2 | D08 README §4.3 | `application.properties` default | MATRIX-M2M-001 evidence; unchanged-equivalence re-check |
| REQ-004 (S50-R4) ceilings 50k | D4 | D08 README §2, `activity-solve.puml`, SECURITY_CHECKLIST | `EngineLimits`, Engine/Entry properties, `OrderImportService`, `AppConstant` | existing limit tests unchanged or user-approved; new test for 50k accept / 50 001 refuse |
| REQ-005 (S50-R5) unchanged behaviours | D1.4, D1.7, D1.8 | D08 README §4.4 | `OptimizationService` | new unit tests: cancel, runtime cap, merge, empty-vehicle cluster, small job path; full suite |
| REQ-006 (S50-R6) no endpoint / no PII logs | — | — | review | review of log statements |
