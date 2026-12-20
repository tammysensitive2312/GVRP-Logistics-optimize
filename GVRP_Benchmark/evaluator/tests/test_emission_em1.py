"""Tests for EM1-load-linear-v1 emission model (DESIGN.md §6).

Hand-computed 2-stop example:
  Vehicle type T1:
    capacity Q = 100 kg
    e_ref = 350 g CO2/km, delta = 0.2
    e_empty = (1 - 0.2) * 350 = 280 g/km
    e_full  = (1 + 0.2) * 350 = 420 g/km
    slope   = (e_full - e_empty) / Q = 140 / 100 = 1.4 g/(km*kg)
  Orders:
    O1: demand 60 kg
    O2: demand 20 kg
  Route A (heavy first: depot -> O1 -> O2 -> depot) with legs 10 km, 5 km, 15 km (total 30 km):
    leg 0 (depot -> O1): D = 10 km, load_leg = 60 + 20 = 80 kg
      factor = 280 + 140 * (80 / 100) = 280 + 112 = 392 g/km
      co2    = 10 * 392 / 1000 = 3.920 kg
    leg 1 (O1 -> O2):    D = 5 km,  load_leg = 20 kg
      factor = 280 + 140 * (20 / 100) = 280 + 28 = 308 g/km
      co2    = 5 * 308 / 1000  = 1.540 kg
    leg 2 (O2 -> depot): D = 15 km, load_leg = 0 kg
      factor = 280 + 140 * (0 / 100)  = 280 g/km
      co2    = 15 * 280 / 1000 = 4.200 kg
    Total EM1 = 3.920 + 1.540 + 4.200 = 9.660 kg
    Total EM0 = 30 * 350 / 1000 = 10.500 kg
    CO2 cost at 150,000 VND/t = 9.660 / 1000 * 150,000 = 1449.0 VND

  Route B (reversed: depot -> O2 -> O1 -> depot) with reversed legs 15 km, 5 km, 10 km (total 30 km):
    leg 0 (depot -> O2): D = 15 km, load_leg = 20 + 60 = 80 kg -> 15 * 392 / 1000 = 5.880 kg
    leg 1 (O2 -> O1):    D = 5 km,  load_leg = 60 kg      -> factor = 280 + 140*(60/100) = 364 g/km -> 5 * 364 / 1000 = 1.820 kg
    leg 2 (O1 -> depot): D = 10 km, load_leg = 0 kg       -> 10 * 280 / 1000 = 2.800 kg
    Total EM1 = 5.880 + 1.820 + 2.800 = 10.500 kg (!= 9.660 kg)
    Total EM0 = 30 * 350 / 1000 = 10.500 kg (unchanged)
"""

from __future__ import annotations

import copy
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

from gvrp_eval import solomon  # noqa: E402
from gvrp_eval.emission import EM0, EM1, route_co2_kg  # noqa: E402
from gvrp_eval.evaluate import evaluate  # noqa: E402
from gvrp_eval.model import InputError, Leg, canonical_sha256, parse_instance, parse_route_set  # noqa: E402


def two_stop_bundle(emission_model_id: str = EM1, delta: float | None = 0.2) -> dict:
    vt = {
        "id": "T1",
        "capacity": {"value": 100, "unit": "kg"},
        "fixed_cost_vnd": 0,
        "cost_per_km_vnd": 5000,
        "cost_per_hour_vnd": 0,
        "max_distance_km": None,
        "max_duration_h": None,
        "emission_factor": {"value": 350, "unit": "g_co2_per_km", "provenance": "test"},
        "skills": [],
    }
    if delta is not None:
        vt["emission_load"] = {"delta": delta, "provenance": "test delta"}
    return {
        "meta": {"instance_id": "em1-hand-2stop", "source": "hand-computed test"},
        "params": {
            "carbon_price_vnd_per_t": 150000,
            "emission_model_id": emission_model_id,
            "time_window_mode": "STRICT",
            "default_shift_start": "08:00",
            "coordinates": "planar",
        },
        "depots": [{"id": "D1", "lat": 0.0, "lng": 0.0}],
        "vehicle_types": [vt],
        "vehicles": [
            {"id": "V1", "vehicle_type_id": "T1", "start_depot_id": "D1", "end_depot_id": "D1", "lez_skills": []}
        ],
        "orders": [
            {"id": "O1", "lat": 10000.0, "lng": 0.0, "demand": {"value": 60, "unit": "kg"},
             "tw_start": None, "tw_end": None, "service_time_s": 0},
            {"id": "O2", "lat": 15000.0, "lng": 0.0, "demand": {"value": 20, "unit": "kg"},
             "tw_start": None, "tw_end": None, "service_time_s": 0},
        ],
    }


def two_stop_routes(stops: list[str], leg_distances_km: list[float]) -> dict:
    return {
        "meta": {"producer": "test", "run_id": "r1"},
        "leg_units": {"distance": "km", "time": "s"},
        "routes": [
            {
                "vehicle_id": "V1",
                "start_time": None,
                "stops": stops,
                "legs": [{"distance": d, "time": d * 100.0} for d in leg_distances_km],
            }
        ],
        "unassigned": [],
    }


