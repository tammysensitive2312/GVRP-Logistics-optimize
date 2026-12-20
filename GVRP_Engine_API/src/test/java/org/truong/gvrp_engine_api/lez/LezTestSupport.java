package org.truong.gvrp_engine_api.lez;

import com.graphhopper.jsprit.core.algorithm.state.UpdateActivityTimes;
import com.graphhopper.jsprit.core.problem.Location;
import com.graphhopper.jsprit.core.problem.VehicleRoutingProblem;
import com.graphhopper.jsprit.core.problem.cost.AbstractForwardVehicleRoutingTransportCosts;
import com.graphhopper.jsprit.core.problem.driver.Driver;
import com.graphhopper.jsprit.core.problem.job.Service;
import com.graphhopper.jsprit.core.problem.solution.route.RouteActivityVisitor;
import com.graphhopper.jsprit.core.problem.solution.route.VehicleRoute;
import com.graphhopper.jsprit.core.problem.solution.route.activity.TimeWindow;
import com.graphhopper.jsprit.core.problem.vehicle.Vehicle;
import com.graphhopper.jsprit.core.problem.vehicle.VehicleImpl;
import com.graphhopper.jsprit.core.problem.vehicle.VehicleTypeImpl;
import com.graphhopper.jsprit.core.util.ActivityTimeTracker;
import org.truong.gvrp_engine_api.model.Depot;
import org.truong.gvrp_engine_api.model.EngineOptimizationRequest;
import org.truong.gvrp_engine_api.model.Order;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Small jsprit problems for the LEZ-002 unit tests: services and vehicles named as
 * {@code OptimizationService} names them, symmetric travel times in seconds, and
 * {@link LezTimeRules} built through the public request model.
 */
final class LezTestSupport {

    static final double EIGHT_AM = 8 * 3600;
    static final String DEPOT = "depot-1";

    private LezTestSupport() {
    }

    static double hhmm(int hours, int minutes) {
        return hours * 3600d + minutes * 60d;
    }

    /** Symmetric travel times in seconds between location ids; other pairs take the default. */
    static final class Travel extends AbstractForwardVehicleRoutingTransportCosts {
        private final Map<String, Double> seconds = new HashMap<>();
        private final double defaultSeconds;

        Travel(double defaultSeconds) {
            this.defaultSeconds = defaultSeconds;
        }

        Travel set(String a, String b, double travelSeconds) {
            seconds.put(key(a, b), travelSeconds);
            return this;
        }

        private static String key(String a, String b) {
            return a.compareTo(b) <= 0 ? a + "|" + b : b + "|" + a;
        }

        @Override
        public double getTransportTime(Location from, Location to, double departureTime, Driver driver,
                                       Vehicle vehicle) {
            if (from.getId().equals(to.getId())) {
                return 0;
            }
            return seconds.getOrDefault(key(from.getId(), to.getId()), defaultSeconds);
        }

        @Override
        public double getTransportCost(Location from, Location to, double departureTime, Driver driver,
                                       Vehicle vehicle) {
            return getTransportTime(from, to, departureTime, driver, vehicle);
        }

        @Override
        public double getDistance(Location from, Location to, double departureTime, Vehicle vehicle) {
            return getTransportTime(from, to, departureTime, null, vehicle);
        }
    }

    /** Service {@code order-<id>} at location {@code order-<id>} without a time window. */
    static Service service(long orderId, double serviceSeconds) {
        return Service.Builder.newInstance(LezTimeRules.orderLocationId(orderId))
                .setLocation(Location.newInstance(LezTimeRules.orderLocationId(orderId)))
                .setServiceTime(serviceSeconds)
                .addSizeDimension(0, 1)
                .build();
    }

    static Service service(long orderId, double serviceSeconds, double windowStart, double windowEnd) {
        return Service.Builder.newInstance(LezTimeRules.orderLocationId(orderId))
                .setLocation(Location.newInstance(LezTimeRules.orderLocationId(orderId)))
                .setServiceTime(serviceSeconds)
                .setTimeWindow(TimeWindow.newInstance(windowStart, windowEnd))
                .addSizeDimension(0, 1)
                .build();
    }

