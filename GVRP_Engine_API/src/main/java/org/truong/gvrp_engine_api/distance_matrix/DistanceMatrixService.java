package org.truong.gvrp_engine_api.distance_matrix;

import com.carrotsearch.hppc.IntArrayList;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.truong.gvrp_engine_api.distance_matrix.m2m.EdgeBasedChManyToMany;
import org.truong.gvrp_engine_api.job.JobCancelledException;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

@Slf4j
@Service
public class DistanceMatrixService {

    public enum MatrixAlgorithm {
        PAIRWISE,
        CH_MANY_TO_MANY;

        public static MatrixAlgorithm parse(String value) {
            if (value == null || value.isBlank()) {
                return CH_MANY_TO_MANY;
            }
            try {
                return MatrixAlgorithm.valueOf(value.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException(
                        "Unsupported gvrp.matrix.algorithm='" + value
                                + "'. Expected PAIRWISE or CH_MANY_TO_MANY.", ex);
            }
        }
    }

    private static final int LARGE_GROUP_THRESHOLD = EdgeBasedChManyToMany.DEFAULT_TARGET_CHUNK_SIZE;

    private final DistanceProvider primaryProvider;
    private final BlockMatrixProvider blockMatrixProvider;
    private final MatrixAlgorithm algorithm;

    /**
     * Pool RIÊNG cho matrix build — KHÔNG dùng common ForkJoinPool để tránh
     * giành luồng với request threads / CompletableFuture async của toàn app.
     */
    private final ForkJoinPool matrixPool;

    public DistanceMatrixService(
            DistanceProvider primaryProvider,
            int configuredParallelism) {
        this(primaryProvider, null, configuredParallelism, MatrixAlgorithm.PAIRWISE.name());
    }

    @Autowired
    public DistanceMatrixService(
            @Qualifier(value = "graphHoperDistanceProvider") DistanceProvider primaryProvider,
            @Autowired(required = false) BlockMatrixProvider blockMatrixProvider,
            @Value("${gvrp.matrix.parallelism:0}") int configuredParallelism,
            @Value("${gvrp.matrix.algorithm:CH_MANY_TO_MANY}") String configuredAlgorithm) {
        this.primaryProvider = primaryProvider;
        this.blockMatrixProvider = blockMatrixProvider;
        this.algorithm = MatrixAlgorithm.parse(configuredAlgorithm);
        if (this.algorithm == MatrixAlgorithm.CH_MANY_TO_MANY && this.blockMatrixProvider == null) {
            throw new IllegalStateException(
                    "gvrp.matrix.algorithm=CH_MANY_TO_MANY requires a BlockMatrixProvider bean");
        }
        // 0 = tự chọn (số core - 1); đặt >0 trong config để ghim cho benchmark.
        int parallelism = configuredParallelism > 0
                ? configuredParallelism
                : Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
        this.matrixPool = new ForkJoinPool(parallelism);
        log.info("[Matrix] Khởi tạo pool riêng cho matrix build: parallelism={} algorithm={}",
                parallelism, this.algorithm);
    }

    public int parallelism() {
        return matrixPool.getParallelism();
    }

    public MatrixAlgorithm algorithm() {
        return algorithm;
    }

    @PreDestroy
    public void shutdownPool() {
        matrixPool.shutdown();
        log.info("[Matrix] Đã shutdown pool riêng của matrix build");
    }

    /** Overload giữ tương thích (không hỗ trợ hủy) — dùng cho test / lời gọi cũ. */
    public DistanceMatrix createDistanceMatrix(List<OptCoordinates> coordinates, MatrixMask mask) {
        return createDistanceMatrix(coordinates, mask, () -> false);
    }

