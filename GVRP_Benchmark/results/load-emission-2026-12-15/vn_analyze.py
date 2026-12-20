"""Independent gvrp_eval re-evaluation, parity verification, and paired statistical
analysis for Vietnam road-network M1 vs M0 experiments (Phase 4C).

Usage (from repository root):
    python GVRP_Benchmark/results/load-emission-2026-12-15/vn_analyze.py \
        --in-dir GVRP_Engine_API/target/vn/out \
        --out-dir GVRP_Benchmark/results/load-emission-2026-12-15

Dependencies: Python 3.12 stdlib, numpy, matplotlib, and local `gvrp_eval`.
"""

from __future__ import annotations

import argparse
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

RESULTS_DIR = Path(__file__).resolve().parent
REPO_ROOT = RESULTS_DIR.parents[2]
EVALUATOR_DIR = REPO_ROOT / "GVRP_Benchmark" / "evaluator"

if str(EVALUATOR_DIR) not in sys.path:
    sys.path.insert(0, str(EVALUATOR_DIR))

from gvrp_eval.evaluate import evaluate  # noqa: E402
from gvrp_eval.model import load_json, parse_instance, parse_route_set  # noqa: E402

# Okabe-Ito colorblind-safe palette
PALETTE = {
    "dco2": "#D55E00",
    "dmoney": "#009E73",
    "ddist": "#0072B2",
    "fleet0": "#0072B2",
    "fleet1": "#D55E00",
    "fleet2": "#009E73",
    "fleet3": "#CC79A7",
    "fleet4": "#E69F00",
    "dark": "#222222",
    "muted": "#666666",
}

T_CRIT_CACHE: dict[int, float] = {
    1: 12.706205,
    2: 4.302653,
    3: 3.182446,
    4: 2.776445,
}


def _t_cdf(t_val: float, df: int) -> float:
    if t_val <= 0.0:
        return 0.5
    n_steps = 400
    h = t_val / n_steps
    log_c = math.lgamma((df + 1.0) / 2.0) - math.lgamma(df / 2.0) - 0.5 * math.log(df * math.pi)
    c = math.exp(log_c)
    exp_pow = -(df + 1.0) / 2.0

    def pdf(x: float) -> float:
        return c * ((1.0 + (x * x) / df) ** exp_pow)

    total = pdf(0.0) + pdf(t_val)
    for k in range(1, n_steps):
        w = 4.0 if k % 2 == 1 else 2.0
        total += w * pdf(k * h)
    return 0.5 + (h / 3.0) * total


def get_t_crit_95(df: int) -> float:
    if df in T_CRIT_CACHE:
        return T_CRIT_CACHE[df]
    lo, hi = 1.9, 15.0
    for _ in range(80):
        mid = 0.5 * (lo + hi)
        if _t_cdf(mid, df) < 0.975:
            lo = mid
        else:
            hi = mid
    val = round(0.5 * (lo + hi), 6)
    T_CRIT_CACHE[df] = val
    return val


def format_lambda_str(val: float) -> str:
    if val.is_integer() and abs(val) < 1e12:
        return str(int(val))
    return str(val)


def summary_stats(values: list[float], tol: float = 1e-12) -> dict:
    n = len(values)
    if n == 0:
        return {
            "n": 0,
            "df": None,
            "t_crit_95": None,
            "mean": None,
            "sd": None,
            "se": None,
            "ci95_low": None,
            "ci95_high": None,
            "median": None,
            "min": None,
            "max": None,
            "n_better": 0,
            "n_worse": 0,
            "n_equal": 0,
            "sign_test_p": None,
        }

    arr = np.asarray(values, dtype=float)
    if not np.all(np.isfinite(arr)):
        raise ValueError("Non-finite value in summary_stats")

    mean = float(np.mean(arr))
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

    if n < 2:
        return {
            "n": n,
            "df": 0,
            "t_crit_95": None,
            "mean": mean,
            "sd": None,
            "se": None,
            "ci95_low": None,
            "ci95_high": None,
            "median": float(np.median(arr)),
            "min": float(np.min(arr)),
            "max": float(np.max(arr)),
            "n_better": n_better,
            "n_worse": n_worse,
            "n_equal": n_equal,
            "sign_test_p": float(sign_p),
        }

    sd = float(np.std(arr, ddof=1))
    se = sd / math.sqrt(n)
    df = n - 1
    t_crit = get_t_crit_95(df)
    ci_half = t_crit * se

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


def _safe_pct_diff(v1: float, v0: float) -> float:
    if v0 == 0.0:
        if v1 == 0.0:
            return 0.0
        return math.copysign(math.inf, v1)
    return (v1 - v0) / v0 * 100.0


