package org.truong.gvrp_engine_api.lez;

import com.graphhopper.jsprit.core.algorithm.state.StateManager;
import com.graphhopper.jsprit.core.problem.VehicleRoutingProblem;
import com.graphhopper.jsprit.core.problem.constraint.HardActivityConstraint.ConstraintsStatus;
import com.graphhopper.jsprit.core.problem.job.Job;
import com.graphhopper.jsprit.core.problem.job.Service;
import com.graphhopper.jsprit.core.problem.misc.JobInsertionContext;
import com.graphhopper.jsprit.core.problem.solution.route.VehicleRoute;
import com.graphhopper.jsprit.core.problem.solution.route.activity.TourActivity;
import com.graphhopper.jsprit.core.problem.vehicle.VehicleImpl;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.truong.gvrp_engine_api.lez.LezTestSupport.EIGHT_AM;
import static org.truong.gvrp_engine_api.lez.LezTestSupport.hhmm;

/** LEZ-002 design §5 and §5.1: the insertion check and the repair after a ruin. */
class LezConstraintAndRepairTest {

    private static final LezTestSupport.Travel TRAVEL = new LezTestSupport.Travel(600);

    // ---------- insertion check ----------

    /** A outside the zone, early and long; B inside Z1 (banned 08:00-09:00). */
    private static final Service A = LezTestSupport.service(1L, 3600, hhmm(8, 0), hhmm(8, 15));
    private static final Service B = LezTestSupport.service(2L, 300, hhmm(8, 0), hhmm(9, 30));

    private static final LezTimeRules INSERTION_RULES =
            new LezTestSupport.Rules().forbid(1L, "Z1", 480, 540).order(2L, "Z1").build();

    private static ConstraintsStatus insertA(VehicleImpl vehicle, boolean beforeB) {
        VehicleImpl restricted = LezTestSupport.vehicle(1L, hhmm(20, 0));
        VehicleRoutingProblem vrp = LezTestSupport.problem(TRAVEL, List.of(restricted), List.of(A, B));
        VehicleRoute route = LezTestSupport.route(vrp, restricted, B);
        TourActivity newAct = vrp.getJobActivityFactory().createActivities(A).get(0);
        newAct.setTheoreticalEarliestOperationStartTime(A.getTimeWindow().getStart());
        newAct.setTheoreticalLatestOperationStartTime(A.getTimeWindow().getEnd());
        TourActivity b = route.getActivities().get(0);
        LezTimeWindowConstraint constraint = new LezTimeWindowConstraint(
                new LezRouteScheduler(INSERTION_RULES, vrp.getTransportCosts(), vrp.getActivityCosts()));
        JobInsertionContext context = new JobInsertionContext(route, A, vehicle, route.getDriver(), EIGHT_AM);
        return beforeB
                ? constraint.fulfilled(context, route.getStart(), newAct, b, EIGHT_AM)
                : constraint.fulfilled(context, b, newAct, route.getEnd(), EIGHT_AM);
    }

    @Test
    void insertionBeforeTheInZoneStop_isAccepted() {
        // A's hour of service carries B past 09:00 without any delay.
        assertEquals(ConstraintsStatus.FULFILLED, insertA(LezTestSupport.vehicle(1L, hhmm(20, 0)), true));
    }

    @Test
    void insertionAfterTheInZoneStop_isRefused() {
        // B forces a 09:00 departure; A then misses its 08:15 deadline.
        assertEquals(ConstraintsStatus.NOT_FULFILLED, insertA(LezTestSupport.vehicle(1L, hhmm(20, 0)), false));
    }

    @Test
    void vehicleWithoutWindows_isNeverRefused() {
        assertEquals(ConstraintsStatus.FULFILLED, insertA(LezTestSupport.vehicle(2L, hhmm(20, 0)), false));
    }

    // ---------- repair ----------

    /** Z1 banned 09:00-17:00. B (in zone) early, A (outside) nine hours long, C (in zone) after 17:00. */
    private static final Service RB = LezTestSupport.service(1L, 300, hhmm(8, 0), hhmm(8, 30));
    private static final Service RA = LezTestSupport.service(2L, 9 * 3600, hhmm(8, 0), hhmm(18, 0));
    private static final Service RC = LezTestSupport.service(3L, 300, hhmm(17, 0), hhmm(20, 0));

    private static final LezTimeRules REPAIR_RULES = new LezTestSupport.Rules()
            .forbid(1L, "Z1", 540, 1020).order(1L, "Z1").order(3L, "Z1").build();

    @Test
    void removalThatBreaksTheRoute_isRepairedByRemovingTheOffendingJob() {
        VehicleImpl vehicle = LezTestSupport.vehicle(1L, hhmm(20, 0));
        VehicleRoutingProblem vrp = LezTestSupport.problem(TRAVEL, List.of(vehicle), List.of(RB, RA, RC));
        VehicleRoute route = LezTestSupport.route(vrp, vehicle, RB, RA, RC);
        LezRouteScheduler scheduler = new LezRouteScheduler(REPAIR_RULES, vrp.getTransportCosts(),
                vrp.getActivityCosts());
        assertTrue(scheduler.earliestCompliantDeparture(vehicle, route.getDriver(), route.getActivities())
                .feasible(), "precondition: the full route is compliant at 08:00");

        // A ruin removes A: C would now wait in the zone during the ban, and delaying makes B late.
        route.getTourActivities().removeJob(RA);
        Set<Job> toInsert = new HashSet<>(Set.of(RA));
        StateManager stateManager = spy(new StateManager(vrp));

        new LezRouteRepair(scheduler, stateManager).informInsertionStarts(List.of(route), toInsert);

        assertEquals(Set.of(RA, RB), toInsert, "the offending job joins the jobs to insert");
        assertEquals(List.of(RC), route.getTourActivities().getJobs().stream().toList());
        LezRouteScheduler.Result after =
                scheduler.earliestCompliantDeparture(vehicle, route.getDriver(), route.getActivities());
        assertTrue(after.feasible());
        assertEquals(hhmm(17, 0), after.departure());
        verify(stateManager).reCalculateStates(route);
    }

    @Test
    void compliantRoute_isLeftAlone() {
        VehicleImpl vehicle = LezTestSupport.vehicle(1L, hhmm(20, 0));
        VehicleRoutingProblem vrp = LezTestSupport.problem(TRAVEL, List.of(vehicle), List.of(RB, RA, RC));
        VehicleRoute route = LezTestSupport.route(vrp, vehicle, RB, RA, RC);
        Set<Job> toInsert = new HashSet<>();
        StateManager stateManager = spy(new StateManager(vrp));

        new LezRouteRepair(new LezRouteScheduler(REPAIR_RULES, vrp.getTransportCosts(), vrp.getActivityCosts()),
                stateManager).informInsertionStarts(List.of(route), toInsert);

        assertTrue(toInsert.isEmpty());
        assertEquals(3, route.getActivities().size());
        verify(stateManager, never()).reCalculateStates(any());
    }
}
