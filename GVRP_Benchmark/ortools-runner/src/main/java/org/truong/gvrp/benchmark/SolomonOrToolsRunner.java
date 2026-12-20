package org.truong.gvrp.benchmark;

import com.google.ortools.Loader;
import com.google.ortools.constraintsolver.Assignment;
import com.google.ortools.constraintsolver.FirstSolutionStrategy;
import com.google.ortools.constraintsolver.LocalSearchMetaheuristic;
import com.google.ortools.constraintsolver.RoutingDimension;
import com.google.ortools.constraintsolver.RoutingIndexManager;
import com.google.ortools.constraintsolver.RoutingModel;
import com.google.ortools.constraintsolver.RoutingSearchParameters;
import com.google.ortools.constraintsolver.main;
import com.google.protobuf.Duration;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Standalone OR-Tools VRPTW runner for an independent M0 baseline (distance only)
 * and an exact M1 load-dependent emission formulation using the q * A identity.
 */
public final class SolomonOrToolsRunner {

    public static final double E_REF_G_PER_KM = 350.0;
    public static final double COST_PER_KM_VND = 5000.0;
    public static final double CARBON_PRICE_VND_PER_TON = 150_000.0;
    public static final double DEFAULT_DELTA = 0.124;
    public static final int DEFAULT_TIME_LIMIT_S = 10;
    public static final FirstSolutionStrategy.Value DEFAULT_FIRST_SOLUTION =
            FirstSolutionStrategy.Value.PATH_CHEAPEST_ARC;

    /** Integer scale S = 1000 per benchmark km/s unit (i.e., integer metres and milliseconds). */
    public static final long DIST_SCALE_S = 1000L;
    /**
     * Default coefficient scale K = 20 for M1 emission coefficients.
     * OR-Tools 9.12 RoutingModel requires single-arc costs <= Integer.MAX_VALUE (2,147,483,647);
     * K = 1000 produces cArc * max_dist_m up to 3.10e10 (ROUTING_FAIL), whereas K = 20 keeps
     * 20 * e_empty exact integer for 3-decimal DESNZ deltas and single-arc costs <= 7.08e8 (< 33% INT32_MAX).
     */
    public static final long DEFAULT_COEFF_SCALE_K = 20L;

    private static final String VEHICLE_TYPE_ID = "K";
    private static final String PRODUCER_NAME = "gvrp-ortools-runner";
    private static final String PRODUCER_VERSION = "ortools-java-9.12.4544";
    private static final Pattern SHA256_FIELD = Pattern.compile("\"sha256\"\\s*:\\s*\"([0-9a-fA-F]{64})\"");

    private SolomonOrToolsRunner() {
    }

    public static void main(String[] args) throws Exception {
        CliConfig cfg = parseArgs(args);
        Loader.loadNativeLibraries();

        Files.createDirectories(cfg.outDir);
        Path routesDir = cfg.outDir.resolve("routes");
        Files.createDirectories(routesDir);

        Path bundlesDir = resolveBundlesDir(cfg.bundlesDir);

        String mappingHeader = String.format(
                Locale.ROOT,
                "# mapping: 1 benchmark unit = 1 km (1000 m Euclidean, double precision legs); "
                        + "travel_time = Euclidean distance (1 time unit = 1 s); depot due date = shift end; "
                        + "fleet = FINITE instance vehicle count; vehicle = xe tai 5 tan (id=9003, e_ref=%.1f g/km, "
                        + "c_km=%.1f VND/km, fixed=0, time=0, P=%.0f VND/t); "
                        + "OR-Tools 9.12.4544 %s + GUIDED_LOCAL_SEARCH, time_limit_s=%d, threads=1; "
                        + "scaling: S=%d (round dist, ceil time), K=%d",
                E_REF_G_PER_KM, COST_PER_KM_VND, CARBON_PRICE_VND_PER_TON,
                cfg.firstSolution.name(), cfg.timeLimitS, DIST_SCALE_S, cfg.coeffScaleK);

        String csvHeader = "instance,arm,delta,lambda,seed,iterations,routes,unassigned,"
                + "distance_km,co2_em0_kg,co2_em1_kg,objective,runtime_s,"
                + "ortools_objective,time_limit_s,wall_s,first_solution,warm_start_from,ws_objective";

        System.out.println(mappingHeader);
        System.out.println(csvHeader);

        List<String> csvLines = new ArrayList<>();
        csvLines.add(mappingHeader);
        csvLines.add(csvHeader);

        int failures = 0;
        for (Path instancePath : cfg.instancePaths) {
            SolomonInstance instance = parseSolomon(instancePath);
            DistanceBundle matrices = buildMatrices(instance);

            for (double delta : cfg.deltas) {
                String deltaTag = formatNumberTag(delta);
                String instanceSha256 = readExistingBundleSha256(bundlesDir, instance.name, deltaTag);

                for (Arm arm : cfg.arms) {
                    RunResult res = solveSingle(
                            instance, matrices, arm, delta, cfg.timeLimitS, cfg.coeffScaleK,
                            cfg.firstSolution, cfg.warmStartDirs, deltaTag);
                    if (!res.solved || !res.unassignedIds.isEmpty()) {
                        failures++;
                        System.err.printf(
                                Locale.ROOT,
                                "ERROR: Incomplete or failed OR-Tools solve for %s %s delta=%s first_solution=%s: status=%s unassigned=%d%n",
                                instance.name, arm.name(), formatNumber(delta),
                                arm.isWarmStart() ? "WARM_START" : cfg.firstSolution.name(),
                                res.status, res.unassignedIds.size());
                    }

                    String runId = String.format(
                            Locale.ROOT, "%s_%s_delta%s", instance.name, arm.name(), deltaTag);
                    String routeSetJson = buildRouteSetJson(
                            instance, arm, delta, cfg.timeLimitS, cfg.coeffScaleK, cfg.firstSolution,
                            runId, instanceSha256, res);
                    Path routePath = routesDir.resolve(runId + ".json");
                    Files.writeString(routePath, routeSetJson, StandardCharsets.UTF_8);

                    double normalizedObjective = arm.isM0()
                            ? res.ortoolsObjective / (double) DIST_SCALE_S
                            : res.ortoolsObjective / ((double) cfg.coeffScaleK * (double) DIST_SCALE_S * 1000.0);

                    String rowFirstSolution = arm.isWarmStart() ? "WARM_START" : cfg.firstSolution.name();
                    String rowWarmStartFrom = arm.isWarmStart() && res.warmStartFrom != null
                            ? res.warmStartFrom : "";
                    String rowWsObjective = arm.isWarmStart() && res.wsObjective != null
                            ? Long.toString(res.wsObjective) : "";

                    String row = String.format(
                            Locale.ROOT,
                            "%s,%s,%s,1,0,0,%d,%d,%.9f,%.9f,%.9f,%.9f,%.3f,%d,%d,%.3f,%s,%s,%s",
                            instance.name,
                            arm.name(),
                            formatNumber(delta),
                            res.routes.size(),
                            res.unassignedIds.size(),
                            res.distanceKm,
                            res.co2Em0Kg,
                            res.co2Em1Kg,
                            normalizedObjective,
                            res.wallSeconds,
                            res.ortoolsObjective,
                            cfg.timeLimitS,
                            res.wallSeconds,
                            rowFirstSolution,
                            rowWarmStartFrom,
                            rowWsObjective);
                    System.out.println(row);
                    csvLines.add(row);
                }
            }
        }

        Path csvPath = cfg.outDir.resolve("results.csv");
        Files.writeString(csvPath, String.join("\n", csvLines) + "\n", StandardCharsets.UTF_8);

        if (failures > 0) {
            throw new IllegalStateException("One or more OR-Tools runs failed or dropped orders: failures=" + failures);
        }
    }

