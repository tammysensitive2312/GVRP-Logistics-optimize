"""Independent re-evaluation, statistical analysis, and figure generation for
the M1 load-dependent emission experiment (Phase 3).

One-command re-run (from repository root):
    C:\\Users\\ACER\\AppData\\Local\\Programs\\Python\\Python312\\python.exe GVRP_Benchmark/results/load-emission-2026-12-15/analyze.py

Dependencies: Python 3.12 stdlib, numpy, matplotlib, and local `gvrp_eval`.
"""

from __future__ import annotations

import csv
import json
import math
import sys
from collections import Counter, defaultdict
from pathlib import Path

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np

OUT_DIR = Path(__file__).resolve().parent
REPO_ROOT = OUT_DIR.parents[2]
EXP_DIR = REPO_ROOT / "GVRP_Engine_API" / "target" / "exp"
EVALUATOR_DIR = REPO_ROOT / "GVRP_Benchmark" / "evaluator"
SOLOMON_DIR = REPO_ROOT / "GVRP_Benchmark" / "datasets" / "solomon" / "raw"

if str(EVALUATOR_DIR) not in sys.path:
    sys.path.insert(0, str(EVALUATOR_DIR))

from gvrp_eval.evaluate import evaluate  # noqa: E402
from gvrp_eval.model import load_json, parse_instance, parse_route_set  # noqa: E402
from gvrp_eval.solomon import (  # noqa: E402
    benchmark_distance,
    parse_instance_text,
    parse_solution_text,
    to_bundle,
    to_route_set,
)

# Exact two-sided 95% Student-t critical values (t_{0.975, df}) computed via
# Simpson numerical integration of the Student-t PDF (no scipy in environment).
T_CRIT_95: dict[int, float] = {
    1: 12.706205,
    2: 4.302653,
    3: 3.182446,
    4: 2.776445,
    7: 2.364624,
    8: 2.306004,
    9: 2.262157,
    10: 2.228139,
    11: 2.200985,
    39: 2.022691,
    44: 2.015368,
    54: 2.004879,
    55: 2.004045,
    59: 2.000995,
    279: 1.968503,
}

SOLOMON_CLASSES = ("C1", "C2", "R1", "R2", "RC1", "RC2")
SENS_INSTANCES = (
    "C101", "C105", "C201", "C205",
    "R101", "R105", "R201", "R205",
    "RC101", "RC105", "RC201", "RC205",
)
SENS_DELTAS = (0.067, 0.124, 0.197, 0.246)
E2_LAMBDAS = (1, 10, 30, 100, 300, 1000)
SEEDS = (1, 2, 3, 4, 5)
E_REF_G_PER_KM = 350.0
C_KM_VND = 5000.0
CARBON_PRICE_VND_PER_TON = 150000.0
E1_DELTA = 0.124

# Okabe-Ito colorblind-safe palette
PALETTE = {
    "C1": "#0072B2",
    "C2": "#56B4E9",
    "R1": "#D55E00",
    "R2": "#E69F00",
    "RC1": "#009E73",
    "RC2": "#CC79A7",
    "M0": "#0072B2",
    "M1": "#D55E00",
    "dark": "#222222",
    "muted": "#666666",
}


def solomon_class(inst: str) -> str:
    for cls in ("RC1", "RC2", "C1", "C2", "R1", "R2"):
        if inst.startswith(cls):
            return cls
    raise ValueError(f"Unknown Solomon class for instance {inst!r}")


def format_number_tag(val_str: str) -> str:
    v = float(val_str)
    s = str(int(round(v))) if v == math.floor(v) and abs(v - round(v)) == 0.0 else str(v)
    return s.replace(".", "p")


def summary_stats(values: list[float], tol: float = 1e-12) -> dict:
    n = len(values)
    if n < 2:
        raise ValueError(f"Expected at least 2 values for summary_stats, got {n}")
    arr = np.asarray(values, dtype=float)
    if not np.all(np.isfinite(arr)):
        raise ValueError("Non-finite value in summary_stats")
    mean = float(np.mean(arr))
    sd = float(np.std(arr, ddof=1))
    se = sd / math.sqrt(n)
    df = n - 1
    if df not in T_CRIT_95:
        raise KeyError(f"Missing t critical value for df={df}")
    t_crit = T_CRIT_95[df]
    ci_half = t_crit * se

    n_better = sum(1 for v in values if v < -tol)
    n_worse = sum(1 for v in values if v > tol)
    n_equal = n - n_better - n_worse
    m = n_better + n_worse
    if m == 0:
        sign_p = 1.0
    else:
        k = min(n_better, n_worse)
        tail = sum(math.comb(m, j) for j in range(k + 1)) / (2 ** m)
        sign_p = min(1.0, 2.0 * tail)

    return {
        "n": n,
        "df": df,
        "t_crit_95": t_crit,
        "mean": mean,
        "sd": sd,
        "se": se,
        "ci95_low": mean - ci_half,
        "ci95_high": mean + ci_half,
        "median": float(np.median(arr)),
        "min": float(np.min(arr)),
        "max": float(np.max(arr)),
        "n_better": n_better,
        "n_worse": n_worse,
        "n_equal": n_equal,
        "sign_test_p": float(sign_p),
    }


