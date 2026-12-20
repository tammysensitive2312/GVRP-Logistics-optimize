package org.truong.gvrp_engine_api.lez;

import com.graphhopper.jsprit.core.algorithm.recreate.listener.InsertionStartsListener;
import com.graphhopper.jsprit.core.algorithm.state.StateManager;
import com.graphhopper.jsprit.core.problem.job.Job;
import com.graphhopper.jsprit.core.problem.solution.route.VehicleRoute;
import com.graphhopper.jsprit.core.problem.vehicle.Vehicle;

import java.util.Collection;

/**
 * Restores LEZ feasibility after a ruin (LEZ-002 design §5.1).
 *
 * <p>Removing a job moves later stops earlier, which can put an in-zone stop into a
 * forbidden window; jsprit's insertion checks never see that. Before each recreate,
 * every route of a time-restricted vehicle that has no compliant departure loses its
 * offending job (design §5.2) until it has one or is empty. Removed jobs join the jobs
 * to insert, so the recreate step places them where they are feasible or leaves them
 * unassigned. Route states are recalculated for every changed route.
 *
 * <p>Register with {@code VehicleRoutingAlgorithm.addListener} after the algorithm is
 * built, so it runs after the {@link StateManager} that the builder registered first.
 */
public final class LezRouteRepair implements InsertionStartsListener {

    private final LezRouteScheduler scheduler;
    private final StateManager stateManager;

    public LezRouteRepair(LezRouteScheduler scheduler, StateManager stateManager) {
        this.scheduler = scheduler;
        this.stateManager = stateManager;
    }

    @Override
    public void informInsertionStarts(Collection<VehicleRoute> vehicleRoutes, Collection<Job> unassignedJobs) {
        for (VehicleRoute route : vehicleRoutes) {
            if (repair(route, unassignedJobs) > 0) {
                stateManager.reCalculateStates(route);
            }
        }
    }

    /** Removes offending jobs until the route has a compliant departure; returns how many. */
    int repair(VehicleRoute route, Collection<Job> unassignedJobs) {
        Vehicle vehicle = route.getVehicle();
        if (route.isEmpty() || vehicle == null || !scheduler.rules().restricts(vehicle.getId())) {
            return 0;
        }
        int removed = 0;
        while (!route.isEmpty()) {
            LezRouteScheduler.Result result =
                    scheduler.earliestCompliantDeparture(vehicle, route.getDriver(), route.getActivities());
            if (result.feasible()) {
                break;
            }
            Job offending = result.offendingJob();
            if (offending == null || !route.getTourActivities().removeJob(offending)) {
                throw new IllegalStateException("LEZ repair could not remove job "
                        + (offending == null ? "null" : offending.getId()) + " from the route of " + vehicle.getId());
            }
            unassignedJobs.add(offending);
            removed++;
        }
        return removed;
    }
}