    private static RunResult solveSingle(
            SolomonInstance instance,
            DistanceBundle matrices,
            Arm arm,
            double delta,
            int timeLimitS,
            long coeffScaleK,
            FirstSolutionStrategy.Value firstSolution,
            List<Path> warmStartDirs,
            String deltaTag) throws IOException {

        int numCustomers = instance.customers.size();
        int numNodes = 1 + numCustomers;

        int[] demands = new int[numNodes];
        long[] serviceScaled = new long[numNodes];
        long[] readyScaled = new long[numNodes];
        long[] dueScaled = new long[numNodes];
        Map<String, Customer> customerById = new LinkedHashMap<>();
        Map<String, Integer> nodeByCustomerId = new LinkedHashMap<>();

        demands[0] = 0;
        serviceScaled[0] = Math.multiplyExact(requireIntExact(instance.depot.service, "depot.service"), DIST_SCALE_S);
        readyScaled[0] = Math.multiplyExact(requireIntExact(instance.depot.ready, "depot.ready"), DIST_SCALE_S);
        dueScaled[0] = Math.multiplyExact(requireIntExact(instance.depot.due, "depot.due"), DIST_SCALE_S);

        for (int i = 0; i < numCustomers; i++) {
            Customer c = instance.customers.get(i);
            int nodeIdx = i + 1;
            customerById.put(String.valueOf(c.id), c);
            nodeByCustomerId.put(String.valueOf(c.id), nodeIdx);
            demands[nodeIdx] = c.demand;
            serviceScaled[nodeIdx] = Math.multiplyExact(requireIntExact(c.service, "customer.service"), DIST_SCALE_S);
            readyScaled[nodeIdx] = Math.multiplyExact(requireIntExact(c.ready, "customer.ready"), DIST_SCALE_S);
            dueScaled[nodeIdx] = Math.multiplyExact(requireIntExact(c.due, "customer.due"), DIST_SCALE_S);
        }

        double eEmpty = (1.0 - delta) * E_REF_G_PER_KM;
        double eFull = (1.0 + delta) * E_REF_G_PER_KM;
        double slope = 2.0 * delta * E_REF_G_PER_KM / instance.capacity;
        long cArc = Math.round(coeffScaleK * eEmpty);
        long[] coeffByNode = new long[numNodes];
        for (int node = 1; node < numNodes; node++) {
            coeffByNode[node] = Math.round(coeffScaleK * slope * demands[node]);
        }

        /*
         * Overflow bounds for ORT_M1 / ORT_M1_WS (single-arc int32 ceiling AND total int64 objective):
         * 1. OR-Tools 9.12.4544 RoutingModel fails (ROUTING_FAIL) if any single arc cost exceeds
         *    Integer.MAX_VALUE (2,147,483,647). Across all 56 Solomon instances, maxDistInt <= 101_213 m.
         *    With K = 20: cArc <= round(20 * 350) = 7_000 (at delta = 0; 6_132 at delta = 0.124),
         *    so max single-arc cost <= 7_000 * 101_213 = 708_491_000 (<= 33.0% of Integer.MAX_VALUE).
         * 2. Long (int64) total-objective & Distance cumul check:
         *    - Max route distance cumul <= numNodes * maxDistInt <= 101 * 101_213 = 10_222_513 m << Long.MAX_VALUE.
         *    - Sum of arc distances across all routes <= (100 + 25) * 101_213 = 12_651_625 m,
         *      so total arc cost <= 7_000 * 12_651_625 ~ 8.86e10.
         *    - For each customer k, q_k <= 50, capacity >= 200, delta < 1,
         *      so slope < 3.5, coeff_k <= round(20 * 3.5 * 50) = 3_500.
         *    - Sum of coeff_k * A_k <= 100 * 3_500 * 10_222_513 ~ 3.58e12 << Long.MAX_VALUE (9.22e18).
         * We verify both the single-arc int32 limit and the worst-case int64 total below.
         */
        long maxRouteDistM = Math.multiplyExact((long) numNodes, Math.max(1L, matrices.maxDistInt));
        if (arm.isM1()) {
            long maxSingleArcCost = Math.multiplyExact(cArc, matrices.maxDistInt);
            if (maxSingleArcCost > Integer.MAX_VALUE) {
                throw new IllegalArgumentException(String.format(
                        Locale.ROOT,
                        "Single-arc cost %d exceeds OR-Tools int32 limit (%d) for %s (cArc=%d, maxDistInt=%d, K=%d)",
                        maxSingleArcCost, Integer.MAX_VALUE, instance.name, cArc, matrices.maxDistInt, coeffScaleK));
            }
            long maxTotalDistM = Math.multiplyExact((long) (numCustomers + instance.vehicleCount),
                    Math.max(1L, matrices.maxDistInt));
            long maxArcObj = Math.multiplyExact(cArc, maxTotalDistM);
            long maxSoftSum = 0L;
            for (int node = 1; node < numNodes; node++) {
                long term = Math.multiplyExact(coeffByNode[node], maxRouteDistM);
                maxSoftSum = Math.addExact(maxSoftSum, term);
            }
            Math.addExact(maxArcObj, maxSoftSum);
        }

        WarmStartLoadResult wsLoaded = null;
        long wsRecomputedIntObj = -1L;
        double wsExactDistKm = 0.0;
        double wsTightBoundKm = 0.0;
        double wsExactEm1Kg = 0.0;
        double wsTightBoundKg = 0.0;

        if (arm.isWarmStart()) {
            wsLoaded = resolveAndLoadWarmStart(warmStartDirs, instance, deltaTag, nodeByCustomerId);
            if (!wsLoaded.ok) {
                System.err.printf(Locale.ROOT,
                        "ERROR: WARM START FAILED (never falling back to cold start): instance=%s arm=%s delta=%s file=%s status=%s reason=%s%n",
                        instance.name, arm.name(), formatNumber(delta), wsLoaded.fileName, wsLoaded.status, wsLoaded.error);
                List<String> allUnassigned = new ArrayList<>(numCustomers);
                for (Customer c : instance.customers) {
                    allUnassigned.add(String.valueOf(c.id));
                }
                return new RunResult(
                        false, wsLoaded.status, List.of(), allUnassigned,
                        0.0, 0.0, 0.0, -1L, 0.0, wsLoaded.fileName, -1L);
            }

            long wsObjSum = 0L;
            double wsExactDistMeters = 0.0;
            double wsEm1Grams = 0.0;
            long wsDhatTotalM = 0L;
            long wsSumAhatM = 0L;
            for (int[] routeNodes : wsLoaded.routeNodeLists) {
                int[] sizes = new int[routeNodes.length];
                double[] arcMeters = new double[routeNodes.length + 1];
                int prevNode = 0;
                long routeCumulDistInt = 0L;
                for (int pos = 0; pos < routeNodes.length; pos++) {
                    int curNode = routeNodes[pos];
                    long dInt = matrices.distInt[prevNode][curNode];
                    wsDhatTotalM = Math.addExact(wsDhatTotalM, dInt);
                    routeCumulDistInt = Math.addExact(routeCumulDistInt, dInt);
                    wsSumAhatM = Math.addExact(wsSumAhatM, routeCumulDistInt);

                    if (arm.isM0()) {
                        wsObjSum = Math.addExact(wsObjSum, dInt);
                    } else {
                        long arcTerm = Math.multiplyExact(cArc, dInt);
                        long softTerm = Math.multiplyExact(coeffByNode[curNode], routeCumulDistInt);
                        wsObjSum = Math.addExact(wsObjSum, Math.addExact(arcTerm, softTerm));
                    }

                    double dMeters = matrices.distMeters[prevNode][curNode];
                    arcMeters[pos] = dMeters;
                    wsExactDistMeters += dMeters;
                    sizes[pos] = demands[curNode];
                    prevNode = curNode;
                }
                long retInt = matrices.distInt[prevNode][0];
                wsDhatTotalM = Math.addExact(wsDhatTotalM, retInt);
                if (arm.isM0()) {
                    wsObjSum = Math.addExact(wsObjSum, retInt);
                } else {
                    wsObjSum = Math.addExact(wsObjSum, Math.multiplyExact(cArc, retInt));
                }
                double retMeters = matrices.distMeters[prevNode][0];
                arcMeters[routeNodes.length] = retMeters;
                wsExactDistMeters += retMeters;
                wsEm1Grams += routeGramsArcForm(eEmpty, slope, arcMeters, sizes);
            }
            wsRecomputedIntObj = wsObjSum;
            wsExactDistKm = wsExactDistMeters / 1000.0;
            wsTightBoundKm = 0.5 * (numCustomers + wsLoaded.routeNodeLists.size()) / (double) DIST_SCALE_S;
            wsExactEm1Kg = wsEm1Grams / 1000.0;
            wsTightBoundKg = (0.5 * (numCustomers * eFull + wsLoaded.routeNodeLists.size() * eEmpty)
                    + (0.5 / (double) coeffScaleK) * (wsDhatTotalM + wsSumAhatM)) / 1_000_000.0;
        }

        RoutingIndexManager manager = new RoutingIndexManager(numNodes, instance.vehicleCount, 0);
        RoutingModel routing = new RoutingModel(manager);
        try {
            // 1. Capacity dimension (delivery-only; start fixed to 0, zero slack).
            int demandCb = routing.registerUnaryTransitCallback(fromIdx -> {
                int node = manager.indexToNode(fromIdx);
                return demands[node];
            });
            long[] capacities = new long[instance.vehicleCount];
            Arrays.fill(capacities, instance.capacity);
            if (!routing.addDimensionWithVehicleCapacity(demandCb, 0L, capacities, true, "Capacity")) {
                throw new IllegalStateException("Failed to add Capacity dimension");
            }

            // 2. Time window dimension (ceil travel times so integer-feasible => exact-double feasible).
            int timeCb = routing.registerTransitCallback((fromIdx, toIdx) -> {
                int fromNode = manager.indexToNode(fromIdx);
                int toNode = manager.indexToNode(toIdx);
                return serviceScaled[fromNode] + matrices.travelTimeScaled[fromNode][toNode];
            });
            long horizon = dueScaled[0];
            if (!routing.addDimension(timeCb, horizon, horizon, false, "Time")) {
                throw new IllegalStateException("Failed to add Time dimension");
            }
            RoutingDimension timeDim = routing.getDimensionOrDie("Time");
            for (int node = 1; node < numNodes; node++) {
                long idx = manager.nodeToIndex(node);
                timeDim.cumulVar(idx).setRange(readyScaled[node], dueScaled[node]);
            }
            for (int v = 0; v < instance.vehicleCount; v++) {
                timeDim.cumulVar(routing.start(v)).setRange(readyScaled[0], dueScaled[0]);
                timeDim.cumulVar(routing.end(v)).setRange(readyScaled[0], dueScaled[0]);
            }

            // 3. Distance / emission objective. No disjunctions: every customer is mandatory.
            int distCb = routing.registerTransitCallback((fromIdx, toIdx) -> {
                int fromNode = manager.indexToNode(fromIdx);
                int toNode = manager.indexToNode(toIdx);
                return matrices.distInt[fromNode][toNode];
            });

            if (arm.isM0()) {
                routing.setArcCostEvaluatorOfAllVehicles(distCb);
            } else {
                int arcCostCb = routing.registerTransitCallback((fromIdx, toIdx) -> {
                    int fromNode = manager.indexToNode(fromIdx);
                    int toNode = manager.indexToNode(toIdx);
                    return cArc * matrices.distInt[fromNode][toNode];
                });
                routing.setArcCostEvaluatorOfAllVehicles(arcCostCb);

                if (!routing.addDimension(distCb, 0L, maxRouteDistM, true, "Distance")) {
                    throw new IllegalStateException("Failed to add Distance dimension");
                }
                RoutingDimension distDim = routing.getDimensionOrDie("Distance");
                for (int node = 1; node < numNodes; node++) {
                    long idx = manager.nodeToIndex(node);
                    distDim.setCumulVarSoftUpperBound(idx, 0L, coeffByNode[node]);
                }
            }

            Assignment solution;
            double wallSeconds;
            Long recordedWsObj = null;
            String recordedWsFrom = null;

            if (arm.isWarmStart()) {
                recordedWsFrom = wsLoaded.fileName;
                RoutingSearchParameters searchParams = main.defaultRoutingSearchParameters().toBuilder()
                        .setLocalSearchMetaheuristic(LocalSearchMetaheuristic.Value.GUIDED_LOCAL_SEARCH)
                        .setTimeLimit(Duration.newBuilder().setSeconds(timeLimitS).build())
                        .setLogSearch(false)
                        .build();

                routing.closeModelWithParameters(searchParams);
                long[][] routeIndices = new long[instance.vehicleCount][];
                for (int v = 0; v < instance.vehicleCount; v++) {
                    if (v < wsLoaded.routeNodeLists.size()) {
                        int[] nodes = wsLoaded.routeNodeLists.get(v);
                        routeIndices[v] = new long[nodes.length];
                        for (int pos = 0; pos < nodes.length; pos++) {
                            routeIndices[v][pos] = manager.nodeToIndex(nodes[pos]);
                        }
                    } else {
                        routeIndices[v] = new long[0];
                    }
                }

                Assignment wsAssignment = routing.readAssignmentFromRoutes(routeIndices, true);
                if (wsAssignment == null) {
                    System.err.printf(Locale.ROOT,
                            "ERROR: WARM START NULL ASSIGNMENT (never falling back to cold start): instance=%s arm=%s delta=%s file=%s%n",
                            instance.name, arm.name(), formatNumber(delta), wsLoaded.fileName);
                    List<String> allUnassigned = new ArrayList<>(numCustomers);
                    for (Customer c : instance.customers) {
                        allUnassigned.add(String.valueOf(c.id));
                    }
                    return new RunResult(
                            false, "WARM_START_NULL_ASSIGNMENT", List.of(), allUnassigned,
                            0.0, 0.0, 0.0, -1L, 0.0, wsLoaded.fileName, -1L);
                }

                long wsObj = wsAssignment.objectiveValue();
                if (wsObj != wsRecomputedIntObj) {
                    throw new IllegalStateException(String.format(
                            Locale.ROOT,
                            "Warm-start objective mismatch for %s %s: solver=%d recomputed=%d",
                            instance.name, arm.name(), wsObj, wsRecomputedIntObj));
                }
                recordedWsObj = wsObj;

                long t0 = System.nanoTime();
                solution = routing.solveFromAssignmentWithParameters(wsAssignment, searchParams);
                wallSeconds = (System.nanoTime() - t0) / 1_000_000_000.0;
            } else {
                RoutingSearchParameters searchParams = main.defaultRoutingSearchParameters().toBuilder()
                        .setFirstSolutionStrategy(firstSolution)
                        .setLocalSearchMetaheuristic(LocalSearchMetaheuristic.Value.GUIDED_LOCAL_SEARCH)
                        .setTimeLimit(Duration.newBuilder().setSeconds(timeLimitS).build())
                        .setLogSearch(false)
                        .build();

                long t0 = System.nanoTime();
                solution = routing.solveWithParameters(searchParams);
                wallSeconds = (System.nanoTime() - t0) / 1_000_000_000.0;
            }

            String status = routing.status().name();

            if (solution == null) {
                System.err.printf(Locale.ROOT,
                        "NO SOLUTION: instance=%s arm=%s delta=%s status=%s wall_s=%.3f%n",
                        instance.name, arm.name(), formatNumber(delta), status, wallSeconds);
                List<String> allUnassigned = new ArrayList<>(numCustomers);
                for (Customer c : instance.customers) {
                    allUnassigned.add(String.valueOf(c.id));
                }
                return new RunResult(
                        false, status, List.of(), allUnassigned,
                        0.0, 0.0, 0.0, -1L, wallSeconds, recordedWsFrom, recordedWsObj);
            }

            long ortoolsObj = solution.objectiveValue();
            boolean[] visited = new boolean[numNodes];
            List<ExtractedRoute> extractedRoutes = new ArrayList<>();
            double totalDistanceMeters = 0.0;
            double totalCo2Em1Grams = 0.0;
            long recomputedIntObj = 0L;
            long finalDhatTotalM = 0L;
            long finalSumAhatM = 0L;

            for (int v = 0; v < instance.vehicleCount; v++) {
                long idx = routing.start(v);
                long next = solution.value(routing.nextVar(idx));
                if (routing.isEnd(next)) {
                    continue;
                }

                List<Integer> routeNodes = new ArrayList<>();
                while (!routing.isEnd(next)) {
                    int node = manager.indexToNode(next);
                    if (node <= 0 || node >= numNodes) {
                        throw new IllegalStateException("Unexpected non-customer node in route: " + node);
                    }
                    if (visited[node]) {
                        throw new IllegalStateException("Duplicate customer visit in OR-Tools solution: node=" + node);
                    }
                    visited[node] = true;
                    routeNodes.add(node);
                    next = solution.value(routing.nextVar(next));
                }

                List<String> stops = new ArrayList<>(routeNodes.size());
                int[] sizes = new int[routeNodes.size()];
                double[] arcMeters = new double[routeNodes.size() + 1];
                List<ExtractedLeg> legs = new ArrayList<>(routeNodes.size() + 1);

                int prevNode = 0;
                double routeDistMeters = 0.0;
                long routeCumulDistInt = 0L;
                for (int pos = 0; pos < routeNodes.size(); pos++) {
                    int curNode = routeNodes.get(pos);
                    Customer cust = instance.customers.get(curNode - 1);
                    String jobId = String.valueOf(cust.id);

                    double dMeters = matrices.distMeters[prevNode][curNode];
                    double tSecs = matrices.timeSeconds[prevNode][curNode];
                    long dInt = matrices.distInt[prevNode][curNode];
                    finalDhatTotalM = Math.addExact(finalDhatTotalM, dInt);
                    routeCumulDistInt = Math.addExact(routeCumulDistInt, dInt);
                    finalSumAhatM = Math.addExact(finalSumAhatM, routeCumulDistInt);

                    if (arm.isM0()) {
                        recomputedIntObj = Math.addExact(recomputedIntObj, dInt);
                    } else {
                        long arcTerm = Math.multiplyExact(cArc, dInt);
                        long softTerm = Math.multiplyExact(coeffByNode[curNode], routeCumulDistInt);
                        recomputedIntObj = Math.addExact(recomputedIntObj, Math.addExact(arcTerm, softTerm));
                    }

                    arcMeters[pos] = dMeters;
                    routeDistMeters += dMeters;
                    sizes[pos] = cust.demand;
                    stops.add(jobId);
                    legs.add(new ExtractedLeg(dMeters, tSecs));
                    prevNode = curNode;
                }

                double retMeters = matrices.distMeters[prevNode][0];
                double retSecs = matrices.timeSeconds[prevNode][0];
                long retInt = matrices.distInt[prevNode][0];
                finalDhatTotalM = Math.addExact(finalDhatTotalM, retInt);
                if (arm.isM0()) {
                    recomputedIntObj = Math.addExact(recomputedIntObj, retInt);
                } else {
                    recomputedIntObj = Math.addExact(recomputedIntObj, Math.multiplyExact(cArc, retInt));
                }

                arcMeters[routeNodes.size()] = retMeters;
                routeDistMeters += retMeters;
                legs.add(new ExtractedLeg(retMeters, retSecs));

                totalDistanceMeters += routeDistMeters;
                totalCo2Em1Grams += routeGramsArcForm(eEmpty, slope, arcMeters, sizes);
                extractedRoutes.add(new ExtractedRoute(VEHICLE_TYPE_ID + (v + 1), stops, legs));
            }

            List<String> unassignedIds = new ArrayList<>();
            for (int node = 1; node < numNodes; node++) {
                if (!visited[node]) {
                    unassignedIds.add(String.valueOf(instance.customers.get(node - 1).id));
                }
            }
            if (!unassignedIds.isEmpty()) {
                System.err.printf(Locale.ROOT,
                        "DROPPED NODES: instance=%s arm=%s delta=%s unassigned=%s%n",
                        instance.name, arm.name(), formatNumber(delta), unassignedIds);
            }

            if (recomputedIntObj != ortoolsObj) {
                throw new IllegalStateException(String.format(
                        Locale.ROOT,
                        "OR-Tools integer objective mismatch for %s %s: solver=%d recomputed=%d",
                        instance.name, arm.name(), ortoolsObj, recomputedIntObj));
            }

            double distanceKm = totalDistanceMeters / 1000.0;
            double co2Em0Kg = distanceKm * E_REF_G_PER_KM / 1000.0;
            double co2Em1Kg = totalCo2Em1Grams / 1000.0;

            if (arm.isWarmStart()) {
                if (ortoolsObj > recordedWsObj) {
                    String msg = String.format(Locale.ROOT,
                            "WARM START OBJECTIVE REGRESSION for %s %s: final=%d > ws=%d",
                            instance.name, arm.name(), ortoolsObj, recordedWsObj);
                    System.err.println("ERROR: " + msg);
                    throw new IllegalStateException(msg);
                }
                if (arm == Arm.ORT_M1_WS) {
                    double finalTightBoundKg = (0.5 * (numCustomers * eFull + extractedRoutes.size() * eEmpty)
                            + (0.5 / (double) coeffScaleK) * (finalDhatTotalM + finalSumAhatM)) / 1_000_000.0;
                    double combinedBoundKg = wsTightBoundKg + finalTightBoundKg;
                    if (co2Em1Kg > wsExactEm1Kg + combinedBoundKg + 1e-12) {
                        String msg = String.format(Locale.ROOT,
                                "WARM START EM1 GUARANTEE VIOLATED for %s %s: final_em1=%.9f kg > ws_em1=%.9f kg + bound=%.9f kg",
                                instance.name, arm.name(), co2Em1Kg, wsExactEm1Kg, combinedBoundKg);
                        System.err.println("ERROR: " + msg);
                        throw new IllegalStateException(msg);
                    }
                } else {
                    double finalTightBoundKm = 0.5 * (numCustomers + extractedRoutes.size()) / (double) DIST_SCALE_S;
                    double combinedBoundKm = wsTightBoundKm + finalTightBoundKm;
                    if (distanceKm > wsExactDistKm + combinedBoundKm + 1e-12) {
                        String msg = String.format(Locale.ROOT,
                                "WARM START DISTANCE GUARANTEE VIOLATED for %s %s: final_dist=%.9f km > ws_dist=%.9f km + bound=%.9f km",
                                instance.name, arm.name(), distanceKm, wsExactDistKm, combinedBoundKm);
                        System.err.println("ERROR: " + msg);
                        throw new IllegalStateException(msg);
                    }
                }
            }

            return new RunResult(
                    true, status, extractedRoutes, unassignedIds,
                    distanceKm, co2Em0Kg, co2Em1Kg, ortoolsObj, wallSeconds,
                    recordedWsFrom, recordedWsObj);
        } finally {
            routing.delete();
            manager.delete();
        }
    }

