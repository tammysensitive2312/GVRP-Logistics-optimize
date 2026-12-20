package org.truong.gvrp_engine_api.lez;

import com.graphhopper.jsprit.core.problem.VehicleRoutingProblem;
import com.graphhopper.jsprit.core.problem.job.Service;
import com.graphhopper.jsprit.core.problem.solution.VehicleRoutingProblemSolution;
import com.graphhopper.jsprit.core.problem.solution.route.VehicleRoute;
import com.graphhopper.jsprit.core.problem.solution.route.activity.TourActivity;
import com.graphhopper.jsprit.core.problem.vehicle.VehicleImpl;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.truong.gvrp_engine_api.lez.LezTestSupport.EIGHT_AM;
import static org.truong.gvrp_engine_api.lez.LezTestSupport.hhmm;

/** LEZ-002 design §4.2 and REQ-005: applied departures and the fail-loud presence check. */
class LezPostSolveTest {

    private static final LezTestSupport.Travel TRAVEL = new LezTestSupport.Travel(600);
    private static final LezTimeRules RULES =
            new LezTestSupport.Rules().forbid(1L, "Z1", 480, 540).order(1L, "Z1").build();

    private record Fixture(VehicleRoutingProblem vrp, VehicleRoute route) {
    }

    /** One in-zone stop, scheduled from 08:00 as jsprit leaves it after the search. */
    private static Fixture fixture(long vehicleId, Service service, double latestArrival) {
        VehicleImpl vehicle = LezTestSupport.vehicle(vehicleId, latestArrival);
        VehicleRoutingProblem vrp = LezTestSupport.problem(TRAVEL, List.of(vehicle), List.of(service));
        VehicleRoute route = LezTestSupport.route(vrp, vehicle, service);
        LezTestSupport.schedule(vrp, route, EIGHT_AM);
        return new Fixture(vrp, route);
    }

    @Test
    void routeGetsItsEarliestCompliantDeparture_andEveryTimeFollows() {
        Fixture f = fixture(1L, LezTestSupport.service(1L, 300), hhmm(20, 0));

        LezPostSolve.applyAndAssert(new VehicleRoutingProblemSolution(List.of(f.route()), 0), f.vrp(), RULES);

        TourActivity stop = f.route().getActivities().get(0);
        assertEquals(hhmm(9, 0), f.route().getStart().getEndTime());
        assertEquals(hhmm(9, 10), stop.getArrTime());
        assertEquals(hhmm(9, 15), stop.getEndTime());
        assertEquals(hhmm(9, 25), f.route().getEnd().getArrTime());
    }

    @Test
    void unrestrictedVehicleAndInactiveRules_changeNothing() {
        Fixture other = fixture(2L, LezTestSupport.service(1L, 300), hhmm(20, 0));
        LezPostSolve.applyAndAssert(new VehicleRoutingProblemSolution(List.of(other.route()), 0), other.vrp(), RULES);
        assertEquals(EIGHT_AM, other.route().getStart().getEndTime());

        Fixture inactive = fixture(1L, LezTestSupport.service(1L, 300), hhmm(20, 0));
        LezPostSolve.applyAndAssert(new VehicleRoutingProblemSolution(List.of(inactive.route()), 0),
                inactive.vrp(), LezTimeRules.none());
        assertEquals(EIGHT_AM, inactive.route().getStart().getEndTime());
    }

    @Test
    void routeInsideABan_failsTheAssertion_namingVehicleAndZone() {
        Fixture f = fixture(1L, LezTestSupport.service(1L, 300), hhmm(20, 0));

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> LezPostSolve.assertCompliant(f.route(), RULES));

        assertTrue(error.getMessage().contains("vehicle-1"), error.getMessage());
        assertTrue(error.getMessage().contains("Z1"), error.getMessage());
    }

    @Test
    void routeWithoutCompliantDeparture_failsLoudly() {
        Fixture f = fixture(1L, LezTestSupport.service(1L, 300, hhmm(8, 0), hhmm(8, 30)), hhmm(20, 0));

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> LezPostSolve.applyAndAssert(new VehicleRoutingProblemSolution(List.of(f.route()), 0),
                        f.vrp(), RULES));
        assertTrue(error.getMessage().contains("vehicle-1"), error.getMessage());
    }

    @Test
    void delayedTimesThatBreakATimeWindowOrTheLatestArrival_failTheAssertion() {
        Fixture late = fixture(1L, LezTestSupport.service(1L, 300, hhmm(8, 0), hhmm(9, 5)), hhmm(20, 0));
        LezTestSupport.schedule(late.vrp(), late.route(), hhmm(9, 0));
        assertThrows(IllegalStateException.class, () -> LezPostSolve.assertCompliant(late.route(), RULES));

        Fixture tired = fixture(1L, LezTestSupport.service(1L, 300), hhmm(9, 20));
        LezTestSupport.schedule(tired.vrp(), tired.route(), hhmm(9, 0));
        assertThrows(IllegalStateException.class, () -> LezPostSolve.assertCompliant(tired.route(), RULES));
    }
}
