package org.truong.gvrp_engine_api.distance_matrix.m2m;

import com.carrotsearch.hppc.IntIntHashMap;
import com.graphhopper.routing.ch.ShortcutUnpacker;
import com.graphhopper.routing.weighting.Weighting;
import com.graphhopper.storage.BaseGraph;
import com.graphhopper.storage.RoutingCHEdgeExplorer;
import com.graphhopper.storage.RoutingCHEdgeIterator;
import com.graphhopper.storage.RoutingCHGraph;
import com.graphhopper.util.EdgeIterator;
import com.graphhopper.util.GHUtility;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.truong.gvrp_engine_api.job.JobCancelledException;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import static com.graphhopper.util.EdgeIterator.NO_EDGE;

/**
 * Exact many-to-many shortest-path matrix on GraphHopper 11's edge-based Contraction Hierarchies
 * using the bucket method (Knopp et al. 2007) adapted to edge-based CH with turn costs.
 *
 * <p>Spring-independent core algorithm: takes a {@link BaseGraph}, an edge-based
 * {@link RoutingCHGraph}, its {@link Weighting}, and precomputed single-point
 * {@link LocationPhantom}s, and computes exact path weight, distance (meters), and time (ms)
 * matching GraphHopper's per-pair bidirectional edge-based CH query.
 *
 * <p>Thread safety: instances are immutable and thread-safe; per-search mutable state lives in
 * thread-local {@link SearchWorkspace} instances, and lazy shortcut unpacking on shared
 * {@link SearchTree}s uses lock-free acquire/release publication.
 */
public final class EdgeBasedChManyToMany {

    private static final Logger log = LoggerFactory.getLogger(EdgeBasedChManyToMany.class);

    public static final int DEFAULT_TARGET_CHUNK_SIZE = 1024;
    public static final int DEFAULT_SOURCE_CHUNK_SIZE = 1024;

    private static final VarHandle LONG_ARRAY_VH = MethodHandles.arrayElementVarHandle(long[].class);
    private static final VarHandle DOUBLE_ARRAY_VH = MethodHandles.arrayElementVarHandle(double[].class);

    private static final byte FLAG_TOWER_ROOT = 1;
    private static final byte FLAG_PHANTOM_ROOT = 2;

    public enum FallbackReason {
        INVALID_SNAP,
        IDENTICAL_SNAP,
        SAME_ORIGINAL_EDGE,
        NO_PATH_FOUND
    }

    public interface ResultConsumer {
        void onResult(int sourceIndex, int targetIndex, double weight, double distanceMeters, long timeMillis);

        void onFallback(int sourceIndex, int targetIndex, FallbackReason reason);
    }

    public record BlockStats(
            long computed,
            long fallbackInvalidSnap,
            long fallbackIdenticalSnap,
            long fallbackSameEdge,
            long fallbackNoPath,
            int chunks,
            long totalBucketEntries,
            long maxBucketEntriesPerChunk
    ) {
        public long totalFallbacks() {
            return fallbackInvalidSnap + fallbackIdenticalSnap + fallbackSameEdge + fallbackNoPath;
        }
    }

    private final BaseGraph baseGraph;
    private final RoutingCHGraph chGraph;
    private final Weighting weighting;
    private final boolean hasTurnCosts;
    private final int targetChunkSize;
    private final int sourceChunkSize;

    public EdgeBasedChManyToMany(BaseGraph baseGraph, RoutingCHGraph chGraph, Weighting weighting) {
        this(baseGraph, chGraph, weighting, DEFAULT_TARGET_CHUNK_SIZE, DEFAULT_SOURCE_CHUNK_SIZE);
    }

    public EdgeBasedChManyToMany(BaseGraph baseGraph,
                                 RoutingCHGraph chGraph,
                                 Weighting weighting,
                                 int targetChunkSize,
                                 int sourceChunkSize) {
        if (baseGraph == null || chGraph == null || weighting == null) {
            throw new IllegalArgumentException("baseGraph, chGraph, and weighting must be non-null");
        }
        if (!chGraph.isEdgeBased()) {
            throw new IllegalArgumentException("EdgeBasedChManyToMany requires an edge-based RoutingCHGraph");
        }
        if (targetChunkSize <= 0 || sourceChunkSize <= 0) {
            throw new IllegalArgumentException("Chunk sizes must be positive");
        }
        this.baseGraph = baseGraph;
        this.chGraph = chGraph;
        this.weighting = weighting;
        this.hasTurnCosts = chGraph.hasTurnCosts();
        this.targetChunkSize = targetChunkSize;
        this.sourceChunkSize = sourceChunkSize;
    }

    public BaseGraph baseGraph() {
        return baseGraph;
    }

    public RoutingCHGraph chGraph() {
        return chGraph;
    }

    public Weighting weighting() {
        return weighting;
    }

    public int targetChunkSize() {
        return targetChunkSize;
    }

    public int sourceChunkSize() {
        return sourceChunkSize;
    }

    /**
     * Computes all off-diagonal pairs {@code (sources[a], targets[b])} with
     * {@code sources[a] != targets[b]} on the calling thread.
     */
    public BlockStats computeBlock(LocationPhantom[] phantoms,
                                   int[] sources,
                                   int[] targets,
                                   ResultConsumer consumer,
                                   BooleanSupplier cancelled) {
        return computeBlock(phantoms, sources, targets, null, consumer, cancelled);
    }

    /**
     * Computes all off-diagonal pairs {@code (sources[a], targets[b])} with
     * {@code sources[a] != targets[b]}.
     *
     * <p>If {@code pool} is non-null and the block is large enough to benefit from intra-block
     * parallelism, upward searches and bucket scans run on {@code pool} while preserving
     * single-writer-per-source-row semantics when invoking {@code consumer}.
     */
    public BlockStats computeBlock(LocationPhantom[] phantoms,
                                   int[] sources,
                                   int[] targets,
                                   ForkJoinPool pool,
                                   ResultConsumer consumer,
                                   BooleanSupplier cancelled) {
        if (sources.length == 0 || targets.length == 0) {
            return new BlockStats(0, 0, 0, 0, 0, 0, 0, 0);
        }
        BooleanSupplier cancelCheck = cancelled != null ? cancelled : () -> false;
        checkCancelled(cancelCheck);

        // When targets vastly outnumber sources and exceed one chunk (e.g., WIDE depot row: 1 x 18,000),
        // flip bucket direction: bucket the small source set and stream target backward searches in chunks
        // so each target runs its upward search once and memory stays bounded.
        if (sources.length < targets.length && targets.length > targetChunkSize) {
            return computeForwardBucketed(phantoms, sources, targets, pool, consumer, cancelCheck);
        }
        return computeBackwardBucketed(phantoms, sources, targets, pool, consumer, cancelCheck);
    }

