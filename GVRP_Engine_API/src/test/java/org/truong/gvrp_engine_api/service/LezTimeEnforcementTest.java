package org.truong.gvrp_engine_api.service;

import com.graphhopper.jsprit.core.problem.solution.VehicleRoutingProblemSolution;
import com.graphhopper.jsprit.core.problem.solution.route.VehicleRoute;
import com.graphhopper.jsprit.core.problem.solution.route.activity.TourActivity;
import org.junit.jupiter.api.Test;
import org.truong.gvrp_engine_api.config.EngineLimits;
import org.truong.gvrp_engine_api.distance_matrix.DenseCostMatrix;
import org.truong.gvrp_engine_api.distance_matrix.DistanceMatrix;
import org.truong.gvrp_engine_api.distance_matrix.DistanceMatrixService;
import org.truong.gvrp_engine_api.distance_matrix.OptCoordinates;
import org.truong.gvrp_engine_api.job.JobRegistry;
import org.truong.gvrp_engine_api.model.Depot;
import org.truong.gvrp_engine_api.model.EngineOptimizationRequest;
import org.truong.gvrp_engine_api.model.OptimizationConfig;
import org.truong.gvrp_engine_api.model.OptimizationResult;
import org.truong.gvrp_engine_api.model.Order;
import org.truong.gvrp_engine_api.model.RouteDetail;
import org.truong.gvrp_engine_api.model.SolutionCandidate;
import org.truong.gvrp_engine_api.model.Stop;
import org.truong.gvrp_engine_api.model.UnassignedOrder;
import org.truong.gvrp_engine_api.model.Vehicle;
import org.truong.gvrp_engine_api.model.VehicleType;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * LEZ-002 AC-002..AC-006 and AC-010, end to end through {@link OptimizationService}
 * with a mocked haversine matrix (the {@code LezSkillAssignmentTest} pattern). The
 * presence oracle here is independent of the engine's LEZ classes: it reads the
 * reported {@code HH:mm:ss} times, or the raw jsprit times of Pareto candidates.
 */
class LezTimeEnforcementTest {

    private static final double DEPOT_LAT = 10.0;
    private static final double DEPOT_LON = 106.0;
    private static final String ZONE = "Z1";
    private static final String SKILL = "LEZ_Z1";

    // ---------- request builders ----------

    private static VehicleType type(long id, double fixedCost, int capacity) {
        VehicleType type = new VehicleType();
        type.setId(id);
        type.setTypeName("T" + id);
        type.setCapacity(capacity);
        type.setFixedCost(fixedCost);
        type.setCostPerKm(5_000.0);
        type.setCostPerHour(50_000.0);
        type.setMaxDuration(12.0);
        type.setEmissionFactor(200.0);
        return type;
    }

    /** Vehicle on type {@code typeId}; {@code bans} are forbidden minutes in Z1, null when allowed all day. */
    private static Vehicle vehicle(long id, long typeId, int[]... bans) {
        Vehicle vehicle = new Vehicle();
        vehicle.setId(id);
        vehicle.setVehicleLicensePlate("V" + id);
        vehicle.setVehicleTypeId(typeId);
        vehicle.setStartDepotId(1L);
        vehicle.setEndDepotId(1L);
        vehicle.getLezSkills().add(SKILL);
        if (bans.length > 0) {
            vehicle.getLezForbidden().put(ZONE, new ArrayList<>(List.of(bans)));
        }
        return vehicle;
    }

    private static Order order(long id, double dLat, double dLon, boolean inZone, String from, String to) {
        Order order = new Order();
        order.setId(id);
        order.setOrderCode("ORD-" + id);
        order.setLatitude(DEPOT_LAT + dLat);
        order.setLongitude(DEPOT_LON + dLon);
        order.setDemand(20.0);
        order.setServiceTime(10);
        order.setTimeWindowStart(from);
        order.setTimeWindowEnd(to);
        if (inZone) {
            order.getLezSkills().add(SKILL);
            order.getLezZones().add(ZONE);
        }
        return order;
    }

    private static Depot depot(boolean inZone) {
        Depot depot = new Depot(1L, "D1", "addr", DEPOT_LAT, DEPOT_LON);
        if (inZone) {
            depot.getLezZones().add(ZONE);
        }
        return depot;
    }

    private static OptimizationConfig config(int iterations, boolean pareto) {
        OptimizationConfig config = new OptimizationConfig();
        config.setCostWeight(0.5);
        config.setCo2Weight(0.5);
        config.setMaxIterations(iterations);
        config.setNumThreads(1);
        config.setSeed(1L);
        config.setEnableParetoAnalysis(pareto);
        return config;
    }

