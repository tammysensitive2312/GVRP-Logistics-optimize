# GVRP Research Log

This document records durable research decisions, discoveries, experiment interpretations, and changes in scientific understanding.

It is chronological.

Current project state belongs in `PROJECT_STATE.md`.

Historical technical traps belong in `KNOWN_ISSUES.md`.

---

# Entry Format

Each entry should use:

```text
## RL-YYYY-NNN — Title

Date:

Context:

Question:

Observation:

Evidence:

Interpretation:

Decision:

Impact:

Remaining Uncertainty:

Related Experiment:

Related Issue:

Related Commit:
```

---

# Rules

## 1. Record discoveries, not every action

Do not turn this document into a command history.

Record information that changes how the project should be understood.

---

## 2. Distinguish observation from interpretation

Example:

```text
Observation:
Runtime increased from X to Y.

Interpretation:
The increase may be caused by matrix construction overhead.

Decision:
Run an isolated matrix-construction experiment.
```

Do not write:

```text
Matrix construction is the cause.
```

until verified.

---

## 3. Record rejected hypotheses

A rejected hypothesis is valuable.

Example:

```text
Hypothesis:
Increasing solver iterations will always improve solution quality.

Result:
Improvement plateaued after a certain range.

Conclusion:
The hypothesis is not supported under the tested conditions.
```

---

## 4. Record methodological changes

If the experiment protocol changes, record:

- previous protocol
- new protocol
- reason
- expected impact

---

## 5. Link evidence

Where possible reference:

- benchmark ID
- test
- source file
- dataset
- paper
- Git revision

---

# Current Log

No research-log entries should be invented.

New entries should be added as experiments and investigations are actually performed.

---

## RL-2026-001 — Carbon-vs-distance Stage-0 loop and C0 status correction

Date: 2026-09-05

Context:
First real research loop on RQ "Does the current carbon-aware objective produce
lower independently evaluated CO2 than distance-only optimization under
equivalent service conditions?" Workflow: Researcher protocol → Engineer
Stage-0 (no solver runs) → Reviewer → corrected re-review. Revision ba68918
(dirty tree; one uncommitted test-only divisor fix at
GVRP_Engine_API MeasuredLawsTest.java:434).

Question:
C0 effectiveness of the carbon-aware objective; decomposed into C1 (does the
carbon term carry routing info independent of distance under homogeneous
emissionFactor?) and C2 (can the whole-objective reweighting still change
routes and evaluated CO2?).

Observation:
Stage-0 first concluded C0 CONTRADICTED from C1 collinearity alone and skipped
any solver experiment. Re-open showed this equated term-level collinearity
with objective-level non-contrast.

Evidence:
- GreenVRPCostCalculator.java:88-132 (÷1e9 dimensionally correct under
  g/km × VND/ton → VND/m; fixed/time scale by costWeight only, :119-120).
- MeasuredLawsTest full run: 25 tests, 21 pass / 4 fail; all 4 failures
  recomputed as stale expectations vs current constants (break-even (0.7,0.3)
  = 12,481.9 m not 6364; ECO swing ≈35× not >10,000×).
- ECO_FOCUSED normalization (≈9.999e-5/0.9999) collapses fixed cost
  100000→≈10 and fuel 8→≈0.0008 VND/m; break-even vehicle-opening economics
  change ~35× (12500 m → ≈360 m on reference Truck 5T), recomputed twice
  independently.
- No solver A/B run exists; live fleet e-distribution and HTTP round-trip
  remain unobserved (DB client unavailable).

Interpretation:
C1 confirmed (carbon leg ∝ distance under fleet-uniform e, no independent
ranking info). C2 mechanism confirmed arithmetically: reweighting MAY/LIKELY
produce different fleet sizes, routes, and evaluated CO2 — direction,
magnitude, and service shift unknown without running. Prior CONTRADICTED
verdict on C0 overreached (term→objective fallacy).

Decision:
C0 status corrected CONTRADICTED → NOT_VERIFIED. A small preregistered
solver experiment (COST_FOCUSED vs ECO_FOCUSED, same hashed small dataset,
same budget, ≥5 seeds, service-parity rule, common independent evaluator,
attribution into Δdistance / Δvehicle-count / Δservice + real unweighted
cost) is scientifically required before any effectiveness promotion.

Impact:
STATE-CARBON-002 keeps status NOT_VERIFIED with an added limitation guarding
against the term/objective conflation. No emission-reduction claim promoted.

Remaining Uncertainty:
Live e-distribution; HTTP round-trip survival; unassigned-penalty scaling
across arms; stale break-even table and docstring example still unrepaired
in-tree.

Related Issue: KI-008, KI-009

Related Commit: ba68918 (dirty)

---

## RL-2026-002 — Experiment-governance reproducibility gap: missing command invocation

Date: 2026-09-06

Context:
Small end-to-end verification of experiment governance. Question: can an
accepted artifact be reproduced unambiguously from schema + validator +
protocol? Workflow: Researcher definition -> Engineer verification on
EXP-2026-999 -> Reviewer independent re-verification -> Orchestrator fix.

Question:
Does the current schema + validator enforce the minimum provenance needed
to re-execute an accepted experiment without guessing?

Observation:
EXP-2026-999 (synthetic, PLANNED) passes every promote-check gate except
execution_status. Configs are trivial ({"name":...}), raw/result.json is
{"runtime":1.23} with matching SHA-256, no command recorded anywhere.
Schema has no command/procedure slot (additionalProperties:false) and the
validator has no command check. A temp copy with execution_status flipped
to COMPLETED reaches PROMOTION: ALLOWED; a temp copy adding a procedure
block is rejected as an additional property.

Evidence:
- experiments/schema/experiment.schema.json: no command field; validate
  rejects added procedure before fix.
- tools/experiment_validator.py: validate_config/validate_raw_artifacts
  check existence only; validate_dataset_hash passes format-only when
  path missing; run_promote_check has no procedure gate before fix.
- Validator runs: validate exit 0 VALID; promote-check exit 1 DENIED
  (sole FAIL execution_status=PLANNED); temp COMPLETED copy exit 0
  ALLOWED (Reviewer, production untouched).
- SHA-256 of raw/result.json F9F9...29F matches metadata.

