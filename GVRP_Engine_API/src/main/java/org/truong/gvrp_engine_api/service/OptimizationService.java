package org.truong.gvrp_engine_api.service;

import com.graphhopper.jsprit.core.algorithm.VehicleRoutingAlgorithm;
import com.graphhopper.jsprit.core.algorithm.box.Jsprit;
import com.graphhopper.jsprit.core.algorithm.listener.AlgorithmEndsListener;
import com.graphhopper.jsprit.core.algorithm.listener.IterationStartsListener;
import com.graphhopper.jsprit.core.algorithm.state.StateManager;
import com.graphhopper.jsprit.core.problem.Location;
import com.graphhopper.jsprit.core.problem.VehicleRoutingProblem;
import com.graphhopper.jsprit.core.problem.constraint.ConstraintManager;
import com.graphhopper.jsprit.core.problem.constraint.HardActivityConstraint;
import com.graphhopper.jsprit.core.problem.constraint.HardRouteConstraint;
import com.graphhopper.jsprit.core.problem.cost.VehicleRoutingTransportCosts;
import com.graphhopper.jsprit.core.problem.job.Service;
import com.graphhopper.jsprit.core.problem.misc.JobInsertionContext;
import com.graphhopper.jsprit.core.problem.solution.VehicleRoutingProblemSolution;
import com.graphhopper.jsprit.core.problem.solution.route.VehicleRoute;
import com.graphhopper.jsprit.core.problem.solution.route.activity.TimeWindow;
import com.graphhopper.jsprit.core.problem.solution.route.activity.TourActivity;
import com.graphhopper.jsprit.core.problem.vehicle.VehicleImpl;
import com.graphhopper.jsprit.core.problem.vehicle.VehicleTypeImpl;
import com.graphhopper.jsprit.core.util.Coordinate;
import com.graphhopper.jsprit.core.util.Solutions;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.truong.gvrp_engine_api.distance_matrix.*;
import org.truong.gvrp_engine_api.model.*;
import org.truong.gvrp_engine_api.clustering.ClusterMergeService;
import org.truong.gvrp_engine_api.clustering.KMeansClusterer;
import org.truong.gvrp_engine_api.clustering.VehicleClusterAssigner;
import org.truong.gvrp_engine_api.config.EngineLimits;
import org.truong.gvrp_engine_api.job.JobCancelledException;
import org.truong.gvrp_engine_api.job.JobRegistry;

import static org.truong.gvrp_engine_api.utils.AppConstant.CLUSTER_FIRST_ORDER_THRESHOLD;
import static org.truong.gvrp_engine_api.utils.AppConstant.CLUSTER_TARGET_SIZE;
import static org.truong.gvrp_engine_api.utils.AppConstant.PARETO_SAMPLER_N;
import static org.truong.gvrp_engine_api.utils.AppConstant.PARETO_SAMPLER_P;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.CompletableFuture;

import static org.truong.gvrp_engine_api.service.OptimizationResultExtractor.extractRouteDetails;
import static org.truong.gvrp_engine_api.service.OptimizationResultExtractor.extractUnassignedOrders;
import static org.truong.gvrp_engine_api.utils.AppConstant.DEMAND_SCALE;

/**
 * GREEN VRP Optimization Service - REFACTORED & BUG-FREE
 * <p>
 * Version: 2.0
 * Date: 2025-01-17
 * <p>
 * KEY IMPROVEMENTS FROM v1.0:
 * ✅ Fixed: Cost matrix now contains ONLY physical distance/time
 * ✅ Fixed: CO2 cost is vehicle-dependent (not averaged)
 * ✅ Fixed: No more mixed units (meters + VND)
 * ✅ Fixed: No more double-counting of costs
 * ✅ Added: Optional Pareto frontier analysis
 * ✅ Added: Proper separation of solver cost vs business metrics
 * <p>
 * ARCHITECTURE:
 * Cost Layer (Jsprit) → Metrics Layer → Business Layer
 *
 * @author Truong
 */
@Slf4j
@org.springframework.stereotype.Service
public class OptimizationService {

    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm:ss");

    /**
     * Ngưỡng nhận diện cạnh SENTINEL (cặp bị prune hoặc route lỗi trong ma trận).
     * Đặt ở nửa PRUNED_METERS: mọi cạnh THẬT (dù vòng cả nước) đều << ngưỡng này,
     * còn cạnh sentinel (1e9 m) thì > ngưỡng — tách bạch tuyệt đối, không nhầm.
     */
    private static final double SENTINEL_DISTANCE_THRESHOLD = MatrixMask.PRUNED_METERS / 2.0;

    private final DistanceMatrixService distanceMatrixService;
    private final CallbackService callbackService;
    private final JobRegistry jobRegistry;
    private final LegGeometryService legGeometryService;
    private final EngineLimits engineLimits;
    private final ClusterParallelSolver clusterParallelSolver;
    private final ClusterParallelSolver.SolveMode solveMode;
    private final ThreadLocal<SolverDeadline> lastMonolithicDeadline = new ThreadLocal<>();
    private volatile RunDiagnostics lastRunDiagnostics;

    public record RunDiagnostics(
            long clusterFirstNanos,
            long matrixNanos,
            long solveNanos,
            long legGeometryNanos,
            long postProcessNanos,
            long totalNanos,
            int clusterCount,
            boolean runtimeCapHit) {
    }

    public RunDiagnostics lastRunDiagnostics() {
        return lastRunDiagnostics;
    }

    /** Compatibility constructor for existing unit tests (defaults to CLUSTER_PARALLEL). */
    public OptimizationService(
            DistanceMatrixService distanceMatrixService,
            CallbackService callbackService,
            JobRegistry jobRegistry,
            LegGeometryService legGeometryService,
            EngineLimits engineLimits) {
        this(distanceMatrixService, callbackService, jobRegistry, legGeometryService, engineLimits,
                null, ClusterParallelSolver.SolveMode.CLUSTER_PARALLEL.name());
    }

    @Autowired
    public OptimizationService(
            DistanceMatrixService distanceMatrixService,
            CallbackService callbackService,
            JobRegistry jobRegistry,
            LegGeometryService legGeometryService,
            EngineLimits engineLimits,
            ClusterParallelSolver clusterParallelSolver,
            @Value("${gvrp.solve.mode:CLUSTER_PARALLEL}") String configuredSolveMode) {
        this.distanceMatrixService = distanceMatrixService;
        this.callbackService = callbackService;
        this.jobRegistry = jobRegistry;
        this.legGeometryService = legGeometryService;
        this.engineLimits = engineLimits;
        this.clusterParallelSolver = clusterParallelSolver;
        this.solveMode = ClusterParallelSolver.SolveMode.parse(configuredSolveMode);
        log.info("[OptimizationService] Solve mode configured: {}", this.solveMode);
    }

    public ClusterParallelSolver.SolveMode solveMode() {
        return solveMode;
    }

    // ==================== ASYNC ENTRY POINT ====================