    /**
     * Dựng ma trận khoảng cách/thời gian.
     * <p>
     * HAI NHÁNH LƯU TRỮ:
     * <ul>
     *   <li><b>BLOCK</b> (mask có cụm): chỉ cấp phát và chỉ duyệt những ô mà
     *       {@link MatrixMask#needed} trả true. Bộ nhớ O(N·S), vòng lặp O(N·S).</li>
     *   <li><b>DÀY</b> (mask null/đầy): 2 × double[n][n], có guard fail-loud.
     *       Bộ nhớ O(n²) — n = 50 010 cần 37 GiB, không khả thi trên máy local.</li>
     * </ul>
     * Bản cũ luôn cấp phát dày rồi ghi sentinel vào 99.66% ô: prune giảm số lần gọi
     * GraphHopper nhưng KHÔNG giảm một byte nào, và vòng lặp vẫn chạy đủ n² vòng.
     *
     * @param cancelled cờ hủy hợp tác — kiểm ở đầu mỗi hàng; nếu bật thì ném
     *                  JobCancelledException để thoát sớm (cho phép cancel job
     *                  ngay trong lúc dựng ma trận, vốn có thể mất nhiều phút).
     */
    public DistanceMatrix createDistanceMatrix(List<OptCoordinates> coordinates, MatrixMask mask,
                                               BooleanSupplier cancelled) {
        int n = coordinates.size();
        boolean blockLayout = mask != null && !mask.isFull() && mask.clusterByLoc() != null;

        if (algorithm == MatrixAlgorithm.CH_MANY_TO_MANY) {
            if (!blockMatrixProvider.isReady()) {
                log.warn("[Matrix] CH_MANY_TO_MANY provider not ready (routing graph not loaded); "
                        + "using the PAIRWISE path for this matrix");
                return blockLayout
                        ? buildBlock(coordinates, mask, cancelled, n)
                        : buildDense(coordinates, cancelled, n);
            }
            return blockLayout
                    ? buildBlockManyToMany(coordinates, mask, cancelled, n)
                    : buildDenseManyToMany(coordinates, cancelled, n);
        }

        return blockLayout
                ? buildBlock(coordinates, mask, cancelled, n)
                : buildDense(coordinates, cancelled, n);
    }

    // ==================== NHÁNH BLOCK (PAIRWISE) — O(N·S) bộ nhớ và thời gian ====================

    private DistanceMatrix buildBlock(List<OptCoordinates> coordinates, MatrixMask mask,
                                      BooleanSupplier cancelled, int n) {
        long t0 = System.nanoTime();

        BlockDiagonalCostMatrix matrix = BlockDiagonalCostMatrix.allocate(mask.clusterByLoc());

        long stored = matrix.storedCells();
        long densePairs = (long) n * n;
        log.info("[Matrix] Bố cục BLOCK {}x{} | algorithm={} | {} cụm, dải rộng {} | lưu {} / {} ô ({}% ô dày là rác) "
                        + "| {} thay vì {} (giảm {}×) | threads={}",
                n, n, algorithm, matrix.clusterCount(), matrix.wideCount(),
                stored, densePairs,
                String.format("%.2f", 100.0 * matrix.savedFraction()),
                MatrixMemory.humanBytes(matrix.allocatedBytes()),
                MatrixMemory.humanBytes(MatrixMemory.denseBytes(n)),
                MatrixMemory.denseBytes(n) / Math.max(1, matrix.allocatedBytes()),
                matrixPool.getParallelism());

        LongAdder computed = new LongAdder();
        LongAdder failed = new LongAdder();
        AtomicInteger rowsDone = new AtomicInteger();
        int logEvery = Math.max(1, n / 10);

        runOnPool(() ->
                IntStream.range(0, n).parallel().forEach(i -> {
                    if (cancelled.getAsBoolean()) {
                        throw new JobCancelledException("Job bị hủy trong lúc dựng ma trận (matrix build)");
                    }
                    // CHỈ duyệt các ô có chỗ lưu. Bản cũ duyệt cả n cột cho mỗi hàng
                    // (n=50 010 -> 2.5 tỉ vòng + 2.5 tỉ atomic increment bị tranh chấp).
                    int[] targets = matrix.targetsFor(i);
                    for (int j : targets) {
                        if (i == j) continue;
                        try {
                            DistanceMatrixEntry e = primaryProvider.fetch(coordinates.get(i), coordinates.get(j));
                            matrix.put(i, j, e.distanceMeters(), e.timeSeconds());
                            computed.increment();
                        } catch (Exception e) {
                            log.warn("[Matrix] Route {}->{} lỗi, điền SENTINEL (KHÔNG dùng ZERO để tránh route rác): {}",
                                    i, j, e.getMessage());
                            matrix.put(i, j, MatrixMask.PRUNED_METERS, MatrixMask.PRUNED_SECONDS);
                            failed.increment();
                        }
                    }
                    int done = rowsDone.incrementAndGet();
                    if (done % logEvery == 0 || done == n) {
                        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
                        log.info("[Matrix] Tiến độ {}/{} hàng ({}%) | computed={} failed={} | {} ms",
                                done, n, 100 * done / n, computed.sum(), failed.sum(), elapsedMs);
                    }
                })
        );

        logSummary(n, t0, computed.sum(), failed.sum(), densePairs - computed.sum() - failed.sum(),
                matrix, BlockMatrixProvider.BlockResult.EMPTY);
        warnIfSuspicious(failed.sum(), computed.sum(), matrix.clusterCount());
        return new DistanceMatrix(coordinates, matrix);
    }

