package org.truong.gvrp_engine_api.lez;

import com.graphhopper.jsprit.core.problem.Location;
import com.graphhopper.jsprit.core.problem.VehicleRoutingProblem;
import com.graphhopper.jsprit.core.problem.job.Service;
import com.graphhopper.jsprit.core.problem.solution.route.VehicleRoute;
import com.graphhopper.jsprit.core.problem.solution.route.activity.TourActivity;
import com.graphhopper.jsprit.core.problem.vehicle.VehicleImpl;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.truong.gvrp_engine_api.lez.LezTestSupport.EIGHT_AM;
import static org.truong.gvrp_engine_api.lez.LezTestSupport.hhmm;

/**
 * LEZ-002 design §3 and §4.1: the earliest compliant departure of one route. The
 * hand-worked cases pin the presence model; the randomized case compares the jump
 * search with an independent brute force over every whole second.
 */
class LezRouteSchedulerTest {

    private static final double TEN_MINUTES = 600;

    private static LezRouteScheduler.Result solve(LezTimeRules rules, LezTestSupport.Travel travel,
                                                  VehicleImpl vehicle, Service... services) {
        VehicleRoutingProblem vrp = LezTestSupport.problem(travel, List.of(vehicle), List.of(services));
        VehicleRoute route = LezTestSupport.route(vrp, vehicle, services);
        return new LezRouteScheduler(rules, vrp.getTransportCosts(), vrp.getActivityCosts())
                .earliestCompliantDeparture(vehicle, route.getDriver(), route.getActivities());
    }

    @Test
    void routeOutsideEveryZone_leavesAtTheEarliestStart() {
        LezTimeRules rules = new LezTestSupport.Rules().forbid(1L, "Z1", 480, 600).order(2L, "Z1").build();

        LezRouteScheduler.Result result = solve(rules, new LezTestSupport.Travel(TEN_MINUTES),
                LezTestSupport.vehicle(1L, hhmm(20, 0)), LezTestSupport.service(1L, 300));

        assertTrue(result.feasible());
        assertEquals(EIGHT_AM, result.departure());
    }

    @Test
    void inZoneStop_delaysTheDepartureUntilTheLegIntoTheStopStartsAtTheWindowEnd() {
        LezTimeRules rules = new LezTestSupport.Rules().forbid(1L, "Z1", 480, 600).order(1L, "Z1").build();

        LezRouteScheduler.Result result = solve(rules, new LezTestSupport.Travel(TEN_MINUTES),
                LezTestSupport.vehicle(1L, hhmm(20, 0)), LezTestSupport.service(1L, 300));

        assertTrue(result.feasible());
        assertEquals(hhmm(10, 0), result.departure(),
                "the leg into an in-zone stop is presence in the zone (design §3)");
    }

    @Test
    void depotInZone_departsAtTheWindowEnd() {
        LezTimeRules rules = new LezTestSupport.Rules().forbid(1L, "Z1", 480, 540).depot(1L, "Z1").build();

        LezRouteScheduler.Result result = solve(rules, new LezTestSupport.Travel(TEN_MINUTES),
                LezTestSupport.vehicle(1L, hhmm(20, 0)), LezTestSupport.service(1L, 300));

        assertTrue(result.feasible());
        assertEquals(hhmm(9, 0), result.departure());
    }

    @Test
    void unrestrictedVehicle_isNeverDelayed() {
        LezTimeRules rules = new LezTestSupport.Rules().forbid(1L, "Z1", 480, 600).order(1L, "Z1").build();

        LezRouteScheduler.Result result = solve(rules, new LezTestSupport.Travel(TEN_MINUTES),
                LezTestSupport.vehicle(2L, hhmm(20, 0)), LezTestSupport.service(1L, 300));

        assertTrue(result.feasible());
        assertEquals(EIGHT_AM, result.departure());
    }

