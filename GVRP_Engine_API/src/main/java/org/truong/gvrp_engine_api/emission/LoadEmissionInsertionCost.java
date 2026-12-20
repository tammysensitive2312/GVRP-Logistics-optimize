package org.truong.gvrp_engine_api.emission;

import com.graphhopper.jsprit.core.algorithm.state.StateId;
import com.graphhopper.jsprit.core.problem.constraint.SoftActivityConstraint;
import com.graphhopper.jsprit.core.problem.cost.VehicleRoutingTransportCosts;
import com.graphhopper.jsprit.core.problem.misc.JobInsertionContext;
import com.graphhopper.jsprit.core.problem.solution.route.activity.Start;
import com.graphhopper.jsprit.core.problem.solution.route.activity.TourActivity;
import com.graphhopper.jsprit.core.problem.solution.route.state.RouteAndActivityStateGetter;
import com.graphhopper.jsprit.core.problem.vehicle.Vehicle;

import java.util.Map;
import java.util.Objects;

/**
 * Exact O(1) soft activity constraint returning the incremental monetary load-dependent
 * emission cost of inserting {@code newAct} between {@code prevAct} and {@code nextAct}:
 * <pre>
 *     Delta = kappa_v * [ q * (A_i + d_ik) + L_ij * (d_ik + d_kj - d_ij) ]
 * </pre>
 */
public final class LoadEmissionInsertionCost implements SoftActivityConstraint {

    private final RouteAndActivityStateGetter stateManager;
    private final VehicleRoutingTransportCosts transportCosts;
    private final StateId arrivalDistanceStateId;
    private final StateId remainingSizeAfterStateId;
    private final StateId routeTotalSizeStateId;
    private final Map<String, Double> kappaByVehicleTypeId;

    public LoadEmissionInsertionCost(
            RouteAndActivityStateGetter stateManager,
            VehicleRoutingTransportCosts transportCosts,
            StateId arrivalDistanceStateId,
            StateId remainingSizeAfterStateId,
            StateId routeTotalSizeStateId,
            Map<String, Double> kappaByVehicleTypeId) {
        this.stateManager = Objects.requireNonNull(stateManager, "stateManager must not be null");
        this.transportCosts = Objects.requireNonNull(transportCosts, "transportCosts must not be null");
        this.arrivalDistanceStateId = Objects.requireNonNull(
                arrivalDistanceStateId, "arrivalDistanceStateId must not be null");
        this.remainingSizeAfterStateId = Objects.requireNonNull(
                remainingSizeAfterStateId, "remainingSizeAfterStateId must not be null");
        this.routeTotalSizeStateId = Objects.requireNonNull(
                routeTotalSizeStateId, "routeTotalSizeStateId must not be null");
        this.kappaByVehicleTypeId = validateAndCopyKappaMap(kappaByVehicleTypeId);
    }

    @Override
    public double getCosts(
            JobInsertionContext iFacts,
            TourActivity prevAct,
            TourActivity newAct,
            TourActivity nextAct,
            double prevActDepTime) {
        Vehicle newVehicle = iFacts.getNewVehicle();
        String typeId = newVehicle.getType().getTypeId();
        Double kappa = kappaByVehicleTypeId.get(typeId);
        if (kappa == null) {
            throw new IllegalArgumentException("No load-emission kappa registered for vehicle type: " + typeId);
        }
        if (kappa == 0.0) {
            return 0.0;
        }

        final double arrivalAtPrev;
        final int loadOnArc;
        if (prevAct instanceof Start || prevAct.getIndex() < 0) {
            arrivalAtPrev = 0.0;
            if (iFacts.getRoute().isEmpty()) {
                loadOnArc = 0;
            } else {
                Integer routeTotal = stateManager.getRouteState(
                        iFacts.getRoute(), routeTotalSizeStateId, Integer.class);
                loadOnArc = routeTotal != null ? routeTotal : 0;
            }
        } else {
            Double storedArrival = stateManager.getActivityState(
                    prevAct, arrivalDistanceStateId, Double.class);
            arrivalAtPrev = storedArrival != null ? storedArrival : 0.0;
            Integer storedRemaining = stateManager.getActivityState(
                    prevAct, remainingSizeAfterStateId, Integer.class);
            loadOnArc = storedRemaining != null ? storedRemaining : 0;
        }

        int q = EmissionActivitySizes.sizeDim0(newAct);
        double dIk = transportCosts.getDistance(prevAct.getLocation(), newAct.getLocation(), prevActDepTime, newVehicle);
        double deltaWeightedDistance = (double) q * (arrivalAtPrev + dIk);
        if (loadOnArc > 0) {
            double dKj = transportCosts.getDistance(newAct.getLocation(), nextAct.getLocation(), prevActDepTime, newVehicle);
            double dIj = transportCosts.getDistance(prevAct.getLocation(), nextAct.getLocation(), prevActDepTime, newVehicle);
            deltaWeightedDistance += (double) loadOnArc * (dIk + dKj - dIj);
        }
        return kappa * deltaWeightedDistance;
    }

    static Map<String, Double> validateAndCopyKappaMap(Map<String, Double> raw) {
        Objects.requireNonNull(raw, "kappaByVehicleTypeId must not be null");
        for (Map.Entry<String, Double> entry : raw.entrySet()) {
            if (entry.getKey() == null) {
                throw new IllegalArgumentException("Vehicle type id key must not be null");
            }
            Double v = entry.getValue();
            if (v == null || !Double.isFinite(v) || v < 0.0) {
                throw new IllegalArgumentException(
                        "kappa for type '" + entry.getKey() + "' must be finite and >= 0, got: " + v);
            }
        }
        return Map.copyOf(raw);
    }
}
