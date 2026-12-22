package org.truong.gvrp_engine_api.distance_matrix.m2m;

import org.junit.jupiter.api.Test;
import org.truong.gvrp_engine_api.distance_matrix.BlockMatrixProvider;
import org.truong.gvrp_engine_api.distance_matrix.Distance;
import org.truong.gvrp_engine_api.distance_matrix.DistanceMatrix;
import org.truong.gvrp_engine_api.distance_matrix.DistanceMatrixEntry;
import org.truong.gvrp_engine_api.distance_matrix.DistanceMatrixService;
import org.truong.gvrp_engine_api.distance_matrix.DistanceProvider;
import org.truong.gvrp_engine_api.distance_matrix.MatrixMask;
import org.truong.gvrp_engine_api.distance_matrix.OptCoordinates;
import org.truong.gvrp_engine_api.job.JobCancelledException;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@link DistanceMatrixService} wiring for {@code CH_MANY_TO_MANY} vs {@code PAIRWISE}:
 * - every needed cell in BLOCK and DENSE layouts is filled exactly once;
 * - un-needed cells remain SENTINEL and diagonal cells remain 0;
 * - failed pairs become SENTINEL (not 0);
 * - {@link JobCancelledException} propagates cleanly;
 * - configuration validation fails fast.
 */
class DistanceMatrixServiceManyToManyTest {

