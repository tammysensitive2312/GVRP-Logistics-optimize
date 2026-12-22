package org.truong.gvrp_engine_api.distance_matrix.m2m;

import com.graphhopper.routing.querygraph.QueryGraph;
import com.graphhopper.routing.querygraph.VirtualEdgeIteratorState;
import com.graphhopper.routing.util.EdgeFilter;
import com.graphhopper.routing.weighting.Weighting;
import com.graphhopper.storage.BaseGraph;
import com.graphhopper.storage.index.LocationIndex;
import com.graphhopper.storage.index.Snap;
import com.graphhopper.util.EdgeExplorer;
import com.graphhopper.util.EdgeIterator;
import com.graphhopper.util.EdgeIteratorState;
import com.graphhopper.util.GHUtility;

import java.util.ArrayList;
import java.util.List;

import static com.graphhopper.util.EdgeIterator.NO_EDGE;

/**
 * Precomputed single-point snap representation for exact edge-based CH many-to-many search.
 *
 * <p>Built using a one-point {@link QueryGraph} so virtual edge distances, weights, and times match
 * GraphHopper's per-pair routing without the cross-point edge-splitting drift and virtual-node
 * CH level inflation observed in shared multi-point QueryGraphs (MATRIX-TIMING-001).
 */
public final class LocationPhantom {

    /**
     * Initial search state at a real graph tower node leaving (forward) or entering (backward) a snapped location.
     *
     * @param node        real tower node ID in {@link BaseGraph}
     * @param origEdge    original edge ID in {@link BaseGraph} used for turn costs at {@code node},
     *                    or {@link EdgeIterator#NO_EDGE} when snapped directly to a tower node
     * @param weight      virtual edge weight (0 for tower snaps)
     * @param distance    virtual edge distance in meters (0 for tower snaps)
     * @param millis      virtual edge traversal time in milliseconds (0 for tower snaps)
     * @param isTowerRoot true iff this location snapped to {@code node} itself (no virtual edge traversed)
     */
    public record PhantomState(
            int node,
            int origEdge,
            double weight,
            double distance,
            long millis,
            boolean isTowerRoot
    ) {
    }

    private static final PhantomState[] EMPTY_STATES = new PhantomState[0];

    private static final LocationPhantom INVALID =
            new LocationPhantom(false, false, NO_EDGE, -1, EMPTY_STATES, EMPTY_STATES);

    private final boolean valid;
    private final boolean wasRawTower;
    private final int rawOrigEdge;
    private final int towerNode;
    private final PhantomState[] forwardStates;
    private final PhantomState[] backwardStates;

    private LocationPhantom(boolean valid,
                            boolean wasRawTower,
                            int rawOrigEdge,
                            int towerNode,
                            PhantomState[] forwardStates,
                            PhantomState[] backwardStates) {
        this.valid = valid;
        this.wasRawTower = wasRawTower;
        this.rawOrigEdge = rawOrigEdge;
        this.towerNode = towerNode;
        this.forwardStates = forwardStates;
        this.backwardStates = backwardStates;
    }

    public boolean isValid() {
        return valid;
    }

    public boolean wasRawTower() {
        return wasRawTower;
    }

    public int rawOrigEdge() {
        return rawOrigEdge;
    }

    public int towerNode() {
        return towerNode;
    }

    public PhantomState[] forwardStates() {
        return forwardStates;
    }

    public PhantomState[] backwardStates() {
        return backwardStates;
    }

    /**
     * Determines whether the pair {@code (this -> target)} must be routed through GraphHopper's
     * per-pair fallback rather than the many-to-many CH search.
     *
     * @return the fallback reason, or {@code null} if the pair can be answered by CH many-to-many
     */
    public EdgeBasedChManyToMany.FallbackReason fallbackReasonWith(LocationPhantom target) {
        if (!this.valid || !target.valid) {
            return EdgeBasedChManyToMany.FallbackReason.INVALID_SNAP;
        }
        if (this.towerNode >= 0 && this.towerNode == target.towerNode) {
            return EdgeBasedChManyToMany.FallbackReason.IDENTICAL_SNAP;
        }
        if (!this.wasRawTower && !target.wasRawTower
                && this.rawOrigEdge != NO_EDGE && this.rawOrigEdge == target.rawOrigEdge) {
            return EdgeBasedChManyToMany.FallbackReason.SAME_ORIGINAL_EDGE;
        }
        return null;
    }