def verify_legs_against_matrix(bundle_raw: dict, rs_obj, inst_name: str, fleet: str, arm: str, seed: int) -> list[dict]:
    """Check every route leg (distance_m, time_s) against bundle matrices."""
    dist_m = bundle_raw.get("distance_m")
    time_s = bundle_raw.get("time_s")
    if dist_m is None or time_s is None:
        return [{"code": "MISSING_BUNDLE_MATRIX", "instance": inst_name, "fleet": fleet, "arm": arm, "seed": seed}]

    node_idx_by_order = {
        str(o["id"]): int(o["node_index"])
        for o in bundle_raw.get("orders", [])
        if "node_index" in o
    }
    if len(node_idx_by_order) != len(bundle_raw.get("orders", [])):
        return [{"code": "MISSING_NODE_INDEX", "instance": inst_name, "fleet": fleet, "arm": arm, "seed": seed}]

    mismatches = []
    for r_idx, route in enumerate(rs_obj.routes):
        prev_idx = 0
        for l_idx, stop_id in enumerate(route.stops):
            cur_idx = node_idx_by_order[stop_id]
            leg = route.legs[l_idx]
            exp_d = float(dist_m[prev_idx][cur_idx])
            exp_t = float(time_s[prev_idx][cur_idx])
            if abs(leg.distance_m - exp_d) > 1e-6 or abs(leg.time_s - exp_t) > 1e-6:
                mismatches.append({
                    "code": "LEG_MATRIX_MISMATCH",
                    "instance": inst_name,
                    "fleet": fleet,
                    "arm": arm,
                    "seed": seed,
                    "route_index": r_idx,
                    "leg_index": l_idx,
                    "leg_d": leg.distance_m,
                    "matrix_d": exp_d,
                    "leg_t": leg.time_s,
                    "matrix_t": exp_t,
                })
            prev_idx = cur_idx
        ret_leg = route.legs[-1]
        exp_d = float(dist_m[prev_idx][0])
        exp_t = float(time_s[prev_idx][0])
        if abs(ret_leg.distance_m - exp_d) > 1e-6 or abs(ret_leg.time_s - exp_t) > 1e-6:
            mismatches.append({
                "code": "LEG_MATRIX_MISMATCH",
                "instance": inst_name,
                "fleet": fleet,
                "arm": arm,
                "seed": seed,
                "route_index": r_idx,
                "leg_index": len(route.stops),
                "leg_d": ret_leg.distance_m,
                "matrix_d": exp_d,
                "leg_t": ret_leg.time_s,
                "matrix_t": exp_t,
            })
    return mismatches


