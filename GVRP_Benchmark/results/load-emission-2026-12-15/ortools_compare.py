"""Independent re-evaluation, rounding-bound check, and 4-way comparison for OR-Tools runs.

Usage (from repository root):
    python GVRP_Benchmark/results/load-emission-2026-12-15/ortools_compare.py <ortools_out_dir>
    python GVRP_Benchmark/results/load-emission-2026-12-15/ortools_compare.py <ortools_out_dir> --out-dir <dir>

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
DEFAULT_BUNDLES_DIR = REPO_ROOT / "GVRP_Engine_API" / "target" / "exp" / "e1" / "bundles"
EVALUATOR_DIR = REPO_ROOT / "GVRP_Benchmark" / "evaluator"

if str(EVALUATOR_DIR) not in sys.path:
    sys.path.insert(0, str(EVALUATOR_DIR))

from gvrp_eval.evaluate import evaluate  # noqa: E402
from gvrp_eval.model import load_json, parse_instance, parse_route_set  # noqa: E402

SOLOMON_CLASSES = ("C1", "C2", "R1", "R2", "RC1", "RC2")
TWO_SERIES_CLASSES = ("C2", "R2", "RC2")
SEEDS = (1, 2, 3, 4, 5)
DEFAULT_DIST_SCALE_S = 1000.0
DEFAULT_COEFF_SCALE_K = 20.0
DEFAULT_FIRST_SOLUTION = "PATH_CHEAPEST_ARC"
S_CONVERSION = 1_000_000.0  # m -> km (1e3) and g -> kg (1e3)

# Exact two-sided 95% Student-t critical values (t_{0.975, df}), matching analyze.py.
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
    26: 2.055529,
    39: 2.022691,
    44: 2.015368,
    54: 2.004879,
    55: 2.004045,
    59: 2.000995,
    134: 1.977826,
    279: 1.968503,
}

# Okabe-Ito colorblind-safe palette (same as analyze.py)
PALETTE = {
    "jsprit_m0": "#0072B2",
    "jsprit_m1": "#56B4E9",
    "jsprit10k_m0": "#009E73",
    "jsprit10k_m1": "#CC79A7",
    "ort_m0": "#E69F00",
    "ort_m1": "#D55E00",
    "ort_m0_ws": "#882255",
    "ort_m1_ws": "#332288",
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


def _t_cdf(t_val: float, df: int) -> float:
    """Two-sided helper: exact composite Simpson integration of Student-t PDF on [0, t_val]."""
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
    if df in T_CRIT_95:
        return T_CRIT_95[df]
    lo, hi = 1.9, 15.0
    for _ in range(80):
        mid = 0.5 * (lo + hi)
        if _t_cdf(mid, df) < 0.975:
            lo = mid
        else:
            hi = mid
    val = round(0.5 * (lo + hi), 6)
    T_CRIT_95[df] = val
    return val


def summary_stats(values: list[float], tol: float = 1e-12) -> dict:
    n = len(values)
    if n == 0:
        raise ValueError("Empty values in summary_stats")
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


def _choose_best_single(cands: list[dict]) -> dict | None:
    if not cands:
        return None
    for c in cands:
        if c["complete"] and c["first_solution"] == DEFAULT_FIRST_SOLUTION:
            return c
    for c in cands:
        if c["complete"]:
            return c
    return cands[0]


def _select_pair_candidates(m0_list: list[dict], m1_list: list[dict]) -> tuple[dict | None, dict | None]:
    complete_m0_strats = {c["first_solution"] for c in m0_list if c["complete"]}
    complete_m1_strats = {c["first_solution"] for c in m1_list if c["complete"]}
    common_complete = complete_m0_strats & complete_m1_strats

    chosen_strat: str | None = None
    if DEFAULT_FIRST_SOLUTION in common_complete:
        chosen_strat = DEFAULT_FIRST_SOLUTION
    elif common_complete:
        for c in m0_list:
            if c["complete"] and c["first_solution"] in common_complete:
                chosen_strat = c["first_solution"]
                break

    if chosen_strat is not None:
        r0 = next(c for c in m0_list if c["complete"] and c["first_solution"] == chosen_strat)
        r1 = next(c for c in m1_list if c["complete"] and c["first_solution"] == chosen_strat)
        return r0, r1

    return _choose_best_single(m0_list), _choose_best_single(m1_list)


def _choose_best_ws(cands: list[dict]) -> dict | None:
    if not cands:
        return None
    for c in cands:
        if c["complete"]:
            return c
    return cands[0]


def evaluate_ortools_runs(ortools_dirs: list[Path], bundles_dir: Path) -> tuple[list[dict], dict]:
    bundle_cache: dict[tuple[str, str], object] = {}
    candidates_by_inst_arm: dict[str, dict[str, list[dict]]] = defaultdict(
        lambda: {"ORT_M0": [], "ORT_M1": [], "ORT_M0_WS": [], "ORT_M1_WS": []}
    )
    raw_rows_loaded = 0

    for ortools_dir in ortools_dirs:
        csv_path = ortools_dir / "results.csv"
        if not csv_path.is_file():
            raise FileNotFoundError(f"Missing OR-Tools results.csv: {csv_path}")

        with open(csv_path, encoding="utf-8") as fh:
            lines = [ln for ln in fh if ln.strip() and not ln.lstrip().startswith("#")]
        rows = list(csv.DictReader(lines))

        for row in rows:
            raw_rows_loaded += 1
            inst_name = row["instance"]
            arm = row["arm"]
            delta_tag = format_number_tag(row["delta"])
            delta_val = float(row["delta"])
            ort_obj_int = int(row["ortools_objective"])

            bkey = (inst_name, delta_tag)
            if bkey not in bundle_cache:
                bpath = bundles_dir / f"{inst_name}_delta{delta_tag}.json"
                if not bpath.is_file():
                    raise FileNotFoundError(f"Missing bundle: {bpath}")
                bundle_cache[bkey] = parse_instance(load_json(bpath))
            inst_obj = bundle_cache[bkey]

            rpath = ortools_dir / "routes" / f"{inst_name}_{arm}_delta{delta_tag}.json"
            rs_obj = parse_route_set(load_json(rpath))
            ev = evaluate(inst_obj, rs_obj)
            m = ev["metrics"]

            csv_fs = (row.get("first_solution") or "").strip()
            meta_fs = str(rs_obj.meta.get("first_solution") or "").strip()
            first_solution = csv_fs or meta_fs or DEFAULT_FIRST_SOLUTION

            csv_ws_from = (row.get("warm_start_from") or "").strip()
            meta_ws_from = str(rs_obj.meta.get("warm_start_from") or "").strip()
            warm_start_from = csv_ws_from or meta_ws_from or None

            csv_ws_obj_raw = (row.get("ws_objective") or "").strip()
            csv_ws_obj = int(csv_ws_obj_raw) if csv_ws_obj_raw != "" else None
            meta_ws_obj_raw = rs_obj.meta.get("ws_objective")
            meta_ws_obj = int(meta_ws_obj_raw) if meta_ws_obj_raw is not None else None
            ws_objective = csv_ws_obj if csv_ws_obj is not None else meta_ws_obj

            total_orders = int(m["served_orders"]) + int(m["unserved_orders"])
            feasible = bool(m["feasible"])
            unserved = int(m["unserved_orders"])
            complete = bool(feasible and unserved == 0)
            vehicles_used = int(m["vehicles_used"])
            csv_routes = int(row["routes"])
            csv_unassigned = int(row["unassigned"])
            ort_status = str(rs_obj.meta.get("ortools_status") or "")

            row_warnings: list[tuple[str, dict]] = []
            if csv_fs and meta_fs and csv_fs != meta_fs:
                msg = (
                    f"WARNING: STRATEGY META/CSV MISMATCH {inst_name} {arm} ({ortools_dir}): "
                    f"csv={csv_fs} meta={meta_fs}"
                )
                row_warnings.append((msg, {
                    "type": "STRATEGY_META_CSV_MISMATCH",
                    "instance": inst_name,
                    "arm": arm,
                    "csv": csv_fs,
                    "meta": meta_fs,
                }))

            if csv_ws_from and meta_ws_from and csv_ws_from != meta_ws_from:
                msg = (
                    f"WARNING: WARM_START_FROM META/CSV MISMATCH {inst_name} {arm} ({ortools_dir}): "
                    f"csv={csv_ws_from} meta={meta_ws_from}"
                )
                row_warnings.append((msg, {
                    "type": "WARM_START_FROM_META_CSV_MISMATCH",
                    "instance": inst_name,
                    "arm": arm,
                    "csv": csv_ws_from,
                    "meta": meta_ws_from,
                }))

            if csv_ws_obj is not None and meta_ws_obj is not None and csv_ws_obj != meta_ws_obj:
                msg = (
                    f"WARNING: WS_OBJECTIVE META/CSV MISMATCH {inst_name} {arm} ({ortools_dir}): "
                    f"csv={csv_ws_obj} meta={meta_ws_obj}"
                )
                row_warnings.append((msg, {
                    "type": "WS_OBJECTIVE_META_CSV_MISMATCH",
                    "instance": inst_name,
                    "arm": arm,
                    "csv": csv_ws_obj,
                    "meta": meta_ws_obj,
                }))

            if not feasible:
                msg = f"WARNING: INFEASIBLE {inst_name} {arm} delta={row['delta']} violations={ev['violations']}"
                row_warnings.append((msg, {
                    "type": "INFEASIBLE",
                    "instance": inst_name,
                    "arm": arm,
                    "detail": ev["violations"],
                }))

            if unserved > 0:
                msg = f"WARNING: UNASSIGNED {inst_name} {arm} delta={row['delta']} unserved={unserved}/{total_orders}"
                row_warnings.append((msg, {
                    "type": "UNASSIGNED",
                    "instance": inst_name,
                    "arm": arm,
                    "unserved_orders": unserved,
                }))

            count_mismatch = vehicles_used != csv_routes or unserved != csv_unassigned
            if count_mismatch:
                msg = (
                    f"WARNING: COUNT MISMATCH {inst_name} {arm}: "
                    f"py=({vehicles_used},{unserved}) csv=({csv_routes},{csv_unassigned})"
                )
                row_warnings.append((msg, {"type": "COUNT_MISMATCH", "instance": inst_name, "arm": arm}))

            row_rel_diffs: dict[str, float] = {}
            rel_diff_exceeded = False
            for py_key, csv_key in (
                ("distance_km", "distance_km"),
                ("co2_kg_em0", "co2_em0_kg"),
                ("co2_kg_em1", "co2_em1_kg"),
            ):
                py_val = float(m[py_key])
                java_val = float(row[csv_key])
                denom = max(abs(py_val), abs(java_val), 1e-15)
                rel_diff = abs(py_val - java_val) / denom
                row_rel_diffs[py_key] = rel_diff
                if rel_diff > 1e-6:
                    rel_diff_exceeded = True
                    msg = (
                        f"WARNING: DIFF > 1e-6 {inst_name} {arm} {py_key}: "
                        f"py={py_val:.12f} java={java_val:.12f} rel_diff={rel_diff:.3e}"
                    )
                    row_warnings.append((msg, {"type": "DIFF_GT_1E_6", "instance": inst_name, "arm": arm, "metric": py_key}))

            dist_scale_s = float(rs_obj.meta.get("dist_scale_s", DEFAULT_DIST_SCALE_S))
            coeff_scale_k = float(rs_obj.meta.get("coeff_scale_k", DEFAULT_COEFF_SCALE_K))
            vt = next(iter(inst_obj.vehicle_types.values()))
            e_ref = vt.emission_g_per_km
            e_empty = (1.0 - delta_val) * e_ref
            e_full = (1.0 + delta_val) * e_ref

            if arm in ("ORT_M0", "ORT_M0_WS"):
                eval_val = float(m["distance_km"])
                unit = "km"
            elif arm in ("ORT_M1", "ORT_M1_WS"):
                eval_val = float(m["co2_kg_em1"])
                unit = "kg"
            else:
                raise ValueError(f"Unsupported arm in OR-Tools CSV: {arm!r}")

            scaled_obj_val: float | None = None
            abs_diff: float | None = None
            tight_bound: float | None = None
            cons_bound: float | None = None
            m0_tight_bound_km: float | None = None
            m1_tight_bound_kg: float | None = None
            within_bound = False
            ratio: float | None = None
            obj_bound_exceeded = False
            ws_objective_scaled: float | None = None
            if ws_objective is not None and ws_objective >= 0:
                if arm == "ORT_M0_WS":
                    ws_objective_scaled = ws_objective / dist_scale_s
                elif arm == "ORT_M1_WS":
                    ws_objective_scaled = ws_objective / (coeff_scale_k * S_CONVERSION)

            if complete and ort_obj_int >= 0:
                d_hat_total_m = 0
                sum_a_hat_m = 0
                for route in rs_obj.routes:
                    cumul_m = 0
                    for j, leg in enumerate(route.legs):
                        d_int = round(leg.distance_m)
                        d_hat_total_m += d_int
                        if j < len(route.stops):
                            cumul_m += d_int
                            sum_a_hat_m += cumul_m

                m0_tight_bound_km = 0.5 * (total_orders + vehicles_used) / dist_scale_s
                m1_tight_bound_kg = (
                    0.5 * (total_orders * e_full + vehicles_used * e_empty)
                    + (0.5 / coeff_scale_k) * (d_hat_total_m + sum_a_hat_m)
                ) / S_CONVERSION

                if arm in ("ORT_M0", "ORT_M0_WS"):
                    scaled_obj_val = ort_obj_int / dist_scale_s
                    abs_diff = abs(scaled_obj_val - eval_val)
                    tight_bound = m0_tight_bound_km
                    cons_bound = tight_bound
                else:
                    scaled_obj_val = ort_obj_int / (coeff_scale_k * S_CONVERSION)
                    abs_diff = abs(scaled_obj_val - eval_val)
                    tight_bound = m1_tight_bound_kg
                    cons_bound = (
                        0.5 * (total_orders * e_full + vehicles_used * e_empty)
                        + (0.5 / coeff_scale_k) * (total_orders + 1) * d_hat_total_m
                    ) / S_CONVERSION

                within_bound = abs_diff <= tight_bound + 1e-12
                ratio = abs_diff / tight_bound if tight_bound > 0 else 0.0
                if not within_bound:
                    obj_bound_exceeded = True
                    msg = (
                        f"WARNING: OBJECTIVE BOUND EXCEEDED {inst_name} {arm}: "
                        f"abs_diff={abs_diff:.9f} {unit} > tight_bound={tight_bound:.9f} {unit}"
                    )
                    row_warnings.append((msg, {"type": "OBJ_BOUND_EXCEEDED", "instance": inst_name, "arm": arm}))

            if arm in ("ORT_M0_WS", "ORT_M1_WS") and complete and ort_obj_int >= 0 and ws_objective is not None and ws_objective >= 0:
                if ort_obj_int > ws_objective:
                    msg = (
                        f"WARNING: WS_INT_OBJ_REGRESSION {inst_name} {arm}: "
                        f"ortools_objective={ort_obj_int} > ws_objective={ws_objective}"
                    )
                    row_warnings.append((msg, {
                        "type": "WS_INT_OBJ_REGRESSION",
                        "instance": inst_name,
                        "arm": arm,
                        "ortools_objective": ort_obj_int,
                        "ws_objective": ws_objective,
                    }))

            dist_km_val = float(m["distance_km"])
            co2_per_km_em1_g = (float(m["co2_kg_em1"]) * 1000.0 / dist_km_val) if dist_km_val > 0.0 else None

            rec = {
                "instance": inst_name,
                "class": solomon_class(inst_name),
                "arm": arm,
                "delta": delta_val,
                "delta_str": row["delta"],
                "first_solution": first_solution,
                "warm_start_from": warm_start_from,
                "ws_objective": ws_objective,
                "ws_objective_scaled": ws_objective_scaled,
                "ortools_status": ort_status,
                "source_dir": str(ortools_dir),
                "feasible": feasible,
                "complete": complete,
                "served_orders": int(m["served_orders"]),
                "total_orders": total_orders,
                "unserved_orders": unserved,
                "vehicles_used": vehicles_used,
                "distance_km": dist_km_val,
                "co2_kg_em0": float(m["co2_kg_em0"]),
                "co2_kg_em1": float(m["co2_kg_em1"]),
                "co2_per_km_em1_g": co2_per_km_em1_g,
                "ortools_objective_int": ort_obj_int,
                "dist_scale_s": dist_scale_s,
                "coeff_scale_k": coeff_scale_k,
                "ortools_objective_scaled": scaled_obj_val,
                "gvrp_eval_target": eval_val,
                "obj_eval_abs_diff": abs_diff,
                "obj_eval_tight_bound": tight_bound,
                "obj_eval_conservative_bound": cons_bound,
                "m0_tight_bound_km": m0_tight_bound_km,
                "m1_tight_bound_kg": m1_tight_bound_kg,
                "obj_eval_unit": unit,
                "obj_eval_within_bound": within_bound,
                "time_limit_s": int(row["time_limit_s"]),
                "wall_s": float(row["wall_s"]),
                "_row_warnings": row_warnings,
                "_count_mismatch": count_mismatch,
                "_rel_diff_exceeded": rel_diff_exceeded,
                "_rel_diffs": row_rel_diffs,
                "_obj_bound_exceeded": obj_bound_exceeded,
                "_obj_ratio": ratio,
                "_leg_warnings_by_code": dict(m["leg_warnings_by_code"]) if int(m["leg_warnings_total"]) > 0 else {},
            }
            candidates_by_inst_arm[inst_name][arm].append(rec)

    selected_records: list[dict] = []
    duplicates_replaced = 0
    duplicate_resolutions: list[dict] = []

    for inst_name in sorted(candidates_by_inst_arm):
        arms_dict = candidates_by_inst_arm[inst_name]
        m0_list = arms_dict.get("ORT_M0", [])
        m1_list = arms_dict.get("ORT_M1", [])
        ws0_list = arms_dict.get("ORT_M0_WS", [])
        ws_list = arms_dict.get("ORT_M1_WS", [])
        chosen_m0, chosen_m1 = _select_pair_candidates(m0_list, m1_list)
        chosen_ws0 = _choose_best_ws(ws0_list)
        chosen_ws = _choose_best_ws(ws_list)

        for arm_name, cands, chosen in (
            ("ORT_M0", m0_list, chosen_m0),
            ("ORT_M1", m1_list, chosen_m1),
            ("ORT_M0_WS", ws0_list, chosen_ws0),
            ("ORT_M1_WS", ws_list, chosen_ws),
        ):
            if chosen is None:
                continue
            selected_records.append(chosen)
            if len(cands) > 1:
                duplicates_replaced += len(cands) - 1
                duplicate_resolutions.append({
                    "instance": inst_name,
                    "arm": arm_name,
                    "chosen_source_dir": chosen["source_dir"],
                    "chosen_first_solution": chosen["first_solution"],
                    "chosen_complete": chosen["complete"],
                    "superseded": [
                        {
                            "source_dir": c["source_dir"],
                            "first_solution": c["first_solution"],
                            "complete": c["complete"],
                            "ortools_status": c["ortools_status"],
                        }
                        for c in cands
                        if c is not chosen
                    ],
                })

    loud_warnings: list[dict] = []
    infeasible_count = 0
    unassigned_count = 0
    count_mismatch_count = 0
    rel_diff_exceeded_count = 0
    obj_bound_exceeded_count = 0
    max_rel_diff = {"distance_km": 0.0, "co2_kg_em0": 0.0, "co2_kg_em1": 0.0}
    max_obj_check = {
        "ORT_M0": {"max_abs_diff_km": 0.0, "max_tight_bound_km": 0.0, "max_ratio_to_tight": 0.0},
        "ORT_M1": {"max_abs_diff_kg": 0.0, "max_tight_bound_kg": 0.0, "max_ratio_to_tight": 0.0},
        "ORT_M0_WS": {"max_abs_diff_km": 0.0, "max_tight_bound_km": 0.0, "max_ratio_to_tight": 0.0},
        "ORT_M1_WS": {"max_abs_diff_kg": 0.0, "max_tight_bound_kg": 0.0, "max_ratio_to_tight": 0.0},
    }
    leg_warnings_by_code: Counter[str] = Counter()
    strategy_counts: Counter[str] = Counter()
    fallback_runs = 0

    clean_records: list[dict] = []
    for rec in selected_records:
        for msg, wdata in rec["_row_warnings"]:
            print(msg)
            loud_warnings.append(wdata)
        if not rec["feasible"]:
            infeasible_count += 1
        if rec["unserved_orders"] > 0:
            unassigned_count += 1
        if rec["_count_mismatch"]:
            count_mismatch_count += 1
        if rec["_rel_diff_exceeded"]:
            rel_diff_exceeded_count += 1
        for k, v in rec["_rel_diffs"].items():
            if v > max_rel_diff[k]:
                max_rel_diff[k] = v
        if rec["_obj_bound_exceeded"]:
            obj_bound_exceeded_count += 1
        if rec["obj_eval_abs_diff"] is not None and rec["obj_eval_tight_bound"] is not None:
            arm = rec["arm"]
            suffix = "km" if arm in ("ORT_M0", "ORT_M0_WS") else "kg"
            blk = max_obj_check[arm]
            if rec["obj_eval_abs_diff"] > blk[f"max_abs_diff_{suffix}"]:
                blk[f"max_abs_diff_{suffix}"] = rec["obj_eval_abs_diff"]
            if rec["obj_eval_tight_bound"] > blk[f"max_tight_bound_{suffix}"]:
                blk[f"max_tight_bound_{suffix}"] = rec["obj_eval_tight_bound"]
            if rec["_obj_ratio"] is not None and rec["_obj_ratio"] > blk["max_ratio_to_tight"]:
                blk["max_ratio_to_tight"] = rec["_obj_ratio"]
        for code, cnt in rec["_leg_warnings_by_code"].items():
            leg_warnings_by_code[code] += int(cnt)
        strategy_counts[rec["first_solution"]] += 1
        if rec["arm"] in ("ORT_M0", "ORT_M1") and rec["first_solution"] != DEFAULT_FIRST_SOLUTION:
            fallback_runs += 1

        clean_records.append({k: v for k, v in rec.items() if not k.startswith("_")})

    verif = {
        "input_dirs": [str(d) for d in ortools_dirs],
        "raw_rows_loaded": raw_rows_loaded,
        "runs": len(clean_records),
        "duplicates_replaced": duplicates_replaced,
        "duplicate_resolutions": duplicate_resolutions,
        "unique_bundles": len(bundle_cache),
        "all_feasible": infeasible_count == 0,
        "all_100pct_served": unassigned_count == 0,
        "infeasible_runs": infeasible_count,
        "unassigned_runs": unassigned_count,
        "count_mismatch_runs": count_mismatch_count,
        "rel_diff_gt_1e6_count": rel_diff_exceeded_count,
        "obj_bound_exceeded_count": obj_bound_exceeded_count,
        "max_rel_diff": max_rel_diff,
        "max_obj_check": max_obj_check,
        "leg_warnings_by_code": dict(leg_warnings_by_code),
        "strategy_counts": dict(sorted(strategy_counts.items())),
        "fallback_runs": fallback_runs,
        "loud_warnings": loud_warnings,
    }
    return clean_records, verif


def pair_metrics(m0: dict, m1: dict) -> dict:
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
    }


def analyze_ortools_paired(records: list[dict]) -> dict:
    by_key = {(r["instance"], r["arm"]): r for r in records}
    all_instances = sorted({r["instance"] for r in records})

    included_instances: list[str] = []
    excluded_pairs: list[dict] = []
    pair_warnings: list[dict] = []
    paired_rows: list[dict] = []
    per_instance: dict[str, dict] = {}
    fallback_pairs_instances: list[str] = []
    pairs_by_strategy: Counter[str] = Counter()

    for inst in all_instances:
        r0 = by_key.get((inst, "ORT_M0"))
        r1 = by_key.get((inst, "ORT_M1"))
        if r0 is None or r1 is None:
            missing = "ORT_M0" if r0 is None else "ORT_M1"
            msg = f"WARNING: MISSING ARM for {inst}: missing {missing} — EXCLUDING PAIR"
            print(msg)
            excl = {
                "instance": inst,
                "reason": "MISSING_ARM",
                "ort_m0_first_solution": r0["first_solution"] if r0 else None,
                "ort_m1_first_solution": r1["first_solution"] if r1 else None,
            }
            excluded_pairs.append(excl)
            pair_warnings.append({"type": "MISSING_ARM", **excl})
            continue

        if not (r0["complete"] and r1["complete"]):
            msg = (
                f"WARNING: INCOMPLETE PAIR for {inst}: "
                f"ORT_M0=(feasible={r0['feasible']}, unserved={r0['unserved_orders']}, strategy={r0['first_solution']}), "
                f"ORT_M1=(feasible={r1['feasible']}, unserved={r1['unserved_orders']}, strategy={r1['first_solution']}) — EXCLUDING PAIR"
            )
            print(msg)
            excl = {
                "instance": inst,
                "reason": "INCOMPLETE_PAIR",
                "ort_m0_first_solution": r0["first_solution"],
                "ort_m1_first_solution": r1["first_solution"],
                "ort_m0_complete": r0["complete"],
                "ort_m1_complete": r1["complete"],
            }
            excluded_pairs.append(excl)
            pair_warnings.append({"type": "INCOMPLETE_PAIR", **excl})
            continue

        if r0["first_solution"] != r1["first_solution"]:
            msg = (
                f"WARNING: STRATEGY MISMATCH for {inst}: "
                f"ORT_M0={r0['first_solution']} vs ORT_M1={r1['first_solution']} — EXCLUDING PAIR"
            )
            print(msg)
            excl = {
                "instance": inst,
                "reason": "STRATEGY_MISMATCH",
                "ort_m0_first_solution": r0["first_solution"],
                "ort_m1_first_solution": r1["first_solution"],
            }
            excluded_pairs.append(excl)
            pair_warnings.append({"type": "STRATEGY_MISMATCH", **excl})
            continue

        strat = r0["first_solution"]
        used_fallback = strat != DEFAULT_FIRST_SOLUTION
        if used_fallback:
            fallback_pairs_instances.append(inst)
        pairs_by_strategy[strat] += 1
        included_instances.append(inst)

        pm = pair_metrics(r0, r1)
        pm["instance"] = inst
        pm["class"] = solomon_class(inst)
        paired_rows.append(pm)
        per_instance[inst] = {
            "instance": inst,
            "class": pm["class"],
            "first_solution": strat,
            "used_fallback": used_fallback,
            "ort_m0_distance_km": r0["distance_km"],
            "ort_m1_distance_km": r1["distance_km"],
            "ort_m0_co2_em1_kg": r0["co2_kg_em1"],
            "ort_m1_co2_em1_kg": r1["co2_kg_em1"],
            "ort_m0_routes": r0["vehicles_used"],
            "ort_m1_routes": r1["vehicles_used"],
            "ort_m0_wall_s": r0["wall_s"],
            "ort_m1_wall_s": r1["wall_s"],
            **pm,
        }

    metric_keys = ("dco2_em1_pct", "ddistance_pct", "dco2_em0_pct", "droutes", "dco2_load_intensity_pct")
    by_class: dict[str, dict] = {}
    for cls in SOLOMON_CLASSES:
        cls_rows = [r for r in paired_rows if r["class"] == cls]
        if cls_rows:
            by_class[cls] = {k: summary_stats([r[k] for r in cls_rows]) for k in metric_keys}

    overall = {k: summary_stats([r[k] for r in paired_rows]) for k in metric_keys} if paired_rows else {}
    return {
        "instances": included_instances,
        "included_pairs": len(included_instances),
        "excluded_pairs": excluded_pairs,
        "fallback_pairs_count": len(fallback_pairs_instances),
        "fallback_pairs_instances": fallback_pairs_instances,
        "pairs_by_strategy": dict(sorted(pairs_by_strategy.items())),
        "by_class": by_class,
        "overall": overall,
        "per_instance": per_instance,
        "pair_warnings": pair_warnings,
    }


def analyze_ortools_ws_paired(records: list[dict]) -> dict:
    by_key = {(r["instance"], r["arm"]): r for r in records}
    ws_instances = sorted({r["instance"] for r in records if r["arm"] == "ORT_M1_WS"})

    included_instances: list[str] = []
    excluded_pairs: list[dict] = []
    pair_warnings: list[dict] = []
    paired_rows: list[dict] = []
    per_instance: dict[str, dict] = {}
    ws_guarantee_violations = 0
    ws_int_obj_violations = 0
    ws_start_mismatches = 0
    ws_strictly_worse_em1_count = 0

    for inst in ws_instances:
        r0 = by_key.get((inst, "ORT_M0"))
        r_ws = by_key.get((inst, "ORT_M1_WS"))
        if r0 is None or r_ws is None:
            missing = "ORT_M0" if r0 is None else "ORT_M1_WS"
            msg = f"WARNING: MISSING ARM for WS pair {inst}: missing {missing} — EXCLUDING PAIR"
            print(msg)
            excl = {
                "instance": inst,
                "reason": "MISSING_ARM",
                "ort_m0_first_solution": r0["first_solution"] if r0 else None,
                "ort_m1_ws_first_solution": r_ws["first_solution"] if r_ws else None,
            }
            excluded_pairs.append(excl)
            pair_warnings.append({"type": "WS_MISSING_ARM", **excl})
            continue

        if not (r0["complete"] and r_ws["complete"]):
            msg = (
                f"WARNING: INCOMPLETE WS PAIR for {inst}: "
                f"ORT_M0=(feasible={r0['feasible']}, unserved={r0['unserved_orders']}), "
                f"ORT_M1_WS=(feasible={r_ws['feasible']}, unserved={r_ws['unserved_orders']}) — EXCLUDING PAIR"
            )
            print(msg)
            excl = {
                "instance": inst,
                "reason": "INCOMPLETE_PAIR",
                "ort_m0_complete": r0["complete"],
                "ort_m1_ws_complete": r_ws["complete"],
            }
            excluded_pairs.append(excl)
            pair_warnings.append({"type": "WS_INCOMPLETE_PAIR", **excl})
            continue

        if r_ws["first_solution"] != "WARM_START":
            msg = (
                f"WARNING: WS_STRATEGY_UNEXPECTED for {inst}: "
                f"expected WARM_START, got {r_ws['first_solution']}"
            )
            print(msg)
            pair_warnings.append({
                "type": "WS_STRATEGY_UNEXPECTED",
                "instance": inst,
                "first_solution": r_ws["first_solution"],
            })

        ws_start_diff_kg: float | None = None
        if r_ws["ws_objective_scaled"] is not None and r0["m1_tight_bound_kg"] is not None:
            ws_start_diff_kg = abs(r_ws["ws_objective_scaled"] - r0["co2_kg_em1"])
            if ws_start_diff_kg > r0["m1_tight_bound_kg"] + 1e-12:
                ws_start_mismatches += 1
                msg = (
                    f"WARNING: WS_START_MISMATCH for {inst}: "
                    f"|ws_obj_scaled - m0_em1|={ws_start_diff_kg:.6f} kg > "
                    f"m0_m1_bound={r0["m1_tight_bound_kg"]:.6f} kg"
                )
                print(msg)
                pair_warnings.append({
                    "type": "WS_START_MISMATCH",
                    "instance": inst,
                    "start_diff_kg": ws_start_diff_kg,
                    "m0_m1_bound_kg": r0["m1_tight_bound_kg"],
                })

        ws_int_obj_improvement: int | None = None
        if r_ws["ws_objective"] is not None and r_ws["ws_objective"] >= 0 and r_ws["ortools_objective_int"] >= 0:
            ws_int_obj_improvement = r_ws["ws_objective"] - r_ws["ortools_objective_int"]
            if r_ws["ortools_objective_int"] > r_ws["ws_objective"]:
                ws_int_obj_violations += 1
                msg = (
                    f"WARNING: WS_INT_OBJ_VIOLATION for {inst}: "
                    f"final={r_ws['ortools_objective_int']} > ws_objective={r_ws['ws_objective']}"
                )
                print(msg)
                pair_warnings.append({
                    "type": "WS_INT_OBJ_VIOLATION",
                    "instance": inst,
                    "ortools_objective": r_ws["ortools_objective_int"],
                    "ws_objective": r_ws["ws_objective"],
                })

        rounding_bound_kg = float(r0["m1_tight_bound_kg"]) + float(r_ws["obj_eval_tight_bound"])
        em1_diff_kg = float(r_ws["co2_kg_em1"]) - float(r0["co2_kg_em1"])
        within_guarantee = em1_diff_kg <= rounding_bound_kg + 1e-12
        if not within_guarantee:
            ws_guarantee_violations += 1
            msg = (
                f"WARNING: WS_GUARANTEE_VIOLATION for {inst}: "
                f"ORT_M1_WS EM1 ({r_ws['co2_kg_em1']:.6f} kg) > ORT_M0 EM1 ({r0['co2_kg_em1']:.6f} kg) "
                f"+ rounding_bound ({rounding_bound_kg:.6f} kg), excess={em1_diff_kg - rounding_bound_kg:.6f} kg"
            )
            print(msg)
            pair_warnings.append({
                "type": "WS_GUARANTEE_VIOLATION",
                "instance": inst,
                "ort_m1_ws_em1_kg": r_ws["co2_kg_em1"],
                "ort_m0_em1_kg": r0["co2_kg_em1"],
                "rounding_bound_kg": rounding_bound_kg,
                "em1_diff_kg": em1_diff_kg,
            })
        if em1_diff_kg > 1e-12:
            ws_strictly_worse_em1_count += 1

        included_instances.append(inst)
        pm = pair_metrics(r0, r_ws)
        pm["instance"] = inst
        pm["class"] = solomon_class(inst)
        paired_rows.append(pm)
        per_instance[inst] = {
            "instance": inst,
            "class": pm["class"],
            "ort_m0_first_solution": r0["first_solution"],
            "first_solution": r_ws["first_solution"],
            "warm_start_from": r_ws["warm_start_from"],
            "ws_objective": r_ws["ws_objective"],
            "ws_objective_scaled": r_ws["ws_objective_scaled"],
            "ortools_objective_int": r_ws["ortools_objective_int"],
            "ortools_objective_scaled": r_ws["ortools_objective_scaled"],
            "ws_int_obj_improvement": ws_int_obj_improvement,
            "ws_start_diff_kg": ws_start_diff_kg,
            "em1_diff_kg": em1_diff_kg,
            "rounding_bound_kg": rounding_bound_kg,
            "within_guarantee": within_guarantee,
            "ort_m0_distance_km": r0["distance_km"],
            "ort_m1_ws_distance_km": r_ws["distance_km"],
            "ort_m0_co2_em1_kg": r0["co2_kg_em1"],
            "ort_m1_ws_co2_em1_kg": r_ws["co2_kg_em1"],
            "ort_m0_routes": r0["vehicles_used"],
            "ort_m1_ws_routes": r_ws["vehicles_used"],
            "ort_m0_wall_s": r0["wall_s"],
            "ort_m1_ws_wall_s": r_ws["wall_s"],
            **pm,
        }

    metric_keys = ("dco2_em1_pct", "ddistance_pct", "dco2_em0_pct", "droutes", "dco2_load_intensity_pct")
    by_class: dict[str, dict] = {}
    for cls in SOLOMON_CLASSES:
        cls_rows = [r for r in paired_rows if r["class"] == cls]
        if cls_rows:
            by_class[cls] = {k: summary_stats([r[k] for r in cls_rows]) for k in metric_keys}

    overall = {k: summary_stats([r[k] for r in paired_rows]) for k in metric_keys} if paired_rows else {}
    return {
        "instances": included_instances,
        "included_pairs": len(included_instances),
        "excluded_pairs": excluded_pairs,
        "ws_guarantee_violations": ws_guarantee_violations,
        "ws_int_obj_violations": ws_int_obj_violations,
        "ws_start_mismatches": ws_start_mismatches,
        "ws_strictly_worse_em1_count": ws_strictly_worse_em1_count,
        "by_class": by_class,
        "overall": overall,
        "per_instance": per_instance,
        "pair_warnings": pair_warnings,
    }


def _aggregate_paired_rows(paired_rows: list[dict]) -> tuple[dict, dict]:
    metric_keys = ("dco2_em1_pct", "ddistance_pct", "dco2_em0_pct", "droutes", "dco2_load_intensity_pct")
    by_class: dict[str, dict] = {}
    for cls in SOLOMON_CLASSES:
        cls_rows = [r for r in paired_rows if r["class"] == cls]
        if cls_rows:
            by_class[cls] = {k: summary_stats([r[k] for r in cls_rows]) for k in metric_keys}
    overall = {k: summary_stats([r[k] for r in paired_rows]) for k in metric_keys} if paired_rows else {}
    return by_class, overall


def summarize_ws_objective_improvement(records: list[dict]) -> dict:
    """Summarize final objective improvement over ws_objective for each warm-start arm."""
    out: dict[str, dict] = {}
    for arm in ("ORT_M0_WS", "ORT_M1_WS"):
        arm_recs = [
            r for r in records
            if r["arm"] == arm
            and r["complete"]
            and r["ws_objective"] is not None
            and r["ws_objective"] > 0
            and r["ortools_objective_int"] >= 0
        ]
        if not arm_recs:
            continue

        unit = "km" if arm == "ORT_M0_WS" else "kg"

        def _blk(recs: list[dict]) -> dict:
            imp_pcts = [
                (r["ws_objective"] - r["ortools_objective_int"]) / r["ws_objective"] * 100.0
                for r in recs
            ]
            chg_pcts = [-p for p in imp_pcts]
            imp_scaled = [
                float(r["ws_objective_scaled"]) - float(r["ortools_objective_scaled"])
                for r in recs
            ]
            imp_ints = [
                int(r["ws_objective"]) - int(r["ortools_objective_int"])
                for r in recs
            ]
            n = len(recs)
            return {
                "n": n,
                "unit": unit,
                "n_improved": sum(1 for x in imp_ints if x > 0),
                "n_unchanged": sum(1 for x in imp_ints if x == 0),
                "n_regressed": sum(1 for x in imp_ints if x < 0),
                "mean_improvement_pct": float(np.mean(imp_pcts)),
                "sd_improvement_pct": float(np.std(imp_pcts, ddof=1)) if n >= 2 else None,
                "median_improvement_pct": float(np.median(imp_pcts)),
                "min_improvement_pct": float(np.min(imp_pcts)),
                "max_improvement_pct": float(np.max(imp_pcts)),
                "mean_change_pct": float(np.mean(chg_pcts)),
                "mean_improvement_scaled": float(np.mean(imp_scaled)),
                "sd_improvement_scaled": float(np.std(imp_scaled, ddof=1)) if n >= 2 else None,
                "mean_improvement_int": float(np.mean(imp_ints)),
            }

        by_class: dict[str, dict] = {}
        for cls in SOLOMON_CLASSES:
            cls_recs = [r for r in arm_recs if r["class"] == cls]
            if cls_recs:
                by_class[cls] = _blk(cls_recs)

        out[arm] = {
            **_blk(arm_recs),
            "by_class": by_class,
        }
    return out


def analyze_ortools_ws_equal_budget_paired(records: list[dict]) -> dict:
    """PRIMARY comparison: ORT_M1_WS vs ORT_M0_WS (equal warm-start & GLS budget)."""
    by_key = {(r["instance"], r["arm"]): r for r in records}
    ws0_set = {r["instance"] for r in records if r["arm"] == "ORT_M0_WS"}
    ws1_set = {r["instance"] for r in records if r["arm"] == "ORT_M1_WS"}
    unmatched_m1_ws = sorted(ws1_set - ws0_set)

    if not ws0_set:
        return {
            "instances": [],
            "included_pairs": 0,
            "excluded_pairs": [],
            "unmatched_m1_ws_instances": unmatched_m1_ws,
            "by_class": {},
            "overall": {},
            "per_instance": {},
            "pair_warnings": [],
        }

    included_instances: list[str] = []
    excluded_pairs: list[dict] = []
    pair_warnings: list[dict] = []
    paired_rows: list[dict] = []
    per_instance: dict[str, dict] = {}

    for inst in sorted(ws0_set):
        r_ws0 = by_key.get((inst, "ORT_M0_WS"))
        r_ws1 = by_key.get((inst, "ORT_M1_WS"))
        if r_ws0 is None or r_ws1 is None:
            missing = "ORT_M0_WS" if r_ws0 is None else "ORT_M1_WS"
            msg = f"WARNING: MISSING ARM for equal-budget WS pair {inst}: missing {missing} — EXCLUDING PAIR"
            print(msg)
            excl = {
                "instance": inst,
                "reason": "MISSING_ARM",
                "missing_arm": missing,
            }
            excluded_pairs.append(excl)
            pair_warnings.append({"type": "EQ_WS_MISSING_ARM", **excl})
            continue

        if not (r_ws0["complete"] and r_ws1["complete"]):
            msg = (
                f"WARNING: INCOMPLETE EQUAL-BUDGET WS PAIR for {inst}: "
                f"ORT_M0_WS=(feasible={r_ws0['feasible']}, unserved={r_ws0['unserved_orders']}), "
                f"ORT_M1_WS=(feasible={r_ws1['feasible']}, unserved={r_ws1['unserved_orders']}) — EXCLUDING PAIR"
            )
            print(msg)
            excl = {
                "instance": inst,
                "reason": "INCOMPLETE_PAIR",
                "ort_m0_ws_complete": r_ws0["complete"],
                "ort_m1_ws_complete": r_ws1["complete"],
            }
            excluded_pairs.append(excl)
            pair_warnings.append({"type": "EQ_WS_INCOMPLETE_PAIR", **excl})
            continue

        for arm_label, rec in (("ORT_M0_WS", r_ws0), ("ORT_M1_WS", r_ws1)):
            if rec["first_solution"] != "WARM_START":
                msg = (
                    f"WARNING: EQ_WS_STRATEGY_UNEXPECTED for {inst} {arm_label}: "
                    f"expected WARM_START, got {rec['first_solution']}"
                )
                print(msg)
                pair_warnings.append({
                    "type": "EQ_WS_STRATEGY_UNEXPECTED",
                    "instance": inst,
                    "arm": arm_label,
                    "first_solution": rec["first_solution"],
                })

        if (
            r_ws0["warm_start_from"] is not None
            and r_ws1["warm_start_from"] is not None
            and r_ws0["warm_start_from"] != r_ws1["warm_start_from"]
        ):
            msg = (
                f"WARNING: WS_SOURCE_MISMATCH for {inst}: "
                f"ORT_M0_WS={r_ws0['warm_start_from']} vs ORT_M1_WS={r_ws1['warm_start_from']} — EXCLUDING PAIR"
            )
            print(msg)
            excl = {
                "instance": inst,
                "reason": "WS_SOURCE_MISMATCH",
                "ort_m0_ws_warm_start_from": r_ws0["warm_start_from"],
                "ort_m1_ws_warm_start_from": r_ws1["warm_start_from"],
            }
            excluded_pairs.append(excl)
            pair_warnings.append({"type": "WS_SOURCE_MISMATCH", **excl})
            continue

        included_instances.append(inst)
        pm = pair_metrics(r_ws0, r_ws1)
        pm["instance"] = inst
        pm["class"] = solomon_class(inst)
        paired_rows.append(pm)
        per_instance[inst] = {
            "instance": inst,
            "class": pm["class"],
            "warm_start_from": r_ws0["warm_start_from"] or r_ws1["warm_start_from"],
            "ort_m0_ws_ws_objective": r_ws0["ws_objective"],
            "ort_m1_ws_ws_objective": r_ws1["ws_objective"],
            "ort_m0_ws_distance_km": r_ws0["distance_km"],
            "ort_m1_ws_distance_km": r_ws1["distance_km"],
            "ort_m0_ws_co2_em1_kg": r_ws0["co2_kg_em1"],
            "ort_m1_ws_co2_em1_kg": r_ws1["co2_kg_em1"],
            "ort_m0_ws_routes": r_ws0["vehicles_used"],
            "ort_m1_ws_routes": r_ws1["vehicles_used"],
            "ort_m0_ws_wall_s": r_ws0["wall_s"],
            "ort_m1_ws_wall_s": r_ws1["wall_s"],
            "ort_m0_ws_time_limit_s": r_ws0["time_limit_s"],
            "ort_m1_ws_time_limit_s": r_ws1["time_limit_s"],
            **pm,
        }

    by_class, overall = _aggregate_paired_rows(paired_rows)
    return {
        "instances": included_instances,
        "included_pairs": len(included_instances),
        "excluded_pairs": excluded_pairs,
        "unmatched_m1_ws_instances": unmatched_m1_ws,
        "by_class": by_class,
        "overall": overall,
        "per_instance": per_instance,
        "pair_warnings": pair_warnings,
    }


def analyze_ortools_ws0_paired(records: list[dict]) -> dict:
    """Control comparison: ORT_M0_WS vs ORT_M0 (warm-start monotonicity & distance guarantee)."""
    by_key = {(r["instance"], r["arm"]): r for r in records}
    ws0_instances = sorted({r["instance"] for r in records if r["arm"] == "ORT_M0_WS"})

    included_instances: list[str] = []
    excluded_pairs: list[dict] = []
    pair_warnings: list[dict] = []
    paired_rows: list[dict] = []
    per_instance: dict[str, dict] = {}
    ws0_guarantee_violations = 0
    ws0_int_obj_violations = 0
    ws0_start_mismatches = 0
    ws0_strictly_worse_dist_count = 0

    for inst in ws0_instances:
        r0 = by_key.get((inst, "ORT_M0"))
        r_ws0 = by_key.get((inst, "ORT_M0_WS"))
        if r0 is None or r_ws0 is None:
            missing = "ORT_M0" if r0 is None else "ORT_M0_WS"
            msg = f"WARNING: MISSING ARM for WS0 pair {inst}: missing {missing} — EXCLUDING PAIR"
            print(msg)
            excl = {
                "instance": inst,
                "reason": "MISSING_ARM",
                "ort_m0_first_solution": r0["first_solution"] if r0 else None,
                "ort_m0_ws_first_solution": r_ws0["first_solution"] if r_ws0 else None,
            }
            excluded_pairs.append(excl)
            pair_warnings.append({"type": "WS0_MISSING_ARM", **excl})
            continue

        if not (r0["complete"] and r_ws0["complete"]):
            msg = (
                f"WARNING: INCOMPLETE WS0 PAIR for {inst}: "
                f"ORT_M0=(feasible={r0['feasible']}, unserved={r0['unserved_orders']}), "
                f"ORT_M0_WS=(feasible={r_ws0['feasible']}, unserved={r_ws0['unserved_orders']}) — EXCLUDING PAIR"
            )
            print(msg)
            excl = {
                "instance": inst,
                "reason": "INCOMPLETE_PAIR",
                "ort_m0_complete": r0["complete"],
                "ort_m0_ws_complete": r_ws0["complete"],
            }
            excluded_pairs.append(excl)
            pair_warnings.append({"type": "WS0_INCOMPLETE_PAIR", **excl})
            continue

        if r_ws0["first_solution"] != "WARM_START":
            msg = (
                f"WARNING: WS0_STRATEGY_UNEXPECTED for {inst}: "
                f"expected WARM_START, got {r_ws0['first_solution']}"
            )
            print(msg)
            pair_warnings.append({
                "type": "WS0_STRATEGY_UNEXPECTED",
                "instance": inst,
                "first_solution": r_ws0["first_solution"],
            })

        ws_start_diff_km: float | None = None
        if r_ws0["ws_objective_scaled"] is not None and r0["m0_tight_bound_km"] is not None:
            ws_start_diff_km = abs(r_ws0["ws_objective_scaled"] - r0["distance_km"])
            if ws_start_diff_km > r0["m0_tight_bound_km"] + 1e-12:
                ws0_start_mismatches += 1
                msg = (
                    f"WARNING: WS0_START_MISMATCH for {inst}: "
                    f"|ws_obj_scaled - m0_dist|={ws_start_diff_km:.6f} km > "
                    f"m0_bound={r0['m0_tight_bound_km']:.6f} km"
                )
                print(msg)
                pair_warnings.append({
                    "type": "WS0_START_MISMATCH",
                    "instance": inst,
                    "start_diff_km": ws_start_diff_km,
                    "m0_bound_km": r0["m0_tight_bound_km"],
                })

        ws_int_obj_improvement: int | None = None
        if r_ws0["ws_objective"] is not None and r_ws0["ws_objective"] >= 0 and r_ws0["ortools_objective_int"] >= 0:
            ws_int_obj_improvement = r_ws0["ws_objective"] - r_ws0["ortools_objective_int"]
            if r_ws0["ortools_objective_int"] > r_ws0["ws_objective"]:
                ws0_int_obj_violations += 1
                msg = (
                    f"WARNING: WS0_INT_OBJ_VIOLATION for {inst}: "
                    f"final={r_ws0['ortools_objective_int']} > ws_objective={r_ws0['ws_objective']}"
                )
                print(msg)
                pair_warnings.append({
                    "type": "WS0_INT_OBJ_VIOLATION",
                    "instance": inst,
                    "ortools_objective": r_ws0["ortools_objective_int"],
                    "ws_objective": r_ws0["ws_objective"],
                })

        rounding_bound_km = float(r0["m0_tight_bound_km"]) + float(r_ws0["obj_eval_tight_bound"])
        dist_diff_km = float(r_ws0["distance_km"]) - float(r0["distance_km"])
        within_guarantee = dist_diff_km <= rounding_bound_km + 1e-12
        if not within_guarantee:
            ws0_guarantee_violations += 1
            msg = (
                f"WARNING: WS0_GUARANTEE_VIOLATION for {inst}: "
                f"ORT_M0_WS dist ({r_ws0['distance_km']:.6f} km) > ORT_M0 dist ({r0['distance_km']:.6f} km) "
                f"+ rounding_bound ({rounding_bound_km:.6f} km), excess={dist_diff_km - rounding_bound_km:.6f} km"
            )
            print(msg)
            pair_warnings.append({
                "type": "WS0_GUARANTEE_VIOLATION",
                "instance": inst,
                "ort_m0_ws_dist_km": r_ws0["distance_km"],
                "ort_m0_dist_km": r0["distance_km"],
                "rounding_bound_km": rounding_bound_km,
                "dist_diff_km": dist_diff_km,
            })
        if dist_diff_km > 1e-12:
            ws0_strictly_worse_dist_count += 1

        included_instances.append(inst)
        pm = pair_metrics(r0, r_ws0)
        pm["instance"] = inst
        pm["class"] = solomon_class(inst)
        paired_rows.append(pm)
        per_instance[inst] = {
            "instance": inst,
            "class": pm["class"],
            "ort_m0_first_solution": r0["first_solution"],
            "first_solution": r_ws0["first_solution"],
            "warm_start_from": r_ws0["warm_start_from"],
            "ws_objective": r_ws0["ws_objective"],
            "ws_objective_scaled": r_ws0["ws_objective_scaled"],
            "ortools_objective_int": r_ws0["ortools_objective_int"],
            "ortools_objective_scaled": r_ws0["ortools_objective_scaled"],
            "ws_int_obj_improvement": ws_int_obj_improvement,
            "ws_start_diff_km": ws_start_diff_km,
            "dist_diff_km": dist_diff_km,
            "rounding_bound_km": rounding_bound_km,
            "within_guarantee": within_guarantee,
            "ort_m0_distance_km": r0["distance_km"],
            "ort_m0_ws_distance_km": r_ws0["distance_km"],
            "ort_m0_co2_em1_kg": r0["co2_kg_em1"],
            "ort_m0_ws_co2_em1_kg": r_ws0["co2_kg_em1"],
            "ort_m0_routes": r0["vehicles_used"],
            "ort_m0_ws_routes": r_ws0["vehicles_used"],
            "ort_m0_wall_s": r0["wall_s"],
            "ort_m0_ws_wall_s": r_ws0["wall_s"],
            **pm,
        }

    by_class, overall = _aggregate_paired_rows(paired_rows)
    return {
        "instances": included_instances,
        "included_pairs": len(included_instances),
        "excluded_pairs": excluded_pairs,
        "ws0_guarantee_violations": ws0_guarantee_violations,
        "ws0_int_obj_violations": ws0_int_obj_violations,
        "ws0_start_mismatches": ws0_start_mismatches,
        "ws0_strictly_worse_dist_count": ws0_strictly_worse_dist_count,
        "by_class": by_class,
        "overall": overall,
        "per_instance": per_instance,
        "pair_warnings": pair_warnings,
    }


def load_jsprit_csv(paths: list[Path]) -> dict[str, dict]:
    """Load jsprit M0_CO2 / M1_CO2 runs and summarize mean-of-5 and best-of-5 per instance."""
    grouped: dict[tuple[str, str], list[dict]] = defaultdict(list)
    for path in paths:
        with open(path, encoding="utf-8") as fh:
            lines = [ln for ln in fh if ln.strip() and not ln.lstrip().startswith("#")]
        for row in csv.DictReader(lines):
            grouped[(row["instance"], row["arm"])].append({
                "seed": int(row["seed"]),
                "routes": int(row["routes"]),
                "distance_km": float(row["distance_km"]),
                "co2_em0_kg": float(row["co2_em0_kg"]),
                "co2_em1_kg": float(row["co2_em1_kg"]),
            })

    out: dict[str, dict] = {}
    instances = sorted({inst for inst, _ in grouped})
    for inst in instances:
        m0_runs = grouped[(inst, "M0_CO2")]
        m1_runs = grouped[(inst, "M1_CO2")]
        if not m0_runs or not m1_runs:
            continue
        best_m0 = min(m0_runs, key=lambda r: (r["co2_em0_kg"], r["seed"]))
        best_m1 = min(m1_runs, key=lambda r: (r["co2_em1_kg"], r["seed"]))
        out[inst] = {
            "m0_mean_co2_em1_kg": float(np.mean([r["co2_em1_kg"] for r in m0_runs])),
            "m0_mean_distance_km": float(np.mean([r["distance_km"] for r in m0_runs])),
            "m0_best_co2_em1_kg": float(best_m0["co2_em1_kg"]),
            "m0_best_distance_km": float(best_m0["distance_km"]),
            "m1_mean_co2_em1_kg": float(np.mean([r["co2_em1_kg"] for r in m1_runs])),
            "m1_mean_distance_km": float(np.mean([r["distance_km"] for r in m1_runs])),
            "m1_best_co2_em1_kg": float(best_m1["co2_em1_kg"]),
            "m1_best_distance_km": float(best_m1["distance_km"]),
        }
    return out


def build_four_way_table(
    ort_paired: dict,
    ort_ws_paired: dict | None = None,
    ort_ws0_paired: dict | None = None,
) -> dict:
    jsprit_2k = load_jsprit_csv([RESULTS_DIR / "e1_results.csv"])
    jsprit_10k = load_jsprit_csv([
        RESULTS_DIR / "e1long_c2_results.csv",
        RESULTS_DIR / "e1long_r2_results.csv",
        RESULTS_DIR / "e1long_rc2_results.csv",
    ])

    ws_per_inst = (ort_ws_paired or {}).get("per_instance", {})
    ws0_per_inst = (ort_ws0_paired or {}).get("per_instance", {})
    matched_instances = ort_paired["instances"]
    per_instance: dict[str, dict] = {}
    for inst in matched_instances:
        op = ort_paired["per_instance"][inst]
        ws_op = ws_per_inst.get(inst)
        ws0_op = ws0_per_inst.get(inst)
        j2 = jsprit_2k[inst]
        j10 = jsprit_10k.get(inst)
        per_instance[inst] = {
            "instance": inst,
            "class": op["class"],
            "jsprit_2k": j2,
            "jsprit_10k": j10,
            "ortools": {
                "m0_co2_em1_kg": op["ort_m0_co2_em1_kg"],
                "m0_distance_km": op["ort_m0_distance_km"],
                "m1_co2_em1_kg": op["ort_m1_co2_em1_kg"],
                "m1_distance_km": op["ort_m1_distance_km"],
                "m0_ws_co2_em1_kg": ws0_op["ort_m0_ws_co2_em1_kg"] if ws0_op is not None else None,
                "m0_ws_distance_km": ws0_op["ort_m0_ws_distance_km"] if ws0_op is not None else None,
                "m1_ws_co2_em1_kg": ws_op["ort_m1_ws_co2_em1_kg"] if ws_op is not None else None,
                "m1_ws_distance_km": ws_op["ort_m1_ws_distance_km"] if ws_op is not None else None,
            },
        }

    def summarize_group(inst_list: list[str], include_10k: bool) -> dict:
        if not inst_list:
            return {}
        has_all_ws0 = all(per_instance[i]["ortools"]["m0_ws_co2_em1_kg"] is not None for i in inst_list)
        has_all_ws = all(per_instance[i]["ortools"]["m1_ws_co2_em1_kg"] is not None for i in inst_list)
        res = {
            "n": len(inst_list),
            "instances": inst_list,
            "jsprit_2k": {
                "m0_mean_co2_em1_kg": float(np.mean([per_instance[i]["jsprit_2k"]["m0_mean_co2_em1_kg"] for i in inst_list])),
                "m0_best_co2_em1_kg": float(np.mean([per_instance[i]["jsprit_2k"]["m0_best_co2_em1_kg"] for i in inst_list])),
                "m1_mean_co2_em1_kg": float(np.mean([per_instance[i]["jsprit_2k"]["m1_mean_co2_em1_kg"] for i in inst_list])),
                "m1_best_co2_em1_kg": float(np.mean([per_instance[i]["jsprit_2k"]["m1_best_co2_em1_kg"] for i in inst_list])),
                "m0_mean_distance_km": float(np.mean([per_instance[i]["jsprit_2k"]["m0_mean_distance_km"] for i in inst_list])),
                "m0_best_distance_km": float(np.mean([per_instance[i]["jsprit_2k"]["m0_best_distance_km"] for i in inst_list])),
                "m1_mean_distance_km": float(np.mean([per_instance[i]["jsprit_2k"]["m1_mean_distance_km"] for i in inst_list])),
                "m1_best_distance_km": float(np.mean([per_instance[i]["jsprit_2k"]["m1_best_distance_km"] for i in inst_list])),
            },
            "ortools": {
                "m0_co2_em1_kg": float(np.mean([per_instance[i]["ortools"]["m0_co2_em1_kg"] for i in inst_list])),
                "m1_co2_em1_kg": float(np.mean([per_instance[i]["ortools"]["m1_co2_em1_kg"] for i in inst_list])),
                "m0_ws_co2_em1_kg": float(np.mean([per_instance[i]["ortools"]["m0_ws_co2_em1_kg"] for i in inst_list])) if has_all_ws0 else None,
                "m1_ws_co2_em1_kg": float(np.mean([per_instance[i]["ortools"]["m1_ws_co2_em1_kg"] for i in inst_list])) if has_all_ws else None,
                "m0_distance_km": float(np.mean([per_instance[i]["ortools"]["m0_distance_km"] for i in inst_list])),
                "m1_distance_km": float(np.mean([per_instance[i]["ortools"]["m1_distance_km"] for i in inst_list])),
                "m0_ws_distance_km": float(np.mean([per_instance[i]["ortools"]["m0_ws_distance_km"] for i in inst_list])) if has_all_ws0 else None,
                "m1_ws_distance_km": float(np.mean([per_instance[i]["ortools"]["m1_ws_distance_km"] for i in inst_list])) if has_all_ws else None,
            },
        }
        if include_10k and all(per_instance[i]["jsprit_10k"] is not None for i in inst_list):
            res["jsprit_10k"] = {
                "m0_mean_co2_em1_kg": float(np.mean([per_instance[i]["jsprit_10k"]["m0_mean_co2_em1_kg"] for i in inst_list])),
                "m0_best_co2_em1_kg": float(np.mean([per_instance[i]["jsprit_10k"]["m0_best_co2_em1_kg"] for i in inst_list])),
                "m1_mean_co2_em1_kg": float(np.mean([per_instance[i]["jsprit_10k"]["m1_mean_co2_em1_kg"] for i in inst_list])),
                "m1_best_co2_em1_kg": float(np.mean([per_instance[i]["jsprit_10k"]["m1_best_co2_em1_kg"] for i in inst_list])),
                "m0_mean_distance_km": float(np.mean([per_instance[i]["jsprit_10k"]["m0_mean_distance_km"] for i in inst_list])),
                "m0_best_distance_km": float(np.mean([per_instance[i]["jsprit_10k"]["m0_best_distance_km"] for i in inst_list])),
                "m1_mean_distance_km": float(np.mean([per_instance[i]["jsprit_10k"]["m1_mean_distance_km"] for i in inst_list])),
                "m1_best_distance_km": float(np.mean([per_instance[i]["jsprit_10k"]["m1_best_distance_km"] for i in inst_list])),
            }
        else:
            res["jsprit_10k"] = None
        return res

    by_class: dict[str, dict] = {}
    for cls in SOLOMON_CLASSES:
        cls_insts = [i for i in matched_instances if solomon_class(i) == cls]
        if cls_insts:
            by_class[cls] = summarize_group(cls_insts, cls in TWO_SERIES_CLASSES)

    two_series_insts = [i for i in matched_instances if solomon_class(i) in TWO_SERIES_CLASSES]
    return {
        "by_class": by_class,
        "all_matched": summarize_group(matched_instances, False),
        "all_2series_matched": summarize_group(two_series_insts, bool(two_series_insts)),
        "per_instance": per_instance,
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


def _plot_paired_panel(ax: plt.Axes, paired: dict, present_classes: list[str], title: str, ylabel: str) -> None:
    categories = present_classes + ["ALL"]
    xb = np.arange(len(categories), dtype=float)
    bw = 0.24
    metrics_b = [
        ("dCO2 (EM1)", "dco2_em1_pct", PALETTE["ort_m1"]),
        ("dDistance", "ddistance_pct", PALETTE["jsprit_m0"]),
        ("dLoadIntensity (CO2/km)", "dco2_load_intensity_pct", PALETTE["jsprit10k_m0"]),
    ]

    for m_idx, (label, mkey, color) in enumerate(metrics_b):
        off = (m_idx - 1) * bw
        vals = []
        err_lo = []
        err_hi = []
        for cat in categories:
            blk = paired["overall"] if cat == "ALL" else paired["by_class"][cat]
            st = blk[mkey]
            vals.append(st["mean"])
            if st["ci95_low"] is not None:
                err_lo.append(st["mean"] - st["ci95_low"])
                err_hi.append(st["ci95_high"] - st["mean"])
            else:
                err_lo.append(0.0)
                err_hi.append(0.0)
        ax.bar(xb + off, vals, width=bw * 0.92, color=color, alpha=0.88, label=label, zorder=3)
        err_idx = [i for i, (lo, hi) in enumerate(zip(err_lo, err_hi)) if lo > 0 or hi > 0]
        if err_idx:
            ax.errorbar(
                [xb[i] + off for i in err_idx],
                [vals[i] for i in err_idx],
                yerr=[[err_lo[i] for i in err_idx], [err_hi[i] for i in err_idx]],
                fmt="none",
                ecolor="#222222",
                elinewidth=1.0,
                capsize=3,
                zorder=4,
            )

    ax.axhline(0.0, color="#333333", linestyle="--", lw=1.0, zorder=2)
    ax.set_xticks(xb)
    cat_labels = [
        f"ALL\n(n={len(paired['instances'])})" if c == "ALL" else f"{c}\n(n={paired['by_class'][c]['dco2_em1_pct']['n']})"
        for c in categories
    ]
    ax.set_xticklabels(cat_labels)
    ax.set_ylabel(ylabel)
    ax.set_title(title)
    ax.legend(loc="best", frameon=True, framealpha=0.92)


def make_figure(summary: dict, out_dir: Path) -> None:
    paired = summary["ortools_paired"]
    ws_paired = summary.get("ortools_ws_paired") or {"instances": [], "by_class": {}, "overall": {}}
    eq_paired = summary.get("ortools_ws_equal_budget_paired") or {"instances": [], "by_class": {}, "overall": {}}
    if not paired["instances"]:
        print("WARNING: No valid OR-Tools pairs available; skipping fig5_ortools generation.")
        return
    configure_matplotlib()
    four_way = summary["four_way"]
    present_classes = [cls for cls in SOLOMON_CLASSES if cls in four_way["by_class"]]
    has_ws_paired = bool(ws_paired.get("instances"))
    has_eq_paired = bool(eq_paired.get("instances"))
    has_ws0_4way = any(
        four_way["by_class"][cls]["ortools"].get("m0_ws_co2_em1_kg") is not None
        for cls in present_classes
    )
    has_ws_4way = any(
        four_way["by_class"][cls]["ortools"].get("m1_ws_co2_em1_kg") is not None
        for cls in present_classes
    )

    if has_eq_paired and has_ws_paired:
        fig, axes = plt.subplots(2, 2, figsize=(14.5, 9.2))
        ax1, ax_eq = axes[0, 0], axes[0, 1]
        ax_ws, ax_cold = axes[1, 0], axes[1, 1]
    elif has_eq_paired:
        fig, axes = plt.subplots(1, 3, figsize=(16.5, 4.8))
        ax1, ax_cold, ax_eq = axes
        ax_ws = None
    elif has_ws_paired:
        fig, axes = plt.subplots(1, 3, figsize=(16.5, 4.8))
        ax1, ax_cold, ax_ws = axes
        ax_eq = None
    else:
        fig, (ax1, ax_cold) = plt.subplots(1, 2, figsize=(13.2, 4.8))
        ax_ws = None
        ax_eq = None

    # Panel A: Multi-arm EM1 CO2 relative to jsprit 2k M0 best-of-5 (%)
    series_defs = [
        ("jsprit 2k M0 (mean5)", "j2_m0_mean", PALETTE["jsprit_m0"], 0.55),
        ("jsprit 2k M1 (best5)", "j2_m1_best", PALETTE["jsprit_m1"], 0.85),
        ("jsprit 10k M0 (best5, 2-ser)", "j10_m0_best", PALETTE["jsprit10k_m0"], 0.85),
        ("jsprit 10k M1 (best5, 2-ser)", "j10_m1_best", PALETTE["jsprit10k_m1"], 0.85),
        ("ORT_M0", "ort_m0", PALETTE["ort_m0"], 0.92),
        ("ORT_M1", "ort_m1", PALETTE["ort_m1"], 0.92),
    ]
    if has_ws0_4way:
        series_defs.append(("ORT_M0_WS", "ort_m0_ws", PALETTE["ort_m0_ws"], 0.92))
    if has_ws_4way:
        series_defs.append(("ORT_M1_WS", "ort_m1_ws", PALETTE["ort_m1_ws"], 0.92))

    x = np.arange(len(present_classes), dtype=float)
    n_series = len(series_defs)
    bar_w = 0.78 / n_series
    half_span = 0.5 * (n_series - 1) * bar_w
    offsets = np.linspace(-half_span, half_span, n_series)

    for (label, key, color, alpha), off in zip(series_defs, offsets):
        heights = []
        valid_x = []
        for idx, cls in enumerate(present_classes):
            grp = four_way["by_class"][cls]
            base = grp["jsprit_2k"]["m0_best_co2_em1_kg"]
            val = None
            if key == "j2_m0_mean":
                val = grp["jsprit_2k"]["m0_mean_co2_em1_kg"]
            elif key == "j2_m1_best":
                val = grp["jsprit_2k"]["m1_best_co2_em1_kg"]
            elif key == "j10_m0_best" and grp["jsprit_10k"] is not None:
                val = grp["jsprit_10k"]["m0_best_co2_em1_kg"]
            elif key == "j10_m1_best" and grp["jsprit_10k"] is not None:
                val = grp["jsprit_10k"]["m1_best_co2_em1_kg"]
            elif key == "ort_m0":
                val = grp["ortools"]["m0_co2_em1_kg"]
            elif key == "ort_m1":
                val = grp["ortools"]["m1_co2_em1_kg"]
            elif key == "ort_m0_ws":
                val = grp["ortools"].get("m0_ws_co2_em1_kg")
            elif key == "ort_m1_ws":
                val = grp["ortools"].get("m1_ws_co2_em1_kg")
            if val is not None:
                valid_x.append(x[idx] + off)
                heights.append((val - base) / base * 100.0)
        if valid_x:
            ax1.bar(valid_x, heights, width=bar_w * 0.92, color=color, alpha=alpha, label=label, zorder=3)

    ax1.axhline(0.0, color="#333333", linestyle="--", lw=1.0, zorder=2, label="jsprit 2k M0 (best5) = 0%")
    y0, y1 = ax1.get_ylim()
    span1 = max(y1 - y0, 0.5)
    ax1.set_ylim(y0 - 0.05 * span1, y1 + 0.35 * span1)
    ax1.set_xticks(x)
    ax1.set_xticklabels([f"{c}\n(n={four_way['by_class'][c]['n']})" for c in present_classes])
    ax1.set_ylabel(r"EM1 CO$_2$ vs jsprit 2k M0 best-of-5 (%)")
    ax1.set_title(r"A. Multi-Arm EM1 CO$_2$ Comparison vs jsprit Baseline")
    ax1.legend(loc="upper left", frameon=True, framealpha=0.94, ncol=2)

    if ax_eq is not None and ax_ws is not None:
        # 2x2 layout: [0,1]=PRIMARY Equal-Budget, [1,0]=WS vs M0, [1,1]=Cold M1 vs M0
        eq_present_classes = [cls for cls in SOLOMON_CLASSES if cls in eq_paired["by_class"]]
        _plot_paired_panel(
            ax_eq, eq_paired, eq_present_classes,
            "B. PRIMARY: ORT_M1_WS vs ORT_M0_WS (Equal-Budget)",
            "Relative change (%) [(ORT_M1_WS - ORT_M0_WS) / ORT_M0_WS]",
        )
        ws_present_classes = [cls for cls in SOLOMON_CLASSES if cls in ws_paired["by_class"]]
        _plot_paired_panel(
            ax_ws, ws_paired, ws_present_classes,
            "C. ORT_M1_WS (Warm-Start) vs ORT_M0 Paired Decomposition",
            "Relative change (%) [(ORT_M1_WS - ORT_M0) / ORT_M0]",
        )
        _plot_paired_panel(
            ax_cold, paired, present_classes,
            "D. ORT_M1 (Cold) vs ORT_M0 Paired Decomposition",
            "Relative change (%) [(ORT_M1 - ORT_M0) / ORT_M0]",
        )
    else:
        _plot_paired_panel(
            ax_cold, paired, present_classes,
            "B. ORT_M1 (Cold) vs ORT_M0 Paired Decomposition",
            "Relative change (%) [(ORT_M1 - ORT_M0) / ORT_M0]",
        )
        if ax_eq is not None:
            eq_present_classes = [cls for cls in SOLOMON_CLASSES if cls in eq_paired["by_class"]]
            _plot_paired_panel(
                ax_eq, eq_paired, eq_present_classes,
                "C. PRIMARY: ORT_M1_WS vs ORT_M0_WS (Equal-Budget)",
                "Relative change (%) [(ORT_M1_WS - ORT_M0_WS) / ORT_M0_WS]",
            )
        if ax_ws is not None:
            ws_present_classes = [cls for cls in SOLOMON_CLASSES if cls in ws_paired["by_class"]]
            _plot_paired_panel(
                ax_ws, ws_paired, ws_present_classes,
                "C. ORT_M1_WS (Warm-Start) vs ORT_M0 Paired Decomposition",
                "Relative change (%) [(ORT_M1_WS - ORT_M0) / ORT_M0]",
            )

    title_parts = [f"n={len(paired['instances'])} instances"]
    if has_ws_paired:
        title_parts.append(f"ws_pairs={len(ws_paired['instances'])}")
    if has_eq_paired:
        title_parts.append(f"eq_pairs={len(eq_paired['instances'])}")
    fig.suptitle(
        f"Independent OR-Tools Baseline and Exact M1 Verification (delta=0.124, {', '.join(title_parts)})",
        fontsize=11.5, fontweight="bold", y=1.02,
    )
    fig.tight_layout()
    fig.savefig(out_dir / "fig5_ortools.png", dpi=200, bbox_inches="tight")
    fig.savefig(out_dir / "fig5_ortools.pdf", bbox_inches="tight")
    plt.close(fig)


def _fmt_ci(st: dict) -> str:
    if st["ci95_low"] is None:
        return "n/a (n=1)"
    return f"[{st['ci95_low']:+.3f}%, {st['ci95_high']:+.3f}%]"


def _fmt_sd(st: dict) -> str:
    return "n/a" if st["sd"] is None else f"{st['sd']:.3f}%"


def _append_paired_table(lines: list[str], paired: dict) -> None:
    lines.append("| Class | n | dCO2 EM1 Mean (%) | SD (%) | 95% t-CI (%) | Better / Worse / Eq | Sign p | dDistance Mean (%) | dRoutes Mean | dLoadIntensity Mean (%) |")
    lines.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|")
    for cls in [c for c in SOLOMON_CLASSES if c in paired["by_class"]] + ["ALL"]:
        blk = paired["overall"] if cls == "ALL" else paired["by_class"][cls]
        c = blk["dco2_em1_pct"]
        d = blk["ddistance_pct"]
        rt = blk["droutes"]
        li = blk["dco2_load_intensity_pct"]
        lines.append(
            f"| `{cls}` | {c['n']} | {c['mean']:+.3f}% | {_fmt_sd(c)} | "
            f"{_fmt_ci(c)} | {c['n_better']} / {c['n_worse']} / {c['n_equal']} | "
            f"{c['sign_test_p']:.4g} | {d['mean']:+.3f}% | {rt['mean']:+.3f} | {li['mean']:+.3f}% |"
        )
    lines.append("")


def write_summary_md(summary: dict, out_dir: Path) -> None:
    v = summary["verification"]
    paired = summary["ortools_paired"]
    ws_paired = summary.get("ortools_ws_paired") or {
        "instances": [], "included_pairs": 0, "excluded_pairs": [],
        "ws_guarantee_violations": 0, "ws_int_obj_violations": 0,
        "ws_start_mismatches": 0, "ws_strictly_worse_em1_count": 0,
        "by_class": {}, "overall": {}, "per_instance": {},
    }
    ws0_paired = summary.get("ortools_ws0_paired") or {
        "instances": [], "included_pairs": 0, "excluded_pairs": [],
        "ws0_guarantee_violations": 0, "ws0_int_obj_violations": 0,
        "ws0_start_mismatches": 0, "ws0_strictly_worse_dist_count": 0,
        "by_class": {}, "overall": {}, "per_instance": {},
    }
    eq_paired = summary.get("ortools_ws_equal_budget_paired") or {
        "instances": [], "included_pairs": 0, "excluded_pairs": [],
        "unmatched_m1_ws_instances": [],
        "by_class": {}, "overall": {}, "per_instance": {},
    }
    ws_obj_imp = summary.get("ws_objective_improvement") or {}
    four_way = summary["four_way"]

    lines: list[str] = []
    lines.append("# OR-Tools Independent Baseline & Exact M1 Comparison (`ORT_M1_WS` vs `ORT_M0_WS`, `ORT_M1` & `ORT_M1_WS` vs `ORT_M0`)")
    lines.append("")
    lines.append("Generated by `ortools_compare.py` using independent `gvrp_eval` (`EM1-load-linear-v1`) re-evaluation.")
    lines.append("")

    # 1. Verification
    lines.append("## 1. Independent Re-Evaluation & Objective-vs-Evaluator Verification")
    lines.append("")
    lines.append(
        f"- **Input directories ({len(v['input_dirs'])}):** "
        + ", ".join(f"`{d}`" for d in v["input_dirs"])
    )
    lines.append(
        f"- **Runs evaluated:** {v['runs']} selected ({v['raw_rows_loaded']} raw rows, "
        f"{v['duplicates_replaced']} duplicate/failed rows superseded) across {v['unique_bundles']} bundle(s) | "
        f"`all_feasible = {v['all_feasible']}`, `all_100pct_served = {v['all_100pct_served']}`"
    )
    lines.append(
        f"- **Pairs & fallback (`ORT_M1` vs `ORT_M0`):** `included_pairs = {paired['included_pairs']}`, "
        f"`excluded_pairs = {len(paired['excluded_pairs'])}`, "
        f"`fallback_pairs = {paired['fallback_pairs_count']}` "
        f"(pairs by strategy: `{paired['pairs_by_strategy']}`)"
    )
    if paired["fallback_pairs_instances"]:
        lines.append(
            f"- **Fallback instances:** {', '.join(f'`{i}`' for i in paired['fallback_pairs_instances'])}"
        )
    has_ws_records = any(r["arm"] == "ORT_M1_WS" for r in summary["records"])
    has_ws0_records = any(r["arm"] == "ORT_M0_WS" for r in summary["records"])
    if has_ws_records:
        lines.append(
            f"- **Warm-start (`ORT_M1_WS` vs `ORT_M0`) checks:** `ws_pairs = {ws_paired['included_pairs']}`, "
            f"`excluded_ws_pairs = {len(ws_paired['excluded_pairs'])}`, "
            f"`ws_guarantee_violations = {ws_paired['ws_guarantee_violations']}`, "
            f"`ws_int_obj_violations = {ws_paired['ws_int_obj_violations']}`, "
            f"`ws_start_mismatches = {ws_paired['ws_start_mismatches']}`, "
            f"`ws_strictly_worse_em1 = {ws_paired['ws_strictly_worse_em1_count']}`"
        )
    if has_ws0_records:
        lines.append(
            f"- **Warm-start control (`ORT_M0_WS` vs `ORT_M0`) & Equal-Budget (`ORT_M1_WS` vs `ORT_M0_WS`, PRIMARY) checks:** "
            f"`eq_pairs = {eq_paired['included_pairs']}`, `excluded_eq_pairs = {len(eq_paired['excluded_pairs'])}`, "
            f"`ws0_pairs = {ws0_paired['included_pairs']}`, `excluded_ws0_pairs = {len(ws0_paired['excluded_pairs'])}`, "
            f"`ws0_guarantee_violations = {ws0_paired['ws0_guarantee_violations']}`, "
            f"`ws0_int_obj_violations = {ws0_paired['ws0_int_obj_violations']}`, "
            f"`ws0_start_mismatches = {ws0_paired['ws0_start_mismatches']}`, "
            f"`ws0_strictly_worse_dist = {ws0_paired['ws0_strictly_worse_dist_count']}`"
        )
    lines.append(
        f"- **CSV parity:** `count_mismatches = {v['count_mismatch_runs']}`, "
        f"`diff > 1e-6 = {v['rel_diff_gt_1e6_count']}`, "
        f"`max_rel_diff = (dist: {v['max_rel_diff']['distance_km']:.3e}, "
        f"em0: {v['max_rel_diff']['co2_kg_em0']:.3e}, em1: {v['max_rel_diff']['co2_kg_em1']:.3e})`"
    )
    ws_obj_str = ""
    if has_ws0_records:
        ws0_blk = v["max_obj_check"]["ORT_M0_WS"]
        ws_obj_str += (
            f"; ORT_M0_WS max `|obj/S - dist|` = `{ws0_blk['max_abs_diff_km']:.6f}` km <= "
            f"`{ws0_blk['max_tight_bound_km']:.6f}` km"
        )
    if has_ws_records:
        ws_blk = v["max_obj_check"]["ORT_M1_WS"]
        ws_obj_str += (
            f"; ORT_M1_WS max `|obj/(K*1e6) - em1|` = `{ws_blk['max_abs_diff_kg']:.6f}` kg <= "
            f"`{ws_blk['max_tight_bound_kg']:.6f}` kg"
        )
    lines.append(
        f"- **Objective rounding bound check:** `exceeded_count = {v['obj_bound_exceeded_count']}` "
        f"(ORT_M0 max `|obj/S - dist|` = `{v['max_obj_check']['ORT_M0']['max_abs_diff_km']:.6f}` km <= "
        f"`{v['max_obj_check']['ORT_M0']['max_tight_bound_km']:.6f}` km; "
        f"ORT_M1 max `|obj/(K*1e6) - em1|` = `{v['max_obj_check']['ORT_M1']['max_abs_diff_kg']:.6f}` kg <= "
        f"`{v['max_obj_check']['ORT_M1']['max_tight_bound_kg']:.6f}` kg{ws_obj_str})"
    )
    lines.append("")

    if ws_obj_imp:
        lines.append("### 1a. Warm-Start Objective Improvement over `ws_objective` (Per Arm)")
        lines.append("")
        lines.append("| Arm | n | Unit | Improved / Unchanged / Regressed | Mean Improvement (%) | Mean Change (%) | SD (%) | Mean Improvement (Scaled) | Mean Improvement (Int) |")
        lines.append("|---|---:|---|---:|---:|---:|---:|---:|---:|")
        for arm in ("ORT_M0_WS", "ORT_M1_WS"):
            blk = ws_obj_imp.get(arm)
            if not blk:
                continue
            sd_str = f"{blk['sd_improvement_pct']:.4f}%" if blk["sd_improvement_pct"] is not None else "n/a"
            lines.append(
                f"| `{arm}` | {blk['n']} | {blk['unit']} | "
                f"{blk['n_improved']} / {blk['n_unchanged']} / {blk['n_regressed']} | "
                f"{blk['mean_improvement_pct']:+.4f}% | {blk['mean_change_pct']:+.4f}% | {sd_str} | "
                f"{blk['mean_improvement_scaled']:+.6f} {blk['unit']} | {blk['mean_improvement_int']:+.1f} |"
            )
        lines.append("")

    if paired["excluded_pairs"]:
        lines.append("> **WARNING — Excluded Pairs (Strategy Mismatch / Incomplete / Missing Arm):**")
        for ex in paired["excluded_pairs"]:
            lines.append(
                f"> - `{ex['instance']}` excluded ({ex['reason']}): "
                f"`ORT_M0={ex.get('ort_m0_first_solution')}`, `ORT_M1={ex.get('ort_m1_first_solution')}`"
            )
        lines.append("")

    if ws_paired["excluded_pairs"]:
        lines.append("> **WARNING — Excluded Warm-Start Pairs (`ORT_M1_WS` vs `ORT_M0`):**")
        for ex in ws_paired["excluded_pairs"]:
            lines.append(f"> - `{ex['instance']}` excluded ({ex['reason']})")
        lines.append("")

    if eq_paired["excluded_pairs"]:
        lines.append("> **WARNING — Excluded Equal-Budget Pairs (`ORT_M1_WS` vs `ORT_M0_WS`):**")
        for ex in eq_paired["excluded_pairs"]:
            lines.append(f"> - `{ex['instance']}` excluded ({ex['reason']})")
        lines.append("")

    if ws0_paired["excluded_pairs"]:
        lines.append("> **WARNING — Excluded Control Pairs (`ORT_M0_WS` vs `ORT_M0`):**")
        for ex in ws0_paired["excluded_pairs"]:
            lines.append(f"> - `{ex['instance']}` excluded ({ex['reason']})")
        lines.append("")

    lines.append("| Instance | Arm | First Solution | Warm Start From | WS Obj (Scaled) | Feasible | Served | Vehicles | Eval Dist (km) | Obj/S or Obj/(K*1e6) | Eval Target | Abs Diff | Tight Bound | Cons. Bound | Pass | Wall (s) |")
    lines.append("|---|---|---|---|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|---|---:|")
    for r in summary["records"]:
        scaled_str = (
            f"{r['ortools_objective_scaled']:.6f} {r['obj_eval_unit']}"
            if r["ortools_objective_scaled"] is not None
            else "n/a"
        )
        ws_from_str = f"`{r['warm_start_from']}`" if r.get("warm_start_from") else "-"
        ws_obj_cell = (
            f"{r['ws_objective_scaled']:.6f} {r['obj_eval_unit']}"
            if r.get("ws_objective_scaled") is not None
            else "-"
        )
        diff_str = f"{r['obj_eval_abs_diff']:.6f}" if r["obj_eval_abs_diff"] is not None else "n/a"
        tight_str = f"{r['obj_eval_tight_bound']:.6f}" if r["obj_eval_tight_bound"] is not None else "n/a"
        cons_str = f"{r['obj_eval_conservative_bound']:.6f}" if r["obj_eval_conservative_bound"] is not None else "n/a"
        lines.append(
            f"| `{r['instance']}` | `{r['arm']}` | `{r['first_solution']}` | {ws_from_str} | {ws_obj_cell} | "
            f"{r['feasible']} | {r['served_orders']}/{r['total_orders']} | {r['vehicles_used']} | "
            f"{r['distance_km']:.4f} | {scaled_str} | "
            f"{r['gvrp_eval_target']:.6f} {r['obj_eval_unit']} | "
            f"{diff_str} | {tight_str} | "
            f"{cons_str} | {r['obj_eval_within_bound']} | {r['wall_s']:.3f} |"
        )
    lines.append("")

    # 2. Paired Comparisons
    lines.append("## 2. OR-Tools Paired Comparisons")
    lines.append("")

    if eq_paired["instances"]:
        lines.append("### 2a. PRIMARY — `ORT_M1_WS` vs `ORT_M0_WS` (Equal-Budget Controlled)")
        lines.append("")
        _append_paired_table(lines, eq_paired)
    else:
        lines.append("### 2a. PRIMARY — `ORT_M1_WS` vs `ORT_M0_WS` (Equal-Budget Controlled)")
        lines.append("")
        lines.append("No matched `ORT_M1_WS` vs `ORT_M0_WS` pairs present in these input directories.")
        lines.append("")

    if ws_paired["instances"]:
        lines.append("### 2b. `ORT_M1_WS` (Warm-Started from `ORT_M0`) vs `ORT_M0`")
        lines.append("")
        _append_paired_table(lines, ws_paired)

        lines.append("#### Warm-Start Improvement & Guarantee Check (`ORT_M1_WS` vs `ORT_M0`)")
        lines.append("")
        lines.append("| Instance | Class | ORT_M0 Strategy | `ws_objective` (int / kg) | Final `ORT_M1_WS` (int / kg) | Int Obj Delta | `ORT_M0` EM1 (kg) | `ORT_M1_WS` EM1 (kg) | EM1 Diff (kg) | Rounding Bound (kg) | Guarantee Pass |")
        lines.append("|---|---|---|---:|---:|---:|---:|---:|---:|---:|---|")
        for inst in ws_paired["instances"]:
            w = ws_paired["per_instance"][inst]
            ws_int_str = str(w["ws_objective"]) if w["ws_objective"] is not None else "n/a"
            ws_sc_str = f"{w['ws_objective_scaled']:.6f}" if w["ws_objective_scaled"] is not None else "n/a"
            imp_str = f"{-w['ws_int_obj_improvement']:+d}" if w["ws_int_obj_improvement"] is not None else "n/a"
            lines.append(
                f"| `{inst}` | {w['class']} | `{w['ort_m0_first_solution']}` | "
                f"{ws_int_str} / {ws_sc_str} | "
                f"{w['ortools_objective_int']} / {w['ortools_objective_scaled']:.6f} | {imp_str} | "
                f"{w['ort_m0_co2_em1_kg']:.6f} | {w['ort_m1_ws_co2_em1_kg']:.6f} | "
                f"{w['em1_diff_kg']:+.6f} | {w['rounding_bound_kg']:.6f} | {w['within_guarantee']} |"
            )
        lines.append("")

    if ws0_paired["instances"]:
        lines.append("### 2c. `ORT_M0_WS` (Warm-Started Equal-Budget Control) vs `ORT_M0`")
        lines.append("")
        _append_paired_table(lines, ws0_paired)

        lines.append("#### Warm-Start Control Guarantee Check (`ORT_M0_WS` vs `ORT_M0`)")
        lines.append("")
        lines.append("| Instance | Class | ORT_M0 Strategy | `ws_objective` (int / km) | Final `ORT_M0_WS` (int / km) | Int Obj Delta | `ORT_M0` Dist (km) | `ORT_M0_WS` Dist (km) | Dist Diff (km) | Rounding Bound (km) | Guarantee Pass |")
        lines.append("|---|---|---|---:|---:|---:|---:|---:|---:|---:|---|")
        for inst in ws0_paired["instances"]:
            w = ws0_paired["per_instance"][inst]
            ws_int_str = str(w["ws_objective"]) if w["ws_objective"] is not None else "n/a"
            ws_sc_str = f"{w['ws_objective_scaled']:.6f}" if w["ws_objective_scaled"] is not None else "n/a"
            imp_str = f"{-w['ws_int_obj_improvement']:+d}" if w["ws_int_obj_improvement"] is not None else "n/a"
            lines.append(
                f"| `{inst}` | {w['class']} | `{w['ort_m0_first_solution']}` | "
                f"{ws_int_str} / {ws_sc_str} | "
                f"{w['ortools_objective_int']} / {w['ortools_objective_scaled']:.6f} | {imp_str} | "
                f"{w['ort_m0_distance_km']:.6f} | {w['ort_m0_ws_distance_km']:.6f} | "
                f"{w['dist_diff_km']:+.6f} | {w['rounding_bound_km']:.6f} | {w['within_guarantee']} |"
            )
        lines.append("")

    lines.append("### 2d. `ORT_M1` (Cold Start) vs `ORT_M0`")
    lines.append("")
    if not paired["instances"]:
        lines.append("No valid matched `ORT_M1` vs `ORT_M0` pairs available.")
        lines.append("")
        (out_dir / "ortools_summary.md").write_text("\n".join(lines), encoding="utf-8")
        return
    _append_paired_table(lines, paired)

    # 3. 4-Way Table per Class
    lines.append("## 3. Multi-Arm Comparison per Solomon Class (Matched Instances)")
    lines.append("")
    lines.append("| Scope | n | jsprit 2k M0 (mean5 / best5) CO2 | jsprit 2k M1 (mean5 / best5) CO2 | jsprit 10k M0 (mean5 / best5) CO2 | jsprit 10k M1 (mean5 / best5) CO2 | ORT_M0 CO2 | ORT_M1 CO2 | ORT_M0_WS CO2 | ORT_M1_WS CO2 | jsprit 2k M0/M1 Dist (best5) | ORT_M0 / M1 / M0_WS / M1_WS Dist |")
    lines.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|")

    rows_4w: list[tuple[str, dict]] = [
        (cls, four_way["by_class"][cls]) for cls in SOLOMON_CLASSES if cls in four_way["by_class"]
    ]
    rows_4w.append(("ALL", four_way["all_matched"]))
    if four_way["all_2series_matched"]:
        rows_4w.append(("ALL_2series", four_way["all_2series_matched"]))

    for label, grp in rows_4w:
        j2 = grp["jsprit_2k"]
        j10 = grp["jsprit_10k"]
        ort = grp["ortools"]
        j10_m0 = f"{j10['m0_mean_co2_em1_kg']:.3f} / {j10['m0_best_co2_em1_kg']:.3f}" if j10 else "n/a"
        j10_m1 = f"{j10['m1_mean_co2_em1_kg']:.3f} / {j10['m1_best_co2_em1_kg']:.3f}" if j10 else "n/a"
        ws0_co2_str = f"{ort['m0_ws_co2_em1_kg']:.3f}" if ort.get("m0_ws_co2_em1_kg") is not None else "n/a"
        ws_co2_str = f"{ort['m1_ws_co2_em1_kg']:.3f}" if ort.get("m1_ws_co2_em1_kg") is not None else "n/a"
        ws0_dist_str = f"{ort['m0_ws_distance_km']:.3f}" if ort.get("m0_ws_distance_km") is not None else "n/a"
        ws_dist_str = f"{ort['m1_ws_distance_km']:.3f}" if ort.get("m1_ws_distance_km") is not None else "n/a"
        lines.append(
            f"| `{label}` | {grp['n']} | "
            f"{j2['m0_mean_co2_em1_kg']:.3f} / {j2['m0_best_co2_em1_kg']:.3f} | "
            f"{j2['m1_mean_co2_em1_kg']:.3f} / {j2['m1_best_co2_em1_kg']:.3f} | "
            f"{j10_m0} | {j10_m1} | "
            f"{ort['m0_co2_em1_kg']:.3f} | {ort['m1_co2_em1_kg']:.3f} | {ws0_co2_str} | {ws_co2_str} | "
            f"{j2['m0_best_distance_km']:.3f} / {j2['m1_best_distance_km']:.3f} | "
            f"{ort['m0_distance_km']:.3f} / {ort['m1_distance_km']:.3f} / {ws0_dist_str} / {ws_dist_str} |"
        )
    lines.append("")

    # 4. Per-instance 4-way table
    lines.append("## 4. Per-Instance Comparison")
    lines.append("")
    lines.append("| Instance | Class | First Solution | jsprit 2k M0 Best Dist / EM1 | jsprit 2k M1 Best Dist / EM1 | jsprit 10k M0 Best Dist / EM1 | jsprit 10k M1 Best Dist / EM1 | ORT_M0 Dist / EM1 | ORT_M1 Dist / EM1 | ORT dCO2 (%) | ORT dDist (%) | ORT_M0_WS Dist / EM1 | ORT_M1_WS Dist / EM1 | WS dCO2 (%) | WS dDist (%) | EqB dCO2 (%) | EqB dDist (%) |")
    lines.append("|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|")
    for inst in paired["instances"]:
        fw = four_way["per_instance"][inst]
        op = paired["per_instance"][inst]
        ws_op = ws_paired["per_instance"].get(inst)
        ws0_op = ws0_paired["per_instance"].get(inst)
        eq_op = eq_paired["per_instance"].get(inst)
        j2 = fw["jsprit_2k"]
        j10 = fw["jsprit_10k"]
        j10_m0 = f"{j10['m0_best_distance_km']:.3f} / {j10['m0_best_co2_em1_kg']:.3f}" if j10 else "n/a"
        j10_m1 = f"{j10['m1_best_distance_km']:.3f} / {j10['m1_best_co2_em1_kg']:.3f}" if j10 else "n/a"
        ws0_cell = f"{ws0_op['ort_m0_ws_distance_km']:.3f} / {ws0_op['ort_m0_ws_co2_em1_kg']:.3f}" if ws0_op else "n/a"
        ws_cell = f"{ws_op['ort_m1_ws_distance_km']:.3f} / {ws_op['ort_m1_ws_co2_em1_kg']:.3f}" if ws_op else "n/a"
        ws_dco2 = f"{ws_op['dco2_em1_pct']:+.3f}%" if ws_op else "n/a"
        ws_ddist = f"{ws_op['ddistance_pct']:+.3f}%" if ws_op else "n/a"
        eq_dco2 = f"{eq_op['dco2_em1_pct']:+.3f}%" if eq_op else "n/a"
        eq_ddist = f"{eq_op['ddistance_pct']:+.3f}%" if eq_op else "n/a"
        lines.append(
            f"| `{inst}` | {fw['class']} | `{op['first_solution']}` | "
            f"{j2['m0_best_distance_km']:.3f} / {j2['m0_best_co2_em1_kg']:.3f} | "
            f"{j2['m1_best_distance_km']:.3f} / {j2['m1_best_co2_em1_kg']:.3f} | "
            f"{j10_m0} | {j10_m1} | "
            f"{op['ort_m0_distance_km']:.3f} / {op['ort_m0_co2_em1_kg']:.3f} | "
            f"{op['ort_m1_distance_km']:.3f} / {op['ort_m1_co2_em1_kg']:.3f} | "
            f"{op['dco2_em1_pct']:+.3f}% | {op['ddistance_pct']:+.3f}% | "
            f"{ws0_cell} | {ws_cell} | {ws_dco2} | {ws_ddist} | {eq_dco2} | {eq_ddist} |"
        )
    lines.append("")

    (out_dir / "ortools_summary.md").write_text("\n".join(lines), encoding="utf-8")


def main() -> None:
    parser = argparse.ArgumentParser(description="Independent gvrp_eval verification and 4-way OR-Tools comparison.")
    parser.add_argument(
        "ortools_dirs",
        metavar="ortools_dir",
        type=Path,
        nargs="+",
        help="One or more OR-Tools output directories containing results.csv and routes/",
    )
    parser.add_argument("--bundles-dir", type=Path, default=DEFAULT_BUNDLES_DIR, help="Path to e1 bundles directory")
    parser.add_argument("--out-dir", type=Path, default=RESULTS_DIR, help="Output directory for summary and figure")
    args = parser.parse_args()

    ortools_dirs = [d.resolve() for d in args.ortools_dirs]
    bundles_dir = args.bundles_dir.resolve()
    out_dir = args.out_dir.resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    records, verif = evaluate_ortools_runs(ortools_dirs, bundles_dir)
    paired = analyze_ortools_paired(records)
    ws_paired = analyze_ortools_ws_paired(records)
    ws0_paired = analyze_ortools_ws0_paired(records)
    eq_paired = analyze_ortools_ws_equal_budget_paired(records)
    ws_obj_imp = summarize_ws_objective_improvement(records)
    verif["loud_warnings"].extend(paired["pair_warnings"])
    verif["loud_warnings"].extend(ws_paired["pair_warnings"])
    verif["loud_warnings"].extend(ws0_paired["pair_warnings"])
    verif["loud_warnings"].extend(eq_paired["pair_warnings"])
    four_way = build_four_way_table(paired, ws_paired, ws0_paired)

    summary = {
        "ortools_dir": str(ortools_dirs[0]),
        "ortools_dirs": [str(d) for d in ortools_dirs],
        "bundles_dir": str(bundles_dir),
        "primary_comparison": "ORT_M1_WS_vs_ORT_M0_WS",
        "verification": verif,
        "records": records,
        "ortools_paired": paired,
        "ortools_ws_paired": ws_paired,
        "ortools_ws0_paired": ws0_paired,
        "ortools_ws_equal_budget_paired": eq_paired,
        "ws_objective_improvement": ws_obj_imp,
        "four_way": four_way,
    }

    (out_dir / "ortools_summary.json").write_text(
        json.dumps(summary, indent=2, sort_keys=True, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )
    write_summary_md(summary, out_dir)
    make_figure(summary, out_dir)

    ws_imp_str = ", ".join(
        f"{arm}: {blk['mean_improvement_pct']:+.4f}% (n={blk['n']})"
        for arm, blk in ws_obj_imp.items()
    ) or "none"
    print(
        f"DONE: evaluated {verif['runs']} selected OR-Tools route sets "
        f"(raw={verif['raw_rows_loaded']}, duplicates_replaced={verif['duplicates_replaced']}); "
        f"pairs={paired['included_pairs']}; excluded_pairs={len(paired['excluded_pairs'])}; "
        f"fallback_pairs={paired['fallback_pairs_count']}; strategies={paired['pairs_by_strategy']}; "
        f"eq_pairs={eq_paired['included_pairs']}; ws_pairs={ws_paired['included_pairs']}; ws0_pairs={ws0_paired['included_pairs']}; "
        f"ws_guarantee_violations={ws_paired['ws_guarantee_violations']}; ws0_guarantee_violations={ws0_paired['ws0_guarantee_violations']}; "
        f"ws_obj_mean_improvement=[{ws_imp_str}]; "
        f"feasible={verif['all_feasible']}; 100pct_served={verif['all_100pct_served']}; "
        f"obj_bound_exceeded={verif['obj_bound_exceeded_count']}; "
        f"loud_warnings={len(verif['loud_warnings'])}; wrote ortools_summary.json, ortools_summary.md, fig5_ortools.png/pdf to {out_dir}"
    )


if __name__ == "__main__":
    main()
