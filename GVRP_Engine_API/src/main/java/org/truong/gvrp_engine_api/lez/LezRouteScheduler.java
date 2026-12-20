package org.truong.gvrp_engine_api.lez;

import com.graphhopper.jsprit.core.problem.Location;
import com.graphhopper.jsprit.core.problem.cost.VehicleRoutingActivityCosts;
import com.graphhopper.jsprit.core.problem.cost.VehicleRoutingTransportCosts;
import com.graphhopper.jsprit.core.problem.driver.Driver;
import com.graphhopper.jsprit.core.problem.job.Job;
import com.graphhopper.jsprit.core.problem.solution.route.activity.TourActivity;
import com.graphhopper.jsprit.core.problem.vehicle.Vehicle;

import java.util.List;

/**
 * Earliest compliant departure of one route (LEZ-002 design §4.1).
 *
 * <p>Simulates the route with jsprit's own arithmetic ({@code ActivityTimeTracker}:
 * {@code arr = prevEnd + travel}, {@code start = max(arr, twStart)},
 * {@code end = start + duration(act, arr)}), so the departure it returns reproduces
 * exactly the times jsprit computes once the departure is applied. Presence follows
 * design §3: the start depot at the departure instant, every in-zone stop from arrival
 * to departure, every leg with an end point in a restricted zone, and the end depot at
 * the arrival instant. A presence {@code [A, D]} violates a window {@code [S, E)} when
 * {@code A < E && S <= D}.
 *
 * <p>Starting at the vehicle's earliest start, every violation gives a lower bound on
 * any compliant departure ({@code d + E - nw}, where {@code nw} is the no-wait clock at
 * the element's start); the search jumps to the largest bound until no violation is
 * left. Time-window ends, the vehicle's latest arrival and presence at or after 24:00
 * in a restricted zone only get worse with a later departure, so they end the search.
 * Stateless and thread-safe.
 */
public final class LezRouteScheduler {

    static final int MAX_ITERATIONS = 10_000;

    /** Why a route has no compliant departure (design §5.2). */
    public enum Failure {
        /** An arrival is after its time-window end. */
        TIME_WINDOW,
        /** The arrival at the end depot is after the vehicle's latest arrival. */
        LATEST_ARRIVAL,
        /** A presence in a restricted zone reaches 24:00 and cannot be judged (fail closed). */
        PAST_MIDNIGHT,
        /** No departure up to the vehicle's latest arrival avoids the forbidden windows. */
        NO_DEPARTURE
    }

    /** A compliant earliest departure, or the failure and the job a repair should remove. */
    public record Result(boolean feasible, double departure, Failure failure, Job offendingJob) {

        static Result feasibleAt(double departure) {
            return new Result(true, departure, null, null);
        }

        static Result infeasible(Failure failure, Job offendingJob) {
            return new Result(false, Double.NaN, failure, offendingJob);
        }
    }

    private final LezTimeRules rules;
    private final VehicleRoutingTransportCosts transportCosts;
    private final VehicleRoutingActivityCosts activityCosts;

    public LezRouteScheduler(LezTimeRules rules,
                             VehicleRoutingTransportCosts transportCosts,
                             VehicleRoutingActivityCosts activityCosts) {
        this.rules = rules;
        this.transportCosts = transportCosts;
        this.activityCosts = activityCosts;
    }

    public LezTimeRules rules() {
        return rules;
    }

    /**
     * @param vehicle    the vehicle that would drive the route (start and end depot,
     *                   earliest start, latest arrival)
     * @param driver     the driver, passed through to the cost functions as jsprit does
     * @param activities the route's job activities in order, without start and end
     */
    public Result earliestCompliantDeparture(Vehicle vehicle, Driver driver,
                                             List<? extends TourActivity> activities) {
        double departure = vehicle.getEarliestDeparture();
        if (activities.isEmpty()) {
            return Result.feasibleAt(departure);
        }
        for (int iteration = 0; iteration < MAX_ITERATIONS; iteration++) {
            Pass pass = simulate(vehicle, driver, activities, departure);
            if (pass.failure != null) {
                return Result.infeasible(pass.failure, pass.offendingJob);
            }
            if (!pass.violated) {
                return Result.feasibleAt(departure);
            }
            double next = Math.max(Math.ceil(pass.lowerBound), departure + 1);
            if (next > vehicle.getLatestArrival()) {
                break;
            }
            departure = next;
        }
        return Result.infeasible(Failure.NO_DEPARTURE, jobOf(activities.get(activities.size() - 1)));
    }

    /** Outcome of one simulation at a fixed departure. */
    private static final class Pass {
        boolean violated;
        double lowerBound = Double.NEGATIVE_INFINITY;
        Failure failure;
        Job offendingJob;