class EmissionEm1(unittest.TestCase):
    def test_hand_computed_two_stop_example(self):
        bundle = two_stop_bundle(EM1, delta=0.2)
        routes = two_stop_routes(["O1", "O2"], [10.0, 5.0, 15.0])
        res = evaluate(parse_instance(bundle), parse_route_set(routes))
        m = res["metrics"]
        r0 = res["routes"][0]

        self.assertTrue(m["feasible"])
        self.assertAlmostEqual(m["distance_km"], 30.0, places=12)
        self.assertAlmostEqual(r0["co2_kg"], 9.660, places=12)
        self.assertAlmostEqual(r0["co2_kg_em0"], 10.500, places=12)
        self.assertAlmostEqual(r0["co2_kg_em1"], 9.660, places=12)
        self.assertAlmostEqual(m["co2_kg"], 9.660, places=12)
        self.assertAlmostEqual(m["co2_kg_em0"], 10.500, places=12)
        self.assertAlmostEqual(m["co2_kg_em1"], 9.660, places=12)
        self.assertAlmostEqual(m["co2_cost_vnd"], 1449.0, places=9)
        self.assertFalse(m["co2_distance_collinear"])
        self.assertEqual(res["params"]["emission_load_provenance"], ["test delta"])

    def test_route_reversal_changes_em1_not_em0(self):
        bundle = two_stop_bundle(EM1, delta=0.2)
        inst = parse_instance(bundle)
        fwd = evaluate(inst, parse_route_set(two_stop_routes(["O1", "O2"], [10.0, 5.0, 15.0])))
        rev = evaluate(inst, parse_route_set(two_stop_routes(["O2", "O1"], [15.0, 5.0, 10.0])))

        self.assertAlmostEqual(fwd["metrics"]["co2_kg_em0"], 10.500, places=12)
        self.assertAlmostEqual(rev["metrics"]["co2_kg_em0"], 10.500, places=12)
        self.assertAlmostEqual(fwd["metrics"]["co2_kg_em1"], 9.660, places=12)
        self.assertAlmostEqual(rev["metrics"]["co2_kg_em1"], 10.500, places=12)
        self.assertLess(fwd["metrics"]["co2_kg_em1"], rev["metrics"]["co2_kg_em1"])

        # Symmetric equilateral legs (10 km each): distance and EM0 equal, heavy-first still strictly lower EM1.
        sym_fwd = evaluate(inst, parse_route_set(two_stop_routes(["O1", "O2"], [10.0, 10.0, 10.0])))
        sym_rev = evaluate(inst, parse_route_set(two_stop_routes(["O2", "O1"], [10.0, 10.0, 10.0])))
        self.assertAlmostEqual(sym_fwd["metrics"]["co2_kg_em0"], sym_rev["metrics"]["co2_kg_em0"], places=12)
        self.assertLess(sym_fwd["metrics"]["co2_kg_em1"], sym_rev["metrics"]["co2_kg_em1"])

    def test_delta_zero_equals_em0(self):
        bundle = two_stop_bundle(EM1, delta=0.0)
        routes = two_stop_routes(["O1", "O2"], [10.0, 5.0, 15.0])
        res = evaluate(parse_instance(bundle), parse_route_set(routes))
        m = res["metrics"]
        r0 = res["routes"][0]

        self.assertAlmostEqual(r0["co2_kg"], r0["co2_kg_em0"], places=12)
        self.assertAlmostEqual(r0["co2_kg_em1"], r0["co2_kg_em0"], places=12)
        self.assertAlmostEqual(m["co2_kg"], m["co2_kg_em0"], places=12)
        self.assertAlmostEqual(m["co2_kg_em1"], m["co2_kg_em0"], places=12)
        self.assertTrue(m["co2_distance_collinear"])

    def test_em0_bundle_with_and_without_emission_load(self):
        # With emission_load present under EM0: co2_kg uses EM0, both co2_kg_em0 and co2_kg_em1 are reported.
        with_el = two_stop_bundle(EM0, delta=0.2)
        routes = two_stop_routes(["O1", "O2"], [10.0, 5.0, 15.0])
        res_with = evaluate(parse_instance(with_el), parse_route_set(routes))
        self.assertAlmostEqual(res_with["metrics"]["co2_kg"], 10.500, places=12)
        self.assertAlmostEqual(res_with["metrics"]["co2_kg_em0"], 10.500, places=12)
        self.assertAlmostEqual(res_with["metrics"]["co2_kg_em1"], 9.660, places=12)
        self.assertAlmostEqual(res_with["routes"][0]["co2_kg_em0"], 10.500, places=12)
        self.assertAlmostEqual(res_with["routes"][0]["co2_kg_em1"], 9.660, places=12)
        self.assertTrue(res_with["metrics"]["co2_distance_collinear"])

        # Without emission_load under EM0: preserves existing output shape (no dual fields).
        without_el = two_stop_bundle(EM0, delta=None)
        res_without = evaluate(parse_instance(without_el), parse_route_set(routes))
        self.assertAlmostEqual(res_without["metrics"]["co2_kg"], 10.500, places=12)
        self.assertNotIn("co2_kg_em0", res_without["metrics"])
        self.assertNotIn("co2_kg_em1", res_without["metrics"])
        self.assertNotIn("co2_kg_em0", res_without["routes"][0])
        self.assertNotIn("co2_kg_em1", res_without["routes"][0])

    def test_missing_or_invalid_emission_load_raises(self):
        missing = two_stop_bundle(EM1, delta=None)
        with self.assertRaises(InputError):
            parse_instance(missing)

        for bad_delta in (-0.01, 1.0, 1.2, float("nan"), float("inf"), True, "0.2"):
            bad = two_stop_bundle(EM1, delta=0.2)
            bad["vehicle_types"][0]["emission_load"]["delta"] = bad_delta
            with self.assertRaises(InputError, msg=f"expected InputError for delta={bad_delta!r}"):
                parse_instance(bad)

        blank_prov = two_stop_bundle(EM1, delta=0.2)
        blank_prov["vehicle_types"][0]["emission_load"]["provenance"] = "   "
        with self.assertRaises(InputError):
            parse_instance(blank_prov)

        not_dict = two_stop_bundle(EM1, delta=0.2)
        not_dict["vehicle_types"][0]["emission_load"] = 0.2
        with self.assertRaises(InputError):
            parse_instance(not_dict)

        # Direct emission call validations
        inst = parse_instance(two_stop_bundle(EM0, delta=None))
        vt_no_el = inst.vehicle_types["T1"]
        with self.assertRaises(InputError):
            route_co2_kg(EM1, 30.0, vt_no_el, legs=[Leg(1000, 10)], stop_demands=[])

        zero_cap = copy.deepcopy(two_stop_bundle(EM1, delta=0.2))
        zero_cap["vehicle_types"][0]["capacity"]["value"] = 0
        inst_zc = parse_instance(zero_cap)
        with self.assertRaises(InputError):
            route_co2_kg(EM1, 0.0, inst_zc.vehicle_types["T1"], legs=[Leg(0.0, 0.0)], stop_demands=[])

    def test_solomon_to_gvrp_bundle(self):
        toy = """TOY

VEHICLE
NUMBER     CAPACITY
   2          100

CUSTOMER
CUST NO.  XCOORD.   YCOORD.    DEMAND   READY TIME  DUE DATE   SERVICE   TIME

    0       0          0          0          0        100          0
    1       10         0         60          0        100          0
    2       15         0         20          0        100          0
"""
        parsed = solomon.parse_instance_text(toy)
        bundle = solomon.to_gvrp_bundle(parsed, delta=0.124)
        inst = parse_instance(bundle)
        self.assertEqual(inst.sha256, bundle["meta"]["sha256"])
        self.assertEqual(inst.sha256, canonical_sha256(bundle))
        self.assertEqual(inst.params.emission_model_id, EM1)
        self.assertAlmostEqual(inst.vehicle_types["K"].emission_load_delta, 0.124)
        self.assertAlmostEqual(inst.vehicle_types["K"].emission_g_per_km, 350.0)
        self.assertAlmostEqual(inst.vehicle_types["K"].cost_per_km_vnd, 5000.0)
        self.assertAlmostEqual(inst.params.carbon_price_vnd_per_t, 150000.0)

        # 1 benchmark unit = 1 km = 1000 m, 1 time unit = 1 s: depot(0,0)->1(10,0)->2(15,0)->depot(0,0) = 10+5+15 = 30 km
        rs_data = {
            "meta": {"producer": "test", "run_id": "toy-gvrp", "instance_sha256": inst.sha256},
            "leg_units": {"distance": "m", "time": "s", "distance_truncation": 0.0},
            "routes": [
                {
                    "vehicle_id": "K1",
                    "start_time": None,
                    "stops": ["1", "2"],
                    "legs": [
                        {"distance": 10000.0, "time": 10.0},
                        {"distance": 5000.0, "time": 5.0},
                        {"distance": 15000.0, "time": 15.0},
                    ],
                }
            ],
            "unassigned": [],
        }
        res = evaluate(inst, parse_route_set(rs_data))
        self.assertTrue(res["metrics"]["feasible"])
        self.assertAlmostEqual(res["metrics"]["distance_km"], 30.0)
        self.assertAlmostEqual(res["metrics"]["distance_cost_vnd"], 150000.0)
        self.assertAlmostEqual(res["metrics"]["co2_kg_em0"], 10.5)
        self.assertLess(res["metrics"]["co2_kg_em1"], res["metrics"]["co2_kg_em0"])


if __name__ == "__main__":
    unittest.main()
