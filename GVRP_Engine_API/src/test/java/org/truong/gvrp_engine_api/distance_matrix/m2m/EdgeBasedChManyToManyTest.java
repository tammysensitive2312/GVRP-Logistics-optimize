package org.truong.gvrp_engine_api.distance_matrix.m2m;

import com.graphhopper.routing.EdgeToEdgeRoutingAlgorithm;
import com.graphhopper.routing.Path;
import com.graphhopper.routing.ch.CHRoutingAlgorithmFactory;
import com.graphhopper.routing.ch.PrepareContractionHierarchies;
import com.graphhopper.routing.ev.DecimalEncodedValue;
import com.graphhopper.routing.ev.DecimalEncodedValueImpl;
import com.graphhopper.routing.ev.TurnCost;
import com.graphhopper.routing.querygraph.QueryGraph;
import com.graphhopper.routing.util.EdgeFilter;
import com.graphhopper.routing.util.EncodingManager;
import com.graphhopper.routing.weighting.SpeedWeighting;
import com.graphhopper.routing.weighting.Weighting;
import com.graphhopper.storage.BaseGraph;
import com.graphhopper.storage.CHConfig;
import com.graphhopper.storage.NodeAccess;
import com.graphhopper.storage.RAMDirectory;
import com.graphhopper.storage.RoutingCHGraph;
import com.graphhopper.storage.RoutingCHGraphImpl;
import com.graphhopper.storage.index.LocationIndexTree;
import com.graphhopper.storage.index.Snap;
import com.graphhopper.util.EdgeExplorer;
import com.graphhopper.util.EdgeIteratorState;
import com.graphhopper.util.GHUtility;
import com.graphhopper.util.PMap;
import com.graphhopper.util.PointList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.truong.gvrp_engine_api.job.JobCancelledException;

import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * CI-safe unit tests for {@link EdgeBasedChManyToMany} on a synthetic 30x30 grid graph
 * with one-way edges, asymmetric speeds, pillar geometry, turn costs, turn restrictions,
 * finite U-turn costs, and GraphHopper 11 edge-based CH preparation.
 */
class EdgeBasedChManyToManyTest {

    private static final int GRID_SIZE = 30;
    private static final double BASE_LAT = 21.00;
    private static final double BASE_LON = 105.80;
    private static final double STEP_DEG = 0.002; // ~220 m per grid edge
    private static final double U_TURN_COST = 60.0;

    private static BaseGraph graph;
    private static LocationIndexTree locationIndex;
    private static Weighting weighting;
    private static RoutingCHGraph chGraph;
    private static EdgeFilter snapFilter;