Interpretation:
One record maps to two materially different procedures (manual echo vs
solver run) with no field to disambiguate. Protocol Section 33 mentions
command for exploratory records but Section 6 + schema omit/forbid it
for promotable records. Severity MAJOR per Reviewer (promotion-gate
hole, synthetic demonstration, needs ACCEPTED review to exploit).

Decision:
Minimal governance fix applied (no solver change): optional top-level
procedure {commands[]: {command, produces[], arm?, working_dir?}} in
experiment schema; validate_procedure() covering every artifacts.raw
entry, enforced only in promote-check; protocol note added. Post-fix:
validate EXP-2026-999 still VALID; promote-check now FAILs on missing
procedure too; temp COMPLETED+procedure copy reaches ALLOWED. Nothing
promoted to PROJECT_STATE.md.

Impact:
Future COMPLETED records without invocation cannot reach promotion.
EXP-2026-999 remains PLANNED and unpromoted.

Remaining Uncertainty:
Free-text command strings can still record placeholders; working_dir/env
capture stays lightweight; effective-config content, dirty-diff capture,
and solver/env/seed strictness remain optional. Follow-ups deferred.

Related Experiment: EXP-2026-999 (synthetic fixture, not scientific)

Related Commit: working tree (dirty, governance files untracked)

---

## RL-2026-003 — Literature-first GVRP gap investigation (search 2026-09-05)

Date: 2026-09-06

Context:
Literature-first investigation (no brainstorming first). Workflow: Orchestrator
Stage-1 context -> Researcher protocol + corpus + landscape + gaps + triangulation ->
Reviewer adversarial re-verification (OpenAlex/publisher/arXiv + own falsification
searches F1-F4) -> Orchestrator fit + logging. No production code changed. Corpus and
verdicts recorded in docs/research/LITERATURE.md (created this entry; previously absent).

Question:
Which GVRP research gaps are scientifically defensible AND feasible for this project
(GraphHopper + jsprit, vn_n1000/vn_n5000 + vn6183)?

Observation:
Corpus: 8 surveys + 20 primaries/context (DOIs + levels recorded; 2 full-text excerpts:
Turkensteen 2017, Koc 2014; rest abstract/metadata). Four broad gap framings were
killed or narrowed by targeted falsification (Liu ALNS-1000 + XL-CVRP + SVRPBench kill
"no large green"; Koc/E-HFFVRP/hybrid-fleet kill "hetero unstudied"; Franceschetti/Liu
kill "no TD green"; Demir2011/Turkensteen/CIRRELT kill "no model comparison").
Reviewer downgrades: GAP-5 broadly near-contradicted (PLOS 2026 sensitivity; Tehran
MOSVRP 2025); GAP-4 reclassified as protocol, not gap.

Evidence:
- LITERATURE.md: full citation table with DOI + inspection level + verdicts.
- Reviewer citation re-verification: Asghari, Bektas&Laporte, Koc, Raeesi via OpenAlex;
  Turkensteen via RePEc/ScienceDirect/Semantic Scholar; Schneider via publisher;
  Liu BCP multi-source; SVRPBench verified with non-green caveat; Shahin2025 partial
  (future-dated volume).
- Falsification: F1 Wang2025/Li2018 hetero (narrow GAP-1); F2 VN e-moto routing no OR
  hit (strengthen GAP-3); F3 Pareto sensitivity hits (narrow GAP-5); F4 real-network
  PRP cases (narrow GAP-2).

Interpretation:
Strongest: GAP-3 motorcycle-specific VN last-mile (SUPPORTED_GAP, MODERATE).
Plausible conjunctions: GAP-1 VN-calibrated hetero factors; GAP-2 large-scale real-matrix
green + hetero (both PLAUSIBLE, LIMITED-MODERATE). GAP-4 is hygiene, not novelty
(STRONG prescription, NONE novelty). GAP-5 only as in-house experiment gated on GAP-1+GAP-4.

Decision:
Top-3 directions: (1) VN-calibrated hetero emission factors + evaluator/parity protocol;
(2) motorcycle-specific VN last-mile optimisation; (3) large-scale real-matrix green
routing conditioned on (1). Primary RQ + hypotheses + minimum experiment recorded in
the final report; pre-registration required before runs. Open items: source-trace
16-factor + UNASSIGNED premises; VN-language pass; truck->moto energy boundary; CMEM
reconciliation.

Impact:
No PROJECT_STATE.md promotion (reviewer-forbidden as verified fact). LITERATURE.md
created as triangulation record; this log entry preserves the decision trail.

Remaining Uncertainty:
Single-round searches; VN-language sources unsearched; paywalled full texts mostly
abstract-judged; 2025-2026 items evolving; internal prior-work overlap not fully excluded.

Related Commit: working tree (governance/docs untracked)

---

## RL-2026-004 — GAP-3 hostile falsification loop (2026-09-06)

Date: 2026-09-06

Context:
Re-open of GAP-3 only, with intent to falsify (not confirm). Researcher ran expanded
Vietnamese + SE-Asian terminology searches (8 websearch queries incl. Vietnamese, OpenAlex
recall query count 556 with top-10 triaged) and bucketed every hit as
ROUTING_OPTIMIZATION vs FLEET_SELECTION/MCDM vs POLICY/DESCRIPTIVE vs GENERIC_VRP_VN.
Reviewer independently re-verified the two load-bearing narrowers via OpenAlex DOI lookup
+ DOI-resolution search (no direct MDPI PDF parse or KCI page fetch achieved).

Question:
Should GAP-3 ("motorcycle-specific Vietnamese last-mile green routing is underexplored")
remain as-stated, be upgraded, narrowed, or rejected?

Observation:
Two peer-reviewed nearest neighbours surfaced. N1: Lee et al. 2020, Sustainability
12:1077, doi:10.3390/su12031077 — VN-framed moto-inclusive VRP-EL, cost/distance objective,
ex-post carbon estimation (0.343 truck / 0.044405 moto kgCO2/km per excerpts), existence +
moto/VN + ex-post-only treatment corroborated by Reviewer (instance/scale details NOT
re-verified). N2: Dao & Cho 2025, JKMS 28(1):46-57, doi:10.9717/kmms.2025.28.1.046 —
moto-specific MDVRPTW for HCMC, distance/cost objectives, no green content in
abstract/keywords (full text unchecked; KCI-indexing unverified). No strict bucket-(a)
killer found (moto-specific energy/emission model + explicit emission objective + VN
instances). Supporting context: AhaMove industrial moto VRP without green content (grey);
Rhouzali 2024 IJETT moto-inclusive green VRP non-VN tiny instances (anti-drift guard);
ITDP context reports (no routing); NEU student proposal (grey intent only).