    private static List<OptCoordinates> makeCoords(int n) {
        List<OptCoordinates> list = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            list.add(new OptCoordinates(BigDecimal.valueOf(21.0 + i * 0.001), BigDecimal.valueOf(105.8 + i * 0.001)));
        }
        return list;
    }

    private static double fakeDist(int i, int j) {
        return 100.0 * (i + 1) + (j + 1);
    }

    private static double fakeSec(int i, int j) {
        return 10L * (i + 1) + (j + 1);
    }

    @Test
    void blockLayoutFillsEveryNeededCellExactlyOnceAndMatchesPairwise() {
        // 2 depots, 1 unclustered order, 3 clusters of sizes 4, 5, 3 => n = 15
        int[] clusterByLoc = new int[]{
                MatrixMask.DEPOT, MatrixMask.DEPOT, MatrixMask.UNCLUSTERED,
                0, 0, 0, 0,
                1, 1, 1, 1, 1,
                7, 7, 7 // sparse cluster id
        };
        int n = clusterByLoc.length;
        List<OptCoordinates> coords = makeCoords(n);
        MatrixMask mask = MatrixMask.forTesting(clusterByLoc);

        AtomicInteger[][] writeCount = new AtomicInteger[n][n];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                writeCount[i][j] = new AtomicInteger();
            }
        }

        // Fail one specific needed pair (3 -> 4) to verify SENTINEL semantics
        BlockMatrixProvider fakeBlock = (c, sources, targets, sink, cancelled) -> {
            long computed = 0;
            long failed = 0;
            for (int i : sources) {
                if (cancelled.getAsBoolean()) {
                    throw new JobCancelledException("cancelled");
                }
                for (int j : targets) {
                    if (i == j) continue;
                    writeCount[i][j].incrementAndGet();
                    if (i == 3 && j == 4) {
                        sink.failed(i, j, "simulated failure");
                        failed++;
                    } else {
                        sink.put(i, j, fakeDist(i, j), fakeSec(i, j));
                        computed++;
                    }
                }
            }
            return new BlockMatrixProvider.BlockResult(computed, failed, 0, 0, 0, 0);
        };

        DistanceProvider fakePairwise = (from, to) -> {
            int i = coords.indexOf(from);
            int j = coords.indexOf(to);
            if (i == 3 && j == 4) {
                throw new IllegalStateException("simulated failure");
            }
            return new DistanceMatrixEntry(Duration.ofSeconds((long) fakeSec(i, j)), Distance.ofMeters(fakeDist(i, j)));
        };

        DistanceMatrixService m2mService = new DistanceMatrixService(fakePairwise, fakeBlock, 4, "CH_MANY_TO_MANY");
        DistanceMatrixService pwService = new DistanceMatrixService(fakePairwise, null, 4, "PAIRWISE");
        try {
            DistanceMatrix m2mMat = m2mService.createDistanceMatrix(coords, mask);
            DistanceMatrix pwMat = pwService.createDistanceMatrix(coords, mask);

            for (int i = 0; i < n; i++) {
                for (int j = 0; j < n; j++) {
                    if (i == j) {
                        assertEquals(0, writeCount[i][j].get(), "Diagonal should not be written by block provider");
                        assertEquals(0.0, m2mMat.distanceMeters(i, j));
                        assertEquals(0.0, m2mMat.timeSeconds(i, j));
                    } else if (mask.needed(i, j)) {
                        assertEquals(1, writeCount[i][j].get(),
                                "Needed cell (" + i + "," + j + ") must be filled exactly once");
                        assertEquals(pwMat.distanceMeters(i, j), m2mMat.distanceMeters(i, j),
                                "Distance mismatch at (" + i + "," + j + ")");
                        assertEquals(pwMat.timeSeconds(i, j), m2mMat.timeSeconds(i, j),
                                "Time mismatch at (" + i + "," + j + ")");
                    } else {
                        assertEquals(0, writeCount[i][j].get(),
                                "Un-needed cell (" + i + "," + j + ") must never be computed");
                        assertEquals(MatrixMask.PRUNED_METERS, m2mMat.distanceMeters(i, j));
                        assertEquals(MatrixMask.PRUNED_SECONDS, m2mMat.timeSeconds(i, j));
                    }
                }
            }
            // Verify simulated failure wrote SENTINEL, not zero
            assertEquals(MatrixMask.PRUNED_METERS, m2mMat.distanceMeters(3, 4));
            assertEquals(MatrixMask.PRUNED_SECONDS, m2mMat.timeSeconds(3, 4));
        } finally {
            m2mService.shutdownPool();
            pwService.shutdownPool();
        }
    }

    @Test
    void denseLayoutFillsEveryOffDiagonalCellExactlyOnceAndMatchesPairwise() {
        int n = 12;
        List<OptCoordinates> coords = makeCoords(n);

        AtomicInteger[][] writeCount = new AtomicInteger[n][n];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                writeCount[i][j] = new AtomicInteger();
            }
        }

        BlockMatrixProvider fakeBlock = (c, sources, targets, sink, cancelled) -> {
            long computed = 0;
            for (int i : sources) {
                for (int j : targets) {
                    if (i == j) continue;
                    writeCount[i][j].incrementAndGet();
                    sink.put(i, j, fakeDist(i, j), fakeSec(i, j));
                    computed++;
                }
            }
            return new BlockMatrixProvider.BlockResult(computed, 0, 0, 0, 0, 0);
        };

        DistanceProvider fakePairwise = (from, to) -> {
            int i = coords.indexOf(from);
            int j = coords.indexOf(to);
            return new DistanceMatrixEntry(Duration.ofSeconds((long) fakeSec(i, j)), Distance.ofMeters(fakeDist(i, j)));
        };

        DistanceMatrixService m2mService = new DistanceMatrixService(fakePairwise, fakeBlock, 4, "CH_MANY_TO_MANY");
        DistanceMatrixService pwService = new DistanceMatrixService(fakePairwise, null, 4, "PAIRWISE");
        try {
            DistanceMatrix m2mMat = m2mService.createDistanceMatrix(coords, null);
            DistanceMatrix pwMat = pwService.createDistanceMatrix(coords, null);

            for (int i = 0; i < n; i++) {
                for (int j = 0; j < n; j++) {
                    if (i == j) {
                        assertEquals(0, writeCount[i][j].get());
                        assertEquals(0.0, m2mMat.distanceMeters(i, j));
                        assertEquals(0.0, m2mMat.timeSeconds(i, j));
                    } else {
                        assertEquals(1, writeCount[i][j].get(),
                                "Dense cell (" + i + "," + j + ") must be filled exactly once");
                        assertEquals(pwMat.distanceMeters(i, j), m2mMat.distanceMeters(i, j));
                        assertEquals(pwMat.timeSeconds(i, j), m2mMat.timeSeconds(i, j));
                    }
                }
            }
        } finally {
            m2mService.shutdownPool();
            pwService.shutdownPool();
        }
    }

    @Test
    void cancellationPropagatesForBlockAndDenseLayouts() {
        int[] clusterByLoc = new int[]{MatrixMask.DEPOT, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4};
        List<OptCoordinates> coords = makeCoords(clusterByLoc.length);
        MatrixMask mask = MatrixMask.forTesting(clusterByLoc);

        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        BlockMatrixProvider cancellingBlock = (c, sources, targets, sink, cancelled) -> {
            if (cancelled.getAsBoolean()) {
                throw new JobCancelledException("cancelled inside block");
            }
            cancelFlag.set(true);
            throw new JobCancelledException("cancelled mid-block");
        };

        DistanceProvider unused = (a, b) -> DistanceMatrixEntry.ZERO;
        DistanceMatrixService svc = new DistanceMatrixService(unused, cancellingBlock, 4, "CH_MANY_TO_MANY");
        try {
            // Pre-cancelled
            assertThrows(JobCancelledException.class,
                    () -> svc.createDistanceMatrix(coords, mask, () -> true));
            assertThrows(JobCancelledException.class,
                    () -> svc.createDistanceMatrix(coords, null, () -> true));

            // Mid-build cancellation inside block provider on pool thread
            cancelFlag.set(false);
            BooleanSupplier flag = cancelFlag::get;
            assertThrows(JobCancelledException.class,
                    () -> svc.createDistanceMatrix(coords, mask, flag));
            cancelFlag.set(false);
            assertThrows(JobCancelledException.class,
                    () -> svc.createDistanceMatrix(coords, null, flag));
        } finally {
            svc.shutdownPool();
        }
    }

    @Test
    void rejectsUnknownAlgorithmOrMissingBlockProvider() {
        DistanceProvider dummy = (a, b) -> DistanceMatrixEntry.ZERO;
        assertThrows(IllegalArgumentException.class,
                () -> new DistanceMatrixService(dummy, null, 2, "BOGUS_ALGO"));
        assertThrows(IllegalStateException.class,
                () -> new DistanceMatrixService(dummy, null, 2, "CH_MANY_TO_MANY"));
    }

    /**
     * SCALE-50K-001: CH_MANY_TO_MANY is the default, but when its routing graph is not loaded the
     * service must behave as the PAIRWISE path did (per-pair provider, failures become SENTINEL)
     * instead of failing the whole matrix.
     */
    @Test
    void notReadyManyToManyProviderFallsBackToPairwisePath() {
        int n = 6;
        List<OptCoordinates> coords = makeCoords(n);
        AtomicInteger blockCalls = new AtomicInteger();
        BlockMatrixProvider notReady = new BlockMatrixProvider() {
            @Override
            public boolean isReady() {
                return false;
            }

            @Override
            public BlockResult computeBlock(List<OptCoordinates> c, int[] sources, int[] targets,
                                           PairSink sink, BooleanSupplier cancelled) {
                blockCalls.incrementAndGet();
                throw new IllegalStateException("GraphHopper is not initialized");
            }
        };
        AtomicInteger pairCalls = new AtomicInteger();
        DistanceProvider pairwise = (from, to) -> {
            pairCalls.incrementAndGet();
            int i = coords.indexOf(from);
            int j = coords.indexOf(to);
            return new DistanceMatrixEntry(Duration.ofSeconds((long) fakeSec(i, j)), Distance.ofMeters(fakeDist(i, j)));
        };
        DistanceMatrixService svc = new DistanceMatrixService(pairwise, notReady, 2, "CH_MANY_TO_MANY");
        try {
            DistanceMatrix m = svc.createDistanceMatrix(coords, null);
            assertEquals(0, blockCalls.get(), "a not-ready provider must not be asked for blocks");
            assertEquals(n * (n - 1), pairCalls.get(), "every off-diagonal pair goes through the pairwise provider");
            for (int i = 0; i < n; i++) {
                for (int j = 0; j < n; j++) {
                    assertEquals(i == j ? 0.0 : fakeDist(i, j), m.distanceMeters(i, j));
                }
            }
        } finally {
            svc.shutdownPool();
        }
    }
}
