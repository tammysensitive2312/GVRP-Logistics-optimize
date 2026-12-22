package org.truong.gvrp_engine_api.distance_matrix.bench;

import com.graphhopper.GHRequest;
import com.graphhopper.GHResponse;
import com.graphhopper.GraphHopper;
import com.graphhopper.ResponsePath;
import com.graphhopper.routing.EdgeToEdgeRoutingAlgorithm;
import com.graphhopper.routing.Path;
import com.graphhopper.routing.RouterConfig;
import com.graphhopper.routing.ch.CHRoutingAlgorithmFactory;
import com.graphhopper.routing.ev.Subnetwork;
import com.graphhopper.routing.querygraph.QueryGraph;
import com.graphhopper.routing.querygraph.QueryRoutingCHGraph;
import com.graphhopper.routing.util.DefaultSnapFilter;
import com.graphhopper.routing.util.EdgeFilter;
import com.graphhopper.routing.weighting.Weighting;
import com.graphhopper.storage.BaseGraph;
import com.graphhopper.storage.RoutingCHGraph;
import com.graphhopper.storage.index.LocationIndex;
import com.graphhopper.storage.index.Snap;
import com.graphhopper.util.Constants;
import com.graphhopper.util.PMap;
import com.graphhopper.util.Parameters;
import org.springframework.test.util.ReflectionTestUtils;
import org.truong.gvrp_engine_api.distance_matrix.DistanceMatrixEntry;
import org.truong.gvrp_engine_api.distance_matrix.MatrixMask;
import org.truong.gvrp_engine_api.distance_matrix.OptCoordinates;
import org.truong.gvrp_engine_api.distance_matrix.Impl.BatchGraphHopperMatrixProvider;
import org.truong.gvrp_engine_api.distance_matrix.Impl.GraphHoperDistanceProvider;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Benchmark harness for MATRIX-TIMING-001: measures where GraphHopper matrix
 * construction spends its time across variants V0, V1, V2, V3 and isolated
 * snapping/QueryGraph micro-measurements.
 *
 * Plain Java main class (not a JUnit test).
 */
public final class MatrixTimingBench {

    private static final String PROFILE_NAME = "car";
    private static final double LAT_MIN = 20.95;
    private static final double LAT_MAX = 21.10;
    private static final double LON_MIN = 105.75;
    private static final double LON_MAX = 105.90;
    private static final int WARMUP_POINTS = 20;
    private static final int REPETITIONS = 3;
    private static final double DIST_TOL_METERS = 0.01;
    private static final long TIME_TOL_MS = 1L;
    private static final int MAX_REDRAWS = 50_000;

    private MatrixTimingBench() {
    }

