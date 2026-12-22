package org.truong.gvrp_engine_api.service;

import com.graphhopper.jsprit.core.problem.Location;
import com.graphhopper.jsprit.core.problem.VehicleRoutingProblem;
import com.graphhopper.jsprit.core.problem.cost.VehicleRoutingTransportCosts;
import com.graphhopper.jsprit.core.problem.job.Job;
import com.graphhopper.jsprit.core.problem.job.Service;
import com.graphhopper.jsprit.core.problem.solution.VehicleRoutingProblemSolution;
import com.graphhopper.jsprit.core.problem.solution.route.VehicleRoute;
import com.graphhopper.jsprit.core.problem.solution.route.activity.TourActivity;
import com.graphhopper.jsprit.core.problem.vehicle.VehicleImpl;
import com.graphhopper.jsprit.core.problem.vehicle.VehicleTypeImpl;
import org.junit.jupiter.api.Test;
import org.truong.gvrp_engine_api.config.EngineLimits;
import org.truong.gvrp_engine_api.distance_matrix.BlockDiagonalCostMatrix;
import org.truong.gvrp_engine_api.distance_matrix.DenseCostMatrix;
import org.truong.gvrp_engine_api.distance_matrix.DistanceMatrix;
import org.truong.gvrp_engine_api.distance_matrix.DistanceMatrixService;
import org.truong.gvrp_engine_api.distance_matrix.MatrixBasedTransportCosts;
import org.truong.gvrp_engine_api.distance_matrix.MatrixMask;
import org.truong.gvrp_engine_api.distance_matrix.OptCoordinates;
import org.truong.gvrp_engine_api.job.JobCancelledException;
import org.truong.gvrp_engine_api.job.JobRegistry;
import org.truong.gvrp_engine_api.model.Depot;
import org.truong.gvrp_engine_api.model.EngineOptimizationRequest;
import org.truong.gvrp_engine_api.model.LegPath;
import org.truong.gvrp_engine_api.model.OptimizationConfig;
import org.truong.gvrp_engine_api.model.OptimizationResult;
import org.truong.gvrp_engine_api.model.Order;
import org.truong.gvrp_engine_api.model.RouteDetail;
import org.truong.gvrp_engine_api.model.Stop;
import org.truong.gvrp_engine_api.model.Vehicle;
import org.truong.gvrp_engine_api.model.VehicleType;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

/**
 * CI-safe unit tests for {@link ClusterParallelSolver}, {@link OptimizationService} solve mode
 * routing ({@code CLUSTER_PARALLEL} vs {@code MONOLITHIC}), and parallel {@code fillLegGeometry}
 * (SCALE-50K-001 D1 & D3). No OSM file, no GraphHopper, no DB.
 */
class ClusterParallelSolverTest {

    private static final double SENTINEL_THRESHOLD = MatrixMask.PRUNED_METERS / 2.0;

    private record SyntheticProblem(
            VehicleRoutingProblem vrp,
            Map<String, Integer> clusterAssignment,
            Set<String> allJobIds) {
    }

