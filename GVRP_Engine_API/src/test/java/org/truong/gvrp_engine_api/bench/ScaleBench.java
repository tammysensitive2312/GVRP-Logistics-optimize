package org.truong.gvrp_engine_api.bench;

import com.graphhopper.GraphHopper;
import com.graphhopper.routing.ev.Subnetwork;
import com.graphhopper.routing.util.DefaultSnapFilter;
import com.graphhopper.routing.util.EdgeFilter;
import com.graphhopper.storage.RoutingCHGraph;
import com.graphhopper.storage.index.LocationIndex;
import com.graphhopper.storage.index.Snap;
import com.graphhopper.util.Constants;
import org.springframework.test.util.ReflectionTestUtils;
import org.truong.gvrp_engine_api.config.EngineLimits;
import org.truong.gvrp_engine_api.distance_matrix.DistanceMatrixService;
import org.truong.gvrp_engine_api.distance_matrix.Impl.ChManyToManyMatrixProvider;
import org.truong.gvrp_engine_api.distance_matrix.Impl.GraphHoperDistanceProvider;
import org.truong.gvrp_engine_api.job.JobRegistry;
import org.truong.gvrp_engine_api.model.Depot;
import org.truong.gvrp_engine_api.model.EngineOptimizationRequest;
import org.truong.gvrp_engine_api.model.OptimizationConfig;
import org.truong.gvrp_engine_api.model.OptimizationResult;
import org.truong.gvrp_engine_api.model.Order;
import org.truong.gvrp_engine_api.model.RouteDetail;
import org.truong.gvrp_engine_api.model.SolutionMetrics;
import org.truong.gvrp_engine_api.model.Stop;
import org.truong.gvrp_engine_api.model.Vehicle;
import org.truong.gvrp_engine_api.model.VehicleType;
import org.truong.gvrp_engine_api.service.ClusterParallelSolver;
import org.truong.gvrp_engine_api.service.LegGeometryService;
import org.truong.gvrp_engine_api.service.OptimizationService;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * End-to-end scale benchmark harness for SCALE-50K-001 on the real Vietnam GraphHopper graph.
 *
 * <p>Plain Java main class (not a JUnit test). Builds deterministic synthetic
 * {@link EngineOptimizationRequest} instances and invokes the real
 * {@link OptimizationService#optimize(EngineOptimizationRequest, JobRegistry.JobHandle)} pipeline
 * (cluster-first, CH many-to-many matrix, solve, sentinel/max-distance assertions,
 * {@link org.truong.gvrp_engine_api.service.SolutionMetricsCalculator}, extraction, leg geometry).
 * Never logs individual coordinates (AGENTS.md §15).
 */
public final class ScaleBench {

    private static final String PROFILE_NAME = "car";

    // Fixed Hanoi region bounding box (TASK.md)
    public static final double LAT_MIN = 20.80;
    public static final double LAT_MAX = 21.25;
    public static final double LON_MIN = 105.55;
    public static final double LON_MAX = 106.05;

    // 4 fixed in-box depots (NW, NE, SW, SE Hanoi)
    public static final double[][] DEPOT_COORDS = {
            {21.055, 105.770},
            {21.045, 105.885},
            {20.965, 105.765},
            {20.960, 105.865}
    };

    // Generator constants (documented in generator.md & REPORT.md)
    public static final int DEMAND_MIN = 1;
    public static final int DEMAND_MAX = 5;
    public static final int SERVICE_MIN_MINUTES = 3;
    public static final int SERVICE_MAX_MINUTES = 5;
    public static final int ORDERS_PER_VEHICLE = 60;
    public static final String ORDER_TW_START = "08:00:00";
    public static final String ORDER_TW_END = "20:00:00";
    public static final double VEHICLE_SHIFT_HOURS = 12.0;
    public static final double COST_WEIGHT = 0.7;
    public static final double CO2_WEIGHT = 0.3;

    // 2 vehicle types: average capacity = (230 + 202) / 2 = 216 = 1.2 * (60 * 3.0)
    public static final int TYPE1_CAPACITY = 230;
    public static final double TYPE1_FIXED_COST_VND = 120_000.0;
    public static final double TYPE1_COST_PER_KM_VND = 4_500.0;
    public static final double TYPE1_COST_PER_HOUR_VND = 45_000.0;
    public static final double TYPE1_EMISSION_G_PER_KM = 260.0;
    public static final double TYPE1_MAX_DISTANCE_KM = 300.0;

    public static final int TYPE2_CAPACITY = 202;
    public static final double TYPE2_FIXED_COST_VND = 140_000.0;
    public static final double TYPE2_COST_PER_KM_VND = 2_200.0;
    public static final double TYPE2_COST_PER_HOUR_VND = 45_000.0;
    public static final double TYPE2_EMISSION_G_PER_KM = 55.0;
    public static final double TYPE2_MAX_DISTANCE_KM = 220.0;

    private static final int MAX_REDRAWS_FACTOR = 20;

    private static final String CSV_HEADER =
            "stage,N,seed,mode,status,reason,"
                    + "cluster_first_ms,matrix_ms,solve_ms,leg_geometry_ms,post_process_ms,total_ms,"
                    + "peak_heap_mib,pool_peak_heap_mib,heap_max_mib,"
                    + "clusters,vehicles,orders_served,orders_unserved,delivered_demand,total_demand,"
                    + "total_distance_km,co2_kg,total_cost_vnd,vehicles_used,assertions_passed,request_sha256\n";

    private ScaleBench() {
    }

    public static void main(String[] args) throws Exception {
        Config cfg = parseArgs(args);
        Path outDir = Paths.get(cfg.outDir);
        Files.createDirectories(outDir);
        Path csvPath = outDir.resolve("runs.csv");

        double heapMaxMib = Runtime.getRuntime().maxMemory() / (1024.0 * 1024.0);
        System.out.printf(Locale.ROOT,
                "[SCALE-BENCH] stage=%s N=%d seed=%d mode=%s maxIter=%d capSec=%d heapMaxMiB=%.1f out=%s%n",
                cfg.stage, cfg.n, cfg.seed, cfg.mode, cfg.maxIterations, cfg.runtimeCapSec,
                heapMaxMib, outDir.toAbsolutePath());

        GraphHoperDistanceProvider provider = new GraphHoperDistanceProvider();
        ReflectionTestUtils.setField(provider, "osmFilePath", cfg.osmPath);
        ReflectionTestUtils.setField(provider, "graphLocation", cfg.graphPath);

        DistanceMatrixService distanceMatrixService = null;
        ClusterParallelSolver clusterParallelSolver = null;

        try {
            long tGraph0 = System.nanoTime();
            provider.init();
            GraphHopper hopper = provider.getGraphHopper();
            if (hopper == null) {
                throw new IllegalStateException("GraphHopper failed to initialize");
            }
            RoutingCHGraph chGraph = hopper.getCHGraphs().get(PROFILE_NAME);
            if (chGraph == null || !chGraph.isEdgeBased()) {
                throw new IllegalStateException("Expected edge-based CH graph for profile '" + PROFILE_NAME + "'");
            }
            System.out.printf(Locale.ROOT,
                    "[SCALE-BENCH] GraphHopper=%s loaded in %.2f s | nodes=%d edges=%d shortcuts=%d%n",
                    Constants.VERSION, (System.nanoTime() - tGraph0) / 1e9,
                    hopper.getBaseGraph().getNodes(), hopper.getBaseGraph().getEdges(), chGraph.getShortcuts());

            GeneratedInstance instance = generateInstance(hopper, cfg.n, cfg.seed, cfg.maxIterations);
            System.out.printf(Locale.ROOT,
                    "[SCALE-BENCH] Generated N=%d orders, V=%d vehicles, 4 depots | totalDemand=%.1f totalCap=%.1f (ratio=%.3f) | redrawn=%d | sha256=%s%n",
                    cfg.n, instance.request.getVehicles().size(),
                    instance.totalDemand, instance.totalCapacity,
                    instance.totalCapacity / Math.max(1.0, instance.totalDemand),
                    instance.redrawn, instance.requestSha256);

            ChManyToManyMatrixProvider m2mProvider = new ChManyToManyMatrixProvider(provider);
            distanceMatrixService = new DistanceMatrixService(provider, m2mProvider, 0, "CH_MANY_TO_MANY");
            clusterParallelSolver = new ClusterParallelSolver(0);
            LegGeometryService legGeometryService = new LegGeometryService(provider);
            JobRegistry jobRegistry = new JobRegistry();
            EngineLimits engineLimits = new EngineLimits(
                    20_000, 16, 50_000, 5_000, 500, 500, cfg.runtimeCapSec);

            OptimizationService optimizationService = new OptimizationService(
                    distanceMatrixService,
                    null,
                    jobRegistry,
                    legGeometryService,
                    engineLimits,
                    clusterParallelSolver,
                    cfg.mode);

            // Reset peak heap counters and start live heap sampler before optimization
            resetPeakHeap();
            HeapSampler sampler = new HeapSampler();
            sampler.start();

            long tRun0 = System.nanoTime();
            try {
                JobRegistry.JobHandle handle = jobRegistry.register(cfg.seed);
                OptimizationResult result = optimizationService.optimize(instance.request, handle);
                sampler.stop();

                double peakHeapMib = sampler.peakBytes() / (1024.0 * 1024.0);
                double poolPeakHeapMib = readPoolPeakHeapMb();
                OptimizationService.RunDiagnostics diag = optimizationService.lastRunDiagnostics();

                boolean assertionsPassed = verifyResultIntegrity(result, cfg.n);
                SolutionMetrics m = result.getSelected().getMetrics();
                String status = diag.runtimeCapHit() ? "capped" : "ok";
                String reason = diag.runtimeCapHit() ? "runtime_cap_" + cfg.runtimeCapSec + "s" : "";

                double clusterFirstMs = diag.clusterFirstNanos() / 1e6;
                double matrixMs = diag.matrixNanos() / 1e6;
                double solveMs = diag.solveNanos() / 1e6;
                double legGeoMs = diag.legGeometryNanos() / 1e6;
                double postMs = diag.postProcessNanos() / 1e6;
                double totalMs = diag.totalNanos() / 1e6;

                System.out.printf(Locale.ROOT,
                        "[SCALE-BENCH] RESULT stage=%s N=%d seed=%d mode=%s status=%s | "
                                + "cluster=%.1fms matrix=%.1fms solve=%.1fms legGeo=%.1fms post=%.1fms total=%.1fms (%.2fs) | "
                                + "peakHeap=%.1fMiB (poolSum=%.1fMiB) | clusters=%d vehicles=%d used=%d | "
                                + "served=%d unserved=%d demand=%.1f/%.1f | dist=%.3fkm co2=%.3fkg cost=%.2fVND | assertions=%s%n",
                        cfg.stage, cfg.n, cfg.seed, cfg.mode, status,
                        clusterFirstMs, matrixMs, solveMs, legGeoMs, postMs, totalMs, totalMs / 1000.0,
                        peakHeapMib, poolPeakHeapMib,
                        diag.clusterCount(), instance.request.getVehicles().size(), m.getVehiclesUsed(),
                        m.getOrdersServed(), m.getOrdersUnserved(), m.getServedDemand(), instance.totalDemand,
                        m.getTotalDistance(), m.getTotalCo2Kg(), m.getTotalCostVnd(), assertionsPassed);

                appendCsv(csvPath, String.format(Locale.ROOT,
                        "%s,%d,%d,%s,%s,%s,%.2f,%.2f,%.2f,%.2f,%.2f,%.2f,%.2f,%.2f,%.2f,%d,%d,%d,%d,%.2f,%.2f,%.4f,%.4f,%.2f,%d,%s,%s%n",
                        cfg.stage, cfg.n, cfg.seed, cfg.mode, status, sanitizeCsv(reason),
                        clusterFirstMs, matrixMs, solveMs, legGeoMs, postMs, totalMs,
                        peakHeapMib, poolPeakHeapMib, heapMaxMib,
                        diag.clusterCount(), instance.request.getVehicles().size(),
                        m.getOrdersServed(), m.getOrdersUnserved(), m.getServedDemand(), instance.totalDemand,
                        m.getTotalDistance(), m.getTotalCo2Kg(), m.getTotalCostVnd(),
                        m.getVehiclesUsed(), assertionsPassed, instance.requestSha256));

                if (!assertionsPassed) {
                    throw new IllegalStateException("Result integrity verification failed");
                }
            } catch (Throwable ex) {
                sampler.stop();
                double totalMs = (System.nanoTime() - tRun0) / 1e6;
                double peakHeapMib = sampler.peakBytes() / (1024.0 * 1024.0);
                double poolPeakHeapMib = readPoolPeakHeapMb();
                String reason = ex.getClass().getSimpleName() + ": " + String.valueOf(ex.getMessage());
                System.err.printf(Locale.ROOT,
                        "[SCALE-BENCH] FAILED stage=%s N=%d seed=%d mode=%s after %.1f ms | peakHeap=%.1f MiB | %s%n",
                        cfg.stage, cfg.n, cfg.seed, cfg.mode, totalMs, peakHeapMib, reason);
                ex.printStackTrace(System.err);

                appendCsv(csvPath, String.format(Locale.ROOT,
                        "%s,%d,%d,%s,failed,%s,0,0,0,0,0,%.2f,%.2f,%.2f,%.2f,0,%d,0,%d,0,%.2f,0,0,0,0,false,%s%n",
                        cfg.stage, cfg.n, cfg.seed, cfg.mode, sanitizeCsv(reason),
                        totalMs, peakHeapMib, poolPeakHeapMib, heapMaxMib,
                        instance.request.getVehicles().size(), cfg.n, instance.totalDemand,
                        instance.requestSha256));
                System.exit(1);
            }
        } finally {
            if (clusterParallelSolver != null) {
                clusterParallelSolver.shutdownPool();
            }
            if (distanceMatrixService != null) {
                distanceMatrixService.shutdownPool();
            }
            provider.cleanup();
        }
    }

    /**
     * Generates a deterministic synthetic {@link EngineOptimizationRequest} for {@code (n, seed)}.
     * Identical for both MONOLITHIC and CLUSTER_PARALLEL modes.
     */
    private static GeneratedInstance generateInstance(GraphHopper hopper, int n, long seed, int maxIterations)
            throws Exception {
        RoutingCHGraph chGraph = hopper.getCHGraphs().get(PROFILE_NAME);
        EdgeFilter snapFilter = new DefaultSnapFilter(
                chGraph.getWeighting(),
                hopper.getEncodingManager().getBooleanEncodedValue(Subnetwork.key(PROFILE_NAME)));
        LocationIndex locationIndex = hopper.getLocationIndex();

        // 1. 4 fixed in-box depots
        List<Depot> depots = new ArrayList<>(DEPOT_COORDS.length);
        for (int d = 0; d < DEPOT_COORDS.length; d++) {
            double lat = DEPOT_COORDS[d][0];
            double lon = DEPOT_COORDS[d][1];
            Snap snap = locationIndex.findClosest(lat, lon, snapFilter);
            if (!snap.isValid()) {
                throw new IllegalStateException("Fixed depot " + (d + 1) + " did not snap to car subnetwork");
            }
            depots.add(new Depot((long) (d + 1), "DEPOT-" + (d + 1), "Synthetic Depot " + (d + 1), lat, lon));
        }

        // 2. 2 vehicle types (Small Diesel Truck vs Electric Van)
        VehicleType diesel = new VehicleType();
        diesel.setId(1L);
        diesel.setTypeName("SMALL_DIESEL_TRUCK");
        diesel.setCapacity(TYPE1_CAPACITY);
        diesel.setFixedCost(TYPE1_FIXED_COST_VND);
        diesel.setCostPerKm(TYPE1_COST_PER_KM_VND);
        diesel.setCostPerHour(TYPE1_COST_PER_HOUR_VND);
        diesel.setMaxDistance(TYPE1_MAX_DISTANCE_KM);
        diesel.setMaxDuration(VEHICLE_SHIFT_HOURS);
        diesel.setEmissionFactor(TYPE1_EMISSION_G_PER_KM);

        VehicleType ev = new VehicleType();
        ev.setId(2L);
        ev.setTypeName("ELECTRIC_VAN");
        ev.setCapacity(TYPE2_CAPACITY);
        ev.setFixedCost(TYPE2_FIXED_COST_VND);
        ev.setCostPerKm(TYPE2_COST_PER_KM_VND);
        ev.setCostPerHour(TYPE2_COST_PER_HOUR_VND);
        ev.setMaxDistance(TYPE2_MAX_DISTANCE_KM);
        ev.setMaxDuration(VEHICLE_SHIFT_HOURS);
        ev.setEmissionFactor(TYPE2_EMISSION_G_PER_KM);
        List<VehicleType> vehicleTypes = List.of(diesel, ev);

        // 3. Vehicles = ceil(N / 60), round-robin across 4 depots and 2 types
        int numVehicles = (int) Math.ceil((double) n / ORDERS_PER_VEHICLE);
        List<Vehicle> vehicles = new ArrayList<>(numVehicles);
        double totalCapacity = 0.0;
        for (int v = 0; v < numVehicles; v++) {
            long id = v + 1L;
            long depotId = 1L + (v % depots.size());
            long typeId = 1L + (v % 2);
            Vehicle veh = new Vehicle();
            veh.setId(id);
            veh.setVehicleLicensePlate("SYN-" + String.format(Locale.ROOT, "%04d", id));
            veh.setVehicleTypeId(typeId);
            veh.setStartDepotId(depotId);
            veh.setEndDepotId(depotId);
            vehicles.add(veh);
            totalCapacity += (typeId == 1L ? TYPE1_CAPACITY : TYPE2_CAPACITY);
        }

        // 4. Orders: uniform in box, snapped to car subnetwork; demand 1..5, service 3..5 min
        Random rng = new Random(seed);
        List<Order> orders = new ArrayList<>(n);
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        ByteBuffer buf = ByteBuffer.allocate(32);

        double totalDemand = 0.0;
        int redrawn = 0;
        int maxRedraws = Math.max(100_000, n * MAX_REDRAWS_FACTOR);

        for (int i = 0; i < n; i++) {
            double lat;
            double lon;
            while (true) {
                lat = LAT_MIN + rng.nextDouble() * (LAT_MAX - LAT_MIN);
                lon = LON_MIN + rng.nextDouble() * (LON_MAX - LON_MIN);
                Snap snap = locationIndex.findClosest(lat, lon, snapFilter);
                if (snap.isValid()) {
                    break;
                }
                redrawn++;
                if (redrawn > maxRedraws) {
                    throw new IllegalStateException("Exceeded max redraws (" + maxRedraws + ")");
                }
            }
            int demand = DEMAND_MIN + rng.nextInt(DEMAND_MAX - DEMAND_MIN + 1);
            int serviceMin = SERVICE_MIN_MINUTES + rng.nextInt(SERVICE_MAX_MINUTES - SERVICE_MIN_MINUTES + 1);
            totalDemand += demand;

            Order ord = new Order();
            ord.setId(i + 1L);
            ord.setOrderCode("SYN-ORD-" + (i + 1));
            ord.setLatitude(lat);
            ord.setLongitude(lon);
            ord.setDemand((double) demand);
            ord.setServiceTime(serviceMin);
            ord.setTimeWindowStart(ORDER_TW_START);
            ord.setTimeWindowEnd(ORDER_TW_END);
            orders.add(ord);

            buf.clear();
            buf.putDouble(lat).putDouble(lon).putInt(demand).putInt(serviceMin).putLong(i + 1L);
            sha.update(buf.array());
        }

        OptimizationConfig config = new OptimizationConfig();
        config.setCostWeight(COST_WEIGHT);
        config.setCo2Weight(CO2_WEIGHT);
        config.setMaxIterations(maxIterations);
        config.setNumThreads(1);
        config.setSeed(seed);
        config.setEnableParetoAnalysis(false);

        EngineOptimizationRequest req = new EngineOptimizationRequest(
                seed, depots, orders, vehicleTypes, vehicles, config);
        String digest = HexFormat.of().formatHex(sha.digest()).substring(0, 16);
        return new GeneratedInstance(req, totalDemand, totalCapacity, redrawn, digest);
    }

    /** Independently verifies served + unserved partition integrity on the returned OptimizationResult. */
    private static boolean verifyResultIntegrity(OptimizationResult result, int expectedOrders) {
        if (result == null || result.getSelected() == null || result.getSelected().getMetrics() == null) {
            return false;
        }
        SolutionMetrics m = result.getSelected().getMetrics();
        if (m.getOrdersServed() + m.getOrdersUnserved() != expectedOrders) {
            System.err.printf(Locale.ROOT, "[INTEGRITY] served(%d) + unserved(%d) != expected(%d)%n",
                    m.getOrdersServed(), m.getOrdersUnserved(), expectedOrders);
            return false;
        }
        Set<Long> seenOrders = new HashSet<>(expectedOrders * 2);
        int routeCustomerCount = 0;
        for (RouteDetail route : result.getRoutes()) {
            List<Stop> stops = route.getStops();
            if (stops == null || stops.size() < 2) {
                System.err.println("[INTEGRITY] route has < 2 stops");
                return false;
            }
            for (int i = 0; i < stops.size(); i++) {
                Stop s = stops.get(i);
                if ("CUSTOMER".equals(s.getType())) {
                    routeCustomerCount++;
                    if (s.getOrderId() == null || !seenOrders.add(s.getOrderId())) {
                        System.err.println("[INTEGRITY] duplicate or null orderId in routes: " + s.getOrderId());
                        return false;
                    }
                }
            }
        }
        for (var u : result.getUnassignedOrders()) {
            if (u.getOrderId() == null || !seenOrders.add(u.getOrderId())) {
                System.err.println("[INTEGRITY] duplicate or null orderId in unassigned: " + u.getOrderId());
                return false;
            }
        }
        if (routeCustomerCount != m.getOrdersServed() || seenOrders.size() != expectedOrders) {
            System.err.printf(Locale.ROOT, "[INTEGRITY] routeCustomers=%d metricsServed=%d uniqueSeen=%d expected=%d%n",
                    routeCustomerCount, m.getOrdersServed(), seenOrders.size(), expectedOrders);
            return false;
        }
        if (!Double.isFinite(m.getTotalDistance()) || !Double.isFinite(m.getTotalCo2Kg())
                || !Double.isFinite(m.getTotalCostVnd())) {
            System.err.println("[INTEGRITY] non-finite metrics");
            return false;
        }
        return true;
    }

    private static void resetPeakHeap() {
        System.gc();
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP) {
                pool.resetPeakUsage();
            }
        }
    }

    private static double readPoolPeakHeapMb() {
        long peakBytes = 0L;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP) {
                peakBytes += pool.getPeakUsage().getUsed();
            }
        }
        return peakBytes / (1024.0 * 1024.0);
    }

    private static void appendCsv(Path file, String row) throws IOException {
        boolean exists = Files.exists(file);
        String content = exists ? row : CSV_HEADER + row;
        Files.writeString(file, content, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static String sanitizeCsv(String s) {
        if (s == null) return "";
        return s.replace(',', ';').replace('\n', ' ').replace('\r', ' ').trim();
    }

    private static Config parseArgs(String[] args) {
        String stage = "A";
        int n = 2000;
        long seed = 1L;
        String mode = "CLUSTER_PARALLEL";
        int maxIterations = 2000;
        long runtimeCapSec = EngineLimits.DEFAULT_MAX_RUNTIME_SECONDS;
        String outDir = ".";
        String osmPath = "";
        String graphPath = "";

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--stage" -> stage = args[++i];
                case "--n" -> n = Integer.parseInt(args[++i]);
                case "--seed" -> seed = Long.parseLong(args[++i]);
                case "--mode" -> mode = args[++i];
                case "--max-iter" -> maxIterations = Integer.parseInt(args[++i]);
                case "--runtime-cap-sec" -> runtimeCapSec = Long.parseLong(args[++i]);
                case "--out" -> outDir = args[++i];
                case "--osm" -> osmPath = args[++i];
                case "--graph" -> graphPath = args[++i];
                default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
            }
        }
        if (osmPath.isBlank() || graphPath.isBlank()) {
            throw new IllegalArgumentException("--osm and --graph are required");
        }
        return new Config(stage, n, seed, mode, maxIterations, runtimeCapSec, outDir, osmPath, graphPath);
    }

    private record Config(
            String stage,
            int n,
            long seed,
            String mode,
            int maxIterations,
            long runtimeCapSec,
            String outDir,
            String osmPath,
            String graphPath) {
    }

    private record GeneratedInstance(
            EngineOptimizationRequest request,
            double totalDemand,
            double totalCapacity,
            int redrawn,
            String requestSha256) {
    }

    /** Samples simultaneous JVM heap usage every 100 ms to capture true peak live+garbage heap. */
    private static final class HeapSampler {
        private final MemoryMXBean memoryBean = ManagementFactory.getMemoryMXBean();
        private final AtomicBoolean running = new AtomicBoolean(false);
        private final AtomicLong peak = new AtomicLong(0L);
        private Thread thread;

        void start() {
            running.set(true);
            peak.set(memoryBean.getHeapMemoryUsage().getUsed());
            thread = new Thread(() -> {
                while (running.get()) {
                    long used = memoryBean.getHeapMemoryUsage().getUsed();
                    peak.accumulateAndGet(used, Math::max);
                    try {
                        Thread.sleep(100L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }, "scale-bench-heap-sampler");
            thread.setDaemon(true);
            thread.start();
        }

        void stop() {
            running.set(false);
            long used = memoryBean.getHeapMemoryUsage().getUsed();
            peak.accumulateAndGet(used, Math::max);
            if (thread != null) {
                thread.interrupt();
                try {
                    thread.join(500L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        long peakBytes() {
            return peak.get();
        }
    }
}