    // ==================== NHÁNH BLOCK (CH_MANY_TO_MANY) ====================

    private record RowGroup(int[] sources, int[] targets) {
    }

    private DistanceMatrix buildBlockManyToMany(List<OptCoordinates> coordinates, MatrixMask mask,
                                                BooleanSupplier cancelled, int n) {
        long t0 = System.nanoTime();
        if (cancelled.getAsBoolean()) {
            throw new JobCancelledException("Job bị hủy trong lúc dựng ma trận (matrix build)");
        }

        BlockDiagonalCostMatrix matrix = BlockDiagonalCostMatrix.allocate(mask.clusterByLoc());

        long stored = matrix.storedCells();
        long densePairs = (long) n * n;
        log.info("[Matrix] Bố cục BLOCK {}x{} | algorithm={} | {} cụm, dải rộng {} | lưu {} / {} ô ({}% ô dày là rác) "
                        + "| {} thay vì {} (giảm {}×) | threads={}",
                n, n, algorithm, matrix.clusterCount(), matrix.wideCount(),
                stored, densePairs,
                String.format("%.2f", 100.0 * matrix.savedFraction()),
                MatrixMemory.humanBytes(matrix.allocatedBytes()),
                MatrixMemory.humanBytes(MatrixMemory.denseBytes(n)),
                MatrixMemory.denseBytes(n) / Math.max(1, matrix.allocatedBytes()),
                matrixPool.getParallelism());

        // Group rows by targetsFor(i) array identity (one group per cluster + one for WIDE rows)
        IdentityHashMap<int[], IntArrayList> grouped = new IdentityHashMap<>();
        for (int i = 0; i < n; i++) {
            int[] t = matrix.targetsFor(i);
            IntArrayList list = grouped.get(t);
            if (list == null) {
                list = new IntArrayList();
                grouped.put(t, list);
            }
            list.add(i);
        }

        List<RowGroup> smallGroups = new ArrayList<>();
        List<RowGroup> largeGroups = new ArrayList<>();
        for (Map.Entry<int[], IntArrayList> e : grouped.entrySet()) {
            int[] sources = e.getValue().toArray();
            int[] targets = e.getKey();
            RowGroup rg = new RowGroup(sources, targets);
            if (sources.length > LARGE_GROUP_THRESHOLD || targets.length > LARGE_GROUP_THRESHOLD) {
                largeGroups.add(rg);
            } else {
                smallGroups.add(rg);
            }
        }

        // If there are fewer small groups than threads, let each group also parallelize internally
        if (smallGroups.size() < matrixPool.getParallelism()) {
            largeGroups.addAll(smallGroups);
            smallGroups.clear();
        }

        Object preparedCtx = blockMatrixProvider.prepareContext(coordinates, matrixPool, cancelled);

        LongAdder computed = new LongAdder();
        LongAdder failed = new LongAdder();
        LongAdder fbInvalid = new LongAdder();
        LongAdder fbIdentical = new LongAdder();
        LongAdder fbSameEdge = new LongAdder();
        LongAdder fbNoPath = new LongAdder();
        LongAdder totalChunks = new LongAdder();
        LongAdder totalBucketEntries = new LongAdder();
        java.util.concurrent.atomic.AtomicLong maxBucketEntries = new java.util.concurrent.atomic.AtomicLong();
        AtomicInteger rowsDone = new AtomicInteger();
        int logEvery = Math.max(1, n / 10);

        BlockMatrixProvider.PairSink sink = new BlockMatrixProvider.PairSink() {
            @Override
            public void put(int i, int j, double distanceMeters, double timeSeconds) {
                matrix.put(i, j, distanceMeters, timeSeconds);
            }

            @Override
            public void failed(int i, int j, String reason) {
                log.warn("[Matrix] Route {}->{} lỗi, điền SENTINEL (KHÔNG dùng ZERO để tránh route rác): {}",
                        i, j, reason);
                matrix.put(i, j, MatrixMask.PRUNED_METERS, MatrixMask.PRUNED_SECONDS);
            }
        };

        // 1) Cluster groups in parallel across matrixPool (each cluster runs single-threaded internally)
        if (!smallGroups.isEmpty()) {
            runOnPool(() -> smallGroups.parallelStream().forEach(group -> {
                if (cancelled.getAsBoolean()) {
                    throw new JobCancelledException("Job bị hủy trong lúc dựng ma trận (matrix build)");
                }
                BlockMatrixProvider.BlockResult res = blockMatrixProvider.computeBlock(
                        preparedCtx, coordinates, group.sources, group.targets, null, sink, cancelled);
                accumulateResult(res, computed, failed, fbInvalid, fbIdentical, fbSameEdge, fbNoPath,
                        totalChunks, totalBucketEntries, maxBucketEntries);
                int prev = rowsDone.getAndAdd(group.sources.length);
                int done = prev + group.sources.length;
                if (done / logEvery > prev / logEvery || done == n) {
                    long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
                    log.info("[Matrix] Tiến độ {}/{} hàng ({}%) | computed={} failed={} | {} ms",
                            done, n, 100 * done / Math.max(1, n), computed.sum(), failed.sum(), elapsedMs);
                }
            }));
        }

        // 2) Large groups (e.g. WIDE rows with all N targets) parallelize searches across matrixPool
        for (RowGroup group : largeGroups) {
            if (cancelled.getAsBoolean()) {
                throw new JobCancelledException("Job bị hủy trong lúc dựng ma trận (matrix build)");
            }
            BlockMatrixProvider.BlockResult res = blockMatrixProvider.computeBlock(
                    preparedCtx, coordinates, group.sources, group.targets, matrixPool, sink, cancelled);
            accumulateResult(res, computed, failed, fbInvalid, fbIdentical, fbSameEdge, fbNoPath,
                    totalChunks, totalBucketEntries, maxBucketEntries);
            int prev = rowsDone.getAndAdd(group.sources.length);
            int done = prev + group.sources.length;
            if (done / logEvery > prev / logEvery || done == n) {
                long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
                log.info("[Matrix] Tiến độ {}/{} hàng ({}%) | computed={} failed={} | {} ms",
                        done, n, 100 * done / Math.max(1, n), computed.sum(), failed.sum(), elapsedMs);
            }
        }

        BlockMatrixProvider.BlockResult totalStats = new BlockMatrixProvider.BlockResult(
                computed.sum(), failed.sum(),
                fbInvalid.sum(), fbIdentical.sum(), fbSameEdge.sum(), fbNoPath.sum(),
                totalChunks.sum(), totalBucketEntries.sum(), maxBucketEntries.get());

        logSummary(n, t0, computed.sum(), failed.sum(), densePairs - computed.sum() - failed.sum(),
                matrix, totalStats);
        warnIfSuspicious(failed.sum(), computed.sum(), matrix.clusterCount());
        return new DistanceMatrix(coordinates, matrix);
    }