    /**
     * Builds a synthetic multi-cluster VRP with 1 depot and {@code clusterCount} clusters,
     * {@code ordersPerCluster} orders each, using a block-diagonal cost matrix where cross-cluster
     * edges hold {@link MatrixMask#PRUNED_METERS}.
     */
    private static SyntheticProblem buildSyntheticProblem(
            int clusterCount,
            int ordersPerCluster,
            int[] vehiclesPerCluster,
            boolean addSkillMismatchOnFirstOrder) {
        int totalOrders = clusterCount * ordersPerCluster;
        int n = 1 + totalOrders; // index 0 = depot

        int[] clusterByLoc = new int[n];
        clusterByLoc[0] = MatrixMask.DEPOT;

        List<Location> locs = new ArrayList<>(n);
        double[] x = new double[n];
        double[] y = new double[n];
        x[0] = 0.0;
        y[0] = 0.0;
        locs.add(Location.Builder.newInstance().setId("depot-1").setIndex(0).build());

        Map<String, Integer> clusterAssignment = new HashMap<>();
        Set<String> allJobIds = new HashSet<>();

        int locIdx = 1;
        for (int c = 0; c < clusterCount; c++) {
            double cx = (c + 1) * 5_000.0;
            double cy = (c % 2) * 3_000.0;
            for (int k = 0; k < ordersPerCluster; k++) {
                clusterByLoc[locIdx] = c;
                x[locIdx] = cx + (k % 4) * 200.0;
                y[locIdx] = cy + (k / 4) * 200.0;
                String jobId = "order-" + locIdx;
                locs.add(Location.Builder.newInstance().setId(jobId).setIndex(locIdx).build());
                clusterAssignment.put(jobId, c);
                allJobIds.add(jobId);
                locIdx++;
            }
        }

        BlockDiagonalCostMatrix matrix = BlockDiagonalCostMatrix.allocate(clusterByLoc);
        for (int i = 0; i < n; i++) {
            for (int j : matrix.targetsFor(i)) {
                if (i == j) continue;
                double dx = x[i] - x[j];
                double dy = y[i] - y[j];
                double distMeters = Math.hypot(dx, dy);
                matrix.put(i, j, distMeters, distMeters / 10.0);
            }
        }

        VehicleRoutingTransportCosts costs = new MatrixBasedTransportCosts(matrix);
        VehicleTypeImpl vType = VehicleTypeImpl.Builder.newInstance("type-1")
                .addCapacityDimension(0, 100)
                .setCostPerDistance(5.0)
                .setCostPerTransportTime(10.0)
                .setFixedCost(1_000.0)
                .build();

        VehicleRoutingProblem.Builder vrpBuilder = VehicleRoutingProblem.Builder.newInstance();
        int vehId = 1;
        for (int c = 0; c < clusterCount; c++) {
            for (int v = 0; v < vehiclesPerCluster[c]; v++) {
                String id = "vehicle-" + vehId++;
                VehicleImpl.Builder vb = VehicleImpl.Builder.newInstance(id)
                        .setStartLocation(locs.get(0))
                        .setEndLocation(locs.get(0))
                        .setType(vType)
                        .setReturnToDepot(true)
                        .setEarliestStart(0)
                        .setLatestArrival(12 * 3600);
                if (addSkillMismatchOnFirstOrder) {
                    vb.addSkill("STANDARD");
                }
                vrpBuilder.addVehicle(vb.build());
                clusterAssignment.put(id, c);
            }
        }

        for (int idx = 1; idx < n; idx++) {
            String jobId = "order-" + idx;
            Service.Builder<?> sb = Service.Builder.newInstance(jobId)
                    .setName("ORD-" + idx)
                    .setLocation(locs.get(idx))
                    .addSizeDimension(0, 10)
                    .setServiceTime(60.0);
            if (addSkillMismatchOnFirstOrder && idx == 1) {
                sb.addRequiredSkill("SPECIAL_ONLY");
            }
            vrpBuilder.addJob(sb.build());
        }

        vrpBuilder.setRoutingCost(costs);
        vrpBuilder.setFleetSize(VehicleRoutingProblem.FleetSize.FINITE);
        return new SyntheticProblem(vrpBuilder.build(), clusterAssignment, allJobIds);
    }

    @Test
    void mergedSolutionAccountsForEveryJobOnceAndNeverMixesClusters() {
        SyntheticProblem prob = buildSyntheticProblem(4, 6, new int[]{2, 2, 2, 2}, false);
        ClusterParallelSolver solver = new ClusterParallelSolver(3);
        JobRegistry registry = new JobRegistry();
        JobRegistry.JobHandle handle = registry.register(101L);
        SolverDeadline deadline = new SolverDeadline(
                handle::isCancelRequested, Instant.now(), Duration.ofMinutes(5), Clock.systemUTC());

        try {
            VehicleRoutingProblemSolution solution = solver.solve(
                    prob.vrp, prob.clusterAssignment, Map.of(), SENTINEL_THRESHOLD,
                    50, 7L, deadline, handle, 101L, 300);

            assertEveryJobExactlyOnce(solution, prob.allJobIds);
            assertNoRouteMixesClusters(solution, prob.clusterAssignment);
            assertEquals(0, solution.getUnassignedJobs().size(), "all jobs should be served");
            assertTrue(solution.getRoutes().size() >= 4, "each of 4 clusters needs at least 1 route");

            // Aggregated progress snapshot check (D1.6): maxIterations = C * maxIter = 4 * 50 = 200
            JobRegistry.ProgressSnapshot snap = handle.snapshot();
            assertNotNull(snap);
            assertEquals(200, snap.maxIterations());
            assertEquals(200, snap.iteration());
        } finally {
            solver.shutdownPool();
        }
    }