    @Test
    void visitFitsBetweenTwoWindows_whenTheGapHoldsTheWholePresence() {
        // Leg in (10 min) + stop (20 min) + leg out (10 min) = 40 min inside the 09:00-10:00 gap.
        LezTimeRules rules = new LezTestSupport.Rules()
                .forbid(1L, "Z1", 480, 540, 600, 660).order(1L, "Z1").build();

        LezRouteScheduler.Result result = solve(rules, new LezTestSupport.Travel(TEN_MINUTES),
                LezTestSupport.vehicle(1L, hhmm(20, 0)), LezTestSupport.service(1L, 1200));

        assertTrue(result.feasible());
        assertEquals(hhmm(9, 0), result.departure());
    }

    @Test
    void presenceTouchingAWindowStart_isRefused() {
        // 10 + 50 + 10 = 70 min does not fit the 60-minute gap: the stop would end exactly at 10:00.
        LezTimeRules rules = new LezTestSupport.Rules()
                .forbid(1L, "Z1", 480, 540, 600, 660).order(1L, "Z1").build();

        LezRouteScheduler.Result result = solve(rules, new LezTestSupport.Travel(TEN_MINUTES),
                LezTestSupport.vehicle(1L, hhmm(20, 0)), LezTestSupport.service(1L, 3000));

        assertTrue(result.feasible());
        assertEquals(hhmm(11, 0), result.departure());
    }

    @Test
    void waitingForTheTimeWindowInsideTheZone_countsAsPresence() {
        LezTimeRules rules = new LezTestSupport.Rules().forbid(1L, "Z1", 480, 570).order(1L, "Z1").build();

        LezRouteScheduler.Result result = solve(rules, new LezTestSupport.Travel(TEN_MINUTES),
                LezTestSupport.vehicle(1L, hhmm(20, 0)),
                LezTestSupport.service(1L, 1200, hhmm(10, 0), hhmm(12, 0)));

        assertTrue(result.feasible());
        assertEquals(hhmm(9, 30), result.departure(),
                "arriving at 08:10 and waiting until 10:00 would stand in the zone during the ban");
    }

    @Test
    void timeWindowEndingInsideTheBan_isInfeasible_andBlamesThatJob() {
        LezTimeRules rules = new LezTestSupport.Rules().forbid(1L, "Z1", 480, 600).order(1L, "Z1").build();
        Service early = LezTestSupport.service(1L, 300, hhmm(8, 0), hhmm(9, 0));

        LezRouteScheduler.Result result = solve(rules, new LezTestSupport.Travel(TEN_MINUTES),
                LezTestSupport.vehicle(1L, hhmm(20, 0)), early);

        assertFalse(result.feasible());
        assertEquals(LezRouteScheduler.Failure.TIME_WINDOW, result.failure());
        assertSame(early, result.offendingJob());
    }

    @Test
    void returnAfterTheVehicleLimit_isInfeasible_andBlamesTheLastJob() {
        LezTimeRules rules = new LezTestSupport.Rules().forbid(1L, "Z1", 480, 540).order(2L, "Z1").build();
        Service first = LezTestSupport.service(1L, 300);
        Service last = LezTestSupport.service(2L, 300);

        // The leg into order 2 may start at 09:00 at the earliest: departing at 08:45 returns
        // at 09:25, and the vehicle must be back by 09:20.
        LezRouteScheduler.Result result = solve(rules, new LezTestSupport.Travel(TEN_MINUTES),
                LezTestSupport.vehicle(1L, hhmm(9, 20)), first, last);

        assertFalse(result.feasible());
        assertEquals(LezRouteScheduler.Failure.LATEST_ARRIVAL, result.failure());
        assertSame(last, result.offendingJob());
    }