def evaluate_experiment(exp_name: str) -> tuple[list[dict], dict]:
    """Re-evaluate every route set in an experiment directory using gvrp_eval."""
    d = EXP_DIR / exp_name
    csv_path = d / "results.csv"
    with open(csv_path, encoding="utf-8") as fh:
        lines = [ln for ln in fh if ln.strip() and not ln.lstrip().startswith("#")]
    rows = list(csv.DictReader(lines))

    bundle_cache: dict[tuple[str, str], object] = {}
    records: list[dict] = []
    loud_warnings: list[dict] = []
    infeasible_count = 0
    unassigned_count = 0
    int_mismatch_count = 0
    rel_diff_exceeded_count = 0
    max_rel_diff = {"distance_km": 0.0, "co2_kg_em0": 0.0, "co2_kg_em1": 0.0}
    leg_warnings_by_code: Counter[str] = Counter()
    runs_with_leg_warnings = 0

    for row in rows:
        inst_name = row["instance"]
        arm = row["arm"]
        delta_tag = format_number_tag(row["delta"])
        delta_val = float(row["delta"])
        lam_val = int(round(float(row["lambda"])))
        seed = int(row["seed"])

        bkey = (inst_name, delta_tag)
        if bkey not in bundle_cache:
            bpath = d / "bundles" / f"{inst_name}_delta{delta_tag}.json"
            bundle_cache[bkey] = parse_instance(load_json(bpath))
        inst_obj = bundle_cache[bkey]

        rpath = d / "routes" / f"{inst_name}_{arm}_delta{delta_tag}_seed{seed}.json"
        rs_obj = parse_route_set(load_json(rpath))
        ev = evaluate(inst_obj, rs_obj)
        m = ev["metrics"]

        total_orders = int(m["served_orders"]) + int(m["unserved_orders"])
        feasible = bool(m["feasible"])
        unserved = int(m["unserved_orders"])
        vehicles_used = int(m["vehicles_used"])
        csv_routes = int(row["routes"])
        csv_unassigned = int(row["unassigned"])

        if not feasible:
            infeasible_count += 1
            msg = (
                f"WARNING: INFEASIBLE route set in {exp_name}: {inst_name} {arm} "
                f"delta={row['delta']} seed={seed} violations={ev['violations']}"
            )
            print(msg)
            loud_warnings.append({
                "experiment": exp_name,
                "type": "INFEASIBLE",
                "instance": inst_name,
                "arm": arm,
                "delta": delta_val,
                "seed": seed,
                "detail": ev["violations"],
            })

        if unserved > 0:
            unassigned_count += 1
            msg = (
                f"WARNING: UNASSIGNED orders in {exp_name}: {inst_name} {arm} "
                f"delta={row['delta']} seed={seed} unserved={unserved}/{total_orders}"
            )
            print(msg)
            loud_warnings.append({
                "experiment": exp_name,
                "type": "UNASSIGNED",
                "instance": inst_name,
                "arm": arm,
                "delta": delta_val,
                "seed": seed,
                "unserved_orders": unserved,
            })

        if vehicles_used != csv_routes or unserved != csv_unassigned:
            int_mismatch_count += 1
            msg = (
                f"WARNING: COUNT MISMATCH in {exp_name}: {inst_name} {arm} "
                f"delta={row['delta']} seed={seed} "
                f"py_routes={vehicles_used}/csv_routes={csv_routes} "
                f"py_unserved={unserved}/csv_unassigned={csv_unassigned}"
            )
            print(msg)
            loud_warnings.append({
                "experiment": exp_name,
                "type": "COUNT_MISMATCH",
                "instance": inst_name,
                "arm": arm,
                "delta": delta_val,
                "seed": seed,
                "py_routes": vehicles_used,
                "csv_routes": csv_routes,
                "py_unserved": unserved,
                "csv_unassigned": csv_unassigned,
            })

        for py_key, csv_key in (
            ("distance_km", "distance_km"),
            ("co2_kg_em0", "co2_em0_kg"),
            ("co2_kg_em1", "co2_em1_kg"),
        ):
            py_val = float(m[py_key])
            java_val = float(row[csv_key])
            denom = max(abs(py_val), abs(java_val), 1e-15)
            rel_diff = abs(py_val - java_val) / denom
            if rel_diff > max_rel_diff[py_key]:
                max_rel_diff[py_key] = rel_diff
            if rel_diff > 1e-6:
                rel_diff_exceeded_count += 1
                msg = (
                    f"WARNING: DIFF > 1e-6 in {exp_name}: {inst_name} {arm} "
                    f"delta={row['delta']} seed={seed} metric={py_key} "
                    f"py={py_val:.12f} java={java_val:.12f} rel_diff={rel_diff:.3e}"
                )
                print(msg)
                loud_warnings.append({
                    "experiment": exp_name,
                    "type": "DIFF_GT_1E_6",
                    "instance": inst_name,
                    "arm": arm,
                    "delta": delta_val,
                    "seed": seed,
                    "metric": py_key,
                    "py": py_val,
                    "java": java_val,
                    "rel_diff": rel_diff,
                })

        if int(m["leg_warnings_total"]) > 0:
            runs_with_leg_warnings += 1
            for code, cnt in m["leg_warnings_by_code"].items():
                leg_warnings_by_code[code] += int(cnt)

        records.append({
            "experiment": exp_name,
            "instance": inst_name,
            "class": solomon_class(inst_name),
            "arm": arm,
            "delta": delta_val,
            "delta_str": row["delta"],
            "lambda": lam_val,
            "seed": seed,
            "iterations": int(row["iterations"]),
            "feasible": feasible,
            "violations_total": int(m["violations_total"]),
            "violations_by_code": dict(m["violations_by_code"]),
            "served_orders": int(m["served_orders"]),
            "total_orders": total_orders,
            "unserved_orders": unserved,
            "vehicles_used": vehicles_used,
            "distance_km": float(m["distance_km"]),
            "distance_cost_vnd": float(m["distance_cost_vnd"]),
            "co2_kg_em0": float(m["co2_kg_em0"]),
            "co2_kg_em1": float(m["co2_kg_em1"]),
            "co2_per_km_em1_g": float(m["co2_kg_em1"]) * 1000.0 / float(m["distance_km"]),
            "java_objective": float(row["objective"]),
            "runtime_s_indicative": float(row["runtime_s"]),
        })

    verif = {
        "runs": len(records),
        "unique_bundles": len(bundle_cache),
        "infeasible_runs": infeasible_count,
        "unassigned_runs": unassigned_count,
        "count_mismatch_runs": int_mismatch_count,
        "rel_diff_gt_1e6_count": rel_diff_exceeded_count,
        "max_rel_diff": max_rel_diff,
        "runs_with_leg_warnings": runs_with_leg_warnings,
        "leg_warnings_by_code": dict(leg_warnings_by_code),
        "loud_warnings": loud_warnings,
    }
    return records, verif


def pair_metrics(m0: dict, m1: dict) -> dict:
    """Compute paired M1-vs-M0 relative and absolute differences."""
    dco2_em1_pct = (m1["co2_kg_em1"] - m0["co2_kg_em1"]) / m0["co2_kg_em1"] * 100.0
    ddist_pct = (m1["distance_km"] - m0["distance_km"]) / m0["distance_km"] * 100.0
    dco2_em0_pct = (m1["co2_kg_em0"] - m0["co2_kg_em0"]) / m0["co2_kg_em0"] * 100.0
    droutes = float(m1["vehicles_used"] - m0["vehicles_used"])
    i0 = m0["co2_kg_em1"] / m0["distance_km"]
    i1 = m1["co2_kg_em1"] / m1["distance_km"]
    dco2_load_intensity_pct = (i1 - i0) / i0 * 100.0
    return {
        "dco2_em1_pct": dco2_em1_pct,
        "ddistance_pct": ddist_pct,
        "dco2_em0_pct": dco2_em0_pct,
        "droutes": droutes,
        "dco2_load_intensity_pct": dco2_load_intensity_pct,
        "delta_co2_em1_kg": m1["co2_kg_em1"] - m0["co2_kg_em1"],
        "delta_distance_km": m1["distance_km"] - m0["distance_km"],
        "delta_money_vnd": m1["distance_cost_vnd"] - m0["distance_cost_vnd"],
    }


def aggregate_paired_block(pairs: list[dict], metrics: tuple[str, ...]) -> dict:
    return {k: summary_stats([p[k] for p in pairs]) for k in metrics}


def analyze_e1(e1_records: list[dict]) -> dict:
    by_key = {(r["instance"], r["arm"], r["seed"]): r for r in e1_records}
    instances = sorted({r["instance"] for r in e1_records})
    assert len(instances) == 56

    parity = {
        "total_runs": len(e1_records),
        "all_feasible": all(r["feasible"] for r in e1_records),
        "all_100pct_served": all(
            r["served_orders"] == r["total_orders"] and r["unserved_orders"] == 0
            for r in e1_records
        ),
        "min_served_orders": min(r["served_orders"] for r in e1_records),
        "max_unserved_orders": max(r["unserved_orders"] for r in e1_records),
    }

    metric_keys = (
        "dco2_em1_pct",
        "ddistance_pct",
        "dco2_em0_pct",
        "droutes",
        "dco2_load_intensity_pct",
    )

    paired_runs: list[dict] = []
    per_instance: dict[str, dict] = {}
    best_of_5_rows: list[dict] = []
    best_of_5_alt_em1_m0_dco2: list[float] = []

    for inst in instances:
        cls = solomon_class(inst)
        inst_pairs = []
        m0_runs = []
        m1_runs = []
        for seed in SEEDS:
            r0 = by_key[(inst, "M0_CO2", seed)]
            r1 = by_key[(inst, "M1_CO2", seed)]
            m0_runs.append(r0)
            m1_runs.append(r1)
            pm = pair_metrics(r0, r1)
            pm["instance"] = inst
            pm["class"] = cls
            pm["seed"] = seed
            inst_pairs.append(pm)
            paired_runs.append(pm)

        # Best-of-5 under each arm's own optimization objective
        best_m0 = min(m0_runs, key=lambda r: (r["co2_kg_em0"], r["seed"]))
        best_m1 = min(m1_runs, key=lambda r: (r["co2_kg_em1"], r["seed"]))
        best_pm = pair_metrics(best_m0, best_m1)
        best_pm["instance"] = inst
        best_pm["class"] = cls
        best_pm["m0_best_seed"] = best_m0["seed"]
        best_pm["m1_best_seed"] = best_m1["seed"]
        best_of_5_rows.append(best_pm)

        best_m0_alt = min(m0_runs, key=lambda r: (r["co2_kg_em1"], r["seed"]))
        best_of_5_alt_em1_m0_dco2.append(
            (best_m1["co2_kg_em1"] - best_m0_alt["co2_kg_em1"]) / best_m0_alt["co2_kg_em1"] * 100.0
        )

        m0_dists = [r["distance_km"] for r in m0_runs]
        m1_dists = [r["distance_km"] for r in m1_runs]
        m0_e1 = [r["co2_kg_em1"] for r in m0_runs]
        m1_e1 = [r["co2_kg_em1"] for r in m1_runs]

        per_instance[inst] = {
            "instance": inst,
            "class": cls,
            "m0_mean_distance_km": float(np.mean(m0_dists)),
            "m1_mean_distance_km": float(np.mean(m1_dists)),
            "m0_best_distance_km": float(best_m0["distance_km"]),
            "m1_best_distance_km": float(best_m1["distance_km"]),
            "m0_seed_cv_dist_pct": float(np.std(m0_dists, ddof=1) / np.mean(m0_dists) * 100.0),
            "m1_seed_cv_dist_pct": float(np.std(m1_dists, ddof=1) / np.mean(m1_dists) * 100.0),
            "m0_mean_co2_em1_kg": float(np.mean(m0_e1)),
            "m1_mean_co2_em1_kg": float(np.mean(m1_e1)),
            "m0_best_co2_em1_kg": float(best_m0["co2_kg_em1"]),
            "m1_best_co2_em1_kg": float(best_m1["co2_kg_em1"]),
            "m0_mean_routes": float(np.mean([r["vehicles_used"] for r in m0_runs])),
            "m1_mean_routes": float(np.mean([r["vehicles_used"] for r in m1_runs])),
            "m0_best_routes": int(best_m0["vehicles_used"]),
            "m1_best_routes": int(best_m1["vehicles_used"]),
            "dco2_em1_pct_mean": float(np.mean([p["dco2_em1_pct"] for p in inst_pairs])),
            "dco2_em1_pct_sd": float(np.std([p["dco2_em1_pct"] for p in inst_pairs], ddof=1)),
            "ddistance_pct_mean": float(np.mean([p["ddistance_pct"] for p in inst_pairs])),
            "ddistance_pct_sd": float(np.std([p["ddistance_pct"] for p in inst_pairs], ddof=1)),
            "dco2_em0_pct_mean": float(np.mean([p["dco2_em0_pct"] for p in inst_pairs])),
            "droutes_mean": float(np.mean([p["droutes"] for p in inst_pairs])),
            "dco2_load_intensity_pct_mean": float(
                np.mean([p["dco2_load_intensity_pct"] for p in inst_pairs])
            ),
            "best_of_5": best_pm,
        }

    inst_mean_rows = [
        {
            "instance": inst,
            "class": per_instance[inst]["class"],
            "dco2_em1_pct": per_instance[inst]["dco2_em1_pct_mean"],
            "ddistance_pct": per_instance[inst]["ddistance_pct_mean"],
            "dco2_em0_pct": per_instance[inst]["dco2_em0_pct_mean"],
            "droutes": per_instance[inst]["droutes_mean"],
            "dco2_load_intensity_pct": per_instance[inst]["dco2_load_intensity_pct_mean"],
        }
        for inst in instances
    ]

    by_class: dict[str, dict] = {}
    for cls in SOLOMON_CLASSES:
        by_class[cls] = {
            "by_instance_mean": aggregate_paired_block(
                [r for r in inst_mean_rows if r["class"] == cls], metric_keys
            ),
            "by_paired_run": aggregate_paired_block(
                [r for r in paired_runs if r["class"] == cls], metric_keys
            ),
            "best_of_5_seeds": aggregate_paired_block(
                [r for r in best_of_5_rows if r["class"] == cls], metric_keys
            ),
        }

    overall = {
        "by_instance_mean": aggregate_paired_block(inst_mean_rows, metric_keys),
        "by_paired_run": aggregate_paired_block(paired_runs, metric_keys),
        "best_of_5_seeds": aggregate_paired_block(best_of_5_rows, metric_keys),
        "best_of_5_m0_selected_by_em1_check": summary_stats(best_of_5_alt_em1_m0_dco2),
    }

    max_em0_vs_dist_diff = max(
        abs(p["dco2_em0_pct"] - p["ddistance_pct"]) for p in paired_runs
    )

    return {
        "delta": E1_DELTA,
        "service_parity": parity,
        "max_abs_dco2_em0_minus_ddistance_pct": max_em0_vs_dist_diff,
        "overall": overall,
        "by_class": by_class,
        "per_instance": per_instance,
    }