    private static EngineOptimizationRequest request(Depot depot, List<Order> orders, List<VehicleType> types,
                                                     List<Vehicle> vehicles, OptimizationConfig config) {
        return new EngineOptimizationRequest(1L, List.of(depot), orders, types, vehicles, config);
    }

    private static OptimizationResult solve(EngineOptimizationRequest request) {
        DistanceMatrixService dms = mock(DistanceMatrixService.class);
        when(dms.createDistanceMatrix(anyList(), any(), any())).thenAnswer(invocation -> {
            List<OptCoordinates> coords = invocation.getArgument(0);
            int n = coords.size();
            double[][] distance = new double[n][n];
            double[][] time = new double[n][n];
            for (int i = 0; i < n; i++) {
                for (int j = 0; j < n; j++) {
                    double dLat = (coords.get(i).latDouble() - coords.get(j).latDouble()) * 111_320.0;
                    double dLon = (coords.get(i).lonDouble() - coords.get(j).lonDouble()) * 111_320.0;
                    double meters = Math.sqrt(dLat * dLat + dLon * dLon);
                    distance[i][j] = meters;
                    time[i][j] = meters / 10.0;
                }
            }
            return new DistanceMatrix(coords, new DenseCostMatrix(distance, time));
        });
        JobRegistry registry = new JobRegistry();
        OptimizationService service = new OptimizationService(dms, null, registry, null, EngineLimits.defaults());
        return service.optimize(request, registry.register(31L));
    }

    // ---------- independent presence oracle ----------

    private static long seconds(String hhmmss) {
        return LocalTime.parse(hhmmss).toSecondOfDay();
    }

    /** Design §3 overlap: presence [a, d] meets ban [s, e) when a < e and s <= d. */
    private static void assertOutsideBans(List<int[]> bans, double from, double to, String what) {
        for (int[] ban : bans) {
            double s = ban[0] * 60d;
            double e = ban[1] * 60d;
            if (from < e && s <= to) {
                fail(what + " is in the zone during [" + from + ", " + to + "], banned [" + s + ", " + e + ")");
            }
        }
    }

    /** Checks the reported times of every route of a vehicle with bans. */
    private static void assertReportedRoutesCompliant(OptimizationResult result, Map<Long, List<int[]>> bans,
                                                      Set<Long> inZoneOrders, boolean depotInZone) {
        for (RouteDetail route : result.getRoutes()) {
            List<int[]> vehicleBans = bans.get(route.getVehicleId());
            if (vehicleBans == null) {
                continue;
            }
            List<Stop> stops = route.getStops();
            for (int i = 0; i < stops.size(); i++) {
                Stop stop = stops.get(i);
                boolean here = inZone(stop, inZoneOrders, depotInZone);
                long arrival = seconds(stop.getArrivalTime());
                long departure = stop.getDepartureTime() == null ? arrival : seconds(stop.getDepartureTime());
                String what = "vehicle " + route.getVehicleId() + " stop " + i;
                if (here) {
                    assertOutsideBans(vehicleBans, arrival, departure, what);
                }
                if (i > 0) {
                    Stop previous = stops.get(i - 1);
                    if (here || inZone(previous, inZoneOrders, depotInZone)) {
                        assertOutsideBans(vehicleBans, seconds(previous.getDepartureTime()), arrival,
                                "leg into " + what);
                    }
                }
            }
        }
    }

    private static boolean inZone(Stop stop, Set<Long> inZoneOrders, boolean depotInZone) {
        return "DEPOT".equals(stop.getType()) ? depotInZone
                : stop.getOrderId() != null && inZoneOrders.contains(stop.getOrderId());
    }

    /** Checks the raw jsprit times of a solution (used for every Pareto candidate). */
    private static void assertJspritRoutesCompliant(VehicleRoutingProblemSolution solution,
                                                    Map<Long, List<int[]>> bans, Set<Long> inZoneOrders) {
        Set<String> zoneLocations = new HashSet<>();
        inZoneOrders.forEach(id -> zoneLocations.add("order-" + id));
        for (VehicleRoute route : solution.getRoutes()) {
            List<int[]> vehicleBans = bans.get(Long.parseLong(route.getVehicle().getId().substring("vehicle-".length())));
            if (vehicleBans == null) {
                continue;
            }
            double previousEnd = route.getStart().getEndTime();
            boolean previousIn = false;
            for (TourActivity activity : route.getActivities()) {
                boolean here = zoneLocations.contains(activity.getLocation().getId());
                if (here || previousIn) {
                    assertOutsideBans(vehicleBans, previousEnd, activity.getArrTime(), "leg of " + route.getVehicle().getId());
                }
                if (here) {
                    assertOutsideBans(vehicleBans, activity.getArrTime(), activity.getEndTime(),
                            "stop of " + route.getVehicle().getId());
                }
                previousEnd = activity.getEndTime();
                previousIn = here;
            }
            if (previousIn) {
                assertOutsideBans(vehicleBans, previousEnd, route.getEnd().getArrTime(),
                        "return of " + route.getVehicle().getId());
            }
        }
    }

