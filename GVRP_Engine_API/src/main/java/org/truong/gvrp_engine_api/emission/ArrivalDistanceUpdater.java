package org.truong.gvrp_engine_api.emission;

import com.graphhopper.jsprit.core.algorithm.state.StateId;
import com.graphhopper.jsprit.core.algorithm.state.StateManager;
import com.graphhopper.jsprit.core.algorithm.state.StateUpdater;
import com.graphhopper.jsprit.core.problem.cost.VehicleRoutingTransportCosts;
import com.graphhopper.jsprit.core.problem.solution.route.VehicleRoute;
import com.graphhopper.jsprit.core.problem.solution.route.activity.ActivityVisitor;
import com.graphhopper.jsprit.core.problem.solution.route.activity.TourActivity;

import java.util.Objects;

/**
 * Forward activity visitor that records cumulative arrival distance from route start (metres)
 * on each tour activity in {@link StateManager}.
 */
public final class ArrivalDistanceUpdater implements ActivityVisitor, StateUpdater {

    public static final String STATE_NAME = "emission.arrival_distance_meters";

    private final StateManager stateManager;
    private final StateId arrivalDistanceStateId;
    private final VehicleRoutingTransportCosts transportCosts;

    private VehicleRoute route;
    private TourActivity prevActivity;
    private double arrivalDistanceMeters;

    public ArrivalDistanceUpdater(
            StateManager stateManager,
            StateId arrivalDistanceStateId,
            VehicleRoutingTransportCosts transportCosts) {
        this.stateManager = Objects.requireNonNull(stateManager, "stateManager must not be null");
        this.arrivalDistanceStateId = Objects.requireNonNull(
                arrivalDistanceStateId, "arrivalDistanceStateId must not be null");
        this.transportCosts = Objects.requireNonNull(transportCosts, "transportCosts must not be null");
    }

    @Override
    public void begin(VehicleRoute route) {
        this.route = route;
        this.prevActivity = route.getStart();
        this.arrivalDistanceMeters = 0.0;
    }

    @Override
    public void visit(TourActivity activity) {
        double legMeters = transportCosts.getDistance(
                prevActivity.getLocation(),
                activity.getLocation(),
                prevActivity.getEndTime(),
                route.getVehicle());
        arrivalDistanceMeters += legMeters;
        stateManager.putActivityState(activity, arrivalDistanceStateId, arrivalDistanceMeters);
        prevActivity = activity;
    }

    @Override
    public void finish() {
        this.route = null;
        this.prevActivity = null;
        this.arrivalDistanceMeters = 0.0;
    }
}