def analyze_sensitivity(e1_records: list[dict], e1s_records: list[dict]) -> dict:
    sens_set = set(SENS_INSTANCES)
    combined = [
        r for r in e1_records if r["instance"] in sens_set
    ] + list(e1s_records)
    by_key = {(r["delta_str"], r["instance"], r["arm"], r["seed"]): r for r in combined}

    metric_keys = ("dco2_em1_pct", "ddistance_pct", "dco2_load_intensity_pct")
    by_delta: dict[str, dict] = {}

    for delta_val in SENS_DELTAS:
        dstr = f"{delta_val:.3f}"
        paired_runs = []
        inst_mean_rows = []
        best_rows = []
        per_inst = {}

        for inst in SENS_INSTANCES:
            inst_pairs = []
            m0_runs = []
            m1_runs = []
            for seed in SEEDS:
                r0 = by_key[(dstr, inst, "M0_CO2", seed)]
                r1 = by_key[(dstr, inst, "M1_CO2", seed)]
                m0_runs.append(r0)
                m1_runs.append(r1)
                pm = pair_metrics(r0, r1)
                inst_pairs.append(pm)
                paired_runs.append(pm)

            best_m0 = min(m0_runs, key=lambda r: (r["co2_kg_em0"], r["seed"]))
            best_m1 = min(m1_runs, key=lambda r: (r["co2_kg_em1"], r["seed"]))
            best_rows.append(pair_metrics(best_m0, best_m1))

            im = {
                "instance": inst,
                "class": solomon_class(inst),
                "dco2_em1_pct": float(np.mean([p["dco2_em1_pct"] for p in inst_pairs])),
                "ddistance_pct": float(np.mean([p["ddistance_pct"] for p in inst_pairs])),
                "dco2_load_intensity_pct": float(
                    np.mean([p["dco2_load_intensity_pct"] for p in inst_pairs])
                ),
            }
            inst_mean_rows.append(im)
            per_inst[inst] = im

        by_delta[dstr] = {
            "delta": delta_val,
            "by_instance_mean": aggregate_paired_block(inst_mean_rows, metric_keys),
            "by_paired_run": aggregate_paired_block(paired_runs, metric_keys),
            "best_of_5_seeds": aggregate_paired_block(best_rows, metric_keys),
            "per_instance": per_inst,
        }

    return {
        "instances": list(SENS_INSTANCES),
        "deltas": list(SENS_DELTAS),
        "by_delta": by_delta,
    }


def classify_quadrant(dco2_pct: float, dmoney_pct: float, tol: float = 1e-12) -> str:
    if abs(dco2_pct) <= tol and abs(dmoney_pct) <= tol:
        return "tie"
    if dco2_pct < -tol and dmoney_pct > tol:
        return "tradeoff_co2_down_money_up"
    if dco2_pct < -tol and dmoney_pct <= tol:
        return "win_win_both_down_or_equal_money"
    if dco2_pct >= -tol and dmoney_pct > tol:
        return "lose_lose_co2_up_money_up"
    return "co2_up_money_down"


