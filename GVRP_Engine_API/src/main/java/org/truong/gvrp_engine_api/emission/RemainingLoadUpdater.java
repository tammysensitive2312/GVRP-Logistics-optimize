package org.truong.gvrp_engine_api.emission;

import com.graphhopper.jsprit.core.algorithm.state.StateId;
import com.graphhopper.jsprit.core.algorithm.state.StateManager;
import com.graphhopper.jsprit.core.algorithm.state.StateUpdater;
import com.graphhopper.jsprit.core.problem.solution.route.VehicleRoute;
import com.graphhopper.jsprit.core.problem.solution.route.activity.ReverseActivityVisitor;
import com.graphhopper.jsprit.core.problem.solution.route.activity.TourActivity;

import java.util.Objects;

/**
 * Reverse activity visitor that records:
 * <ul>
 *     <li>Per-activity state: total capacity size of all jobs strictly after that activity.</li>
 *     <li>Route state: total capacity size of all jobs on the route.</li>
 * </ul>
 */
public final class RemainingLoadUpdater implements ReverseActivityVisitor, StateUpdater {

    public static final String ACTIVITY_STATE_NAME = "emission.remaining_size_after_activity";
    public static final String ROUTE_STATE_NAME = "emission.route_total_size";

    private final StateManager stateManager;
    private final StateId remainingSizeAfterStateId;
    private final StateId routeTotalSizeStateId;

    private VehicleRoute route;
    private int remainingSize;

    public RemainingLoadUpdater(
            StateManager stateManager,
            StateId remainingSizeAfterStateId,
            StateId routeTotalSizeStateId) {
        this.stateManager = Objects.requireNonNull(stateManager, "stateManager must not be null");
        this.remainingSizeAfterStateId = Objects.requireNonNull(
                remainingSizeAfterStateId, "remainingSizeAfterStateId must not be null");
        this.routeTotalSizeStateId = Objects.requireNonNull(
                routeTotalSizeStateId, "routeTotalSizeStateId must not be null");
    }

    @Override
    public void begin(VehicleRoute route) {
        this.route = route;
        this.remainingSize = 0;
    }

    @Override
    public void visit(TourActivity activity) {
        stateManager.putActivityState(activity, remainingSizeAfterStateId, remainingSize);
        remainingSize += EmissionActivitySizes.sizeDim0(activity);
    }

    @Override
    public void finish() {
        stateManager.putRouteState(route, routeTotalSizeStateId, remainingSize);
        this.route = null;
        this.remainingSize = 0;
    }
}
