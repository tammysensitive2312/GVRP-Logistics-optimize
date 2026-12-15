package org.truong.gvrp_engine_api.emission;

import java.util.Objects;

/**
 * Immutable linear load-dependent emission model (M1) for a vehicle type.
 * <p>
 * {@code e_ref} (g CO2/km) is anchored as the 50%-laden factor, with symmetric
 * empty/full bounds {@code e_empty = (1 - delta) * e_ref} and
 * {@code e_full = (1 + delta) * e_ref} for {@code delta in [0, 1)} and
 * positive {@code capacity} (dimension-0 capacity units).
 */
public final class LoadDependentEmission {

    private final double eRef;
    private final double delta;
    private final int capacity;

    public LoadDependentEmission(double eRef, double delta, int capacity) {
        if (!Double.isFinite(eRef) || eRef < 0.0) {
            throw new IllegalArgumentException("eRef must be finite and >= 0, got: " + eRef);
        }
        if (!Double.isFinite(delta) || delta < 0.0 || delta >= 1.0) {
            throw new IllegalArgumentException("delta must be finite and in [0, 1), got: " + delta);
        }
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be > 0, got: " + capacity);
        }
        this.eRef = eRef;
        this.delta = delta;
        this.capacity = capacity;
    }

    public double eRef() {
        return eRef;
    }

    public double delta() {
        return delta;
    }

    public int capacity() {
        return capacity;
    }

    /**
     * Emission factor when empty (g CO2/km).
     */
    public double eEmpty() {
        return (1.0 - delta) * eRef;
    }

    /**
     * Emission factor when 100% laden (g CO2/km).
     */
    public double eFull() {
        return (1.0 + delta) * eRef;
    }

    /**
     * Emission slope per capacity unit: {@code s = (e_full - e_empty) / Q = 2 * delta * e_ref / Q}
     * in g CO2 / (km * capacity unit).
     */
    public double slopePerUnit() {
        return (2.0 * delta * eRef) / (double) capacity;
    }

    /**
     * Monetary load-emission coefficient {@code kappa_v = w_e * s_v * carbonPricePerTon / 1e9}
     * in VND / (capacity unit * metre).
     */
    public double kappa(double co2Weight, double carbonPricePerTon) {
        if (!Double.isFinite(co2Weight) || co2Weight < 0.0) {
            throw new IllegalArgumentException("co2Weight must be finite and >= 0, got: " + co2Weight);
        }
        if (!Double.isFinite(carbonPricePerTon) || carbonPricePerTon < 0.0) {
            throw new IllegalArgumentException("carbonPricePerTon must be finite and >= 0, got: " + carbonPricePerTon);
        }
        return co2Weight * slopePerUnit() * carbonPricePerTon / 1_000_000_000.0;
    }

    /**
     * CO2 emissions (grams) on an arc of length {@code distanceMeters} carrying {@code load}
     * capacity units.
     */
    public double arcGrams(double distanceMeters, double load) {
        if (!Double.isFinite(distanceMeters) || distanceMeters < 0.0) {
            throw new IllegalArgumentException("distanceMeters must be finite and >= 0, got: " + distanceMeters);
        }
        if (!Double.isFinite(load) || load < 0.0) {
            throw new IllegalArgumentException("load must be finite and >= 0, got: " + load);
        }
        return (distanceMeters / 1000.0) * (eEmpty() + slopePerUnit() * load);
    }

    /**
     * Route CO2 emissions (grams) computed by summing arc emissions directly.
     * For {@code m} stops, {@code arcDistancesMeters} must have length {@code m + 1}
     * (from start through each stop and back to end); an empty route may also pass 0 or 1 arc.
     */
    public double routeGramsArcForm(double[] arcDistancesMeters, int[] sizesInVisitOrder) {
        validateRouteArrays(arcDistancesMeters, sizesInVisitOrder);
        if (sizesInVisitOrder.length == 0) {
            if (arcDistancesMeters.length == 0) {
                return 0.0;
            }
            return arcGrams(arcDistancesMeters[0], 0.0);
        }

        long remainingLoad = 0L;
        for (int size : sizesInVisitOrder) {
            remainingLoad += size;
        }

        double grams = 0.0;
        for (int t = 0; t < sizesInVisitOrder.length; t++) {
            grams += arcGrams(arcDistancesMeters[t], (double) remainingLoad);
            remainingLoad -= sizesInVisitOrder[t];
        }
        grams += arcGrams(arcDistancesMeters[sizesInVisitOrder.length], 0.0);
        return grams;
    }

    /**
     * Route CO2 emissions (grams) computed by summing arc emissions directly for
     * unscaled floating-point demands (e.g. raw order DTO demands).
     * For {@code m} stops, {@code arcDistancesMeters} must have length {@code m + 1}
     * (from start through each stop and back to end); an empty route may also pass 0 or 1 arc.
     */
    public double routeGramsArcForm(double[] arcDistancesMeters, double[] demandsInVisitOrder) {
        validateRouteArrays(arcDistancesMeters, demandsInVisitOrder);
        if (demandsInVisitOrder.length == 0) {
            if (arcDistancesMeters.length == 0) {
                return 0.0;
            }
            return arcGrams(arcDistancesMeters[0], 0.0);
        }

        int m = demandsInVisitOrder.length;
        double[] loadOnArc = new double[m];
        double suffixLoad = 0.0;
        for (int t = m - 1; t >= 0; t--) {
            suffixLoad += demandsInVisitOrder[t];
            loadOnArc[t] = suffixLoad;
        }

        double grams = 0.0;
        for (int t = 0; t < m; t++) {
            grams += arcGrams(arcDistancesMeters[t], loadOnArc[t]);
        }
        grams += arcGrams(arcDistancesMeters[m], 0.0);
        return grams;
    }

    /**
     * Route CO2 emissions (grams) computed via the closed-form identity
     * {@code e_empty * D_r / 1000 + s * sum_k (q_k * A_k) / 1000}.
     */
    public double routeGramsClosedForm(double[] arcDistancesMeters, int[] sizesInVisitOrder) {
        validateRouteArrays(arcDistancesMeters, sizesInVisitOrder);
        if (sizesInVisitOrder.length == 0) {
            if (arcDistancesMeters.length == 0) {
                return 0.0;
            }
            return arcGrams(arcDistancesMeters[0], 0.0);
        }

        double totalDistance = 0.0;
        double arrivalDistance = 0.0;
        double weightedArrivalDistance = 0.0;
        for (int k = 0; k < sizesInVisitOrder.length; k++) {
            double leg = arcDistancesMeters[k];
            arrivalDistance += leg;
            totalDistance += leg;
            weightedArrivalDistance += (double) sizesInVisitOrder[k] * arrivalDistance;
        }
        totalDistance += arcDistancesMeters[sizesInVisitOrder.length];
        return (eEmpty() * totalDistance / 1000.0) + (slopePerUnit() * weightedArrivalDistance / 1000.0);
    }

    /**
     * Route CO2 emissions (grams) computed directly from total route length (m),
     * per-customer arrival distances from start (m), and customer sizes.
     */
    public double routeGramsClosedForm(
            double totalDistanceMeters,
            double[] arrivalDistancesMeters,
            int[] sizesInVisitOrder) {
        if (!Double.isFinite(totalDistanceMeters) || totalDistanceMeters < 0.0) {
            throw new IllegalArgumentException(
                    "totalDistanceMeters must be finite and >= 0, got: " + totalDistanceMeters);
        }
        Objects.requireNonNull(arrivalDistancesMeters, "arrivalDistancesMeters must not be null");
        Objects.requireNonNull(sizesInVisitOrder, "sizesInVisitOrder must not be null");
        if (arrivalDistancesMeters.length != sizesInVisitOrder.length) {
            throw new IllegalArgumentException("arrivalDistancesMeters and sizesInVisitOrder must have equal length");
        }

        double weightedArrivalDistance = 0.0;
        for (int k = 0; k < sizesInVisitOrder.length; k++) {
            double arrival = arrivalDistancesMeters[k];
            int size = sizesInVisitOrder[k];
            if (!Double.isFinite(arrival) || arrival < 0.0) {
                throw new IllegalArgumentException(
                        "arrivalDistancesMeters[" + k + "] must be finite and >= 0, got: " + arrival);
            }
            if (size < 0) {
                throw new IllegalArgumentException(
                        "sizesInVisitOrder[" + k + "] must be >= 0, got: " + size);
            }
            weightedArrivalDistance += (double) size * arrival;
        }
        return (eEmpty() * totalDistanceMeters / 1000.0) + (slopePerUnit() * weightedArrivalDistance / 1000.0);
    }

    private static void validateRouteArrays(double[] arcDistancesMeters, int[] sizesInVisitOrder) {
        Objects.requireNonNull(arcDistancesMeters, "arcDistancesMeters must not be null");
        Objects.requireNonNull(sizesInVisitOrder, "sizesInVisitOrder must not be null");
        if (sizesInVisitOrder.length == 0) {
            if (arcDistancesMeters.length > 1) {
                throw new IllegalArgumentException(
                        "Empty route expects 0 or 1 arc distance, got: " + arcDistancesMeters.length);
            }
        } else if (arcDistancesMeters.length != sizesInVisitOrder.length + 1) {
            throw new IllegalArgumentException(
                    "Expected " + (sizesInVisitOrder.length + 1) + " arc distances, got: " + arcDistancesMeters.length);
        }

        for (int i = 0; i < arcDistancesMeters.length; i++) {
            double d = arcDistancesMeters[i];
            if (!Double.isFinite(d) || d < 0.0) {
                throw new IllegalArgumentException(
                        "arcDistancesMeters[" + i + "] must be finite and >= 0, got: " + d);
            }
        }
        for (int i = 0; i < sizesInVisitOrder.length; i++) {
            int q = sizesInVisitOrder[i];
            if (q < 0) {
                throw new IllegalArgumentException(
                        "sizesInVisitOrder[" + i + "] must be >= 0, got: " + q);
            }
        }
    }

    private static void validateRouteArrays(double[] arcDistancesMeters, double[] demandsInVisitOrder) {
        Objects.requireNonNull(arcDistancesMeters, "arcDistancesMeters must not be null");
        Objects.requireNonNull(demandsInVisitOrder, "demandsInVisitOrder must not be null");
        if (demandsInVisitOrder.length == 0) {
            if (arcDistancesMeters.length > 1) {
                throw new IllegalArgumentException(
                        "Empty route expects 0 or 1 arc distance, got: " + arcDistancesMeters.length);
            }
        } else if (arcDistancesMeters.length != demandsInVisitOrder.length + 1) {
            throw new IllegalArgumentException(
                    "Expected " + (demandsInVisitOrder.length + 1) + " arc distances, got: " + arcDistancesMeters.length);
        }

        for (int i = 0; i < arcDistancesMeters.length; i++) {
            double d = arcDistancesMeters[i];
            if (!Double.isFinite(d) || d < 0.0) {
                throw new IllegalArgumentException(
                        "arcDistancesMeters[" + i + "] must be finite and >= 0, got: " + d);
            }
        }
        for (int i = 0; i < demandsInVisitOrder.length; i++) {
            double q = demandsInVisitOrder[i];
            if (!Double.isFinite(q) || q < 0.0) {
                throw new IllegalArgumentException(
                        "demandsInVisitOrder[" + i + "] must be finite and >= 0, got: " + q);
            }
        }
    }
}