    // ==================== BACKWARD-BUCKETED MODE (standard: |T| <= chunk or |S| >= |T|) ====================

    private BlockStats computeBackwardBucketed(LocationPhantom[] phantoms,
                                               int[] sources,
                                               int[] targets,
                                               ForkJoinPool pool,
                                               ResultConsumer consumer,
                                               BooleanSupplier cancelled) {
        LongAdder computed = new LongAdder();
        LongAdder fbInvalid = new LongAdder();
        LongAdder fbIdentical = new LongAdder();
        LongAdder fbSameEdge = new LongAdder();
        LongAdder fbNoPath = new LongAdder();

        int numTargetChunks = (targets.length + targetChunkSize - 1) / targetChunkSize;
        long totalBucketEntries = 0L;
        long maxBucketEntries = 0L;

        ThreadLocal<SearchWorkspace> tlWorkspace = ThreadLocal.withInitial(this::createWorkspace);

        for (int tStart = 0; tStart < targets.length; tStart += targetChunkSize) {
            checkCancelled(cancelled);
            int tEnd = Math.min(targets.length, tStart + targetChunkSize);
            int tLen = tEnd - tStart;

            // 1) Run backward upward CH search for each target in this chunk
            SearchTree[] bwdTrees = new SearchTree[tLen];
            if (pool != null && tLen >= 16) {
                final int baseT = tStart;
                pool.submit(() -> IntStream.range(0, tLen).parallel().forEach(ti -> {
                    checkCancelled(cancelled);
                    SearchWorkspace ws = tlWorkspace.get();
                    bwdTrees[ti] = runUpwardSearch(phantoms[targets[baseT + ti]], true, ws);
                })).join();
            } else {
                SearchWorkspace ws = tlWorkspace.get();
                for (int ti = 0; ti < tLen; ti++) {
                    checkCancelled(cancelled);
                    bwdTrees[ti] = runUpwardSearch(phantoms[targets[tStart + ti]], true, ws);
                }
            }

            // 2) Build node-indexed CSR backward buckets grouped by bwdOutEdge
            BucketTable bwdBuckets = BucketTable.build(bwdTrees);
            totalBucketEntries += bwdBuckets.totalEntries;
            if (bwdBuckets.totalEntries > maxBucketEntries) {
                maxBucketEntries = bwdBuckets.totalEntries;
            }

            if (log.isDebugEnabled()) {
                log.debug("[M2M] bwd-bucket chunk [{}, {}) of {} targets | sources={} | buckets={} entries={}",
                        tStart, tEnd, targets.length, sources.length,
                        bwdBuckets.bucketCount, bwdBuckets.totalEntries);
            }

            // 3) Process sources in chunks (bounded memory, single-writer-per-row)
            for (int sStart = 0; sStart < sources.length; sStart += sourceChunkSize) {
                checkCancelled(cancelled);
                int sEnd = Math.min(sources.length, sStart + sourceChunkSize);
                int sLen = sEnd - sStart;
                final int baseS = sStart;
                final int baseT = tStart;

                if (pool != null && sLen >= 8) {
                    pool.submit(() -> IntStream.range(0, sLen).parallel().forEach(si -> {
                        checkCancelled(cancelled);
                        SearchWorkspace ws = tlWorkspace.get();
                        processOneSourceAgainstBwdBuckets(
                                phantoms, sources[baseS + si], targets, baseT, tLen,
                                bwdTrees, bwdBuckets, ws, consumer, cancelled,
                                computed, fbInvalid, fbIdentical, fbSameEdge, fbNoPath);
                    })).join();
                } else {
                    SearchWorkspace ws = tlWorkspace.get();
                    for (int si = 0; si < sLen; si++) {
                        checkCancelled(cancelled);
                        processOneSourceAgainstBwdBuckets(
                                phantoms, sources[baseS + si], targets, baseT, tLen,
                                bwdTrees, bwdBuckets, ws, consumer, cancelled,
                                computed, fbInvalid, fbIdentical, fbSameEdge, fbNoPath);
                    }
                }
            }
        }

        return new BlockStats(
                computed.sum(),
                fbInvalid.sum(),
                fbIdentical.sum(),
                fbSameEdge.sum(),
                fbNoPath.sum(),
                numTargetChunks,
                totalBucketEntries,
                maxBucketEntries
        );
    }