def evaluate_directories(in_dirs: list[Path]) -> tuple[list[dict], dict]:
    bundle_cache: dict[tuple[Path, str, str], tuple[object, dict]] = {}
    records: list[dict] = []
    loud_warnings: list[dict] = []
    infeasible_count = 0
    unassigned_runs_count = 0
    count_mismatch_count = 0
    rel_diff_exceeded_count = 0
    leg_matrix_mismatch_count = 0
    max_rel_diff = {
        "distance_km": 0.0,
        "co2_kg_em0": 0.0,
        "co2_kg_em1": 0.0,
        "money_cost_vnd": 0.0,
    }
    leg_warnings_by_code: Counter[str] = Counter()

    for exp_dir in in_dirs:
        csv_path = exp_dir / "results.csv"
        if not csv_path.is_file():
            raise FileNotFoundError(f"Missing results.csv in {exp_dir}")

        with open(csv_path, encoding="utf-8") as fh:
            lines = [ln for ln in fh if ln.strip() and not ln.lstrip().startswith("#")]
        rows = list(csv.DictReader(lines))

        for row in rows:
            inst_name = row["instance"]
            fleet = row["fleet"]
            n_orders = int(row["n_orders"])
            arm = row["arm"]
            lam_val = float(row["lambda"])
            lam_str = format_lambda_str(lam_val)
            seed = int(row["seed"])

            bkey = (exp_dir, inst_name, fleet)
            if bkey not in bundle_cache:
                bpath = exp_dir / "bundles" / f"{inst_name}_{fleet}.json"
                if not bpath.is_file():
                    raise FileNotFoundError(f"Missing bundle: {bpath}")
                raw_bundle = load_json(bpath)
                bundle_cache[bkey] = (parse_instance(raw_bundle), raw_bundle)
            inst_obj, raw_bundle = bundle_cache[bkey]

            rpath = exp_dir / "routes" / f"{inst_name}_{fleet}_{arm}_seed{seed}.json"
            if not rpath.is_file():
                raise FileNotFoundError(f"Missing route file: {rpath}")
            rs_obj = parse_route_set(load_json(rpath))
            ev = evaluate(inst_obj, rs_obj)
            m = ev["metrics"]

            leg_mismatches = verify_legs_against_matrix(raw_bundle, rs_obj, inst_name, fleet, arm, seed)
            if leg_mismatches:
                leg_matrix_mismatch_count += len(leg_mismatches)
                for mm in leg_mismatches:
                    print(f"LOUD WARNING: {mm}")
                    loud_warnings.append(mm)

            total_orders = int(m["served_orders"]) + int(m["unserved_orders"])
            feasible = bool(m["feasible"])
            unserved = int(m["unserved_orders"])
            vehicles_used = int(m["vehicles_used"])
            csv_routes = int(row["routes"])
            csv_unassigned = int(row["unassigned"])

            if not feasible:
                infeasible_count += 1
                msg = (
                    f"LOUD WARNING: INFEASIBLE {inst_name} fleet={fleet} {arm} seed={seed} "
                    f"violations={ev['violations']}"
                )
                print(msg)
                loud_warnings.append({
                    "type": "INFEASIBLE",
                    "instance": inst_name,
                    "fleet": fleet,
                    "arm": arm,
                    "seed": seed,
                    "detail": ev["violations"],
                })

            if unserved > 0:
                unassigned_runs_count += 1
                print(
                    f"INFO: UNASSIGNED in {inst_name} fleet={fleet} {arm} seed={seed}: "
                    f"unserved={unserved}/{total_orders}"
                )

            if vehicles_used != csv_routes or unserved != csv_unassigned:
                count_mismatch_count += 1
                msg = (
                    f"LOUD WARNING: COUNT MISMATCH {inst_name} fleet={fleet} {arm} seed={seed} "
                    f"py=({vehicles_used},{unserved}) csv=({csv_routes},{csv_unassigned})"
                )
                print(msg)
                loud_warnings.append({
                    "type": "COUNT_MISMATCH",
                    "instance": inst_name,
                    "fleet": fleet,
                    "arm": arm,
                    "seed": seed,
                    "py_routes": vehicles_used,
                    "csv_routes": csv_routes,
                    "py_unserved": unserved,
                    "csv_unassigned": csv_unassigned,
                })

            for py_key, csv_key, out_key in (
                ("distance_km", "distance_km", "distance_km"),
                ("co2_kg_em0", "co2_em0_kg", "co2_kg_em0"),
                ("co2_kg_em1", "co2_em1_kg", "co2_kg_em1"),
                ("total_cost_vnd", "money_cost_vnd", "money_cost_vnd"),
            ):
                py_val = float(m[py_key])
                java_val = float(row[csv_key])
                denom = max(abs(py_val), abs(java_val), 1e-15)
                rel_diff = 0.0 if (py_val == 0.0 and java_val == 0.0) else abs(py_val - java_val) / denom
                if rel_diff > max_rel_diff[out_key]:
                    max_rel_diff[out_key] = rel_diff
                if rel_diff > 1e-6:
                    rel_diff_exceeded_count += 1
                    msg = (
                        f"LOUD WARNING: PARITY DIFF > 1e-6 {inst_name} fleet={fleet} {arm} seed={seed} "
                        f"metric={out_key} py={py_val:.12f} java={java_val:.12f} rel_diff={rel_diff:.3e}"
                    )
                    print(msg)
                    loud_warnings.append({
                        "type": "DIFF_GT_1E_6",
                        "instance": inst_name,
                        "fleet": fleet,
                        "arm": arm,
                        "seed": seed,
                        "metric": out_key,
                        "py": py_val,
                        "java": java_val,
                        "rel_diff": rel_diff,
                    })

            if int(m["leg_warnings_total"]) > 0:
                for code, cnt in m["leg_warnings_by_code"].items():
                    leg_warnings_by_code[code] += int(cnt)

            records.append({
                "instance": inst_name,
                "fleet": fleet,
                "n_orders": n_orders,
                "arm": arm,
                "arm_family": "M1" if arm.startswith("M1_") else "M0",
                "delta_label": row["delta"],
                "lambda": lam_val,
                "lambda_str": lam_str,
                "seed": seed,
                "iterations": int(row["iterations"]),
                "feasible": feasible,
                "violations_total": int(m["violations_total"]),
                "violations_by_code": dict(m["violations_by_code"]),
                "served_orders": int(m["served_orders"]),
                "total_orders": total_orders,
                "unserved_orders": unserved,
                "delivered_demand": float(m["delivered_demand"]),
                "total_demand": float(m["total_demand"]),
                "vehicles_used": vehicles_used,
                "distance_km": float(m["distance_km"]),
                "co2_kg_em0": float(m["co2_kg_em0"]),
                "co2_kg_em1": float(m["co2_kg_em1"]),
                "money_cost_vnd": float(m["total_cost_vnd"]),
                "fixed_cost_vnd": float(m["fixed_cost_vnd"]),
                "distance_cost_vnd": float(m["distance_cost_vnd"]),
                "time_cost_vnd": float(m["time_cost_vnd"]),
                "route_duration_h": float(m["route_duration_h"]),
                "java_objective": float(row["objective"]),
                "runtime_s": float(row["runtime_s"]),
            })

    verif = {
        "runs": len(records),
        "unique_bundles": len(bundle_cache),
        "infeasible_runs": infeasible_count,
        "unassigned_runs": unassigned_runs_count,
        "count_mismatch_runs": count_mismatch_count,
        "leg_matrix_mismatches": leg_matrix_mismatch_count,
        "rel_diff_gt_1e6_count": rel_diff_exceeded_count,
        "max_rel_diff": max_rel_diff,
        "leg_warnings_by_code": dict(leg_warnings_by_code),
        "loud_warnings_count": len(loud_warnings),
        "loud_warnings": loud_warnings,
    }
    return records, verif