    /**
     * SCALE-50K-001 D5, packing case: two vehicles of capacity 100, orders of size 60, 60, 40, 40.
     * Serving all four needs the pairing 60+40 / 60+40, which sends one vehicle to the far order.
     * Pairing the two 40s instead leaves the far 60 unassigned and saves about 6 km (about 300k cost
     * units), more than jsprit 1.8's default penalty of 18 x max job distance in metres (about 54k).
     */
    @Test
    void doesNotTradeAnUnservedOrderForShorterRoutesWhenPackingIsTight() {
        double[][] xy = {{0, 0}, {1_000, 0}, {1_000, 100}, {1_000, 200}, {4_000, 0}};
        int[] size = {0, 40, 40, 60, 60};
        int n = xy.length;
        int[] clusterByLoc = new int[n];
        clusterByLoc[0] = MatrixMask.DEPOT;
        List<Location> locs = new ArrayList<>();
        locs.add(Location.Builder.newInstance().setId("depot-1").setIndex(0).build());
        Map<String, Integer> clusterAssignment = new HashMap<>();
        Set<String> jobIds = new HashSet<>();
        for (int i = 1; i < n; i++) {
            locs.add(Location.Builder.newInstance().setId("order-" + i).setIndex(i).build());
            clusterAssignment.put("order-" + i, 0);
            jobIds.add("order-" + i);
        }
        BlockDiagonalCostMatrix matrix = BlockDiagonalCostMatrix.allocate(clusterByLoc);
        for (int i = 0; i < n; i++) {
            for (int j : matrix.targetsFor(i)) {
                if (i == j) continue;
                double d = Math.hypot(xy[i][0] - xy[j][0], xy[i][1] - xy[j][1]);
                matrix.put(i, j, d, d / 10.0);
            }
        }
        VehicleTypeImpl type = VehicleTypeImpl.Builder.newInstance("type-pack")
                .addCapacityDimension(0, 100)
                .setCostPerDistance(50.0)
                .setCostPerTransportTime(10.0)
                .setFixedCost(1_000.0)
                .build();
        VehicleRoutingProblem.Builder b = VehicleRoutingProblem.Builder.newInstance();
        for (int v = 1; v <= 2; v++) {
            b.addVehicle(VehicleImpl.Builder.newInstance("vehicle-" + v)
                    .setStartLocation(locs.get(0)).setEndLocation(locs.get(0))
                    .setType(type).setReturnToDepot(true)
                    .setEarliestStart(0).setLatestArrival(12 * 3600).build());
            clusterAssignment.put("vehicle-" + v, 0);
        }
        for (int i = 1; i < n; i++) {
            b.addJob(Service.Builder.newInstance("order-" + i).setLocation(locs.get(i))
                    .addSizeDimension(0, size[i]).setServiceTime(60.0).build());
        }
        b.setRoutingCost(new MatrixBasedTransportCosts(matrix));
        b.setFleetSize(VehicleRoutingProblem.FleetSize.FINITE);
        VehicleRoutingProblem vrp = b.build();

        ClusterParallelSolver solver = new ClusterParallelSolver(1);
        JobRegistry.JobHandle handle = new JobRegistry().register(112L);
        SolverDeadline deadline = new SolverDeadline(
                handle::isCancelRequested, Instant.now(), Duration.ofMinutes(5), Clock.systemUTC());
        try {
            VehicleRoutingProblemSolution solution = solver.solve(
                    vrp, clusterAssignment, Map.of(), SENTINEL_THRESHOLD,
                    300, 3L, deadline, handle, 112L, 300);
            assertEveryJobExactlyOnce(solution, jobIds);
            assertEquals(0, solution.getUnassignedJobs().size(),
                    "the far order fits with a 40 and must be served");
        } finally {
            solver.shutdownPool();
        }
    }

