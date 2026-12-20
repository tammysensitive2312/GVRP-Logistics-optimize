package org.truong.gvrp_engine_api.emission;

/**
 * Emission model variants supported by the optimization engine.
 */
public enum EmissionModelType {
    /**
     * Distance-only emission model (default M0): constant per-km factor {@code e_ref}.
     */
    M0_DISTANCE,
    /**
     * Load-dependent linear emission model (M1): linear in carried load between
     * {@code e_empty = (1 - delta) * e_ref} and {@code e_full = (1 + delta) * e_ref}.
     */
    M1_LOAD_DEPENDENT
}