    private void processOneSourceAgainstBwdBuckets(LocationPhantom[] phantoms,
                                                   int srcIdx,
                                                   int[] targets,
                                                   int tStart,
                                                   int tLen,
                                                   SearchTree[] bwdTrees,
                                                   BucketTable bwdBuckets,
                                                   SearchWorkspace ws,
                                                   ResultConsumer consumer,
                                                   BooleanSupplier cancelled,
                                                   LongAdder computed,
                                                   LongAdder fbInvalid,
                                                   LongAdder fbIdentical,
                                                   LongAdder fbSameEdge,
                                                   LongAdder fbNoPath) {
        LocationPhantom srcPhantom = phantoms[srcIdx];
        if (!srcPhantom.isValid()) {
            for (int ti = 0; ti < tLen; ti++) {
                int tgtIdx = targets[tStart + ti];
                if (srcIdx == tgtIdx) continue;
                checkCancelled(cancelled);
                fbInvalid.increment();
                consumer.onFallback(srcIdx, tgtIdx, FallbackReason.INVALID_SNAP);
            }
            return;
        }

        SearchTree fwdTree = runUpwardSearch(srcPhantom, false, ws);
        ws.ensureJoinCapacity(tLen);
        double[] bestW = ws.joinBestWeight;
        int[] bestFwd = ws.joinBestFwdState;
        int[] bestBwd = ws.joinBestBwdState;
        int[] bestNode = ws.joinBestMeetNode;
        Arrays.fill(bestW, 0, tLen, Double.POSITIVE_INFINITY);

        // Scan backward buckets for every settled forward state
        int[] fwdNodes = fwdTree.node;
        int[] fwdEdges = fwdTree.incEdge;
        double[] fwdWeights = fwdTree.weight;
        int fSize = fwdTree.size;

        IntIntHashMap nodeToBucket = bwdBuckets.nodeToBucket;
        int[] bOffsets = bwdBuckets.bucketOffsets;
        int[] bOwners = bwdBuckets.entryOwner;
        int[] bStates = bwdBuckets.entryState;
        int[] bEdges = bwdBuckets.entryEdge;
        double[] bWeights = bwdBuckets.entryWeight;

        for (int f = 0; f < fSize; f++) {
            int v = fwdNodes[f];
            int bucketId = nodeToBucket.getOrDefault(v, -1);
            if (bucketId < 0) continue;

            int fEdge = fwdEdges[f];
            double fWeight = fwdWeights[f];
            int k = bOffsets[bucketId];
            int end = bOffsets[bucketId + 1];

            while (k < end) {
                int bEdge = bEdges[k];
                int runEnd = k + 1;
                while (runEnd < end && bEdges[runEnd] == bEdge) {
                    runEnd++;
                }

                double turnW = (!hasTurnCosts || fEdge == NO_EDGE || bEdge == NO_EDGE)
                        ? 0.0
                        : chGraph.getTurnWeight(fEdge, v, bEdge);

                if (Double.isFinite(turnW)) {
                    double baseW = fWeight + turnW;
                    for (int idx = k; idx < runEnd; idx++) {
                        double cand = baseW + bWeights[idx];
                        int ti = bOwners[idx];
                        if (cand < bestW[ti]) {
                            bestW[ti] = cand;
                            bestFwd[ti] = f;
                            bestBwd[ti] = bStates[idx];
                            bestNode[ti] = v;
                        }
                    }
                }
                k = runEnd;
            }
        }

        // Emit results (in target order) for this source row
        for (int ti = 0; ti < tLen; ti++) {
            int tgtIdx = targets[tStart + ti];
            if (srcIdx == tgtIdx) continue;

            FallbackReason fb = srcPhantom.fallbackReasonWith(phantoms[tgtIdx]);
            if (fb != null) {
                checkCancelled(cancelled);
                incrementFallback(fb, fbInvalid, fbIdentical, fbSameEdge, fbNoPath);
                consumer.onFallback(srcIdx, tgtIdx, fb);
                continue;
            }

            double w = bestW[ti];
            if (!Double.isFinite(w)) {
                checkCancelled(cancelled);
                fbNoPath.increment();
                consumer.onFallback(srcIdx, tgtIdx, FallbackReason.NO_PATH_FOUND);
                continue;
            }

            int fIdx = bestFwd[ti];
            int bIdx = bestBwd[ti];
            int meetNode = bestNode[ti];
            SearchTree bwdTree = bwdTrees[ti];

            ensureUnpacked(fwdTree, fIdx, false, ws);
            ensureUnpacked(bwdTree, bIdx, true, ws);

            double dist = (double) DOUBLE_ARRAY_VH.getOpaque(fwdTree.cumDist, fIdx)
                    + (double) DOUBLE_ARRAY_VH.getOpaque(bwdTree.cumDist, bIdx);
            long fMillis = (long) LONG_ARRAY_VH.getAcquire(fwdTree.cumMillis, fIdx);
            long bMillis = (long) LONG_ARRAY_VH.getAcquire(bwdTree.cumMillis, bIdx);
            int inEdge = fwdTree.incEdge[fIdx];
            int outEdge = bwdTree.incEdge[bIdx];
            long turnMillis = (hasTurnCosts && EdgeIterator.Edge.isValid(inEdge) && EdgeIterator.Edge.isValid(outEdge))
                    ? weighting.calcTurnMillis(inEdge, meetNode, outEdge)
                    : 0L;
            long totalMillis = addMillis(addMillis(fMillis, bMillis), turnMillis);

            computed.increment();
            consumer.onResult(srcIdx, tgtIdx, w, dist, totalMillis);
        }
    }

    // ==================== FORWARD-BUCKETED MODE (wide-target: |S| < |T| && |T| > targetChunkSize) ====================

