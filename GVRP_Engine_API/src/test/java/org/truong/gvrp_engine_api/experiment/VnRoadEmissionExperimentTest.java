package org.truong.gvrp_engine_api.experiment;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VnRoadEmissionExperimentTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    @Test
    void rejectsInputInstanceContainingCoordinatesWithoutLeakingValues(@TempDir Path tmpDir) throws Exception {
        Path badInstance = tmpDir.resolve("bad_with_coords.json");
        Map<String, Object> root = buildCoordinateFreeHeteroInstance("bad-coords");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) root.get("nodes");
        nodes.get(1).put("lat", 21.0368);
        nodes.get(1).put("lon", 105.8342);

        Files.writeString(
                badInstance,
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root),
                StandardCharsets.UTF_8);

        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> VnRoadEmissionExperiment.parseInstance(badInstance));
        String msg = ex.getMessage();
        assertNotNull(msg);
        assertFalse(msg.contains("21.0368") || msg.contains("105.8342"),
                "Exception must not leak coordinate values: " + msg);
    }

    @Test
    void solvesHeterogeneousCoordinateFreeInstanceAndWritesBundlesRoutesCsv(@TempDir Path tmpDir) throws Exception {
        Path instancePath = tmpDir.resolve("vn_unit_synth.json");
        Path outDir = tmpDir.resolve("out");

        Map<String, Object> root = buildCoordinateFreeHeteroInstance("vn-unit-synth");
        Files.writeString(
                instancePath,
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root),
                StandardCharsets.UTF_8);

        VnRoadEmissionExperiment.main(new String[]{
                "--instances", instancePath.toString(),
                "--fleet", "mixed",
                "--lambdas", "1,1000",
                "--seeds", "1",
                "--iterations", "150",
                "--threads", "1",
                "--out", outDir.toString()
        });

        Path csvPath = outDir.resolve("results.csv");
        assertTrue(Files.isRegularFile(csvPath), "results.csv must be written");
        List<String> lines = Files.readAllLines(csvPath, StandardCharsets.UTF_8);
        List<String> comments = lines.stream().filter(l -> l.startsWith("# mapping:")).toList();
        assertEquals(3, comments.size(), "CSV must contain mapping documentation header lines");

        List<String> dataRows = lines.stream()
                .filter(l -> !l.isBlank() && !l.startsWith("#"))
                .toList();
        assertEquals(5, dataRows.size(), "Expected header + 4 runs (2 arms x 2 lambdas x 1 seed)");
        assertEquals(
                "instance,fleet,n_orders,arm,delta,lambda,seed,iterations,routes,unassigned,"
                        + "distance_km,co2_em0_kg,co2_em1_kg,money_cost_vnd,objective,runtime_s",
                dataRows.get(0));

        for (int r = 1; r < dataRows.size(); r++) {
            String[] cols = dataRows.get(r).split(",");
            assertEquals(16, cols.length, "Unexpected column count in row: " + dataRows.get(r));
            assertEquals("vn-unit-synth", cols[0]);
            assertEquals("mixed", cols[1]);
            assertEquals("4", cols[2]);
            assertEquals("hetero", cols[4]);
            double distKm = Double.parseDouble(cols[10]);
            double em0 = Double.parseDouble(cols[11]);
            double em1 = Double.parseDouble(cols[12]);
            double money = Double.parseDouble(cols[13]);
            assertTrue(distKm > 0.0);
            assertTrue(em0 > 0.0);
            assertTrue(em1 > 0.0);
            assertTrue(money > 0.0);
        }

        Path bundlePath = outDir.resolve("bundles").resolve("vn-unit-synth_mixed.json");
        assertTrue(Files.isRegularFile(bundlePath), "Bundle JSON must exist");
        Map<String, Object> bundle = MAPPER.readValue(Files.readString(bundlePath, StandardCharsets.UTF_8), MAP_TYPE);
        assertTrue(bundle.containsKey("distance_m"));
        assertTrue(bundle.containsKey("time_s"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> vts = (List<Map<String, Object>>) bundle.get("vehicle_types");
        assertEquals(2, vts.size());

        for (String arm : List.of("M0_MIX_l1", "M1_MIX_l1", "M0_MIX_l1000", "M1_MIX_l1000")) {
            Path routePath = outDir.resolve("routes").resolve("vn-unit-synth_mixed_" + arm + "_seed1.json");
            assertTrue(Files.isRegularFile(routePath), "Missing route JSON: " + routePath);
            Map<String, Object> rs = MAPPER.readValue(Files.readString(routePath, StandardCharsets.UTF_8), MAP_TYPE);
            @SuppressWarnings("unchecked")
            Map<String, Object> meta = (Map<String, Object>) rs.get("meta");
            assertEquals("mixed", meta.get("fleet"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> routes = (List<Map<String, Object>>) rs.get("routes");
            for (Map<String, Object> route : routes) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> legs = (List<Map<String, Object>>) route.get("legs");
                double routeDistKm = legs.stream()
                        .mapToDouble(l -> ((Number) l.get("distance")).doubleValue())
                        .sum() / 1000.0;
                String vtId = String.valueOf(route.get("vehicle_type_id"));
                if ("9006".equals(vtId)) {
                    assertTrue(routeDistKm <= 25.0, "Van exceeded max_distance_km=25: " + routeDistKm);
                } else {
                    assertTrue(routeDistKm <= 300.0, "Truck exceeded max_distance_km=300: " + routeDistKm);
                }
            }
        }
    }

    private static Map<String, Object> buildCoordinateFreeHeteroInstance(String instanceId) {
        List<Map<String, Object>> nodes = List.of(
                nodeMap(0, 0, null, null),
                nodeMap(400, 300, 28800, 64800),
                nodeMap(700, 300, null, null),
                nodeMap(1200, 300, 32400, 72000),
                nodeMap(500, 300, 28800, 68400)
        );

        double[][] distM = new double[][]{
                {0, 3000, 4500, 5200, 2800},
                {3100, 0, 2400, 4000, 3600},
                {4400, 2500, 0, 2900, 3200},
                {5100, 3900, 2800, 0, 4100},
                {2900, 3500, 3300, 4200, 0}
        };
        double[][] timeS = new double[][]{
                {0, 260, 390, 450, 240},
                {270, 0, 210, 350, 310},
                {380, 220, 0, 250, 280},
                {440, 340, 240, 0, 360},
                {250, 300, 290, 370, 0}
        };

        Map<String, Object> truck = new LinkedHashMap<>();
        truck.put("type_id", "9003");
        truck.put("name", "truck_5t");
        truck.put("count", 2);
        truck.put("capacity", 5000);
        truck.put("fixed_cost_vnd", 500000);
        truck.put("cost_per_km_vnd", 5000);
        truck.put("cost_per_hour_vnd", 4000);
        truck.put("max_duration_h", 8);
        truck.put("max_distance_km", 300);
        truck.put("e_ref_g_per_km", 350.0);
        truck.put("delta", 0.124);

        Map<String, Object> van = new LinkedHashMap<>();
        van.put("type_id", "9006");
        van.put("name", "van_1t");
        van.put("count", 2);
        van.put("capacity", 1000);
        van.put("fixed_cost_vnd", 250000);
        van.put("cost_per_km_vnd", 3500);
        van.put("cost_per_hour_vnd", 3000);
        van.put("max_duration_h", null);
        van.put("max_distance_km", 25);
        van.put("e_ref_g_per_km", 190.0);
        van.put("delta", 0.067);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("instance_id", instanceId);
        root.put("source", Map.of("type", "unit-test-synthetic"));
        root.put("nodes", nodes);
        root.put("fleets", Map.of("mixed", List.of(truck, van)));
        root.put("shift", Map.of("start_s", 21600, "end_s", 79200));
        root.put("distance_m", distM);
        root.put("time_s", timeS);
        root.put("matrix_provenance", Map.of("profile", "car", "ch_enabled", true));
        return root;
    }

    private static Map<String, Object> nodeMap(int demand, int serviceS, Integer twStartS, Integer twEndS) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("demand", demand);
        m.put("service_s", serviceS);
        m.put("tw_start_s", twStartS);
        m.put("tw_end_s", twEndS);
        return m;
    }
}
