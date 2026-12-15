package org.truong.gvrp_engine_api.emission;

import com.graphhopper.jsprit.core.algorithm.box.Jsprit;
import com.graphhopper.jsprit.core.algorithm.state.StateId;
import com.graphhopper.jsprit.core.algorithm.state.StateManager;
import com.graphhopper.jsprit.core.problem.Location;
import com.graphhopper.jsprit.core.problem.VehicleRoutingProblem;
import com.graphhopper.jsprit.core.problem.constraint.ConstraintManager;
import com.graphhopper.jsprit.core.problem.cost.VehicleRoutingTransportCosts;
import com.graphhopper.jsprit.core.problem.job.Job;
import com.graphhopper.jsprit.core.problem.job.Service;
import com.graphhopper.jsprit.core.problem.vehicle.Vehicle;
import org.truong.gvrp_engine_api.model.OptimizationConfig;
import org.truong.gvrp_engine_api.model.VehicleType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.truong.gvrp_engine_api.utils.AppConstant.DEMAND_SCALE;

/**
 * Installs M1 state updaters, O(1) soft insertion constraint, and global solution
 * objective on a {@link Jsprit.Builder} pipeline.
 */
public final class LoadDependentEmissionWiring {

    private LoadDependentEmissionWiring() {
    }

    public record WiredComponents(
            StateId arrivalDistanceStateId,
            StateId remainingSizeAfterStateId,
            StateId routeTotalSizeStateId,
            LoadEmissionInsertionCost insertionCost,
            LoadAwareSolutionCostCalculator objectiveFunction) {
    }

    public static WiredComponents install(
            Jsprit.Builder builder,
            StateManager stateManager,
            ConstraintManager constraintManager,
            VehicleRoutingProblem vrp,
            Map<String, Double> kappaByVehicleTypeId,
            double penaltyBase) {
        Objects.requireNonNull(builder, "builder must not be null");
        Objects.requireNonNull(stateManager, "stateManager must not be null");
        Objects.requireNonNull(constraintManager, "constraintManager must not be null");
        Objects.requireNonNull(vrp, "vrp must not be null");
        Map<String, Double> validatedKappas =
                LoadEmissionInsertionCost.validateAndCopyKappaMap(kappaByVehicleTypeId);
        if (!Double.isFinite(penaltyBase) || penaltyBase < 0.0) {
            throw new IllegalArgumentException("penaltyBase must be finite and >= 0, got: " + penaltyBase);
        }

        StateId arrivalDistanceStateId = stateManager.createStateId(ArrivalDistanceUpdater.STATE_NAME);
        StateId remainingSizeAfterStateId = stateManager.createStateId(RemainingLoadUpdater.ACTIVITY_STATE_NAME);
        StateId routeTotalSizeStateId = stateManager.createStateId(RemainingLoadUpdater.ROUTE_STATE_NAME);

        VehicleRoutingTransportCosts transportCosts = vrp.getTransportCosts();
        stateManager.addStateUpdater(new ArrivalDistanceUpdater(
                stateManager, arrivalDistanceStateId, transportCosts));
        stateManager.addStateUpdater(new RemainingLoadUpdater(
                stateManager, remainingSizeAfterStateId, routeTotalSizeStateId));

        LoadEmissionInsertionCost insertionCost = new LoadEmissionInsertionCost(
                stateManager,
                transportCosts,
                arrivalDistanceStateId,
                remainingSizeAfterStateId,
                routeTotalSizeStateId,
                validatedKappas);
        constraintManager.addConstraint(insertionCost);

        LoadAwareSolutionCostCalculator objectiveFunction =
                new LoadAwareSolutionCostCalculator(vrp, validatedKappas, penaltyBase);
        builder.setObjectiveFunction(objectiveFunction);

        return new WiredComponents(
                arrivalDistanceStateId,
                remainingSizeAfterStateId,
                routeTotalSizeStateId,
                insertionCost,
                objectiveFunction);
    }

    public static WiredComponents install(
            Jsprit.Builder builder,
            StateManager stateManager,
            ConstraintManager constraintManager,
            VehicleRoutingProblem vrp,
            Map<String, Double> kappaByVehicleTypeId) {
        double penaltyBase = computePenaltyBase(vrp, Double.POSITIVE_INFINITY);
        return install(builder, stateManager, constraintManager, vrp, kappaByVehicleTypeId, penaltyBase);
    }