    /** Vehicle {@code vehicle-<id>} leaving and returning to {@code depot-1} from 08:00. */
    static VehicleImpl vehicle(long id, double latestArrival) {
        return VehicleImpl.Builder.newInstance(LezTimeRules.vehicleId(id))
                .setStartLocation(Location.newInstance(DEPOT))
                .setEndLocation(Location.newInstance(DEPOT))
                .setReturnToDepot(true)
                .setEarliestStart(EIGHT_AM)
                .setLatestArrival(latestArrival)
                .setType(VehicleTypeImpl.Builder.newInstance("type").addCapacityDimension(0, 100).build())
                .build();
    }

    static VehicleRoutingProblem problem(Travel travel, List<VehicleImpl> vehicles, List<Service> services) {
        VehicleRoutingProblem.Builder builder = VehicleRoutingProblem.Builder.newInstance()
                .setFleetSize(VehicleRoutingProblem.FleetSize.FINITE)
                .setRoutingCost(travel);
        vehicles.forEach(builder::addVehicle);
        services.forEach(builder::addJob);
        return builder.build();
    }

    /** Route of the vehicle visiting the services in order; times not computed yet. */
    static VehicleRoute route(VehicleRoutingProblem vrp, VehicleImpl vehicle, Service... services) {
        VehicleRoute.Builder builder = VehicleRoute.Builder.newInstance(vehicle)
                .setJobActivityFactory(vrp.getJobActivityFactory());
        for (Service service : services) {
            builder.addService(service);
        }
        return builder.build();
    }

    /** Sets the departure and recomputes every activity time as jsprit does. */
    static void schedule(VehicleRoutingProblem vrp, VehicleRoute route, double departure) {
        route.setVehicleAndDepartureTime(route.getVehicle(), departure);
        RouteActivityVisitor visitor = new RouteActivityVisitor();
        visitor.addActivityVisitor(new UpdateActivityTimes(vrp.getTransportCosts(),
                ActivityTimeTracker.ActivityPolicy.AS_SOON_AS_TIME_WINDOW_OPENS, vrp.getActivityCosts()));
        visitor.visit(route);
    }

    /** Builds {@link LezTimeRules} from request-model fields, as the engine receives them. */
    static final class Rules {
        private final Map<Long, org.truong.gvrp_engine_api.model.Vehicle> vehicles = new LinkedHashMap<>();
        private final List<Order> orders = new ArrayList<>();
        private final List<Depot> depots = new ArrayList<>();

        /** Forbidden minutes {@code [start, end]} of the vehicle in the zone. */
        Rules forbid(long vehicleId, String zone, int... startEndPairs) {
            org.truong.gvrp_engine_api.model.Vehicle vehicle = vehicles.computeIfAbsent(vehicleId, id -> {
                org.truong.gvrp_engine_api.model.Vehicle created = new org.truong.gvrp_engine_api.model.Vehicle();
                created.setId(id);
                return created;
            });
            List<int[]> intervals = vehicle.getLezForbidden().computeIfAbsent(zone, key -> new ArrayList<>());
            for (int i = 0; i + 1 < startEndPairs.length; i += 2) {
                intervals.add(new int[]{startEndPairs[i], startEndPairs[i + 1]});
            }
            return this;
        }

        Rules order(long orderId, String... zones) {
            Order order = new Order();
            order.setId(orderId);
            order.getLezZones().addAll(List.of(zones));
            orders.add(order);
            return this;
        }

        Rules depot(long depotId, String... zones) {
            Depot depot = new Depot();
            depot.setId(depotId);
            depot.getLezZones().addAll(List.of(zones));
            depots.add(depot);
            return this;
        }

        EngineOptimizationRequest request() {
            return new EngineOptimizationRequest(1L, depots, orders, List.of(),
                    new ArrayList<>(vehicles.values()), null);
        }

        LezTimeRules build() {
            return LezTimeRules.from(request());
        }
    }
}
