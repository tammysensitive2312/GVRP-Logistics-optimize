package org.truong.gvrp_engine_api.experiment;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.graphhopper.GraphHopper;
import com.graphhopper.util.Constants;
import org.truong.gvrp_engine_api.distance_matrix.DistanceMatrixEntry;
import org.truong.gvrp_engine_api.distance_matrix.Impl.GraphHoperDistanceProvider;
import org.truong.gvrp_engine_api.distance_matrix.OptCoordinates;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

/**
 * CLI tool that computes road-network distance (m) and travel-time (s) matrices from a
 * coordinate-bearing points JSON file using the production {@link GraphHoperDistanceProvider}
 * setup (profile {@code car}, Contraction Hierarchies, load-only) and writes a coordinate-free
 * instance JSON file.
 *
 * <p>Privacy rule (AGENTS.md §15): coordinates are NEVER logged, printed, stored in output files,
 * or included in exception messages.
 */
public final class RoadMatrixBuilder {

    private static final Set<String> COORD_KEYS_LOWER = Set.of(
            "lat", "lon", "lng", "latitude", "longitude"
    );

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private RoadMatrixBuilder() {
    }

    public static void main(String[] args) throws Exception {
        CliConfig cfg = parseArgs(args);
        run(cfg);
    }

    static void run(CliConfig cfg) throws Exception {
        if (!Files.isDirectory(cfg.graphLocation)
                || !Files.exists(cfg.graphLocation.resolve("properties"))
                || !Files.exists(cfg.graphLocation.resolve("edges"))) {
            throw new IllegalStateException(
                    "Pre-built GraphHopper graph missing (load-only, refusing to import): "
                            + cfg.graphLocation);
        }
        if (!Files.isRegularFile(cfg.osmFile)) {
            throw new IllegalStateException("OSM file not found: " + cfg.osmFile);
        }

        Map<String, Object> inputRoot = MAPPER.readValue(
                Files.readString(cfg.pointsFile, StandardCharsets.UTF_8),
                MAP_TYPE);

        Object rawNodesObj = inputRoot.get("nodes");
        if (!(rawNodesObj instanceof List<?> rawNodes) || rawNodes.isEmpty()) {
            throw new IllegalArgumentException("Input JSON must contain a non-empty 'nodes' list");
        }

        int n = rawNodes.size();
        List<OptCoordinates> coords = new ArrayList<>(n);
        List<Map<String, Object>> strippedNodes = new ArrayList<>(n);

        for (int i = 0; i < n; i++) {
            Object item = rawNodes.get(i);
            if (!(item instanceof Map<?, ?> rawNode)) {
                throw new IllegalArgumentException("Node entry at index " + i + " must be a JSON object");
            }

            Double lat = readFiniteDouble(rawNode.get("lat"));
            Double lon = readFiniteDouble(rawNode.get("lon"));
            if (lat == null || lon == null
                    || lat < -90.0 || lat > 90.0
                    || lon < -180.0 || lon > 180.0) {
                throw new IllegalArgumentException("Invalid or missing coordinates at node index " + i);
            }

            coords.add(new OptCoordinates(BigDecimal.valueOf(lat), BigDecimal.valueOf(lon)));

            Map<String, Object> cleanNode = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : rawNode.entrySet()) {
                String key = String.valueOf(entry.getKey());
                if (!COORD_KEYS_LOWER.contains(key.toLowerCase(Locale.ROOT))) {
                    cleanNode.put(key, entry.getValue());
                }
            }
            strippedNodes.add(cleanNode);
        }

        long loadStartNs = System.nanoTime();
        GraphHoperDistanceProvider provider = createLoadedProvider(cfg.osmFile, cfg.graphLocation);
        double loadSeconds = (System.nanoTime() - loadStartNs) / 1_000_000_000.0;