def pair_metrics(r0: dict, r1: dict) -> dict:
    dco2_em1_pct = _safe_pct_diff(r1["co2_kg_em1"], r0["co2_kg_em1"])
    dmoney_pct = _safe_pct_diff(r1["money_cost_vnd"], r0["money_cost_vnd"])
    ddist_pct = _safe_pct_diff(r1["distance_km"], r0["distance_km"])
    dco2_em0_pct = _safe_pct_diff(r1["co2_kg_em0"], r0["co2_kg_em0"])
    dvehicles = float(r1["vehicles_used"] - r0["vehicles_used"])
    i0 = (r0["co2_kg_em1"] / r0["distance_km"]) if r0["distance_km"] > 0 else 0.0
    i1 = (r1["co2_kg_em1"] / r1["distance_km"]) if r1["distance_km"] > 0 else 0.0
    dload_int_pct = _safe_pct_diff(i1, i0)
    return {
        "dco2_em1_pct": dco2_em1_pct,
        "dmoney_pct": dmoney_pct,
        "ddistance_pct": ddist_pct,
        "dco2_em0_pct": dco2_em0_pct,
        "dvehicles": dvehicles,
        "dco2_load_intensity_pct": dload_int_pct,
        "delta_co2_em1_kg": r1["co2_kg_em1"] - r0["co2_kg_em1"],
        "delta_money_vnd": r1["money_cost_vnd"] - r0["money_cost_vnd"],
        "delta_distance_km": r1["distance_km"] - r0["distance_km"],
    }


def aggregate_paired_block(rows: list[dict], metric_keys: tuple[str, ...]) -> dict:
    return {k: summary_stats([r[k] for r in rows]) for k in metric_keys}