    private BlockStats computeForwardBucketed(LocationPhantom[] phantoms,
                                              int[] sources,
                                              int[] targets,
                                              ForkJoinPool pool,
                                              ResultConsumer consumer,
                                              BooleanSupplier cancelled) {
        LongAdder computed = new LongAdder();
        LongAdder fbInvalid = new LongAdder();
        LongAdder fbIdentical = new LongAdder();
        LongAdder fbSameEdge = new LongAdder();
        LongAdder fbNoPath = new LongAdder();

        int numSourceChunks = (sources.length + sourceChunkSize - 1) / sourceChunkSize;
        long totalBucketEntries = 0L;
        long maxBucketEntries = 0L;

        ThreadLocal<SearchWorkspace> tlWorkspace = ThreadLocal.withInitial(this::createWorkspace);

        for (int sStart = 0; sStart < sources.length; sStart += sourceChunkSize) {
            checkCancelled(cancelled);
            int sEnd = Math.min(sources.length, sStart + sourceChunkSize);
            int sLen = sEnd - sStart;

            // 1) Run forward upward CH search for each source in this chunk
            SearchTree[] fwdTrees = new SearchTree[sLen];
            if (pool != null && sLen >= 16) {
                final int baseS = sStart;
                pool.submit(() -> IntStream.range(0, sLen).parallel().forEach(si -> {
                    checkCancelled(cancelled);
                    SearchWorkspace ws = tlWorkspace.get();
                    fwdTrees[si] = runUpwardSearch(phantoms[sources[baseS + si]], false, ws);
                })).join();
            } else {
                SearchWorkspace ws = tlWorkspace.get();
                for (int si = 0; si < sLen; si++) {
                    checkCancelled(cancelled);
                    fwdTrees[si] = runUpwardSearch(phantoms[sources[sStart + si]], false, ws);
                }
            }

            // 2) Build node-indexed CSR forward buckets grouped by fwdIncEdge
            BucketTable fwdBuckets = BucketTable.build(fwdTrees);
            totalBucketEntries += fwdBuckets.totalEntries;
            if (fwdBuckets.totalEntries > maxBucketEntries) {
                maxBucketEntries = fwdBuckets.totalEntries;
            }

            if (log.isDebugEnabled()) {
                log.debug("[M2M] fwd-bucket chunk [{}, {}) of {} sources | targets={} | buckets={} entries={}",
                        sStart, sEnd, sources.length, targets.length,
                        fwdBuckets.bucketCount, fwdBuckets.totalEntries);
            }

            // 3) Stream targets in chunks of targetChunkSize; buffer chunk results so consumer
            //    is always invoked single-writer-per-source-row.
            for (int tStart = 0; tStart < targets.length; tStart += targetChunkSize) {
                checkCancelled(cancelled);
                int tEnd = Math.min(targets.length, tStart + targetChunkSize);
                int tLen = tEnd - tStart;
                final int baseS = sStart;
                final int baseT = tStart;

                double[][] chunkWeight = new double[sLen][tLen];
                double[][] chunkDist = new double[sLen][tLen];
                long[][] chunkMillis = new long[sLen][tLen];
                FallbackReason[][] chunkFallback = new FallbackReason[sLen][tLen];

                if (pool != null && tLen >= 16) {
                    pool.submit(() -> IntStream.range(0, tLen).parallel().forEach(ti -> {
                        checkCancelled(cancelled);
                        SearchWorkspace ws = tlWorkspace.get();
                        processOneTargetAgainstFwdBuckets(
                                phantoms, sources, baseS, sLen, targets[baseT + ti], ti,
                                fwdTrees, fwdBuckets, ws,
                                chunkWeight, chunkDist, chunkMillis, chunkFallback);
                    })).join();
                } else {
                    SearchWorkspace ws = tlWorkspace.get();
                    for (int ti = 0; ti < tLen; ti++) {
                        checkCancelled(cancelled);
                        processOneTargetAgainstFwdBuckets(
                                phantoms, sources, baseS, sLen, targets[baseT + ti], ti,
                                fwdTrees, fwdBuckets, ws,
                                chunkWeight, chunkDist, chunkMillis, chunkFallback);
                    }
                }

                // Emit per source row (single writer per row; parallel across rows if sLen >= 8)
                if (pool != null && sLen >= 8) {
                    pool.submit(() -> IntStream.range(0, sLen).parallel().forEach(si ->
                            emitChunkRow(sources[baseS + si], targets, baseT, tLen,
                                    chunkWeight[si], chunkDist[si], chunkMillis[si], chunkFallback[si],
                                    consumer, cancelled, computed, fbInvalid, fbIdentical, fbSameEdge, fbNoPath)
                    )).join();
                } else {
                    for (int si = 0; si < sLen; si++) {
                        emitChunkRow(sources[baseS + si], targets, baseT, tLen,
                                chunkWeight[si], chunkDist[si], chunkMillis[si], chunkFallback[si],
                                consumer, cancelled, computed, fbInvalid, fbIdentical, fbSameEdge, fbNoPath);
                    }
                }
            }
        }

        return new BlockStats(
                computed.sum(),
                fbInvalid.sum(),
                fbIdentical.sum(),
                fbSameEdge.sum(),
                fbNoPath.sum(),
                numSourceChunks,
                totalBucketEntries,
                maxBucketEntries
        );
    }

    private void processOneTargetAgainstFwdBuckets(LocationPhantom[] phantoms,
                                                   int[] sources,
                                                   int sStart,
                                                   int sLen,
                                                   int tgtIdx,
                                                   int ti,
                                                   SearchTree[] fwdTrees,
                                                   BucketTable fwdBuckets,
                                                   SearchWorkspace ws,
                                                   double[][] chunkWeight,
                                                   double[][] chunkDist,
                                                   long[][] chunkMillis,
                                                   FallbackReason[][] chunkFallback) {
        LocationPhantom tgtPhantom = phantoms[tgtIdx];
        if (!tgtPhantom.isValid()) {
            for (int si = 0; si < sLen; si++) {
                if (sources[sStart + si] == tgtIdx) continue;
                chunkFallback[si][ti] = FallbackReason.INVALID_SNAP;
            }
            return;
        }

        SearchTree bwdTree = runUpwardSearch(tgtPhantom, true, ws);
        ws.ensureJoinCapacity(sLen);
        double[] bestW = ws.joinBestWeight;
        int[] bestFwd = ws.joinBestFwdState;
        int[] bestBwd = ws.joinBestBwdState;
        int[] bestNode = ws.joinBestMeetNode;
        Arrays.fill(bestW, 0, sLen, Double.POSITIVE_INFINITY);

        int[] bwdNodes = bwdTree.node;
        int[] bwdEdges = bwdTree.incEdge;
        double[] bwdWeights = bwdTree.weight;
        int bSize = bwdTree.size;

        IntIntHashMap nodeToBucket = fwdBuckets.nodeToBucket;
        int[] fOffsets = fwdBuckets.bucketOffsets;
        int[] fOwners = fwdBuckets.entryOwner;
        int[] fStates = fwdBuckets.entryState;
        int[] fEdges = fwdBuckets.entryEdge;
        double[] fWeights = fwdBuckets.entryWeight;

        for (int b = 0; b < bSize; b++) {
            int v = bwdNodes[b];
            int bucketId = nodeToBucket.getOrDefault(v, -1);
            if (bucketId < 0) continue;

            int bEdge = bwdEdges[b];
            double bWeight = bwdWeights[b];
            int k = fOffsets[bucketId];
            int end = fOffsets[bucketId + 1];

            while (k < end) {
                int fEdge = fEdges[k];
                int runEnd = k + 1;
                while (runEnd < end && fEdges[runEnd] == fEdge) {
                    runEnd++;
                }

                double turnW = (!hasTurnCosts || fEdge == NO_EDGE || bEdge == NO_EDGE)
                        ? 0.0
                        : chGraph.getTurnWeight(fEdge, v, bEdge);

                if (Double.isFinite(turnW)) {
                    for (int idx = k; idx < runEnd; idx++) {
                        double cand = (fWeights[idx] + turnW) + bWeight;
                        int si = fOwners[idx];
                        if (cand < bestW[si]) {
                            bestW[si] = cand;
                            bestFwd[si] = fStates[idx];
                            bestBwd[si] = b;
                            bestNode[si] = v;
                        }
                    }
                }
                k = runEnd;
            }
        }

        for (int si = 0; si < sLen; si++) {
            int srcIdx = sources[sStart + si];
            if (srcIdx == tgtIdx) continue;

            FallbackReason fb = phantoms[srcIdx].fallbackReasonWith(tgtPhantom);
            if (fb != null) {
                chunkFallback[si][ti] = fb;
                continue;
            }

            double w = bestW[si];
            if (!Double.isFinite(w)) {
                chunkFallback[si][ti] = FallbackReason.NO_PATH_FOUND;
                continue;
            }

            int fIdx = bestFwd[si];
            int bIdx = bestBwd[si];
            int meetNode = bestNode[si];
            SearchTree fwdTree = fwdTrees[si];

            ensureUnpacked(fwdTree, fIdx, false, ws);
            ensureUnpacked(bwdTree, bIdx, true, ws);

            double dist = (double) DOUBLE_ARRAY_VH.getOpaque(fwdTree.cumDist, fIdx)
                    + (double) DOUBLE_ARRAY_VH.getOpaque(bwdTree.cumDist, bIdx);
            long fMillis = (long) LONG_ARRAY_VH.getAcquire(fwdTree.cumMillis, fIdx);
            long bMillis = (long) LONG_ARRAY_VH.getAcquire(bwdTree.cumMillis, bIdx);
            int inEdge = fwdTree.incEdge[fIdx];
            int outEdge = bwdTree.incEdge[bIdx];
            long turnMillis = (hasTurnCosts && EdgeIterator.Edge.isValid(inEdge) && EdgeIterator.Edge.isValid(outEdge))
                    ? weighting.calcTurnMillis(inEdge, meetNode, outEdge)
                    : 0L;
            long totalMillis = addMillis(addMillis(fMillis, bMillis), turnMillis);

            chunkWeight[si][ti] = w;
            chunkDist[si][ti] = dist;
            chunkMillis[si][ti] = totalMillis;
        }
    }