Evidence:
- Researcher query/bucket table (Q1-Q8, O1; failed O2 alias call reported).
- Reviewer OpenAlex DOI verifications: N1 W3003750123, N2 W4407182630; verdict NARROW, MODERATE.
- Flagged confounder (untriaged): "A Practical Green Vehicle Routing Solution — A Case
  in HCMC" (IEOM Rome 2021, CMEM-based, truck framing).

Interpretation:
Original wording is loose enough that N1 fairly counts against it (peer-reviewed,
VN-framed, moto-inclusive, "sustainable" + quantified carbon numbers). N2 kills any
"no moto-VRP for Vietnam" reading but leaves the green leg intact. Excluding N1 on
"emission term must influence route selection" is principled (reporting vs optimisation).
KEEP-as-stated indefensible; REJECT overstates (no bucket-(a) killer). Correct: NARROW
to the (a)+(b)+(c) conjunction with "located" discipline.

Decision:
GAP-3 narrowed in LITERATURE.md to the amended conjunction wording with DOI pair,
"located as of 2026-09-06" qualifier, and per-item limits. Strength stays MODERATE
(conjunction only). No PROJECT_STATE.md change. Other gaps untouched in this loop.

Impact:
GAP-3 remains the strongest project direction but now with explicit exclusions (N1, N2,
industrial deployments, non-VN moto-green, non-green e-moto routing) that any future
thesis/design must cite to avoid overclaim.

Remaining Uncertainty:
N2 full text unchecked (green-absence unproven); N1 direct PDF equation-level check
outstanding; VN login-walled repositories, VJOL, RAISD-beyond-P16, citation-chasing
N1/N2, and the IEOM-2021 HCMC item untriaged; single-round searches; 2026 items evolving.

Related Issue: none (no code changed)

Related Commit: working tree (docs untracked)

---

## RL-2026-005 — Hetero emission-factor sufficiency refuted (necessary, not sufficient)

Date: 2026-09-08

Context:
Claim "heterogeneous vehicle emission factors are sufficient to make
carbon-aware routing scientifically distinct from distance-only routing."
Workflow MIXED (MATHEMATICAL primary + IMPLEMENTATION); no solver run
(sufficiency refuted analytically); Reviewer gate passed; Challenger Gate
assessed and not triggered (qualifying/negative result, direct source +
arithmetic evidence, no positive-claim promotion). No production code
modified. Inspected tree be5d752 + dirty (requested pin ba68918 was stale).

Question:
Is hetero e_k sufficient alone for scientific distinctness, and what else
conditions the conclusion?

Observation:
Necessity confirmed: CO2_total = Σ_k(e_k/1000)·D_k carries
assignment-dependent info only if e_k varies. Sufficiency fails on four
independent defeaters: (a) assignment freedom (finite fleet, capacity/time/
max-distance/skill constraints may force identical assignment); (b) magnitude
is weight-dependent — raw carbon Δ ≈0.0345 VND/m (e=280 vs 50) vs fuel-scale
differentials, tie-break-scale at BALANCED but dominant at ECO weights, so no
unconditional "negligible" reading; (c) fixed/time-collapse confound
(ECO weights devalue fixed/time ~10,000× while carbon is amplified —
attribution to carbon alone is confounded); (d) skills orthogonal to e
(HEAD skill plumbing: OptimizationService.java:536,593-613;
EngineVehicleTypeDTO carries emissionFactor + skills — corrects the stale
ba68918 hardcoded-STANDARD citation used in the orchestrator analysis).

Evidence:
- GreenVRPCostCalculator.java:110,116,119-120,143-153; AppConstant.java:14
  (Engine CARBON_PRICE_PER_TON=150000); ObjectivePreset.java:20-38;
  OptimizationConfig.java:36-40; OptimizationService.java:460-473,536,625-668.
- EXPERIMENT_PROTOCOL.md §§10-12 (parity + common per-type evaluator rule).

Interpretation:
Original sufficiency claim REJECTED (NOT_SUPPORTED). Narrow necessity
subclaim SUPPORTED (static + derivation). No solver experiment required to
settle sufficiency; one IS required for any future positive
"hetero e reduces evaluated emissions by X" claim (preregistered
baseline/treatment, parity, common per-type evaluator, budget, seeds).

Decision:
Do not promote sufficiency in any form. Narrow necessity wording eligible
only with revision/weight/price/fleet conditions attached (see review
record); no PROJECT_STATE.md status changed by this loop.

Impact:
Guards the project against the "hetero fleet ⇒ green routing works"
shortcut; scopes the future hetero-fleet experiment design (must control
fixed/time-collapse confound and verify dispatched mix + assignment freedom).

Remaining Uncertainty:
Live fleet e_k/costPerKm distributions; runtime re-ranking unobserved;
load/speed dependence absent from model (assignment-mix only).

Related Issue: KI-008, KI-009

Related Commit: be5d752 + dirty (docs only changed by this loop)
## 2026-10-13 � VQ-001 execution path traced and promoted (narrow)

Question: VQ-001 � what is the active Engine optimization execution path?
Method: graph call tracing (optimizeAsync outbound, 87 callees) + direct source reads + whole-repo dead-code grep.
Result: full Entry-to-callback chain recorded; Pareto branch always dense; BLOCK iff N>=1000 and C>1; provider graphHoperDistanceProvider; BatchGraphHopperMatrixProvider unwired/dead (no callers, no bean, no tests).
Review: independent reviewer ACCEPTED_WITH_LIMITATIONS (SUPPORTED_BY_STATIC_TRACE); 5 narrowing corrections applied (full URIs, Pareto-dense, Impl-scope dead code, SolutionConverter/ResultSpool hops).
Promoted: STATE-ARCH-003 and STATE-SOLVER-001 to PARTIALLY_VERIFIED (STRONG, static scope) at master@045a13a. No effectiveness/scientific claim promoted.
Next: VQ-005 emission-parameter propagation; optional runtime smoke to lift toward VERIFIED_AT_RUNTIME.

## 2026-10-13 � VQ-005 emission propagation traced; carbon-price contradiction found