    private static RouteDetail routeServing(OptimizationResult result, long orderId) {
        return result.getRoutes().stream()
                .filter(route -> route.getStops().stream().anyMatch(stop -> Long.valueOf(orderId).equals(stop.getOrderId())))
                .findFirst()
                .orElseThrow(() -> new AssertionError("order " + orderId + " is not served"));
    }

    private static boolean unassigned(OptimizationResult result) {
        return result.getUnassignedOrders() != null && !result.getUnassignedOrders().isEmpty();
    }

    // ---------- AC-002 .. AC-005 ----------

    @Test
    void ac002_inZoneOrderIsServedOnceTheBanIsOver() {
        OptimizationResult result = solve(request(depot(false),
                List.of(order(1L, 0.001, 0.001, true, null, null)),
                List.of(type(1L, 100_000.0, 100)),
                List.of(vehicle(1L, 1L, new int[]{480, 600})), config(20, false)));

        RouteDetail route = routeServing(result, 1L);
        assertEquals(1L, route.getVehicleId());
        assertEquals("10:00:00", route.getStops().get(0).getDepartureTime(),
                "the leg into the in-zone order may start at 10:00 at the earliest");
        assertReportedRoutesCompliant(result, Map.of(1L, List.of(new int[]{480, 600})), Set.of(1L), false);
        assertFalse(unassigned(result));
    }

    private static EngineOptimizationRequest earlyOrderRequest(boolean withAllowedVehicle, boolean withBans) {
        List<Vehicle> vehicles = new ArrayList<>();
        vehicles.add(withBans ? vehicle(1L, 1L, new int[]{480, 600}) : vehicle(1L, 1L));
        if (withAllowedVehicle) {
            vehicles.add(vehicle(2L, 2L));
        }
        Order early = order(1L, 0.001, 0.001, true, "08:00:00", "09:00:00");
        if (!withBans) {
            early.getLezZones().clear();
        }
        return request(depot(false), List.of(early),
                List.of(type(1L, 100_000.0, 100), type(2L, 900_000.0, 100)), vehicles, config(20, false));
    }

    @Test
    void ac003_earlyInZoneOrderGoesToTheVehicleAllowedAtThatHour() {
        // Control: without the ban the cheaper vehicle 1 takes the order.
        assertEquals(1L, routeServing(solve(earlyOrderRequest(true, false)), 1L).getVehicleId());

        OptimizationResult result = solve(earlyOrderRequest(true, true));

        assertEquals(2L, routeServing(result, 1L).getVehicleId());
        assertFalse(unassigned(result));
    }

    @Test
    void ac004_onlyBannedVehicles_leaveTheOrderUnassignedWithTheLezCode() {
        OptimizationResult result = solve(earlyOrderRequest(false, true));

        assertTrue(unassigned(result));
        UnassignedOrder row = result.getUnassignedOrders().get(0);
        assertEquals(1L, row.getOrderId());
        assertEquals(UnassignedOrderDiagnosticService.LEZ_TIME_RESTRICTED, row.getReasonCode());
        assertTrue(row.getReason().contains(ZONE), row.getReason());
    }

    @Test
    void ordersUnassignedForOtherReasons_carryNoCode() {
        Order heavy = order(1L, 0.001, 0.001, false, null, null);
        heavy.setDemand(500.0);
        OptimizationResult result = solve(request(depot(false), List.of(heavy),
                List.of(type(1L, 100_000.0, 100)), List.of(vehicle(1L, 1L, new int[]{480, 600})),
                config(20, false)));

        assertTrue(unassigned(result));
        assertNull(result.getUnassignedOrders().get(0).getReasonCode());
    }

    @Test
    void ac005_depotInZone_departsAfterTheBanAndReturnsOutsideIt() {
        OptimizationResult result = solve(request(depot(true),
                List.of(order(1L, 0.001, 0.001, false, null, null)),
                List.of(type(1L, 100_000.0, 100)),
                List.of(vehicle(1L, 1L, new int[]{480, 540})), config(20, false)));

        RouteDetail route = routeServing(result, 1L);
        assertEquals("09:00:00", route.getStops().get(0).getDepartureTime());
        assertReportedRoutesCompliant(result, Map.of(1L, List.of(new int[]{480, 540})), Set.of(), true);
    }