    // ==================== NHÁNH DÀY (PAIRWISE) — chỉ cho job nhỏ / Pareto ====================

    private DistanceMatrix buildDense(List<OptCoordinates> coordinates,
                                      BooleanSupplier cancelled, int n) {
        long t0 = System.nanoTime();
        long densePairs = (long) n * n;

        log.info("[Matrix] Bố cục DÀY {}x{} = {} cặp | algorithm={} | {} | threads={} "
                        + "| KHÔNG có mask cụm nên không thể lưu block",
                n, n, densePairs, algorithm, MatrixMemory.humanBytes(MatrixMemory.denseBytes(n)),
                matrixPool.getParallelism());

        // Guard TRƯỚC khi cấp phát: thà chết ngay với con số rõ ràng hơn là GC-thrash 20 phút.
        DenseCostMatrix matrix = DenseCostMatrix.allocate(n);

        LongAdder computed = new LongAdder();
        LongAdder failed = new LongAdder();
        AtomicInteger rowsDone = new AtomicInteger();
        int logEvery = Math.max(1, n / 10);

        runOnPool(() ->
                IntStream.range(0, n).parallel().forEach(i -> {
                    if (cancelled.getAsBoolean()) {
                        throw new JobCancelledException("Job bị hủy trong lúc dựng ma trận (matrix build)");
                    }
                    for (int j = 0; j < n; j++) {
                        if (i == j) {
                            matrix.put(i, j, 0.0, 0.0);
                        } else {
                            try {
                                DistanceMatrixEntry e = primaryProvider.fetch(coordinates.get(i), coordinates.get(j));
                                matrix.put(i, j, e.distanceMeters(), e.timeSeconds());
                                computed.increment();
                            } catch (Exception e) {
                                log.warn("[Matrix] Route {}->{} lỗi, điền SENTINEL (KHÔNG dùng ZERO để tránh route rác): {}",
                                        i, j, e.getMessage());
                                matrix.put(i, j, MatrixMask.PRUNED_METERS, MatrixMask.PRUNED_SECONDS);
                                failed.increment();
                            }
                        }
                    }
                    int done = rowsDone.incrementAndGet();
                    if (done % logEvery == 0 || done == n) {
                        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
                        log.info("[Matrix] Tiến độ {}/{} hàng ({}%) | computed={} failed={} | {} ms",
                                done, n, 100 * done / n, computed.sum(), failed.sum(), elapsedMs);
                    }
                })
        );

        logSummary(n, t0, computed.sum(), failed.sum(), 0, matrix, BlockMatrixProvider.BlockResult.EMPTY);
        warnIfSuspicious(failed.sum(), computed.sum(), 0);
        return new DistanceMatrix(coordinates, matrix);
    }