    /**
     * Async optimization entry point (for background processing)
     */
    @Async
    public CompletableFuture<Void> optimizeAsync(EngineOptimizationRequest request) {
        JobRegistry.JobHandle handle = jobRegistry.register(request.getJobId());
        try {
            log.info("🚀 Starting optimization for job #{}", request.getJobId());

            LocalDateTime startTime = LocalDateTime.now();
            OptimizationResult result = optimize(request, handle);
            LocalDateTime endTime = LocalDateTime.now();

            java.time.Duration d = java.time.Duration.between(startTime, endTime);
            log.info("✅ Optimization completed for job #{} in {} h {}m {}s",
                    request.getJobId(),
                    d.toHoursPart(),
                    d.toMinutesPart(),
                    d.toSecondsPart());

            jobRegistry.markTerminal(handle, JobRegistry.Status.COMPLETED);
            callbackService.sendCompletionCallback(request.getJobId(), result);

            return CompletableFuture.completedFuture(null);

        } catch (JobCancelledException ce) {
            log.warn("🛑 Optimization cancelled for job #{}: {}", request.getJobId(), ce.getMessage());
            jobRegistry.markTerminal(handle, JobRegistry.Status.CANCELLED);
            callbackService.sendCancelledCallback(request.getJobId(), ce.getMessage());

            return CompletableFuture.completedFuture(null);

        } catch (Exception e) {
            log.error("❌ Optimization failed for job #{}", request.getJobId(), e);
            jobRegistry.markTerminal(handle, JobRegistry.Status.FAILED);
            callbackService.sendFailureCallback(request.getJobId(), e.getMessage());

            return CompletableFuture.failedFuture(e);
        }
    }

    /**
     * Main optimization method
     * <p>
     * Orchestrates the entire optimization process:
     * 1. Prepare context
     * 2. Calculate distance matrix
     * 3. Choose optimization mode (single vs Pareto)
     * 4. Build VRP
     * 5. Solve
     * 6. Extract results
     */
    public OptimizationResult optimize(EngineOptimizationRequest request, JobRegistry.JobHandle handle) {
        long tJobStart = System.nanoTime();
        OptimizationContext context = prepareContext(request);
        OptimizationConfig config = request.getConfig();
        validateConfig(config);

        // Cluster-first applies to BOTH branches (PAR-001). The assignment depends only on
        // order coordinates/demands/depots — never on weights — so it is computed ONCE per job
        // and shared by every weight point. This is a problem approximation (AGENTS.md §9): the
        // reported Pareto frontier is the frontier of the clustered problem.
        long tClusterStart = System.nanoTime();
        Map<String, Integer> clusterAssignment = buildClusterAssignmentIfEligible(context);
        MatrixMask mask = MatrixMask.fromClusters(context, clusterAssignment);
        long clusterFirstNanos = System.nanoTime() - tClusterStart;

        long tMatrixStart = System.nanoTime();
        DistanceTimeMatrix matrix = calculateDistanceMatrix(context, mask, handle);
        long matrixNanos = System.nanoTime() - tMatrixStart;

        if (Boolean.TRUE.equals(config.getEnableParetoAnalysis())) {
            return optimizeMultiObjective(context, matrix, config, request, clusterAssignment, handle,
                    tJobStart, clusterFirstNanos, matrixNanos);
        }
        return optimizeSingleObjective(context, matrix, config, request, clusterAssignment, handle,
                tJobStart, clusterFirstNanos, matrixNanos);
    }

    /**
     * Number of distinct clusters among the {@code "order-*"} keys of the assignment, or
     * {@code null} when cluster-first was not applied (job below threshold / C == 1).
     */
    private static Integer clusterCount(Map<String, Integer> clusterAssignment) {
        if (clusterAssignment == null) {
            return null;
        }
        Set<Integer> clusters = new HashSet<>();
        for (Map.Entry<String, Integer> entry : clusterAssignment.entrySet()) {
            if (entry.getKey().startsWith("order-")) {
                clusters.add(entry.getValue());
            }
        }
        return clusters.size();
    }

    /**
     * Chạy pipeline cluster-first (K-means -> merge -> vehicle assignment) NẾU
     * đủ điều kiện, trả về null nếu không (job nhỏ, hoặc không đủ dữ liệu để
     * phân cụm có ý nghĩa).
     * <p>
     * ĐIỀU KIỆN BẬT (TẤT CẢ phải đúng):
     * 1. Số order >= CLUSTER_FIRST_ORDER_THRESHOLD.
     * 2. C = min(ceil(N/S_target), numVehicles) > 1 — nếu <= 1, phân cụm vô
     * nghĩa (không có gì để partition), bỏ qua để tránh tốn preprocessing
     * vô ích.
     * <p>
     * TRẢ VỀ null (KHÔNG throw) khi không đủ điều kiện — đây là nhánh BÌNH
     * THƯỜNG của luồng xử lý (đa số job nhỏ), không phải lỗi.
     */
    private Map<String, Integer> buildClusterAssignmentIfEligible(OptimizationContext context) {

        int orderCount = context.orderDTOs().size();
        if (orderCount < CLUSTER_FIRST_ORDER_THRESHOLD) {
            log.debug("Cluster-first bỏ qua: {} orders < ngưỡng {}", orderCount, CLUSTER_FIRST_ORDER_THRESHOLD);
            return null;
        }

        int numVehicles = context.vehicleDTOs().size();
        int rawClusters = (int) Math.ceil((double) orderCount / CLUSTER_TARGET_SIZE);
        int numClusters = Math.min(Math.max(1, rawClusters), numVehicles);

        if (numClusters <= 1) {
            log.info("Cluster-first bỏ qua: C tính được = {} (numVehicles={}, rawClusters={}) — " +
                            "không đủ điều kiện phân vùng có ý nghĩa",
                    numClusters, numVehicles, rawClusters);
            return null;
        }

        log.info("🔀 Cluster-first ĐƯỢC BẬT: {} orders, C={} cluster, {} vehicle",
                orderCount, numClusters, numVehicles);

        // ===== Bước 1: build order coordinates + demands theo thứ tự ID cố định =====
        // BẮT BUỘC sort theo orderId để đảm bảo index nhất quán xuyên suốt toàn bộ
        // pipeline (KMeans -> merge -> map ngược về jobId)
        List<Long> orderIds = context.orderDTOs().keySet().stream().sorted().toList();

        List<OptCoordinates> orderCoords = orderIds.stream()
                .map(id -> {
                    Order o = context.orderDTOs().get(id);
                    return new OptCoordinates(
                            BigDecimal.valueOf(o.getLatitude()),
                            BigDecimal.valueOf(o.getLongitude()));
                })
                .toList();

        double[] demands = orderIds.stream()
                .mapToDouble(id -> context.orderDTOs().get(id).getDemand())
                .toArray();

        // ===== Bước 2: K-means (seed cố định 42L, đồng bộ toàn project) =====
        KMeansClusterer.ClusterAssignment initialAssignment =
                KMeansClusterer.fit(orderCoords, numClusters);

        // ===== Bước 3: merge cụm nhỏ — ngưỡng = capacity NHỎ NHẤT trong các
        // vehicle type khả dụng, đơn vị demand THÔ (không nhân DEMAND_SCALE) =====
        double minClusterDemandThreshold = context.vehicleTypeDTOs().values().stream()
                .mapToDouble(VehicleType::getCapacity)
                .min()
                .orElseThrow(() -> new IllegalStateException(
                        "Không tìm thấy VehicleType nào để tính minClusterDemandThreshold"));

        ClusterMergeService.MergedClusterAssignment merged = ClusterMergeService.merge(
                initialAssignment, orderCoords, demands, minClusterDemandThreshold);

        // ===== Bước 4: build clusterIdByJobId (map ngược orderIds[i] -> jobId) =====
        Map<String, Integer> clusterIdByJobId = new HashMap<>();
        int[] clusterIdByIndex = merged.clusterIdByOrderIndex();
        for (int i = 0; i < orderIds.size(); i++) {
            clusterIdByJobId.put("order-" + orderIds.get(i), clusterIdByIndex[i]);
        }

        // ===== Bước 5: vehicle -> cluster (demand-proportional quota) =====
        List<ClusterMergeService.ClusterCentroid> centroids =
                ClusterMergeService.computeCentroids(merged, orderCoords);
        List<ClusterMergeService.ClusterDemand> clusterDemands =
                ClusterMergeService.computeClusterDemands(merged, demands);

        List<VehicleClusterAssigner.VehicleDepotInfo> vehicleInfos = context.vehicleDTOs().values().stream()
                .map(v -> {
                    Depot startDepot = context.depotDTOs().get(v.getStartDepotId());
                    return new VehicleClusterAssigner.VehicleDepotInfo(
                            String.valueOf(v.getId()), startDepot.getLatitude(), startDepot.getLongitude());
                })
                .toList();

        Map<String, Integer> clusterIdByVehicleIdRaw =
                VehicleClusterAssigner.assign(vehicleInfos, centroids, clusterDemands);

        // Chuẩn hóa key về đúng format Jsprit dùng ("vehicle-{id}") — giữ
        // VehicleClusterAssigner không phụ thuộc quy ước prefix của tầng Jsprit.
        Map<String, Integer> clusterIdByVehicleId = new HashMap<>();
        clusterIdByVehicleIdRaw.forEach((rawId, clusterId) ->
                clusterIdByVehicleId.put("vehicle-" + rawId, clusterId));

        // ===== Kết quả cuối: gộp cả 2 map để truyền 1 tham số duy nhất xuống
        // createAlgorithm() — job key và vehicle key có prefix khác nhau
        // ("order-"/"vehicle-") nên KHÔNG đụng độ khi gộp chung 1 Map. =====
        Map<String, Integer> combined = new HashMap<>(clusterIdByJobId);
        combined.putAll(clusterIdByVehicleId);
        return combined;
    }