def analyze_e2(e2_records: list[dict]) -> dict:
    by_key = {(r["lambda"], r["instance"], r["arm"], r["seed"]): r for r in e2_records}
    metric_keys = ("dco2_em1_pct", "dmoney_pct", "dco2_load_intensity_pct")

    by_lambda: dict[str, dict] = {}
    by_class_lambda: dict[str, dict] = {cls: {} for cls in SOLOMON_CLASSES}

    # For movement-along-lambda checks
    arm_inst_means: dict[str, dict[int, dict[str, dict]]] = {"M0_MIX": {}, "M1_MIX": {}}

    for lam in E2_LAMBDAS:
        lam_key = str(lam)
        m0_arm = f"M0_MIX_l{lam}"
        m1_arm = f"M1_MIX_l{lam}"
        arm_inst_means["M0_MIX"][lam] = {}
        arm_inst_means["M1_MIX"][lam] = {}

        m0_all_runs = []
        m1_all_runs = []
        m0_inst_money = []
        m0_inst_co2 = []
        m0_inst_dist = []
        m0_inst_routes = []
        m1_inst_money = []
        m1_inst_co2 = []
        m1_inst_dist = []
        m1_inst_routes = []

        paired_runs = []
        inst_mean_rows = []
        quad_runs: Counter[str] = Counter()
        quad_inst: Counter[str] = Counter()
        abatements_runs: list[float] = []
        abatements_inst: list[float] = []

        for inst in SENS_INSTANCES:
            m0_r = [by_key[(lam, inst, m0_arm, s)] for s in SEEDS]
            m1_r = [by_key[(lam, inst, m1_arm, s)] for s in SEEDS]
            m0_all_runs.extend(m0_r)
            m1_all_runs.extend(m1_r)

            m0_m = float(np.mean([r["distance_cost_vnd"] for r in m0_r]))
            m0_c = float(np.mean([r["co2_kg_em1"] for r in m0_r]))
            m0_d = float(np.mean([r["distance_km"] for r in m0_r]))
            m0_rt = float(np.mean([r["vehicles_used"] for r in m0_r]))

            m1_m = float(np.mean([r["distance_cost_vnd"] for r in m1_r]))
            m1_c = float(np.mean([r["co2_kg_em1"] for r in m1_r]))
            m1_d = float(np.mean([r["distance_km"] for r in m1_r]))
            m1_rt = float(np.mean([r["vehicles_used"] for r in m1_r]))

            arm_inst_means["M0_MIX"][lam][inst] = {"money": m0_m, "co2": m0_c, "dist": m0_d}
            arm_inst_means["M1_MIX"][lam][inst] = {"money": m1_m, "co2": m1_c, "dist": m1_d}

            m0_inst_money.append(m0_m)
            m0_inst_co2.append(m0_c)
            m0_inst_dist.append(m0_d)
            m0_inst_routes.append(m0_rt)

            m1_inst_money.append(m1_m)
            m1_inst_co2.append(m1_c)
            m1_inst_dist.append(m1_d)
            m1_inst_routes.append(m1_rt)

            inst_pairs = []
            for r0, r1 in zip(m0_r, m1_r):
                pm = pair_metrics(r0, r1)
                pm["dmoney_pct"] = pm["ddistance_pct"]
                paired_runs.append(pm)
                q_run = classify_quadrant(pm["dco2_em1_pct"], pm["dmoney_pct"])
                quad_runs[q_run] += 1
                if q_run == "tradeoff_co2_down_money_up":
                    abatements_runs.append(pm["delta_money_vnd"] / (-pm["delta_co2_em1_kg"]))
                inst_pairs.append(pm)

            im_dco2 = float(np.mean([p["dco2_em1_pct"] for p in inst_pairs]))
            im_dmoney = float(np.mean([p["dmoney_pct"] for p in inst_pairs]))
            im_load_int = float(np.mean([p["dco2_load_intensity_pct"] for p in inst_pairs]))
            inst_mean_rows.append({
                "instance": inst,
                "dco2_em1_pct": im_dco2,
                "dmoney_pct": im_dmoney,
                "dco2_load_intensity_pct": im_load_int,
            })
            q_inst = classify_quadrant(im_dco2, im_dmoney)
            quad_inst[q_inst] += 1
            if q_inst == "tradeoff_co2_down_money_up":
                abatements_inst.append((m1_m - m0_m) / (-(m1_c - m0_c)))

        mean_m0_money = float(np.mean(m0_inst_money))
        mean_m1_money = float(np.mean(m1_inst_money))
        mean_m0_co2 = float(np.mean(m0_inst_co2))
        mean_m1_co2 = float(np.mean(m1_inst_co2))
        delta_money = mean_m1_money - mean_m0_money
        delta_co2 = mean_m1_co2 - mean_m0_co2

        if delta_co2 < 0.0 and delta_money > 0.0:
            agg_abate = delta_money / (-delta_co2)
            agg_abate_status = "tradeoff_defined"
        elif delta_co2 < 0.0 and delta_money <= 0.0:
            agg_abate = None
            agg_abate_status = "win_win_both_lower"
        else:
            agg_abate = None
            agg_abate_status = "not_applicable_co2_not_lower"

        carbon_spread_vnd_per_km = (
            lam * CARBON_PRICE_VND_PER_TON * 2.0 * E1_DELTA * E_REF_G_PER_KM / 1_000_000.0
        )

        by_lambda[lam_key] = {
            "lambda": lam,
            "carbon_full_empty_spread_vnd_per_km": carbon_spread_vnd_per_km,
            "carbon_spread_to_money_ratio": carbon_spread_vnd_per_km / C_KM_VND,
            "m0": {
                "money_vnd_mean": mean_m0_money,
                "money_vnd_sd_across_instances": float(np.std(m0_inst_money, ddof=1)),
                "co2_em1_kg_mean": mean_m0_co2,
                "co2_em1_kg_sd_across_instances": float(np.std(m0_inst_co2, ddof=1)),
                "distance_km_mean": float(np.mean(m0_inst_dist)),
                "routes_mean": float(np.mean(m0_inst_routes)),
            },
            "m1": {
                "money_vnd_mean": mean_m1_money,
                "money_vnd_sd_across_instances": float(np.std(m1_inst_money, ddof=1)),
                "co2_em1_kg_mean": mean_m1_co2,
                "co2_em1_kg_sd_across_instances": float(np.std(m1_inst_co2, ddof=1)),
                "distance_km_mean": float(np.mean(m1_inst_dist)),
                "routes_mean": float(np.mean(m1_inst_routes)),
            },
            "aggregate_comparison": {
                "delta_money_vnd": delta_money,
                "delta_co2_em1_kg": delta_co2,
                "dco2_ratio_of_means_pct": delta_co2 / mean_m0_co2 * 100.0,
                "dmoney_ratio_of_means_pct": delta_money / mean_m0_money * 100.0,
                "abatement_cost_vnd_per_kg": agg_abate,
                "abatement_status": agg_abate_status,
            },
            "paired_by_instance_mean": aggregate_paired_block(inst_mean_rows, metric_keys),
            "paired_by_run": aggregate_paired_block(paired_runs, metric_keys),
            "quadrants_by_instance_mean": dict(quad_inst),
            "quadrants_by_paired_run": dict(quad_runs),
            "tradeoff_pairs_abatement_vnd_per_kg": {
                "by_instance_mean": {
                    "count": len(abatements_inst),
                    "mean": float(np.mean(abatements_inst)) if abatements_inst else None,
                    "median": float(np.median(abatements_inst)) if abatements_inst else None,
                    "min": float(np.min(abatements_inst)) if abatements_inst else None,
                    "max": float(np.max(abatements_inst)) if abatements_inst else None,
                },
                "by_paired_run": {
                    "count": len(abatements_runs),
                    "mean": float(np.mean(abatements_runs)) if abatements_runs else None,
                    "median": float(np.median(abatements_runs)) if abatements_runs else None,
                    "min": float(np.min(abatements_runs)) if abatements_runs else None,
                    "max": float(np.max(abatements_runs)) if abatements_runs else None,
                },
            },
        }

        for cls in SOLOMON_CLASSES:
            cls_insts = [i for i in SENS_INSTANCES if solomon_class(i) == cls]
            by_class_lambda[cls][lam_key] = {
                "m0_money_vnd": float(np.mean([arm_inst_means["M0_MIX"][lam][i]["money"] for i in cls_insts])),
                "m0_co2_em1_kg": float(np.mean([arm_inst_means["M0_MIX"][lam][i]["co2"] for i in cls_insts])),
                "m1_money_vnd": float(np.mean([arm_inst_means["M1_MIX"][lam][i]["money"] for i in cls_insts])),
                "m1_co2_em1_kg": float(np.mean([arm_inst_means["M1_MIX"][lam][i]["co2"] for i in cls_insts])),
            }

    movement_along_lambda: dict[str, dict] = {}
    for arm_tag in ("M0_MIX", "M1_MIX"):
        vs_l1 = {}
        for lam in E2_LAMBDAS:
            dm_list = [
                (arm_inst_means[arm_tag][lam][i]["money"] - arm_inst_means[arm_tag][1][i]["money"])
                / arm_inst_means[arm_tag][1][i]["money"] * 100.0
                for i in SENS_INSTANCES
            ]
            dc_list = [
                (arm_inst_means[arm_tag][lam][i]["co2"] - arm_inst_means[arm_tag][1][i]["co2"])
                / arm_inst_means[arm_tag][1][i]["co2"] * 100.0
                for i in SENS_INSTANCES
            ]
            vs_l1[str(lam)] = {
                "dmoney_vs_l1_pct_mean": float(np.mean(dm_list)),
                "dco2_vs_l1_pct_mean": float(np.mean(dc_list)),
            }

        per_inst_spread = {}
        invariant_count = 0
        for inst in SENS_INSTANCES:
            dists = [arm_inst_means[arm_tag][lam][inst]["dist"] for lam in E2_LAMBDAS]
            co2s = [arm_inst_means[arm_tag][lam][inst]["co2"] for lam in E2_LAMBDAS]
            dist_spread = max(dists) - min(dists)
            co2_spread = max(co2s) - min(co2s)
            if dist_spread < 1e-9 and co2_spread < 1e-9:
                invariant_count += 1
            per_inst_spread[inst] = {
                "distance_km_spread": dist_spread,
                "distance_km_spread_pct": dist_spread / min(dists) * 100.0,
                "co2_em1_kg_spread": co2_spread,
                "co2_em1_kg_spread_pct": co2_spread / min(co2s) * 100.0,
            }

        movement_along_lambda[arm_tag] = {
            "vs_lambda_1": vs_l1,
            "strictly_invariant_instances_count": invariant_count,
            "per_instance_spread_across_lambdas": per_inst_spread,
        }

    return {
        "instances": list(SENS_INSTANCES),
        "lambdas": list(E2_LAMBDAS),
        "delta": E1_DELTA,
        "c_km_vnd": C_KM_VND,
        "by_lambda": by_lambda,
        "by_class_lambda": by_class_lambda,
        "movement_along_lambda": movement_along_lambda,
    }