Question: VQ-005 � do emission API params reach the engine solver cost?
Method: hop-by-hop static trace Entry DTOs/wire/engine cost fold + independent review + MeasuredLawsTest execution.
Result: YES for plumbing � emissionFactor and (costWeight, co2Weight) both reach buildGreenVehicleType; carbon price is engine-local (150000.0/ton, no API knob). Goal mapping and null-default nuances recorded.
Review: ACCEPTED_WITH_LIMITATIONS (SUPPORTED_BY_STATIC_TRACE); corrections applied (null-goal default, Entry/engine default inconsistency).
Contradiction (test-executed, blocks nothing yet decides nothing): MeasuredLawsTest 25 run / 4 failures pin price 100000 + break-even tables vs current 150000; production logs imply ~100000. Recorded as KI-030 (OPEN, STRONG). Null-emissionFactor NPE path recorded as KI-031 (SUSPECTED). Neither fixed here � price is a business decision.
Promoted: STATE-CARBON-001 to PARTIALLY_VERIFIED (STRONG, static plumbing scope) at 0ca992f.
Next: VQ-003/VQ-004 carbon equation + independence experiment (needs the KI-030 price decision first, or explicitly under current 150000).

## 2026-10-13 � KI-030 resolved: carbon price decided 150000 VND/ton, pinned laws re-baselined

Decision (user): correct price is 150000/ton; NPE fix deferred (KI-031 stays SUSPECTED).
Change (one deliberate change, not silent edits): break-even pins 12482/12458/359.7 + swing threshold >10 (was 6364/3846/0.556 + >10000); historical-log price assertion pinned to old-era 100000 VND/kg with era comment (logs not edited); constant pin to 150000 with update procedure in message.
Docs synced: CLAUDE.md table + asymmetry note + price note; ENGINE_V1_TO_V2.md symbol row + worked example + e=12.3 variant (3781 m, 3.3x); RUNBOOK.md row; OBJECTIVE_FUNCTION.md audit paragraph.
Notable consequence: ECO break-even moved 0.56 m -> 359.7 m, so the 1-order-per-vehicle degeneracy is gone at current price; the weight-asymmetry defect itself remains in code.
Verify: MeasuredLawsTest 25/25 green. KI-030 -> FIXED (STRONG).

## 2026-10-14 � VQ-003 carbon equation locked; live e values read via dbhub

Question: VQ-003 � exact active carbon equation + effective values.
Method: source trace (equation) + read-only dbhub queries (values) + independent review.
Result: equation confirmed line-by-line (co2/m = e*150000/1e9; fuel/m=costPerKm/1000; time/fixed x cw only; report kg = distKm*e/1000). Live: 9/10 branches uniform 12.3; Branch Huge 1 mixes 350/190/105/0 across 3000 vehicles; zero NULL features. Artifact: docs/research/observations/VQ-003-live-reads-2026-10-14.md.
Review: ACCEPTED_WITH_LIMITATIONS (static + reported-reads). Historical correction applied: defaultFeatures()/180 genuinely existed pre-452d0c5 and correctly explains old 0.180 logs; stale references in ENGINE_V1_TO_V2.md + MeasuredLawsTest comments re-scoped in place (not deleted). Refinement: Entry parseFeatures throws on null, so end-to-end NPE needs direct engine callers.
Promoted: equation half into STATE-CARBON-001 scope (already held the formula); live values stay in log + artifact, not PROJECT_STATE (reviewer: not independently re-queried).
Next: VQ-004 independence experiment � Huge 1 heterogeneous fleet is the valid testbed; uniform-12.3 branches are the control case.
Superseded 2026-12-14: the user confirmed 12.3 is dummy data on every branch; the uniform-12.3 control case is withdrawn (see the 2026-12-14 Step 0 entry).

## 2026-11-04 - Independent route-set evaluator designed (not implemented)

Question: how can baseline and treatment route sets be scored by one evaluator that does not share the solver's calculation code (STATE-CARBON-003, STATE-SERVICE-001)?
Method: read SolutionMetricsCalculator, RouteEvaluationService, GreenVRPCostCalculator, OBJECTIVE_FUNCTION.md, EXPERIMENT_PROTOCOL §11, results/schema.csv.
Result: design at GVRP_Benchmark/evaluator/DESIGN.md - Python stdlib evaluator, shared input data only, explicit units, no silent defaults, feasibility checks, versioned emission models (EM0 parity, EM1 load-linear as HYPOTHESIS), service-parity-gated comparison, self-verification plan.
Observed (static): current reporting path silently returns 0 m for a leg whose matrix index is -1 and falls back to 200 g/km for a null emission factor; both are things the evaluator must flag, not reproduce.
Open decisions for the user: D1 time-cost definition, D2 time-window mode, D3 EV boundary, D4 parity tolerance.
Promoted: nothing.
Next: user decisions D1-D4, then phase E1.

## 2026-11-05 - Evaluator phase E1 implemented

Decision (user): accepted evaluator defaults E-D1..E-D4 ("Dùng mặc định").
Change: GVRP_Benchmark/evaluator/gvrp_eval 0.1.0 - loader with unit validation, integer-second schedule simulation, checks 4.1-4.6, EM0-distance-v1, evaluate CLI with JSON/CSV output, discrepancy against producer-reported metrics. Python stdlib; tests run in CI tools job.
Verify: 22 unittest cases pass locally (hand-computed fixture, violation cases, input rejection, metamorphic). Not yet run on any real Engine solution.
Engine facts used (static): FleetSize.FINITE (one route per vehicle); shift start 08:00, end = start + maxDuration.
Promoted: nothing. STATE-CARBON-003 / STATE-SERVICE-001 stay NOT_VERIFIED until E3 plus review.
Next: E2 - Engine-callback / Entry-DB adapters (confirm distanceToNext/timeToNext units first), leg sanity checks.

## 2026-11-05 - Evaluator phase E2: adapters and cross-check against stored Engine solutions