    @BeforeAll
    static void setUpGraph() {
        DecimalEncodedValue speedEnc = new DecimalEncodedValueImpl("car_speed", 5, 5, true);
        DecimalEncodedValue turnCostEnc = TurnCost.create("car", 10);
        EncodingManager em = EncodingManager.start()
                .add(speedEnc)
                .addTurnCostEncodedValue(turnCostEnc)
                .build();

        graph = new BaseGraph.Builder(em)
                .withTurnCosts(true)
                .create();

        Random rng = new Random(20261220L);
        NodeAccess na = graph.getNodeAccess();
        for (int r = 0; r < GRID_SIZE; r++) {
            for (int c = 0; c < GRID_SIZE; c++) {
                int id = r * GRID_SIZE + c;
                double jitterLat = (rng.nextDouble() - 0.5) * STEP_DEG * 0.15;
                double jitterLon = (rng.nextDouble() - 0.5) * STEP_DEG * 0.15;
                na.setNode(id, BASE_LAT + r * STEP_DEG + jitterLat, BASE_LON + c * STEP_DEG + jitterLon);
            }
        }

        // Connect 30x30 grid with horizontal, vertical, and some diagonal edges,
        // including one-way streets and intermediate pillar nodes.
        for (int r = 0; r < GRID_SIZE; r++) {
            for (int c = 0; c < GRID_SIZE; c++) {
                int u = r * GRID_SIZE + c;
                if (c + 1 < GRID_SIZE) {
                    addGridEdge(u, r * GRID_SIZE + (c + 1), speedEnc, rng);
                }
                if (r + 1 < GRID_SIZE) {
                    addGridEdge(u, (r + 1) * GRID_SIZE + c, speedEnc, rng);
                }
                if (r + 1 < GRID_SIZE && c + 1 < GRID_SIZE && rng.nextDouble() < 0.15) {
                    addGridEdge(u, (r + 1) * GRID_SIZE + (c + 1), speedEnc, rng);
                }
            }
        }

        // Add random turn costs and turn restrictions (no-turn = POSITIVE_INFINITY)
        GHUtility.addRandomTurnCosts(graph, 424242L, null, turnCostEnc, 10, graph.getTurnCostStorage());

        graph.freeze();

        weighting = new SpeedWeighting(speedEnc, turnCostEnc, graph.getTurnCostStorage(), U_TURN_COST);
        CHConfig chConfig = CHConfig.edgeBased("car", weighting);
        PrepareContractionHierarchies.Result res = PrepareContractionHierarchies.fromGraph(graph, chConfig).doWork();
        chGraph = RoutingCHGraphImpl.fromGraph(graph, res.getCHStorage(), chConfig);

        locationIndex = new LocationIndexTree(graph, new RAMDirectory());
        locationIndex.prepareIndex();

        snapFilter = edge -> Double.isFinite(weighting.calcEdgeWeight(edge, false))
                || Double.isFinite(weighting.calcEdgeWeight(edge, true));
    }

    private static void addGridEdge(int u, int v, DecimalEncodedValue speedEnc, Random rng) {
        NodeAccess na = graph.getNodeAccess();
        double latU = na.getLat(u), lonU = na.getLon(u);
        double latV = na.getLat(v), lonV = na.getLon(v);
        double midLat = 0.5 * (latU + latV) + (rng.nextDouble() - 0.5) * STEP_DEG * 0.08;
        double midLon = 0.5 * (lonU + lonV) + (rng.nextDouble() - 0.5) * STEP_DEG * 0.08;

        PointList pillars = new PointList(1, false);
        pillars.add(midLat, midLon);

        double dist = GHUtility.getDistance(u, v, na) * (1.0 + rng.nextDouble() * 0.05);
        double p = rng.nextDouble();
        double fwdSpeed;
        double bwdSpeed;
        if (p < 0.12) {
            fwdSpeed = 15 + rng.nextInt(7) * 5;
            bwdSpeed = 0; // one-way u -> v
        } else if (p < 0.24) {
            fwdSpeed = 0;
            bwdSpeed = 15 + rng.nextInt(7) * 5; // one-way v -> u
        } else {
            fwdSpeed = 15 + rng.nextInt(7) * 5;
            bwdSpeed = 15 + rng.nextInt(7) * 5;
        }
        EdgeIteratorState e = graph.edge(u, v).setDistance(Math.max(10.0, dist)).setWayGeometry(pillars);
        e.set(speedEnc, fwdSpeed, bwdSpeed);
    }

    @AfterAll
    static void tearDownGraph() {
        if (locationIndex != null) locationIndex.close();
        if (chGraph != null) chGraph.close();
        if (graph != null && !graph.isClosed()) graph.close();
    }