    private void emitChunkRow(int srcIdx,
                              int[] targets,
                              int tStart,
                              int tLen,
                              double[] weights,
                              double[] dists,
                              long[] millis,
                              FallbackReason[] fallbacks,
                              ResultConsumer consumer,
                              BooleanSupplier cancelled,
                              LongAdder computed,
                              LongAdder fbInvalid,
                              LongAdder fbIdentical,
                              LongAdder fbSameEdge,
                              LongAdder fbNoPath) {
        for (int ti = 0; ti < tLen; ti++) {
            int tgtIdx = targets[tStart + ti];
            if (srcIdx == tgtIdx) continue;
            FallbackReason fb = fallbacks[ti];
            if (fb != null) {
                checkCancelled(cancelled);
                incrementFallback(fb, fbInvalid, fbIdentical, fbSameEdge, fbNoPath);
                consumer.onFallback(srcIdx, tgtIdx, fb);
            } else {
                computed.increment();
                consumer.onResult(srcIdx, tgtIdx, weights[ti], dists[ti], millis[ti]);
            }
        }
    }

    // ==================== UPWARD EDGE-BASED CH SEARCH ====================

    /**
     * Runs one full upward edge-based CH Dijkstra search to exhaustion from the phantom states.
     * Mirrors {@code AbstractBidirCHAlgo} + {@code AbstractBidirectionEdgeCHNoSOD}:
     * - Tower root (incEdge == NO_EDGE) relaxes ALL incident CH edges on step 1 (matching postInitFrom/To).
     * - Every non-tower phantom state and every subsequent state relaxes only upward edges
     *   ({@code chGraph.getLevel(base) <= chGraph.getLevel(adj)}).
     * - Turn weights use {@code chGraph.getTurnWeight} with original edge IDs.
     * - State deduplication key matches {@code TraversalMode.EDGE_BASED.createTraversalId}.
     */
    SearchTree runUpwardSearch(LocationPhantom phantom, boolean reverse, SearchWorkspace ws) {
        if (phantom == null || !phantom.isValid()) {
            return SearchTree.EMPTY;
        }
        LocationPhantom.PhantomState[] initStates = reverse ? phantom.backwardStates() : phantom.forwardStates();
        if (initStates.length == 0) {
            return SearchTree.EMPTY;
        }

        ws.resetSearch();
        RoutingCHEdgeExplorer explorer = reverse ? ws.inExplorer : ws.outExplorer;

        // Seed phantom states into pool & min-heap
        for (LocationPhantom.PhantomState ps : initStates) {
            byte flags = (byte) (FLAG_PHANTOM_ROOT | (ps.isTowerRoot() ? FLAG_TOWER_ROOT : 0));
            int poolIdx = ws.addPoolState(ps.node(), NO_EDGE, ps.origEdge(), -1, -1, ps.weight(),
                    ps.distance(), ps.millis(), flags);
            ws.heapPush(poolIdx, ps.weight());
        }

        while (ws.heapSize > 0) {
            int poolIdx = ws.heapPop();
            byte flags = ws.pFlags[poolIdx];
            boolean isPhantomRoot = (flags & FLAG_PHANTOM_ROOT) != 0;

            if (!isPhantomRoot) {
                int travId = ws.pTraversalId[poolIdx];
                if (ws.bestPoolByTraversalId.getOrDefault(travId, -1) != poolIdx) {
                    continue; // Stale entry superseded by a strictly cheaper path
                }
            }

            int settledIdx = ws.recordSettled(poolIdx);
            int currNode = ws.pNode[poolIdx];
            int currIncEdge = ws.pIncEdge[poolIdx];
            double currWeight = ws.pWeight[poolIdx];
            boolean checkLevel = (flags & FLAG_TOWER_ROOT) == 0;
            int baseLevel = checkLevel ? chGraph.getLevel(currNode) : -1;

            RoutingCHEdgeIterator iter = explorer.setBaseNode(currNode);
            while (iter.next()) {
                int adjNode = iter.getAdjNode();
                if (checkLevel && baseLevel > chGraph.getLevel(adjNode)) {
                    continue;
                }

                double edgeWeight = iter.getWeight(reverse);
                if (Double.isInfinite(edgeWeight)) {
                    continue;
                }

                int turnOrigEdge = GHUtility.getEdgeFromEdgeKey(
                        reverse ? iter.getOrigEdgeKeyLast() : iter.getOrigEdgeKeyFirst());
                double turnWeight = (!hasTurnCosts || currIncEdge == NO_EDGE)
                        ? 0.0
                        : (reverse
                            ? chGraph.getTurnWeight(turnOrigEdge, currNode, currIncEdge)
                            : chGraph.getTurnWeight(currIncEdge, currNode, turnOrigEdge));
                if (Double.isInfinite(turnWeight)) {
                    continue;
                }

                double newWeight = (edgeWeight + turnWeight) + currWeight;
                if (Double.isInfinite(newWeight)) {
                    continue;
                }

                int nextEdgeKey = reverse ? iter.getOrigEdgeKeyFirst() : iter.getOrigEdgeKeyLast();
                int nextOrigEdge = GHUtility.getEdgeFromEdgeKey(nextEdgeKey);
                int traversalId = nextEdgeKey;
                if (reverse && !iter.isShortcut() && currNode != adjNode) {
                    traversalId = GHUtility.reverseEdgeKey(traversalId);
                }

                int existingPoolIdx = ws.bestPoolByTraversalId.getOrDefault(traversalId, -1);
                if (existingPoolIdx < 0 || newWeight < ws.pWeight[existingPoolIdx]) {
                    int newPoolIdx = ws.addPoolState(
                            adjNode, iter.getEdge(), nextOrigEdge, settledIdx, traversalId,
                            newWeight, Double.NaN, -1L, (byte) 0);
                    ws.bestPoolByTraversalId.put(traversalId, newPoolIdx);
                    ws.heapPush(newPoolIdx, newWeight);
                }
            }
        }

        return ws.buildSearchTree();
    }