def analyze_e0_anchor(e1_summary: dict) -> dict:
    anchors: dict[str, dict] = {}
    for name in ("C101", "RC101"):
        inst_text = (SOLOMON_DIR / "instances" / f"{name}.txt").read_text(encoding="utf-8")
        sol_text = (SOLOMON_DIR / "solutions" / f"{name}.sol").read_text(encoding="utf-8")
        parsed_inst = parse_instance_text(inst_text)
        parsed_sol = parse_solution_text(sol_text)
        bundle = to_bundle(parsed_inst)
        inst_obj = parse_instance(bundle)

        eval_by_conv = {}
        for conv in ("trunc1", "exact"):
            rs_dict = to_route_set(
                parsed_inst, parsed_sol, bundle, run_id=f"{name}-pub-{conv}", convention=conv
            )
            ev = evaluate(inst_obj, parse_route_set(rs_dict))
            eval_by_conv[conv] = {
                "feasible": bool(ev["metrics"]["feasible"]),
                "distance_units": float(benchmark_distance(ev)),
                "vehicles_used": int(ev["metrics"]["vehicles_used"]),
                "served_orders": int(ev["metrics"]["served_orders"]),
                "violations": ev["violations"],
            }

        m0_inst = e1_summary["per_instance"][name]
        best_dist = m0_inst["m0_best_distance_km"]
        mean_dist = m0_inst["m0_mean_distance_km"]
        exact_pub_dist = eval_by_conv["exact"]["distance_units"]
        trunc1_pub_dist = float(parsed_sol["reported_distance"])

        anchors[name] = {
            "published_reported_distance_trunc1": trunc1_pub_dist,
            "published_routes": len(parsed_sol["routes"]),
            "published_objective": "hierarchical (minimize vehicles first, then trunc1 Euclidean distance)",
            "published_eval_trunc1": eval_by_conv["trunc1"],
            "published_eval_exact": eval_by_conv["exact"],
            "our_m0_co2_objective": "distance-only under exact untruncated Euclidean distances",
            "our_m0_co2_best_of_5_distance_km": best_dist,
            "our_m0_co2_best_of_5_routes": m0_inst["m0_best_routes"],
            "our_m0_co2_mean_5_distance_km": mean_dist,
            "our_m0_co2_mean_5_routes": m0_inst["m0_mean_routes"],
            "gap_best_vs_published_trunc1_pct": (best_dist - trunc1_pub_dist) / trunc1_pub_dist * 100.0,
            "gap_best_vs_published_exact_pct": (best_dist - exact_pub_dist) / exact_pub_dist * 100.0,
        }
    return anchors


def configure_matplotlib() -> None:
    plt.rcParams.update({
        "font.family": "sans-serif",
        "font.sans-serif": ["DejaVu Sans", "Arial"],
        "font.size": 9.5,
        "axes.titlesize": 10.5,
        "axes.titleweight": "bold",
        "axes.labelsize": 9.5,
        "xtick.labelsize": 8.5,
        "ytick.labelsize": 8.5,
        "legend.fontsize": 8.5,
        "axes.spines.top": False,
        "axes.spines.right": False,
        "axes.grid": True,
        "grid.alpha": 0.25,
        "grid.linestyle": "--",
        "figure.facecolor": "white",
        "axes.facecolor": "white",
        "savefig.facecolor": "white",
    })


def save_figure(fig: plt.Figure, stem: str) -> None:
    fig.savefig(OUT_DIR / f"{stem}.png", dpi=200, bbox_inches="tight")
    fig.savefig(OUT_DIR / f"{stem}.pdf", bbox_inches="tight")
    plt.close(fig)