    @Test
    void presenceReachingMidnight_failsClosed() {
        LezTimeRules rules = new LezTestSupport.Rules().forbid(1L, "Z1", 480, 1439).order(1L, "Z1").build();
        Service late = LezTestSupport.service(1L, 1800);

        LezRouteScheduler.Result result = solve(rules, new LezTestSupport.Travel(TEN_MINUTES),
                LezTestSupport.vehicle(1L, EIGHT_AM + 24 * 3600), late);

        assertFalse(result.feasible());
        assertEquals(LezRouteScheduler.Failure.PAST_MIDNIGHT, result.failure());
        assertSame(late, result.offendingJob());
    }

    @Test
    void depotBannedForTheRestOfTheWorkingDay_hasNoDeparture() {
        LezTimeRules rules = new LezTestSupport.Rules().forbid(1L, "Z1", 480, 1440).depot(1L, "Z1").build();
        Service only = LezTestSupport.service(1L, 300);

        LezRouteScheduler.Result result = solve(rules, new LezTestSupport.Travel(TEN_MINUTES),
                LezTestSupport.vehicle(1L, hhmm(20, 0)), only);

        assertFalse(result.feasible());
        assertEquals(LezRouteScheduler.Failure.NO_DEPARTURE, result.failure());
        assertSame(only, result.offendingJob());
    }

    // ---------- exactness against brute force ----------

    @Test
    void earliestDepartureEqualsBruteForceOverEverySecond() {
        Random random = new Random(20_261_217L);
        int delayed = 0;
        int infeasible = 0;
        int cases = 250;
        for (int c = 0; c < cases; c++) {
            Instance instance = Instance.random(random);
            VehicleRoutingProblem vrp = LezTestSupport.problem(instance.travel, List.of(instance.vehicle),
                    instance.services);
            VehicleRoute route = LezTestSupport.route(vrp, instance.vehicle,
                    instance.services.toArray(Service[]::new));
            LezRouteScheduler.Result result = new LezRouteScheduler(instance.rules, vrp.getTransportCosts(),
                    vrp.getActivityCosts())
                    .earliestCompliantDeparture(instance.vehicle, route.getDriver(), route.getActivities());

            long expected = bruteForce(instance, route.getActivities());

            if (expected < 0) {
                infeasible++;
                assertFalse(result.feasible(), "case " + c + ": brute force finds no compliant departure, "
                        + "scheduler returned " + result.departure());
                assertNotNull(result.offendingJob(), "case " + c + ": an infeasible route must name a job");
            } else {
                assertTrue(result.feasible(), "case " + c + ": brute force departs at " + expected
                        + ", scheduler failed with " + result.failure());
                assertEquals(expected, result.departure(), "case " + c);
                if (expected > EIGHT_AM) {
                    delayed++;
                }
            }
        }
        // Guard against a generator that never exercises the search.
        assertTrue(delayed >= cases / 10, "delayed departures: " + delayed);
        assertTrue(infeasible >= cases / 20, "infeasible routes: " + infeasible);
    }