    @Test
    void unitConsistentPenaltyExceedsCostOfADedicatedRoute() {
        SyntheticProblem prob = buildSyntheticProblem(1, 3, new int[]{1}, false);
        var objective = ClusterParallelSolver.unitConsistentObjective(prob.vrp, SENTINEL_THRESHOLD);
        Job anyJob = prob.vrp.getJobs().values().iterator().next();

        VehicleRoutingProblemSolution allUnassigned = new VehicleRoutingProblemSolution(
                List.of(), new ArrayList<>(prob.vrp.getJobs().values()), 0.0);
        com.graphhopper.jsprit.core.problem.vehicle.Vehicle vehicle = prob.vrp.getVehicles().iterator().next();
        VehicleRoute dedicated = VehicleRoute.Builder.newInstance(vehicle)
                .setJobActivityFactory(prob.vrp.getJobActivityFactory())
                .addService((Service) anyJob)
                .build();
        List<Job> rest = new ArrayList<>(prob.vrp.getJobs().values());
        rest.remove(anyJob);
        VehicleRoutingProblemSolution oneServed = new VehicleRoutingProblemSolution(
                List.of(dedicated), rest, 0.0);

        assertTrue(objective.getCosts(oneServed) < objective.getCosts(allUnassigned),
                "serving one order with its own vehicle must cost less than leaving it unassigned");
    }

    @Test
    void clusterWithOrdersButNoVehicleMakesThoseOrdersUnassigned() {
        // Cluster 1 has 5 orders and 0 vehicles; clusters 0 and 2 have 2 vehicles each
        SyntheticProblem prob = buildSyntheticProblem(3, 5, new int[]{2, 0, 2}, false);
        ClusterParallelSolver solver = new ClusterParallelSolver(3);
        SolverDeadline deadline = new SolverDeadline(
                () -> false, Instant.now(), Duration.ofMinutes(5), Clock.systemUTC());

        try {
            VehicleRoutingProblemSolution solution = solver.solve(
                    prob.vrp, prob.clusterAssignment, Map.of(), SENTINEL_THRESHOLD,
                    40, 11L, deadline, null, 102L, 300);

            assertEveryJobExactlyOnce(solution, prob.allJobIds);
            assertNoRouteMixesClusters(solution, prob.clusterAssignment);

            Set<String> unassignedIds = new HashSet<>();
            for (Job j : solution.getUnassignedJobs()) {
                unassignedIds.add(j.getId());
            }
            // Orders 6..10 belong to cluster 1 (0-based: cluster 0 = 1..5, cluster 1 = 6..10, cluster 2 = 11..15)
            Set<String> expectedUnassigned = Set.of("order-6", "order-7", "order-8", "order-9", "order-10");
            assertEquals(expectedUnassigned, unassignedIds);
        } finally {
            solver.shutdownPool();
        }
    }

    @Test
    void preservesVehicleSkillsAcrossClusterCopy() {
        // order-1 requires SPECIAL_ONLY while all vehicles only have STANDARD
        SyntheticProblem prob = buildSyntheticProblem(2, 4, new int[]{2, 2}, true);
        ClusterParallelSolver solver = new ClusterParallelSolver(2);
        SolverDeadline deadline = new SolverDeadline(
                () -> false, Instant.now(), Duration.ofMinutes(5), Clock.systemUTC());

        try {
            VehicleRoutingProblemSolution solution = solver.solve(
                    prob.vrp, prob.clusterAssignment, Map.of(), SENTINEL_THRESHOLD,
                    30, 5L, deadline, null, 103L, 300);

            assertEveryJobExactlyOnce(solution, prob.allJobIds);
            assertEquals(1, solution.getUnassignedJobs().size());
            assertEquals("order-1", solution.getUnassignedJobs().iterator().next().getId());
        } finally {
            solver.shutdownPool();
        }
    }

    @Test
    void cancellationThrowsJobCancelledException() {
        SyntheticProblem prob = buildSyntheticProblem(3, 6, new int[]{2, 2, 2}, false);
        ClusterParallelSolver solver = new ClusterParallelSolver(2);
        JobRegistry registry = new JobRegistry();
        JobRegistry.JobHandle handle = registry.register(104L);
        registry.requestCancel(104L);

        SolverDeadline deadline = new SolverDeadline(
                handle::isCancelRequested, Instant.now(), Duration.ofMinutes(5), Clock.systemUTC());

        try {
            assertThrows(JobCancelledException.class, () -> solver.solve(
                    prob.vrp, prob.clusterAssignment, Map.of(), SENTINEL_THRESHOLD,
                    100, 1L, deadline, handle, 104L, 300));
        } finally {
            solver.shutdownPool();
        }
    }

