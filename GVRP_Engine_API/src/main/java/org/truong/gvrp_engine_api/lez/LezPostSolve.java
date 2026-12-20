package org.truong.gvrp_engine_api.lez;

import com.graphhopper.jsprit.core.algorithm.state.UpdateActivityTimes;
import com.graphhopper.jsprit.core.problem.VehicleRoutingProblem;
import com.graphhopper.jsprit.core.problem.solution.VehicleRoutingProblemSolution;
import com.graphhopper.jsprit.core.problem.solution.route.RouteActivityVisitor;
import com.graphhopper.jsprit.core.problem.solution.route.VehicleRoute;
import com.graphhopper.jsprit.core.problem.solution.route.activity.TourActivity;
import com.graphhopper.jsprit.core.problem.vehicle.Vehicle;
import com.graphhopper.jsprit.core.util.ActivityTimeTracker;

import java.util.List;

/**
 * Post-solve step of LEZ-002 (design §4.2, §5): gives every route of a time-restricted
 * vehicle its earliest compliant departure, recomputes the activity times with jsprit's
 * {@link UpdateActivityTimes}, then checks the presence model again on those stored
 * times, independently of the departure search. A violation is a defect and fails the
 * job like the other post-solve assertions (REQ-005).
 */
public final class LezPostSolve {

    private LezPostSolve() {
    }

    public static void applyAndAssert(VehicleRoutingProblemSolution solution, VehicleRoutingProblem vrp,
                                      LezTimeRules rules) {
        if (rules == null || !rules.isActive() || solution == null) {
            return;
        }
        LezRouteScheduler scheduler = new LezRouteScheduler(rules, vrp.getTransportCosts(), vrp.getActivityCosts());
        for (VehicleRoute route : solution.getRoutes()) {
            Vehicle vehicle = route.getVehicle();
            if (route.isEmpty() || !rules.restricts(vehicle.getId())) {
                continue;
            }
            LezRouteScheduler.Result result =
                    scheduler.earliestCompliantDeparture(vehicle, route.getDriver(), route.getActivities());
            if (!result.feasible()) {
                throw new IllegalStateException("LEZ time restriction: the route of " + vehicle.getId()
                        + " has no compliant departure (" + result.failure() + ")");
            }
            if (result.departure() != route.getDepartureTime()) {
                route.setVehicleAndDepartureTime(vehicle, result.departure());
                RouteActivityVisitor visitor = new RouteActivityVisitor();
                visitor.addActivityVisitor(new UpdateActivityTimes(vrp.getTransportCosts(),
                        ActivityTimeTracker.ActivityPolicy.AS_SOON_AS_TIME_WINDOW_OPENS, vrp.getActivityCosts()));
                visitor.visit(route);
            }
            assertCompliant(route, rules);
        }
    }

    /**
     * Checks the stored times of one route against design §3, plus the time windows and
     * the latest arrival that a later departure could break.
     *
     * @throws IllegalStateException naming the vehicle, the element and the zone
     */
    static void assertCompliant(VehicleRoute route, LezTimeRules rules) {
        Vehicle vehicle = route.getVehicle();
        String vehicleId = vehicle.getId();
        List<TourActivity> activities = route.getActivities();

        double departure = route.getStart().getEndTime();
        List<LezTimeRules.Window> previousWindows = rules.windowsAt(vehicleId, vehicle.getStartLocation().getId());
        requireOutside(vehicleId, "start depot", previousWindows, departure, departure);

        double previousEnd = departure;
        for (int i = 0; i < activities.size(); i++) {
            TourActivity activity = activities.get(i);
            String element = "stop " + (i + 1) + " (" + LezRouteScheduler.jobOf(activity).getId() + ")";
            if (activity.getArrTime() > activity.getTheoreticalLatestOperationStartTime()) {
                throw new IllegalStateException("LEZ departure delay broke the time window of " + element
                        + " on the route of " + vehicleId);
            }
            List<LezTimeRules.Window> windows = rules.windowsAt(vehicleId, activity.getLocation().getId());
            requireOutside(vehicleId, "leg to " + element, previousWindows, previousEnd, activity.getArrTime());
            requireOutside(vehicleId, "leg to " + element, windows, previousEnd, activity.getArrTime());
            requireOutside(vehicleId, element, windows, activity.getArrTime(), activity.getEndTime());
            previousWindows = windows;
            previousEnd = activity.getEndTime();
        }

        double endArrival = route.getEnd().getArrTime();
        if (endArrival > vehicle.getLatestArrival()) {
            throw new IllegalStateException("LEZ departure delay broke the latest arrival of " + vehicleId);
        }
        List<LezTimeRules.Window> endWindows = rules.windowsAt(vehicleId, vehicle.getEndLocation().getId());
        requireOutside(vehicleId, "return leg", previousWindows, previousEnd, endArrival);
        requireOutside(vehicleId, "return leg", endWindows, previousEnd, endArrival);
        requireOutside(vehicleId, "end depot", endWindows, endArrival, endArrival);
    }

    private static void requireOutside(String vehicleId, String element, List<LezTimeRules.Window> windows,
                                       double presenceStart, double presenceEnd) {
        if (windows.isEmpty()) {
            return;
        }
        if (presenceEnd >= LezTimeRules.DAY_SECONDS) {
            throw new IllegalStateException("LEZ time restriction: " + element + " of " + vehicleId
                    + " reaches 24:00 inside zone " + windows.get(0).zoneKey());
        }
        for (LezTimeRules.Window window : windows) {
            if (presenceStart < window.end() && window.start() <= presenceEnd) {
                throw new IllegalStateException("LEZ time restriction violated: " + element + " of " + vehicleId
                        + " is in zone " + window.zoneKey() + " during [" + clock(presenceStart) + ", "
                        + clock(presenceEnd) + "], forbidden [" + clock(window.start()) + ", "
                        + clock(window.end()) + ")");
            }
        }
    }

    private static String clock(double seconds) {
        long s = (long) Math.floor(seconds);
        return String.format("%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60);
    }
}