def make_figures(summary: dict) -> None:
    configure_matplotlib()
    e1 = summary["e1"]
    sens = summary["sensitivity"]
    e2 = summary["e2"]

    # Figure 1: dCO2 per Solomon class (boxplot + jittered strip plot of per-instance means)
    fig, ax = plt.subplots(figsize=(7.6, 4.4))
    rng = np.random.default_rng(20261215)
    class_data = []
    labels = []
    for idx, cls in enumerate(SOLOMON_CLASSES, start=1):
        vals = [
            v["dco2_em1_pct_mean"]
            for v in e1["per_instance"].values()
            if v["class"] == cls
        ]
        class_data.append(vals)
        labels.append(f"{cls}\n(n={len(vals)})")

    bp = ax.boxplot(
        class_data,
        positions=range(1, len(SOLOMON_CLASSES) + 1),
        widths=0.45,
        patch_artist=True,
        showfliers=False,
        medianprops={"color": PALETTE["dark"], "linewidth": 1.6},
        whiskerprops={"color": PALETTE["muted"], "linewidth": 1.0},
        capprops={"color": PALETTE["muted"], "linewidth": 1.0},
    )
    for patch, cls in zip(bp["boxes"], SOLOMON_CLASSES):
        patch.set_facecolor(PALETTE[cls])
        patch.set_alpha(0.28)
        patch.set_edgecolor(PALETTE[cls])
        patch.set_linewidth(1.2)

    for idx, (cls, vals) in enumerate(zip(SOLOMON_CLASSES, class_data), start=1):
        jitter = rng.uniform(-0.14, 0.14, size=len(vals))
        ax.scatter(
            np.full(len(vals), idx) + jitter,
            vals,
            color=PALETTE[cls],
            edgecolor="white",
            linewidth=0.5,
            s=38,
            zorder=3,
            label=None,
        )
        cls_mean = e1["by_class"][cls]["by_instance_mean"]["dco2_em1_pct"]["mean"]
        ax.scatter(
            [idx], [cls_mean],
            marker="D", s=44, color="#111111", facecolor="white",
            edgecolor="#111111", linewidth=1.4, zorder=4,
            label="Class mean" if idx == 1 else None,
        )

    ax.axhline(0.0, color="#333333", linestyle="--", linewidth=1.1, zorder=1, label="Zero change (M1 = M0)")
    overall_mean = e1["overall"]["by_instance_mean"]["dco2_em1_pct"]["mean"]
    ax.axhline(overall_mean, color=PALETTE["M1"], linestyle=":", linewidth=1.3, zorder=1,
               label=f"Overall mean ({overall_mean:+.2f}%)")

    # Label notable extreme instances cleanly
    c207_val = e1["per_instance"]["C207"]["dco2_em1_pct_mean"]
    r211_val = e1["per_instance"]["R211"]["dco2_em1_pct_mean"]
    ax.annotate(
        f"C207 ({c207_val:+.2f}%)",
        xy=(2, c207_val), xytext=(2.35, c207_val - 0.15),
        fontsize=8, color=PALETTE["dark"],
        arrowprops={"arrowstyle": "->", "color": PALETTE["muted"], "lw": 0.8},
    )
    ax.annotate(
        f"R211 ({r211_val:+.2f}%)",
        xy=(4, r211_val), xytext=(4.35, r211_val - 0.2),
        fontsize=8, color=PALETTE["dark"],
        arrowprops={"arrowstyle": "->", "color": PALETTE["muted"], "lw": 0.8},
    )

    ax.set_xticks(range(1, len(SOLOMON_CLASSES) + 1))
    ax.set_xticklabels(labels)
    ax.set_ylabel(r"$\Delta \mathrm{CO}_2$ under EM1 (%)  [(M1 $-$ M0) / M0]")
    ax.set_title(r"E1: Load-Dependent CO$_2$ Change by Solomon Class ($\delta = 0.124$, 5-Seed Instance Means)")
    ax.legend(loc="lower right", frameon=True, framealpha=0.92)
    fig.tight_layout()
    save_figure(fig, "fig1_e1_dco2_by_class")

    # Figure 2: Mean dCO2 vs delta with 95% CI bars (12 sensitivity instances)
    fig, ax = plt.subplots(figsize=(6.8, 4.2))
    deltas = [float(d) for d in SENS_DELTAS]
    tot_means = [sens["by_delta"][f"{d:.3f}"]["by_instance_mean"]["dco2_em1_pct"]["mean"] for d in deltas]
    tot_lo = [sens["by_delta"][f"{d:.3f}"]["by_instance_mean"]["dco2_em1_pct"]["ci95_low"] for d in deltas]
    tot_hi = [sens["by_delta"][f"{d:.3f}"]["by_instance_mean"]["dco2_em1_pct"]["ci95_high"] for d in deltas]
    tot_err = [[m - lo for m, lo in zip(tot_means, tot_lo)], [hi - m for m, hi in zip(tot_means, tot_hi)]]

    int_means = [
        sens["by_delta"][f"{d:.3f}"]["by_instance_mean"]["dco2_load_intensity_pct"]["mean"]
        for d in deltas
    ]
    int_lo = [
        sens["by_delta"][f"{d:.3f}"]["by_instance_mean"]["dco2_load_intensity_pct"]["ci95_low"]
        for d in deltas
    ]
    int_hi = [
        sens["by_delta"][f"{d:.3f}"]["by_instance_mean"]["dco2_load_intensity_pct"]["ci95_high"]
        for d in deltas
    ]
    int_err = [[m - lo for m, lo in zip(int_means, int_lo)], [hi - m for m, hi in zip(int_means, int_hi)]]

    x_tot = [d - 0.0025 for d in deltas]
    x_int = [d + 0.0025 for d in deltas]
    ax.errorbar(
        x_tot, tot_means, yerr=tot_err, fmt="-o", color=PALETTE["M0"],
        capsize=4, linewidth=1.8, markersize=6,
        label=r"Total $\Delta \mathrm{CO}_2$ (EM1, mean $\pm$ 95% t-CI, n=12)",
    )
    ax.errorbar(
        x_int, int_means, yerr=int_err, fmt="--s", color=PALETTE["M1"],
        capsize=4, linewidth=1.6, markersize=5.5,
        label=r"Load-intensity $\Delta(\mathrm{CO}_2/\mathrm{km})$ (pure ordering effect)",
    )
    ax.axhline(0.0, color="#333333", linestyle="--", linewidth=1.0)

    anchors = {0.067: "Van\n0.067", 0.124: "5t truck\n0.124", 0.197: "Artic ≤33t\n0.197", 0.246: "Artic >33t\n0.246"}
    ax.set_xticks(deltas)
    ax.set_xticklabels([anchors[d] for d in deltas])
    ax.set_xlim(0.045, 0.270)
    ax.set_xlabel(r"Load-emission half-spread parameter $\delta$ (DESNZ 2025 v1)")
    ax.set_ylabel(r"Mean relative change (%)  [(M1 $-$ M0) / M0]")
    ax.set_title(r"Sensitivity of EM1 CO$_2$ Reduction to $\delta$ (12 Solomon Instances, 5 Seeds Each)")
    ax.legend(loc="lower left", frameon=True, framealpha=0.92)
    fig.tight_layout()
    save_figure(fig, "fig2_sensitivity_delta")

    # Figure 3: E2 trade-off (2x3 panels, one per Solomon class)
    fig, axes = plt.subplots(2, 3, figsize=(12.4, 7.4))
    axes_flat = axes.ravel()
    lam_short = {1: "1", 10: "10", 30: "30", 100: "100", 300: "300", 1000: "1k"}

    for ax, cls in zip(axes_flat, SOLOMON_CLASSES):
        c_data = e2["by_class_lambda"][cls]
        m0_x = [c_data[str(lam)]["m0_co2_em1_kg"] for lam in E2_LAMBDAS]
        m0_y = [c_data[str(lam)]["m0_money_vnd"] / 1e6 for lam in E2_LAMBDAS]
        m1_x = [c_data[str(lam)]["m1_co2_em1_kg"] for lam in E2_LAMBDAS]
        m1_y = [c_data[str(lam)]["m1_money_vnd"] / 1e6 for lam in E2_LAMBDAS]

        span_x = max(m0_x + m1_x) - min(m0_x + m1_x)
        span_y = max(m0_y + m1_y) - min(m0_y + m1_y)

        if span_x < 1e-2 and span_y < 1e-4:
            ax.plot(m0_x, m0_y, "-o", color=PALETTE["M0"], lw=1.4, ms=8.5, zorder=3, label="M0_MIX")
            ax.plot(m1_x, m1_y, "-s", color=PALETTE["M1"], lw=1.4, ms=5.2, zorder=4, label="M1_MIX")
            ax.text(
                0.5, 0.14, "All λ ∈ {1..1000} coincide\n(tight TW / fixed sequence)",
                transform=ax.transAxes, ha="center", va="bottom",
                fontsize=8.0, color=PALETTE["muted"],
                bbox={"boxstyle": "round,pad=0.28", "facecolor": "#f7f7f7", "edgecolor": "#dddddd"},
            )
            pad_x = max(0.5, m0_x[0] * 0.01)
            pad_y = max(0.02, m0_y[0] * 0.01)
            ax.set_xlim(min(m0_x + m1_x) - pad_x, max(m0_x + m1_x) + pad_x)
            ax.set_ylim(min(m0_y + m1_y) - pad_y, max(m0_y + m1_y) + pad_y)
        else:
            ax.plot(m0_x, m0_y, "-o", color=PALETTE["M0"], lw=1.3, ms=5.2, alpha=0.9, zorder=3, label="M0_MIX")
            ax.plot(m1_x, m1_y, "-s", color=PALETTE["M1"], lw=1.3, ms=5.0, alpha=0.9, zorder=4, label="M1_MIX")
            all_x = m0_x + m1_x
            all_y = m0_y + m1_y
            px_pad = max((max(all_x) - min(all_x)) * 0.28, 0.4)
            py_pad = max((max(all_y) - min(all_y)) * 0.28, 0.006)
            ax.set_xlim(min(all_x) - px_pad, max(all_x) + px_pad)
            ax.set_ylim(min(all_y) - py_pad, max(all_y) + py_pad)

            # Label key endpoints + intermediate points without collisions
            all_pts_x = m0_x + m1_x
            all_pts_y = m0_y + m1_y
            # Place M0 labels (upper-left bias) and M1 labels (lower-right bias) jointly
            # so neither set collides with the other.
            x_min, x_max = ax.get_xlim()
            y_min, y_max = ax.get_ylim()
            xr = max(x_max - x_min, 1e-9)
            yr = max(y_max - y_min, 1e-9)
            angles = np.linspace(0, 2 * np.pi, 24, endpoint=False)
            placed_boxes: list[tuple[float, float]] = []
            items = [
                (m0_x[i], m0_y[i], lam_short[lam], PALETTE["M0"], -1)
                for i, lam in enumerate(E2_LAMBDAS)
            ] + [
                (m1_x[i], m1_y[i], lam_short[lam], PALETTE["M1"], 1)
                for i, lam in enumerate(E2_LAMBDAS)
            ]
            for px, py, txt, col, pref in items:
                best_pos = None
                best_score = -1e18
                for radius in (0.10, 0.15, 0.20, 0.25):
                    for ang in angles:
                        cx = px + radius * xr * math.cos(ang)
                        cy = py + radius * yr * math.sin(ang)
                        if not (x_min + 0.07 * xr <= cx <= x_max - 0.07 * xr):
                            continue
                        if not (y_min + 0.07 * yr <= cy <= y_max - 0.07 * yr):
                            continue
                        d_pt = min(math.hypot((cx - qx) / xr, (cy - qy) / yr) for qx, qy in zip(all_pts_x, all_pts_y))
                        d_lb = min((math.hypot((cx - lx) / xr, (cy - ly) / yr) for lx, ly in placed_boxes), default=1.0)
                        score = min(d_pt * 1.15, d_lb) - 0.12 * radius + 0.015 * pref * math.sin(ang - math.pi / 4)
                        if score > best_score:
                            best_score = score
                            best_pos = (cx, cy)
                if best_pos is None:
                    best_pos = (px, py)
                placed_boxes.append(best_pos)
                ax.annotate(
                    txt,
                    xy=(px, py),
                    xytext=best_pos,
                    ha="center",
                    va="center",
                    fontsize=6.8,
                    fontweight="bold",
                    color=col,
                    bbox={"boxstyle": "round,pad=0.12", "facecolor": "white", "alpha": 0.9, "edgecolor": col, "linewidth": 0.55},
                    arrowprops={"arrowstyle": "-", "color": col, "lw": 0.65, "alpha": 0.75},
                    zorder=5,
                )

        ax.set_title(f"Class {cls} (2 instances × 5 seeds)")
        ax.set_xlabel(r"EM1 CO$_2$ (kg)")
        ax.set_ylabel("Money cost (M VND)")

    handles, leg_labels = axes_flat[0].get_legend_handles_labels()
    fig.legend(handles, leg_labels, loc="upper center", ncol=2, frameon=True, bbox_to_anchor=(0.5, 0.995))
    fig.suptitle(
        r"E2: Money Cost vs EM1 CO$_2$ Across Carbon Weight $\lambda \in \{1, 10, 30, 100, 300, 1000\}$ ($\delta=0.124$, $c_{\mathrm{km}}=5000$ VND/km)",
        fontsize=11.5, fontweight="bold", y=1.03,
    )
    fig.tight_layout()
    save_figure(fig, "fig3_e2_tradeoff")

    # Figure 4: dDistance vs dCO2 scatter (all 56 per-instance means)
    fig, ax = plt.subplots(figsize=(7.2, 5.2))
    markers = {"C1": "o", "C2": "s", "R1": "^", "R2": "D", "RC1": "v", "RC2": "P"}

    all_dx = [v["ddistance_pct_mean"] for v in e1["per_instance"].values()]
    all_dy = [v["dco2_em1_pct_mean"] for v in e1["per_instance"].values()]
    lo_lim = min(min(all_dx), min(all_dy)) - 0.6
    hi_lim = max(max(all_dx), max(all_dy), 1.5) + 0.5
    diag = np.linspace(lo_lim, hi_lim, 100)
    ax.plot(diag, diag, ":", color="#777777", lw=1.2, zorder=1, label=r"$\Delta \mathrm{CO}_2 = \Delta \mathrm{Distance}$ (zero load-order gain)")
    ax.axhline(0.0, color="#333333", linestyle="--", lw=1.0, zorder=1)
    ax.axvline(0.0, color="#333333", linestyle="--", lw=1.0, zorder=1)

    for cls in SOLOMON_CLASSES:
        pts = [v for v in e1["per_instance"].values() if v["class"] == cls]
        ax.scatter(
            [p["ddistance_pct_mean"] for p in pts],
            [p["dco2_em1_pct_mean"] for p in pts],
            color=PALETTE[cls], marker=markers[cls], s=48,
            edgecolor="white", linewidth=0.5, zorder=3,
            label=f"{cls} (n={len(pts)})",
        )

    callouts = {
        "C207": (10, 6),
        "R211": (8, -12),
        "R210": (-42, -12),
        "RC104": (6, -12),
        "RC202": (-38, 8),
    }
    for inst_name, offset in callouts.items():
        p = e1["per_instance"][inst_name]
        ax.annotate(
            inst_name,
            xy=(p["ddistance_pct_mean"], p["dco2_em1_pct_mean"]),
            xytext=offset, textcoords="offset points",
            fontsize=8, color=PALETTE["dark"],
            arrowprops={"arrowstyle": "->", "color": PALETTE["muted"], "lw": 0.7},
        )

    ax.set_xlim(lo_lim, hi_lim)
    ax.set_ylim(lo_lim, hi_lim)
    ax.set_xlabel(r"$\Delta \mathrm{Distance}$ (%)  [(M1 $-$ M0) / M0]")
    ax.set_ylabel(r"$\Delta \mathrm{CO}_2$ under EM1 (%)  [(M1 $-$ M0) / M0]")
    ax.set_title(r"E1: Distance Change vs EM1 CO$_2$ Change (56 Instance Means, $\delta = 0.124$)")
    ax.legend(loc="upper left", ncol=2, frameon=True, framealpha=0.92, fontsize=8)
    fig.tight_layout()
    save_figure(fig, "fig4_e1_ddistance_vs_dco2")