    public static void main(String[] args) throws Exception {
        Config cfg = parseArgs(args);
        java.nio.file.Path outDir = Paths.get(cfg.outDir);
        Files.createDirectories(outDir);

        System.out.printf(Locale.ROOT,
                "[BENCH] MATRIX-TIMING-001 starting: n=%d seed=%d box=[%.2f..%.2f, %.2f..%.2f] out=%s%n",
                cfg.n, cfg.seed, LAT_MIN, LAT_MAX, LON_MIN, LON_MAX, outDir.toAbsolutePath());

        GraphHoperDistanceProvider provider = new GraphHoperDistanceProvider();
        ReflectionTestUtils.setField(provider, "osmFilePath", cfg.osmPath);
        ReflectionTestUtils.setField(provider, "graphLocation", cfg.graphPath);

        try {
            provider.init();
            GraphHopper hopper = provider.getGraphHopper();
            if (hopper == null) {
                throw new IllegalStateException("GraphHopper failed to initialize (getGraphHopper() returned null).");
            }

            RoutingCHGraph chGraph = hopper.getCHGraphs().get(PROFILE_NAME);
            if (chGraph == null) {
                throw new IllegalStateException("No CH graph loaded for profile '" + PROFILE_NAME
                        + "'. Available CH graphs: " + hopper.getCHGraphs().keySet());
            }

            System.out.printf(Locale.ROOT,
                    "[BENCH] GraphHopper version=%s nodes=%d edges=%d chEdgeBased=%s chHasTurnCosts=%s%n",
                    Constants.VERSION,
                    hopper.getBaseGraph().getNodes(),
                    hopper.getBaseGraph().getEdges(),
                    chGraph.isEdgeBased(),
                    chGraph.hasTurnCosts());

            // Generate synthetic points in Hanoi bounding box
            PointGenResult pointGen = generatePoints(provider, cfg.n, cfg.seed);
            List<OptCoordinates> coords = pointGen.points;
            System.out.printf(Locale.ROOT,
                    "[BENCH] Generated n=%d valid points (redrawn=%d, seed=%d, box=[%.2f..%.2f, %.2f..%.2f])%n",
                    coords.size(), pointGen.redrawn, cfg.seed, LAT_MIN, LAT_MAX, LON_MIN, LON_MAX);

            // Warmup JIT on the first min(20, n) points across every variant
            int wCount = Math.min(WARMUP_POINTS, coords.size());
            List<OptCoordinates> warmupCoords = coords.subList(0, wCount);
            System.out.printf(Locale.ROOT, "[BENCH] Warming up JIT on first %d points (%d ordered pairs)...%n",
                    wCount, (long) wCount * (wCount - 1));
            long warmupBh = 0L;
            warmupBh += runV0(provider, warmupCoords).checksum();
            warmupBh += runV1(hopper, warmupCoords).checksum();
            warmupBh += runV2(hopper, warmupCoords).checksum();
            warmupBh += runV3(hopper, warmupCoords).checksum();
            warmupBh += runSnapOnlyPairs(hopper, warmupCoords).blackhole;
            warmupBh += runSnapAndQueryGraphPairs(hopper, warmupCoords).blackhole;
            System.out.printf(Locale.ROOT, "[BENCH] Warmup complete (blackhole=%d)%n", warmupBh);

            long pairs = (long) cfg.n * (cfg.n - 1);
            List<TimingRow> timingRows = new ArrayList<>();

            MatrixResult v0Ref = null;
            MatrixResult v1Res = null;
            MatrixResult v2Res = null;
            MatrixResult v3Res = null;

            long totalBlackhole = 0L;

            for (int rep = 1; rep <= REPETITIONS; rep++) {
                System.out.printf(Locale.ROOT, "[BENCH] === Repetition %d/%d (n=%d, pairs=%d) ===%n",
                        rep, REPETITIONS, cfg.n, pairs);

                MatrixResult r0 = runV0(provider, coords);
                timingRows.add(TimingRow.of("V0", cfg.n, rep, pairs, r0.totalNanos, r0.failures));
                totalBlackhole += r0.checksum();
                System.out.printf(Locale.ROOT, "[BENCH]   V0 rep=%d: %.3f ms (%.6f ms/pair) failures=%d checksum=%d%n",
                        rep, r0.totalNanos / 1e6, (r0.totalNanos / 1e6) / pairs, r0.failures, r0.checksum());
                v0Ref = r0;

                MatrixResult r1 = runV1(hopper, coords);
                timingRows.add(TimingRow.of("V1", cfg.n, rep, pairs, r1.totalNanos, r1.failures));
                totalBlackhole += r1.checksum();
                System.out.printf(Locale.ROOT, "[BENCH]   V1 rep=%d: %.3f ms (%.6f ms/pair) failures=%d checksum=%d%n",
                        rep, r1.totalNanos / 1e6, (r1.totalNanos / 1e6) / pairs, r1.failures, r1.checksum());
                v1Res = r1;

                MatrixResult r2 = runV2(hopper, coords);
                timingRows.add(TimingRow.of("V2", cfg.n, rep, pairs, r2.totalNanos, r2.failures));
                totalBlackhole += r2.checksum();
                System.out.printf(Locale.ROOT,
                        "[BENCH]   V2 rep=%d: %.3f ms (%.6f ms/pair) failures=%d checksum=%d [snapN=%.3f ms, qg=%.3f ms, chFactory=%.3f ms, route=%.3f ms]%n",
                        rep, r2.totalNanos / 1e6, (r2.totalNanos / 1e6) / pairs, r2.failures, r2.checksum(),
                        r2.snapNanos / 1e6, r2.queryGraphNanos / 1e6, r2.chFactoryNanos / 1e6, r2.routeNanos / 1e6);
                v2Res = r2;

                MatrixResult r3 = runV3(hopper, coords);
                timingRows.add(TimingRow.of("V3", cfg.n, rep, pairs, r3.totalNanos, r3.failures));
                totalBlackhole += r3.checksum();
                System.out.printf(Locale.ROOT, "[BENCH]   V3 rep=%d: %.3f ms (%.6f ms/pair) failures=%d checksum=%d%n",
                        rep, r3.totalNanos / 1e6, (r3.totalNanos / 1e6) / pairs, r3.failures, r3.checksum());
                v3Res = r3;

                MicroResult snapPairs = runSnapOnlyPairs(hopper, coords);
                timingRows.add(TimingRow.of("SNAP_ONLY", cfg.n, rep, pairs, snapPairs.totalNanos, snapPairs.failures));
                totalBlackhole += snapPairs.blackhole;
                System.out.printf(Locale.ROOT, "[BENCH]   SNAP_ONLY (2*pairs=%d snaps) rep=%d: %.3f ms (%.6f ms/pair) failures=%d%n",
                        2 * pairs, rep, snapPairs.totalNanos / 1e6, (snapPairs.totalNanos / 1e6) / pairs, snapPairs.failures);

                MicroResult snapQgPairs = runSnapAndQueryGraphPairs(hopper, coords);
                timingRows.add(TimingRow.of("SNAP_AND_QG", cfg.n, rep, pairs, snapQgPairs.totalNanos, snapQgPairs.failures));
                totalBlackhole += snapQgPairs.blackhole;
                System.out.printf(Locale.ROOT, "[BENCH]   SNAP_AND_QG (pairs=%d) rep=%d: %.3f ms (%.6f ms/pair) failures=%d%n",
                        pairs, rep, snapQgPairs.totalNanos / 1e6, (snapQgPairs.totalNanos / 1e6) / pairs, snapQgPairs.failures);
            }

            // Equivalence checks vs V0
            EquivalenceRow eqV1 = compareWithV0("V1", cfg.n, v0Ref, v1Res, true);
            EquivalenceRow eqV2 = compareWithV0("V2", cfg.n, v0Ref, v2Res, true);
            EquivalenceRow eqV3 = compareWithV0("V3", cfg.n, v0Ref, v3Res, false);

            List<EquivalenceRow> eqRows = List.of(eqV1, eqV2, eqV3);

            // Write/append CSVs
            writeResultsCsv(outDir.resolve("results.csv"), timingRows);
            writeEquivalenceCsv(outDir.resolve("equivalence.csv"), eqRows);

            // Non-timed diagnostic: visited-node comparison (V1 vs V2) on first 100 pairs
            // plus snapping-once over n points (scaled by 2*(n-1)) for cross-checking SNAP_ONLY
            runPostDiagnostics(hopper, coords, cfg.n);

            System.out.printf(Locale.ROOT, "[BENCH] Done n=%d (redrawn=%d, totalBlackhole=%d). Outputs written to %s%n",
                    cfg.n, pointGen.redrawn, totalBlackhole, outDir.toAbsolutePath());
        } finally {
            provider.cleanup();
        }
    }

