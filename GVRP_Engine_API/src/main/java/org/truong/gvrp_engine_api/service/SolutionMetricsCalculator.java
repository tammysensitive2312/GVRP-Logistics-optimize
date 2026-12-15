package org.truong.gvrp_engine_api.service;

import com.graphhopper.jsprit.core.problem.Location;
import com.graphhopper.jsprit.core.problem.solution.VehicleRoutingProblemSolution;
import com.graphhopper.jsprit.core.problem.solution.route.VehicleRoute;
import com.graphhopper.jsprit.core.problem.solution.route.activity.TourActivity;
import lombok.extern.slf4j.Slf4j;
import org.truong.gvrp_engine_api.emission.LoadDependentEmission;
import org.truong.gvrp_engine_api.emission.LoadDependentEmissionWiring;
import org.truong.gvrp_engine_api.model.*;

import java.util.List;

import static org.truong.gvrp_engine_api.utils.AppConstant.DEMAND_SCALE;

/**
 * Solution Metrics Calculator
 * <p>
 * Calculates REAL metrics after Jsprit optimization
 * Separates solver cost from business metrics
 * <p>
 * WHY SEPARATE:
 * - Jsprit cost is for optimization (weighted, normalized)
 * - Business metrics are for reporting (real cost, real CO2)
 * - Different stakeholders care about different metrics
 *
 * @author Truong
 */
@Slf4j
public class SolutionMetricsCalculator {

    public static SolutionMetrics calculate(
            VehicleRoutingProblemSolution solution,
            OptimizationContext context,
            DistanceTimeMatrix matrix
    ) {
        return calculate(solution, context, matrix, null);
    }