    private static double routeGramsArcForm(double eEmpty, double slope, double[] arcMeters, int[] sizes) {
        int m = sizes.length;
        double[] loads = new double[m + 1];
        double running = 0.0;
        for (int i = m - 1; i >= 0; i--) {
            running += sizes[i];
            loads[i] = running;
        }
        loads[m] = 0.0;
        double grams = 0.0;
        for (int i = 0; i <= m; i++) {
            double dKm = arcMeters[i] / 1000.0;
            grams += dKm * (eEmpty + slope * loads[i]);
        }
        return grams;
    }

    private static DistanceBundle buildMatrices(SolomonInstance instance) {
        int n = 1 + instance.customers.size();
        double[] xs = new double[n];
        double[] ys = new double[n];
        xs[0] = instance.depot.x;
        ys[0] = instance.depot.y;
        for (int i = 0; i < instance.customers.size(); i++) {
            Customer c = instance.customers.get(i);
            xs[i + 1] = c.x;
            ys[i + 1] = c.y;
        }

        double[][] distMeters = new double[n][n];
        double[][] timeSeconds = new double[n][n];
        long[][] distInt = new long[n][n];
        long[][] travelTimeScaled = new long[n][n];
        long maxDistInt = 0L;

        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                if (i == j) {
                    distMeters[i][j] = 0.0;
                    timeSeconds[i][j] = 0.0;
                    distInt[i][j] = 0L;
                    travelTimeScaled[i][j] = 0L;
                } else {
                    double euclid = Math.hypot(xs[j] - xs[i], ys[j] - ys[i]);
                    double dMeters = 1000.0 * euclid;
                    long dInt = Math.round(dMeters);
                    long tScaled = (long) Math.ceil(euclid * (double) DIST_SCALE_S);
                    distMeters[i][j] = dMeters;
                    timeSeconds[i][j] = euclid;
                    distInt[i][j] = dInt;
                    travelTimeScaled[i][j] = tScaled;
                    if (dInt > maxDistInt) {
                        maxDistInt = dInt;
                    }
                }
            }
        }
        return new DistanceBundle(distMeters, timeSeconds, distInt, travelTimeScaled, maxDistInt);
    }

    private static SolomonInstance parseSolomon(Path path) throws IOException {
        List<String> rawLines = Files.readAllLines(path, StandardCharsets.UTF_8);
        List<String> lines = new ArrayList<>();
        for (String ln : rawLines) {
            String trimmed = ln.trim();
            if (!trimmed.isEmpty()) {
                lines.add(trimmed);
            }
        }
        if (lines.isEmpty()) {
            throw new IllegalArgumentException("Empty Solomon file: " + path);
        }
        String name = lines.get(0);
        Integer vehicleCount = null;
        Integer capacity = null;
        List<Customer> customers = new ArrayList<>();

        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.toUpperCase(Locale.ROOT).startsWith("NUMBER") && i + 1 < lines.size()) {
                String[] parts = lines.get(i + 1).split("\\s+");
                if (parts.length != 2) {
                    throw new IllegalArgumentException("Invalid VEHICLE block in " + path);
                }
                vehicleCount = Integer.parseInt(parts[0]);
                double capVal = Double.parseDouble(parts[1]);
                capacity = requireIntExact(capVal, "capacity");
                continue;
            }
            String[] fields = line.split("\\s+");
            if (fields.length == 7) {
                try {
                    int id = requireIntExact(Double.parseDouble(fields[0]), "customer id");
                    double x = Double.parseDouble(fields[1]);
                    double y = Double.parseDouble(fields[2]);
                    int demand = requireIntExact(Double.parseDouble(fields[3]), "demand");
                    double ready = Double.parseDouble(fields[4]);
                    double due = Double.parseDouble(fields[5]);
                    double service = Double.parseDouble(fields[6]);
                    customers.add(new Customer(id, x, y, demand, ready, due, service));
                } catch (NumberFormatException ignored) {
                    // Header line with 7 tokens (if any)
                }
            }
        }

        if (vehicleCount == null || capacity == null) {
            throw new IllegalArgumentException("VEHICLE block not found in " + path);
        }
        if (customers.isEmpty() || customers.get(0).id != 0) {
            throw new IllegalArgumentException("CUSTOMER table must start with depot (id 0) in " + path);
        }
        Customer depot = customers.get(0);
        List<Customer> orders = customers.subList(1, customers.size());
        return new SolomonInstance(name, vehicleCount, capacity, depot, List.copyOf(orders));
    }

    private static Path resolveBundlesDir(Path explicit) {
        if (explicit != null) {
            return explicit;
        }
        Path cur = Path.of("").toAbsolutePath().normalize();
        while (cur != null) {
            Path candidate = cur.resolve("GVRP_Engine_API").resolve("target").resolve("exp")
                    .resolve("e1").resolve("bundles");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
            cur = cur.getParent();
        }
        return null;
    }

    private static String readExistingBundleSha256(Path bundlesDir, String instanceName, String deltaTag)
            throws IOException {
        if (bundlesDir == null) {
            return null;
        }
        Path bundlePath = bundlesDir.resolve(instanceName + "_delta" + deltaTag + ".json");
        if (!Files.isRegularFile(bundlePath)) {
            return null;
        }
        String text = Files.readString(bundlePath, StandardCharsets.UTF_8);
        Matcher m = SHA256_FIELD.matcher(text);
        if (m.find()) {
            return m.group(1);
        }
        return null;
    }

    private static String buildRouteSetJson(
            SolomonInstance instance,
            Arm arm,
            double delta,
            int timeLimitS,
            long coeffScaleK,
            FirstSolutionStrategy.Value firstSolution,
            String runId,
            String instanceSha256,
            RunResult res) {

        StringBuilder sb = new StringBuilder(16384);
        sb.append("{\n");
        sb.append("  \"meta\" : {\n");
        sb.append("    \"producer\" : ").append(jsonString(PRODUCER_NAME)).append(",\n");
        sb.append("    \"producer_version\" : ").append(jsonString(PRODUCER_VERSION)).append(",\n");
        sb.append("    \"run_id\" : ").append(jsonString(runId)).append(",\n");
        sb.append("    \"instance\" : ").append(jsonString(instance.name)).append(",\n");
        sb.append("    \"arm\" : ").append(jsonString(arm.name())).append(",\n");
        sb.append("    \"delta\" : ").append(jsonNumber(delta)).append(",\n");
        sb.append("    \"lambda\" : 1.0,\n");
        sb.append("    \"time_limit_s\" : ").append(timeLimitS).append(",\n");
        sb.append("    \"wall_s\" : ").append(jsonNumber(res.wallSeconds)).append(",\n");
        sb.append("    \"dist_scale_s\" : ").append(DIST_SCALE_S).append(",\n");
        sb.append("    \"coeff_scale_k\" : ").append(coeffScaleK).append(",\n");
        sb.append("    \"first_solution\" : ")
                .append(jsonString(arm.isWarmStart() ? "WARM_START" : firstSolution.name())).append(",\n");
        if (arm.isWarmStart()) {
            sb.append("    \"warm_start_from\" : ").append(jsonString(res.warmStartFrom)).append(",\n");
            sb.append("    \"ws_objective\" : ")
                    .append(res.wsObjective == null ? "null" : res.wsObjective).append(",\n");
        }
        sb.append("    \"ortools_status\" : ").append(jsonString(res.status)).append(",\n");
        sb.append("    \"ortools_objective\" : ").append(res.ortoolsObjective).append(",\n");
        sb.append("    \"instance_sha256\" : ").append(instanceSha256 == null ? "null" : jsonString(instanceSha256)).append(",\n");
        sb.append("    \"distance_convention\" : \"exact\"\n");
        sb.append("  },\n");

        sb.append("  \"leg_units\" : {\n");
        sb.append("    \"distance\" : \"m\",\n");
        sb.append("    \"time\" : \"s\",\n");
        sb.append("    \"distance_truncation\" : 0.0\n");
        sb.append("  },\n");

        sb.append("  \"routes\" : [");
        if (!res.routes.isEmpty()) {
            sb.append(" ");
        }
        for (int rIdx = 0; rIdx < res.routes.size(); rIdx++) {
            ExtractedRoute r = res.routes.get(rIdx);
            if (rIdx > 0) {
                sb.append(", ");
            }
            sb.append("{\n");
            sb.append("    \"vehicle_id\" : ").append(jsonString(r.vehicleId)).append(",\n");
            sb.append("    \"start_time\" : null,\n");
            sb.append("    \"stops\" : [");
            for (int sIdx = 0; sIdx < r.stops.size(); sIdx++) {
                if (sIdx > 0) {
                    sb.append(",");
                }
                sb.append(" ").append(jsonString(r.stops.get(sIdx)));
            }
            if (!r.stops.isEmpty()) {
                sb.append(" ");
            }
            sb.append("],\n");
            sb.append("    \"legs\" : [");
            if (!r.legs.isEmpty()) {
                sb.append(" ");
            }
            for (int lIdx = 0; lIdx < r.legs.size(); lIdx++) {
                ExtractedLeg leg = r.legs.get(lIdx);
                if (lIdx > 0) {
                    sb.append(", ");
                }
                sb.append("{\n");
                sb.append("      \"distance\" : ").append(jsonNumber(leg.distanceMeters)).append(",\n");
                sb.append("      \"time\" : ").append(jsonNumber(leg.timeSeconds)).append("\n");
                sb.append("    }");
            }
            sb.append(" ]\n");
            sb.append("  }");
        }
        sb.append(" ],\n");

        sb.append("  \"unassigned\" : [");
        for (int uIdx = 0; uIdx < res.unassignedIds.size(); uIdx++) {
            if (uIdx > 0) {
                sb.append(",");
            }
            sb.append(" ").append(jsonString(res.unassignedIds.get(uIdx)));
        }
        if (!res.unassignedIds.isEmpty()) {
            sb.append(" ");
        }
        sb.append("],\n");

        int servedOrders = instance.customers.size() - res.unassignedIds.size();
        sb.append("  \"reported\" : {\n");
        sb.append("    \"distance_km\" : ").append(jsonNumber(res.distanceKm)).append(",\n");
        sb.append("    \"co2_kg\" : ").append(jsonNumber(res.co2Em1Kg)).append(",\n");
        sb.append("    \"co2_kg_em0\" : ").append(jsonNumber(res.co2Em0Kg)).append(",\n");
        sb.append("    \"co2_kg_em1\" : ").append(jsonNumber(res.co2Em1Kg)).append(",\n");
        sb.append("    \"vehicles_used\" : ").append(res.routes.size()).append(",\n");
        sb.append("    \"served_orders\" : ").append(servedOrders).append(",\n");
        sb.append("    \"unserved_orders\" : ").append(res.unassignedIds.size()).append("\n");
        sb.append("  }\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static String jsonString(String s) {
        if (s == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(s.length() + 4);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static String jsonNumber(double v) {
        if (!Double.isFinite(v)) {
            throw new IllegalArgumentException("Non-finite JSON number: " + v);
        }
        if (v == 0.0) {
            return "0.0";
        }
        return Double.toString(v);
    }

    private static int requireIntExact(double v, String field) {
        if (!Double.isFinite(v) || v != Math.rint(v) || v < 0) {
            throw new IllegalArgumentException("Expected non-negative integer for " + field + ", got " + v);
        }
        return (int) Math.rint(v);
    }

    private static String formatNumber(double v) {
        if (v == Math.rint(v) && Math.abs(v) < 1e12) {
            return String.format(Locale.ROOT, "%d", (long) Math.rint(v));
        }
        return Double.toString(v);
    }

    private static String formatNumberTag(double v) {
        return formatNumber(v).replace('.', 'p');
    }

    private static CliConfig parseArgs(String[] args) {
        List<Path> instances = new ArrayList<>();
        List<Arm> arms = null;
        List<Double> deltas = List.of(DEFAULT_DELTA);
        int timeLimitS = DEFAULT_TIME_LIMIT_S;
        long coeffScaleK = DEFAULT_COEFF_SCALE_K;
        FirstSolutionStrategy.Value firstSolution = DEFAULT_FIRST_SOLUTION;
        List<Path> warmStartDirs = new ArrayList<>();
        Path outDir = Path.of("target", "ortools-out");
        Path bundlesDir = null;

        for (int i = 0; i < args.length; i++) {
            String flag = args[i];
            switch (flag) {
                case "--help", "-h" -> {
                    printUsage();
                    System.exit(0);
                }
                case "--instance", "--instances" -> {
                    String val = requireArg(args, ++i, flag);
                    for (String tok : val.split(",")) {
                        if (!tok.isBlank()) {
                            instances.add(Path.of(tok.trim()));
                        }
                    }
                }
                case "--arms" -> arms = parseArms(requireArg(args, ++i, flag));
                case "--delta" -> deltas = parseDeltas(requireArg(args, ++i, flag));
                case "--time-limit-s" -> timeLimitS = Integer.parseInt(requireArg(args, ++i, flag));
                case "--coeff-scale-k" -> coeffScaleK = Long.parseLong(requireArg(args, ++i, flag));
                case "--first-solution" -> firstSolution = parseFirstSolution(requireArg(args, ++i, flag));
                case "--warm-start-dir" -> {
                    String val = requireArg(args, ++i, flag);
                    for (String tok : val.split(",")) {
                        if (!tok.isBlank()) {
                            warmStartDirs.add(Path.of(tok.trim()));
                        }
                    }
                }
                case "--out" -> outDir = Path.of(requireArg(args, ++i, flag));
                case "--bundles-dir" -> bundlesDir = Path.of(requireArg(args, ++i, flag));
                default -> {
                    if (!flag.startsWith("-")) {
                        instances.add(Path.of(flag));
                    } else {
                        throw new IllegalArgumentException("Unknown argument: " + flag);
                    }
                }
            }
        }

        if (instances.isEmpty()) {
            throw new IllegalArgumentException("At least one Solomon instance path must be provided (--instances)");
        }
        if (timeLimitS <= 0) {
            throw new IllegalArgumentException("--time-limit-s must be > 0, got " + timeLimitS);
        }
        if (coeffScaleK <= 0) {
            throw new IllegalArgumentException("--coeff-scale-k must be > 0, got " + coeffScaleK);
        }
        if (arms == null) {
            arms = List.of(Arm.ORT_M0, Arm.ORT_M1);
        }
        if ((arms.contains(Arm.ORT_M1_WS) || arms.contains(Arm.ORT_M0_WS)) && warmStartDirs.isEmpty()) {
            throw new IllegalArgumentException(
                    "--warm-start-dir is required when arm ORT_M0_WS or ORT_M1_WS is requested");
        }
        return new CliConfig(instances, arms, deltas, timeLimitS, coeffScaleK, firstSolution,
                List.copyOf(warmStartDirs), outDir, bundlesDir);
    }

    private static FirstSolutionStrategy.Value parseFirstSolution(String raw) {
        String norm = raw.trim().toUpperCase(Locale.ROOT);
        FirstSolutionStrategy.Value strategy;
        try {
            strategy = FirstSolutionStrategy.Value.valueOf(norm);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(
                    "Invalid --first-solution '" + raw + "'. Valid strategies: " + validFirstSolutions(), ex);
        }
        if (strategy == FirstSolutionStrategy.Value.UNSET || strategy == FirstSolutionStrategy.Value.UNRECOGNIZED) {
            throw new IllegalArgumentException(
                    "Invalid --first-solution '" + raw + "'. Valid strategies: " + validFirstSolutions());
        }
        return strategy;
    }

    private static String validFirstSolutions() {
        List<String> names = new ArrayList<>();
        for (FirstSolutionStrategy.Value v : FirstSolutionStrategy.Value.values()) {
            if (v != FirstSolutionStrategy.Value.UNSET && v != FirstSolutionStrategy.Value.UNRECOGNIZED) {
                names.add(v.name());
            }
        }
        return String.join(", ", names);
    }

    private static String requireArg(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[idx];
    }

    private static List<Arm> parseArms(String spec) {
        List<Arm> list = new ArrayList<>();
        for (String raw : spec.split(",")) {
            String tok = raw.trim();
            if (!tok.isEmpty()) {
                list.add(Arm.valueOf(tok));
            }
        }
        if (list.isEmpty()) {
            throw new IllegalArgumentException("No arms parsed from: " + spec);
        }
        return list;
    }

    private static List<Double> parseDeltas(String spec) {
        List<Double> list = new ArrayList<>();
        for (String raw : spec.split(",")) {
            String tok = raw.trim();
            if (!tok.isEmpty()) {
                double d = Double.parseDouble(tok);
                if (!Double.isFinite(d) || d < 0.0 || d >= 1.0) {
                    throw new IllegalArgumentException("delta must be in [0, 1), got " + d);
                }
                list.add(d);
            }
        }
        if (list.isEmpty()) {
            throw new IllegalArgumentException("No deltas parsed from: " + spec);
        }
        return list;
    }

    private static void printUsage() {
        System.out.println("Usage: SolomonOrToolsRunner --instances <path[,path...]> "
                + "[--arms ORT_M0,ORT_M1,ORT_M0_WS,ORT_M1_WS] [--delta 0.124] [--time-limit-s 10] "
                + "[--coeff-scale-k 20] [--first-solution PATH_CHEAPEST_ARC] "
                + "[--warm-start-dir <dir[,dir...]>] [--out <dir>] [--bundles-dir <dir>]");
    }

    private static WarmStartLoadResult resolveAndLoadWarmStart(
            List<Path> warmStartDirs,
            SolomonInstance instance,
            String deltaTag,
            Map<String, Integer> nodeByCustomerId) throws IOException {

        String expectedName = instance.name + "_ORT_M0_delta" + deltaTag + ".json";
        java.util.LinkedHashSet<Path> candidates = new java.util.LinkedHashSet<>();
        for (Path dir : warmStartDirs) {
            candidates.add(dir.resolve("routes").resolve(expectedName).toAbsolutePath().normalize());
            candidates.add(dir.resolve(expectedName).toAbsolutePath().normalize());
        }

        boolean sawExisting = false;
        String lastFailure = "No matching M0 route file found in warm-start dirs";
        for (Path cand : candidates) {
            if (!Files.isRegularFile(cand)) {
                continue;
            }
            sawExisting = true;
            String rawJson = Files.readString(cand, StandardCharsets.UTF_8);
            Object parsed;
            try {
                parsed = MiniJsonParser.parse(rawJson);
            } catch (IllegalArgumentException ex) {
                lastFailure = cand + ": JSON parse error: " + ex.getMessage();
                continue;
            }
            if (!(parsed instanceof Map<?, ?> root)) {
                lastFailure = cand + ": root JSON must be an object";
                continue;
            }
            if (!(root.get("meta") instanceof Map<?, ?> meta)) {
                lastFailure = cand + ": missing meta object";
                continue;
            }
            Object metaInst = meta.get("instance");
            Object metaArm = meta.get("arm");
            if (!instance.name.equals(metaInst) || !"ORT_M0".equals(metaArm)) {
                lastFailure = cand + ": meta mismatch (instance=" + metaInst + ", arm=" + metaArm + ")";
                continue;
            }
            Object unassignedObj = root.get("unassigned");
            if (unassignedObj instanceof List<?> unassignedList && !unassignedList.isEmpty()) {
                lastFailure = cand + ": unassigned orders=" + unassignedList.size()
                        + " (status=" + meta.get("ortools_status") + ")";
                continue;
            }
            if (!(root.get("routes") instanceof List<?> routesList) || routesList.isEmpty()) {
                lastFailure = cand + ": empty routes";
                continue;
            }
            if (routesList.size() > instance.vehicleCount) {
                lastFailure = cand + ": route count " + routesList.size()
                        + " exceeds vehicleCount " + instance.vehicleCount;
                continue;
            }

            boolean[] seenCustomer = new boolean[instance.customers.size() + 1];
            int totalStops = 0;
            List<int[]> routeNodeLists = new ArrayList<>(routesList.size());
            String routeError = null;

            for (int rIdx = 0; rIdx < routesList.size(); rIdx++) {
                if (!(routesList.get(rIdx) instanceof Map<?, ?> routeMap)) {
                    routeError = cand + ": route[" + rIdx + "] is not an object";
                    break;
                }
                if (!(routeMap.get("stops") instanceof List<?> stopsList) || stopsList.isEmpty()) {
                    routeError = cand + ": route[" + rIdx + "] has empty/missing stops";
                    break;
                }
                int[] nodes = new int[stopsList.size()];
                for (int sIdx = 0; sIdx < stopsList.size(); sIdx++) {
                    Object stopVal = stopsList.get(sIdx);
                    if (stopVal == null) {
                        routeError = cand + ": null stop in route[" + rIdx + "]";
                        break;
                    }
                    String stopId = String.valueOf(stopVal);
                    Integer nodeIdx = nodeByCustomerId.get(stopId);
                    if (nodeIdx == null) {
                        routeError = cand + ": unknown customer stop id '" + stopId + "'";
                        break;
                    }
                    if (seenCustomer[nodeIdx]) {
                        routeError = cand + ": duplicate customer stop id '" + stopId + "'";
                        break;
                    }
                    seenCustomer[nodeIdx] = true;
                    nodes[sIdx] = nodeIdx;
                    totalStops++;
                }
                if (routeError != null) {
                    break;
                }
                routeNodeLists.add(nodes);
            }

            if (routeError != null) {
                lastFailure = routeError;
                continue;
            }
            if (totalStops != instance.customers.size()) {
                lastFailure = cand + ": served " + totalStops + "/" + instance.customers.size() + " customers";
                continue;
            }

            return new WarmStartLoadResult(true, "OK", expectedName, routeNodeLists, null);
        }

        return new WarmStartLoadResult(
                false,
                sawExisting ? "WARM_START_INCOMPLETE" : "WARM_START_MISSING",
                expectedName,
                List.of(),
                lastFailure);
    }

    private static final class MiniJsonParser {
        private final String src;
        private int pos;

        private MiniJsonParser(String src) {
            this.src = src;
        }

        static Object parse(String src) {
            MiniJsonParser p = new MiniJsonParser(src);
            Object val = p.readValue();
            p.skipWs();
            if (p.pos != p.src.length()) {
                throw new IllegalArgumentException("Trailing characters at pos " + p.pos);
            }
            return val;
        }

        private void skipWs() {
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        private Object readValue() {
            skipWs();
            if (pos >= src.length()) {
                throw new IllegalArgumentException("Unexpected end of JSON");
            }
            char c = src.charAt(pos);
            return switch (c) {
                case '{' -> readObject();
                case '[' -> readArray();
                case '"' -> readString();
                case 't' -> readLiteral("true", Boolean.TRUE);
                case 'f' -> readLiteral("false", Boolean.FALSE);
                case 'n' -> readLiteral("null", null);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        yield readNumber();
                    }
                    throw new IllegalArgumentException("Unexpected char '" + c + "' at pos " + pos);
                }
            };
        }

        private Map<String, Object> readObject() {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (pos < src.length() && src.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                if (pos >= src.length() || src.charAt(pos) != '"') {
                    throw new IllegalArgumentException("Expected object key at pos " + pos);
                }
                String key = readString();
                skipWs();
                if (pos >= src.length() || src.charAt(pos) != ':') {
                    throw new IllegalArgumentException("Expected ':' at pos " + pos);
                }
                pos++;
                Object val = readValue();
                map.put(key, val);
                skipWs();
                if (pos >= src.length()) {
                    throw new IllegalArgumentException("Unterminated object");
                }
                char sep = src.charAt(pos++);
                if (sep == '}') {
                    return map;
                }
                if (sep != ',') {
                    throw new IllegalArgumentException("Expected ',' or '}' at pos " + (pos - 1));
                }
            }
        }

        private List<Object> readArray() {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWs();
            if (pos < src.length() && src.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(readValue());
                skipWs();
                if (pos >= src.length()) {
                    throw new IllegalArgumentException("Unterminated array");
                }
                char sep = src.charAt(pos++);
                if (sep == ']') {
                    return list;
                }
                if (sep != ',') {
                    throw new IllegalArgumentException("Expected ',' or ']' at pos " + (pos - 1));
                }
            }
        }

        private String readString() {
            pos++; // '"'
            StringBuilder sb = new StringBuilder();
            while (pos < src.length()) {
                char c = src.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= src.length()) {
                        throw new IllegalArgumentException("Unterminated escape");
                    }
                    char esc = src.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/' -> sb.append(esc);
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > src.length()) {
                                throw new IllegalArgumentException("Invalid unicode escape at pos " + pos);
                            }
                            sb.append((char) Integer.parseInt(src.substring(pos, pos + 4), 16));
                            pos += 4;
                        }
                        default -> throw new IllegalArgumentException("Invalid escape '\\" + esc + "'");
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated string");
        }

        private Object readLiteral(String lit, Object value) {
            if (!src.startsWith(lit, pos)) {
                throw new IllegalArgumentException("Invalid literal at pos " + pos);
            }
            pos += lit.length();
            return value;
        }

        private Number readNumber() {
            int start = pos;
            boolean isFloat = false;
            if (src.charAt(pos) == '-') {
                pos++;
            }
            while (pos < src.length() && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') {
                pos++;
            }
            if (pos < src.length() && src.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                while (pos < src.length() && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') {
                    pos++;
                }
            }
            if (pos < src.length() && (src.charAt(pos) == 'e' || src.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < src.length() && (src.charAt(pos) == '+' || src.charAt(pos) == '-')) {
                    pos++;
                }
                while (pos < src.length() && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') {
                    pos++;
                }
            }
            String token = src.substring(start, pos);
            if (!isFloat) {
                try {
                    return Long.parseLong(token);
                } catch (NumberFormatException ignored) {
                    // fall through to Double
                }
            }
            return Double.parseDouble(token);
        }
    }

    private enum Arm {
        ORT_M0,
        ORT_M1,
        ORT_M1_WS,
        ORT_M0_WS;

        boolean isM0() {
            return this == ORT_M0 || this == ORT_M0_WS;
        }

        boolean isM1() {
            return this == ORT_M1 || this == ORT_M1_WS;
        }

        boolean isWarmStart() {
            return this == ORT_M1_WS || this == ORT_M0_WS;
        }
    }

    private record CliConfig(
            List<Path> instancePaths,
            List<Arm> arms,
            List<Double> deltas,
            int timeLimitS,
            long coeffScaleK,
            FirstSolutionStrategy.Value firstSolution,
            List<Path> warmStartDirs,
            Path outDir,
            Path bundlesDir) {
    }

    private record WarmStartLoadResult(
            boolean ok,
            String status,
            String fileName,
            List<int[]> routeNodeLists,
            String error) {
    }

    private record Customer(int id, double x, double y, int demand, double ready, double due, double service) {
    }

    private record SolomonInstance(
            String name, int vehicleCount, int capacity, Customer depot, List<Customer> customers) {
    }

    private record DistanceBundle(
            double[][] distMeters,
            double[][] timeSeconds,
            long[][] distInt,
            long[][] travelTimeScaled,
            long maxDistInt) {
    }

    private record ExtractedLeg(double distanceMeters, double timeSeconds) {
    }

    private record ExtractedRoute(String vehicleId, List<String> stops, List<ExtractedLeg> legs) {
    }

    private record RunResult(
            boolean solved,
            String status,
            List<ExtractedRoute> routes,
            List<String> unassignedIds,
            double distanceKm,
            double co2Em0Kg,
            double co2Em1Kg,
            long ortoolsObjective,
            double wallSeconds,
            String warmStartFrom,
            Long wsObjective) {
    }
}