    @Test
    void matchesGraphHopperEdgeBasedChOnRandomEdgeAndTowerLocations() {
        Random rng = new Random(991122L);
        int edgePoints = 35;
        int towerPoints = 15;
        int total = edgePoints + towerPoints + 1; // +1 out-of-bounds point

        double[] lats = new double[total];
        double[] lons = new double[total];
        NodeAccess na = graph.getNodeAccess();

        // Random points across the grid (most snap onto edges/pillars)
        double minLat = BASE_LAT + STEP_DEG;
        double maxLat = BASE_LAT + (GRID_SIZE - 2) * STEP_DEG;
        double minLon = BASE_LON + STEP_DEG;
        double maxLon = BASE_LON + (GRID_SIZE - 2) * STEP_DEG;
        for (int i = 0; i < edgePoints; i++) {
            lats[i] = minLat + rng.nextDouble() * (maxLat - minLat);
            lons[i] = minLon + rng.nextDouble() * (maxLon - minLon);
        }
        // Exact tower node locations
        for (int i = 0; i < towerPoints; i++) {
            int node = rng.nextInt(GRID_SIZE * GRID_SIZE);
            lats[edgePoints + i] = na.getLat(node);
            lons[edgePoints + i] = na.getLon(node);
        }
        // Out-of-bounds invalid point
        lats[total - 1] = 0.0;
        lons[total - 1] = 0.0;

        LocationPhantom[] phantoms = new LocationPhantom[total];
        EdgeExplorer explorer = graph.createEdgeExplorer();
        int validEdgeSnaps = 0;
        int validTowerSnaps = 0;
        for (int i = 0; i < total; i++) {
            phantoms[i] = LocationPhantom.build(graph, locationIndex, snapFilter, weighting, explorer, lats[i], lons[i]);
            if (phantoms[i].isValid()) {
                if (phantoms[i].towerNode() >= 0) validTowerSnaps++;
                else validEdgeSnaps++;
            }
        }
        assertFalse(phantoms[total - 1].isValid(), "Out-of-bounds point must produce invalid phantom");
        assertTrue(validEdgeSnaps >= 20, "Expected >=20 non-tower edge snaps, got " + validEdgeSnaps);
        assertTrue(validTowerSnaps >= 10, "Expected >=10 tower snaps, got " + validTowerSnaps);

        int[] all = new int[total];
        for (int i = 0; i < total; i++) all[i] = i;

        // Use small chunk size (17) to exercise multi-chunking in backward-bucketed mode
        EdgeBasedChManyToMany m2m = new EdgeBasedChManyToMany(graph, chGraph, weighting, 17, 17);

        double[][] m2mWeight = new double[total][total];
        double[][] m2mDist = new double[total][total];
        long[][] m2mTime = new long[total][total];
        EdgeBasedChManyToMany.FallbackReason[][] m2mFallback = new EdgeBasedChManyToMany.FallbackReason[total][total];

        ForkJoinPool pool = new ForkJoinPool(4);
        try {
            EdgeBasedChManyToMany.BlockStats stats = m2m.computeBlock(
                    phantoms, all, all, pool,
                    new EdgeBasedChManyToMany.ResultConsumer() {
                        @Override
                        public void onResult(int s, int t, double w, double d, long ms) {
                            m2mWeight[s][t] = w;
                            m2mDist[s][t] = d;
                            m2mTime[s][t] = ms;
                        }

                        @Override
                        public void onFallback(int s, int t, EdgeBasedChManyToMany.FallbackReason reason) {
                            m2mFallback[s][t] = reason;
                        }
                    },
                    () -> false
            );

            assertTrue(stats.computed() > 0);
            assertEquals(3, stats.chunks(), "51 targets with chunkSize=17 should produce 3 chunks");

            int checked = 0;
            int ties = 0;
            int noPathFallbacks = 0;
            PMap algoOpts = new PMap();

            for (int i = 0; i < total; i++) {
                for (int j = 0; j < total; j++) {
                    if (i == j) continue;

                    EdgeBasedChManyToMany.FallbackReason fb = m2mFallback[i][j];
                    if (fb == EdgeBasedChManyToMany.FallbackReason.INVALID_SNAP) {
                        assertTrue(!phantoms[i].isValid() || !phantoms[j].isValid());
                        continue;
                    }
                    if (fb == EdgeBasedChManyToMany.FallbackReason.IDENTICAL_SNAP
                            || fb == EdgeBasedChManyToMany.FallbackReason.SAME_ORIGINAL_EDGE) {
                        assertNotNull(phantoms[i].fallbackReasonWith(phantoms[j]));
                        continue;
                    }

                    // Reference: GraphHopper's own per-pair 2-point QueryGraph + edge-based CH
                    Snap sFrom = locationIndex.findClosest(lats[i], lons[i], snapFilter);
                    Snap sTo = locationIndex.findClosest(lats[j], lons[j], snapFilter);
                    QueryGraph qg = QueryGraph.create(graph, Arrays.asList(sFrom, sTo));
                    CHRoutingAlgorithmFactory factory = new CHRoutingAlgorithmFactory(chGraph, qg);
                    EdgeToEdgeRoutingAlgorithm algo = factory.createAlgo(algoOpts);
                    Path ref = algo.calcPath(sFrom.getClosestNode(), sTo.getClosestNode());

                    if (fb == EdgeBasedChManyToMany.FallbackReason.NO_PATH_FOUND) {
                        assertFalse(ref.isFound(), "M2M reported NO_PATH_FOUND but GH found path for " + i + "->" + j);
                        noPathFallbacks++;
                        continue;
                    }

                    assertTrue(ref.isFound(), "GH found no path but M2M returned result for " + i + "->" + j);
                    checked++;

                    double refW = ref.getWeight();
                    double gotW = m2mWeight[i][j];
                    double relW = Math.abs(gotW - refW) / Math.max(1.0, Math.abs(refW));
                    assertTrue(relW <= 1e-9,
                            String.format("Weight mismatch on (%d->%d): ref=%.9f got=%.9f", i, j, refW, gotW));

                    double dDist = Math.abs(m2mDist[i][j] - ref.getDistance());
                    long dTime = Math.abs(m2mTime[i][j] - ref.getTime());
                    if (dDist > 1e-6 || dTime != 0L) {
                        // Equal-weight alternative path is valid only when weights match within 1e-9
                        assertTrue(relW <= 1e-9,
                                String.format("Distance/time mismatch without weight tie on (%d->%d): "
                                                + "ref=(w=%.9f, d=%.6f, t=%d) got=(w=%.9f, d=%.6f, t=%d)",
                                        i, j, refW, ref.getDistance(), ref.getTime(), gotW, m2mDist[i][j], m2mTime[i][j]));
                        ties++;
                    }
                }
            }

            assertTrue(checked > 1500, "Expected >1500 non-fallback pairs verified, got " + checked);
            assertTrue(ties < checked * 0.05, "Unexpectedly high tie count: " + ties + "/" + checked);
            assertTrue(noPathFallbacks >= 0);
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void forwardBucketedModeMatchesBackwardBucketedModeExactly() {
        // |sources| = 3 < |targets| = 40 and targets.length > targetChunkSize (10) -> triggers forward-bucketed mode
        Random rng = new Random(778899L);
        int total = 40;
        double[] lats = new double[total];
        double[] lons = new double[total];
        LocationPhantom[] phantoms = new LocationPhantom[total];
        EdgeExplorer explorer = graph.createEdgeExplorer();

        double minLat = BASE_LAT + STEP_DEG;
        double maxLat = BASE_LAT + (GRID_SIZE - 2) * STEP_DEG;
        double minLon = BASE_LON + STEP_DEG;
        double maxLon = BASE_LON + (GRID_SIZE - 2) * STEP_DEG;
        for (int i = 0; i < total; i++) {
            lats[i] = minLat + rng.nextDouble() * (maxLat - minLat);
            lons[i] = minLon + rng.nextDouble() * (maxLon - minLon);
            phantoms[i] = LocationPhantom.build(graph, locationIndex, snapFilter, weighting, explorer, lats[i], lons[i]);
        }

        int[] sources = new int[]{0, 1, 2};
        int[] targets = new int[total];
        for (int i = 0; i < total; i++) targets[i] = i;

        EdgeBasedChManyToMany fwdBucketed = new EdgeBasedChManyToMany(graph, chGraph, weighting, 10, 10);
        EdgeBasedChManyToMany bwdBucketed = new EdgeBasedChManyToMany(graph, chGraph, weighting, 100, 100);

        double[][] wFwd = new double[3][total];
        double[][] dFwd = new double[3][total];
        long[][] tFwd = new long[3][total];
        EdgeBasedChManyToMany.FallbackReason[][] fbFwd = new EdgeBasedChManyToMany.FallbackReason[3][total];

        double[][] wBwd = new double[3][total];
        double[][] dBwd = new double[3][total];
        long[][] tBwd = new long[3][total];
        EdgeBasedChManyToMany.FallbackReason[][] fbBwd = new EdgeBasedChManyToMany.FallbackReason[3][total];

        ForkJoinPool pool = new ForkJoinPool(4);
        try {
            fwdBucketed.computeBlock(phantoms, sources, targets, pool, new EdgeBasedChManyToMany.ResultConsumer() {
                @Override
                public void onResult(int s, int t, double w, double d, long ms) {
                    wFwd[s][t] = w; dFwd[s][t] = d; tFwd[s][t] = ms;
                }

                @Override
                public void onFallback(int s, int t, EdgeBasedChManyToMany.FallbackReason r) {
                    fbFwd[s][t] = r;
                }
            }, () -> false);

            bwdBucketed.computeBlock(phantoms, sources, targets, null, new EdgeBasedChManyToMany.ResultConsumer() {
                @Override
                public void onResult(int s, int t, double w, double d, long ms) {
                    wBwd[s][t] = w; dBwd[s][t] = d; tBwd[s][t] = ms;
                }

                @Override
                public void onFallback(int s, int t, EdgeBasedChManyToMany.FallbackReason r) {
                    fbBwd[s][t] = r;
                }
            }, () -> false);
        } finally {
            pool.shutdown();
        }

        for (int s = 0; s < 3; s++) {
            for (int t = 0; t < total; t++) {
                if (s == t) continue;
                assertEquals(fbBwd[s][t], fbFwd[s][t], "Fallback mismatch at " + s + "->" + t);
                if (fbBwd[s][t] == null) {
                    assertEquals(wBwd[s][t], wFwd[s][t], 1e-9, "Weight mismatch at " + s + "->" + t);
                    assertEquals(dBwd[s][t], dFwd[s][t], 1e-6, "Distance mismatch at " + s + "->" + t);
                    assertEquals(tBwd[s][t], tFwd[s][t], "Time mismatch at " + s + "->" + t);
                }
            }
        }
    }

    @Test
    void cancellationStopsComputeBlock() {
        LocationPhantom[] phantoms = new LocationPhantom[4];
        EdgeExplorer explorer = graph.createEdgeExplorer();
        NodeAccess na = graph.getNodeAccess();
        for (int i = 0; i < 4; i++) {
            phantoms[i] = LocationPhantom.build(graph, locationIndex, snapFilter, weighting, explorer,
                    na.getLat(i * 10), na.getLon(i * 10));
        }
        int[] idx = new int[]{0, 1, 2, 3};
        EdgeBasedChManyToMany m2m = new EdgeBasedChManyToMany(graph, chGraph, weighting);
        AtomicInteger calls = new AtomicInteger();

        assertThrows(JobCancelledException.class, () -> m2m.computeBlock(
                phantoms, idx, idx, null,
                new EdgeBasedChManyToMany.ResultConsumer() {
                    @Override
                    public void onResult(int s, int t, double w, double d, long ms) {
                    }

                    @Override
                    public void onFallback(int s, int t, EdgeBasedChManyToMany.FallbackReason r) {
                    }
                },
                () -> calls.incrementAndGet() >= 2
        ));
    }
}