def analyze_paired(records: list[dict]) -> dict:
    metric_keys = (
        "dco2_em1_pct",
        "dmoney_pct",
        "ddistance_pct",
        "dvehicles",
        "dco2_em0_pct",
        "dco2_load_intensity_pct",
        "delta_co2_em1_kg",
        "delta_money_vnd",
        "delta_distance_km",
    )

    by_key: dict[tuple[str, str, str, int, str], dict] = {}
    for r in records:
        k = (r["fleet"], r["lambda_str"], r["instance"], r["seed"], r["arm_family"])
        by_key[k] = r

    pair_keys = sorted(
        {(r["fleet"], r["lambda_str"], r["instance"], r["seed"]) for r in records},
        key=lambda x: (x[0], float(x[1]), x[2], x[3]),
    )

    all_pairs: list[dict] = []
    included_pairs: list[dict] = []
    excluded_pairs: list[dict] = []

    for fleet, lam_str, inst, seed in pair_keys:
        r0 = by_key.get((fleet, lam_str, inst, seed, "M0"))
        r1 = by_key.get((fleet, lam_str, inst, seed, "M1"))
        if r0 is None or r1 is None:
            excluded_pairs.append({
                "fleet": fleet,
                "lambda_str": lam_str,
                "instance": inst,
                "seed": seed,
                "reason": "MISSING_ARM",
                "m0_present": r0 is not None,
                "m1_present": r1 is not None,
            })
            continue

        reasons = []
        if not r0["feasible"]:
            reasons.append("M0_INFEASIBLE")
        if not r1["feasible"]:
            reasons.append("M1_INFEASIBLE")
        if r0["unserved_orders"] > 0:
            reasons.append(f"M0_UNSERVED({r0['unserved_orders']})")
        if r1["unserved_orders"] > 0:
            reasons.append(f"M1_UNSERVED({r1['unserved_orders']})")

        pm = pair_metrics(r0, r1)
        pair_rec = {
            "fleet": fleet,
            "lambda": r0["lambda"],
            "lambda_str": lam_str,
            "instance": inst,
            "n_orders": r0["n_orders"],
            "seed": seed,
            "total_orders": r0["total_orders"],
            "total_demand": r0["total_demand"],
            "m0_served_orders": r0["served_orders"],
            "m1_served_orders": r1["served_orders"],
            "m0_delivered_demand": r0["delivered_demand"],
            "m1_delivered_demand": r1["delivered_demand"],
            "m0_feasible": r0["feasible"],
            "m1_feasible": r1["feasible"],
            "m0_co2_em1_kg": r0["co2_kg_em1"],
            "m1_co2_em1_kg": r1["co2_kg_em1"],
            "m0_money_vnd": r0["money_cost_vnd"],
            "m1_money_vnd": r1["money_cost_vnd"],
            "m0_distance_km": r0["distance_km"],
            "m1_distance_km": r1["distance_km"],
            "m0_vehicles": r0["vehicles_used"],
            "m1_vehicles": r1["vehicles_used"],
            "included": len(reasons) == 0,
            "exclude_reasons": reasons,
            **pm,
        }
        all_pairs.append(pair_rec)
        if reasons:
            excluded_pairs.append(pair_rec)
        else:
            included_pairs.append(pair_rec)

    groups = sorted(
        {(r["fleet"], r["lambda_str"]) for r in records},
        key=lambda x: (x[0], float(x[1])),
    )

    by_fleet_lambda: list[dict] = []
    for fleet, lam_str in groups:
        grp_all = [p for p in all_pairs if p["fleet"] == fleet and p["lambda_str"] == lam_str]
        grp_inc = [p for p in included_pairs if p["fleet"] == fleet and p["lambda_str"] == lam_str]
        grp_exc = [p for p in grp_all if not p["included"]]

        inst_names = sorted({p["instance"] for p in grp_inc})
        inst_means: list[dict] = []
        for inst in inst_names:
            ip = [p for p in grp_inc if p["instance"] == inst]
            row = {
                "instance": inst,
                "n_orders": ip[0]["n_orders"],
                "n_seeds_included": len(ip),
            }
            for k in metric_keys:
                row[k] = float(np.mean([p[k] for p in ip]))
            inst_means.append(row)

        sizes = sorted({p["n_orders"] for p in grp_all})
        by_size: dict[str, dict] = {}
        for sz in sizes:
            sz_all = [p for p in grp_all if p["n_orders"] == sz]
            sz_inc = [p for p in grp_inc if p["n_orders"] == sz]
            sz_inst_means = [im for im in inst_means if im["n_orders"] == sz]
            by_size[str(sz)] = {
                "n_orders": sz,
                "total_pairs": len(sz_all),
                "included_pairs": len(sz_inc),
                "excluded_pairs": len(sz_all) - len(sz_inc),
                "by_paired_run": aggregate_paired_block(sz_inc, metric_keys),
                "by_instance_mean": aggregate_paired_block(sz_inst_means, metric_keys),
            }

        lam_val = float(lam_str)
        by_fleet_lambda.append({
            "fleet": fleet,
            "lambda": lam_val,
            "lambda_str": lam_str,
            "total_pairs": len(grp_all),
            "included_pairs": len(grp_inc),
            "excluded_pairs": len(grp_exc),
            "overall": {
                "by_paired_run": aggregate_paired_block(grp_inc, metric_keys),
                "by_instance_mean": aggregate_paired_block(inst_means, metric_keys),
            },
            "by_size": by_size,
            "per_instance_mean": inst_means,
        })

    return {
        "total_pairs": len(all_pairs),
        "included_pairs": len(included_pairs),
        "excluded_pairs_count": len(excluded_pairs),
        "excluded_pairs": excluded_pairs,
        "by_fleet_lambda": by_fleet_lambda,
        "all_pairs": all_pairs,
    }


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
        "legend.fontsize": 8.0,
        "axes.spines.top": False,
        "axes.spines.right": False,
        "axes.grid": True,
        "grid.alpha": 0.25,
        "grid.linestyle": "--",
        "figure.facecolor": "white",
        "axes.facecolor": "white",
        "savefig.facecolor": "white",
    })


