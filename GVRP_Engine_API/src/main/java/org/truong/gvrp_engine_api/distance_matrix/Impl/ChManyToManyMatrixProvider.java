package org.truong.gvrp_engine_api.distance_matrix.Impl;

import com.graphhopper.GraphHopper;
import com.graphhopper.routing.ev.Subnetwork;
import com.graphhopper.routing.util.DefaultSnapFilter;
import com.graphhopper.routing.util.EdgeFilter;
import com.graphhopper.routing.weighting.Weighting;
import com.graphhopper.storage.BaseGraph;
import com.graphhopper.storage.RoutingCHGraph;
import com.graphhopper.storage.index.LocationIndex;
import com.graphhopper.util.EdgeExplorer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.truong.gvrp_engine_api.distance_matrix.BlockMatrixProvider;
import org.truong.gvrp_engine_api.distance_matrix.DistanceMatrixEntry;
import org.truong.gvrp_engine_api.distance_matrix.OptCoordinates;
import org.truong.gvrp_engine_api.distance_matrix.m2m.EdgeBasedChManyToMany;
import org.truong.gvrp_engine_api.distance_matrix.m2m.LocationPhantom;
import org.truong.gvrp_engine_api.job.JobCancelledException;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

/**
 * Spring {@link BlockMatrixProvider} backed by {@link EdgeBasedChManyToMany} on the
 * {@link GraphHopper} instance owned by {@link GraphHoperDistanceProvider}.
 *
 * <p>Does not load a second graph. Delegates fallback pairs (invalid snap, identical snap,
 * same original edge, no path found) to {@link GraphHoperDistanceProvider#fetch} so error
 * and SENTINEL semantics match the pairwise path exactly.
 */
@Slf4j
@Component
public class ChManyToManyMatrixProvider implements BlockMatrixProvider {

    private static final String PROFILE_NAME = "car";

    private final GraphHoperDistanceProvider distanceProvider;
    private final int targetChunkSize;
    private final int sourceChunkSize;

    private volatile EngineState cachedEngine;

    @Autowired
    public ChManyToManyMatrixProvider(
            GraphHoperDistanceProvider distanceProvider,
            @Value("${gvrp.matrix.m2m.target-chunk-size:" + EdgeBasedChManyToMany.DEFAULT_TARGET_CHUNK_SIZE + "}") int targetChunkSize,
            @Value("${gvrp.matrix.m2m.source-chunk-size:" + EdgeBasedChManyToMany.DEFAULT_SOURCE_CHUNK_SIZE + "}") int sourceChunkSize) {
        this.distanceProvider = distanceProvider;
        this.targetChunkSize = targetChunkSize;
        this.sourceChunkSize = sourceChunkSize;
    }

    public ChManyToManyMatrixProvider(GraphHoperDistanceProvider distanceProvider) {
        this(distanceProvider,
                EdgeBasedChManyToMany.DEFAULT_TARGET_CHUNK_SIZE,
                EdgeBasedChManyToMany.DEFAULT_SOURCE_CHUNK_SIZE);
    }

    private record EngineState(
            GraphHopper hopper,
            BaseGraph baseGraph,
            LocationIndex locationIndex,
            EdgeFilter snapFilter,
            Weighting weighting,
            EdgeBasedChManyToMany m2m
    ) {
    }

    private record PreparedPhantoms(EngineState engine, LocationPhantom[] phantoms) {
    }

    @Override
    public boolean isReady() {
        return distanceProvider.getGraphHopper() != null;
    }