    /** One random route with whole-second travel and service times and whole-minute windows. */
    private record Instance(LezTimeRules rules, LezTestSupport.Travel travel, VehicleImpl vehicle,
                            List<Service> services) {

        static Instance random(Random random) {
            int stops = 1 + random.nextInt(4);
            LezTestSupport.Rules rules = new LezTestSupport.Rules();
            addWindows(rules, "Z1", 1 + random.nextInt(3), random);
            addWindows(rules, "Z2", random.nextInt(3), random);
            if (random.nextDouble() < 0.3) {
                rules.depot(1L, "Z1");
            }

            List<String> locations = new ArrayList<>(List.of(LezTestSupport.DEPOT));
            List<Service> services = new ArrayList<>();
            for (long id = 1; id <= stops; id++) {
                List<String> zones = new ArrayList<>();
                if (random.nextDouble() < 0.5) {
                    zones.add("Z1");
                }
                if (random.nextDouble() < 0.3) {
                    zones.add("Z2");
                }
                rules.order(id, zones.toArray(String[]::new));
                double serviceSeconds = random.nextInt(1801);
                if (random.nextBoolean()) {
                    services.add(LezTestSupport.service(id, serviceSeconds));
                } else {
                    double start = EIGHT_AM + random.nextInt(6 * 3600 + 1);
                    services.add(LezTestSupport.service(id, serviceSeconds, start,
                            start + 600 + random.nextInt(4 * 3600 - 600 + 1)));
                }
                locations.add(LezTimeRules.orderLocationId(id));
            }

            LezTestSupport.Travel travel = new LezTestSupport.Travel(60);
            for (int i = 0; i < locations.size(); i++) {
                for (int j = i + 1; j < locations.size(); j++) {
                    travel.set(locations.get(i), locations.get(j), 60 + random.nextInt(1741));
                }
            }
            VehicleImpl vehicle = LezTestSupport.vehicle(1L, EIGHT_AM + 4 * 3600 + random.nextInt(8 * 3600 + 1));
            return new Instance(rules.build(), travel, vehicle, services);
        }

        private static void addWindows(LezTestSupport.Rules rules, String zone, int count, Random random) {
            for (int i = 0; i < count; i++) {
                int start = 420 + random.nextInt(781);
                int end = Math.min(1440, start + 10 + random.nextInt(171));
                rules.forbid(1L, zone, start, end);
            }
        }
    }

    /** A time span in which the vehicle counts as present at the given locations. */
    private record Presence(List<String> locations, double start, double end) {
    }

    /**
     * Independent oracle: the first whole second from the earliest start up to the latest
     * arrival at which every time window, the latest arrival and every presence rule of
     * design §3 hold; -1 when there is none. It scans every second and assumes nothing
     * about monotonicity.
     */
    private static long bruteForce(Instance instance, List<TourActivity> activities) {
        VehicleImpl vehicle = instance.vehicle;
        for (long departure = (long) vehicle.getEarliestDeparture();
             departure <= (long) vehicle.getLatestArrival(); departure++) {
            if (valid(instance, activities, departure)) {
                return departure;
            }
        }
        return -1;
    }

    private static boolean valid(Instance instance, List<TourActivity> activities, double departure) {
        VehicleImpl vehicle = instance.vehicle;
        List<Presence> presences = new ArrayList<>();
        Location previous = vehicle.getStartLocation();
        presences.add(new Presence(List.of(previous.getId()), departure, departure));
        double clock = departure;
        for (TourActivity activity : activities) {
            double arrival = clock + instance.travel.getTransportTime(previous, activity.getLocation(), clock,
                    null, vehicle);
            if (arrival > activity.getTheoreticalLatestOperationStartTime()) {
                return false;
            }
            double end = Math.max(arrival, activity.getTheoreticalEarliestOperationStartTime())
                    + activity.getOperationTime();
            presences.add(new Presence(List.of(previous.getId(), activity.getLocation().getId()), clock, arrival));
            presences.add(new Presence(List.of(activity.getLocation().getId()), arrival, end));
            previous = activity.getLocation();
            clock = end;
        }
        double back = clock + instance.travel.getTransportTime(previous, vehicle.getEndLocation(), clock,
                null, vehicle);
        if (back > vehicle.getLatestArrival()) {
            return false;
        }
        presences.add(new Presence(List.of(previous.getId(), vehicle.getEndLocation().getId()), clock, back));
        presences.add(new Presence(List.of(vehicle.getEndLocation().getId()), back, back));

        for (Presence presence : presences) {
            for (String location : presence.locations()) {
                List<LezTimeRules.Window> windows = instance.rules.windowsAt(vehicle.getId(), location);
                if (windows.isEmpty()) {
                    continue;
                }
                if (presence.end() >= LezTimeRules.DAY_SECONDS) {
                    return false;
                }
                for (LezTimeRules.Window window : windows) {
                    if (presence.start() < window.end() && window.start() <= presence.end()) {
                        return false;
                    }
                }
            }
        }
        return true;
    }
}