    // ==================== LAZY LOCK-FREE SHORTCUT UNPACKING ====================

    private void ensureUnpacked(SearchTree tree, int stateIdx, boolean reverse, SearchWorkspace ws) {
        if ((long) LONG_ARRAY_VH.getAcquire(tree.cumMillis, stateIdx) >= 0L) {
            return;
        }

        int top = 0;
        int cur = stateIdx;
        while ((long) LONG_ARRAY_VH.getAcquire(tree.cumMillis, cur) < 0L) {
            if (top == ws.unpackStack.length) {
                ws.unpackStack = Arrays.copyOf(ws.unpackStack, ws.unpackStack.length * 2);
            }
            ws.unpackStack[top++] = cur;
            cur = tree.parent[cur];
            if (cur < 0) {
                throw new IllegalStateException("Root state missing initialized cumMillis at stateIdx=" + stateIdx);
            }
        }

        while (top > 0) {
            int idx = ws.unpackStack[--top];
            if ((long) LONG_ARRAY_VH.getAcquire(tree.cumMillis, idx) >= 0L) {
                continue;
            }
            int par = tree.parent[idx];
            long parMillis = (long) LONG_ARRAY_VH.getAcquire(tree.cumMillis, par);
            double parDist = (double) DOUBLE_ARRAY_VH.getOpaque(tree.cumDist, par);

            ws.unpackDist = 0.0;
            ws.unpackMillis = 0L;
            int prevOrNextEdge = tree.incEdge[par];
            if (reverse) {
                ws.unpacker.visitOriginalEdgesBwd(tree.chEdge[idx], tree.node[idx], true, prevOrNextEdge);
            } else {
                ws.unpacker.visitOriginalEdgesFwd(tree.chEdge[idx], tree.node[idx], true, prevOrNextEdge);
            }

            double totalDist = parDist + ws.unpackDist;
            long totalMillis = addMillis(parMillis, ws.unpackMillis);

            DOUBLE_ARRAY_VH.setOpaque(tree.cumDist, idx, totalDist);
            LONG_ARRAY_VH.setRelease(tree.cumMillis, idx, totalMillis);
        }
    }

    private static long addMillis(long a, long b) {
        if (a == Long.MAX_VALUE || b == Long.MAX_VALUE) {
            return Long.MAX_VALUE;
        }
        long sum = a + b;
        if (((a ^ sum) & (b ^ sum)) < 0) {
            return Long.MAX_VALUE;
        }
        return sum;
    }