Change: gvrp_eval adapters (Entry DB export via sql/export_solution.sql, Engine callback), leg sanity checks (great-circle bound, zero legs, speed), input-drift detection.
Verify: 34 unittest cases pass. Solutions 71, 72, 75 re-scored: distance, CO2, duration and service reproduced within stored rounding; all feasible; cost reproduced for 71 and 75.
Finding: solution 72 cost differs 10.14 % - attributed (HYPOTHESIS, strong support) to vehicle type 9004 edited after the job; recorded as KI-033 (jobs store input ids only). Side finding KI-032 (route_stops.service_time holds wait time).
Units verified: callback leg values are metres/seconds from the solve matrix (mean speed 50.1 km/h = GraphHopper cap).
Artifact: docs/research/observations/EVAL-E2-engine-cross-check-2026-11-05.md.
Promoted: nothing (PARTIALLY_VERIFIED, LIMITED evidence at most; review pending).
Next: E3 - compare command with service-parity gate; experiments must freeze bundles right after each solve.

## 2026-11-09 - Evaluator phase E3: parity-gated compare; first goal comparison on stored runs

Change: gvrp_eval compare (service-parity gate across all runs, mean/sd, descriptive Welch t, abatement cost VND/kg); instance hash now covers bundle content without meta.
Verify: 43 unittest cases pass. Stored branch-1000 runs compared (n=1 per goal, seed 42): same-seed COST runs 53/55 identical; on a mixed fleet the CO2 goal cut CO2 23.5 % with +28.9 % distance and +4 vehicles (assignment effect, not only distance); abatement cost 147k-405k VND/kg, ~1,000-2,700x the configured 150 VND/kg carbon price.
Artifact: docs/research/observations/EVAL-E3-goal-comparison-2026-11-09.md.
Limits: n=1, costs re-scored on master data edited after the jobs (KI-033), no distance-only baseline.
Promoted: nothing.
Next: E4 (Solomon anchor) or a preregistered multi-seed goal experiment with frozen bundles.

## 2026-11-10 - Evaluator phase E4 (part): Solomon-format adapter, planar coordinates

Change: instance bundles now declare params.coordinates (wgs84|planar, required); gvrp_eval.solomon parses the classic VRPTW text format and 'Route k : ...' solutions (untruncated Euclidean legs, time = distance, depot due date = shift end); convert --from solomon.
Verify: 54 unittest cases pass, including a hand-computed toy instance (distance, schedule, lateness, capacity, depot due date).
Not done: anchor against published best-known solutions - no Solomon files in the repository; downloading them needs the user's approval. Until then the claim "the evaluator reproduces published distances" is NOT_VERIFIED.
Promoted: nothing.

## 2026-11-10 - Evaluator phase E4: Solomon anchor passed

Data: 56 Solomon instances and best-known solutions from CVRPLIB (GVRP_Benchmark/datasets/solomon, SOURCE.md, SHA256SUMS); sintef.no not reachable by an automated client.
Change: solomon adapter takes a distance convention (exact | trunc1); route sets may declare leg truncation; tests/test_solomon_anchor.py.
Result: under CVRPLIB's convention (legs truncated to one decimal) all 56 published solutions are feasible, serve 100/100 and total exactly the published cost. Under untruncated distances all are longer (1.64-5.19 units) and 8 break one time window by < 0.5 units - expected, not an evaluator error.
Verify: 60 unittest cases pass.
Artifact: docs/research/observations/EVAL-E4-solomon-anchor-2026-11-10.md.
Status: evaluator time-window/capacity/distance logic VERIFIED against an external reference for the VRPTW scope; cost, emission, skill and road-leg paths are outside that scope. Not promoted to PROJECT_STATE (review pending).

## 2026-12-14 — Step 0 locked: M1 load-dependent emission parameter provenance & Branch 1 exclusion

Context: Preparation for rewriting the core objective (`C_money + λ · P · E`) and adding a load-linear emission model (`M1` / `EM1-load-linear-v1`) prior to Step 1 implementation. No code or tests modified.

Evidence & Verification:
- UK Government GHG Conversion Factors for Company Reporting 2025, flat file version 1 (`ghg-conversion-factors-2025-flat-format.xlsx`, `gov.uk`, `Scope 1 · Delivery vehicles · HGV (all diesel)`, `kg CO2e/km`): `VERIFIED` — user verified directly against the official xlsx v1 file on `2026-12-14`; `agy` only recomputed the full/empty ratios and $\delta$ values around 50% laden (`Rigid >3.5-7.5t`: `0.46138/0.50103/0.54068`, `δ=0.0791`; `Rigid >7.5-17t`: `0.55061/0.62832/0.70603`, `δ=0.1237`; `All rigids`: `0.67912/0.80803/0.93695`, `δ=0.1595`; `Articulated >3.5-33t`: `0.62775/0.78163/0.93552`, `δ=0.1969`; `Articulated >33t`: `0.64734/0.85827/1.06921`, `δ=0.2458`). This corrected an earlier `search_web` summary error for `Rigid >3.5-7.5t` (`0.54680/0.58758/0.62837`) and an incorrect rigid-class mapping for `SEMI_TRUCK`.
- Xiao et al. (2012, `doi:10.1016/j.cor.2011.08.013`, Crossref verified) `3/2` ratio, CMEM steady-speed checks (`doi:10.1016/j.trb.2011.02.004`, `doi:10.1016/j.trb.2014.09.008`), and EMEP/EEA COPERT 50%-load baseline remain `PARTIALLY_VERIFIED` (original PDFs/guidebook not inspected).
- `gvrp_db` read-only inspection (`gvrp-dbhub`, 2026-12-14): all 6 `vehicle_types` rows have `vehicle_features.category = null`, and no `SEMI_TRUCK` rows exist; `M1` parameters must therefore be specified explicitly per vehicle type / bundle rather than inferred silently from `category`.