    @Test
    void preExpiredDeadlineReturnsQuicklyWithValidMergedSolution() {
        SyntheticProblem prob = buildSyntheticProblem(4, 10, new int[]{2, 2, 2, 2}, false);
        ClusterParallelSolver solver = new ClusterParallelSolver(2);
        Instant past = Instant.parse("2020-01-01T00:00:00Z");
        Clock fixedNow = Clock.fixed(Instant.parse("2026-12-20T00:00:00Z"), ZoneOffset.UTC);
        SolverDeadline expiredDeadline = new SolverDeadline(
                () -> false, past, Duration.ofSeconds(1), fixedNow);

        try {
            long t0 = System.nanoTime();
            VehicleRoutingProblemSolution solution = solver.solve(
                    prob.vrp, prob.clusterAssignment, Map.of(), SENTINEL_THRESHOLD,
                    2000, 42L, expiredDeadline, null, 105L, 300);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

            assertTrue(expiredDeadline.deadlineHit(), "deadline must record hit");
            assertTrue(elapsedMs < 5_000L, "pre-expired deadline should return quickly, took " + elapsedMs + " ms");
            assertEveryJobExactlyOnce(solution, prob.allJobIds);
            assertNoRouteMixesClusters(solution, prob.clusterAssignment);
        } finally {
            solver.shutdownPool();
        }
    }

    @Test
    void fixedSeedProducesReproducibleMergedSolutionAcrossRuns() {
        SyntheticProblem prob = buildSyntheticProblem(4, 8, new int[]{2, 2, 2, 2}, false);
        ClusterParallelSolver solver = new ClusterParallelSolver(4);
        SolverDeadline deadline = new SolverDeadline(
                () -> false, Instant.now(), Duration.ofMinutes(5), Clock.systemUTC());

        try {
            VehicleRoutingProblemSolution run1 = solver.solve(
                    prob.vrp, prob.clusterAssignment, Map.of(), SENTINEL_THRESHOLD,
                    80, 12345L, deadline, null, 106L, 300);
            VehicleRoutingProblemSolution run2 = solver.solve(
                    prob.vrp, prob.clusterAssignment, Map.of(), SENTINEL_THRESHOLD,
                    80, 12345L, deadline, null, 106L, 300);

            assertEquals(run1.getCost(), run2.getCost(), 1e-9);
            assertEquals(routeSignature(run1), routeSignature(run2));
            assertEquals(
                    run1.getUnassignedJobs().stream().map(Job::getId).toList(),
                    run2.getUnassignedJobs().stream().map(Job::getId).toList());
        } finally {
            solver.shutdownPool();
        }
    }

    @Test
    void monolithicModeCallsOldPathAndDoesNotInvokeClusterParallelSolver() {
        DistanceMatrixService dms = mock(DistanceMatrixService.class);
        when(dms.createDistanceMatrix(anyList(), any(), any())).thenAnswer(invocation -> {
            List<OptCoordinates> coords = invocation.getArgument(0);
            MatrixMask mask = invocation.getArgument(1);
            int n = coords.size();
            BlockDiagonalCostMatrix m = BlockDiagonalCostMatrix.allocate(mask.clusterByLoc());
            for (int i = 0; i < n; i++) {
                for (int j : m.targetsFor(i)) {
                    if (i == j) continue;
                    double dLat = (coords.get(i).latDouble() - coords.get(j).latDouble()) * 111_320.0;
                    double dLon = (coords.get(i).lonDouble() - coords.get(j).lonDouble()) * 111_320.0;
                    double d = Math.hypot(dLat, dLon);
                    m.put(i, j, d, d / 10.0);
                }
            }
            return new DistanceMatrix(coords, m);
        });

        ClusterParallelSolver spySolver = spy(new ClusterParallelSolver(2));
        JobRegistry registry = new JobRegistry();
        OptimizationService monolithicService = new OptimizationService(
                dms, null, registry, null, EngineLimits.defaults(), spySolver, "MONOLITHIC");

        EngineOptimizationRequest req = buildClusteredRequest(1000, 14, 2);
        JobRegistry.JobHandle handle = registry.register(201L);

        try {
            OptimizationResult res = monolithicService.optimize(req, handle);
            assertNotNull(res);
            assertEquals(ClusterParallelSolver.SolveMode.MONOLITHIC, monolithicService.solveMode());
            assertTrue(monolithicService.lastRunDiagnostics().clusterCount() > 1,
                    "test fixture must produce multiple clusters so mode switch is exercised");
            verify(spySolver, never()).solve(any(), any(), any(), anyDouble(), anyInt(), any(), any(), any(), any(), any());
            assertEquals(1000, res.getTotalOrdersServed() + res.getTotalOrdersUnassigned());
        } finally {
            spySolver.shutdownPool();
        }
    }