def write_summary_md(summary: dict) -> None:
    v = summary["verification"]
    e1 = summary["e1"]
    sens = summary["sensitivity"]
    e2 = summary["e2"]
    e0 = summary["e0_anchor"]

    lines: list[str] = []
    lines.append("# Load-Dependent Emission Experiment (`M1` vs `M0`) — Analysis Summary")
    lines.append("")
    lines.append("Generated deterministically by `analyze.py` using independent Python `gvrp_eval` re-evaluation.")
    lines.append("")

    # 1. Verification
    lines.append("## 1. Independent Re-Evaluation (`gvrp_eval`)")
    lines.append("")
    lines.append("| Dataset | Runs | Bundles | Infeasible | Unassigned | Count Mismatches | Diff > 1e-6 | Max Rel Diff Distance | Max Rel Diff EM0 | Max Rel Diff EM1 |")
    lines.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|")
    for name in ("e1", "e1s", "e2"):
        vd = v["by_dataset"][name]
        mr = vd["max_rel_diff"]
        lines.append(
            f"| `{name}` | {vd['runs']} | {vd['unique_bundles']} | {vd['infeasible_runs']} | "
            f"{vd['unassigned_runs']} | {vd['count_mismatch_runs']} | {vd['rel_diff_gt_1e6_count']} | "
            f"{mr['distance_km']:.3e} | {mr['co2_kg_em0']:.3e} | {mr['co2_kg_em1']:.3e} |"
        )
    lines.append("")
    lines.append(
        f"- **Loud warnings:** {v['total_loud_warnings']} across {v['total_runs']} route sets."
    )
    lines.append(
        "- **Leg sanity warnings:** Every run triggers `LEG_SPEED` warnings (`3600.0 km/h`) because the benchmark mapping sets `1 km = 1000 m` and `1 time unit = 1 s` (`speed = 1 benchmark unit / s`)."
    )
    lines.append("")

    # 2. E0 Anchor
    lines.append("## 2. E0 Solomon Anchor (`C101`, `RC101`)")
    lines.append("")
    lines.append(
        "Note: Published CVRPLIB solutions minimize **vehicles first, then distance** under `trunc1` (1-decimal leg truncation), whereas our `M0_CO2` arm minimizes **distance only** under `exact` untruncated Euclidean distances."
    )
    lines.append("")
    lines.append("| Instance | Published (`trunc1`) | Published Eval (`exact`) | Published Routes | Our `M0_CO2` Best (5 seeds) | Our Best Routes | Our `M0_CO2` Mean (5 seeds) | Gap vs `exact` Best (%) |")
    lines.append("|---|---:|---:|---:|---:|---:|---:|---:|")
    for name in ("C101", "RC101"):
        a = e0[name]
        lines.append(
            f"| `{name}` | {a['published_reported_distance_trunc1']:.1f} | "
            f"{a['published_eval_exact']['distance_units']:.4f} | {a['published_routes']} | "
            f"{a['our_m0_co2_best_of_5_distance_km']:.4f} | {a['our_m0_co2_best_of_5_routes']} | "
            f"{a['our_m0_co2_mean_5_distance_km']:.4f} | {a['gap_best_vs_published_exact_pct']:+.2f}% |"
        )
    lines.append("")

    # 3. E1
    lines.append("## 3. E1 Primary Experiment (`delta = 0.124`, 56 Solomon Instances, 5 Seeds)")
    lines.append("")
    lines.append(
        f"- **Service parity:** `all_feasible = {e1['service_parity']['all_feasible']}`, "
        f"`all_100pct_served = {e1['service_parity']['all_100pct_served']}` (`min_served = {e1['service_parity']['min_served_orders']}/100`)."
    )
    lines.append(
        f"- **t critical values:** hard-coded exact two-sided `t_{{0.975, df}}` (`df=7..11` for classes, `df=55` for `n=56`, `df=279` for `n=280`)."
    )
    lines.append("")
    lines.append("### 3.1 By Instance Mean (`n = 56` independent instances, primary)")
    lines.append("")
    lines.append("| Class | n | dCO2 EM1 Mean (%) | SD (%) | 95% t-CI (%) | Better / Worse / Eq | Sign p | dDistance Mean (%) | dRoutes Mean | dLoadIntensity Mean (%) |")
    lines.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|")
    for cls in list(SOLOMON_CLASSES) + ["ALL"]:
        blk = e1["overall"]["by_instance_mean"] if cls == "ALL" else e1["by_class"][cls]["by_instance_mean"]
        c = blk["dco2_em1_pct"]
        d = blk["ddistance_pct"]
        rt = blk["droutes"]
        li = blk["dco2_load_intensity_pct"]
        lines.append(
            f"| `{cls}` | {c['n']} | {c['mean']:+.3f}% | {c['sd']:.3f}% | "
            f"[{c['ci95_low']:+.3f}%, {c['ci95_high']:+.3f}%] | "
            f"{c['n_better']} / {c['n_worse']} / {c['n_equal']} | {c['sign_test_p']:.4g} | "
            f"{d['mean']:+.3f}% | {rt['mean']:+.3f} | {li['mean']:+.3f}% |"
        )
    lines.append("")

    lines.append("### 3.2 Best-of-5-Seeds per Instance and Arm (`n = 56`)")
    lines.append("")
    lines.append("| Class | n | dCO2 EM1 Mean (%) | SD (%) | 95% t-CI (%) | Better / Worse / Eq | Sign p | dDistance Mean (%) | dLoadIntensity Mean (%) |")
    lines.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|")
    for cls in list(SOLOMON_CLASSES) + ["ALL"]:
        blk = e1["overall"]["best_of_5_seeds"] if cls == "ALL" else e1["by_class"][cls]["best_of_5_seeds"]
        c = blk["dco2_em1_pct"]
        d = blk["ddistance_pct"]
        li = blk["dco2_load_intensity_pct"]
        lines.append(
            f"| `{cls}` | {c['n']} | {c['mean']:+.3f}% | {c['sd']:.3f}% | "
            f"[{c['ci95_low']:+.3f}%, {c['ci95_high']:+.3f}%] | "
            f"{c['n_better']} / {c['n_worse']} / {c['n_equal']} | {c['sign_test_p']:.4g} | "
            f"{d['mean']:+.3f}% | {li['mean']:+.3f}% |"
        )
    lines.append("")

    lines.append("### 3.3 All Paired `(instance, seed)` Runs (`n = 280`)")
    lines.append("")
    lines.append("| Class | n | dCO2 EM1 Mean (%) | SD (%) | 95% t-CI (%) | Better / Worse / Eq | Sign p | dDistance Mean (%) | dCO2 EM0 Mean (%) |")
    lines.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|")
    for cls in list(SOLOMON_CLASSES) + ["ALL"]:
        blk = e1["overall"]["by_paired_run"] if cls == "ALL" else e1["by_class"][cls]["by_paired_run"]
        c = blk["dco2_em1_pct"]
        d = blk["ddistance_pct"]
        e0m = blk["dco2_em0_pct"]
        lines.append(
            f"| `{cls}` | {c['n']} | {c['mean']:+.3f}% | {c['sd']:.3f}% | "
            f"[{c['ci95_low']:+.3f}%, {c['ci95_high']:+.3f}%] | "
            f"{c['n_better']} / {c['n_worse']} / {c['n_equal']} | {c['sign_test_p']:.4g} | "
            f"{d['mean']:+.3f}% | {e0m['mean']:+.3f}% |"
        )
    lines.append("")

    # 4. Sensitivity
    lines.append("## 4. Sensitivity to `delta` (12 Instances × 5 Seeds)")
    lines.append("")
    lines.append("| delta | dCO2 EM1 Mean (n=12) | SD (%) | 95% t-CI (%) | Better / Worse / Eq | Sign p | Best-of-5 Mean (%) | dLoadIntensity Mean (%) |")
    lines.append("|---:|---:|---:|---:|---:|---:|---:|---:|")
    for dval in SENS_DELTAS:
        blk = sens["by_delta"][f"{dval:.3f}"]
        c = blk["by_instance_mean"]["dco2_em1_pct"]
        b = blk["best_of_5_seeds"]["dco2_em1_pct"]
        li = blk["by_instance_mean"]["dco2_load_intensity_pct"]
        lines.append(
            f"| {dval:.3f} | {c['mean']:+.3f}% | {c['sd']:.3f}% | "
            f"[{c['ci95_low']:+.3f}%, {c['ci95_high']:+.3f}%] | "
            f"{c['n_better']} / {c['n_worse']} / {c['n_equal']} | {c['sign_test_p']:.4g} | "
            f"{b['mean']:+.3f}% | {li['mean']:+.3f}% |"
        )
    lines.append("")

    # 5. E2
    lines.append("## 5. E2 Carbon-Money Trade-off (`lambda in {1..1000}`, 12 Instances × 5 Seeds)")
    lines.append("")
    lines.append("| lambda | Spread/c_km | M0 Money (VND) | M0 EM1 CO2 (kg) | M1 Money (VND) | M1 EM1 CO2 (kg) | Paired dCO2 (%) | Ratio-Means dCO2 (%) | Paired dMoney (%) | Ratio-Means dMoney (%) | Agg Abatement (VND/kg) | Trade-off Pairs (Run / Inst) |")
    lines.append("|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|")
    for lam in E2_LAMBDAS:
        bl = e2["by_lambda"][str(lam)]
        agg = bl["aggregate_comparison"]
        pc = bl["paired_by_instance_mean"]["dco2_em1_pct"]
        pm = bl["paired_by_instance_mean"]["dmoney_pct"]
        ab_str = (
            f"{agg['abatement_cost_vnd_per_kg']:,.0f}"
            if agg["abatement_cost_vnd_per_kg"] is not None
            else agg["abatement_status"]
        )
        tr_run = bl["quadrants_by_paired_run"].get("tradeoff_co2_down_money_up", 0)
        tr_inst = bl["quadrants_by_instance_mean"].get("tradeoff_co2_down_money_up", 0)
        lines.append(
            f"| {lam} | {bl['carbon_spread_to_money_ratio']:.4f} | "
            f"{bl['m0']['money_vnd_mean']:,.0f} | {bl['m0']['co2_em1_kg_mean']:.3f} | "
            f"{bl['m1']['money_vnd_mean']:,.0f} | {bl['m1']['co2_em1_kg_mean']:.3f} | "
            f"{pc['mean']:+.3f}% | {agg['dco2_ratio_of_means_pct']:+.3f}% | "
            f"{pm['mean']:+.3f}% | {agg['dmoney_ratio_of_means_pct']:+.3f}% | "
            f"{ab_str} | {tr_run}/60 / {tr_inst}/12 |"
        )
    lines.append("")

    # 6. Full 56-instance E1 table
    lines.append("## 6. Per-Instance E1 Summary (56 Instances)")
    lines.append("")
    lines.append("| Instance | Class | M0 Mean Dist | M1 Mean Dist | dDist Mean (%) | dCO2 EM1 Mean (%) | dLoadInt Mean (%) | Best-5 dCO2 (%) | Best-5 dDist (%) | M0 CV (%) | M1 CV (%) |")
    lines.append("|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|")
    for inst in sorted(e1["per_instance"]):
        p = e1["per_instance"][inst]
        b = p["best_of_5"]
        lines.append(
            f"| `{inst}` | {p['class']} | {p['m0_mean_distance_km']:.3f} | {p['m1_mean_distance_km']:.3f} | "
            f"{p['ddistance_pct_mean']:+.3f}% | {p['dco2_em1_pct_mean']:+.3f}% | "
            f"{p['dco2_load_intensity_pct_mean']:+.3f}% | {b['dco2_em1_pct']:+.3f}% | "
            f"{b['ddistance_pct']:+.3f}% | {p['m0_seed_cv_dist_pct']:.2f}% | {p['m1_seed_cv_dist_pct']:.2f}% |"
        )
    lines.append("")

    (OUT_DIR / "summary.md").write_text("\n".join(lines), encoding="utf-8")