    /**
     * Single-run weighted optimization - PRODUCTION DEFAULT
     * <p>
     * Fast, clear result, suitable for real-time optimization
     * Uses weighted sum to combine cost + CO2 into single objective
     */
    private OptimizationResult optimizeSingleObjective(
            OptimizationContext context,
            DistanceTimeMatrix matrix,
            OptimizationConfig config,
            EngineOptimizationRequest request,
            Map<String, Integer> clusterAssignment,
            JobRegistry.JobHandle handle,
            long tJobStart,
            long clusterFirstNanos,
            long matrixNanos) {

        long tSolveStart = System.nanoTime();
        // Build GREEN VRP (global VRP kept for diagnostics/metrics per SCALE-50K-001 D1.5)
        VehicleRoutingProblem vrp = buildGreenVRP(context, matrix, config);

        // Solve (cluster-parallel when C > 1 and mode == CLUSTER_PARALLEL; else monolithic)
        SolveOutcome outcome = solveProblem(
                vrp, context, config, clusterAssignment, handle, request.getJobId(), false);
        VehicleRoutingProblemSolution bestSolution = outcome.solution();
        long solveNanos = System.nanoTime() - tSolveStart;

        long tPostStart = System.nanoTime();
        // FAIL-LOUD: chặn kết quả rác (cạnh sentinel lọt vào route) trước khi tính metric/gửi callback
        assertNoSentinelEdgeTraversed(bestSolution, matrix, context, request.getJobId());
        assertMaxDistances(bestSolution, matrix, context);

        // Calculate real metrics
        SolutionMetrics metrics = SolutionMetricsCalculator.calculate(
                bestSolution,
                context,
                matrix
        );

        // Create solution candidate
        SolutionCandidate selected = new SolutionCandidate(
                "WEIGHTED",
                bestSolution,
                metrics,
                config.getCostWeight(),
                config.getCo2Weight()
        );

        // Extract route details
        OptimizationResultExtractor.RouteExtractionResult routeResult = extractRouteDetails(bestSolution, context, matrix);
        long tLegStart = System.nanoTime();
        fillLegGeometry(routeResult.routes());
        long legGeometryNanos = System.nanoTime() - tLegStart;
        List<UnassignedOrder> unassigned = extractUnassignedOrders(bestSolution, context,
                UnassignedOrderDiagnosticService.diagnose(vrp, bestSolution,
                        clusterAssignment, handle::isCancelRequested, 1000));
        long postProcessNanos = System.nanoTime() - tPostStart;
        long totalNanos = System.nanoTime() - tJobStart;
        Integer clusters = clusterCount(clusterAssignment);
        this.lastRunDiagnostics = new RunDiagnostics(
                clusterFirstNanos, matrixNanos, solveNanos, legGeometryNanos, postProcessNanos, totalNanos,
                clusters != null ? clusters : 0, outcome.runtimeCapHit());

        log.info("✅ Single optimization completed [mode={}, clusters={}, capHit={}] | clusterFirst={}ms matrix={}ms solve={}ms legGeo={}ms post={}ms total={}ms",
                solveMode, clusters != null ? clusters : 0, outcome.runtimeCapHit(),
                clusterFirstNanos / 1_000_000L, matrixNanos / 1_000_000L, solveNanos / 1_000_000L,
                legGeometryNanos / 1_000_000L, postProcessNanos / 1_000_000L, totalNanos / 1_000_000L);
        log.info("   Cost: {} VND | CO2: {} kg | Vehicles: {} | Orders: {} / {}",
                metrics.getTotalCostVnd(),
                metrics.getTotalCo2Kg(),
                metrics.getVehiclesUsed(),
                metrics.getOrdersServed(),
                metrics.getOrdersServed() + metrics.getOrdersUnserved());

        return OptimizationResult.single(
                request.getJobId(),
                selected,
                matrix,
                routeResult.routes(),
                unassigned
        );
    }

    // ==================== MULTI-OBJECTIVE OPTIMIZATION (ADVANCED) ====================

