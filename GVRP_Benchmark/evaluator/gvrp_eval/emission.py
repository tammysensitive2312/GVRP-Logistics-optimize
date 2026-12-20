"""Versioned emission models (DESIGN.md §6). Units: distance km, factor g CO2/km, result kg CO2."""

from __future__ import annotations

from collections.abc import Sequence

from .model import EM0, EM1, InputError, Leg, VehicleType

MODELS = (EM0, EM1)


def route_co2_em0_kg(distance_km: float, vehicle_type: VehicleType) -> float:
    """Tank-to-wheel, distance-based: D [km] * e [g/km] / 1000 [g/kg]."""
    return distance_km * vehicle_type.emission_g_per_km / 1000.0


def route_co2_em1_kg(
    legs: Sequence[Leg],
    stop_demands: Sequence[float],
    vehicle_type: VehicleType,
) -> float:
    """Load-linear tank-to-wheel emission (DESIGN.md §6):
    per leg: D_leg_km * (e_empty + (e_full - e_empty) * load_leg / capacity) / 1000.
    All deliveries of the route start on board on leg 0; load drops after each stop; return leg carries 0.
    """
    if vehicle_type.emission_load_delta is None:
        raise InputError(f"vehicle_type {vehicle_type.id}: emission_load is required for '{EM1}'")
    if vehicle_type.capacity <= 0:
        raise InputError(f"vehicle_type {vehicle_type.id}: capacity must be > 0 for '{EM1}'")
    if len(legs) != len(stop_demands) + 1:
        raise InputError(
            f"expected {len(stop_demands) + 1} legs for {len(stop_demands)} stops, got {len(legs)}"
        )

    loads = [0.0] * len(legs)
    running = 0.0
    for i in range(len(stop_demands) - 1, -1, -1):
        running += stop_demands[i]
        loads[i] = running

    delta = vehicle_type.emission_load_delta
    e_ref = vehicle_type.emission_g_per_km
    e_empty = (1.0 - delta) * e_ref
    e_full = (1.0 + delta) * e_ref
    cap = vehicle_type.capacity
    span = e_full - e_empty

    total_kg = 0.0
    for leg, load_leg in zip(legs, loads):
        d_km = leg.distance_m / 1000.0
        factor = e_empty + span * load_leg / cap
        total_kg += d_km * factor / 1000.0
    return total_kg


def route_co2_kg(
    model_id: str,
    distance_km: float,
    vehicle_type: VehicleType,
    *,
    legs: Sequence[Leg] | None = None,
    stop_demands: Sequence[float] | None = None,
) -> float:
    if model_id == EM0:
        return route_co2_em0_kg(distance_km, vehicle_type)
    if model_id == EM1:
        if legs is None or stop_demands is None:
            raise InputError(f"'{EM1}' requires legs and stop_demands")
        return route_co2_em1_kg(legs, stop_demands, vehicle_type)
    raise InputError(f"unknown emission_model_id '{model_id}'; known: {MODELS}")