    // ==================== NHÁNH DÀY (CH_MANY_TO_MANY) ====================

    private DistanceMatrix buildDenseManyToMany(List<OptCoordinates> coordinates,
                                                BooleanSupplier cancelled, int n) {
        long t0 = System.nanoTime();
        if (cancelled.getAsBoolean()) {
            throw new JobCancelledException("Job bị hủy trong lúc dựng ma trận (matrix build)");
        }
        long densePairs = (long) n * n;

        log.info("[Matrix] Bố cục DÀY {}x{} = {} cặp | algorithm={} | {} | threads={} "
                        + "| KHÔNG có mask cụm nên không thể lưu block",
                n, n, densePairs, algorithm, MatrixMemory.humanBytes(MatrixMemory.denseBytes(n)),
                matrixPool.getParallelism());

        DenseCostMatrix matrix = DenseCostMatrix.allocate(n);
        int[] all = new int[n];
        for (int i = 0; i < n; i++) {
            all[i] = i;
            matrix.put(i, i, 0.0, 0.0);
        }

        Object preparedCtx = blockMatrixProvider.prepareContext(coordinates, matrixPool, cancelled);

        BlockMatrixProvider.PairSink sink = new BlockMatrixProvider.PairSink() {
            @Override
            public void put(int i, int j, double distanceMeters, double timeSeconds) {
                matrix.put(i, j, distanceMeters, timeSeconds);
            }

            @Override
            public void failed(int i, int j, String reason) {
                log.warn("[Matrix] Route {}->{} lỗi, điền SENTINEL (KHÔNG dùng ZERO để tránh route rác): {}",
                        i, j, reason);
                matrix.put(i, j, MatrixMask.PRUNED_METERS, MatrixMask.PRUNED_SECONDS);
            }
        };

        BlockMatrixProvider.BlockResult res = blockMatrixProvider.computeBlock(
                preparedCtx, coordinates, all, all, matrixPool, sink, cancelled);

        logSummary(n, t0, res.computed(), res.failed(), 0, matrix, res);
        warnIfSuspicious(res.failed(), res.computed(), 0);
        return new DistanceMatrix(coordinates, matrix);
    }