def make_figure(summary: dict, out_dir: Path) -> None:
    configure_matplotlib()
    groups = summary["paired"]["by_fleet_lambda"]

    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(12.6, 4.6))

    if not groups:
        for ax, title in ((ax1, "A. M1 vs M0 Paired Effects"), (ax2, "B. dCO2 (EM1) Across Lambda")):
            ax.text(0.5, 0.5, "No paired runs available", ha="center", va="center", transform=ax.transAxes)
            ax.set_title(title)
        fig.tight_layout()
        fig.savefig(out_dir / "fig6_vn.png", dpi=200, bbox_inches="tight")
        fig.savefig(out_dir / "fig6_vn.pdf", bbox_inches="tight")
        plt.close(fig)
        return

    # Panel A: Grouped bars per (fleet, lambda) using by_paired_run (always populated even for n=1)
    x = np.arange(len(groups), dtype=float)
    bw = 0.25
    metrics_a = [
        (r"$\Delta \mathrm{CO}_2$ (EM1)", "dco2_em1_pct", PALETTE["dco2"]),
        (r"$\Delta \mathrm{Money}$", "dmoney_pct", PALETTE["dmoney"]),
        (r"$\Delta \mathrm{Distance}$", "ddistance_pct", PALETTE["ddist"]),
    ]

    for idx, (label, mkey, color) in enumerate(metrics_a):
        off = (idx - 1) * bw
        vals = []
        err_lo = []
        err_hi = []
        valid_x = []
        for g_idx, g in enumerate(groups):
            st = g["overall"]["by_paired_run"][mkey]
            if st["mean"] is None:
                continue
            valid_x.append(x[g_idx] + off)
            vals.append(st["mean"])
            if st["ci95_low"] is not None:
                err_lo.append(st["mean"] - st["ci95_low"])
                err_hi.append(st["ci95_high"] - st["mean"])
            else:
                err_lo.append(0.0)
                err_hi.append(0.0)
        if valid_x:
            ax1.bar(valid_x, vals, width=bw * 0.92, color=color, alpha=0.88, label=label, zorder=3)
            if any(e > 0 for e in err_lo) or any(e > 0 for e in err_hi):
                ax1.errorbar(
                    valid_x, vals, yerr=[err_lo, err_hi], fmt="none",
                    ecolor="#222222", elinewidth=1.0, capsize=3, zorder=4,
                )

    ax1.axhline(0.0, color="#333333", linestyle="--", lw=1.0, zorder=2)
    ax1.set_xticks(x)
    ax1.set_xticklabels([
        f"{g['fleet']}\nλ={g['lambda_str']} (n={g['included_pairs']}/{g['total_pairs']})"
        for g in groups
    ])
    ax1.set_ylabel("Paired change (%) [(M1 − M0) / M0]")
    ax1.set_title("A. M1 vs M0 Paired Effects by Fleet & λ")
    ax1.legend(loc="best", frameon=True, framealpha=0.92)

    # Panel B: dCO2 (EM1) across lambda per (fleet, size)
    fleets = sorted({g["fleet"] for g in groups})
    sizes = sorted({int(sz) for g in groups for sz in g["by_size"]})
    series_colors = [PALETTE["fleet0"], PALETTE["fleet1"], PALETTE["fleet2"], PALETTE["fleet3"], PALETTE["fleet4"]]
    markers = ["o", "s", "^", "D", "v"]

    s_idx = 0
    for fleet in fleets:
        for sz in sizes:
            pts_lam = []
            pts_mean = []
            pts_lo = []
            pts_hi = []
            for g in groups:
                if g["fleet"] != fleet or str(sz) not in g["by_size"]:
                    continue
                st = g["by_size"][str(sz)]["by_paired_run"]["dco2_em1_pct"]
                if st["mean"] is None:
                    continue
                pts_lam.append(g["lambda"])
                pts_mean.append(st["mean"])
                pts_lo.append(st["mean"] - st["ci95_low"] if st["ci95_low"] is not None else 0.0)
                pts_hi.append(st["ci95_high"] - st["mean"] if st["ci95_high"] is not None else 0.0)
            if not pts_lam:
                continue
            col = series_colors[s_idx % len(series_colors)]
            mk = markers[s_idx % len(markers)]
            s_idx += 1
            order = np.argsort(pts_lam)
            lx = [pts_lam[k] for k in order]
            ly = [pts_mean[k] for k in order]
            elo = [pts_lo[k] for k in order]
            ehi = [pts_hi[k] for k in order]
            lbl = f"{fleet}, N={sz}"
            if any(e > 0 for e in elo) or any(e > 0 for e in ehi):
                ax2.errorbar(lx, ly, yerr=[elo, ehi], fmt=f"-{mk}", color=col, capsize=3.5, lw=1.6, ms=6, label=lbl, zorder=3)
            else:
                ax2.plot(lx, ly, f"-{mk}", color=col, lw=1.6, ms=6, label=lbl, zorder=3)

    all_lams = sorted({g["lambda"] for g in groups if g["lambda"] > 0})
    if len(all_lams) >= 2 and max(all_lams) / min(all_lams) >= 10.0:
        ax2.set_xscale("log")
    if all_lams:
        ax2.set_xticks(all_lams)
        ax2.set_xticklabels([format_lambda_str(v) for v in all_lams])
    ax2.axhline(0.0, color="#333333", linestyle="--", lw=1.0, zorder=2)
    ax2.set_xlabel(r"Carbon weight $\lambda$")
    ax2.set_ylabel(r"$\Delta \mathrm{CO}_2$ under EM1 (%) [(M1 − M0) / M0]")
    ax2.set_title(r"B. $\Delta \mathrm{CO}_2$ (EM1) Across $\lambda$ by Fleet & Size")
    if s_idx > 0:
        ax2.legend(loc="best", frameon=True, framealpha=0.92)

    fig.suptitle("Vietnam Road-Network M1 vs M0 Evaluation (gvrp_eval EM1)", fontsize=11.5, fontweight="bold", y=1.02)
    fig.tight_layout()
    fig.savefig(out_dir / "fig6_vn.png", dpi=200, bbox_inches="tight")
    fig.savefig(out_dir / "fig6_vn.pdf", bbox_inches="tight")
    plt.close(fig)