    /**
     * Snaps a single coordinate using the same bounds check, {@link LocationIndex}, snap filter,
     * and one-point {@link QueryGraph} that GraphHopper's router uses, and extracts forward/backward
     * phantom states on real tower nodes.
     */
    public static LocationPhantom build(BaseGraph baseGraph,
                                        LocationIndex locationIndex,
                                        EdgeFilter snapFilter,
                                        Weighting weighting,
                                        EdgeExplorer baseExplorer,
                                        double lat,
                                        double lon) {
        if (!baseGraph.getBounds().contains(lat, lon)) {
            return INVALID;
        }
        Snap snap = locationIndex.findClosest(lat, lon, snapFilter);
        if (!snap.isValid()) {
            return INVALID;
        }

        boolean wasRawTower = snap.getSnappedPosition() == Snap.Position.TOWER;
        int rawOrigEdge = (!wasRawTower && snap.getClosestEdge() != null)
                ? snap.getClosestEdge().getEdge()
                : NO_EDGE;

        QueryGraph qg = QueryGraph.create(baseGraph, snap);
        int snapNode = snap.getClosestNode();

        if (!qg.isVirtualNode(snapNode)) {
            PhantomState root = new PhantomState(snapNode, NO_EDGE, 0.0, 0.0, 0L, true);
            PhantomState[] single = new PhantomState[]{root};
            return new LocationPhantom(true, wasRawTower, rawOrigEdge, snapNode, single, single);
        }

        List<PhantomState> fwdList = new ArrayList<>(4);
        List<PhantomState> bwdList = new ArrayList<>(4);

        EdgeIterator iter = qg.createEdgeExplorer().setBaseNode(snapNode);
        while (iter.next()) {
            int endpoint = iter.getAdjNode();
            EdgeIteratorState ve = qg.getEdgeIteratorStateForKey(iter.getEdgeKey());
            int origEdgeId = GHUtility.getEdgeFromEdgeKey(((VirtualEdgeIteratorState) ve).getOriginalEdgeKey());
            double dist = iter.getDistance();

            // Forward: snapNode -> endpoint (reverse = false)
            double fwdWeight = weighting.calcEdgeWeight(iter, false);
            if (Double.isFinite(fwdWeight)) {
                long fwdMillis = weighting.calcEdgeMillis(iter, false);
                baseGraph.forEdgeAndCopiesOfEdge(baseExplorer, endpoint, origEdgeId, copyEdge ->
                        addOrReplaceCheaper(fwdList, endpoint, copyEdge, fwdWeight, dist, fwdMillis));
            }

            // Backward: endpoint -> snapNode (reverse = true relative to snapNode -> endpoint)
            double bwdWeight = weighting.calcEdgeWeight(iter, true);
            if (Double.isFinite(bwdWeight)) {
                long bwdMillis = weighting.calcEdgeMillis(iter, true);
                baseGraph.forEdgeAndCopiesOfEdge(baseExplorer, endpoint, origEdgeId, copyEdge ->
                        addOrReplaceCheaper(bwdList, endpoint, copyEdge, bwdWeight, dist, bwdMillis));
            }
        }

        return new LocationPhantom(
                true,
                wasRawTower,
                rawOrigEdge,
                -1,
                fwdList.isEmpty() ? EMPTY_STATES : fwdList.toArray(new PhantomState[0]),
                bwdList.isEmpty() ? EMPTY_STATES : bwdList.toArray(new PhantomState[0])
        );
    }

    /**
     * Keeps the minimum-weight phantom state for identical (node, origEdge) pairs (can occur on loop edges).
     */
    private static void addOrReplaceCheaper(List<PhantomState> list,
                                            int node,
                                            int origEdge,
                                            double weight,
                                            double distance,
                                            long millis) {
        for (int i = 0; i < list.size(); i++) {
            PhantomState existing = list.get(i);
            if (existing.node == node && existing.origEdge == origEdge) {
                if (weight < existing.weight) {
                    list.set(i, new PhantomState(node, origEdge, weight, distance, millis, false));
                }
                return;
            }
        }
        list.add(new PhantomState(node, origEdge, weight, distance, millis, false));
    }
}
