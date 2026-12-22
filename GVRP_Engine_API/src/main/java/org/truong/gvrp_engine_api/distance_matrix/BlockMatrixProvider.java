package org.truong.gvrp_engine_api.distance_matrix;

import java.util.List;
import java.util.concurrent.ForkJoinPool;
import java.util.function.BooleanSupplier;

/**
 * Computes a rectangular block ({@code sources × targets}) of a distance/time matrix.
 */
public interface BlockMatrixProvider {

    interface PairSink {
        void put(int i, int j, double distanceMeters, double timeSeconds);

        void failed(int i, int j, String reason);
    }

    record BlockResult(
            long computed,
            long failed,
            long fallbackInvalidSnap,
            long fallbackIdenticalSnap,
            long fallbackSameEdge,
            long fallbackNoPath,
            long chunks,
            long totalBucketEntries,
            long maxBucketEntriesPerChunk
    ) {
        public static final BlockResult EMPTY = new BlockResult(0, 0, 0, 0, 0, 0, 0, 0, 0);

        public BlockResult(long computed,
                           long failed,
                           long fallbackInvalidSnap,
                           long fallbackIdenticalSnap,
                           long fallbackSameEdge,
                           long fallbackNoPath) {
            this(computed, failed, fallbackInvalidSnap, fallbackIdenticalSnap, fallbackSameEdge, fallbackNoPath,
                    0, 0, 0);
        }

        public long totalFallbacks() {
            return fallbackInvalidSnap + fallbackIdenticalSnap + fallbackSameEdge + fallbackNoPath;
        }
    }

    /**
     * Whether the provider can compute blocks now (e.g. its routing graph is loaded). When it is not,
     * {@link DistanceMatrixService} falls back to the pairwise path, which is how the service behaved
     * before CH_MANY_TO_MANY became the default (SCALE-50K-001).
     */
    default boolean isReady() {
        return true;
    }

    /**
     * Optional per-matrix-build preparation (e.g., snapping all locations once across all blocks).
     * Implementations may return {@code null} if no shared preparation is needed.
     */
    default Object prepareContext(List<OptCoordinates> coords, ForkJoinPool pool, BooleanSupplier cancelled) {
        return null;
    }

    /**
     * Computes all off-diagonal pairs {@code (i, j)} with {@code i in sources, j in targets, i != j}.
     */
    BlockResult computeBlock(List<OptCoordinates> coords,
                             int[] sources,
                             int[] targets,
                             PairSink sink,
                             BooleanSupplier cancelled);

    /**
     * Overload accepting a prepared context from {@link #prepareContext} and an optional pool for
     * intra-block parallelism. Defaults to {@link #computeBlock(List, int[], int[], PairSink, BooleanSupplier)}.
     */
    default BlockResult computeBlock(Object preparedContext,
                                     List<OptCoordinates> coords,
                                     int[] sources,
                                     int[] targets,
                                     ForkJoinPool pool,
                                     PairSink sink,
                                     BooleanSupplier cancelled) {
        return computeBlock(coords, sources, targets, sink, cancelled);
    }
}
