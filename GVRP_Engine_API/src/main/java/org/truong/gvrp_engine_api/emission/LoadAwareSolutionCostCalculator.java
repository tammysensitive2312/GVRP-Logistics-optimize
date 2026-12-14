package org.truong.gvrp_engine_api.emission;

import com.graphhopper.jsprit.core.problem.VehicleRoutingProblem;
import com.graphhopper.jsprit.core.problem.job.Job;
import com.graphhopper.jsprit.core.problem.solution.SolutionCostCalculator;
import com.graphhopper.jsprit.core.problem.solution.VehicleRoutingProblemSolution;
import com.graphhopper.jsprit.core.problem.solution.route.VehicleRoute;
import com.graphhopper.jsprit.core.problem.solution.route.activity.BreakActivity;
import com.graphhopper.jsprit.core.problem.solution.route.activity.TourActivity;
import com.graphhopper.jsprit.core.problem.vehicle.Vehicle;

import java.util.Map;
import java.util.Objects;

/**
 * Solution cost calculator for M1 that mirrors jsprit 1.8's default objective
 * ({@code Jsprit.getObjectiveFunction}) with explicit {@code penaltyBase} and adds
 * the load-dependent emission term {@code kappa_v * sum_k (q_k * A_k)} per route.
 */
public final class LoadAwareSolutionCostCalculator implements SolutionCostCalculator {

    private final VehicleRoutingProblem vrp;
    private final Map<String, Double> kappaByVehicleTypeId;
    private final double penaltyBase;

    public LoadAwareSolutionCostCalculator(
            VehicleRoutingProblem vrp,
            Map<String, Double> kappaByVehicleTypeId,
            double penaltyBase) {
        this.vrp = Objects.requireNonNull(vrp, "vrp must not be null");
        this.kappaByVehicleTypeId = LoadEmissionInsertionCost.validateAndCopyKappaMap(kappaByVehicleTypeId);
        if (!Double.isFinite(penaltyBase) || penaltyBase < 0.0) {
            throw new IllegalArgumentException("penaltyBase must be finite and >= 0, got: " + penaltyBase);
        }
        this.penaltyBase = penaltyBase;
    }

    public double getPenaltyBase() {
        return penaltyBase;
    }

    @Override
    public double getCosts(VehicleRoutingProblemSolution solution) {
        double costs = 0.0;

        for (VehicleRoute route : solution.getRoutes()) {
            Vehicle vehicle = route.getVehicle();
            double kappa = requireKappa(vehicle);

            costs += vehicle.getType().getVehicleCostParams().fix;
            boolean hasBreak = false;
            double arrivalDistanceMeters = 0.0;
            double weightedArrivalDistance = 0.0;
            TourActivity prevAct = route.getStart();

            for (TourActivity act : route.getActivities()) {
                if (act instanceof BreakActivity) {
                    hasBreak = true;
                }
                costs += vrp.getTransportCosts().getTransportCost(
                        prevAct.getLocation(),
                        act.getLocation(),
                        prevAct.getEndTime(),
                        route.getDriver(),
                        vehicle);
                costs += vrp.getActivityCosts().getActivityCost(
                        act,
                        act.getArrTime(),
                        route.getDriver(),
                        vehicle);

                double legMeters = vrp.getTransportCosts().getDistance(
                        prevAct.getLocation(),
                        act.getLocation(),
                        prevAct.getEndTime(),
                        vehicle);
                arrivalDistanceMeters += legMeters;
                int size = EmissionActivitySizes.sizeDim0(act);
                if (size > 0) {
                    weightedArrivalDistance += (double) size * arrivalDistanceMeters;
                }
                prevAct = act;
            }

            costs += vrp.getTransportCosts().getTransportCost(
                    prevAct.getLocation(),
                    route.getEnd().getLocation(),
                    prevAct.getEndTime(),
                    route.getDriver(),
                    vehicle);

            if (vehicle.getBreak() != null && !hasBreak) {
                if (route.getEnd().getArrTime() > vehicle.getBreak().getTimeWindow().getEnd()) {
                    costs += 4.0 * (penaltyBase
                            + vehicle.getBreak().getServiceDuration()
                            * vehicle.getType().getVehicleCostParams().perServiceTimeUnit);
                }
            }

            if (kappa > 0.0) {
                costs += kappa * weightedArrivalDistance;
            }
        }

        for (Job job : solution.getUnassignedJobs()) {
            costs += penaltyBase * (11 - job.getPriority());
        }

        return costs;
    }

    /**
     * Returns only the load-dependent monetary term {@code kappa_v * sum_k (q_k * A_k)} for a single route.
     */
    public double routeLoadCost(VehicleRoute route) {
        Objects.requireNonNull(route, "route must not be null");
        Vehicle vehicle = route.getVehicle();
        double kappa = requireKappa(vehicle);
        if (kappa == 0.0) {
            return 0.0;
        }
        double arrivalDistanceMeters = 0.0;
        double weightedArrivalDistance = 0.0;
        TourActivity prevAct = route.getStart();
        for (TourActivity act : route.getActivities()) {
            arrivalDistanceMeters += vrp.getTransportCosts().getDistance(
                    prevAct.getLocation(),
                    act.getLocation(),
                    prevAct.getEndTime(),
                    vehicle);
            int size = EmissionActivitySizes.sizeDim0(act);
            if (size > 0) {
                weightedArrivalDistance += (double) size * arrivalDistanceMeters;
            }
            prevAct = act;
        }
        return kappa * weightedArrivalDistance;
    }

    private double requireKappa(Vehicle vehicle) {
        String typeId = vehicle.getType().getTypeId();
        Double kappa = kappaByVehicleTypeId.get(typeId);
        if (kappa == null) {
            throw new IllegalArgumentException("No load-emission kappa registered for vehicle type: " + typeId);
        }
        return kappa;
    }
}