    // ==================== HELPERS & LOG ====================

    private void runOnPool(Runnable task) {
        try {
            matrixPool.submit(task).join();
        } catch (RuntimeException ex) {
            JobCancelledException cancelledEx = unwrapCancelled(ex);
            if (cancelledEx != null) {
                throw cancelledEx;
            }
            throw ex;
        }
    }

    private static JobCancelledException unwrapCancelled(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof JobCancelledException jce) {
                return jce;
            }
            cur = cur.getCause();
        }
        return null;
    }

    private static void accumulateResult(BlockMatrixProvider.BlockResult res,
                                         LongAdder computed,
                                         LongAdder failed,
                                         LongAdder fbInvalid,
                                         LongAdder fbIdentical,
                                         LongAdder fbSameEdge,
                                         LongAdder fbNoPath,
                                         LongAdder totalChunks,
                                         LongAdder totalBucketEntries,
                                         java.util.concurrent.atomic.AtomicLong maxBucketEntries) {
        computed.add(res.computed());
        failed.add(res.failed());
        fbInvalid.add(res.fallbackInvalidSnap());
        fbIdentical.add(res.fallbackIdenticalSnap());
        fbSameEdge.add(res.fallbackSameEdge());
        fbNoPath.add(res.fallbackNoPath());
        totalChunks.add(res.chunks());
        totalBucketEntries.add(res.totalBucketEntries());
        maxBucketEntries.accumulateAndGet(res.maxBucketEntriesPerChunk(), Math::max);
    }

    private void logSummary(int n, long t0, long computed, long failed, long notStored,
                            CostMatrix matrix, BlockMatrixProvider.BlockResult fb) {
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        double throughput = computed / Math.max(1e-3, elapsedMs / 1000.0);
        double msPerLocation = elapsedMs / (double) Math.max(1, n);

        // ms/location là hằng số đo được ~76-91 ms trên dải 10k-18k order (prep TUYẾN TÍNH).
        // In ra để mỗi job tự cập nhật hằng số, thay vì phải suy ngược từ mốc thời gian.
        log.info("[Matrix] XONG {} {}x{} [algorithm={}] trong {} ms | computed={} ({} route/s) | không-lưu={} | failed={} "
                        + "| fallbacks={}(invalid={},identical={},sameEdge={},noPath={}) "
                        + "| m2m(chunks={},bucketEntries={},maxChunkEntries={}) "
                        + "| {} | {} ms/location (hằng số chiếu quy mô)",
                matrix.layout(), n, n, algorithm, elapsedMs, computed,
                String.format("%.0f", throughput), notStored, failed,
                fb.totalFallbacks(), fb.fallbackInvalidSnap(), fb.fallbackIdenticalSnap(),
                fb.fallbackSameEdge(), fb.fallbackNoPath(),
                fb.chunks(), fb.totalBucketEntries(), fb.maxBucketEntriesPerChunk(),
                MatrixMemory.humanBytes(matrix.allocatedBytes()),
                String.format("%.1f", msPerLocation));
    }

    private void warnIfSuspicious(long failed, long computed, int clusterCount) {
        if (failed > 0) {
            log.warn("[Matrix] Có {} cặp route lỗi ({}%) — kiểm tra tọa độ/map/subnetwork",
                    failed, String.format("%.2f", 100.0 * failed / Math.max(1, computed)));
        }
        if (clusterCount == 1) {
            log.warn("[Matrix] Chỉ có 1 cụm — block-diagonal suy biến về ma trận dày, "
                    + "không tiết kiệm được bộ nhớ. Kiểm tra CLUSTER_TARGET_SIZE và VehicleClusterAssigner.");
        }
    }
}
