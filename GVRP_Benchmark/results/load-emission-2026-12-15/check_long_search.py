"""Long-search robustness check (supervisor addition, 2026-12-15).

Question: does the M1-vs-M0 CO2 difference seen at 2,000 iterations survive a 5x longer search?
Data: GVRP_Engine_API/target/exp/e1long_{c2,r2,rc2} (all 27 Solomon 2-series instances,
arms M0_CO2/M1_CO2, delta 0.124, seeds 1..5, 10,000 iterations, three parallel processes).
Every route set is re-evaluated with gvrp_eval (independent of the Engine), using
analyze.evaluate_experiment; the 2,000-iteration E1 rows for the same instances are re-evaluated
the same way for a side-by-side comparison.

Run from the repository root:
    python GVRP_Benchmark/results/load-emission-2026-12-15/check_long_search.py
Writes long_search.json next to this file.
"""

from __future__ import annotations

import json
import sys
from collections import defaultdict
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import analyze  # noqa: E402

# Two-sided 95 % t critical values for the extra degrees of freedom used here.
analyze.T_CRIT_95.setdefault(26, 2.055529)
analyze.T_CRIT_95.setdefault(134, 1.977826)

EXPERIMENTS = ("e1long_c2", "e1long_r2", "e1long_rc2")


def paired(records: list[dict]) -> list[dict]:
    by_key: dict[tuple, dict] = defaultdict(dict)
    for r in records:
        by_key[(r["instance"], r["seed"])][r["arm"]] = r
    out = []
    for (inst, seed), arms in sorted(by_key.items()):
        a, b = arms["M0_CO2"], arms["M1_CO2"]
        out.append({
            "instance": inst, "class": a["class"], "seed": seed,
            "dco2_pct": 100.0 * (b["co2_kg_em1"] - a["co2_kg_em1"]) / a["co2_kg_em1"],
            "ddist_pct": 100.0 * (b["distance_km"] - a["distance_km"]) / a["distance_km"],
            "dintensity_pct": 100.0 * (b["co2_per_km_em1_g"] - a["co2_per_km_em1_g"]) / a["co2_per_km_em1_g"],
        })
    return out


def best_of_seeds(records: list[dict]) -> list[float]:
    best: dict[str, dict[str, float]] = defaultdict(dict)
    for r in records:
        cur = best[r["instance"]].get(r["arm"])
        if cur is None or r["co2_kg_em1"] < cur:
            best[r["instance"]][r["arm"]] = r["co2_kg_em1"]
    return [100.0 * (v["M1_CO2"] - v["M0_CO2"]) / v["M0_CO2"] for _, v in sorted(best.items())]


def block(pairs: list[dict], records: list[dict]) -> dict:
    return {
        "paired_dco2_em1": analyze.summary_stats([p["dco2_pct"] for p in pairs]),
        "paired_ddistance": analyze.summary_stats([p["ddist_pct"] for p in pairs]),
        "paired_dintensity": analyze.summary_stats([p["dintensity_pct"] for p in pairs]),
        "best_of_5_dco2_em1": analyze.summary_stats(best_of_seeds(records)),
    }


def main() -> None:
    long_records: list[dict] = []
    parity = {}
    for exp in EXPERIMENTS:
        recs, par = analyze.evaluate_experiment(exp)
        long_records += recs
        parity[exp] = par
    instances = {r["instance"] for r in long_records}
    short_records, _ = analyze.evaluate_experiment("e1")
    short_records = [r for r in short_records if r["instance"] in instances]

    result = {"parity_10k": parity, "by_class": {}, "all_2_series": {}}
    for label, recs in (("iter_2000", short_records), ("iter_10000", long_records)):
        result["all_2_series"][label] = block(paired(recs), recs)
        for cls in ("C2", "R2", "RC2"):
            sub = [r for r in recs if r["class"] == cls]
            result["by_class"].setdefault(cls, {})[label] = block(paired(sub), sub)

    out = Path(__file__).resolve().parent / "long_search.json"
    out.write_text(json.dumps(result, indent=2), encoding="utf-8")
    for scope, data in [("ALL 2-series", result["all_2_series"])] + [
            (c, result["by_class"][c]) for c in ("C2", "R2", "RC2")]:
        for label in ("iter_2000", "iter_10000"):
            s = data[label]
            print(f"{scope:12s} {label:10s} "
                  f"dCO2 {s['paired_dco2_em1']['mean']:+.3f}% "
                  f"[{s['paired_dco2_em1']['ci95_low']:+.3f}, {s['paired_dco2_em1']['ci95_high']:+.3f}] "
                  f"b/w/e {s['paired_dco2_em1']['n_better']}/{s['paired_dco2_em1']['n_worse']}/{s['paired_dco2_em1']['n_equal']} | "
                  f"dDist {s['paired_ddistance']['mean']:+.3f}% | "
                  f"dCO2/km {s['paired_dintensity']['mean']:+.3f}% "
                  f"[{s['paired_dintensity']['ci95_low']:+.3f}, {s['paired_dintensity']['ci95_high']:+.3f}] "
                  f"p={s['paired_dintensity']['sign_test_p']:.2g} | "
                  f"best5 dCO2 {s['best_of_5_dco2_em1']['mean']:+.3f}%")
    print("parity:", {k: {kk: v[kk] for kk in v if "count" in kk or "max" in kk} for k, v in parity.items()})


if __name__ == "__main__":
    main()