        try {
            GraphHopper hopper = provider.getGraphHopper();
            if (hopper == null) {
                throw new IllegalStateException("GraphHopper failed to load from " + cfg.graphLocation);
            }

            long matrixStartNs = System.nanoTime();
            double[][] distanceM = new double[n][n];
            double[][] timeS = new double[n][n];
            AtomicReference<IllegalStateException> failure = new AtomicReference<>();

            IntStream.range(0, n).parallel().forEach(i -> {
                if (failure.get() != null) {
                    return;
                }
                for (int j = 0; j < n; j++) {
                    if (failure.get() != null) {
                        return;
                    }
                    if (i == j) {
                        distanceM[i][j] = 0.0;
                        timeS[i][j] = 0.0;
                        continue;
                    }
                    try {
                        DistanceMatrixEntry entry = provider.fetch(coords.get(i), coords.get(j));
                        double d = entry.distanceMeters();
                        double t = entry.timeSeconds();
                        if (!Double.isFinite(d) || d < 0.0 || !Double.isFinite(t) || t < 0.0) {
                            failure.compareAndSet(null, new IllegalStateException(
                                    "Unroutable pair (" + i + " -> " + j + ")"));
                            return;
                        }
                        distanceM[i][j] = d;
                        timeS[i][j] = t;
                    } catch (RuntimeException ex) {
                        // Never rethrow or log GraphHopper's message: it embeds coordinates.
                        failure.compareAndSet(null, new IllegalStateException(
                                "Unroutable pair (" + i + " -> " + j + ")"));
                        return;
                    }
                }
            });

            if (failure.get() != null) {
                throw failure.get();
            }
            double matrixSeconds = (System.nanoTime() - matrixStartNs) / 1_000_000_000.0;

            Map<String, Object> provenance = buildProvenance(cfg.graphLocation, hopper);

            Map<String, Object> outputRoot = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : inputRoot.entrySet()) {
                if ("nodes".equals(entry.getKey())) {
                    outputRoot.put("nodes", strippedNodes);
                } else {
                    outputRoot.put(entry.getKey(), entry.getValue());
                }
            }
            outputRoot.put("distance_m", distanceM);
            outputRoot.put("time_s", timeS);
            outputRoot.put("matrix_provenance", provenance);

            Path outParent = cfg.outFile.toAbsolutePath().getParent();
            if (outParent != null) {
                Files.createDirectories(outParent);
            }
            Files.writeString(
                    cfg.outFile,
                    MAPPER.writeValueAsString(outputRoot) + "\n",
                    StandardCharsets.UTF_8);