        Pass fail(Failure failure, Job job) {
            this.failure = failure;
            this.offendingJob = job;
            return this;
        }
    }

    private Pass simulate(Vehicle vehicle, Driver driver, List<? extends TourActivity> activities,
                          double departure) {
        Pass pass = new Pass();
        String vehicleId = vehicle.getId();
        Job lastJob = jobOf(activities.get(activities.size() - 1));

        Location previous = vehicle.getStartLocation();
        List<LezTimeRules.Window> previousWindows = rules.windowsAt(vehicleId, previous.getId());
        // Start depot: presence at the departure instant only (the vehicle waits at its depot).
        if (!previousWindows.isEmpty() && departure >= LezTimeRules.DAY_SECONDS) {
            return pass.fail(Failure.NO_DEPARTURE, lastJob);
        }
        check(pass, previousWindows, departure, departure, departure, departure);

        double previousEnd = departure;
        double previousNoWait = departure;
        for (TourActivity activity : activities) {
            Job job = jobOf(activity);
            double travel = transportCosts.getTransportTime(previous, activity.getLocation(), previousEnd,
                    driver, vehicle);
            double arrival = previousEnd + travel;
            double arrivalNoWait = previousNoWait + travel;
            if (arrival > activity.getTheoreticalLatestOperationStartTime()) {
                return pass.fail(Failure.TIME_WINDOW, job);
            }
            double start = Math.max(activity.getTheoreticalEarliestOperationStartTime(), arrival);
            double duration = activityCosts.getActivityDuration(activity, arrival, driver, vehicle);
            double end = start + duration;

            List<LezTimeRules.Window> windows = rules.windowsAt(vehicleId, activity.getLocation().getId());
            // Leg into the stop: [departure of previous, arrival], relevant when an end point is restricted.
            if (!previousWindows.isEmpty() || !windows.isEmpty()) {
                if (arrival >= LezTimeRules.DAY_SECONDS) {
                    return pass.fail(Failure.PAST_MIDNIGHT, job);
                }
                check(pass, previousWindows, previousEnd, arrival, previousNoWait, departure);
                check(pass, windows, previousEnd, arrival, previousNoWait, departure);
            }
            // The stop itself: [arrival, departure], waiting for its time window included.
            if (!windows.isEmpty()) {
                if (end >= LezTimeRules.DAY_SECONDS) {
                    return pass.fail(Failure.PAST_MIDNIGHT, job);
                }
                check(pass, windows, arrival, end, arrivalNoWait, departure);
            }

            previous = activity.getLocation();
            previousWindows = windows;
            previousEnd = end;
            previousNoWait = arrivalNoWait + duration;
        }

        Location endLocation = vehicle.getEndLocation();
        double travel = transportCosts.getTransportTime(previous, endLocation, previousEnd, driver, vehicle);
        double endArrival = previousEnd + travel;
        if (endArrival > vehicle.getLatestArrival()) {
            return pass.fail(Failure.LATEST_ARRIVAL, lastJob);
        }
        List<LezTimeRules.Window> endWindows = rules.windowsAt(vehicleId, endLocation.getId());
        if (!previousWindows.isEmpty() || !endWindows.isEmpty()) {
            if (endArrival >= LezTimeRules.DAY_SECONDS) {
                return pass.fail(Failure.PAST_MIDNIGHT, lastJob);
            }
            // Return leg, then the end depot at the arrival instant.
            check(pass, previousWindows, previousEnd, endArrival, previousNoWait, departure);
            check(pass, endWindows, previousEnd, endArrival, previousNoWait, departure);
            check(pass, endWindows, endArrival, endArrival, previousNoWait + travel, departure);
        }
        return pass;
    }

    /**
     * Records every window that {@code [presenceStart, presenceEnd]} overlaps, with the
     * lower bound {@code departure + windowEnd - noWaitStart} on any compliant departure.
     */
    private static void check(Pass pass, List<LezTimeRules.Window> windows, double presenceStart,
                              double presenceEnd, double noWaitStart, double departure) {
        for (LezTimeRules.Window window : windows) {
            if (window.start() > presenceEnd) {
                break; // sorted by start
            }
            if (presenceStart < window.end()) {
                pass.violated = true;
                pass.lowerBound = Math.max(pass.lowerBound, departure + (window.end() - noWaitStart));
            }
        }
    }

    static Job jobOf(TourActivity activity) {
        if (activity instanceof TourActivity.JobActivity jobActivity) {
            return jobActivity.getJob();
        }
        throw new IllegalStateException("LEZ time restrictions support job activities only, got "
                + activity.getName());
    }
}