Decisions (supervisor Claude, delegated by the user, 2026-12-14; 12.3 scope confirmed by the user):
1. Petrol motorcycle (`id=9005`): `δ = 0` in the primary scenario (sourced parameters only); `δ = 0.10` (`HYPOTHESIS`) restricted to sensitivity analysis; any conclusion dependent on motorcycle `δ` must explicitly note this caveat.
2. Ford Transit van (`id=9006`): `δ = 0.067` (midpoint of `[0.054, 0.079]`, labeled `PARTIALLY_VERIFIED / EXTRAPOLATION`), with mandatory sensitivity runs at both `0.054` and `0.079`.
3. 5-tonne truck (`id=9003`): `δ = 0.124` (exact DESNZ 2025 v1 source `δ = 0.1237` recorded in `LITERATURE.md` §5).
4. Electric motorcycle (`id=9004`): `δ = 0` (`VERIFIED`, tank-to-wheel `E-D3`).
5. `SEMI_TRUCK`: mapped to DESNZ 2025 Articulated rows (`δ = 0.197` for `>3.5-33t`, `δ = 0.246` for `>33t`); the `capacity ≤ 20,000 kg ↔ GVW ≤ 33t` threshold is labeled `EXTRAPOLATION` (assumed 13–15 t curb weight); not used in experiments (absent from DB).
6. `emission_factor = 12.3` is user-created dummy data on every branch that has carried it (today Branch 1, `vehicle_types.id = 1`; on 2026-10-14 nine of ten branches): all such vehicle types/branches are excluded from all experiments, and the uniform-12.3 VQ-004 control case proposed on 2026-10-14 is withdrawn (mirrored in `docs/research/EXPERIMENT_PROTOCOL.md` §9.1).

Promoted: Recorded in `docs/research/LITERATURE.md` §5. No `PROJECT_STATE.md` status changed.
Next: before Step 1, present per-test `MeasuredLawsTest.java` proposals (`AGENTS.md` §14) for individual user approval. (Diff reviewed by the supervisor and the 12.3 exclusion mirrored in `EXPERIMENT_PROTOCOL.md` §9.1 on 2026-12-14.)

## 2026-12-15 - EXP-LOAD-EMISSION: M1 vs M0 benchmark on 56 Solomon instances (1,640 runs)

Context: Phase 3 independent re-evaluation and statistical analysis of supervisor-executed `LoadEmissionExperiment` runs (`e1`, `e1s`, `e2`; 2,000 iterations, seeds 1..5, threads 1, `xe tai 5 tan` id=9003, `e_ref=350 g/km`, `P=150,000 VND/t`) using `gvrp_eval` (`EM1-load-linear-v1`).
Question: Does `M1` reduce independently evaluated `EM1` CO2 vs `M0` at 100% service parity, how does it scale with `delta`, and what money-CO2 trade-off arises in `E2` (`c_km=5000 VND/km`, `lambda in {1..1000}`)?
Observation:
- Verification (`VERIFIED`): all 1,640 route sets are feasible with 100/100 served orders and 0 loud warnings; Java CSV vs `gvrp_eval` max relative diff is `2.184e-12` (`<< 1e-6`). E0 anchor: `C101` matches exact published distance `828.9369` (`10` routes) on all 5 seeds; `RC101` best-of-5 is `1648.8139` (`17` routes, `+1.56%` vs `exact`-evaluated published `1623.5571`, `15` routes).
- E1 (`delta=0.124`, 56 instances): instance-mean `dCO2 = -0.644%` (95% t-CI `[-0.994%, -0.294%]`, `35/11/10` better/worse/equal, sign `p=0.00053559`); best-of-5-seeds `dCO2 = -0.355%` (`[-0.627%, -0.082%]`, `p=0.0014505`); pure load-intensity `d(CO2/km) = -0.322%` (`40/6/10`, `p=3.1e-07`). Gains concentrate in 2-series (`R2 -1.352%`, `RC2 -0.887%`, `C2 -1.222%`) vs tight-TW 1-series (`C1 -0.150%`, `R1 -0.248%`, `RC1 +0.001%`).
- Sensitivity (`12` instances, `delta in {0.067, 0.124, 0.197, 0.246}`): total `dCO2` moves `-0.415% -> -0.356% -> -0.654% -> -0.859%`, while pure `dLoadIntensity` scales monotonically `-0.044% -> -0.182% -> -0.403% -> -0.672%`.
- E2 (`lambda=1..1000`): aggregate `M1` vs `M0` stays `win_win_both_lower` at every lambda (`dCO2 -0.084%` to `-0.475%`, `dMoney -0.108%` to `-0.475%`), with only `0`–`1/12` instance means (`0`–`3/60` runs) in the CO2-down/money-up trade-off quadrant. At `lambda=1`, carbon spread is only `0.26%` of `c_km`; `dLoadIntensity` shifts from `+0.047%` (`lambda=1`) to `-0.088%` (`lambda=1000`, `p=0.00781`).
Interpretation: True load-reordering CO2 reduction at `delta=0.124` is verified but small (`< 1%`) because `delta=0.124` is modest and tight time windows constrain stop permutations. Part of the 2-series distance improvement (`-0.321%` mean, shrinking to `-0.018%` best-of-5) stems from 2,000-iteration convergence noise amplified by `jsprit`'s `maxCosts`-in-metres noise scaling (`Jsprit.java:440-462,495-500`) against VND costs (`0.0525 VND/m` in E1 vs `5.05-57.5 VND/m` in E2).
Artifact: `docs/research/observations/EXP-LOAD-EMISSION-2026-12-15.md`, `GVRP_Benchmark/results/load-emission-2026-12-15/`.
Promoted: nothing to `PROJECT_STATE.md` / `KNOWN_ISSUES.md` directly (proposals prepared in Phase 3 handoff).

## 2026-12-15 - Supervisor review of EXP-LOAD-EMISSION and long-search check

Context: supervisor (Claude) review of Phases 1-3 implemented by agy under delegated authority.
Checks performed by the supervisor: independent Python re-derivation of the O(1) insertion delta
(2,000 random routes, max relative error 5.5e-16); full Engine suite re-run outside the agy sandbox
(202 run, 0 failures; baseline 193, 0 failures); evaluator suite (66 OK); review of every diff.
Fix applied by the supervisor: the runner's unassigned-job penalty is now priced in VND at the
highest per-metre cost of the arm (was metres only, which made dropping an order cheaper than a
~30 km detour at lambda 1000; no run had used the old rule).
New evidence: E1 re-run on all 27 Solomon 2-series instances with 10,000 iterations (270 route sets,
all re-evaluated by gvrp_eval, parity 2.2e-12). The 2,000-iteration totals were inflated by M0
search noise: on the same instances dCO2 moves from -1.18 % to -0.42 % (95 % CI -0.65 to -0.20 %)
and the distance gap from -0.87 % to -0.13 %, while CO2 per km stays at -0.30 % (95 % CI -0.38 to
-0.21 %, sign p 1.2e-9). C2 arms become identical. See EXP-LOAD-EMISSION section 6a.
Promoted: STATE-CARBON-004 (VERIFIED, MODERATE, Solomon scope); STATE-CARBON-003 to
PARTIALLY_VERIFIED (offline bundles); KI-036 opened (jsprit noise in metres vs VND costs).
Next: road-network (vn instances) and heterogeneous-fleet runs; decide whether to set
MAX_TRANSPORT_COSTS in cost units together with the KI-034 fix.

