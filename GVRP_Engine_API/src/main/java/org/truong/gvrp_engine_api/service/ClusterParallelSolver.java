package org.truong.gvrp_engine_api.service;

import com.graphhopper.jsprit.core.algorithm.VehicleRoutingAlgorithm;
import com.graphhopper.jsprit.core.algorithm.box.Jsprit;
import com.graphhopper.jsprit.core.algorithm.listener.IterationStartsListener;
import com.graphhopper.jsprit.core.algorithm.state.StateManager;
import com.graphhopper.jsprit.core.problem.Location;
import com.graphhopper.jsprit.core.problem.VehicleRoutingProblem;
import com.graphhopper.jsprit.core.problem.constraint.ConstraintManager;
import com.graphhopper.jsprit.core.problem.cost.VehicleRoutingTransportCosts;
import com.graphhopper.jsprit.core.problem.job.Job;
import com.graphhopper.jsprit.core.problem.job.Service;
import com.graphhopper.jsprit.core.problem.solution.SolutionCostCalculator;
import com.graphhopper.jsprit.core.problem.solution.VehicleRoutingProblemSolution;
import com.graphhopper.jsprit.core.problem.solution.route.VehicleRoute;
import com.graphhopper.jsprit.core.problem.solution.route.activity.BreakActivity;
import com.graphhopper.jsprit.core.problem.solution.route.activity.TourActivity;
import com.graphhopper.jsprit.core.problem.vehicle.Vehicle;
import com.graphhopper.jsprit.core.problem.vehicle.VehicleImpl;
import com.graphhopper.jsprit.core.util.Solutions;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.truong.gvrp_engine_api.job.JobCancelledException;
import org.truong.gvrp_engine_api.job.JobRegistry;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Solves a cluster-partitioned VRP by decomposing it into one independent single-threaded
 * jsprit problem per cluster on a dedicated bounded worker pool, then merging the per-cluster
 * routes and unassigned jobs into one {@link VehicleRoutingProblemSolution} (SCALE-50K-001 D1).
 *
 * <p>Also exposes {@link #runAll(List)} so post-processing tasks such as parallel leg-geometry
 * generation (D3) can execute on the same bounded pool instead of {@code ForkJoinPool.commonPool()}.
 */
@Slf4j
@Component
public class ClusterParallelSolver {

    public enum SolveMode {
        CLUSTER_PARALLEL,
        MONOLITHIC;

        public static SolveMode parse(String value) {
            if (value == null || value.isBlank()) {
                return CLUSTER_PARALLEL;
            }
            try {
                return SolveMode.valueOf(value.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException(
                        "Unsupported gvrp.solve.mode='" + value
                                + "'. Expected CLUSTER_PARALLEL or MONOLITHIC.", ex);
            }
        }
    }

    private static final long SNAPSHOT_THROTTLE_NANOS = 50_000_000L; // 50 ms

    private final int parallelism;
    private final ExecutorService pool;

    public ClusterParallelSolver() {
        this(0);
    }

    @Autowired
    public ClusterParallelSolver(
            @Value("${gvrp.solve.cluster-parallelism:0}") int configuredParallelism) {
        if (configuredParallelism < 0) {
            throw new IllegalArgumentException(
                    "gvrp.solve.cluster-parallelism must be >= 0, got " + configuredParallelism);
        }
        this.parallelism = configuredParallelism > 0
                ? configuredParallelism
                : Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
        this.pool = Executors.newFixedThreadPool(this.parallelism, namedDaemonFactory("gvrp-cluster-solver-"));
        log.info("[Solver] Initialized dedicated cluster solver pool: parallelism={}", this.parallelism);
    }

    public int parallelism() {
        return parallelism;
    }

    @PreDestroy
    public void shutdownPool() {
        pool.shutdown();
        log.info("[Solver] Shut down dedicated cluster solver pool");
    }

    /**
     * Executes independent tasks on the dedicated bounded pool and waits for all to complete.
     * Used by parallel leg-geometry filling (D3). Propagates the first failure without swallowing it.
     */
    public void runAll(List<Runnable> tasks) {
        if (tasks == null || tasks.isEmpty()) {
            return;
        }
        if (tasks.size() == 1 || parallelism == 1) {
            for (Runnable task : tasks) {
                task.run();
            }
            return;
        }
        List<Future<?>> futures = new ArrayList<>(tasks.size());
        for (Runnable task : tasks) {
            futures.add(pool.submit(task));
        }
        for (int i = 0; i < futures.size(); i++) {
            try {
                futures.get(i).get();
            } catch (ExecutionException e) {
                cancelRemaining(futures, i + 1);
                throw unwrapFailure(e.getCause(), "Parallel task failed");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cancelRemaining(futures, i + 1);
                throw new IllegalStateException("Interrupted while running parallel tasks", e);
            }
        }
    }

    /**
     * Solves {@code globalVrp} decomposed by {@code clusterAssignment} (D1 items 1-6).
     *
     * <p>Copies each cluster's vehicles and jobs before building per-cluster {@link VehicleRoutingProblem}
     * instances so {@code globalVrp}'s internal jsprit indices remain untouched for downstream diagnostics
     * or repeated calls.
     */
    public VehicleRoutingProblemSolution solve(
            VehicleRoutingProblem globalVrp,
            Map<String, Integer> clusterAssignment,
            Map<String, Double> vehicleMaxDistances,
            double sentinelDistanceThreshold,
            int maxIterations,
            Long baseSeed,
            SolverDeadline deadline,
            JobRegistry.JobHandle handle,
            Long jobId,
            Integer advisoryTimeoutSeconds) {

        Objects.requireNonNull(globalVrp, "globalVrp must not be null");
        Objects.requireNonNull(clusterAssignment, "clusterAssignment must not be null");
        Objects.requireNonNull(deadline, "deadline must not be null");
        if (maxIterations < 1) {
            throw new IllegalArgumentException("maxIterations must be >= 1, got " + maxIterations);
        }

        checkNotCancelled(handle, deadline, "Job cancelled before cluster-parallel solve");

        // 1. Partition jobs and vehicles by cluster id in deterministic ID order
        TreeMap<Integer, List<Job>> jobsByCluster = new TreeMap<>();
        List<Job> sortedJobs = new ArrayList<>(globalVrp.getJobs().values());
        sortedJobs.sort(Comparator.comparing(Job::getId));
        for (Job job : sortedJobs) {
            Integer clusterId = clusterAssignment.get(job.getId());
            if (clusterId == null) {
                throw new IllegalArgumentException("Job missing cluster assignment: " + job.getId());
            }
            jobsByCluster.computeIfAbsent(clusterId, k -> new ArrayList<>()).add(job);
        }

        TreeMap<Integer, List<Vehicle>> vehiclesByCluster = new TreeMap<>();
        List<Vehicle> sortedVehicles = new ArrayList<>(globalVrp.getVehicles());
        sortedVehicles.sort(Comparator.comparing(Vehicle::getId));
        for (Vehicle vehicle : sortedVehicles) {
            Integer clusterId = clusterAssignment.get(vehicle.getId());
            if (clusterId == null) {
                throw new IllegalArgumentException("Vehicle missing cluster assignment: " + vehicle.getId());
            }
            vehiclesByCluster.computeIfAbsent(clusterId, k -> new ArrayList<>()).add(vehicle);
        }

        List<Integer> clusterIds = new ArrayList<>(jobsByCluster.keySet());
        int numClusters = clusterIds.size();
        if (numClusters == 0) {
            return new VehicleRoutingProblemSolution(Collections.emptyList(), Collections.emptyList(), 0.0);
        }

        Map<String, Double> safeMaxDist = vehicleMaxDistances != null ? vehicleMaxDistances : Map.of();

        log.info("=== Cluster-Parallel Solve Configured ===");
        log.info("Job #{} | Clusters: {} | Jobs: {} | Vehicles: {} | Parallelism: {} | MaxIterations/cluster: {} | Seed: {}",
                jobId, numClusters, sortedJobs.size(), sortedVehicles.size(),
                parallelism, maxIterations, baseSeed != null ? baseSeed : "random");
        log.info("Runtime cap deadline: {} | Request timeout {}s is advisory, not enforced",
                deadline.deadline(), advisoryTimeoutSeconds);

        ProgressAggregator progress = new ProgressAggregator(
                numClusters, maxIterations, handle, System.currentTimeMillis());

        VehicleRoutingProblemSolution[] clusterResults = new VehicleRoutingProblemSolution[numClusters];
        CompletionService<IndexedResult> completionService = new ExecutorCompletionService<>(pool);
        List<Future<IndexedResult>> futures = new ArrayList<>(numClusters);
        int submitted = 0;

        for (int slot = 0; slot < numClusters; slot++) {
            int clusterId = clusterIds.get(slot);
            List<Job> clusterJobs = jobsByCluster.get(clusterId);
            List<Vehicle> clusterVehicles = vehiclesByCluster.getOrDefault(clusterId, List.of());

            if (clusterVehicles.isEmpty()) {
                // D1.2: cluster with orders but no vehicle -> all orders unassigned without solving
                clusterResults[slot] = new VehicleRoutingProblemSolution(
                        Collections.emptyList(), new ArrayList<>(clusterJobs), 0.0);
                progress.record(slot, maxIterations, 0.0, 0, clusterJobs.size(), false);
                continue;
            }

            final int taskSlot = slot;
            final int taskClusterId = clusterId;
            futures.add(completionService.submit(() -> new IndexedResult(
                    taskSlot,
                    solveSingleCluster(
                            taskSlot,
                            taskClusterId,
                            clusterJobs,
                            clusterVehicles,
                            globalVrp,
                            clusterAssignment,
                            safeMaxDist,
                            sentinelDistanceThreshold,
                            maxIterations,
                            baseSeed,
                            deadline,
                            handle,
                            progress))));
            submitted++;
        }

        progress.publishIfAllowed(true);

        for (int completed = 0; completed < submitted; completed++) {
            try {
                IndexedResult res = completionService.take().get();
                clusterResults[res.slot] = res.solution;
            } catch (ExecutionException e) {
                cancelRemaining(futures, 0);
                Throwable cause = e.getCause();
                if (isCancelled(handle, deadline) || cause instanceof JobCancelledException) {
                    if (cause instanceof JobCancelledException jce) {
                        throw jce;
                    }
                    throw new JobCancelledException("Job cancelled during cluster-parallel solve");
                }
                throw unwrapFailure(cause, "Cluster solve failed for job #" + jobId);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cancelRemaining(futures, 0);
                checkNotCancelled(handle, deadline, "Job cancelled during cluster-parallel solve");
                throw new IllegalStateException("Interrupted while waiting for cluster solves", e);
            }
        }

        checkNotCancelled(handle, deadline, "Job cancelled during cluster-parallel solve");

        if (deadline.deadlineHit()) {
            log.warn("Job #{} reached the runtime cap before completing {} clusters x {} iterations; "
                    + "returning the merged best solutions found so far", jobId, numClusters, maxIterations);
        }

        progress.publishIfAllowed(true);

        // 5. Merge in deterministic ascending clusterId order
        List<VehicleRoute> mergedRoutes = new ArrayList<>();
        List<Job> mergedUnassigned = new ArrayList<>();
        double mergedCost = 0.0;
        for (int slot = 0; slot < numClusters; slot++) {
            VehicleRoutingProblemSolution s = clusterResults[slot];
            mergedRoutes.addAll(s.getRoutes());
            mergedUnassigned.addAll(s.getUnassignedJobs());
            mergedCost += s.getCost();
        }

        return new VehicleRoutingProblemSolution(mergedRoutes, mergedUnassigned, mergedCost);
    }

    private VehicleRoutingProblemSolution solveSingleCluster(
            int slot,
            int clusterId,
            List<Job> clusterJobs,
            List<Vehicle> clusterVehicles,
            VehicleRoutingProblem globalVrp,
            Map<String, Integer> clusterAssignment,
            Map<String, Double> vehicleMaxDistances,
            double sentinelDistanceThreshold,
            int maxIterations,
            Long baseSeed,
            SolverDeadline deadline,
            JobRegistry.JobHandle handle,
            ProgressAggregator progress) {

        checkNotCancelled(handle, deadline, "Job cancelled before solving cluster " + clusterId);

        if (deadline.shouldStop()) {
            checkNotCancelled(handle, deadline, "Job cancelled before solving cluster " + clusterId);
            // Runtime cap already hit before this cluster started: return valid all-unassigned solution quickly
            progress.record(slot, 0, 0.0, 0, clusterJobs.size(), false);
            return new VehicleRoutingProblemSolution(
                    Collections.emptyList(), new ArrayList<>(clusterJobs), 0.0);
        }

        // Build isolated per-cluster VRP sharing the global MatrixBasedTransportCosts
        VehicleRoutingProblem.Builder vrpBuilder = VehicleRoutingProblem.Builder.newInstance();
        Map<String, Double> clusterMaxDist = null;
        for (Vehicle vehicle : clusterVehicles) {
            vrpBuilder.addVehicle(copyVehicle(vehicle));
            Double limit = vehicleMaxDistances.get(vehicle.getId());
            if (limit != null) {
                if (clusterMaxDist == null) {
                    clusterMaxDist = new HashMap<>();
                }
                clusterMaxDist.put(vehicle.getId(), limit);
            }
        }
        for (Job job : clusterJobs) {
            vrpBuilder.addJob(copyJob(job));
        }
        vrpBuilder.setRoutingCost(globalVrp.getTransportCosts());
        vrpBuilder.setFleetSize(globalVrp.getFleetSize());
        VehicleRoutingProblem vrpC = vrpBuilder.build();

        // Single-threaded jsprit per cluster with configured maxIterations and seed s + c
        Jsprit.Builder builder = Jsprit.Builder.newInstance(vrpC);
        builder.setObjectiveFunction(unitConsistentObjective(vrpC, sentinelDistanceThreshold));
        if (baseSeed != null) {
            builder.setRandom(new Random(baseSeed + clusterId));
        }
        builder.setProperty(Jsprit.Parameter.ITERATIONS, String.valueOf(maxIterations))
                .setProperty(Jsprit.Parameter.THREADS, "1")
                .setProperty(Jsprit.Parameter.FAST_REGRET, "true")
                .setProperty(Jsprit.Parameter.CONSTRUCTION, String.valueOf(Jsprit.Construction.REGRET_INSERTION));

        StateManager stateManager = new StateManager(vrpC);
        ConstraintManager constraintManager = new ConstraintManager(vrpC, stateManager);
        constraintManager.addConstraint(
                new OptimizationService.NoPrunedEdgeConstraint(vrpC.getTransportCosts(), sentinelDistanceThreshold),
                ConstraintManager.Priority.CRITICAL);
        if (clusterMaxDist != null && !clusterMaxDist.isEmpty()) {
            constraintManager.addConstraint(
                    new OptimizationService.MaxDistanceConstraint(vrpC.getTransportCosts(), clusterMaxDist),
                    ConstraintManager.Priority.HIGH);
        }
        constraintManager.addConstraint(new OptimizationService.ClusterRouteConstraint(clusterAssignment));
        builder.setStateAndConstraintManager(stateManager, constraintManager);

        VehicleRoutingAlgorithm algorithm = builder.buildAlgorithm();
        algorithm.setPrematureAlgorithmTermination(solution -> deadline.shouldStop());

        if (handle != null) {
            algorithm.addListener((IterationStartsListener) (i, problem, solutions) -> {
                if (i == 1 || i % 50 == 0 || i == maxIterations) {
                    VehicleRoutingProblemSolution best = Solutions.bestOf(solutions);
                    progress.record(slot, i, best.getCost(),
                            best.getRoutes().size(), best.getUnassignedJobs().size(), false);
                }
            });
        }

        Collection<VehicleRoutingProblemSolution> solutions = algorithm.searchSolutions();
        checkNotCancelled(handle, deadline, "Job cancelled while solving cluster " + clusterId);

        VehicleRoutingProblemSolution best = Solutions.bestOf(solutions);
        int finalIter = deadline.deadlineHit() ? progress.currentIteration(slot) : maxIterations;
        progress.record(slot, finalIter, best.getCost(),
                best.getRoutes().size(), best.getUnassignedJobs().size(), true);
        return best;
    }

    /**
     * Objective for a per-cluster VRP whose unassigned-job penalty is in the same unit as route
     * costs (VND), SCALE-50K-001 design D5.
     *
     * <p>jsprit 1.8's default objective charges {@code 2 * (11 - priority) * maxCosts} per unassigned
     * job, where {@code maxCosts} is the largest job-to-job {@code getTransportCost(.., vehicle=null)},
     * which {@link org.truong.gvrp_engine_api.distance_matrix.MatrixBasedTransportCosts} returns in
     * metres. Route costs are in VND, so inside a compact cluster leaving a few orders unassigned can
     * look cheaper than using one more vehicle (measured: 0.05–0.25% fewer served orders than the
     * monolithic solve at 2k–10k orders).
     *
     * <p>Here the penalty unit is {@code F + 2L}: {@code F} the largest vehicle fixed cost and
     * {@code L} the largest single-leg transport cost (VND) between any two locations a route of this
     * cluster can visit (vehicle start/end and jobs), sentinel legs excluded. Any feasible insertion
     * of one job costs at most {@code 2L}, and a dedicated route for it at most {@code F + 2L}, so an
     * order that can be served is never left unassigned to save cost. Priority keeps jsprit's shape:
     * penalty = unit × (11 − priority) ≥ unit. Route cost terms are identical to jsprit's default.
     * Search noise still uses jsprit's own {@code maxCosts}; only the objective changes.
     */
    static SolutionCostCalculator unitConsistentObjective(VehicleRoutingProblem vrp, double sentinelDistanceThreshold) {
        VehicleRoutingTransportCosts tc = vrp.getTransportCosts();
        List<Location> jobLocations = new ArrayList<>();
        for (Job job : vrp.getJobs().values()) {
            if (job instanceof Service s) {
                jobLocations.add(s.getLocation());
            }
        }
        double maxFixed = 0.0;
        double maxLeg = 0.0;
        for (Vehicle v : vrp.getVehicles()) {
            maxFixed = Math.max(maxFixed, v.getType().getVehicleCostParams().fix);
            List<Location> ends = new ArrayList<>(2);
            ends.add(v.getStartLocation());
            if (v.getEndLocation() != null) {
                ends.add(v.getEndLocation());
            }
            for (Location a : jobLocations) {
                for (Location e : ends) {
                    maxLeg = Math.max(maxLeg, legCost(tc, e, a, v, sentinelDistanceThreshold));
                    maxLeg = Math.max(maxLeg, legCost(tc, a, e, v, sentinelDistanceThreshold));
                }
                for (Location b : jobLocations) {
                    if (a != b) {
                        maxLeg = Math.max(maxLeg, legCost(tc, a, b, v, sentinelDistanceThreshold));
                    }
                }
            }
        }
        final double legCap = maxLeg;
        final double penaltyUnit = Math.max(1.0, maxFixed + 2.0 * maxLeg);

        return solution -> {
            double costs = 0.0;
            for (VehicleRoute route : solution.getRoutes()) {
                costs += route.getVehicle().getType().getVehicleCostParams().fix;
                boolean hasBreak = false;
                TourActivity prevAct = route.getStart();
                for (TourActivity act : route.getActivities()) {
                    if (act instanceof BreakActivity) {
                        hasBreak = true;
                    }
                    costs += tc.getTransportCost(prevAct.getLocation(), act.getLocation(),
                            prevAct.getEndTime(), route.getDriver(), route.getVehicle());
                    costs += vrp.getActivityCosts().getActivityCost(act, act.getArrTime(),
                            route.getDriver(), route.getVehicle());
                    prevAct = act;
                }
                costs += tc.getTransportCost(prevAct.getLocation(), route.getEnd().getLocation(),
                        prevAct.getEndTime(), route.getDriver(), route.getVehicle());
                if (route.getVehicle().getBreak() != null && !hasBreak
                        && route.getEnd().getArrTime() > route.getVehicle().getBreak().getTimeWindow().getEnd()) {
                    // same shape as jsprit's default break penalty, with a VND leg cap instead of metres
                    costs += 4 * (legCap * 2 + route.getVehicle().getBreak().getServiceDuration()
                            * route.getVehicle().getType().getVehicleCostParams().perServiceTimeUnit);
                }
            }
            for (Job j : solution.getUnassignedJobs()) {
                costs += penaltyUnit * (11 - j.getPriority());
            }
            return costs;
        };
    }

    private static double legCost(VehicleRoutingTransportCosts tc, Location from, Location to,
                                  Vehicle vehicle, double sentinelDistanceThreshold) {
        if (from.getIndex() == to.getIndex()) {
            return 0.0;
        }
        if (tc.getDistance(from, to, 0.0, vehicle) >= sentinelDistanceThreshold) {
            return 0.0; // pruned/unroutable leg: NoPrunedEdgeConstraint never lets a route use it
        }
        return tc.getTransportCost(from, to, 0.0, null, vehicle);
    }

    /**
     * Copies a {@link Vehicle} into a fresh {@link VehicleImpl} so building a per-cluster VRP
     * does not mutate {@code globalVrp}'s vehicle or type-key indices. Note: {@code VehicleImpl.copyOf}
     * in jsprit 1.8 drops skills, so we copy every attribute explicitly.
     */
    private static Vehicle copyVehicle(Vehicle vehicle) {
        VehicleImpl.Builder b = VehicleImpl.Builder.newInstance(vehicle.getId())
                .setType(vehicle.getType())
                .setStartLocation(vehicle.getStartLocation())
                .setEndLocation(vehicle.getEndLocation())
                .setReturnToDepot(vehicle.isReturnToDepot())
                .setEarliestStart(vehicle.getEarliestDeparture())
                .setLatestArrival(vehicle.getLatestArrival());
        if (vehicle.getSkills() != null && !vehicle.getSkills().values().isEmpty()) {
            b.addSkills(vehicle.getSkills());
        }
        if (vehicle.getBreak() != null) {
            b.setBreak(vehicle.getBreak());
        }
        if (vehicle.getUserData() != null) {
            b.setUserData(vehicle.getUserData());
        }
        return b.build();
    }

    /**
     * Copies a {@link Service} into a fresh instance so building a per-cluster VRP
     * does not mutate {@code globalVrp}'s job indices.
     */
    private static Job copyJob(Job job) {
        if (job instanceof Service s) {
            Service.Builder<?> b = Service.Builder.newInstance(s.getId())
                    .setName(s.getName())
                    .setLocation(s.getLocation())
                    .setServiceTime(s.getServiceDuration())
                    .addAllSizeDimensions(s.getSize())
                    .addAllTimeWindows(s.getTimeWindows())
                    .setPriority(s.getPriority())
                    .addAllRequiredSkills(s.getRequiredSkills());
            if (s.getUserData() != null) {
                b.setUserData(s.getUserData());
            }
            return b.build();
        }
        return job;
    }

    private static boolean isCancelled(JobRegistry.JobHandle handle, SolverDeadline deadline) {
        if (handle != null && handle.isCancelRequested()) {
            return true;
        }
        return deadline != null && deadline.shouldStop() && !deadline.deadlineHit();
    }

    private static void checkNotCancelled(JobRegistry.JobHandle handle, SolverDeadline deadline, String message) {
        if (isCancelled(handle, deadline)) {
            throw new JobCancelledException(message);
        }
    }

    private static void cancelRemaining(List<? extends Future<?>> futures, int fromIndex) {
        for (int i = fromIndex; i < futures.size(); i++) {
            futures.get(i).cancel(true);
        }
    }

    private static RuntimeException unwrapFailure(Throwable cause, String contextMessage) {
        if (cause instanceof RuntimeException re) {
            return re;
        }
        if (cause instanceof Error err) {
            throw err;
        }
        return new IllegalStateException(contextMessage, cause);
    }

    private static ThreadFactory namedDaemonFactory(String prefix) {
        AtomicInteger counter = new AtomicInteger(1);
        return r -> {
            Thread t = new Thread(r, prefix + counter.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
    }

    private record IndexedResult(int slot, VehicleRoutingProblemSolution solution) {
    }

    /**
     * Aggregates per-cluster progress into a single {@link JobRegistry.ProgressSnapshot}
     * where {@code iteration = sum(cluster iterations)} and {@code maxIterations = C * maxIterations}
     * (scaled down proportionally only if {@code C * maxIterations} would overflow {@code 100 * iter} in int32).
     */
    private static final class ProgressAggregator {
        private final int numClusters;
        private final long totalMaxIterations;
        private final int scaleDivisor;
        private final int snapMaxIterations;
        private final JobRegistry.JobHandle handle;
        private final long startMillis;
        private final AtomicIntegerArray iterations;
        private final AtomicIntegerArray routes;
        private final AtomicIntegerArray unassigned;
        private final AtomicReferenceArray<Double> bestCosts;
        private final AtomicLong lastPublishNanos = new AtomicLong(0L);

        ProgressAggregator(int numClusters, int maxIterationsPerCluster,
                           JobRegistry.JobHandle handle, long startMillis) {
            this.numClusters = numClusters;
            this.totalMaxIterations = (long) numClusters * maxIterationsPerCluster;
            int safeIntCap = Integer.MAX_VALUE / 100;
            this.scaleDivisor = this.totalMaxIterations > safeIntCap
                    ? (int) Math.ceil(this.totalMaxIterations / (double) safeIntCap)
                    : 1;
            this.snapMaxIterations = (int) Math.max(1L, this.totalMaxIterations / this.scaleDivisor);
            this.handle = handle;
            this.startMillis = startMillis;
            this.iterations = new AtomicIntegerArray(numClusters);
            this.routes = new AtomicIntegerArray(numClusters);
            this.unassigned = new AtomicIntegerArray(numClusters);
            this.bestCosts = new AtomicReferenceArray<>(numClusters);
            for (int i = 0; i < numClusters; i++) {
                this.bestCosts.set(i, 0.0);
            }
        }

        int currentIteration(int slot) {
            return iterations.get(slot);
        }

        void record(int slot, int iter, double bestCost, int routeCount, int unassignedCount, boolean forcePublish) {
            iterations.set(slot, iter);
            bestCosts.set(slot, bestCost);
            routes.set(slot, routeCount);
            unassigned.set(slot, unassignedCount);
            publishIfAllowed(forcePublish);
        }

        void publishIfAllowed(boolean force) {
            if (handle == null) {
                return;
            }
            long now = System.nanoTime();
            if (!force) {
                long prev = lastPublishNanos.get();
                if (now - prev < SNAPSHOT_THROTTLE_NANOS || !lastPublishNanos.compareAndSet(prev, now)) {
                    return;
                }
            } else {
                lastPublishNanos.set(now);
            }

            long sumIter = 0L;
            double sumCost = 0.0;
            int sumRoutes = 0;
            int sumUnassigned = 0;
            for (int i = 0; i < numClusters; i++) {
                sumIter += iterations.get(i);
                Double c = bestCosts.get(i);
                if (c != null) {
                    sumCost += c;
                }
                sumRoutes += routes.get(i);
                sumUnassigned += unassigned.get(i);
            }
            long clampedIter = Math.min(sumIter, totalMaxIterations);
            int scaledIter = (int) Math.min(snapMaxIterations, clampedIter / scaleDivisor);
            long elapsedSec = (System.currentTimeMillis() - startMillis) / 1000L;

            handle.updateSnapshot(new JobRegistry.ProgressSnapshot(
                    scaledIter,
                    snapMaxIterations,
                    sumCost,
                    sumRoutes,
                    sumUnassigned,
                    elapsedSec,
                    JobRegistry.Phase.SOLVING,
                    Instant.now()));
        }
    }
}