    @Test
    void clusterParallelModeInvokesClusterParallelSolverWhenMultipleClusters() {
        DistanceMatrixService dms = mock(DistanceMatrixService.class);
        when(dms.createDistanceMatrix(anyList(), any(), any())).thenAnswer(invocation -> {
            List<OptCoordinates> coords = invocation.getArgument(0);
            MatrixMask mask = invocation.getArgument(1);
            int n = coords.size();
            BlockDiagonalCostMatrix m = BlockDiagonalCostMatrix.allocate(mask.clusterByLoc());
            for (int i = 0; i < n; i++) {
                for (int j : m.targetsFor(i)) {
                    if (i == j) continue;
                    double dLat = (coords.get(i).latDouble() - coords.get(j).latDouble()) * 111_320.0;
                    double dLon = (coords.get(i).lonDouble() - coords.get(j).lonDouble()) * 111_320.0;
                    double d = Math.hypot(dLat, dLon);
                    m.put(i, j, d, d / 10.0);
                }
            }
            return new DistanceMatrix(coords, m);
        });

        ClusterParallelSolver spySolver = spy(new ClusterParallelSolver(2));
        JobRegistry registry = new JobRegistry();
        OptimizationService parallelService = new OptimizationService(
                dms, null, registry, null, EngineLimits.defaults(), spySolver, "CLUSTER_PARALLEL");

        EngineOptimizationRequest req = buildClusteredRequest(1000, 14, 2);
        JobRegistry.JobHandle handle = registry.register(202L);

        try {
            OptimizationResult res = parallelService.optimize(req, handle);
            assertNotNull(res);
            assertEquals(ClusterParallelSolver.SolveMode.CLUSTER_PARALLEL, parallelService.solveMode());
            assertTrue(parallelService.lastRunDiagnostics().clusterCount() > 1,
                    "test fixture must produce multiple clusters");
            verify(spySolver, times(1)).solve(any(), any(), any(), anyDouble(), anyInt(), any(), any(), any(), any(), any());
            assertEquals(1000, res.getTotalOrdersServed() + res.getTotalOrdersUnassigned());
        } finally {
            spySolver.shutdownPool();
        }
    }

    @Test
    void failedClusterSolvePropagatesExceptionAndDoesNotSwallow() {
        SyntheticProblem prob = buildSyntheticProblem(2, 4, new int[]{1, 1}, false);
        // Remove cluster assignment for one job to provoke a clear failure
        Map<String, Integer> brokenAssignment = new HashMap<>(prob.clusterAssignment);
        brokenAssignment.remove("order-1");
        ClusterParallelSolver solver = new ClusterParallelSolver(2);
        SolverDeadline deadline = new SolverDeadline(
                () -> false, Instant.now(), Duration.ofMinutes(5), Clock.systemUTC());

        try {
            assertThrows(IllegalArgumentException.class, () -> solver.solve(
                    prob.vrp, brokenAssignment, Map.of(), SENTINEL_THRESHOLD,
                    20, 1L, deadline, null, 107L, 300));
        } finally {
            solver.shutdownPool();
        }
    }