## 2026-12-15 - Phase 4A: live-path M1 load-aware CO2 metrics in GVRP_Engine_API

Context: Phase 4A implementation under supervisor delegation (no Entry API or DB changes).
Change: Added additive fields to SolutionMetrics (emissionModel, totalCo2KgLoadAware, co2CostVndLoadAware) while keeping totalCo2Kg and co2CostVnd unchanged at M0 byte-for-byte. Added floating-point arc-form routeGramsArcForm(double[], double[]) in LoadDependentEmission, shared M1 parameter resolution (isM1Active, resolveDelta, forScaledCapacity, forRawCapacity) in LoadDependentEmissionWiring, and 4-arg SolutionMetricsCalculator.calculate(..., config) wired from both OptimizationService single-objective and Pareto loops (3-arg signature kept for M0 compatibility; one extra aggregate M1 log line added without order/customer data).
Entry API finding (VERIFIED statically): SolutionConverter builds the callback map without the new fields; GVRP_Entry_API WebConfig.objectMapper() constructs new ObjectMapper() directly (default FAIL_ON_UNKNOWN_PROPERTIES=true) and EngineCallbackRequest.* DTOs do not annotate @JsonIgnoreProperties(ignoreUnknown=true), so unknown callback JSON keys would be rejected. Keeping SolutionConverter unchanged preserves callback compatibility.
Verify: LoadAwareMetricsTest (6), LoadDependentEmissionTest (3), LoadEmissionProductionWiringTest (2), LoadEmissionSolverIntegrationTest (4), SolutionMetricsCalculatorTest (1) -> 16 run, 0 failures, 0 errors, 0 skipped; MeasuredLawsTest -> 25 run, 0 failures, 0 errors, 0 skipped.
Artifact: docs/research/observations/OBJ-003-load-dependent-emission-core-2026-12-15.md (Section 7).
Promoted: nothing to PROJECT_STATE.md or KNOWN_ISSUES.md (wording proposed in Phase 4A handoff).

## 2026-12-15 - Phase 4B: standalone OR-Tools baseline and exact M1 runner (smoke-tested)

Context: Phase 4B implementation (agy under Claude supervision) to provide an independent solver
baseline (ORT_M0, distance-only) and an independent exact M1 implementation via the OBJ-003
q*A identity using Google OR-Tools (com.google.ortools:ortools-java:9.12.4544) in a new standalone
Maven project GVRP_Benchmark/ortools-runner/ (built offline with -o; GVRP_Engine_API untouched).
Question: Can OR-Tools Routing express M1 exactly via RoutingDimension.setCumulVarSoftUpperBound
on a zero-slack Distance dimension, and do integer-scaled OR-Tools objectives match gvrp_eval
within analytical rounding bounds?
Observation:
- Diagnostic finding (VERIFIED): OR-Tools 9.12.4544 RoutingModel fails immediately (ROUTING_FAIL)
  whenever any single-arc cost exceeds Integer.MAX_VALUE (2,147,483,647; succeeds at 2,147,480,000,
  fails at 2,147,490,000), even with softUpperBound coeff=0 and GLS disabled. At S=1000 (metres)
  and K=1000 (cArc=306,600 for delta=0.124), single-arc costs reach 3.103e10 on Solomon and all 3
  ORT_M1 smoke runs returned no solution.
- Scaling adjustment (VERIFIED): Keeping S=1000 (round distance, ceil travel time for exact-double
  feasibility) and setting default K=20 (--coeff-scale-k) keeps 20*350*(1-delta) exact integer for
  all 3-decimal DESNZ deltas, caps max single-arc cost at 708,491,000 (33.0% of INT32_MAX at delta=0),
  and keeps int64 total objective ~1e10-1e12 << Long.MAX_VALUE. Both limits are enforced at runtime.
- Smoke test (VERIFIED, C101, R201, RC201; delta=0.124, time_limit_s=10, K=20, GLS): all 6 runs
  returned ROUTING_SUCCESS, 100/100 served, feasible=True in gvrp_eval, CSV-vs-eval max rel diff
  1.311e-12 (<< 1e-6), exact integer objective self-check passed, and objective-vs-eval diffs were
  well within tight rounding bounds (ORT_M0 max 0.000643 km <= 0.055000 km; ORT_M1 max 0.026091 kg
  <= 0.273524 kg). Numbers (Dist km / EM1 kg): C101 M0 828.9369 / 284.7886, M1 828.9369 / 284.7886;
  R201 M0 1160.9205 / 366.6041, M1 1180.3483 / 371.8544; RC201 M0 1290.1676 / 409.0342,
  M1 1299.0042 / 411.4911.
- Batch tooling ready: run_ortools.ps1 (all 56 Solomon instances) and ortools_compare.py
  (gvrp_eval verification, rounding bounds, paired stats, 4-way jsprit 2k/10k vs OR-Tools table,
  fig5_ortools.png/pdf).
Interpretation: The q*A soft-upper-bound formulation is solver-independent and exact in OR-Tools
once single-arc costs respect the int32 ceiling (K=20). At a tight 10 s cap on 2-series instances,
ORT_M1 trails ORT_M0 slightly on distance/CO2 (while showing lower CO2/km load intensity -0.237% on
R201 and -0.084% on RC201), reflecting GLS throughput overhead from soft cumul bounds; full 56-instance
results at longer time budget remain to be run by the supervisor.
Next: supervisor runs run_ortools.ps1 outside the sandbox on all 56 Solomon instances and runs
ortools_compare.py into GVRP_Benchmark/results/load-emission-2026-12-15/.

## 2026-12-15 - Phase 4C: Vietnam road-network M1 vs M0 pipeline (smoke-tested)

Context: Phase 4C implementation (agy under Claude supervision) to prepare coordinate-free
real-road Hanoi M1 vs M0 evaluation without DB access or customer-coordinate exposure (AGENTS.md s15).
Files added (test/benchmark scope; production code and existing tests untouched):
- RoadMatrixBuilder.java + RoadMatrixBuilderTest.java (test scope): loads cached GraphHopper car+CH
  graph (.cache/routing-graph, load-only; never imports), strips all lat/lon/lng keys, fails loudly
  with pair indices (i -> j) and no coordinates on unroutable pairs, writes distance_m, time_s, and
  matrix_provenance.