    private static void incrementFallback(FallbackReason reason,
                                          LongAdder fbInvalid,
                                          LongAdder fbIdentical,
                                          LongAdder fbSameEdge,
                                          LongAdder fbNoPath) {
        switch (reason) {
            case INVALID_SNAP -> fbInvalid.increment();
            case IDENTICAL_SNAP -> fbIdentical.increment();
            case SAME_ORIGINAL_EDGE -> fbSameEdge.increment();
            case NO_PATH_FOUND -> fbNoPath.increment();
        }
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new JobCancelledException("Job cancelled during CH many-to-many matrix build");
        }
    }

    private SearchWorkspace createWorkspace() {
        return new SearchWorkspace(chGraph, weighting);
    }

    // ==================== INTERNAL DATA STRUCTURES ====================

    static final class SearchTree {
        static final SearchTree EMPTY = new SearchTree(
                0, new int[0], new int[0], new int[0], new int[0],
                new double[0], new double[0], new long[0]);

        final int size;
        final int[] node;
        final int[] chEdge;
        final int[] incEdge;
        final int[] parent;
        final double[] weight;
        final double[] cumDist;
        final long[] cumMillis;

        SearchTree(int size,
                   int[] node,
                   int[] chEdge,
                   int[] incEdge,
                   int[] parent,
                   double[] weight,
                   double[] cumDist,
                   long[] cumMillis) {
            this.size = size;
            this.node = node;
            this.chEdge = chEdge;
            this.incEdge = incEdge;
            this.parent = parent;
            this.weight = weight;
            this.cumDist = cumDist;
            this.cumMillis = cumMillis;
        }
    }

    /**
     * Compressed-sparse-row buckets keyed by real node ID, with entries inside each bucket
     * sorted by edge ID so turn-weight lookups are hoisted once per distinct edge ID.
     */
    static final class BucketTable {
        final IntIntHashMap nodeToBucket;
        final int bucketCount;
        final int totalEntries;
        final int[] bucketOffsets;
        final int[] entryOwner;
        final int[] entryState;
        final int[] entryEdge;
        final double[] entryWeight;

        private BucketTable(IntIntHashMap nodeToBucket,
                            int bucketCount,
                            int totalEntries,
                            int[] bucketOffsets,
                            int[] entryOwner,
                            int[] entryState,
                            int[] entryEdge,
                            double[] entryWeight) {
            this.nodeToBucket = nodeToBucket;
            this.bucketCount = bucketCount;
            this.totalEntries = totalEntries;
            this.bucketOffsets = bucketOffsets;
            this.entryOwner = entryOwner;
            this.entryState = entryState;
            this.entryEdge = entryEdge;
            this.entryWeight = entryWeight;
        }

        static BucketTable build(SearchTree[] trees) {
            int totalEntries = 0;
            for (SearchTree t : trees) {
                totalEntries += t.size;
            }
            if (totalEntries == 0) {
                return new BucketTable(new IntIntHashMap(0), 0, 0,
                        new int[]{0}, new int[0], new int[0], new int[0], new double[0]);
            }

            IntIntHashMap nodeToBucket = new IntIntHashMap(Math.min(totalEntries, 65_536));
            int[] counts = new int[Math.min(Math.max(16, totalEntries / 4), 65_536)];
            int bucketCount = 0;

            for (SearchTree tree : trees) {
                int[] nodes = tree.node;
                int size = tree.size;
                for (int i = 0; i < size; i++) {
                    int v = nodes[i];
                    int bId = nodeToBucket.getOrDefault(v, -1);
                    if (bId < 0) {
                        bId = bucketCount++;
                        nodeToBucket.put(v, bId);
                        if (bId == counts.length) {
                            counts = Arrays.copyOf(counts, counts.length * 2);
                        }
                    }
                    counts[bId]++;
                }
            }

            int[] offsets = new int[bucketCount + 1];
            for (int b = 0; b < bucketCount; b++) {
                offsets[b + 1] = offsets[b] + counts[b];
            }

            int[] cursor = Arrays.copyOf(offsets, bucketCount);
            int[] entryOwner = new int[totalEntries];
            int[] entryState = new int[totalEntries];
            int[] entryEdge = new int[totalEntries];
            double[] entryWeight = new double[totalEntries];

            for (int owner = 0; owner < trees.length; owner++) {
                SearchTree tree = trees[owner];
                int[] nodes = tree.node;
                int[] edges = tree.incEdge;
                double[] weights = tree.weight;
                int size = tree.size;
                for (int s = 0; s < size; s++) {
                    int bId = nodeToBucket.get(nodes[s]);
                    int pos = cursor[bId]++;
                    entryOwner[pos] = owner;
                    entryState[pos] = s;
                    entryEdge[pos] = edges[s];
                    entryWeight[pos] = weights[s];
                }
            }

            // Sort each bucket by entryEdge using 3-way quicksort (O(len) for typical node degree 2..6)
            for (int b = 0; b < bucketCount; b++) {
                int start = offsets[b];
                int end = offsets[b + 1];
                if (end - start > 1) {
                    sortBucketByEdge3Way(entryEdge, entryOwner, entryState, entryWeight, start, end - 1);
                }
            }

            return new BucketTable(nodeToBucket, bucketCount, totalEntries,
                    offsets, entryOwner, entryState, entryEdge, entryWeight);
        }

        private static void sortBucketByEdge3Way(int[] edges, int[] owners, int[] states, double[] weights,
                                                 int lo, int hi) {
            while (lo < hi) {
                if (hi - lo <= 16) {
                    insertionSort(edges, owners, states, weights, lo, hi);
                    return;
                }
                int mid = (lo + hi) >>> 1;
                int pivot = edges[mid];
                int lt = lo;
                int i = lo;
                int gt = hi;
                while (i <= gt) {
                    int e = edges[i];
                    if (e < pivot) {
                        swap(edges, owners, states, weights, lt, i);
                        lt++;
                        i++;
                    } else if (e > pivot) {
                        swap(edges, owners, states, weights, i, gt);
                        gt--;
                    } else {
                        i++;
                    }
                }
                // Recurse on smaller partition, tail-loop on larger partition to bound stack depth O(log n)
                if (lt - lo < hi - gt) {
                    sortBucketByEdge3Way(edges, owners, states, weights, lo, lt - 1);
                    lo = gt + 1;
                } else {
                    sortBucketByEdge3Way(edges, owners, states, weights, gt + 1, hi);
                    hi = lt - 1;
                }
            }
        }

        private static void insertionSort(int[] edges, int[] owners, int[] states, double[] weights,
                                          int lo, int hi) {
            for (int i = lo + 1; i <= hi; i++) {
                int e = edges[i];
                int o = owners[i];
                int s = states[i];
                double w = weights[i];
                int j = i - 1;
                while (j >= lo && edges[j] > e) {
                    edges[j + 1] = edges[j];
                    owners[j + 1] = owners[j];
                    states[j + 1] = states[j];
                    weights[j + 1] = weights[j];
                    j--;
                }
                edges[j + 1] = e;
                owners[j + 1] = o;
                states[j + 1] = s;
                weights[j + 1] = w;
            }
        }

        private static void swap(int[] edges, int[] owners, int[] states, double[] weights, int a, int b) {
            if (a == b) return;
            int te = edges[a]; edges[a] = edges[b]; edges[b] = te;
            int to = owners[a]; owners[a] = owners[b]; owners[b] = to;
            int ts = states[a]; states[a] = states[b]; states[b] = ts;
            double tw = weights[a]; weights[a] = weights[b]; weights[b] = tw;
        }
    }

    /**
     * Reusable per-thread scratch space for upward Dijkstra, bucket joins, and shortcut unpacking.
     */
    static final class SearchWorkspace {
        private static final int INIT_POOL = 2048;
        private static final int INIT_HEAP = 2048;

        final RoutingCHEdgeExplorer outExplorer;
        final RoutingCHEdgeExplorer inExplorer;
        final ShortcutUnpacker unpacker;

        // Unpacking accumulator (single-threaded per workspace)
        double unpackDist;
        long unpackMillis;
        int[] unpackStack = new int[64];

        // Dijkstra state pool
        int[] pNode = new int[INIT_POOL];
        int[] pChEdge = new int[INIT_POOL];
        int[] pIncEdge = new int[INIT_POOL];
        int[] pParentSettled = new int[INIT_POOL];
        int[] pTraversalId = new int[INIT_POOL];
        double[] pWeight = new double[INIT_POOL];
        double[] pInitDist = new double[INIT_POOL];
        long[] pInitMillis = new long[INIT_POOL];
        byte[] pFlags = new byte[INIT_POOL];
        int poolCount;

        // Settled pool indices in settlement order
        int[] settledPoolIdx = new int[INIT_POOL];
        int settledCount;

        // Map traversalId -> best pool index
        final IntIntHashMap bestPoolByTraversalId = new IntIntHashMap(INIT_POOL);

        // Binary min-heap
        int[] heapPoolIdx = new int[INIT_HEAP];
        double[] heapWeight = new double[INIT_HEAP];
        int heapSize;

        // Join buffers
        double[] joinBestWeight = new double[0];
        int[] joinBestFwdState = new int[0];
        int[] joinBestBwdState = new int[0];
        int[] joinBestMeetNode = new int[0];

        SearchWorkspace(RoutingCHGraph chGraph, Weighting weighting) {
            this.outExplorer = chGraph.createOutEdgeExplorer();
            this.inExplorer = chGraph.createInEdgeExplorer();
            this.unpacker = new ShortcutUnpacker(chGraph, (edge, reverse, prevOrNextEdgeId) -> {
                unpackDist += edge.getDistance();
                long m = GHUtility.calcMillisWithTurnMillis(weighting, edge, reverse, prevOrNextEdgeId);
                unpackMillis = addMillis(unpackMillis, m);
            }, true);
        }

        void resetSearch() {
            poolCount = 0;
            settledCount = 0;
            heapSize = 0;
            bestPoolByTraversalId.clear();
        }

        void ensureJoinCapacity(int size) {
            if (joinBestWeight.length < size) {
                joinBestWeight = new double[size];
                joinBestFwdState = new int[size];
                joinBestBwdState = new int[size];
                joinBestMeetNode = new int[size];
            }
        }

        int addPoolState(int node,
                         int chEdge,
                         int incEdge,
                         int parentSettled,
                         int traversalId,
                         double weight,
                         double initDist,
                         long initMillis,
                         byte flags) {
            int idx = poolCount++;
            if (idx == pNode.length) {
                int newCap = pNode.length * 2;
                pNode = Arrays.copyOf(pNode, newCap);
                pChEdge = Arrays.copyOf(pChEdge, newCap);
                pIncEdge = Arrays.copyOf(pIncEdge, newCap);
                pParentSettled = Arrays.copyOf(pParentSettled, newCap);
                pTraversalId = Arrays.copyOf(pTraversalId, newCap);
                pWeight = Arrays.copyOf(pWeight, newCap);
                pInitDist = Arrays.copyOf(pInitDist, newCap);
                pInitMillis = Arrays.copyOf(pInitMillis, newCap);
                pFlags = Arrays.copyOf(pFlags, newCap);
            }
            pNode[idx] = node;
            pChEdge[idx] = chEdge;
            pIncEdge[idx] = incEdge;
            pParentSettled[idx] = parentSettled;
            pTraversalId[idx] = traversalId;
            pWeight[idx] = weight;
            pInitDist[idx] = initDist;
            pInitMillis[idx] = initMillis;
            pFlags[idx] = flags;
            return idx;
        }

        int recordSettled(int poolIdx) {
            int sIdx = settledCount++;
            if (sIdx == settledPoolIdx.length) {
                settledPoolIdx = Arrays.copyOf(settledPoolIdx, settledPoolIdx.length * 2);
            }
            settledPoolIdx[sIdx] = poolIdx;
            return sIdx;
        }

        void heapPush(int poolIdx, double weight) {
            int i = heapSize++;
            if (i == heapPoolIdx.length) {
                int newCap = heapPoolIdx.length * 2;
                heapPoolIdx = Arrays.copyOf(heapPoolIdx, newCap);
                heapWeight = Arrays.copyOf(heapWeight, newCap);
            }
            while (i > 0) {
                int parent = (i - 1) >>> 1;
                if (weight >= heapWeight[parent]) {
                    break;
                }
                heapPoolIdx[i] = heapPoolIdx[parent];
                heapWeight[i] = heapWeight[parent];
                i = parent;
            }
            heapPoolIdx[i] = poolIdx;
            heapWeight[i] = weight;
        }

        int heapPop() {
            int result = heapPoolIdx[0];
            int n = --heapSize;
            if (n > 0) {
                int movedIdx = heapPoolIdx[n];
                double movedWeight = heapWeight[n];
                int i = 0;
                int half = n >>> 1;
                while (i < half) {
                    int child = (i << 1) + 1;
                    int right = child + 1;
                    if (right < n && heapWeight[right] < heapWeight[child]) {
                        child = right;
                    }
                    if (movedWeight <= heapWeight[child]) {
                        break;
                    }
                    heapPoolIdx[i] = heapPoolIdx[child];
                    heapWeight[i] = heapWeight[child];
                    i = child;
                }
                heapPoolIdx[i] = movedIdx;
                heapWeight[i] = movedWeight;
            }
            return result;
        }

        SearchTree buildSearchTree() {
            int n = settledCount;
            if (n == 0) {
                return SearchTree.EMPTY;
            }
            int[] node = new int[n];
            int[] chEdge = new int[n];
            int[] incEdge = new int[n];
            int[] parent = new int[n];
            double[] weight = new double[n];
            double[] cumDist = new double[n];
            long[] cumMillis = new long[n];

            for (int s = 0; s < n; s++) {
                int p = settledPoolIdx[s];
                node[s] = pNode[p];
                chEdge[s] = pChEdge[p];
                incEdge[s] = pIncEdge[p];
                parent[s] = pParentSettled[p];
                weight[s] = pWeight[p];
                cumDist[s] = pInitDist[p];
                cumMillis[s] = pInitMillis[p];
            }
            return new SearchTree(n, node, chEdge, incEdge, parent, weight, cumDist, cumMillis);
        }
    }
}