            printPrivacySafeSummary(inputRoot.get("instance_id"), n, distanceM, timeS,
                    loadSeconds, matrixSeconds, cfg.outFile);
        } finally {
            provider.cleanup();
        }
    }

    private static GraphHoperDistanceProvider createLoadedProvider(Path osmFile, Path graphLocation) {
        GraphHoperDistanceProvider provider = new GraphHoperDistanceProvider();
        injectStringField(provider, "osmFilePath", osmFile.toString());
        injectStringField(provider, "graphLocation", graphLocation.toString());
        provider.init();
        return provider;
    }

    private static void injectStringField(Object target, String fieldName, String value) {
        try {
            Field field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to configure field '" + fieldName + "'", e);
        }
    }

    private static Map<String, Object> buildProvenance(Path graphLocation, GraphHopper hopper) throws IOException {
        Properties props = new Properties();
        Path propsTxt = graphLocation.resolve("properties.txt");
        if (Files.isRegularFile(propsTxt)) {
            try (InputStream in = Files.newInputStream(propsTxt)) {
                props.load(in);
            }
        }

        String ghVersion = Constants.VERSION != null && !Constants.VERSION.isBlank()
                ? Constants.VERSION
                : "11.0";
        boolean chEnabled = hopper.getCHPreparationHandler().isEnabled()
                && !hopper.getCHPreparationHandler().getCHProfiles().isEmpty();

        Map<String, Object> prov = new LinkedHashMap<>();
        prov.put("graphhopper_version", ghVersion);
        prov.put("profile", "car");
        prov.put("graph_properties_date", props.getProperty("datareader.import.date", "unknown"));
        prov.put("osm_data_date", props.getProperty("datareader.data.date", "unknown"));
        prov.put("ch_prepare_date", props.getProperty("prepare.ch.date.car", "unknown"));
        prov.put("ch_enabled", chEnabled);
        prov.put("time_convention", "Duration.ofMillis(path.getTime()).getSeconds()");
        prov.put("built_at", Instant.now().toString());
        return prov;
    }

    private static void printPrivacySafeSummary(
            Object instanceId,
            int n,
            double[][] distanceM,
            double[][] timeS,
            double loadSeconds,
            double matrixSeconds,
            Path outFile) {
        int offDiagCount = n * (n - 1);
        double minD = Double.POSITIVE_INFINITY;
        double maxD = 0.0;
        double sumD = 0.0;
        double minT = Double.POSITIVE_INFINITY;
        double maxT = 0.0;
        double sumT = 0.0;

        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                if (i == j) {
                    continue;
                }
                double d = distanceM[i][j];
                double t = timeS[i][j];
                if (d < minD) minD = d;
                if (d > maxD) maxD = d;
                sumD += d;
                if (t < minT) minT = t;
                if (t > maxT) maxT = t;
                sumT += t;
            }
        }
        if (offDiagCount == 0) {
            minD = 0.0;
            minT = 0.0;
        }
        double meanD = offDiagCount > 0 ? sumD / offDiagCount : 0.0;
        double meanT = offDiagCount > 0 ? sumT / offDiagCount : 0.0;

        System.out.printf(
                Locale.ROOT,
                "RoadMatrixBuilder done: instance=%s nodes=%d off_diag=%d "
                        + "distance_m=[%.1f, %.1f] mean=%.1f time_s=[%.0f, %.0f] mean=%.1f "
                        + "load_s=%.3f matrix_s=%.3f out=%s%n",
                String.valueOf(instanceId),
                n,
                offDiagCount,
                minD,
                maxD,
                meanD,
                minT,
                maxT,
                meanT,
                loadSeconds,
                matrixSeconds,
                outFile);
    }

    private static Double readFiniteDouble(Object raw) {
        if (!(raw instanceof Number num)) {
            return null;
        }
        double v = num.doubleValue();
        return Double.isFinite(v) ? v : null;
    }

    static CliConfig parseArgs(String[] args) {
        Path pointsFile = null;
        Path outFile = null;
        Path graphLocation = null;
        Path osmFile = null;

        for (int i = 0; i < args.length; i++) {
            String flag = args[i];
            switch (flag) {
                case "--help", "-h" -> {
                    printUsage();
                    System.exit(0);
                }
                case "--points" -> pointsFile = Path.of(requireArg(args, ++i, flag));
                case "--out" -> outFile = Path.of(requireArg(args, ++i, flag));
                case "--graph-location" -> graphLocation = Path.of(requireArg(args, ++i, flag));
                case "--osm" -> osmFile = Path.of(requireArg(args, ++i, flag));
                default -> throw new IllegalArgumentException("Unknown argument: " + flag);
            }
        }

        if (pointsFile == null || outFile == null || graphLocation == null || osmFile == null) {
            throw new IllegalArgumentException(
                    "All flags are required: --points, --out, --graph-location, --osm");
        }
        return new CliConfig(pointsFile, outFile, graphLocation, osmFile);
    }

    private static String requireArg(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[idx];
    }

    private static void printUsage() {
        System.out.println("Usage: RoadMatrixBuilder --points <in.json> --out <out.json> "
                + "--graph-location <dir> --osm <file>");
    }

    record CliConfig(Path pointsFile, Path outFile, Path graphLocation, Path osmFile) {
    }
}
