package org.truong.gvrp_engine_api.experiment;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RoadMatrixBuilderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final Set<String> FORBIDDEN_COORD_KEYS = Set.of(
            "lat", "lon", "lng", "latitude", "longitude"
    );

    private static final double[][] SYNTHETIC_LANDMARKS = new double[][]{
            {21.0285, 105.8542}, // depot
            {21.0368, 105.8342},
            {21.0245, 105.8412},
            {21.0136, 105.8500},
            {21.0450, 105.8600},
            {21.0055, 105.8200}
    };

    private static Path resolveGraphDir() {
        return Path.of(".cache", "routing-graph");
    }

    private static Path resolveOsmFile() {
        return Path.of(".data", "vietnam-251213.osm.pbf");
    }

    private static void assumeGraphPresent() {
        Path graphDir = resolveGraphDir();
        Path osmFile = resolveOsmFile();
        Assumptions.assumeTrue(
                Files.isDirectory(graphDir)
                        && Files.exists(graphDir.resolve("properties"))
                        && Files.exists(graphDir.resolve("edges"))
                        && Files.isRegularFile(osmFile),
                "Skipping RoadMatrixBuilderTest because cached GraphHopper graph or OSM file is absent");
    }

    @Test
    void buildsMatrixForSyntheticHanoiLandmarksAndStripsCoordinates(@TempDir Path tmpDir) throws Exception {
        assumeGraphPresent();

        Path graphDir = resolveGraphDir();
        Path osmFile = resolveOsmFile();
        FileTime propsBefore = Files.getLastModifiedTime(graphDir.resolve("properties"));

        Path pointsFile = tmpDir.resolve("synthetic_points.json");
        Path outFile = tmpDir.resolve("synthetic_instance.json");

        Map<String, Object> input = buildSyntheticPointsPayload(SYNTHETIC_LANDMARKS);
        Files.writeString(pointsFile, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(input),
                StandardCharsets.UTF_8);

        RoadMatrixBuilder.main(new String[]{
                "--points", pointsFile.toString(),
                "--out", outFile.toString(),
                "--graph-location", graphDir.toString(),
                "--osm", osmFile.toString()
        });

        FileTime propsAfter = Files.getLastModifiedTime(graphDir.resolve("properties"));
        assertEquals(propsBefore, propsAfter, "Graph properties mtime changed — must load, not import");

        assertTrue(Files.isRegularFile(outFile), "Output instance file must exist");
        Map<String, Object> out = MAPPER.readValue(Files.readString(outFile, StandardCharsets.UTF_8), MAP_TYPE);

        assertNoCoordinateKeysRecursively(out, "root");
        assertEquals("hanoi-synthetic-6", out.get("instance_id"));
        assertTrue(out.containsKey("fleets"));
        assertTrue(out.containsKey("shift"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> outNodes = (List<Map<String, Object>>) out.get("nodes");
        assertNotNull(outNodes);
        assertEquals(6, outNodes.size());
        assertEquals(0, ((Number) outNodes.get(0).get("demand")).intValue());

        double[][] dist = toMatrix(out.get("distance_m"), 6);
        double[][] time = toMatrix(out.get("time_s"), 6);

        for (int i = 0; i < 6; i++) {
            assertEquals(0.0, dist[i][i], 1e-12, "Diagonal distance must be 0");
            assertEquals(0.0, time[i][i], 1e-12, "Diagonal time must be 0");
            for (int j = 0; j < 6; j++) {
                if (i == j) {
                    continue;
                }
                assertTrue(dist[i][j] > 0.0, "Off-diagonal distance must be > 0 at (" + i + "," + j + ")");
                assertTrue(time[i][j] > 0.0, "Off-diagonal time must be > 0 at (" + i + "," + j + ")");
                assertTrue(dist[i][j] >= 1000.0 && dist[i][j] <= 15000.0,
                        "Expected Hanoi landmark distance in [1000, 15000] m at (" + i + "," + j + "), got " + dist[i][j]);
            }
        }

        // Triangle sanity on representative triples and across all distinct triples.
        // Travel time is fastest-weight (with 60s turn costs and integer-second truncation).
        int[][] sampleTriples = {{0, 1, 2}, {0, 2, 3}, {0, 4, 5}, {1, 2, 5}};
        for (int[] tri : sampleTriples) {
            int a = tri[0], b = tri[1], c = tri[2];
            assertTrue(time[a][c] <= time[a][b] + time[b][c] + 120.0,
                    "Time triangle sanity failed for (" + a + "," + b + "," + c + ")");
            assertTrue(dist[a][c] <= 1.25 * (dist[a][b] + dist[b][c]),
                    "Distance triangle sanity failed for (" + a + "," + b + "," + c + ")");
        }
        for (int i = 0; i < 6; i++) {
            for (int j = 0; j < 6; j++) {
                if (i == j) continue;
                for (int k = 0; k < 6; k++) {
                    if (k == i || k == j) continue;
                    assertTrue(time[i][k] <= time[i][j] + time[j][k] + 120.0,
                            "Time triangle sanity failed for (" + i + "," + j + "," + k + ")");
                    assertTrue(dist[i][k] <= 1.25 * (dist[i][j] + dist[j][k]),
                            "Distance triangle sanity failed for (" + i + "," + j + "," + k + ")");
                }
            }
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> prov = (Map<String, Object>) out.get("matrix_provenance");
        assertNotNull(prov);
        assertEquals("car", prov.get("profile"));
        assertEquals(Boolean.TRUE, prov.get("ch_enabled"));
        assertFalse(String.valueOf(prov.get("graphhopper_version")).isBlank());
        assertFalse(String.valueOf(prov.get("graph_properties_date")).isBlank());
        assertFalse(String.valueOf(prov.get("built_at")).isBlank());
    }

    @Test
    void unroutablePairFailsLoudlyWithIndicesAndNoCoordinates(@TempDir Path tmpDir) throws Exception {
        assumeGraphPresent();

        Path pointsFile = tmpDir.resolve("unroutable_points.json");
        Path outFile = tmpDir.resolve("should_not_exist.json");

        double[][] twoPoints = new double[][]{
                {21.0285, 105.8542},
                {0.0, 0.0}
        };
        Files.writeString(
                pointsFile,
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(buildSyntheticPointsPayload(twoPoints)),
                StandardCharsets.UTF_8);

        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                RoadMatrixBuilder.main(new String[]{
                        "--points", pointsFile.toString(),
                        "--out", outFile.toString(),
                        "--graph-location", resolveGraphDir().toString(),
                        "--osm", resolveOsmFile().toString()
                }));

        String msg = ex.getMessage();
        assertNotNull(msg);
        assertTrue(msg.contains("0") && msg.contains("1"),
                "Error message must name pair indices: " + msg);
        assertFalse(msg.contains("21.0285") || msg.contains("105.8542") || msg.contains("0.0"),
                "Error message must never leak coordinates: " + msg);
        assertFalse(Files.exists(outFile), "Output file must not be written on unroutable failure");
    }

    private static Map<String, Object> buildSyntheticPointsPayload(double[][] latLons) {
        List<Map<String, Object>> nodes = new java.util.ArrayList<>(latLons.length);
        for (int i = 0; i < latLons.length; i++) {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("lat", latLons[i][0]);
            node.put("lon", latLons[i][1]);
            node.put("demand", i == 0 ? 0 : 500);
            node.put("service_s", i == 0 ? 0 : 300);
            node.put("tw_start_s", i == 0 ? null : 28800);
            node.put("tw_end_s", i == 0 ? null : 64800);
            nodes.add(node);
        }

        Map<String, Object> truck = new LinkedHashMap<>();
        truck.put("type_id", "9003");
        truck.put("name", "truck_5t");
        truck.put("count", 5);
        truck.put("capacity", 5000);
        truck.put("fixed_cost_vnd", 500000);
        truck.put("cost_per_km_vnd", 5000);
        truck.put("cost_per_hour_vnd", 4000);
        truck.put("max_duration_h", 8);
        truck.put("max_distance_km", 300);
        truck.put("e_ref_g_per_km", 350.0);
        truck.put("delta", 0.124);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("instance_id", "hanoi-synthetic-" + latLons.length);
        root.put("source", Map.of("type", "synthetic-public-landmarks"));
        root.put("nodes", nodes);
        root.put("fleets", Map.of("truck_only", List.of(truck)));
        root.put("shift", Map.of("start_s", 21600, "end_s", 79200));
        return root;
    }

    private static void assertNoCoordinateKeysRecursively(Object obj, String path) {
        if (obj instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String k = String.valueOf(entry.getKey());
                assertFalse(FORBIDDEN_COORD_KEYS.contains(k.toLowerCase(Locale.ROOT)),
                        "Forbidden coordinate key '" + k + "' found at " + path);
                assertNoCoordinateKeysRecursively(entry.getValue(), path + "." + k);
            }
        } else if (obj instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                assertNoCoordinateKeysRecursively(list.get(i), path + "[" + i + "]");
            }
        }
    }

    private static double[][] toMatrix(Object raw, int n) {
        @SuppressWarnings("unchecked")
        List<List<Number>> rows = (List<List<Number>>) raw;
        assertNotNull(rows);
        assertEquals(n, rows.size());
        double[][] out = new double[n][n];
        for (int i = 0; i < n; i++) {
            List<Number> row = rows.get(i);
            assertEquals(n, row.size());
            for (int j = 0; j < n; j++) {
                out[i][j] = row.get(j).doubleValue();
            }
        }
        return out;
    }
}