    private static PointGenResult generatePoints(GraphHoperDistanceProvider provider, int n, long seed) {
        Random rng = new Random(seed);
        List<OptCoordinates> accepted = new ArrayList<>(n);
        int redrawn = 0;

        while (accepted.size() < n) {
            if (redrawn >= MAX_REDRAWS) {
                throw new IllegalStateException("Exceeded max redraws (" + MAX_REDRAWS + ") while generating " + n + " points.");
            }
            double lat = LAT_MIN + rng.nextDouble() * (LAT_MAX - LAT_MIN);
            double lon = LON_MIN + rng.nextDouble() * (LON_MAX - LON_MIN);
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

    private static MatrixResult runV0(GraphHoperDistanceProvider provider, List<OptCoordinates> coords) {
        int n = coords.size();
        double[][] dist = new double[n][n];
        long[][] timeMs = new long[n][n];
        int failures = 0;

        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            OptCoordinates from = coords.get(i);
            for (int j = 0; j < n; j++) {
                if (i == j) continue;
                try {
                    DistanceMatrixEntry e = provider.fetch(from, coords.get(j));
                    dist[i][j] = e.distanceMeters();
                    timeMs[i][j] = e.time().toMillis();
                } catch (Exception ex) {
                    failures++;
                    dist[i][j] = Double.NaN;
                    timeMs[i][j] = -1L;
                }
            }
        }
        long elapsed = System.nanoTime() - t0;
        return new MatrixResult(dist, timeMs, elapsed, failures, 0L, 0L, 0L, elapsed);
    }

    private static MatrixResult runV1(GraphHopper hopper, List<OptCoordinates> coords) {
        int n = coords.size();
        double[][] dist = new double[n][n];
        long[][] timeMs = new long[n][n];
        int failures = 0;

        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            OptCoordinates from = coords.get(i);
            for (int j = 0; j < n; j++) {
                if (i == j) continue;
                OptCoordinates to = coords.get(j);
                try {
                    GHRequest request = new GHRequest(
                            from.latDouble(),
                            from.lonDouble(),
                            to.latDouble(),
                            to.lonDouble()
                    )
                            .setProfile(PROFILE_NAME)
                            .setLocale(Locale.ENGLISH)
                            .putHint(Parameters.Routing.INSTRUCTIONS, false)
                            .putHint(Parameters.Routing.CALC_POINTS, false);

                    GHResponse response = hopper.route(request);
                    if (response.hasErrors()) {
                        failures++;
                        dist[i][j] = Double.NaN;
                        timeMs[i][j] = -1L;
                    } else {
                        ResponsePath best = response.getBest();
                        dist[i][j] = best.getDistance();
                        timeMs[i][j] = best.getTime();
                    }
                } catch (Exception ex) {
                    failures++;
                    dist[i][j] = Double.NaN;
                    timeMs[i][j] = -1L;
                }
            }
        }
        long elapsed = System.nanoTime() - t0;
        return new MatrixResult(dist, timeMs, elapsed, failures, 0L, 0L, 0L, elapsed);
    }