def main() -> None:
    e1_records, v_e1 = evaluate_experiment("e1")
    e1s_records, v_e1s = evaluate_experiment("e1s")
    e2_records, v_e2 = evaluate_experiment("e2")

    all_warnings = v_e1["loud_warnings"] + v_e1s["loud_warnings"] + v_e2["loud_warnings"]
    verification = {
        "total_runs": v_e1["runs"] + v_e1s["runs"] + v_e2["runs"],
        "total_loud_warnings": len(all_warnings),
        "loud_warnings": all_warnings,
        "by_dataset": {
            "e1": {k: v for k, v in v_e1.items() if k != "loud_warnings"},
            "e1s": {k: v for k, v in v_e1s.items() if k != "loud_warnings"},
            "e2": {k: v for k, v in v_e2.items() if k != "loud_warnings"},
        },
    }

    e1_summary = analyze_e1(e1_records)
    sens_summary = analyze_sensitivity(e1_records, e1s_records)
    e2_summary = analyze_e2(e2_records)
    e0_summary = analyze_e0_anchor(e1_summary)

    summary = {
        "t_crit_95_table": {str(k): v for k, v in sorted(T_CRIT_95.items())},
        "verification": verification,
        "e0_anchor": e0_summary,
        "e1": e1_summary,
        "sensitivity": sens_summary,
        "e2": e2_summary,
    }

    summary_path = OUT_DIR / "summary.json"
    summary_path.write_text(
        json.dumps(summary, indent=2, sort_keys=True, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )

    write_summary_md(summary)
    make_figures(summary)

    print(
        f"DONE: evaluated {verification['total_runs']} route sets; "
        f"loud_warnings={verification['total_loud_warnings']}; "
        f"wrote summary.json, summary.md, and 4 PNG/PDF figure pairs to {OUT_DIR}"
    )


if __name__ == "__main__":
    main()
