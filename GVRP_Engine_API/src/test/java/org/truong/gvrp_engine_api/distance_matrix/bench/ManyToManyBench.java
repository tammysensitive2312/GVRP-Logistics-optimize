package org.truong.gvrp_engine_api.distance_matrix.bench;

import com.graphhopper.GHRequest;
import com.graphhopper.GHResponse;
import com.graphhopper.GraphHopper;
import com.graphhopper.ResponsePath;
import com.graphhopper.routing.ev.Subnetwork;
import com.graphhopper.routing.util.DefaultSnapFilter;
import com.graphhopper.routing.util.EdgeFilter;
import com.graphhopper.routing.weighting.Weighting;
import com.graphhopper.storage.BaseGraph;
import com.graphhopper.storage.RoutingCHGraph;
import com.graphhopper.storage.index.LocationIndex;
import com.graphhopper.storage.index.Snap;
import com.graphhopper.util.Constants;
import com.graphhopper.util.EdgeExplorer;
import com.graphhopper.util.Parameters;
import org.springframework.test.util.ReflectionTestUtils;
import org.truong.gvrp_engine_api.distance_matrix.BlockDiagonalCostMatrix;
import org.truong.gvrp_engine_api.distance_matrix.DistanceMatrix;
import org.truong.gvrp_engine_api.distance_matrix.DistanceMatrixEntry;
import org.truong.gvrp_engine_api.distance_matrix.DistanceMatrixService;
import org.truong.gvrp_engine_api.distance_matrix.Impl.ChManyToManyMatrixProvider;
import org.truong.gvrp_engine_api.distance_matrix.Impl.GraphHoperDistanceProvider;
import org.truong.gvrp_engine_api.distance_matrix.MatrixMask;
import org.truong.gvrp_engine_api.distance_matrix.OptCoordinates;
import org.truong.gvrp_engine_api.distance_matrix.m2m.EdgeBasedChManyToMany;
import org.truong.gvrp_engine_api.distance_matrix.m2m.LocationPhantom;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

/**
 * Benchmark and equivalence harness for MATRIX-M2M-001 on the real Vietnam GraphHopper graph.
 *
 * <p>Plain Java main class (not a JUnit test). Never logs individual coordinates (only seed and bbox).
 */
public final class ManyToManyBench {

    private static final String PROFILE_NAME = "car";

    // Hanoi equivalence/dense-speed box (identical to MatrixTimingBench)
    private static final double EQUIV_LAT_MIN = 20.95;
    private static final double EQUIV_LAT_MAX = 21.10;
    private static final double EQUIV_LON_MIN = 105.75;
    private static final double EQUIV_LON_MAX = 105.90;

    // Larger Hanoi region box for BLOCK-layout scaling benchmarks
    private static final double BLOCK_LAT_MIN = 20.80;
    private static final double BLOCK_LAT_MAX = 21.25;
    private static final double BLOCK_LON_MIN = 105.55;
    private static final double BLOCK_LON_MAX = 106.05;
    private static final int CLUSTER_TARGET_SIZE = 150;

    private static final double EXACT_DIST_TOL_M = 0.001;
    private static final double TIE_REL_WEIGHT_TOL = 1e-9;
    private static final int MAX_REDRAWS = 200_000;
    private static final int V0_SAMPLE_PAIRS_N500 = 25_000;

    private ManyToManyBench() {
    }