    @Test
    void parallelFillLegGeometryMatchesSequentialOutputAndUsesDedicatedPool() {
        Set<String> workerThreads = ConcurrentHashMap.newKeySet();
        LegGeometryService legService = new LegGeometryService((from, to, locale) -> {
            workerThreads.add(Thread.currentThread().getName());
            String poly = String.format("p:%.3f,%.3f->%.3f,%.3f",
                    from.latDouble(), from.lonDouble(), to.latDouble(), to.lonDouble());
            return new LegPath(poly, 100.0, 10L, List.of());
        });

        List<RouteDetail> sequentialRoutes = buildSampleRoutes(8);
        List<RouteDetail> parallelRoutes = buildSampleRoutes(8);

        // Sequential baseline (clusterParallelSolver == null)
        OptimizationService seqService = new OptimizationService(
                null, null, new JobRegistry(), legService, EngineLimits.defaults());
        seqService.fillLegGeometry(sequentialRoutes);

        // Parallel on dedicated pool (4 workers)
        workerThreads.clear();
        ClusterParallelSolver poolSolver = new ClusterParallelSolver(4);
        try {
            OptimizationService parService = new OptimizationService(
                    null, null, new JobRegistry(), legService, EngineLimits.defaults(),
                    poolSolver, "CLUSTER_PARALLEL");
            parService.fillLegGeometry(parallelRoutes);

            assertEquals(sequentialRoutes.size(), parallelRoutes.size());
            for (int r = 0; r < sequentialRoutes.size(); r++) {
                List<Stop> seqStops = sequentialRoutes.get(r).getStops();
                List<Stop> parStops = parallelRoutes.get(r).getStops();
                assertEquals(seqStops.size(), parStops.size());
                for (int s = 0; s < seqStops.size(); s++) {
                    assertEquals(seqStops.get(s).getGeometryToNext(), parStops.get(s).getGeometryToNext());
                }
            }
            assertTrue(workerThreads.stream().allMatch(t -> t.startsWith("gvrp-cluster-solver-")),
                    "expected dedicated pool threads, got: " + workerThreads);
        } finally {
            poolSolver.shutdownPool();
        }
    }

    @Test
    void rejectsInvalidSolveModeAndNegativeParallelism() {
        assertThrows(IllegalArgumentException.class, () -> ClusterParallelSolver.SolveMode.parse("BOGUS"));
        assertThrows(IllegalArgumentException.class, () -> new ClusterParallelSolver(-1));
        assertEquals(ClusterParallelSolver.SolveMode.CLUSTER_PARALLEL, ClusterParallelSolver.SolveMode.parse(null));
        assertEquals(ClusterParallelSolver.SolveMode.CLUSTER_PARALLEL, ClusterParallelSolver.SolveMode.parse("  "));
        assertEquals(ClusterParallelSolver.SolveMode.MONOLITHIC, ClusterParallelSolver.SolveMode.parse("monolithic"));
    }