    private static MatrixResult runV2(GraphHopper hopper, List<OptCoordinates> coords) {
        int n = coords.size();
        double[][] dist = new double[n][n];
        long[][] timeMs = new long[n][n];
        int failures = 0;

        BaseGraph baseGraph = hopper.getBaseGraph();
        LocationIndex locationIndex = hopper.getLocationIndex();
        RoutingCHGraph routingCHGraph = hopper.getCHGraphs().get(PROFILE_NAME);
        Weighting chWeighting = routingCHGraph.getWeighting();
        EdgeFilter snapFilter = new DefaultSnapFilter(
                chWeighting,
                hopper.getEncodingManager().getBooleanEncodedValue(Subnetwork.key(PROFILE_NAME)));
        RouterConfig routerConfig = hopper.getRouterConfig();

        PMap algoOpts = new PMap();
        algoOpts.putObject(Parameters.Routing.ALGORITHM, "");
        algoOpts.putObject(Parameters.Routing.MAX_VISITED_NODES, routerConfig.getMaxVisitedNodes());
        algoOpts.putObject(Parameters.Routing.TIMEOUT_MS, routerConfig.getTimeoutMillis());

        long t0 = System.nanoTime();

        // 1) Snap every point once with the exact snap filter Router.CHSolver uses
        List<Snap> snaps = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            OptCoordinates c = coords.get(i);
            Snap s = locationIndex.findClosest(c.latDouble(), c.lonDouble(), snapFilter);
            if (!s.isValid()) {
                throw new IllegalStateException("V2 snap failed for point index " + i);
            }
            snaps.add(s);
        }
        long t1 = System.nanoTime();

        // 2) Build one QueryGraph for all snaps
        QueryGraph queryGraph = QueryGraph.create(baseGraph, snaps);
        int[] snapNodes = new int[n];
        for (int i = 0; i < n; i++) {
            snapNodes[i] = snaps.get(i).getClosestNode();
        }
        long t2 = System.nanoTime();

        // 3) Build QueryRoutingCHGraph via CHRoutingAlgorithmFactory (same as Router.CHSolver)
        CHRoutingAlgorithmFactory algoFactory = new CHRoutingAlgorithmFactory(routingCHGraph, queryGraph);
        long t3 = System.nanoTime();