    // ---------- AC-006: full search ----------

    private static final int[] MORNING = {420, 540};
    private static final int[] EVENING = {960, 1140};
    private static final Map<Long, List<int[]>> PEAK_BANS = Map.of(1L, List.of(MORNING, EVENING),
            2L, List.of(MORNING, EVENING));
    private static final Set<Long> IN_ZONE = Set.of(1L, 2L, 3L, 4L, 5L, 6L);

    private static List<Order> mixedOrders(boolean zones) {
        List<Order> orders = new ArrayList<>(List.of(
                order(1L, 0.010, 0.010, true, null, null),
                order(2L, 0.012, 0.008, true, "08:00:00", "12:00:00"),
                order(3L, 0.008, 0.014, true, "13:00:00", "17:00:00"),
                order(4L, 0.015, 0.012, true, null, null),
                order(5L, 0.011, 0.016, true, "09:00:00", "11:00:00"),
                order(6L, 0.016, 0.009, true, "16:00:00", "19:00:00"),
                order(7L, -0.010, -0.012, false, "08:00:00", "10:00:00"),
                order(8L, -0.014, -0.006, false, null, null),
                order(9L, -0.006, -0.015, false, "14:00:00", "18:00:00"),
                order(10L, -0.012, 0.010, false, null, null),
                order(11L, 0.009, -0.013, false, "08:30:00", "09:30:00"),
                order(12L, -0.016, -0.016, false, null, null)));
        if (!zones) {
            orders.forEach(order -> order.getLezZones().clear());
        }
        return orders;
    }

    private static EngineOptimizationRequest mixedRequest(boolean zones, boolean pareto, int iterations,
                                                          boolean unrelatedBan) {
        Vehicle v1 = vehicle(1L, 1L, MORNING, EVENING);
        Vehicle v2 = vehicle(2L, 1L, MORNING, EVENING);
        Vehicle v3 = vehicle(3L, 1L);
        if (!zones) {
            v1.getLezForbidden().clear();
            v2.getLezForbidden().clear();
            if (unrelatedBan) {
                v1.getLezForbidden().put("Z9", new ArrayList<>(List.<int[]>of(new int[]{480, 600})));
            }
        }
        return request(depot(false), mixedOrders(zones), List.of(type(1L, 100_000.0, 100)),
                List.of(v1, v2, v3), config(iterations, pareto));
    }

    @Test
    void ac006_fullSearch_everyReturnedRouteStaysOutOfTheBans() {
        OptimizationResult result = solve(mixedRequest(true, false, 300, false));

        assertReportedRoutesCompliant(result, PEAK_BANS, IN_ZONE, false);
        assertFalse(unassigned(result), "every order of this instance can be served");
        assertTrue(result.getRoutes().stream()
                        .filter(route -> PEAK_BANS.containsKey(route.getVehicleId()))
                        .flatMap(route -> route.getStops().stream())
                        .anyMatch(stop -> stop.getOrderId() != null && IN_ZONE.contains(stop.getOrderId())),
                "a banned vehicle must visit the zone, or the check above is vacuous");
    }

    @Test
    void ac006_paretoSearch_everyCandidateStaysOutOfTheBans() {
        OptimizationResult result = solve(mixedRequest(true, true, 100, false));

        assertReportedRoutesCompliant(result, PEAK_BANS, IN_ZONE, false);
        assertFalse(result.getParetoFrontier().isEmpty());
        for (SolutionCandidate candidate : result.getParetoFrontier()) {
            assertJspritRoutesCompliant(candidate.getSolution(), PEAK_BANS, IN_ZONE);
        }
    }

    // ---------- AC-010 ----------

    @Test
    void ac010_banInAZoneWithoutLocations_changesNoRoute() {
        OptimizationResult plain = solve(mixedRequest(false, false, 100, false));
        OptimizationResult withBan = solve(mixedRequest(false, false, 100, true));

        assertEquals(describe(plain), describe(withBan));
    }

    private static List<String> describe(OptimizationResult result) {
        List<String> lines = new ArrayList<>();
        for (RouteDetail route : result.getRoutes()) {
            Map<String, String> stops = new LinkedHashMap<>();
            for (Stop stop : route.getStops()) {
                stops.put(stop.getType() + ":" + stop.getOrderId() + ":" + stops.size(),
                        stop.getArrivalTime() + "-" + stop.getDepartureTime());
            }
            lines.add(route.getVehicleId() + " " + stops);
        }
        return lines;
    }
}