    /**
     * Multi-run optimization for Pareto frontier analysis
     * <p>
     * Slower but provides trade-off options between cost and CO2
     * Useful for decision-making and policy analysis
     */
    private OptimizationResult optimizeMultiObjective(
            OptimizationContext context,
            DistanceTimeMatrix matrix,
            OptimizationConfig config,
            EngineOptimizationRequest request,
            Map<String, Integer> clusterAssignment,
            JobRegistry.JobHandle handle,
            long tJobStart,
            long clusterFirstNanos,
            long matrixNanos) {

        log.info("🎯 Running MULTI-OBJECTIVE optimization (Pareto analysis)");

        List<SolutionCandidate> candidates = new ArrayList<>();
        Map<String, VehicleRoutingProblem> candidateProblems = new HashMap<>();
        List<ParetoWeightSampler.WeightPoint> weightPoints =
                ParetoWeightSampler.generate(PARETO_SAMPLER_N, PARETO_SAMPLER_P);
        log.info("   This will run {} optimization scenarios", weightPoints.size());

        handle.setScenarioCount(weightPoints.size());
        long solveNanos = 0L;
        boolean anyCapHit = false;

        // Run optimization for each preset
        for (int k = 0; k < weightPoints.size(); k++) {
            ParetoWeightSampler.WeightPoint point = weightPoints.get(k);
            handle.setScenarioIndex(k);
            log.info("Running {} optimization...", point.label());

            // Override weights for this run
            OptimizationConfig presetConfig = config.clone();
            presetConfig.setCostWeight(point.costWeight());
            presetConfig.setCo2Weight(point.co2Weight());

            // Build and solve VRP — every weight point uses the SAME cluster assignment
            // computed once for the job (PAR-001) and the same solve mode (D1.7).
            long tScenarioSolve = System.nanoTime();
            VehicleRoutingProblem vrp = buildGreenVRP(context, matrix, presetConfig);
            candidateProblems.put(point.label(), vrp);
            SolveOutcome outcome = solveProblem(
                    vrp, context, presetConfig, clusterAssignment, handle, request.getJobId(), true);
            solveNanos += (System.nanoTime() - tScenarioSolve);
            anyCapHit |= outcome.runtimeCapHit();
            VehicleRoutingProblemSolution bestSolution = outcome.solution();

            // FAIL-LOUD: chặn kết quả rác (cạnh sentinel lọt vào route)
            assertNoSentinelEdgeTraversed(bestSolution, matrix, context, request.getJobId());
            assertMaxDistances(bestSolution, matrix, context);

            // Calculate metrics
            SolutionMetrics metrics = SolutionMetricsCalculator.calculate(
                    bestSolution,
                    context,
                    matrix
            );

            candidates.add(new SolutionCandidate(
                    point.label(),
                    bestSolution,
                    metrics,
                    point.costWeight(),
                    point.co2Weight()
            ));

            log.info("   ✓ {} | Cost: {} VND | CO2: {} kg",
                    point.label(), metrics.getTotalCostVnd(), metrics.getTotalCo2Kg());
        }

        // Service-first classification (PAR-002) and unbiased min-max selection (PAR-003)
        List<FrontierStatus> statuses = ParetoFrontierSelector.classify(candidates);

        List<SolutionCandidate> paretoFrontier = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            if (statuses.get(i) == FrontierStatus.FRONTIER) {
                paretoFrontier.add(candidates.get(i));
            }
        }
        log.info("   📊 Pareto frontier size: {} (from {} candidates)",
                paretoFrontier.size(),
                candidates.size());

        double[] effectiveWeights = config.getEffectiveWeights();
        int selectedIndex = ParetoFrontierSelector.select(
                candidates, statuses, effectiveWeights[0], effectiveWeights[1]);
        SolutionCandidate selected = candidates.get(selectedIndex);
        log.info("   ✅ Selected: {} (cost={}, CO2={})",
                selected.getPresetName(),
                selected.getCostWeight(),
                selected.getCo2Weight());

        // Extract routes + unassigned diagnosis for EVERY frontier point (PAR-004). The
        // top-level routes/unassignedOrders are the selected candidate's objects (no re-extraction).
        List<ParetoAlternative> alternatives = new ArrayList<>(candidates.size());
        List<RouteDetail> selectedRoutes = null;
        List<UnassignedOrder> selectedUnassigned = null;

        long tPostStart = System.nanoTime();
        long legGeometryNanos = 0L;
        for (int i = 0; i < candidates.size(); i++) {
            SolutionCandidate candidate = candidates.get(i);
            FrontierStatus status = statuses.get(i);

            List<RouteDetail> routes = null;
            List<UnassignedOrder> unassigned = null;

            if (status == FrontierStatus.FRONTIER) {
                routes = extractRouteDetails(candidate.getSolution(), context, matrix).routes();
                long tLegStart = System.nanoTime();
                fillLegGeometry(routes);
                legGeometryNanos += (System.nanoTime() - tLegStart);
                unassigned = extractUnassignedOrders(
                        candidate.getSolution(),
                        context,
                        UnassignedOrderDiagnosticService.diagnose(
                                candidateProblems.get(candidate.getPresetName()), candidate.getSolution(),
                                clusterAssignment, handle::isCancelRequested, 1000)
                );
                if (i == selectedIndex) {
                    selectedRoutes = routes;
                    selectedUnassigned = unassigned;
                }
            }

            alternatives.add(ParetoAlternative.builder()
                    .index(i)
                    .candidate(candidate)
                    .status(status)
                    .selected(i == selectedIndex)
                    .routes(routes)
                    .unassignedOrders(unassigned)
                    .build());
        }
        long postProcessNanos = System.nanoTime() - tPostStart;
        long totalNanos = System.nanoTime() - tJobStart;
        Integer clusters = clusterCount(clusterAssignment);
        this.lastRunDiagnostics = new RunDiagnostics(
                clusterFirstNanos, matrixNanos, solveNanos, legGeometryNanos, postProcessNanos, totalNanos,
                clusters != null ? clusters : 0, anyCapHit);