    @Test
    void configured50kOrderCeilingAccepts50000AndRefuses50001() {
        OptimizationService mockService = mock(OptimizationService.class);
        EngineLimits limits50k = new EngineLimits(20_000, 16, 50_000, 5_000, 500, 500, 7_200L);
        var controller = new org.truong.gvrp_engine_api.controller.OptimizationController(
                mockService, new JobRegistry(), null, null, null, null, limits50k);

        EngineOptimizationRequest req50k = buildMinimalOrderRequest(50_000);
        assertEquals(202, controller.optimize(req50k).getStatusCode().value());

        EngineOptimizationRequest req50kPlus1 = buildMinimalOrderRequest(50_001);
        var ex = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> controller.optimize(req50kPlus1));
        assertEquals(413, ex.getStatusCode().value());
    }

    private static EngineOptimizationRequest buildMinimalOrderRequest(int orderCount) {
        Depot depot = new Depot(1L, "D1", "addr", 21.0, 105.8);
        VehicleType type = new VehicleType();
        type.setId(1L);
        Vehicle v = new Vehicle();
        v.setId(1L);
        v.setVehicleTypeId(1L);
        List<Order> orders = new ArrayList<>(orderCount);
        for (int i = 1; i <= orderCount; i++) {
            Order o = new Order();
            o.setId((long) i);
            o.setLatitude(21.0);
            o.setLongitude(105.8);
            orders.add(o);
        }
        return new EngineOptimizationRequest(1L, List.of(depot), orders, List.of(type), List.of(v), null);
    }

    // ==================== ASSERTION & FIXTURE HELPERS ====================

    private static void assertEveryJobExactlyOnce(VehicleRoutingProblemSolution solution, Set<String> expectedJobIds) {
        Map<String, Integer> counts = new HashMap<>();
        for (VehicleRoute route : solution.getRoutes()) {
            for (TourActivity act : route.getActivities()) {
                if (act instanceof TourActivity.JobActivity ja) {
                    counts.merge(ja.getJob().getId(), 1, Integer::sum);
                }
            }
        }
        for (Job unassigned : solution.getUnassignedJobs()) {
            counts.merge(unassigned.getId(), 1, Integer::sum);
        }
        assertEquals(expectedJobIds, counts.keySet(), "exact set of jobs must match");
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            assertEquals(1, e.getValue(), "job " + e.getKey() + " appeared " + e.getValue() + " times");
        }
    }

    private static void assertNoRouteMixesClusters(
            VehicleRoutingProblemSolution solution,
            Map<String, Integer> clusterAssignment) {
        for (VehicleRoute route : solution.getRoutes()) {
            Integer vehicleCluster = clusterAssignment.get(route.getVehicle().getId());
            assertNotNull(vehicleCluster, "vehicle missing cluster: " + route.getVehicle().getId());
            for (TourActivity act : route.getActivities()) {
                if (act instanceof TourActivity.JobActivity ja) {
                    Integer jobCluster = clusterAssignment.get(ja.getJob().getId());
                    assertEquals(vehicleCluster, jobCluster,
                            "route for " + route.getVehicle().getId() + " (cluster " + vehicleCluster
                                    + ") served " + ja.getJob().getId() + " (cluster " + jobCluster + ")");
                }
            }
        }
    }

    private static List<String> routeSignature(VehicleRoutingProblemSolution solution) {
        List<String> sig = new ArrayList<>();
        for (VehicleRoute route : solution.getRoutes()) {
            StringBuilder sb = new StringBuilder(route.getVehicle().getId()).append(':');
            for (TourActivity act : route.getActivities()) {
                if (act instanceof TourActivity.JobActivity ja) {
                    sb.append(ja.getJob().getId()).append(',');
                }
            }
            sig.add(sb.toString());
        }
        return sig;
    }

    private static List<RouteDetail> buildSampleRoutes(int routeCount) {
        List<RouteDetail> routes = new ArrayList<>(routeCount);
        for (int r = 0; r < routeCount; r++) {
            List<Stop> stops = new ArrayList<>();
            for (int s = 0; s < 4; s++) {
                Stop stop = new Stop();
                stop.setSequenceNumber(s);
                stop.setLatitude(21.0 + r * 0.01 + s * 0.001);
                stop.setLongitude(105.8 + r * 0.01 + s * 0.001);
                stops.add(stop);
            }
            RouteDetail detail = new RouteDetail();
            detail.setVehicleId((long) (r + 1));
            detail.setStops(stops);
            routes.add(detail);
        }
        return routes;
    }

    private static EngineOptimizationRequest buildClusteredRequest(int orderCount, int vehicleCount, int maxIterations) {
        Depot depot = new Depot(1L, "D1", "addr", 21.0, 105.8);
        VehicleType type = new VehicleType();
        type.setId(1L);
        type.setTypeName("VAN");
        type.setCapacity(100);
        type.setFixedCost(100_000.0);
        type.setCostPerKm(5_000.0);
        type.setCostPerHour(50_000.0);
        type.setMaxDuration(12.0);
        type.setEmissionFactor(200.0);

        List<Vehicle> vehicles = new ArrayList<>(vehicleCount);
        for (int v = 1; v <= vehicleCount; v++) {
            Vehicle veh = new Vehicle();
            veh.setId((long) v);
            veh.setVehicleLicensePlate("V" + v);
            veh.setVehicleTypeId(1L);
            veh.setStartDepotId(1L);
            veh.setEndDepotId(1L);
            vehicles.add(veh);
        }

        List<Order> orders = new ArrayList<>(orderCount);
        for (int o = 1; o <= orderCount; o++) {
            Order ord = new Order();
            ord.setId((long) o);
            ord.setOrderCode("ORD-" + o);
            ord.setLatitude(20.9 + (o % 50) * 0.004);
            ord.setLongitude(105.7 + (o / 50) * 0.004);
            ord.setDemand(1.0);
            ord.setServiceTime(1);
            orders.add(ord);
        }

        OptimizationConfig cfg = new OptimizationConfig();
        cfg.setCostWeight(0.7);
        cfg.setCo2Weight(0.3);
        cfg.setMaxIterations(maxIterations);
        cfg.setNumThreads(1);
        cfg.setSeed(1L);

        return new EngineOptimizationRequest(99L, List.of(depot), orders, List.of(type), vehicles, cfg);
    }
}