    /**
     * Computes {@code 2 * maxRealDistance}, where {@code maxRealDistance} is the largest
     * job-to-job distance strictly below {@code sentinelDistanceThreshold} (avoiding KI-034
     * sentinel inflation). Falls back to depot-to-job distances when fewer than two jobs
     * or zero inter-job distances exist.
     */
    public static double computePenaltyBase(VehicleRoutingProblem vrp, double sentinelDistanceThreshold) {
        Objects.requireNonNull(vrp, "vrp must not be null");
        if (Double.isNaN(sentinelDistanceThreshold) || sentinelDistanceThreshold <= 0.0) {
            throw new IllegalArgumentException(
                    "sentinelDistanceThreshold must be > 0, got: " + sentinelDistanceThreshold);
        }

        List<Location> jobLocations = new ArrayList<>();
        for (Job job : vrp.getJobs().values()) {
            if (job instanceof Service service) {
                jobLocations.add(service.getLocation());
            }
        }

        VehicleRoutingTransportCosts transportCosts = vrp.getTransportCosts();
        double maxRealDistance = 0.0;
        for (int i = 0; i < jobLocations.size(); i++) {
            Location from = jobLocations.get(i);
            for (int j = 0; j < jobLocations.size(); j++) {
                if (i == j) {
                    continue;
                }
                double d = transportCosts.getDistance(from, jobLocations.get(j), 0.0, null);
                if (Double.isFinite(d) && d < sentinelDistanceThreshold && d > maxRealDistance) {
                    maxRealDistance = d;
                }
            }
        }

        if (maxRealDistance == 0.0 && !jobLocations.isEmpty()) {
            for (Vehicle vehicle : vrp.getVehicles()) {
                Location start = vehicle.getStartLocation();
                for (Location jobLoc : jobLocations) {
                    double d = transportCosts.getDistance(start, jobLoc, 0.0, vehicle);
                    if (Double.isFinite(d) && d < sentinelDistanceThreshold && d > maxRealDistance) {
                        maxRealDistance = d;
                    }
                }
            }
        }

        return 2.0 * maxRealDistance;
    }

    public static boolean isM1Active(OptimizationConfig config) {
        return config != null && config.getEmissionModel() == EmissionModelType.M1_LOAD_DEPENDENT;
    }

    public static double resolveDelta(VehicleType vt, OptimizationConfig config) {
        if (vt == null) {
            throw new IllegalArgumentException(
                    "VehicleType, emissionFactor, and capacity are required for M1 emission model");
        }
        Map<Long, Double> deltaMap = config != null ? config.getLoadEmissionDeltaByVehicleTypeId() : null;
        if (deltaMap != null && vt.getId() != null) {
            Double configuredDelta = deltaMap.get(vt.getId());
            if (configuredDelta != null) {
                return configuredDelta;
            }
        }
        return 0.0;
    }

    /**
     * Resolves M1 parameters in jsprit scaled capacity units ({@code capacity * DEMAND_SCALE}).
     * Used by the solver objective and insertion cost.
     */
    public static LoadDependentEmission forScaledCapacity(VehicleType vt, OptimizationConfig config) {
        validateVehicleTypeForM1(vt);
        double delta = resolveDelta(vt, config);
        int scaledCapacity = Math.multiplyExact(vt.getCapacity(), DEMAND_SCALE);
        return new LoadDependentEmission(vt.getEmissionFactor(), delta, scaledCapacity);
    }

    /**
     * Resolves M1 parameters in raw (unscaled) capacity units ({@code vt.getCapacity()}).
     * Used by post-solve arc-form metrics reporting against unscaled order demands.
     * Vehicle types absent from {@code loadEmissionDeltaByVehicleTypeId} resolve to {@code delta = 0.0},
     * reducing to their M0 emission factor.
     */
    public static LoadDependentEmission forRawCapacity(VehicleType vt, OptimizationConfig config) {
        validateVehicleTypeForM1(vt);
        double delta = resolveDelta(vt, config);
        return new LoadDependentEmission(vt.getEmissionFactor(), delta, vt.getCapacity());
    }

    private static void validateVehicleTypeForM1(VehicleType vt) {
        if (vt == null || vt.getEmissionFactor() == null || vt.getCapacity() == null) {
            throw new IllegalArgumentException(
                    "VehicleType, emissionFactor, and capacity are required for M1 emission model");
        }
    }
}
