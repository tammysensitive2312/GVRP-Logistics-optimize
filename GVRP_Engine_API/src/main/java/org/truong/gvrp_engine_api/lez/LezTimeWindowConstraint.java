package org.truong.gvrp_engine_api.lez;

import com.graphhopper.jsprit.core.problem.constraint.HardActivityConstraint;
import com.graphhopper.jsprit.core.problem.misc.JobInsertionContext;
import com.graphhopper.jsprit.core.problem.solution.route.activity.TourActivity;
import com.graphhopper.jsprit.core.problem.vehicle.Vehicle;

import java.util.ArrayList;
import java.util.List;

/**
 * Insertion check for time-of-day zone restrictions (LEZ-002 design §5).
 *
 * <p>For a vehicle with forbidden windows, the candidate route (the current activities
 * with {@code newAct} placed before {@code nextAct}) is accepted only when it has an
 * earliest compliant departure. The whole route is simulated because inserting a stop
 * shifts every later stop, and a vehicle switch changes depots and windows. Vehicles
 * without windows pass at once. Thread-safe.
 */
public final class LezTimeWindowConstraint implements HardActivityConstraint {

    private final LezRouteScheduler scheduler;

    public LezTimeWindowConstraint(LezRouteScheduler scheduler) {
        this.scheduler = scheduler;
    }

    @Override
    public ConstraintsStatus fulfilled(JobInsertionContext iFacts, TourActivity prevAct, TourActivity newAct,
                                       TourActivity nextAct, double prevActDepTime) {
        Vehicle vehicle = iFacts.getNewVehicle();
        if (!scheduler.rules().restricts(vehicle.getId())) {
            return ConstraintsStatus.FULFILLED;
        }
        List<TourActivity> current = iFacts.getRoute().getActivities();
        List<TourActivity> candidate = new ArrayList<>(current.size() + 1);
        boolean inserted = false;
        for (TourActivity activity : current) {
            if (!inserted && activity == nextAct) {
                candidate.add(newAct);
                inserted = true;
            }
            candidate.add(activity);
        }
        if (!inserted) {
            candidate.add(newAct); // nextAct is the route end
        }
        return scheduler.earliestCompliantDeparture(vehicle, iFacts.getNewDriver(), candidate).feasible()
                ? ConstraintsStatus.FULFILLED
                : ConstraintsStatus.NOT_FULFILLED;
    }
}