    public static void main(String[] args) throws Exception {
        Config cfg = parseArgs(args);
        Path outDir = Paths.get(cfg.outDir);
        Files.createDirectories(outDir);

        System.out.printf(Locale.ROOT,
                "[M2M-BENCH] mode=%s out=%s equivSeed=%d blockSeed=%d%n",
                cfg.mode, outDir.toAbsolutePath(), cfg.equivSeed, cfg.blockSeed);

        GraphHoperDistanceProvider provider = new GraphHoperDistanceProvider();
        ReflectionTestUtils.setField(provider, "osmFilePath", cfg.osmPath);
        ReflectionTestUtils.setField(provider, "graphLocation", cfg.graphPath);

        try {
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
                    "[M2M-BENCH] GraphHopper=%s nodes=%d edges=%d shortcuts=%d chEdgeBased=%s chHasTurnCosts=%s%n",
                    Constants.VERSION,
                    hopper.getBaseGraph().getNodes(),
                    hopper.getBaseGraph().getEdges(),
                    chGraph.getShortcuts(),
                    chGraph.isEdgeBased(),
                    chGraph.hasTurnCosts());

            switch (cfg.mode) {
                case "equiv50" -> runEquivalence(provider, hopper, 50, cfg.equivSeed, outDir, false);
                case "equiv200" -> runEquivalence(provider, hopper, 200, cfg.equivSeed, outDir, true);
                case "equiv500" -> runEquivalence(provider, hopper, 500, cfg.equivSeed, outDir, true);
                case "block2000" -> runBlockBenchmark(provider, hopper, 2000, cfg.blockSeed, true, outDir);
                case "block5000" -> runBlockBenchmark(provider, hopper, 5000, cfg.blockSeed, false, outDir);
                case "block18000" -> runBlockBenchmark(provider, hopper, 18000, cfg.blockSeed, false, outDir);
                case "all" -> {
                    runEquivalence(provider, hopper, 50, cfg.equivSeed, outDir, false);
                    runEquivalence(provider, hopper, 200, cfg.equivSeed, outDir, true);
                    runEquivalence(provider, hopper, 500, cfg.equivSeed, outDir, true);
                    runBlockBenchmark(provider, hopper, 2000, cfg.blockSeed, true, outDir);
                    runBlockBenchmark(provider, hopper, 5000, cfg.blockSeed, false, outDir);
                    runBlockBenchmark(provider, hopper, 18000, cfg.blockSeed, false, outDir);
                }
                default -> throw new IllegalArgumentException("Unknown --mode: " + cfg.mode);
            }
        } finally {
            provider.cleanup();
        }
    }

    // ==================== VERIFICATION B + C (SINGLE-THREAD EQUIVALENCE & SPEED) ====================

    private static void runEquivalence(GraphHoperDistanceProvider provider,
                                       GraphHopper hopper,
                                       int n,
                                       long seed,
                                       Path outDir,
                                       boolean recordSingleThreadTiming) throws IOException {
        System.out.printf(Locale.ROOT,
                "%n[M2M-BENCH] === Equivalence + Single-Thread Run: n=%d seed=%d box=[%.2f..%.2f, %.2f..%.2f] ===%n",
                n, seed, EQUIV_LAT_MIN, EQUIV_LAT_MAX, EQUIV_LON_MIN, EQUIV_LON_MAX);

        PointGenResult gen = generateEquivPoints(provider, n, seed);
        List<OptCoordinates> coords = gen.points;
        long totalPairs = (long) n * (n - 1);
        System.out.printf(Locale.ROOT, "[M2M-BENCH] Generated n=%d points (redrawn=%d, pairs=%d)%n",
                n, gen.redrawn, totalPairs);

        BaseGraph baseGraph = hopper.getBaseGraph();
        RoutingCHGraph chGraph = hopper.getCHGraphs().get(PROFILE_NAME);
        Weighting weighting = chGraph.getWeighting();
        LocationIndex locationIndex = hopper.getLocationIndex();
        EdgeFilter snapFilter = new DefaultSnapFilter(
                weighting,
                hopper.getEncodingManager().getBooleanEncodedValue(Subnetwork.key(PROFILE_NAME)));
        EdgeBasedChManyToMany m2m = new EdgeBasedChManyToMany(baseGraph, chGraph, weighting);

        // Warmup on first min(25, n) points for M2M and min(20, n) points for V0
        int wCount = Math.min(25, n);
        runSingleThreadM2m(provider, baseGraph, locationIndex, snapFilter, weighting, m2m,
                coords.subList(0, wCount));
        int v0Warm = Math.min(20, n);
        for (int i = 0; i < v0Warm; i++) {
            for (int j = 0; j < v0Warm; j++) {
                if (i != j) provider.fetch(coords.get(i), coords.get(j));
            }
        }

        // 1) Run CH_MANY_TO_MANY single-threaded (timed end-to-end: phantoms + searches + join + unpack + fallbacks)
        M2mMatrix m2mRes = runSingleThreadM2m(provider, baseGraph, locationIndex, snapFilter, weighting, m2m, coords);
        double m2mTotalMs = m2mRes.totalNanos / 1e6;
        double m2mMsPerPair = m2mTotalMs / totalPairs;
        System.out.printf(Locale.ROOT,
                "[M2M-BENCH] M2M 1-thread n=%d: total=%.3f ms (%.6f ms/pair) | phantom=%.3f ms m2m+fb=%.3f ms | "
                        + "chunks=%d bucketEntries=%d maxChunkEntries=%d | fallbacks=%d(inv=%d,id=%d,same=%d,noPath=%d) failures=%d%n",
                n, m2mTotalMs, m2mMsPerPair,
                m2mRes.phantomNanos / 1e6, m2mRes.computeNanos / 1e6,
                m2mRes.stats.chunks(), m2mRes.stats.totalBucketEntries(), m2mRes.stats.maxBucketEntriesPerChunk(),
                m2mRes.stats.totalFallbacks(),
                m2mRes.stats.fallbackInvalidSnap(), m2mRes.stats.fallbackIdenticalSnap(),
                m2mRes.stats.fallbackSameEdge(), m2mRes.stats.fallbackNoPath(),
                m2mRes.failures);

        // 2) Run V0 (provider.fetch) for equivalence AND single-thread speed
        double[][] v0Dist = new double[n][n];
        long[][] v0TimeMs = new long[n][n];
        double[][] v0StoredSec = new double[n][n];
        boolean[][] v0Failed = new boolean[n][n];

        double v0SingleThreadTotalMs;
        double v0SingleThreadMsPerPair;
        boolean v0Estimated;
        long v0MeasuredPairs;

        if (n <= 200) {
            // Exact single-thread full V0 run
            long t0 = System.nanoTime();
            for (int i = 0; i < n; i++) {
                OptCoordinates from = coords.get(i);
                for (int j = 0; j < n; j++) {
                    if (i == j) continue;
                    try {
                        DistanceMatrixEntry e = provider.fetch(from, coords.get(j));
                        v0Dist[i][j] = e.distanceMeters();
                        v0TimeMs[i][j] = e.time().toMillis();
                        v0StoredSec[i][j] = e.timeSeconds();
                    } catch (Exception ex) {
                        v0Failed[i][j] = true;
                    }
                }
            }
            long elapsed = System.nanoTime() - t0;
            v0SingleThreadTotalMs = elapsed / 1e6;
            v0SingleThreadMsPerPair = v0SingleThreadTotalMs / totalPairs;
            v0Estimated = false;
            v0MeasuredPairs = totalPairs;
        } else {
            // For n = 500:
            // (a) Single-thread V0 speed estimated from random sample of V0_SAMPLE_PAIRS_N500 (>= 20,000) pairs
            Random sampleRng = new Random(seed ^ 0x5A5A5A5AL);
            int[] sampleSrc = new int[V0_SAMPLE_PAIRS_N500];
            int[] sampleTgt = new int[V0_SAMPLE_PAIRS_N500];
            for (int k = 0; k < V0_SAMPLE_PAIRS_N500; k++) {
                int s = sampleRng.nextInt(n);
                int t = sampleRng.nextInt(n - 1);
                if (t >= s) t++;
                sampleSrc[k] = s;
                sampleTgt[k] = t;
            }
            long sampleBh = 0L;
            long ts0 = System.nanoTime();
            for (int k = 0; k < V0_SAMPLE_PAIRS_N500; k++) {
                DistanceMatrixEntry e = provider.fetch(coords.get(sampleSrc[k]), coords.get(sampleTgt[k]));
                sampleBh += e.time().toMillis();
            }
            long sampleElapsed = System.nanoTime() - ts0;
            double sampleMs = sampleElapsed / 1e6;
            v0SingleThreadMsPerPair = sampleMs / V0_SAMPLE_PAIRS_N500;
            v0SingleThreadTotalMs = v0SingleThreadMsPerPair * totalPairs;
            v0Estimated = true;
            v0MeasuredPairs = V0_SAMPLE_PAIRS_N500;
            System.out.printf(Locale.ROOT,
                    "[M2M-BENCH] V0 1-thread sample (n=%d, samplePairs=%d): %.3f ms (%.6f ms/pair -> est full %.3f ms, bh=%d)%n",
                    n, V0_SAMPLE_PAIRS_N500, sampleMs, v0SingleThreadMsPerPair, v0SingleThreadTotalMs, sampleBh);

            // (b) Full V0 equivalence oracle over all 249,500 pairs (parallelized for wall-clock efficiency)
            int par = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
            ForkJoinPool oraclePool = new ForkJoinPool(par);
            long to0 = System.nanoTime();
            try {
                oraclePool.submit(() -> IntStream.range(0, n).parallel().forEach(i -> {
                    OptCoordinates from = coords.get(i);
                    for (int j = 0; j < n; j++) {
                        if (i == j) continue;
                        try {
                            DistanceMatrixEntry e = provider.fetch(from, coords.get(j));
                            v0Dist[i][j] = e.distanceMeters();
                            v0TimeMs[i][j] = e.time().toMillis();
                            v0StoredSec[i][j] = e.timeSeconds();
                        } catch (Exception ex) {
                            v0Failed[i][j] = true;
                        }
                    }
                })).join();
            } finally {
                oraclePool.shutdown();
            }
            System.out.printf(Locale.ROOT,
                    "[M2M-BENCH] V0 full oracle (n=%d, pairs=%d, threads=%d): %.3f ms%n",
                    n, totalPairs, par, (System.nanoTime() - to0) / 1e6);
        }

        // 3) Compare every ordered pair (i != j)
        long exactCount = 0L;
        long tieCount = 0L;
        long mismatchCount = 0L;
        long storedDiffCount = 0L;
        long storedBitDiffCount = 0L;
        double maxExactDDist = 0.0;
        double maxTieDDist = 0.0;
        long maxTieDTimeMs = 0L;
        double maxMismatchDDist = 0.0;
        long maxMismatchDTimeMs = 0L;
        int loggedMismatches = 0;

        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                if (i == j) continue;

                boolean f0 = v0Failed[i][j];
                boolean fm = m2mRes.failed[i][j];
                if (f0 || fm) {
                    if (f0 == fm) {
                        exactCount++;
                    } else {
                        mismatchCount++;
                        storedDiffCount++;
                        if (loggedMismatches < 30) {
                            System.out.printf(Locale.ROOT,
                                    "[MISMATCH] n=%d pair (%d->%d): failure status differs (v0Failed=%s m2mFailed=%s)%n",
                                    n, i, j, f0, fm);
                            loggedMismatches++;
                        }
                    }
                    continue;
                }

                double d0 = v0Dist[i][j];
                double dm = m2mRes.dist[i][j];
                long t0 = v0TimeMs[i][j];
                long tm = m2mRes.timeMs[i][j];
                double s0 = v0StoredSec[i][j];
                double sm = Duration.ofMillis(tm).getSeconds();

                double absDDist = Math.abs(dm - d0);
                long absDTime = Math.abs(tm - t0);

                if (Double.compare(d0, dm) != 0 || Double.compare(s0, sm) != 0) {
                    storedBitDiffCount++;
                    if (absDDist > EXACT_DIST_TOL_M || s0 != sm) {
                        storedDiffCount++;
                    }
                }

                if (absDDist <= EXACT_DIST_TOL_M && absDTime == 0L) {
                    exactCount++;
                    if (absDDist > maxExactDDist) maxExactDDist = absDDist;
                } else {
                    // Query GraphHopper directly to get V0's exact route weight and classify TIE vs MISMATCH
                    double v0Weight = fetchRouteWeight(hopper, coords.get(i), coords.get(j));
                    double m2mWeight = m2mRes.weight[i][j];
                    double relW = Math.abs(m2mWeight - v0Weight) / Math.max(1.0, Math.abs(v0Weight));
                    if (Double.isFinite(v0Weight) && Double.isFinite(m2mWeight) && relW <= TIE_REL_WEIGHT_TOL) {
                        tieCount++;
                        if (absDDist > maxTieDDist) maxTieDDist = absDDist;
                        if (absDTime > maxTieDTimeMs) maxTieDTimeMs = absDTime;
                    } else {
                        mismatchCount++;
                        if (absDDist > maxMismatchDDist) maxMismatchDDist = absDDist;
                        if (absDTime > maxMismatchDTimeMs) maxMismatchDTimeMs = absDTime;
                        if (loggedMismatches < 30) {
                            System.out.printf(Locale.ROOT,
                                    "[MISMATCH] n=%d pair (%d->%d): v0=(w=%.9f, d=%.4f m, t=%d ms) m2m=(w=%.9f, d=%.4f m, t=%d ms) relW=%.3e |dD|=%.4f m |dT|=%d ms fb=%s%n",
                                    n, i, j, v0Weight, d0, t0, m2mWeight, dm, tm, relW, absDDist, absDTime, m2mRes.fallbackUsed[i][j]);
                            loggedMismatches++;
                        }
                    }
                }
            }
        }

        System.out.printf(Locale.ROOT,
                "[EQUIV] n=%d pairs=%d | EXACT=%d (max|dD|=%.6f m) | TIE=%d (max|dD|=%.4f m, max|dT|=%d ms) | "
                        + "MISMATCH=%d (max|dD|=%.4f m, max|dT|=%d ms) | storedDiff(>1mm or sec)=%d storedBitDiff=%d | fallbacks=%d%n",
                n, totalPairs, exactCount, maxExactDDist,
                tieCount, maxTieDDist, maxTieDTimeMs,
                mismatchCount, maxMismatchDDist, maxMismatchDTimeMs,
                storedDiffCount, storedBitDiffCount, m2mRes.stats.totalFallbacks());

        appendEquivalenceCsv(outDir.resolve("equivalence.csv"),
                "DENSE", n, totalPairs, exactCount, tieCount, mismatchCount,
                maxExactDDist, maxTieDDist, maxTieDTimeMs, maxMismatchDDist, maxMismatchDTimeMs,
                storedDiffCount, m2mRes.stats.totalFallbacks(),
                m2mRes.stats.fallbackInvalidSnap(), m2mRes.stats.fallbackIdenticalSnap(),
                m2mRes.stats.fallbackSameEdge(), m2mRes.stats.fallbackNoPath());

        if (recordSingleThreadTiming) {
            appendTimingCsv(outDir.resolve("timing.csv"),
                    "SINGLE_THREAD_DENSE", "V0_PAIRWISE", n, 1, totalPairs, v0MeasuredPairs, v0Estimated,
                    v0SingleThreadTotalMs, v0SingleThreadMsPerPair, 0L, 0L, 0L, 0.0);
            appendTimingCsv(outDir.resolve("timing.csv"),
                    "SINGLE_THREAD_DENSE", "CH_MANY_TO_MANY", n, 1, totalPairs, totalPairs, false,
                    m2mTotalMs, m2mMsPerPair, m2mRes.stats.totalFallbacks(),
                    m2mRes.stats.totalBucketEntries(), m2mRes.stats.maxBucketEntriesPerChunk(), 0.0);
        }
    }

    private static double fetchRouteWeight(GraphHopper hopper, OptCoordinates from, OptCoordinates to) {
        GHRequest req = new GHRequest(from.latDouble(), from.lonDouble(), to.latDouble(), to.lonDouble())
                .setProfile(PROFILE_NAME)
                .setLocale(Locale.ENGLISH)
                .putHint(Parameters.Routing.INSTRUCTIONS, false)
                .putHint(Parameters.Routing.CALC_POINTS, false);
        GHResponse rsp = hopper.route(req);
        if (rsp.hasErrors()) {
            return Double.NaN;
        }
        ResponsePath best = rsp.getBest();
        return best.getRouteWeight();
    }

    private static M2mMatrix runSingleThreadM2m(GraphHoperDistanceProvider provider,
                                                BaseGraph baseGraph,
                                                LocationIndex locationIndex,
                                                EdgeFilter snapFilter,
                                                Weighting weighting,
                                                EdgeBasedChManyToMany m2m,
                                                List<OptCoordinates> coords) {
        int n = coords.size();
        double[][] weight = new double[n][n];
        double[][] dist = new double[n][n];
        long[][] timeMs = new long[n][n];
        boolean[][] failed = new boolean[n][n];
        EdgeBasedChManyToMany.FallbackReason[][] fallbackUsed = new EdgeBasedChManyToMany.FallbackReason[n][n];
        int[] failures = new int[1];

        long t0 = System.nanoTime();
        LocationPhantom[] phantoms = new LocationPhantom[n];
        EdgeExplorer explorer = baseGraph.createEdgeExplorer();
        for (int i = 0; i < n; i++) {
            OptCoordinates c = coords.get(i);
            phantoms[i] = LocationPhantom.build(baseGraph, locationIndex, snapFilter, weighting,
                    explorer, c.latDouble(), c.lonDouble());
        }
        long t1 = System.nanoTime();

        int[] all = new int[n];
        for (int i = 0; i < n; i++) all[i] = i;

        EdgeBasedChManyToMany.BlockStats stats = m2m.computeBlock(
                phantoms, all, all, null,
                new EdgeBasedChManyToMany.ResultConsumer() {
                    @Override
                    public void onResult(int s, int t, double w, double d, long ms) {
                        weight[s][t] = w;
                        dist[s][t] = d;
                        timeMs[s][t] = ms;
                    }

                    @Override
                    public void onFallback(int s, int t, EdgeBasedChManyToMany.FallbackReason reason) {
                        fallbackUsed[s][t] = reason;
                        try {
                            DistanceMatrixEntry e = provider.fetch(coords.get(s), coords.get(t));
                            dist[s][t] = e.distanceMeters();
                            timeMs[s][t] = e.time().toMillis();
                            weight[s][t] = Double.NaN;
                        } catch (Exception ex) {
                            failed[s][t] = true;
                            failures[0]++;
                        }
                    }
                },
                () -> false
        );
        long t2 = System.nanoTime();

        return new M2mMatrix(weight, dist, timeMs, failed, fallbackUsed, stats,
                t2 - t0, t1 - t0, t2 - t1, failures[0]);
    }

    // ==================== VERIFICATION C (BLOCK-LAYOUT THROUGH DistanceMatrixService) ====================

    private static void runBlockBenchmark(GraphHoperDistanceProvider provider,
                                          GraphHopper hopper,
                                          int n,
                                          long seed,
                                          boolean runPairwiseAndCompare,
                                          Path outDir) throws IOException {
        System.out.printf(Locale.ROOT,
                "%n[M2M-BENCH] === BLOCK-Layout DistanceMatrixService Run: N=%d seed=%d box=[%.2f..%.2f, %.2f..%.2f] ===%n",
                n, seed, BLOCK_LAT_MIN, BLOCK_LAT_MAX, BLOCK_LON_MIN, BLOCK_LON_MAX);

        PointGenResult gen = generateBlockPoints(hopper, n, seed);
        List<OptCoordinates> coords = gen.points;
        int[] clusterByLoc = assignSpatialGridClusters(coords, CLUSTER_TARGET_SIZE);
        MatrixMask mask = MatrixMask.forTesting(clusterByLoc);
        BlockDiagonalCostMatrix probe = BlockDiagonalCostMatrix.allocate(clusterByLoc);
        long neededOffDiag = probe.storedCells() - n; // storedCells includes diagonal? Check: blockCells includes diagonal!
        // Compute exact off-diagonal needed count directly from targetsFor(i)
        long exactNeededPairs = 0L;
        for (int i = 0; i < n; i++) {
            for (int j : probe.targetsFor(i)) {
                if (i != j) exactNeededPairs++;
            }
        }
        System.out.printf(Locale.ROOT,
                "[M2M-BENCH] Generated N=%d points (redrawn=%d) | clusters=%d wide=%d | neededOffDiagPairs=%d (probeStored=%d)%n",
                n, gen.redrawn, probe.clusterCount(), probe.wideCount(), exactNeededPairs, probe.storedCells());

        ChManyToManyMatrixProvider m2mProvider = new ChManyToManyMatrixProvider(provider);
        DistanceMatrixService m2mService = new DistanceMatrixService(provider, m2mProvider, 0, "CH_MANY_TO_MANY");
        int defaultPoolSize = m2mService.parallelism();
        System.out.printf(Locale.ROOT, "[M2M-BENCH] Default DistanceMatrixService pool parallelism=%d%n", defaultPoolSize);

        // Short warmup for CH_MANY_TO_MANY before timing N=2000
        if (n == 2000) {
            int[] warmClusters = assignSpatialGridClusters(coords.subList(0, 60), 30);
            m2mService.createDistanceMatrix(coords.subList(0, 60), MatrixMask.forTesting(warmClusters));
        }

        DistanceMatrix m2mMatrix;
        double m2mMs;
        double m2mPeakHeapMb;
        try {
            resetPeakHeap();
            long t0 = System.nanoTime();
            m2mMatrix = m2mService.createDistanceMatrix(coords, mask);
            long t1 = System.nanoTime();
            m2mMs = (t1 - t0) / 1e6;
            m2mPeakHeapMb = readPeakHeapMb();
            System.out.printf(Locale.ROOT,
                    "[M2M-BENCH] BLOCK CH_MANY_TO_MANY N=%d (threads=%d): %.3f ms (%.6f ms/pair, %.2f ms/loc) | peakHeap=%.1f MiB%n",
                    n, defaultPoolSize, m2mMs, m2mMs / exactNeededPairs, m2mMs / n, m2mPeakHeapMb);

            appendTimingCsv(outDir.resolve("timing.csv"),
                    "BLOCK_SERVICE", "CH_MANY_TO_MANY", n, defaultPoolSize, exactNeededPairs, exactNeededPairs, false,
                    m2mMs, m2mMs / exactNeededPairs, -1L, -1L, -1L, m2mPeakHeapMb);
        } finally {
            m2mService.shutdownPool();
        }

        if (runPairwiseAndCompare) {
            DistanceMatrixService pwService = new DistanceMatrixService(provider, null, 0, "PAIRWISE");
            try {
                resetPeakHeap();
                long t0 = System.nanoTime();
                DistanceMatrix pwMatrix = pwService.createDistanceMatrix(coords, mask);
                long t1 = System.nanoTime();
                double pwMs = (t1 - t0) / 1e6;
                double pwPeakHeapMb = readPeakHeapMb();
                System.out.printf(Locale.ROOT,
                        "[M2M-BENCH] BLOCK PAIRWISE N=%d (threads=%d): %.3f ms (%.6f ms/pair, %.2f ms/loc) | peakHeap=%.1f MiB | speedup=%.2fx%n",
                        n, defaultPoolSize, pwMs, pwMs / exactNeededPairs, pwMs / n, pwPeakHeapMb, pwMs / m2mMs);

                appendTimingCsv(outDir.resolve("timing.csv"),
                        "BLOCK_SERVICE", "PAIRWISE", n, defaultPoolSize, exactNeededPairs, exactNeededPairs, false,
                        pwMs, pwMs / exactNeededPairs, 0L, 0L, 0L, pwPeakHeapMb);

                // Compare every stored cell between PAIRWISE and CH_MANY_TO_MANY
                long exactCells = 0L;
                long tieCells = 0L;
                long mismatchCells = 0L;
                long storedDiffCells = 0L;
                double maxExactDDist = 0.0;
                double maxTieDDist = 0.0;
                long maxTieDSec = 0L;
                double maxMismatchDDist = 0.0;
                long maxMismatchDSec = 0L;
                int logged = 0;

                for (int i = 0; i < n; i++) {
                    for (int j : probe.targetsFor(i)) {
                        if (i == j) continue;
                        double d0 = pwMatrix.distanceMeters(i, j);
                        double dm = m2mMatrix.distanceMeters(i, j);
                        double s0 = pwMatrix.timeSeconds(i, j);
                        double sm = m2mMatrix.timeSeconds(i, j);

                        double absD = Math.abs(dm - d0);
                        long absS = Math.abs((long) sm - (long) s0);
                        if (absD > EXACT_DIST_TOL_M || absS != 0L) {
                            storedDiffCells++;
                            // Classify TIE vs MISMATCH by comparing weights
                            double w0 = fetchRouteWeight(hopper, coords.get(i), coords.get(j));
                            // Re-check exact M2M vs V0: if stored sentinel status differs, mismatch
                            boolean s0Sent = (d0 == MatrixMask.PRUNED_METERS && s0 == MatrixMask.PRUNED_SECONDS);
                            boolean smSent = (dm == MatrixMask.PRUNED_METERS && sm == MatrixMask.PRUNED_SECONDS);
                            if (s0Sent != smSent) {
                                mismatchCells++;
                                if (logged < 20) {
                                    System.out.printf(Locale.ROOT,
                                            "[BLOCK-MISMATCH] N=%d (%d->%d): sentinel mismatch pw=(%.3f,%.0f) m2m=(%.3f,%.0f)%n",
                                            n, i, j, d0, s0, dm, sm);
                                    logged++;
                                }
                            } else {
                                // Check whether V0 and M2M had equal weights using single-pair M2M check
                                double m2mW = computeSingleM2mWeight(hopper, coords.get(i), coords.get(j));
                                double relW = Math.abs(m2mW - w0) / Math.max(1.0, Math.abs(w0));
                                if (Double.isFinite(w0) && Double.isFinite(m2mW) && relW <= TIE_REL_WEIGHT_TOL) {
                                    tieCells++;
                                    if (absD > maxTieDDist) maxTieDDist = absD;
                                    if (absS > maxTieDSec) maxTieDSec = absS;
                                } else {
                                    mismatchCells++;
                                    if (absD > maxMismatchDDist) maxMismatchDDist = absD;
                                    if (absS > maxMismatchDSec) maxMismatchDSec = absS;
                                    if (logged < 20) {
                                        System.out.printf(Locale.ROOT,
                                                "[BLOCK-MISMATCH] N=%d (%d->%d): pw=(w=%.9f, d=%.4f, s=%.0f) m2m=(w=%.9f, d=%.4f, s=%.0f) relW=%.3e%n",
                                                n, i, j, w0, d0, s0, m2mW, dm, sm, relW);
                                        logged++;
                                    }
                                }
                            }
                        } else {
                            exactCells++;
                            if (absD > maxExactDDist) maxExactDDist = absD;
                        }
                    }
                }

                System.out.printf(Locale.ROOT,
                        "[BLOCK-EQUIV] N=%d storedOffDiag=%d | EXACT=%d (max|dD|=%.6f m) | TIE=%d (max|dD|=%.4f m, max|dS|=%d s) | "
                                + "MISMATCH=%d (max|dD|=%.4f m, max|dS|=%d s) | storedDiff=%d%n",
                        n, exactNeededPairs, exactCells, maxExactDDist,
                        tieCells, maxTieDDist, maxTieDSec,
                        mismatchCells, maxMismatchDDist, maxMismatchDSec, storedDiffCells);

                appendEquivalenceCsv(outDir.resolve("equivalence.csv"),
                        "BLOCK_SERVICE", n, exactNeededPairs, exactCells, tieCells, mismatchCells,
                        maxExactDDist, maxTieDDist, maxTieDSec * 1000L, maxMismatchDDist, maxMismatchDSec * 1000L,
                        storedDiffCells, -1L, -1L, -1L, -1L, -1L);
            } finally {
                pwService.shutdownPool();
            }
        }
    }

    private static double computeSingleM2mWeight(GraphHopper hopper, OptCoordinates from, OptCoordinates to) {
        BaseGraph baseGraph = hopper.getBaseGraph();
        RoutingCHGraph chGraph = hopper.getCHGraphs().get(PROFILE_NAME);
        Weighting weighting = chGraph.getWeighting();
        EdgeFilter snapFilter = new DefaultSnapFilter(
                weighting,
                hopper.getEncodingManager().getBooleanEncodedValue(Subnetwork.key(PROFILE_NAME)));
        EdgeExplorer exp = baseGraph.createEdgeExplorer();
        LocationPhantom p0 = LocationPhantom.build(baseGraph, hopper.getLocationIndex(), snapFilter, weighting, exp,
                from.latDouble(), from.lonDouble());
        LocationPhantom p1 = LocationPhantom.build(baseGraph, hopper.getLocationIndex(), snapFilter, weighting, exp,
                to.latDouble(), to.lonDouble());
        EdgeBasedChManyToMany m2m = new EdgeBasedChManyToMany(baseGraph, chGraph, weighting);
        double[] outW = new double[]{Double.NaN};
        m2m.computeBlock(new LocationPhantom[]{p0, p1}, new int[]{0}, new int[]{1}, null,
                new EdgeBasedChManyToMany.ResultConsumer() {
                    @Override
                    public void onResult(int s, int t, double w, double d, long ms) {
                        outW[0] = w;
                    }

                    @Override
                    public void onFallback(int s, int t, EdgeBasedChManyToMany.FallbackReason r) {
                        outW[0] = fetchRouteWeight(hopper, from, to);
                    }
                }, () -> false);
        return outW[0];
    }

    // ==================== POINT GENERATION & CLUSTERING ====================

    /** Exact same generator & redraw rule as MatrixTimingBench. */
    private static PointGenResult generateEquivPoints(GraphHoperDistanceProvider provider, int n, long seed) {
        Random rng = new Random(seed);
        List<OptCoordinates> accepted = new ArrayList<>(n);
        int redrawn = 0;

        while (accepted.size() < n) {
            if (redrawn >= MAX_REDRAWS) {
                throw new IllegalStateException("Exceeded max redraws (" + MAX_REDRAWS + ")");
            }
            double lat = EQUIV_LAT_MIN + rng.nextDouble() * (EQUIV_LAT_MAX - EQUIV_LAT_MIN);
            double lon = EQUIV_LON_MIN + rng.nextDouble() * (EQUIV_LON_MAX - EQUIV_LON_MIN);
            OptCoordinates cand = new OptCoordinates(BigDecimal.valueOf(lat), BigDecimal.valueOf(lon));
            if (accepted.isEmpty()) {
                try {
                    provider.fetch(cand, cand);
                    accepted.add(cand);
                } catch (Exception ex) {
                    redrawn++;
                }
            } else {
                OptCoordinates first = accepted.get(0);
                try {
                    provider.fetch(first, cand);
                    provider.fetch(cand, first);
                    accepted.add(cand);
                } catch (Exception ex) {
                    redrawn++;
                }
            }
        }
        return new PointGenResult(accepted, redrawn);
    }

    /** Generates N points in the larger Hanoi box snapping onto the main car subnetwork. */
    private static PointGenResult generateBlockPoints(GraphHopper hopper, int n, long seed) {
        RoutingCHGraph chGraph = hopper.getCHGraphs().get(PROFILE_NAME);
        EdgeFilter snapFilter = new DefaultSnapFilter(
                chGraph.getWeighting(),
                hopper.getEncodingManager().getBooleanEncodedValue(Subnetwork.key(PROFILE_NAME)));
        LocationIndex locationIndex = hopper.getLocationIndex();

        Random rng = new Random(seed);
        List<OptCoordinates> accepted = new ArrayList<>(n);
        int redrawn = 0;

        while (accepted.size() < n) {
            if (redrawn >= MAX_REDRAWS) {
                throw new IllegalStateException("Exceeded max redraws (" + MAX_REDRAWS + ") for N=" + n);
            }
            double lat = BLOCK_LAT_MIN + rng.nextDouble() * (BLOCK_LAT_MAX - BLOCK_LAT_MIN);
            double lon = BLOCK_LON_MIN + rng.nextDouble() * (BLOCK_LON_MAX - BLOCK_LON_MIN);
            Snap snap = locationIndex.findClosest(lat, lon, snapFilter);
            if (snap.isValid()) {
                accepted.add(new OptCoordinates(BigDecimal.valueOf(lat), BigDecimal.valueOf(lon)));
            } else {
                redrawn++;
            }
        }
        return new PointGenResult(accepted, redrawn);
    }

    /**
     * Index 0 is assigned DEPOT (WIDE); remaining N-1 points are grouped into spatially compact
     * clusters of ~targetSize using 2D strip-and-bin partitioning (deterministic, balanced).
     */
    private static int[] assignSpatialGridClusters(List<OptCoordinates> coords, int targetSize) {
        int n = coords.size();
        int[] clusterByLoc = new int[n];
        clusterByLoc[0] = MatrixMask.DEPOT;
        int orders = n - 1;
        if (orders <= 0) return clusterByLoc;

        int numClusters = Math.max(1, (int) Math.round((double) orders / targetSize));
        int latStrips = Math.max(1, (int) Math.round(Math.sqrt(numClusters)));

        Integer[] orderIdx = new Integer[orders];
        for (int i = 0; i < orders; i++) orderIdx[i] = i + 1;

        Arrays.sort(orderIdx, Comparator.comparingDouble(i -> coords.get(i).latDouble()));

        int clusterId = 0;
        for (int strip = 0; strip < latStrips; strip++) {
            int sStart = (int) ((long) strip * orders / latStrips);
            int sEnd = (int) ((long) (strip + 1) * orders / latStrips);
            int stripLen = sEnd - sStart;
            if (stripLen <= 0) continue;

            Arrays.sort(orderIdx, sStart, sEnd, Comparator.comparingDouble(i -> coords.get(i).lonDouble()));
            int binsInStrip = Math.max(1, (int) Math.round((double) stripLen / targetSize));
            for (int b = 0; b < binsInStrip; b++) {
                int bStart = sStart + (int) ((long) b * stripLen / binsInStrip);
                int bEnd = sStart + (int) ((long) (b + 1) * stripLen / binsInStrip);
                for (int k = bStart; k < bEnd; k++) {
                    clusterByLoc[orderIdx[k]] = clusterId;
                }
                clusterId++;
            }
        }
        return clusterByLoc;
    }

    // ==================== HEAP MEASUREMENT & CSV OUTPUT ====================

    private static void resetPeakHeap() {
        System.gc();
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP) {
                pool.resetPeakUsage();
            }
        }
    }

    private static double readPeakHeapMb() {
        long peakBytes = 0L;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP) {
                peakBytes += pool.getPeakUsage().getUsed();
            }
        }
        return peakBytes / (1024.0 * 1024.0);
    }

    private static void appendEquivalenceCsv(Path file,
                                             String layout,
                                             int n,
                                             long pairs,
                                             long exact,
                                             long tie,
                                             long mismatch,
                                             double maxExactDDist,
                                             double maxTieDDist,
                                             long maxTieDTimeMs,
                                             double maxMismatchDDist,
                                             long maxMismatchDTimeMs,
                                             long storedDiff,
                                             long totalFallbacks,
                                             long fbInvalid,
                                             long fbIdentical,
                                             long fbSameEdge,
                                             long fbNoPath) throws IOException {
        StringBuilder sb = new StringBuilder();
        if (!Files.exists(file)) {
            sb.append("layout,n,pairs,exact,tie,mismatch,max_exact_ddist_m,max_tie_ddist_m,max_tie_dtime_ms,"
                    + "max_mismatch_ddist_m,max_mismatch_dtime_ms,stored_diff_cells,"
                    + "fallbacks_total,fb_invalid,fb_identical,fb_same_edge,fb_no_path\n");
        }
        sb.append(String.format(Locale.ROOT,
                "%s,%d,%d,%d,%d,%d,%.6f,%.6f,%d,%.6f,%d,%d,%d,%d,%d,%d,%d\n",
                layout, n, pairs, exact, tie, mismatch,
                maxExactDDist, maxTieDDist, maxTieDTimeMs, maxMismatchDDist, maxMismatchDTimeMs,
                storedDiff, totalFallbacks, fbInvalid, fbIdentical, fbSameEdge, fbNoPath));
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static void appendTimingCsv(Path file,
                                        String benchmark,
                                        String algorithm,
                                        int n,
                                        int threads,
                                        long pairs,
                                        long measuredPairs,
                                        boolean estimated,
                                        double totalMs,
                                        double msPerPair,
                                        long fallbacks,
                                        long bucketEntries,
                                        long maxChunkEntries,
                                        double peakHeapMb) throws IOException {
        StringBuilder sb = new StringBuilder();
        if (!Files.exists(file)) {
            sb.append("benchmark,algorithm,n,threads,pairs,measured_pairs,estimated,total_ms,ms_per_pair,"
                    + "fallbacks,bucket_entries,max_chunk_entries,peak_heap_mib\n");
        }
        sb.append(String.format(Locale.ROOT,
                "%s,%s,%d,%d,%d,%d,%s,%.3f,%.6f,%d,%d,%d,%.2f\n",
                benchmark, algorithm, n, threads, pairs, measuredPairs, estimated,
                totalMs, msPerPair, fallbacks, bucketEntries, maxChunkEntries, peakHeapMb));
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    // ==================== CLI ARGS & RECORDS ====================

    private static Config parseArgs(String[] args) {
        String osm = null;
        String graph = null;
        String out = null;
        String mode = "all";
        long equivSeed = 20261220L;
        long blockSeed = 20261221L;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--osm" -> osm = requireArg(args, ++i, "--osm");
                case "--graph" -> graph = requireArg(args, ++i, "--graph");
                case "--out" -> out = requireArg(args, ++i, "--out");
                case "--mode" -> mode = requireArg(args, ++i, "--mode");
                case "--equiv-seed" -> equivSeed = Long.parseLong(requireArg(args, ++i, "--equiv-seed"));
                case "--block-seed" -> blockSeed = Long.parseLong(requireArg(args, ++i, "--block-seed"));
                default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
            }
        }
        if (osm == null || graph == null || out == null) {
            throw new IllegalArgumentException(
                    "Usage: --osm <path> --graph <path> --out <dir> [--mode equiv50|equiv200|equiv500|block2000|block5000|block18000|all]");
        }
        return new Config(osm, graph, out, mode, equivSeed, blockSeed);
    }

    private static String requireArg(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[idx];
    }

    private record Config(String osmPath, String graphPath, String outDir, String mode,
                          long equivSeed, long blockSeed) {
    }

    private record PointGenResult(List<OptCoordinates> points, int redrawn) {
    }

    private record M2mMatrix(
            double[][] weight,
            double[][] dist,
            long[][] timeMs,
            boolean[][] failed,
            EdgeBasedChManyToMany.FallbackReason[][] fallbackUsed,
            EdgeBasedChManyToMany.BlockStats stats,
            long totalNanos,
            long phantomNanos,
            long computeNanos,
            int failures
    ) {
    }
}