        // 4) Run edge-based CH algorithm for every ordered pair (i != j)
        for (int i = 0; i < n; i++) {
            int fromNode = snapNodes[i];
            for (int j = 0; j < n; j++) {
                if (i == j) continue;
                try {
                    EdgeToEdgeRoutingAlgorithm algo = algoFactory.createAlgo(algoOpts);
                    Path p = algo.calcPath(fromNode, snapNodes[j]);
                    if (!p.isFound()) {
                        failures++;
                        dist[i][j] = Double.NaN;
                        timeMs[i][j] = -1L;
                    } else {
                        dist[i][j] = p.getDistance();
                        timeMs[i][j] = p.getTime();
                    }
                } catch (Exception ex) {
                    failures++;
                    dist[i][j] = Double.NaN;
                    timeMs[i][j] = -1L;
                }
            }
        }
        long t4 = System.nanoTime();

        return new MatrixResult(dist, timeMs, t4 - t0, failures, t1 - t0, t2 - t1, t3 - t2, t4 - t3);
    }

    private static MatrixResult runV3(GraphHopper hopper, List<OptCoordinates> coords) {
        int n = coords.size();
        double[][] dist = new double[n][n];
        long[][] timeMs = new long[n][n];
        int failures = 0;

        BatchGraphHopperMatrixProvider batchProvider = new BatchGraphHopperMatrixProvider(hopper, PROFILE_NAME);

        long t0 = System.nanoTime();
        DistanceMatrixEntry[][] matrix = batchProvider.computeMatrix(coords, null, null);
        long elapsed = System.nanoTime() - t0;

        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                if (i == j) continue;
                DistanceMatrixEntry e = matrix[i][j];
                if (e == null || (e.distanceMeters() == MatrixMask.PRUNED_METERS
                        && e.time().getSeconds() == (long) MatrixMask.PRUNED_SECONDS)) {
                    failures++;
                    dist[i][j] = Double.NaN;
                    timeMs[i][j] = -1L;
                } else {
                    dist[i][j] = e.distanceMeters();
                    timeMs[i][j] = e.time().toMillis();
                }
            }
        }
        return new MatrixResult(dist, timeMs, elapsed, failures, 0L, 0L, 0L, elapsed);
    }

    private static MicroResult runSnapOnlyPairs(GraphHopper hopper, List<OptCoordinates> coords) {
        int n = coords.size();
        LocationIndex locationIndex = hopper.getLocationIndex();
        RoutingCHGraph routingCHGraph = hopper.getCHGraphs().get(PROFILE_NAME);
        EdgeFilter snapFilter = new DefaultSnapFilter(
                routingCHGraph.getWeighting(),
                hopper.getEncodingManager().getBooleanEncodedValue(Subnetwork.key(PROFILE_NAME)));

        long bh = 0L;
        int failures = 0;

        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            OptCoordinates from = coords.get(i);
            for (int j = 0; j < n; j++) {
                if (i == j) continue;
                OptCoordinates to = coords.get(j);
                Snap sFrom = locationIndex.findClosest(from.latDouble(), from.lonDouble(), snapFilter);
                Snap sTo = locationIndex.findClosest(to.latDouble(), to.lonDouble(), snapFilter);
                if (!sFrom.isValid() || !sTo.isValid()) {
                    failures++;
                } else {
                    bh += sFrom.getClosestNode() + sTo.getClosestNode();
                }
            }
        }
        long elapsed = System.nanoTime() - t0;
        return new MicroResult(elapsed, failures, bh);
    }

    private static MicroResult runSnapAndQueryGraphPairs(GraphHopper hopper, List<OptCoordinates> coords) {
        int n = coords.size();
        BaseGraph baseGraph = hopper.getBaseGraph();
        LocationIndex locationIndex = hopper.getLocationIndex();
        RoutingCHGraph routingCHGraph = hopper.getCHGraphs().get(PROFILE_NAME);
        EdgeFilter snapFilter = new DefaultSnapFilter(
                routingCHGraph.getWeighting(),
                hopper.getEncodingManager().getBooleanEncodedValue(Subnetwork.key(PROFILE_NAME)));

        long bh = 0L;
        int failures = 0;

        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            OptCoordinates from = coords.get(i);
            for (int j = 0; j < n; j++) {
                if (i == j) continue;
                OptCoordinates to = coords.get(j);
                Snap sFrom = locationIndex.findClosest(from.latDouble(), from.lonDouble(), snapFilter);
                Snap sTo = locationIndex.findClosest(to.latDouble(), to.lonDouble(), snapFilter);
                if (!sFrom.isValid() || !sTo.isValid()) {
                    failures++;
                } else {
                    QueryGraph qg = QueryGraph.create(baseGraph, Arrays.asList(sFrom, sTo));
                    QueryRoutingCHGraph qch = new QueryRoutingCHGraph(routingCHGraph, qg);
                    bh += qch.getNodes() + sFrom.getClosestNode() + sTo.getClosestNode();
                }
            }
        }
        long elapsed = System.nanoTime() - t0;
        return new MicroResult(elapsed, failures, bh);
    }

    private static EquivalenceRow compareWithV0(String variant, int n, MatrixResult v0, MatrixResult vx, boolean logMismatches) {
        long pairs = (long) n * (n - 1);
        long mismatches = 0L;
        long comparedOk = 0L;
        double maxAbsDDist = 0.0;
        long maxAbsDTime = 0L;
        double sumRelDDist = 0.0;
        double sumRelDTime = 0.0;
        long relDistCount = 0L;
        long relTimeCount = 0L;
        long logged = 0L;

        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                if (i == j) continue;
                boolean v0Ok = !Double.isNaN(v0.dist[i][j]) && v0.timeMs[i][j] >= 0;
                boolean vxOk = !Double.isNaN(vx.dist[i][j]) && vx.timeMs[i][j] >= 0;

                if (!v0Ok || !vxOk) {
                    if (v0Ok != vxOk) {
                        mismatches++;
                        if (logMismatches && logged < 50) {
                            System.out.printf(Locale.ROOT,
                                    "[MISMATCH] %s pair (%d->%d): v0Ok=%s vxOk=%s v0=(%.4f m, %d ms) vx=(%.4f m, %d ms)%n",
                                    variant, i, j, v0Ok, vxOk, v0.dist[i][j], v0.timeMs[i][j], vx.dist[i][j], vx.timeMs[i][j]);
                            logged++;
                        }
                    }
                    continue;
                }

                comparedOk++;
                double d0 = v0.dist[i][j];
                double dx = vx.dist[i][j];
                long t0 = v0.timeMs[i][j];
                long tx = vx.timeMs[i][j];

                double absDDist = Math.abs(dx - d0);
                long absDTime = Math.abs(tx - t0);

                if (absDDist > maxAbsDDist) maxAbsDDist = absDDist;
                if (absDTime > maxAbsDTime) maxAbsDTime = absDTime;

                if (d0 > 0.0) {
                    sumRelDDist += absDDist / d0;
                    relDistCount++;
                } else if (absDDist == 0.0) {
                    relDistCount++;
                }

                if (t0 > 0L) {
                    sumRelDTime += (double) absDTime / (double) t0;
                    relTimeCount++;
                } else if (absDTime == 0L) {
                    relTimeCount++;
                }

                if (absDDist > DIST_TOL_METERS || absDTime > TIME_TOL_MS) {
                    mismatches++;
                    if (logMismatches && logged < 50) {
                        System.out.printf(Locale.ROOT,
                                "[MISMATCH] %s pair (%d->%d): v0=(%.4f m, %d ms) vx=(%.4f m, %d ms) |dDist|=%.4f m |dTime|=%d ms%n",
                                variant, i, j, d0, t0, dx, tx, absDDist, absDTime);
                        logged++;
                    }
                }
            }
        }

        double meanRelDDist = relDistCount > 0 ? sumRelDDist / relDistCount : 0.0;
        double meanRelDTime = relTimeCount > 0 ? sumRelDTime / relTimeCount : 0.0;

        System.out.printf(Locale.ROOT,
                "[EQUIV] %s vs V0 (n=%d, pairs=%d, comparedOk=%d): mismatches=%d max|dDist|=%.6f m max|dTime|=%d ms meanRelDDist=%.8f meanRelDTime=%.8f failures=%d%n",
                variant, n, pairs, comparedOk, mismatches, maxAbsDDist, maxAbsDTime, meanRelDDist, meanRelDTime, vx.failures);

        return new EquivalenceRow(variant, n, pairs, mismatches, maxAbsDDist, maxAbsDTime, meanRelDDist, meanRelDTime, vx.failures);
    }

    private static void writeResultsCsv(java.nio.file.Path file, List<TimingRow> rows) throws IOException {
        boolean exists = Files.exists(file);
        StringBuilder sb = new StringBuilder();
        if (!exists) {
            sb.append("variant,n,repetition,pairs,total_ms,ms_per_pair,failures\n");
        }
        for (TimingRow r : rows) {
            sb.append(String.format(Locale.ROOT, "%s,%d,%d,%d,%.3f,%.6f,%d\n",
                    r.variant, r.n, r.repetition, r.pairs, r.totalMs, r.msPerPair, r.failures));
        }
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static void writeEquivalenceCsv(java.nio.file.Path file, List<EquivalenceRow> rows) throws IOException {
        boolean exists = Files.exists(file);
        StringBuilder sb = new StringBuilder();
        if (!exists) {
            sb.append("variant,n,pairs,mismatches,max_abs_ddist_m,max_abs_dtime_ms,mean_rel_ddist,mean_rel_dtime,failures\n");
        }
        for (EquivalenceRow r : rows) {
            sb.append(String.format(Locale.ROOT, "%s,%d,%d,%d,%.6f,%d,%.8f,%.8f,%d\n",
                    r.variant, r.n, r.pairs, r.mismatches, r.maxAbsDDistM, r.maxAbsDTimeMs,
                    r.meanRelDDist, r.meanRelDTime, r.failures));
        }
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static void runPostDiagnostics(GraphHopper hopper, List<OptCoordinates> coords, int n) {
        BaseGraph baseGraph = hopper.getBaseGraph();
        LocationIndex locationIndex = hopper.getLocationIndex();
        RoutingCHGraph routingCHGraph = hopper.getCHGraphs().get(PROFILE_NAME);
        EdgeFilter snapFilter = new DefaultSnapFilter(
                routingCHGraph.getWeighting(),
                hopper.getEncodingManager().getBooleanEncodedValue(Subnetwork.key(PROFILE_NAME)));
        RouterConfig routerConfig = hopper.getRouterConfig();

        // 1) Snap n points once (3 reps) and scale by 2*(n-1)
        for (int rep = 1; rep <= REPETITIONS; rep++) {
            long bh = 0L;
            long t0 = System.nanoTime();
            for (int i = 0; i < n; i++) {
                OptCoordinates c = coords.get(i);
                Snap s = locationIndex.findClosest(c.latDouble(), c.lonDouble(), snapFilter);
                bh += s.getClosestNode();
            }
            long ns = System.nanoTime() - t0;
            double ms = ns / 1e6;
            double scaledMs = ms * 2.0 * (n - 1);
            System.out.printf(Locale.ROOT,
                    "[DIAG] SNAP_N_ONCE rep=%d (n=%d): %.3f ms (scaled x 2*(n-1)=%d -> %.3f ms, bh=%d)%n",
                    rep, n, ms, 2 * (n - 1), scaledMs, bh);
        }

        // 2) Compare visited_nodes on first 100 ordered pairs between V1 (2-point QG) and V2 (n-point QG)
        List<Snap> snaps = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            OptCoordinates c = coords.get(i);
            snaps.add(locationIndex.findClosest(c.latDouble(), c.lonDouble(), snapFilter));
        }
        QueryGraph qgAll = QueryGraph.create(baseGraph, snaps);
        int[] snapNodes = new int[n];
        for (int i = 0; i < n; i++) {
            snapNodes[i] = snaps.get(i).getClosestNode();
        }
        CHRoutingAlgorithmFactory factoryAll = new CHRoutingAlgorithmFactory(routingCHGraph, qgAll);
        PMap algoOpts = new PMap();
        algoOpts.putObject(Parameters.Routing.ALGORITHM, "");
        algoOpts.putObject(Parameters.Routing.MAX_VISITED_NODES, routerConfig.getMaxVisitedNodes());
        algoOpts.putObject(Parameters.Routing.TIMEOUT_MS, routerConfig.getTimeoutMillis());

        int sampleLimit = Math.min(100, n * (n - 1));
        long v1VisitedTotal = 0L;
        long v2VisitedTotal = 0L;
        int sampled = 0;
        String algoName = "";

        for (int i = 0; i < n && sampled < sampleLimit; i++) {
            for (int j = 0; j < n && sampled < sampleLimit; j++) {
                if (i == j) continue;
                OptCoordinates from = coords.get(i);
                OptCoordinates to = coords.get(j);

                GHRequest req = new GHRequest(from.latDouble(), from.lonDouble(), to.latDouble(), to.lonDouble())
                        .setProfile(PROFILE_NAME)
                        .setLocale(Locale.ENGLISH)
                        .putHint(Parameters.Routing.INSTRUCTIONS, false)
                        .putHint(Parameters.Routing.CALC_POINTS, false);
                GHResponse rsp = hopper.route(req);
                v1VisitedTotal += rsp.getHints().getLong("visited_nodes.sum", -1L);

                EdgeToEdgeRoutingAlgorithm algo = factoryAll.createAlgo(algoOpts);
                algoName = algo.getName();
                algo.calcPath(snapNodes[i], snapNodes[j]);
                v2VisitedTotal += algo.getVisitedNodes();

                sampled++;
            }
        }
        System.out.printf(Locale.ROOT,
                "[DIAG] Visited nodes over first %d pairs (algo=%s): V1 avg=%.1f, V2 avg=%.1f (V2/V1=%.4f), qgAll virtualNodes=%d%n",
                sampled, algoName,
                (double) v1VisitedTotal / sampled,
                (double) v2VisitedTotal / sampled,
                v1VisitedTotal > 0 ? (double) v2VisitedTotal / v1VisitedTotal : 0.0,
                qgAll.getNodes() - baseGraph.getNodes());
    }

    private static Config parseArgs(String[] args) {
        String osm = null;
        String graph = null;
        Integer n = null;
        Long seed = null;
        String out = null;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--osm" -> osm = requireArg(args, ++i, "--osm");
                case "--graph" -> graph = requireArg(args, ++i, "--graph");
                case "--n" -> n = Integer.parseInt(requireArg(args, ++i, "--n"));
                case "--seed" -> seed = Long.parseLong(requireArg(args, ++i, "--seed"));
                case "--out" -> out = requireArg(args, ++i, "--out");
                default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
            }
        }
        if (osm == null || graph == null || n == null || seed == null || out == null) {
            throw new IllegalArgumentException(
                    "Usage: --osm <path> --graph <path> --n <int> --seed <long> --out <dir>");
        }
        if (n < 2) {
            throw new IllegalArgumentException("--n must be >= 2, got " + n);
        }
        return new Config(osm, graph, n, seed, out);
    }

    private static String requireArg(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[idx];
    }

    private record Config(String osmPath, String graphPath, int n, long seed, String outDir) {
    }

    private record PointGenResult(List<OptCoordinates> points, int redrawn) {
    }

    private record MicroResult(long totalNanos, int failures, long blackhole) {
    }

    private record MatrixResult(
            double[][] dist,
            long[][] timeMs,
            long totalNanos,
            int failures,
            long snapNanos,
            long queryGraphNanos,
            long chFactoryNanos,
            long routeNanos
    ) {
        long checksum() {
            long sum = 0L;
            int n = timeMs.length;
            for (int i = 0; i < n; i++) {
                for (int j = 0; j < n; j++) {
                    if (i != j) {
                        sum += timeMs[i][j];
                    }
                }
            }
            return sum;
        }
    }

    private record TimingRow(String variant, int n, int repetition, long pairs,
                             double totalMs, double msPerPair, int failures) {
        static TimingRow of(String variant, int n, int rep, long pairs, long totalNanos, int failures) {
            double totalMs = totalNanos / 1_000_000.0;
            return new TimingRow(variant, n, rep, pairs, totalMs, totalMs / pairs, failures);
        }
    }

    private record EquivalenceRow(
            String variant,
            int n,
            long pairs,
            long mismatches,
            double maxAbsDDistM,
            long maxAbsDTimeMs,
            double meanRelDDist,
            double meanRelDTime,
            int failures
    ) {
    }
}