- VnRoadEmissionExperiment.java + VnRoadEmissionExperimentTest.java + GVRP_Engine_API/run_vn.ps1:
  rejects coordinate-bearing instances, maps heterogeneous fleets and shift/window/distance limits
  against OptimizationService/GreenVRPCostCalculator, reuses LoadDependentEmission and
  LoadDependentEmissionWiring, outputs gvrp_eval bundles (carrying matrices + per-type e_ref and
  delta), route sets, and results.csv with # mapping header comments.
- GVRP_Benchmark/results/load-emission-2026-12-15/vn_analyze.py: re-evaluates route sets with
  gvrp_eval, verifies leg-vs-matrix and Java-vs-Python parity (distance, EM0, EM1, money), applies
  service-parity exclusion for unserved/infeasible pairs, and outputs vn_summary.json, vn_summary.md,
  and fig6_vn.png/pdf.
Verification (VERIFIED):
- RoadMatrixBuilderTest: 2 run, 0 failures, 0 errors, 0 skipped (6 public Hanoi landmarks: 30
  off-diagonal pairs in [1845.4, 7056.1] m, mean 3530.5 m; time_s in [132, 508] s; unroutable pair
  failed loudly with indices and no coordinates; properties mtime unchanged).
- VnRoadEmissionExperimentTest: 2 run, 0 failures, 0 errors, 0 skipped.
- Regression subset (RoadMatrixBuilderTest, VnRoadEmissionExperimentTest, LoadDependentEmissionTest,
  LoadEmissionProductionWiringTest, LoadEmissionSolverIntegrationTest, LoadAwareMetricsTest,
  MeasuredLawsTest): 44 run, 0 failures, 0 errors, 0 skipped.
- 5-order synthetic Hanoi smoke test (mixed 5t-truck + 1t-van fleet, lambdas {1, 1000}, seed 1,
  200 iterations, run via run_vn.ps1 and analyzed by vn_analyze.py): 4 runs, all feasible, 5/5 served,
  0 leg-matrix mismatches, 0 loud warnings, max Java-vs-Python rel diff = (dist: 2.125e-11,
  em0: 5.315e-11, em1: 8.317e-11, money: 3.325e-13). At lambda=1 M0 and M1 matched (1 route,
  17.962 km, EM1 6.031 kg, 602,972.71 VND); at lambda=1000 M1 used 2 routes vs M0 3 routes
  (EM1 5.706 vs 5.867 kg, -2.736%; money 857,665 vs 1,122,220 VND, -23.574%).
Next: supervisor builds coordinate-free real Hanoi instances outside repo with RoadMatrixBuilder,
runs full batch via GVRP_Engine_API/run_vn.ps1, and runs vn_analyze.py.

## 2026-12-15 - Phase 4D: consolidated Phase 4 results (OR-Tools 56-instance batch, Hanoi road batch, live metrics)

Context: Phase 4D documentation under supervisor delegation (no solvers or Maven run; PROJECT_STATE.md, KNOWN_ISSUES.md, and TOM_TAT_VI.md left untouched for the supervisor).
Findings documented (VERIFIED within tested scope):
- Phase 4B OR-Tools (56 Solomon instances, delta=0.124, 60 s GLS/solve, K=20 due to int32 single-arc limit 2,147,483,647; PARALLEL_CHEAPEST_INSERTION fallback on 7 tight-window instances R101/R102/R103/R105/R106/RC101/RC105): all 224 runs feasible, 100/100 served, 0 rounding-bound violations against gvrp_eval (max rel diff 2.184e-12). Cold ORT_M1 trails ORT_M0 (+0.214% EM1 CO2, 22/21/13) due to 60 s under-convergence. Warm-started ORT_M1_WS vs ORT_M0 shows -0.366% (p=7.276e-12), but most of that is the extra 60 s of GLS (equal-budget control ORT_M0_WS vs ORT_M0 = -0.351%). Under the PRIMARY equal-budget comparison (ORT_M1_WS vs ORT_M0_WS), CO2/km drops -0.255% (p=6.68e-08) while distance rises +0.246% (p=0.000116), leaving overall EM1 CO2 at -0.011% (95% CI [-0.215%, +0.194%], 24/14/18, sign p=0.1433) - not distinguishable from zero.
- Phase 4C Hanoi road network (8 branch-1000 instances n=100/200, GraphHopper car/CH Vietnam OSM 2025-12-13, coordinate-free, max_duration_h=null with 06:00-22:00 shift deviation, 5,000 iterations, seeds 1..5): all 400 runs feasible, 200/200 pairs at 100% service parity, Java-vs-Python parity <= 1.229e-11. Seed-level paired means are dominated by fleet-size and type-mix jumps (trucks lambda 1: +0.226%, lambda 100: -0.235%, lambda 1000: -0.104%; mixed lambda 1: +0.836%, lambda 1000: -0.864%). Supervisor extra checks (VERIFIED): best-of-5 EM1 CO2 for trucks is +0.503% (4/4) at lambda=1, -0.720% (5/3) at lambda=100, and -0.608% (8/0, exact sign p=0.0078) at lambda=1000 (mixed: +1.377% at lambda=1, +0.339% at lambda=1000); trucks per-instance mean CO2/km intensity is -0.016% (3/5), -0.215% (8/0), -0.044% (6/2) for lambda=1/100/1000; trucks mean depot-departure load factor 0.459, mean 22.9 stops/route.
- Phase 4A live-path metrics: SolutionMetrics additive M1 fields (emissionModel, totalCo2KgLoadAware, co2CostVndLoadAware) cross-checked via arc-form LoadDependentEmission.routeGramsArcForm; callbacks kept unchanged because GVRP_Entry_API WebConfig.objectMapper() uses strict FAIL_ON_UNKNOWN_PROPERTIES=true.
Artifacts updated: docs/research/observations/EXP-LOAD-EMISSION-2026-12-15.md (Sections 7 addendum, 8, 9, 10), GVRP_Benchmark/results/load-emission-2026-12-15/README.md (Sections 7, 8), docs/research/RESEARCH_LOG.md.