        return OptimizationResult.pareto(
                request.getJobId(),
                selected,
                paretoFrontier,
                alternatives,
                clusterCount(clusterAssignment),
                matrix,
                selectedRoutes,
                selectedUnassigned
        );
    }

    // ==================== VRP BUILDER (GREEN) ====================

    /**
     * Build GREEN VRP with vehicle-dependent CO2 costs
     * <p>
     * KEY CHANGE: CO2 cost is now in vehicleType.costPerDistance
     * Not in the cost matrix!
     */
    private VehicleRoutingProblem buildGreenVRP(
            OptimizationContext context,
            DistanceTimeMatrix matrix,
            OptimizationConfig config) {

        VehicleRoutingProblem.Builder vrpBuilder = VehicleRoutingProblem.Builder.newInstance();

        // Get and normalize weights
        double[] weights = config.getEffectiveWeights();
        double costWeight = weights[0];
        double co2Weight = weights[1];

        log.info("Cost weight: {}, CO2 weight: {}", costWeight, co2Weight);

        Map<String, Location> locationById = new HashMap<>(context.allLocations().size() * 2);
        for (Location loc : context.allLocations()) {
            locationById.put(loc.getId(), loc);
        }

        // 1. Add Vehicles with GREEN cost
        Map<Long, VehicleTypeImpl> greenTypeCache = new HashMap<>();
        for (var vehicleDTO : context.vehicleDTOs().values()) {
            VehicleTypeImpl greenVehicleType = greenTypeCache.computeIfAbsent(
                    vehicleDTO.getVehicleTypeId(),
                    typeId -> GreenVRPCostCalculator.buildGreenVehicleType(
                            context.vehicleTypeDTOs().get(typeId),
                            costWeight,
                            co2Weight));

            VehicleImpl jspritVehicle = buildJspritVehicle(
                    vehicleDTO,
                    context,
                    greenVehicleType,
                    locationById
            );
            vrpBuilder.addVehicle(jspritVehicle);
        }

        // 2. Add Services (Orders)
        for (var orderDTO : context.orderDTOs().values()) {
            Service jspritService = buildJspritService(orderDTO, locationById);
            vrpBuilder.addJob(jspritService);
        }

        // 3. Set Physical Cost Matrix (ONLY distance + time)
        VehicleRoutingTransportCosts costs = GreenVRPCostCalculator.buildPhysicalCostMatrix(
                matrix.costs(),
                context.allLocations()
        );
        vrpBuilder.setRoutingCost(costs);

        // 4. Fleet Size
        vrpBuilder.setFleetSize(VehicleRoutingProblem.FleetSize.FINITE);

        log.info("✅ GREEN VRP built: {} vehicles, {} jobs | Weights: cost={}, CO2={}",
                context.vehicleDTOs().size(),
                context.orderDTOs().size(),
                costWeight,
                co2Weight);

        return vrpBuilder.build();
    }

    // ==================== BUILD JSPRIT VEHICLE ====================

    private VehicleImpl buildJspritVehicle(
            Vehicle vehicleDTO,
            OptimizationContext context,
            VehicleTypeImpl greenVehicleType,
            Map<String, Location> locationById) {

        // Get depot locations
        var startDepotDTO = context.depotDTOs().get(vehicleDTO.getStartDepotId());
        var endDepotDTO = context.depotDTOs().get(vehicleDTO.getEndDepotId());

        if (startDepotDTO == null || endDepotDTO == null) {
            throw new IllegalArgumentException("Depot not found for vehicle: " + vehicleDTO.getId());
        }

        Location startLocation = locationById.get("depot-" + startDepotDTO.getId());
        Location endLocation = locationById.get("depot-" + endDepotDTO.getId());
        if (startLocation == null || endLocation == null) {
            throw new NoSuchElementException("Depot location missing for vehicle: " + vehicleDTO.getId());
        }

        // Build Vehicle
        VehicleImpl.Builder vehicleBuilder = VehicleImpl.Builder
                .newInstance("vehicle-" + vehicleDTO.getId())
                .setStartLocation(startLocation)
                .setEndLocation(endLocation)
                .setType(greenVehicleType)  // ✅ Use GREEN vehicle type
                .setReturnToDepot(true);

        // Time Windows
        long earliestStart = 8 * 3600;
        VehicleType vt = context.vehicleTypeDTOs().get(vehicleDTO.getVehicleTypeId());
        addVehicleSkills(vehicleBuilder, vt.getSkills());
        addVehicleSkills(vehicleBuilder, vehicleDTO.getLezSkills());
        double maxDurationHours = vt.getMaxDuration() != null ? vt.getMaxDuration() : 12.0;
        long maxDurationSeconds = (long) (maxDurationHours * 3600);
        long latestArrival = earliestStart + maxDurationSeconds;
        if (maxDurationHours > 24.0) {
            throw new IllegalStateException(String.format(
                    "VehicleType %d: maxDuration=%.1f h vượt 24h — nghi lệch đơn vị (phút lưu vào cột giờ?). " +
                            "Ràng buộc ca làm sẽ bị vô hiệu nếu bỏ qua.",
                    vt.getId(), maxDurationHours));
        }
        vehicleBuilder
                .setEarliestStart(earliestStart)
                .setLatestArrival(latestArrival);

        return vehicleBuilder.build();
    }

    // ==================== BUILD JSPRIT SERVICE ====================

    private Service buildJspritService(
            Order orderDTO,
            Map<String, Location> locationById) {

        Location orderLocation = locationById.get("order-" + orderDTO.getId());
        if (orderLocation == null) {
            throw new NoSuchElementException("Order location missing for order: " + orderDTO.getId());
        }

        int scaledDemand = (int) Math.round(orderDTO.getDemand() * DEMAND_SCALE);

        Service.Builder serviceBuilder = Service.Builder
                .newInstance("order-" + orderDTO.getId())
                .setName(orderDTO.getOrderCode())
                .setLocation(orderLocation)
                .addSizeDimension(0, scaledDemand)
                .setServiceTime(orderDTO.getServiceTime() * 60.0);

        // Time Windows
        if (orderDTO.getTimeWindowStart() != null && orderDTO.getTimeWindowEnd() != null) {
            long startSeconds = parseTimeToSeconds(orderDTO.getTimeWindowStart());
            long endSeconds = parseTimeToSeconds(orderDTO.getTimeWindowEnd());

            serviceBuilder.setTimeWindow(
                    TimeWindow.newInstance(startSeconds, endSeconds)
            );
        }

        // Priority
        if (orderDTO.getPriority() != null) {
            serviceBuilder.setPriority(orderDTO.getPriority());
        }

        addRequiredSkills(serviceBuilder, orderDTO.getRequiredSkills());
        addRequiredSkills(serviceBuilder, orderDTO.getLezSkills());

        return serviceBuilder.build();
    }

    /**
     * Fills leg geometry for every route of a result; one place for solve and Pareto paths.
     * Processes routes concurrently on the bounded pool (SCALE-50K-001 D3) while preserving
     * exact route order and identical per-stop geometry output.
     */
    void fillLegGeometry(List<RouteDetail> routes) {
        if (legGeometryService == null || routes == null || routes.isEmpty()) {
            return;
        }
        List<Runnable> tasks = new ArrayList<>(routes.size());
        for (int i = 0; i < routes.size(); i++) {
            RouteDetail route = routes.get(i);
            if (route != null && route.getStops() != null) {
                final int routeIndex = i;
                final List<Stop> stops = route.getStops();
                tasks.add(() -> legGeometryService.fillGeometry(stops, routeIndex));
            }
        }
        if (tasks.isEmpty()) {
            return;
        }
        if (tasks.size() == 1 || clusterParallelSolver == null) {
            for (Runnable task : tasks) {
                task.run();
            }
            return;
        }
        clusterParallelSolver.runAll(tasks);
    }

    static List<String> normalizedSkills(Set<String> skills) {
        if (skills == null || skills.isEmpty()) {
            return List.of();
        }
        return skills.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(skill -> !skill.isEmpty())
                .map(skill -> skill.toUpperCase(Locale.ROOT))
                .distinct()
                .sorted()
                .toList();
    }

    static void addVehicleSkills(VehicleImpl.Builder builder, Set<String> skills) {
        normalizedSkills(skills).forEach(builder::addSkill);
    }

    static void addRequiredSkills(Service.Builder builder, Set<String> skills) {
        normalizedSkills(skills).forEach(builder::addRequiredSkill);
    }

    private record SolveOutcome(VehicleRoutingProblemSolution solution, boolean runtimeCapHit) {
    }

    private SolveOutcome solveProblem(
            VehicleRoutingProblem vrp,
            OptimizationContext context,
            OptimizationConfig config,
            Map<String, Integer> clusterAssignment,
            JobRegistry.JobHandle handle,
            Long jobId,
            boolean isPareto) {

        Integer distinctClusters = clusterCount(clusterAssignment);
        boolean useClusterParallel = solveMode == ClusterParallelSolver.SolveMode.CLUSTER_PARALLEL
                && distinctClusters != null
                && distinctClusters > 1;

        if (useClusterParallel) {
            Map<String, Double> vehicleMaxDistances = buildVehicleMaxDistances(context);
            int maxIterations = config.getMaxIterations() != null ? config.getMaxIterations() : 2000;
            long maxRuntimeSeconds = (engineLimits != null ? engineLimits : EngineLimits.defaults())
                    .maxRuntimeSeconds();
            SolverDeadline deadline = new SolverDeadline(handle::isCancelRequested, handle.startedAt(),
                    Duration.ofSeconds(maxRuntimeSeconds), Clock.systemUTC());

            handle.setPhase(JobRegistry.Phase.SOLVING);
            ClusterParallelSolver solver = clusterParallelSolver;
            boolean transientSolver = (solver == null);
            if (transientSolver) {
                solver = new ClusterParallelSolver();
            }
            try {
                VehicleRoutingProblemSolution merged = solver.solve(
                        vrp,
                        clusterAssignment,
                        vehicleMaxDistances,
                        SENTINEL_DISTANCE_THRESHOLD,
                        maxIterations,
                        config.getSeed(),
                        deadline,
                        handle,
                        jobId,
                        config.getTimeoutSeconds());
                if (handle.isCancelRequested()) {
                    throw new JobCancelledException(isPareto
                            ? "Job bị hủy trong lúc solve (Pareto)"
                            : "Job bị hủy trong lúc solve");
                }
                return new SolveOutcome(merged, deadline.deadlineHit());
            } finally {
                if (transientSolver) {
                    solver.shutdownPool();
                }
            }
        }

        // Unchanged monolithic path (small jobs, C <= 1, or gvrp.solve.mode=MONOLITHIC)
        lastMonolithicDeadline.remove();
        VehicleRoutingAlgorithm algorithm = createAlgorithm(vrp, context, config, clusterAssignment, handle);
        SolverDeadline monolithicDeadline = lastMonolithicDeadline.get();
        lastMonolithicDeadline.remove();
        addProgressListener(algorithm, jobId, config, handle);

        handle.setPhase(JobRegistry.Phase.SOLVING);
        Collection<VehicleRoutingProblemSolution> solutions = algorithm.searchSolutions();
        VehicleRoutingProblemSolution bestSolution = Solutions.bestOf(solutions);

        if (handle.isCancelRequested()) {
            throw new JobCancelledException(isPareto
                    ? "Job bị hủy trong lúc solve (Pareto)"
                    : "Job bị hủy trong lúc solve");
        }
        return new SolveOutcome(bestSolution, monolithicDeadline != null && monolithicDeadline.deadlineHit());
    }

    private Map<String, Double> buildVehicleMaxDistances(OptimizationContext context) {
        Map<String, Double> vehicleMaxDistances = new HashMap<>();
        for (Vehicle v : context.vehicleDTOs().values()) {
            VehicleType vt = context.vehicleTypeDTOs().get(v.getVehicleTypeId());
            if (vt != null && vt.getMaxDistance() != null) {
                vehicleMaxDistances.put("vehicle-" + v.getId(), vt.getMaxDistance() * 1000.0);
            }
        }
        return vehicleMaxDistances;
    }

    // ==================== CREATE ALGORITHM ====================

    private VehicleRoutingAlgorithm createAlgorithm(
            VehicleRoutingProblem vrp,
            OptimizationContext context,
            OptimizationConfig config,
            Map<String, Integer> clusterAssignment,
            JobRegistry.JobHandle handle
    ) {

        Map<String, Double> vehicleMaxDistances = buildVehicleMaxDistances(context);

        int maxIterations = config.getMaxIterations() != null ? config.getMaxIterations() : 2000;
        int numThreads = config.getNumThreads() != null ? config.getNumThreads() : 1;

        Jsprit.Builder builder = Jsprit.Builder.newInstance(vrp);

        // Seed tai lap. null -> KHONG goi setRandom (giu hanh vi cu: Jsprit tu sinh
        // ngau nhien). Co seed -> cung seed + cung du lieu ra cung nghiem, phuc vu
        // '5 seed/cau hinh' cua RUNBOOK. CANH BAO: tai lap bit-by-bit CHI dung khi
        // numThreads=1; da luong thi thu tu thao tac phu thuoc lich OS.
        if (config.getSeed() != null) {
            builder.setRandom(new Random(config.getSeed()));
            log.info("🎲 Jsprit seed co dinh: {} (tai lap chi dam bao khi threads=1)", config.getSeed());
        } else {
            log.info("🎲 Jsprit seed: ngau nhien");
        }
        builder.setProperty(Jsprit.Parameter.ITERATIONS, String.valueOf(maxIterations))
                .setProperty(Jsprit.Parameter.THREADS, String.valueOf(numThreads))
                .setProperty(Jsprit.Parameter.FAST_REGRET, "true")
                .setProperty(Jsprit.Parameter.CONSTRUCTION, String.valueOf(Jsprit.Construction.REGRET_INSERTION));


        StateManager stateManager = new StateManager(vrp);
        ConstraintManager constraintManager = new ConstraintManager(vrp, stateManager);

        constraintManager.addConstraint(
                new NoPrunedEdgeConstraint(vrp.getTransportCosts(), SENTINEL_DISTANCE_THRESHOLD),
                ConstraintManager.Priority.CRITICAL);
        log.info("✅ Applied NoPrunedEdge constraint (threshold {} m)", SENTINEL_DISTANCE_THRESHOLD);

        if (!vehicleMaxDistances.isEmpty()) {
            constraintManager.addConstraint(new MaxDistanceConstraint(
                    vrp.getTransportCosts(),
                    vehicleMaxDistances
            ), ConstraintManager.Priority.HIGH);
            log.info("✅ Applied MaxDistance constraints for {} vehicles", vehicleMaxDistances.size());
        }

        if (clusterAssignment != null) {
            constraintManager.addConstraint(new ClusterRouteConstraint(clusterAssignment));
            log.info("✅ Applied ClusterRoute constraint ({} vehicle/job entries)", clusterAssignment.size());
        }

        builder.setStateAndConstraintManager(stateManager, constraintManager);
        VehicleRoutingAlgorithm algorithm = builder.buildAlgorithm();
        // Stop on cancel or on the job-wide runtime cap (SEC-ENGINE-001, design D3 option B). The
        // request's timeoutSeconds stays advisory: it was never enforced, and enforcing it would
        // change every recorded result.
        long maxRuntimeSeconds = (engineLimits != null ? engineLimits : EngineLimits.defaults())
                .maxRuntimeSeconds();
        SolverDeadline deadline = new SolverDeadline(handle::isCancelRequested, handle.startedAt(),
                Duration.ofSeconds(maxRuntimeSeconds), Clock.systemUTC());
        lastMonolithicDeadline.set(deadline);
        algorithm.setPrematureAlgorithmTermination(solution -> deadline.shouldStop());
        algorithm.addListener((AlgorithmEndsListener) (problem, found) -> {
            if (deadline.deadlineHit()) {
                log.warn("Job #{} reached the runtime cap of {} s before {} iterations; returning the best "
                        + "solution found so far", handle.jobId(), maxRuntimeSeconds, maxIterations);
            }
        });

        log.info("=== Jsprit Algorithm Configured ===");
        log.info("Max Iterations: {}", maxIterations);
        log.info("Threads: {}", numThreads);
        log.info("Runtime cap: {}s (job deadline {}); request timeout {}s is advisory, not enforced",
                maxRuntimeSeconds, deadline.deadline(), config.getTimeoutSeconds());
        log.info("Constraints applied: MaxDistance");
        log.info("====================================");

        return algorithm;
    }


    private OptimizationContext prepareContext(EngineOptimizationRequest request) {

        Map<Long, Depot> depotDTOs = new HashMap<>();
        request.getDepots().forEach(d -> depotDTOs.put(d.getId(), d));

        Map<Long, Order> orderDTOs = new HashMap<>();
        request.getOrders().forEach(o -> orderDTOs.put(o.getId(), o));

        Map<Long, VehicleType> vehicleTypeDTOs = new HashMap<>();
        request.getVehicleTypes().forEach(vt -> vehicleTypeDTOs.put(vt.getId(), vt));

        Map<Long, Vehicle> vehicleDTOs = new HashMap<>();
        request.getVehicles().forEach(v -> vehicleDTOs.put(v.getId(), v));

        List<Location> allLocations = new ArrayList<>();
        int locIndex = 0;

        for (var depot : request.getDepots()) {
            Location loc = Location.Builder.newInstance()
                    .setId("depot-" + depot.getId())
                    .setIndex(locIndex++)
                    .setCoordinate(Coordinate.newInstance(depot.getLongitude(), depot.getLatitude()))
                    .setName(depot.getName())
                    .build();
            allLocations.add(loc);
        }

        for (var order : request.getOrders()) {
            Location loc = Location.Builder.newInstance()
                    .setId("order-" + order.getId())
                    .setIndex(locIndex++)
                    .setCoordinate(Coordinate.newInstance(order.getLongitude(), order.getLatitude()))
                    .setName(order.getOrderCode())
                    .build();
            allLocations.add(loc);
        }

        return new OptimizationContext(
                allLocations,
                depotDTOs,
                orderDTOs,
                vehicleTypeDTOs,
                vehicleDTOs
        );
    }

    private DistanceTimeMatrix calculateDistanceMatrix(OptimizationContext context, MatrixMask mask,
                                                       JobRegistry.JobHandle handle) {
        log.info("Calculating distance matrix...");
        handle.setPhase(JobRegistry.Phase.BUILDING_MATRIX);

        List<OptCoordinates> coordinates = context.allLocations().stream()
                .map(loc -> new OptCoordinates(
                        BigDecimal.valueOf(loc.getCoordinate().getY()),
                        BigDecimal.valueOf(loc.getCoordinate().getX())
                ))
                .toList();

        DistanceMatrix ghMatrix = distanceMatrixService.createDistanceMatrix(
                coordinates, mask, handle::isCancelRequested);

        log.info("✅ Distance matrix calculated successfully");
        return new DistanceTimeMatrix(ghMatrix.costs(), context.allLocations());
    }

    private void validateConfig(OptimizationConfig config) {
        if (config.getDistanceWeight() != null && config.getDistanceWeight() > 0) {
            log.warn("⚠️  distanceWeight is DEPRECATED and will be ignored. " +
                    "Use costWeight and co2Weight instead.");
        }

        double costWeight = config.getCostWeight() != null ? config.getCostWeight() : 0.0;
        double co2Weight = config.getCo2Weight() != null ? config.getCo2Weight() : 0.0;

        if (costWeight + co2Weight == 0) {
            throw new IllegalArgumentException(
                    "Invalid config: costWeight + co2Weight must be > 0"
            );
        }

        log.info("✅ Config validated | Mode: {} | Weights: cost={}, CO2={}",
                config.getEnableParetoAnalysis() != null && config.getEnableParetoAnalysis()
                        ? "PARETO" : "WEIGHTED",
                costWeight, 
                co2Weight);
    }

    private void addProgressListener(VehicleRoutingAlgorithm algorithm, Long jobId,
                                     OptimizationConfig config, JobRegistry.JobHandle handle) {
        int maxIter = config.getMaxIterations() != null ? config.getMaxIterations() : 2000;
        algorithm.addListener(new IterationStartsListener() {
            private final long algorithmStartTime = System.currentTimeMillis();

            @Override
            public void informIterationStarts(int i, VehicleRoutingProblem problem,
                                              Collection<VehicleRoutingProblemSolution> solutions) {
                boolean logTick = (i % 500 == 0 || i == 1);
                boolean snapTick = (i % 50 == 0 || i == 1);
                if (!logTick && !snapTick) return;

                VehicleRoutingProblemSolution best = Solutions.bestOf(solutions);
                long elapsed = (System.currentTimeMillis() - algorithmStartTime) / 1000;

                if (snapTick) {
                    handle.updateSnapshot(new JobRegistry.ProgressSnapshot(
                            i, maxIter, best.getCost(),
                            best.getRoutes().size(), best.getUnassignedJobs().size(),
                            elapsed, JobRegistry.Phase.SOLVING, java.time.Instant.now()));
                }

                if (logTick) {
                    log.info("--- Job #{} Progress ---", jobId);
                    log.info("Iteration: {} / {}", i, maxIter);
                    log.info("Elapsed Time: {}s / {}s (Timeout)", elapsed, config.getTimeoutSeconds());
                    log.info("Current Best Cost: {}", String.format("%.2f", best.getCost()));
                    log.info("Routes: {}", best.getRoutes().size());
                    log.info("Unassigned: {}", best.getUnassignedJobs().size());
                    log.info("-----------------------");
                }
            }
        });
    }

    /**
     * FAIL-LOUD: quét mọi cạnh THỰC SỰ đi qua trong lời giải; nếu có cạnh sentinel
     * (>= ngưỡng) thì ném lỗi — KHÔNG cho kết quả rác chảy xuống metric/DB/callback.
     * Với NoPrunedEdgeConstraint đã bật, điều này về lý thuyết không bao giờ xảy ra;
     * đây là lưới an toàn cuối cùng để phát hiện regression prune/route.
     */
    private void assertNoSentinelEdgeTraversed(
            VehicleRoutingProblemSolution solution,
            DistanceTimeMatrix matrix,
            OptimizationContext context,
            Long jobId) {

        List<Location> locs = context.allLocations();

        for (VehicleRoute route : solution.getRoutes()) {
            TourActivity prev = route.getStart();
            for (TourActivity act : route.getActivities()) {
                checkSentinelEdge(prev.getLocation(), act.getLocation(), locs, matrix, jobId);
                prev = act;
            }
            checkSentinelEdge(prev.getLocation(), route.getEnd().getLocation(), locs, matrix, jobId);
        }
    }

    private void checkSentinelEdge(Location from, Location to,
                                   List<Location> locs, DistanceTimeMatrix matrix, Long jobId) {
        // O(1) nhờ index đã set ở prepareContext (trước đây indexOf() quét tuyến tính
        // → ~n² phép so sánh cho mỗi lần kiểm lời giải).
        int i = from.getIndex();
        int j = to.getIndex();
        if (i < 0 || j < 0) return;
        double d = matrix.distance(i, j);
        if (d >= SENTINEL_DISTANCE_THRESHOLD) {
            throw new IllegalStateException(String.format(
                    "Job #%d: lời giải đi qua cạnh SENTINEL %s -> %s (%.0f m) — kết quả " +
                            "KHÔNG hợp lệ, hủy để tránh gửi cost rác. Kiểm tra prune cluster / route lỗi.",
                    jobId, from.getId(), to.getId(), d));
        }
    }

    private long parseTimeToSeconds(String timeStr) {
        try {
            LocalTime time = LocalTime.parse(timeStr, TIME_FORMATTER);
            return time.toSecondOfDay();
        } catch (Exception e) {
            log.warn("Failed to parse time: {}, using default", timeStr);
            return 0;
        }
    }

    // ==================== CLUSTER ROUTE CONSTRAINT ====================

    /**
     * Chặn Jsprit chèn job thuộc cluster A vào route đang phục vụ cluster B (A != B).
     * <p>
     * TIỀN ĐỀ: vehicleId -> clusterId và jobId -> clusterId đã được tính SẴN
     * TRƯỚC KHI optimize (qua VehicleClusterAssigner + ClusterMergeService),
     * KHÔNG suy luận trong lúc chạy (khác với ý tưởng "route tự khóa cluster
     * từ job đầu tiên" đã bị loại bỏ vì phi-determinism với multi-thread).
     * <p>
     * AN TOÀN KHI THIẾU DỮ LIỆU: nếu vehicle hoặc job không có trong map
     * (lỗi mapping ở tầng trên), constraint KHÔNG chặn (return true) — tránh
     * biến 1 lỗi tiềm ẩn ở tầng khác thành unassigned hàng loạt khó chẩn đoán.
     * Cùng nguyên tắc với MaxDistanceConstraint (maxDistance == null -> true).
     */
    static class ClusterRouteConstraint implements HardRouteConstraint {
        private final Map<String, Integer> clusterIdByEntityId; // key: "order-{id}" hoặc "vehicle-{id}"

        public ClusterRouteConstraint(Map<String, Integer> clusterIdByEntityId) {
            this.clusterIdByEntityId = clusterIdByEntityId;
        }

        @Override
        public boolean fulfilled(JobInsertionContext iFacts) {
            String vehicleId = iFacts.getRoute().getVehicle().getId();
            Integer vehicleCluster = clusterIdByEntityId.get(vehicleId);
            if (vehicleCluster == null) {
                return true; // vehicle không rõ cluster -> không chặn (an toàn)
            }

            String jobId = iFacts.getJob().getId();
            Integer jobCluster = clusterIdByEntityId.get(jobId);
            if (jobCluster == null) {
                return true; // job không rõ cluster -> không chặn (an toàn)
            }

            return jobCluster.equals(vehicleCluster);
        }
    }

    // ==================== NO PRUNED EDGE CONSTRAINT ====================

    /**
     * Chặn solver chèn job nếu cạnh nối tới nó (prev→job HOẶC job→next) là cạnh
     * SENTINEL — tức cặp đã bị prune theo cluster, hoặc GraphHopper route lỗi và
     * bị điền ∞ hữu hạn trong ma trận.
     * <p>
     * VÌ SAO CẦN: sentinel là số HỮU HẠN (1e9 m) nên nếu chỉ để trong ma trận chi
     * phí, solver VẪN có thể chọn nó (đặc biệt khi penalty cho job chưa gán bị
     * "thổi phồng" bởi chính giá trị sentinel trong ma trận) → sinh route triệu km.
     * Constraint này biến cạnh sentinel thành BẤT KHẢ THI, nên order không tới được
     * sẽ rơi về UNASSIGNED thay vì tạo lời giải rác.
     */
    static class NoPrunedEdgeConstraint implements HardActivityConstraint {
        private final VehicleRoutingTransportCosts costs;
        private final double threshold;

        NoPrunedEdgeConstraint(VehicleRoutingTransportCosts costs, double threshold) {
            this.costs = costs;
            this.threshold = threshold;
        }

        @Override
        public ConstraintsStatus fulfilled(JobInsertionContext iFacts,
                                           TourActivity prevAct,
                                           TourActivity newAct,
                                           TourActivity nextAct,
                                           double prevActDepTime) {
            var vehicle = iFacts.getNewVehicle();

            double dPrevNew = costs.getDistance(
                    prevAct.getLocation(), newAct.getLocation(), prevActDepTime, vehicle);
            if (dPrevNew >= threshold) {
                return ConstraintsStatus.NOT_FULFILLED; // cạnh vào job là sentinel
            }

            double dNewNext = costs.getDistance(
                    newAct.getLocation(), nextAct.getLocation(), prevActDepTime, vehicle);
            if (dNewNext >= threshold) {
                return ConstraintsStatus.NOT_FULFILLED; // cạnh ra khỏi job là sentinel
            }

            return ConstraintsStatus.FULFILLED;
        }
    }

    // ==================== MAX DISTANCE CONSTRAINT ====================

    // Distances come from the static physical matrix; tolerance is one micrometer.
    private static final double DISTANCE_TOLERANCE_METERS = 1e-6;

    /** Independently check returned routes before metrics or callbacks are produced. */
    static void assertMaxDistances(VehicleRoutingProblemSolution solution,
                                   DistanceTimeMatrix matrix, OptimizationContext context) {
        for (VehicleRoute route : solution.getRoutes()) {
            long id = Long.parseLong(route.getVehicle().getId().replace("vehicle-", ""));
            Vehicle dto = context.vehicleDTOs().get(id);
            Double maxKm = context.vehicleTypeDTOs().get(dto.getVehicleTypeId()).getMaxDistance();
            if (maxKm == null) continue;
            double distance = 0;
            Location previous = route.getStart().getLocation();
            for (TourActivity activity : route.getActivities()) {
                distance += matrix.distance(previous.getIndex(), activity.getLocation().getIndex());
                previous = activity.getLocation();
            }
            if (route.getVehicle().isReturnToDepot()) {
                distance += matrix.distance(previous.getIndex(), route.getEnd().getLocation().getIndex());
            }
            double limit = maxKm * 1000.0;
            if (!Double.isFinite(distance) || !Double.isFinite(limit)
                    || distance > limit + DISTANCE_TOLERANCE_METERS) {
                throw new IllegalStateException("Vehicle " + id + " route distance " + distance
                        + " m exceeds or invalidates maximum " + limit + " m");
            }
        }
    }

    /** Validate the actual insertion position using the candidate vehicle and its depots. */
    static class MaxDistanceConstraint implements HardActivityConstraint {
        private final VehicleRoutingTransportCosts costs;
        private final Map<String, Double> vehicleMaxDistances;

        public MaxDistanceConstraint(VehicleRoutingTransportCosts costs,
                                     Map<String, Double> vehicleMaxDistances) {
            this.costs = costs;
            this.vehicleMaxDistances = vehicleMaxDistances;
        }

        @Override
        public ConstraintsStatus fulfilled(JobInsertionContext context, TourActivity prevAct,
                                           TourActivity newAct, TourActivity nextAct,
                                           double departureTime) {
            var vehicle = context.getNewVehicle();
            Double limit = vehicleMaxDistances.get(vehicle.getId());
            if (limit == null) return ConstraintsStatus.FULFILLED;

            // Rebuild this candidate route's distance, inserting immediately before nextAct.
            // This also handles vehicle switches with different start/end depots.
            double distance = 0;
            Location previous = vehicle.getStartLocation();
            boolean inserted = false;
            for (TourActivity activity : context.getRoute().getActivities()) {
                if (activity == nextAct) {
                    distance += costs.getDistance(previous, newAct.getLocation(), departureTime, vehicle);
                    previous = newAct.getLocation();
                    inserted = true;
                }
                distance += costs.getDistance(previous, activity.getLocation(), departureTime, vehicle);
                previous = activity.getLocation();
            }
            if (!inserted) {
                distance += costs.getDistance(previous, newAct.getLocation(), departureTime, vehicle);
                previous = newAct.getLocation();
            }
            if (vehicle.isReturnToDepot()) {
                distance += costs.getDistance(previous, vehicle.getEndLocation(), departureTime, vehicle);
            }
            return Double.isFinite(distance) && Double.isFinite(limit)
                    && distance <= limit + DISTANCE_TOLERANCE_METERS
                    ? ConstraintsStatus.FULFILLED : ConstraintsStatus.NOT_FULFILLED;
        }
    }

}