    public static SolutionMetrics calculate(
            VehicleRoutingProblemSolution solution,
            OptimizationContext context,
            DistanceTimeMatrix matrix,
            OptimizationConfig config
    ) {
        boolean useM1 = LoadDependentEmissionWiring.isM1Active(config);
        String emissionModel = useM1 ? "M1" : "M0";

        // Initialize accumulators
        double totalDistance = 0.0;     // km
        double totalTime = 0.0;          // hours
        double totalFuelCost = 0.0;      // VND
        double totalTimeCost = 0.0;      // VND
        double totalFixedCost = 0.0;     // VND
        double totalCO2 = 0.0;           // kg
        double totalCO2LoadAware = 0.0;  // kg (arc-form M1)
        int vehiclesUsed = solution.getRoutes().size();
        int ordersServed = 0;
        double servedDemand = 0.0;       // raw demand units of served orders
        double totalLoadUtilization = 0.0;
        double totalTimeUtilization = 0.0;

        // Process each route
        for (VehicleRoute route : solution.getRoutes()) {

            // Get vehicle and its type
            String vehicleId = route.getVehicle().getId().replace("vehicle-", "");
            Vehicle vehicleDTO = context.vehicleDTOs().get(Long.parseLong(vehicleId));
            VehicleType typeDTO = context.vehicleTypeDTOs().get(vehicleDTO.getVehicleTypeId());

            // ========== Calculate route distance ==========
            List<TourActivity> activities = route.getActivities();
            double[] arcDistancesMeters = useM1 ? new double[activities.size() + 1] : null;
            double[] stopDemands = useM1 ? new double[activities.size()] : null;
            int legIdx = 0;

            double routeDistance = 0.0;  // meters
            TourActivity prevActivity = route.getStart();

            // Sum up all segments
            for (TourActivity activity : activities) {
                double segmentDistance = getTransportDistance(
                        prevActivity.getLocation(),
                        activity.getLocation(),
                        matrix,
                        context
                );
                if (useM1) {
                    arcDistancesMeters[legIdx] = segmentDistance;
                    stopDemands[legIdx] = rawDemandOf(activity, context);
                    legIdx++;
                }
                routeDistance += segmentDistance;
                prevActivity = activity;
            }

            // Add return to depot
            double returnDistance = getTransportDistance(
                    prevActivity.getLocation(),
                    route.getEnd().getLocation(),
                    matrix,
                    context
            );
            if (useM1) {
                arcDistancesMeters[legIdx] = returnDistance;
            }
            routeDistance += returnDistance;

            double routeDistanceKm = routeDistance / 1000.0;
            totalDistance += routeDistanceKm;

            // ========== Calculate route time ==========
            double routeTimeSeconds = route.getEnd().getArrTime() - route.getStart().getEndTime();
            double routeTimeHours = routeTimeSeconds / 3600.0;
            totalTime += routeTimeHours;

            // ========== Calculate costs ==========

            // Fuel/energy cost
            double routeFuelCost = routeDistanceKm * typeDTO.getCostPerKm();
            totalFuelCost += routeFuelCost;

            // Time cost
            double routeTimeCost = routeTimeHours * typeDTO.getCostPerHour();
            totalTimeCost += routeTimeCost;

            // Fixed cost
            totalFixedCost += typeDTO.getFixedCost();

            // ========== Calculate CO2 ==========
            double routeCO2 = GreenVRPCostCalculator.calculateRouteCO2(
                    routeDistanceKm,
                    typeDTO
            );
            totalCO2 += routeCO2;

            if (useM1) {
                LoadDependentEmission emission = LoadDependentEmissionWiring.forRawCapacity(typeDTO, config);
                double routeCO2LoadAwareKg = emission.routeGramsArcForm(arcDistancesMeters, stopDemands) / 1000.0;
                totalCO2LoadAware += routeCO2LoadAwareKg;
            }

            // ========== Calculate utilization ==========

            // Load utilization
            double routeLoad = activities.stream()
                    .mapToDouble(act -> rawDemandOf(act, context))
                    .sum();
            servedDemand += routeLoad;
            double loadUtil = (routeLoad / typeDTO.getCapacity()) * 100.0;
            totalLoadUtilization += loadUtil;

            // Time utilization (simplified)
            double maxDuration = typeDTO.getMaxDuration() != null
                    ? typeDTO.getMaxDuration()
                    : 12.0;
            double timeUtil = (routeTimeHours / maxDuration) * 100.0;
            totalTimeUtilization += timeUtil;

            // Count orders
            ordersServed += activities.size();
        }

        // ========== Calculate averages ==========
        double avgLoadUtil = vehiclesUsed > 0 ? totalLoadUtilization / vehiclesUsed : 0.0;
        double avgTimeUtil = vehiclesUsed > 0 ? totalTimeUtilization / vehiclesUsed : 0.0;

        // ========== Calculate total cost ==========
        double totalCost = totalFixedCost + totalFuelCost + totalTimeCost;

        // ========== Calculate CO2 cost (for reporting) ==========
        double co2CostVnd = totalCO2 / 1000 * GreenVRPCostCalculator.getCarbonPrice();
        Double totalCo2KgLoadAware = useM1 ? totalCO2LoadAware : null;
        Double co2CostVndLoadAware = useM1
                ? (totalCO2LoadAware / 1000.0) * GreenVRPCostCalculator.getCarbonPrice()
                : null;

        // ========== Build metrics object ==========
        SolutionMetrics metrics = SolutionMetrics.builder()
                .totalDistance(totalDistance)
                .totalTime(totalTime)
                .totalCostVnd(totalCost)
                .fuelCostVnd(totalFuelCost)
                .timeCostVnd(totalTimeCost)
                .fixedCostVnd(totalFixedCost)
                .totalCo2Kg(totalCO2)
                .co2CostVnd(co2CostVnd)
                .emissionModel(emissionModel)
                .totalCo2KgLoadAware(totalCo2KgLoadAware)
                .co2CostVndLoadAware(co2CostVndLoadAware)
                .vehiclesUsed(vehiclesUsed)
                .ordersServed(ordersServed)
                .ordersUnserved(solution.getUnassignedJobs().size())
                .servedDemand(servedDemand)
                .avgLoadUtilization(avgLoadUtil)
                .avgTimeUtilization(avgTimeUtil)
                .jspritCost(solution.getCost())
                .build();

        // ========== Log summary ==========
        log.info("📊 Solution Metrics:");
        log.info("   Distance: {} km | Time: {} hours", totalDistance, totalTime);
        log.info("   Cost: {} VND (Fuel: {}, Time: {}, Fixed: {})",
                (long) totalCost, (long) totalFuelCost, (long) totalTimeCost, (long) totalFixedCost);
        log.info("   CO2: {} kg (Cost: {} VND)", totalCO2, (long) co2CostVnd);
        if (useM1) {
            log.info("   CO2 (M1 load-aware): {} kg (Cost: {} VND)",
                    totalCo2KgLoadAware, (long) co2CostVndLoadAware.doubleValue());
        }
        log.info("   Vehicles: {} | Orders: {} / {} | Load util: {}% | Time util: {}%",
                vehiclesUsed,
                ordersServed,
                ordersServed + solution.getUnassignedJobs().size(),
                String.format("%.1f", avgLoadUtil),
                String.format("%.1f", avgTimeUtil));

        return metrics;
    }

    private static double rawDemandOf(TourActivity activity, OptimizationContext context) {
        if (activity instanceof TourActivity.JobActivity jobAct) {
            String orderId = jobAct.getJob().getId().replace("order-", "");
            Order orderDTO = context.orderDTOs().get(Long.parseLong(orderId));
            return orderDTO != null && orderDTO.getDemand() != null ? orderDTO.getDemand() : 0.0;
        }
        return 0.0;
    }

    /**
     * Get distance between two locations from matrix
     */
    private static double getTransportDistance(
            Location from,
            Location to,
            DistanceTimeMatrix matrix,
            OptimizationContext context) {

        // O(1) nhờ index set ở prepareContext (trước đây indexOf() quét tuyến tính)
        int fromIndex = from.getIndex();
        int toIndex = to.getIndex();

        if (fromIndex == -1 || toIndex == -1) {
            log.warn("Location not found in matrix: {} -> {}", from.getId(), to.getId());
            return 0.0;
        }

        return matrix.distance(fromIndex, toIndex);
    }

    /**
     * Get time between two locations from matrix
     */
    private static double getTransportTime(
            Location from,
            Location to,
            DistanceTimeMatrix matrix,
            OptimizationContext context) {

        // O(1) nhờ index set ở prepareContext (trước đây indexOf() quét tuyến tính)
        int fromIndex = from.getIndex();
        int toIndex = to.getIndex();

        if (fromIndex == -1 || toIndex == -1) {
            log.warn("Location not found in matrix: {} -> {}", from.getId(), to.getId());
            return 0.0;
        }

        return matrix.time(fromIndex, toIndex);
    }
}