def _fmt_num(val: float | None, fmt: str) -> str:
    return "n/a" if val is None else format(val, fmt)


def _fmt_pct(val: float | None, fmt: str) -> str:
    return "n/a" if val is None else f"{format(val, fmt)}%"


def _fmt_ci(st: dict) -> str:
    if st["ci95_low"] is None:
        return "n/a (n<2)"
    return f"[{st['ci95_low']:+.3f}%, {st['ci95_high']:+.3f}%]"


def write_summary_md(summary: dict, out_dir: Path) -> None:
    v = summary["verification"]
    paired = summary["paired"]

    lines: list[str] = []
    lines.append("# Vietnam Road-Network Emission Experiment (`M1` vs `M0`) — Analysis Summary")
    lines.append("")
    lines.append("Generated by `vn_analyze.py` using independent `gvrp_eval` (`EM1-load-linear-v1`) re-evaluation.")
    lines.append("")

    lines.append("## 1. Independent Re-Evaluation & Java-vs-Python Parity (`gvrp_eval`)")
    lines.append("")
    lines.append(
        f"- **Runs evaluated:** {v['runs']} across {v['unique_bundles']} bundle(s) | "
        f"`infeasible_runs = {v['infeasible_runs']}`, `unassigned_runs = {v['unassigned_runs']}`, "
        f"`count_mismatches = {v['count_mismatch_runs']}`, "
        f"`leg_matrix_mismatches = {v['leg_matrix_mismatches']}`, "
        f"`diff > 1e-6 = {v['rel_diff_gt_1e6_count']}`"
    )
    mr = v["max_rel_diff"]
    lines.append(
        f"- **Max relative diff (Java vs Python):** `distance_km = {mr['distance_km']:.3e}`, "
        f"`co2_em0 = {mr['co2_kg_em0']:.3e}`, `co2_em1 = {mr['co2_kg_em1']:.3e}`, "
        f"`money_cost_vnd = {mr['money_cost_vnd']:.3e}`"
    )
    lines.append(f"- **Leg sanity warnings (`gvrp_eval`):** `{v['leg_warnings_by_code']}`")
    lines.append("")

    lines.append("## 2. Service Parity & Excluded Pairs")
    lines.append("")
    lines.append(
        f"- **Total `(instance, fleet, lambda, seed)` pairs:** {paired['total_pairs']} | "
        f"**Included (100% served & feasible on both arms):** {paired['included_pairs']} | "
        f"**Excluded from paired means:** {paired['excluded_pairs_count']}"
    )
    lines.append("")
    if paired["excluded_pairs"]:
        lines.append("| Instance | Fleet | Lambda | Seed | M0 Served | M1 Served | M0 Demand | M1 Demand | Reasons |")
        lines.append("|---|---|---:|---:|---:|---:|---:|---:|---|")
        for ep in paired["excluded_pairs"]:
            lines.append(
                f"| `{ep.get('instance')}` | `{ep.get('fleet')}` | {ep.get('lambda_str')} | {ep.get('seed')} | "
                f"{ep.get('m0_served_orders', 'n/a')}/{ep.get('total_orders', 'n/a')} | "
                f"{ep.get('m1_served_orders', 'n/a')}/{ep.get('total_orders', 'n/a')} | "
                f"{_fmt_num(ep.get('m0_delivered_demand'), '.1f')} | "
                f"{_fmt_num(ep.get('m1_delivered_demand'), '.1f')} | "
                f"`{ep.get('exclude_reasons', ep.get('reason'))}` |"
            )
        lines.append("")

    lines.append("## 3. Paired `M1` vs `M0` Results per `(fleet, lambda)` — Overall (by Paired Run)")
    lines.append("")
    lines.append("| Fleet | Lambda | Included / Total | dCO2 EM1 Mean (%) | SD (%) | 95% t-CI (%) | Better / Worse / Eq | Sign p | dMoney Mean (%) | dDistance Mean (%) | dVehicles Mean |")
    lines.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|")
    for g in paired["by_fleet_lambda"]:
        blk = g["overall"]["by_paired_run"]
        c = blk["dco2_em1_pct"]
        m = blk["dmoney_pct"]
        d = blk["ddistance_pct"]
        vh = blk["dvehicles"]
        lines.append(
            f"| `{g['fleet']}` | {g['lambda_str']} | {g['included_pairs']} / {g['total_pairs']} | "
            f"{_fmt_pct(c['mean'], '+.3f')} | {_fmt_pct(c['sd'], '.3f')} | {_fmt_ci(c)} | "
            f"{c['n_better']} / {c['n_worse']} / {c['n_equal']} | {_fmt_num(c['sign_test_p'], '.4g')} | "
            f"{_fmt_pct(m['mean'], '+.3f')} | {_fmt_pct(d['mean'], '+.3f')} | {_fmt_num(vh['mean'], '+.3f')} |"
        )
    lines.append("")

    lines.append("## 4. Paired `M1` vs `M0` Results per `(fleet, lambda, n_orders)`")
    lines.append("")
    lines.append("| Fleet | Lambda | n_orders | Included / Total | dCO2 EM1 Mean (%) | 95% t-CI (%) | Better / Worse / Eq | Sign p | dMoney Mean (%) | dDistance Mean (%) | dVehicles Mean |")
    lines.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|")
    for g in paired["by_fleet_lambda"]:
        for sz_key, sz_blk in g["by_size"].items():
            blk = sz_blk["by_paired_run"]
            c = blk["dco2_em1_pct"]
            m = blk["dmoney_pct"]
            d = blk["ddistance_pct"]
            vh = blk["dvehicles"]
            lines.append(
                f"| `{g['fleet']}` | {g['lambda_str']} | {sz_key} | "
                f"{sz_blk['included_pairs']} / {sz_blk['total_pairs']} | "
                f"{_fmt_pct(c['mean'], '+.3f')} | {_fmt_ci(c)} | "
                f"{c['n_better']} / {c['n_worse']} / {c['n_equal']} | {_fmt_num(c['sign_test_p'], '.4g')} | "
                f"{_fmt_pct(m['mean'], '+.3f')} | {_fmt_pct(d['mean'], '+.3f')} | {_fmt_num(vh['mean'], '+.3f')} |"
            )
    lines.append("")

    lines.append("## 5. Per-Pair Detail")
    lines.append("")
    lines.append("| Instance | n_orders | Fleet | Lambda | Seed | Included | M0 Served | M1 Served | M0 CO2 EM1 (kg) | M1 CO2 EM1 (kg) | dCO2 (%) | M0 Money (VND) | M1 Money (VND) | dMoney (%) | dDist (%) | dVeh |")
    lines.append("|---|---:|---|---:|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|")
    for p in paired["all_pairs"]:
        lines.append(
            f"| `{p['instance']}` | {p['n_orders']} | `{p['fleet']}` | {p['lambda_str']} | {p['seed']} | "
            f"{p['included']} | {p['m0_served_orders']}/{p['total_orders']} | {p['m1_served_orders']}/{p['total_orders']} | "
            f"{p['m0_co2_em1_kg']:.4f} | {p['m1_co2_em1_kg']:.4f} | {p['dco2_em1_pct']:+.3f}% | "
            f"{p['m0_money_vnd']:,.2f} | {p['m1_money_vnd']:,.2f} | {p['dmoney_pct']:+.3f}% | "
            f"{p['ddistance_pct']:+.3f}% | {p['dvehicles']:+.0f} |"
        )
    lines.append("")

    (out_dir / "vn_summary.md").write_text("\n".join(lines), encoding="utf-8")


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Analyze VN road-network M1 vs M0 runs using gvrp_eval.")
    parser.add_argument(
        "--in-dir",
        nargs="+",
        default=[str(REPO_ROOT / "GVRP_Engine_API" / "target" / "vn" / "out")],
        help="One or more experiment output directories containing results.csv, bundles/, routes/.",
    )
    parser.add_argument(
        "--out-dir",
        default=str(RESULTS_DIR),
        help="Directory where vn_summary.json, vn_summary.md, and fig6_vn.{png,pdf} are written.",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> None:
    args = parse_args(argv)
    in_dirs = [Path(p).resolve() for p in args.in_dir]
    out_dir = Path(args.out_dir).resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    records, verification = evaluate_directories(in_dirs)
    paired = analyze_paired(records)

    summary = {
        "in_dirs": [str(d) for d in in_dirs],
        "verification": verification,
        "paired": paired,
    }

    (out_dir / "vn_summary.json").write_text(
        json.dumps(summary, indent=2, sort_keys=True, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )
    write_summary_md(summary, out_dir)
    make_figure(summary, out_dir)

    mr = verification["max_rel_diff"]
    print(
        f"DONE: evaluated {verification['runs']} runs ({paired['included_pairs']}/{paired['total_pairs']} pairs included); "
        f"loud_warnings={verification['loud_warnings_count']}; "
        f"max_rel_diff=(dist:{mr['distance_km']:.3e}, em0:{mr['co2_kg_em0']:.3e}, "
        f"em1:{mr['co2_kg_em1']:.3e}, money:{mr['money_cost_vnd']:.3e}); "
        f"wrote vn_summary.json, vn_summary.md, fig6_vn.png/pdf to {out_dir}"
    )


if __name__ == "__main__":
    main()