    private EngineState getEngine() {
        GraphHopper hopper = distanceProvider.getGraphHopper();
        if (hopper == null) {
            throw new IllegalStateException("GraphHopper is not initialized");
        }
        EngineState state = cachedEngine;
        if (state != null && state.hopper == hopper) {
            return state;
        }
        synchronized (this) {
            state = cachedEngine;
            if (state != null && state.hopper == hopper) {
                return state;
            }
            RoutingCHGraph chGraph = hopper.getCHGraphs().get(PROFILE_NAME);
            if (chGraph == null) {
                throw new IllegalStateException("No CH graph loaded for profile '" + PROFILE_NAME + "'");
            }
            if (!chGraph.isEdgeBased()) {
                throw new IllegalStateException("CH graph for profile '" + PROFILE_NAME + "' is not edge-based");
            }
            BaseGraph baseGraph = hopper.getBaseGraph();
            Weighting weighting = chGraph.getWeighting();
            EdgeFilter snapFilter = new DefaultSnapFilter(
                    weighting,
                    hopper.getEncodingManager().getBooleanEncodedValue(Subnetwork.key(PROFILE_NAME)));
            EdgeBasedChManyToMany m2m = new EdgeBasedChManyToMany(
                    baseGraph, chGraph, weighting, targetChunkSize, sourceChunkSize);
            state = new EngineState(hopper, baseGraph, hopper.getLocationIndex(), snapFilter, weighting, m2m);
            cachedEngine = state;
            return state;
        }
    }

    @Override
    public Object prepareContext(List<OptCoordinates> coords, ForkJoinPool pool, BooleanSupplier cancelled) {
        BooleanSupplier cancelCheck = cancelled != null ? cancelled : () -> false;
        checkCancelled(cancelCheck);
        EngineState engine = getEngine();
        int n = coords.size();
        LocationPhantom[] phantoms = new LocationPhantom[n];

        if (pool != null && n >= 64) {
            ThreadLocal<EdgeExplorer> tlExplorer = ThreadLocal.withInitial(() -> engine.baseGraph.createEdgeExplorer());
            pool.submit(() -> IntStream.range(0, n).parallel().forEach(i -> {
                checkCancelled(cancelCheck);
                OptCoordinates c = coords.get(i);
                phantoms[i] = LocationPhantom.build(
                        engine.baseGraph, engine.locationIndex, engine.snapFilter, engine.weighting,
                        tlExplorer.get(), c.latDouble(), c.lonDouble());
            })).join();
        } else {
            EdgeExplorer explorer = engine.baseGraph.createEdgeExplorer();
            for (int i = 0; i < n; i++) {
                checkCancelled(cancelCheck);
                OptCoordinates c = coords.get(i);
                phantoms[i] = LocationPhantom.build(
                        engine.baseGraph, engine.locationIndex, engine.snapFilter, engine.weighting,
                        explorer, c.latDouble(), c.lonDouble());
            }
        }
        log.info("[Matrix/M2M] Prepared {} location phantoms | targetChunkSize={} sourceChunkSize={}",
                n, targetChunkSize, sourceChunkSize);
        return new PreparedPhantoms(engine, phantoms);
    }

    @Override
    public BlockResult computeBlock(List<OptCoordinates> coords,
                                    int[] sources,
                                    int[] targets,
                                    PairSink sink,
                                    BooleanSupplier cancelled) {
        return computeBlock(null, coords, sources, targets, null, sink, cancelled);
    }

