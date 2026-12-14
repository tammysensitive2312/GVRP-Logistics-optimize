package org.truong.gvrp_engine_api.emission;

import com.graphhopper.jsprit.core.problem.solution.route.activity.TourActivity;

/**
 * Extracts dimension-0 job size from jsprit tour activities for delivery-only routes.
 */
final class EmissionActivitySizes {

    private EmissionActivitySizes() {
    }

    /**
     * Returns the non-negative capacity demand (dimension 0) of an activity.
     * {@code ServiceActivity} stores positive sizes while {@code DeliverService}
     * stores inverted negative sizes; {@code Start}, {@code End}, and {@code BreakActivity}
     * have zero size.
     */
    static int sizeDim0(TourActivity activity) {
        if (activity == null || activity.getSize() == null) {
            return 0;
        }
        return Math.abs(activity.getSize().get(0));
    }
}