    @Override
    public BlockResult computeBlock(Object preparedContext,
                                    List<OptCoordinates> coords,
                                    int[] sources,
                                    int[] targets,
                                    ForkJoinPool pool,
                                    PairSink sink,
                                    BooleanSupplier cancelled) {
        if (sources.length == 0 || targets.length == 0) {
            return BlockResult.EMPTY;
        }
        BooleanSupplier cancelCheck = cancelled != null ? cancelled : () -> false;
        checkCancelled(cancelCheck);

        EngineState engine;
        LocationPhantom[] phantoms;
        if (preparedContext instanceof PreparedPhantoms prepared) {
            engine = prepared.engine;
            phantoms = prepared.phantoms;
        } else {
            engine = getEngine();
            phantoms = buildPhantomsForIndices(engine, coords, sources, targets, cancelCheck);
        }

        LongAdder computed = new LongAdder();
        LongAdder failed = new LongAdder();

        EdgeBasedChManyToMany.BlockStats stats = engine.m2m.computeBlock(
                phantoms,
                sources,
                targets,
                pool,
                new EdgeBasedChManyToMany.ResultConsumer() {
                    @Override
                    public void onResult(int srcIdx, int tgtIdx, double weight, double distanceMeters, long timeMillis) {
                        // Match DistanceMatrixEntry: Duration.ofMillis(ms).getSeconds() (integer seconds, truncated)
                        double timeSeconds = Duration.ofMillis(timeMillis).getSeconds();
                        sink.put(srcIdx, tgtIdx, distanceMeters, timeSeconds);
                        computed.increment();
                    }

                    @Override
                    public void onFallback(int srcIdx, int tgtIdx, EdgeBasedChManyToMany.FallbackReason reason) {
                        checkCancelled(cancelCheck);
                        try {
                            DistanceMatrixEntry entry = distanceProvider.fetch(coords.get(srcIdx), coords.get(tgtIdx));
                            sink.put(srcIdx, tgtIdx, entry.distanceMeters(), entry.timeSeconds());
                            computed.increment();
                        } catch (JobCancelledException ex) {
                            throw ex;
                        } catch (Exception ex) {
                            sink.failed(srcIdx, tgtIdx, ex.getMessage());
                            failed.increment();
                        }
                    }
                },
                cancelCheck
        );

        if (stats.chunks() > 1 || sources.length >= targetChunkSize || targets.length >= targetChunkSize) {
            log.info("[Matrix/M2M] block {}x{} | chunks={} (cfg={}/{}) | bucketEntries={} (max/chunk={}) | fallbacks={} (invalid={}, identical={}, sameEdge={}, noPath={})",
                    sources.length, targets.length,
                    stats.chunks(), targetChunkSize, sourceChunkSize,
                    stats.totalBucketEntries(), stats.maxBucketEntriesPerChunk(),
                    stats.totalFallbacks(),
                    stats.fallbackInvalidSnap(), stats.fallbackIdenticalSnap(),
                    stats.fallbackSameEdge(), stats.fallbackNoPath());
        } else if (log.isDebugEnabled()) {
            log.debug("[Matrix/M2M] block {}x{} | chunks={} (cfg={}/{}) | bucketEntries={} (max/chunk={}) | fallbacks={} (invalid={}, identical={}, sameEdge={}, noPath={})",
                    sources.length, targets.length,
                    stats.chunks(), targetChunkSize, sourceChunkSize,
                    stats.totalBucketEntries(), stats.maxBucketEntriesPerChunk(),
                    stats.totalFallbacks(),
                    stats.fallbackInvalidSnap(), stats.fallbackIdenticalSnap(),
                    stats.fallbackSameEdge(), stats.fallbackNoPath());
        }

        return new BlockResult(
                computed.sum(),
                failed.sum(),
                stats.fallbackInvalidSnap(),
                stats.fallbackIdenticalSnap(),
                stats.fallbackSameEdge(),
                stats.fallbackNoPath(),
                stats.chunks(),
                stats.totalBucketEntries(),
                stats.maxBucketEntriesPerChunk()
        );
    }

    private LocationPhantom[] buildPhantomsForIndices(EngineState engine,
                                                      List<OptCoordinates> coords,
                                                      int[] sources,
                                                      int[] targets,
                                                      BooleanSupplier cancelled) {
        LocationPhantom[] phantoms = new LocationPhantom[coords.size()];
        EdgeExplorer explorer = engine.baseGraph.createEdgeExplorer();
        for (int idx : sources) {
            if (phantoms[idx] == null) {
                checkCancelled(cancelled);
                OptCoordinates c = coords.get(idx);
                phantoms[idx] = LocationPhantom.build(
                        engine.baseGraph, engine.locationIndex, engine.snapFilter, engine.weighting,
                        explorer, c.latDouble(), c.lonDouble());
            }
        }
        for (int idx : targets) {
            if (phantoms[idx] == null) {
                checkCancelled(cancelled);
                OptCoordinates c = coords.get(idx);
                phantoms[idx] = LocationPhantom.build(
                        engine.baseGraph, engine.locationIndex, engine.snapFilter, engine.weighting,
                        explorer, c.latDouble(), c.lonDouble());
            }
        }
        return phantoms;
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new JobCancelledException("Job cancelled during CH many-to-many matrix build");
        }
    }
}
