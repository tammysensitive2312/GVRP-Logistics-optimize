package org.truong.gvrp_engine_api.experiment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.graphhopper.jsprit.core.algorithm.VehicleRoutingAlgorithm;
import com.graphhopper.jsprit.core.algorithm.box.Jsprit;
import com.graphhopper.jsprit.core.algorithm.state.StateManager;
import com.graphhopper.jsprit.core.problem.Location;
import com.graphhopper.jsprit.core.problem.VehicleRoutingProblem;
import com.graphhopper.jsprit.core.problem.constraint.ConstraintManager;
import com.graphhopper.jsprit.core.problem.job.Job;
import com.graphhopper.jsprit.core.problem.job.Service;
import com.graphhopper.jsprit.core.problem.solution.VehicleRoutingProblemSolution;
import com.graphhopper.jsprit.core.problem.solution.route.VehicleRoute;
import com.graphhopper.jsprit.core.problem.solution.route.activity.TimeWindow;
import com.graphhopper.jsprit.core.problem.solution.route.activity.TourActivity;
import com.graphhopper.jsprit.core.problem.vehicle.VehicleImpl;
import com.graphhopper.jsprit.core.problem.vehicle.VehicleTypeImpl;
import com.graphhopper.jsprit.core.util.Solutions;
import org.truong.gvrp_engine_api.distance_matrix.DenseCostMatrix;
import org.truong.gvrp_engine_api.distance_matrix.MatrixBasedTransportCosts;
import org.truong.gvrp_engine_api.emission.LoadDependentEmission;
import org.truong.gvrp_engine_api.emission.LoadDependentEmissionWiring;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/**
 * Standalone experiment runner for comparing M0 (distance-based) and M1 (load-dependent)
 * emission objectives on Solomon VRPTW benchmark instances without Spring context.
 */
public final class LoadEmissionExperiment {

    public static final double E_REF_G_PER_KM = 350.0;
    public static final double COST_PER_KM_VND = 5000.0;
    public static final double CARBON_PRICE_VND_PER_TON = 150_000.0;
    public static final double DEFAULT_DELTA = 0.124;
    public static final int DEFAULT_ITERATIONS = 2000;
    public static final List<Double> MIX_LAMBDAS = List.of(1.0, 10.0, 30.0, 100.0, 300.0, 1000.0);

    private static final String VEHICLE_TYPE_ID = "K";
    private static final String EM1_MODEL_ID = "EM1-load-linear-v1";
    private static final String EMISSION_PROVENANCE =
            "gvrp_db vehicle_type id=9003 (xe tai 5 tan), 50%-laden baseline (DATASET.md, LITERATURE.md section 5.3)";
    private static final String LOAD_PROVENANCE =
            "DESNZ 2025 v1 / LITERATURE.md section 5.3 (primary delta=0.124 for 5t rigid truck; sensitivity 0.067, 0.197, 0.246)";

    private static final ObjectMapper CANONICAL_MAPPER = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
    private static final ObjectMapper PRETTY_MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private LoadEmissionExperiment() {
    }

    public static void main(String[] args) throws Exception {
        CliConfig cfg = parseArgs(args);
        Files.createDirectories(cfg.outDir);
        Path bundlesDir = cfg.outDir.resolve("bundles");
        Path routesDir = cfg.outDir.resolve("routes");
        Files.createDirectories(bundlesDir);
        Files.createDirectories(routesDir);

        String mappingHeader = String.format(
                Locale.ROOT,
                "# mapping: 1 benchmark unit = 1 km (1000 m Euclidean, double precision, untruncated); "
                        + "travel_time = Euclidean distance (1 time unit = 1 s); depot due date = shift end; "
                        + "fleet = FINITE instance vehicle count; vehicle = xe tai 5 tan (id=9003, e_ref=%.1f g/km, "
                        + "c_km=%.1f VND/km, fixed=0, time=0, P=%.0f VND/t); jsprit FAST_REGRET + REGRET_INSERTION, threads=1",
                E_REF_G_PER_KM, COST_PER_KM_VND, CARBON_PRICE_VND_PER_TON);

        String csvHeader = "instance,arm,delta,lambda,seed,iterations,routes,unassigned,distance_km,co2_em0_kg,co2_em1_kg,objective,runtime_s";
        System.out.println(mappingHeader);
        System.out.println(csvHeader);

        List<String> csvLines = new ArrayList<>();
        csvLines.add(mappingHeader);
        csvLines.add(csvHeader);

        for (Path instancePath : cfg.instancePaths) {
            SolomonInstance instance = parseSolomon(instancePath);
            DistanceBundle matrices = buildMatrices(instance);
            double penaltyBase = 2.0 * matrices.maxDistanceMeters;

            for (double delta : cfg.deltas) {
                Map<String, Object> bundle = buildGvrpBundle(instance, delta);
                String instanceSha256 = String.valueOf(((Map<?, ?>) bundle.get("meta")).get("sha256"));
                String deltaTag = formatNumberTag(delta);
                Path bundlePath = bundlesDir.resolve(instance.name + "_delta" + deltaTag + ".json");
                writePrettyJson(bundlePath, bundle);

                for (ArmSpec arm : cfg.arms) {
                    for (long seed : cfg.seeds) {
                        RunResult res = solveSingle(instance, matrices, penaltyBase, arm, delta, seed, cfg.iterations);

                        String runId = String.format(
                                Locale.ROOT,
                                "%s_%s_delta%s_seed%d",
                                instance.name, arm.name, deltaTag, seed);
                        Map<String, Object> routeSet = buildRouteSetJson(
                                instance, arm, delta, seed, cfg.iterations, runId, instanceSha256, res);
                        Path routePath = routesDir.resolve(runId + ".json");
                        writePrettyJson(routePath, routeSet);

                        String row = String.format(
                                Locale.ROOT,
                                "%s,%s,%s,%s,%d,%d,%d,%d,%.9f,%.9f,%.9f,%.9f,%.3f",
                                instance.name,
                                arm.name,
                                formatNumber(delta),
                                formatNumber(arm.lambda),
                                seed,
                                cfg.iterations,
                                res.routes.size(),
                                res.unassignedIds.size(),
                                res.distanceKm,
                                res.co2Em0Kg,
                                res.co2Em1Kg,
                                res.objective,
                                res.runtimeSeconds);
                        System.out.println(row);
                        csvLines.add(row);
                    }
                }
            }
        }

        Path csvPath = cfg.outDir.resolve("results.csv");
        Files.writeString(csvPath, String.join("\n", csvLines) + "\n", StandardCharsets.UTF_8);
    }

    private static RunResult solveSingle(
            SolomonInstance instance,
            DistanceBundle matrices,
            double penaltyBase,
            ArmSpec arm,
            double delta,
            long seed,
            int iterations) {

        LoadDependentEmission emission = new LoadDependentEmission(E_REF_G_PER_KM, delta, instance.capacity);
        double eDist = arm.isM1 ? emission.eEmpty() : E_REF_G_PER_KM;
        double cKm = arm.isMix ? COST_PER_KM_VND : 0.0;
        double costPerMeter = (cKm / 1000.0)
                + (arm.lambda * CARBON_PRICE_VND_PER_TON * eDist / 1_000_000_000.0);
        double kappa = arm.isM1 ? emission.kappa(arm.lambda, CARBON_PRICE_VND_PER_TON) : 0.0;
        // Unassigned-job penalty in money units, identical for the M0 and M1 arm of the same
        // (c_km, lambda): 2 x the longest matrix distance priced at the highest per-metre cost
        // either model can charge (e_full >= e_ref and e_full >= e_empty + s * load). jsprit then
        // multiplies by (11 - priority). A metre-only base would make dropping an order cheaper
        // than a ~30 km detour at lambda = 1000 (supervisor fix, 2026-12-15).
        double maxCostPerMeter = (cKm / 1000.0)
                + (arm.lambda * CARBON_PRICE_VND_PER_TON * emission.eFull() / 1_000_000_000.0);
        double armPenaltyBase = penaltyBase * maxCostPerMeter;

        VehicleTypeImpl vehicleType = VehicleTypeImpl.Builder.newInstance(VEHICLE_TYPE_ID)
                .addCapacityDimension(0, instance.capacity)
                .setFixedCost(0.0)
                .setCostPerDistance(costPerMeter)
                .setCostPerTransportTime(0.0)
                .setCostPerWaitingTime(0.0)
                .setCostPerServiceTime(0.0)
                .build();

        VehicleRoutingProblem.Builder vrpBuilder = VehicleRoutingProblem.Builder.newInstance()
                .setFleetSize(VehicleRoutingProblem.FleetSize.FINITE)
                .setRoutingCost(new MatrixBasedTransportCosts(matrices.matrix));

        Location depotLoc = location(0, "0");
        for (int k = 1; k <= instance.vehicleCount; k++) {
            vrpBuilder.addVehicle(VehicleImpl.Builder.newInstance(VEHICLE_TYPE_ID + k)
                    .setStartLocation(depotLoc)
                    .setEndLocation(depotLoc)
                    .setType(vehicleType)
                    .setReturnToDepot(true)
                    .setEarliestStart(instance.depot.ready)
                    .setLatestArrival(instance.depot.due)
                    .build());
        }

        Map<String, Customer> customerById = new LinkedHashMap<>();
        for (int i = 0; i < instance.customers.size(); i++) {
            Customer c = instance.customers.get(i);
            int matrixIdx = i + 1;
            String id = String.valueOf(c.id);
            customerById.put(id, c);
            vrpBuilder.addJob(Service.Builder.newInstance(id)
                    .setLocation(location(matrixIdx, id))
                    .addSizeDimension(0, c.demand)
                    .setServiceTime(c.service)
                    .setTimeWindow(TimeWindow.newInstance(c.ready, c.due))
                    .build());
        }

        VehicleRoutingProblem vrp = vrpBuilder.build();

        Jsprit.Builder builder = Jsprit.Builder.newInstance(vrp);
        builder.setRandom(new Random(seed));
        builder.setProperty(Jsprit.Parameter.ITERATIONS, String.valueOf(iterations))
                .setProperty(Jsprit.Parameter.THREADS, "1")
                .setProperty(Jsprit.Parameter.FAST_REGRET, "true")
                .setProperty(Jsprit.Parameter.CONSTRUCTION, String.valueOf(Jsprit.Construction.REGRET_INSERTION));

        StateManager stateManager = new StateManager(vrp);
        ConstraintManager constraintManager = new ConstraintManager(vrp, stateManager);
        LoadDependentEmissionWiring.WiredComponents wired = LoadDependentEmissionWiring.install(
                builder,
                stateManager,
                constraintManager,
                vrp,
                Map.of(VEHICLE_TYPE_ID, kappa),
                armPenaltyBase);
        builder.setStateAndConstraintManager(stateManager, constraintManager);

        VehicleRoutingAlgorithm algo = builder.buildAlgorithm();
        long t0 = System.nanoTime();
        VehicleRoutingProblemSolution best = Solutions.bestOf(algo.searchSolutions());
        double runtimeSeconds = (System.nanoTime() - t0) / 1_000_000_000.0;

        double objective = wired.objectiveFunction().getCosts(best);

        // Recompute distance, EM0 CO2, and EM1 CO2 independently from final route stop sequences.
        List<ExtractedRoute> extractedRoutes = new ArrayList<>();
        double totalDistanceMeters = 0.0;
        double totalCo2Em1Grams = 0.0;

        for (VehicleRoute route : best.getRoutes()) {
            List<TourActivity> activities = route.getActivities();
            if (activities.isEmpty()) {
                continue;
            }
            List<String> stops = new ArrayList<>(activities.size());
            int[] sizes = new int[activities.size()];
            double[] arcDistancesMeters = new double[activities.size() + 1];
            List<ExtractedLeg> legs = new ArrayList<>(activities.size() + 1);

            int prevIdx = 0;
            double routeDistMeters = 0.0;
            for (int aIdx = 0; aIdx < activities.size(); aIdx++) {
                TourActivity act = activities.get(aIdx);
                int curIdx = act.getLocation().getIndex();
                String jobId = ((TourActivity.JobActivity) act).getJob().getId();
                Customer cust = customerById.get(jobId);
                if (cust == null) {
                    throw new IllegalStateException("Unknown job id in route: " + jobId);
                }

                double dMeters = matrices.distMeters[prevIdx][curIdx];
                double tSecs = matrices.timeSeconds[prevIdx][curIdx];
                arcDistancesMeters[aIdx] = dMeters;
                routeDistMeters += dMeters;
                sizes[aIdx] = cust.demand;
                stops.add(jobId);
                legs.add(new ExtractedLeg(dMeters, tSecs));
                prevIdx = curIdx;
            }

            double returnMeters = matrices.distMeters[prevIdx][0];
            double returnSecs = matrices.timeSeconds[prevIdx][0];
            arcDistancesMeters[activities.size()] = returnMeters;
            routeDistMeters += returnMeters;
            legs.add(new ExtractedLeg(returnMeters, returnSecs));

            totalDistanceMeters += routeDistMeters;
            totalCo2Em1Grams += emission.routeGramsArcForm(arcDistancesMeters, sizes);
            extractedRoutes.add(new ExtractedRoute(route.getVehicle().getId(), stops, legs));
        }

        List<String> unassignedIds = new ArrayList<>();
        for (Job job : best.getUnassignedJobs()) {
            unassignedIds.add(job.getId());
        }

        double distanceKm = totalDistanceMeters / 1000.0;
        double co2Em0Kg = distanceKm * E_REF_G_PER_KM / 1000.0;
        double co2Em1Kg = totalCo2Em1Grams / 1000.0;

        return new RunResult(extractedRoutes, unassignedIds, distanceKm, co2Em0Kg, co2Em1Kg, objective, runtimeSeconds);
    }

    private static DistanceBundle buildMatrices(SolomonInstance instance) {
        int n = 1 + instance.customers.size();
        double[] xs = new double[n];
        double[] ys = new double[n];
        xs[0] = instance.depot.x;
        ys[0] = instance.depot.y;
        for (int i = 0; i < instance.customers.size(); i++) {
            Customer c = instance.customers.get(i);
            xs[i + 1] = c.x;
            ys[i + 1] = c.y;
        }

        double[][] distMeters = new double[n][n];
        double[][] timeSeconds = new double[n][n];
        double maxDistMeters = 0.0;
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                if (i == j) {
                    distMeters[i][j] = 0.0;
                    timeSeconds[i][j] = 0.0;
                } else {
                    double euclid = Math.hypot(xs[j] - xs[i], ys[j] - ys[i]);
                    double dMeters = 1000.0 * euclid;
                    distMeters[i][j] = dMeters;
                    timeSeconds[i][j] = euclid;
                    if (dMeters > maxDistMeters) {
                        maxDistMeters = dMeters;
                    }
                }
            }
        }
        return new DistanceBundle(new DenseCostMatrix(distMeters, timeSeconds), distMeters, timeSeconds, maxDistMeters);
    }

    private static Map<String, Object> buildGvrpBundle(SolomonInstance instance, double delta) throws IOException {
        Map<String, Object> root = new TreeMap<>();

        Map<String, Object> params = new TreeMap<>();
        params.put("carbon_price_vnd_per_t", CARBON_PRICE_VND_PER_TON);
        params.put("coordinates", "planar");
        params.put("default_shift_start", clockString(instance.depot.ready));
        params.put("emission_model_id", EM1_MODEL_ID);
        params.put("time_window_mode", "STRICT");
        root.put("params", params);

        Map<String, Object> depot = new TreeMap<>();
        depot.put("id", "0");
        depot.put("lat", instance.depot.y * 1000.0);
        depot.put("lng", instance.depot.x * 1000.0);
        root.put("depots", List.of(depot));

        Map<String, Object> capObj = new TreeMap<>();
        capObj.put("unit", "unit");
        capObj.put("value", (double) instance.capacity);

        Map<String, Object> efObj = new TreeMap<>();
        efObj.put("provenance", EMISSION_PROVENANCE);
        efObj.put("unit", "g_co2_per_km");
        efObj.put("value", E_REF_G_PER_KM);

        Map<String, Object> elObj = new TreeMap<>();
        elObj.put("delta", delta);
        elObj.put("provenance", LOAD_PROVENANCE);

        Map<String, Object> vt = new TreeMap<>();
        vt.put("capacity", capObj);
        vt.put("cost_per_hour_vnd", 0.0);
        vt.put("cost_per_km_vnd", COST_PER_KM_VND);
        vt.put("emission_factor", efObj);
        vt.put("emission_load", elObj);
        vt.put("fixed_cost_vnd", 0.0);
        vt.put("id", VEHICLE_TYPE_ID);
        vt.put("max_distance_km", null);
        vt.put("max_duration_h", null);
        vt.put("skills", List.of());
        root.put("vehicle_types", List.of(vt));

        List<Map<String, Object>> vehicles = new ArrayList<>(instance.vehicleCount);
        String shiftStart = clockString(instance.depot.ready);
        String shiftEnd = clockString(instance.depot.due);
        for (int i = 1; i <= instance.vehicleCount; i++) {
            Map<String, Object> v = new TreeMap<>();
            v.put("end_depot_id", "0");
            v.put("id", VEHICLE_TYPE_ID + i);
            v.put("lez_skills", List.of());
            v.put("shift_end", shiftEnd);
            v.put("shift_start", shiftStart);
            v.put("start_depot_id", "0");
            v.put("vehicle_type_id", VEHICLE_TYPE_ID);
            vehicles.add(v);
        }
        root.put("vehicles", vehicles);

        List<Map<String, Object>> orders = new ArrayList<>(instance.customers.size());
        for (Customer c : instance.customers) {
            Map<String, Object> demand = new TreeMap<>();
            demand.put("unit", "unit");
            demand.put("value", (double) c.demand);

            Map<String, Object> o = new TreeMap<>();
            o.put("demand", demand);
            o.put("id", String.valueOf(c.id));
            o.put("lat", c.y * 1000.0);
            o.put("lez_skills", List.of());
            o.put("lng", c.x * 1000.0);
            o.put("required_skills", List.of());
            o.put("service_time_s", c.service);
            o.put("tw_end", clockString(c.due));
            o.put("tw_start", clockString(c.ready));
            orders.add(o);
        }
        root.put("orders", orders);

        String canonicalSha = sha256Hex(CANONICAL_MAPPER.writeValueAsBytes(root));

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("instance_id", "solomon-" + instance.name + "-gvrp");
        meta.put("source", "VRPTW benchmark instance " + instance.name + " (1 unit = 1 km = 1000 m; 1 time unit = 1 s)");
        meta.put("notes", List.of(
                "1 benchmark unit = 1 km (1000 m) Euclidean, double precision, no truncation",
                "1 benchmark time unit = 1 s; depot due date = shift end",
                "vehicle type parameters: gvrp_db id=9003 (xe tai 5 tan), LITERATURE.md section 5.3"));
        meta.put("sha256", canonicalSha);

        Map<String, Object> full = new LinkedHashMap<>();
        full.put("meta", meta);
        full.putAll(root);
        return full;
    }

    private static Map<String, Object> buildRouteSetJson(
            SolomonInstance instance,
            ArmSpec arm,
            double delta,
            long seed,
            int iterations,
            String runId,
            String instanceSha256,
            RunResult res) {

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("producer", "gvrp-engine-experiment");
        meta.put("producer_version", null);
        meta.put("run_id", runId);
        meta.put("instance", instance.name);
        meta.put("arm", arm.name);
        meta.put("delta", delta);
        meta.put("lambda", arm.lambda);
        meta.put("iterations", iterations);
        meta.put("seed", seed);
        meta.put("instance_sha256", instanceSha256);
        meta.put("distance_convention", "exact");

        Map<String, Object> legUnits = new LinkedHashMap<>();
        legUnits.put("distance", "m");
        legUnits.put("time", "s");
        legUnits.put("distance_truncation", 0.0);

        List<Map<String, Object>> routeObjs = new ArrayList<>(res.routes.size());
        for (ExtractedRoute r : res.routes) {
            List<Map<String, Object>> legObjs = new ArrayList<>(r.legs.size());
            for (ExtractedLeg leg : r.legs) {
                Map<String, Object> lo = new LinkedHashMap<>();
                lo.put("distance", leg.distanceMeters);
                lo.put("time", leg.timeSeconds);
                legObjs.add(lo);
            }
            Map<String, Object> ro = new LinkedHashMap<>();
            ro.put("vehicle_id", r.vehicleId);
            ro.put("start_time", null);
            ro.put("stops", r.stops);
            ro.put("legs", legObjs);
            routeObjs.add(ro);
        }

        Map<String, Object> reported = new LinkedHashMap<>();
        reported.put("distance_km", res.distanceKm);
        reported.put("co2_kg", res.co2Em1Kg);
        reported.put("co2_kg_em0", res.co2Em0Kg);
        reported.put("co2_kg_em1", res.co2Em1Kg);
        reported.put("vehicles_used", res.routes.size());
        reported.put("served_orders", instance.customers.size() - res.unassignedIds.size());
        reported.put("unserved_orders", res.unassignedIds.size());

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("meta", meta);
        root.put("leg_units", legUnits);
        root.put("routes", routeObjs);
        root.put("unassigned", res.unassignedIds);
        root.put("reported", reported);
        return root;
    }

    private static SolomonInstance parseSolomon(Path path) throws IOException {
        List<String> rawLines = Files.readAllLines(path, StandardCharsets.UTF_8);
        List<String> lines = new ArrayList<>();
        for (String ln : rawLines) {
            String trimmed = ln.trim();
            if (!trimmed.isEmpty()) {
                lines.add(trimmed);
            }
        }
        if (lines.isEmpty()) {
            throw new IllegalArgumentException("Empty Solomon file: " + path);
        }
        String name = lines.get(0);
        Integer vehicleCount = null;
        Integer capacity = null;
        List<Customer> customers = new ArrayList<>();

        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.toUpperCase(Locale.ROOT).startsWith("NUMBER") && i + 1 < lines.size()) {
                String[] parts = lines.get(i + 1).split("\\s+");
                if (parts.length != 2) {
                    throw new IllegalArgumentException("Invalid VEHICLE block in " + path);
                }
                vehicleCount = Integer.parseInt(parts[0]);
                double capVal = Double.parseDouble(parts[1]);
                capacity = requireIntExact(capVal, "capacity");
                continue;
            }
            String[] fields = line.split("\\s+");
            if (fields.length == 7) {
                try {
                    int id = requireIntExact(Double.parseDouble(fields[0]), "customer id");
                    double x = Double.parseDouble(fields[1]);
                    double y = Double.parseDouble(fields[2]);
                    int demand = requireIntExact(Double.parseDouble(fields[3]), "demand");
                    double ready = Double.parseDouble(fields[4]);
                    double due = Double.parseDouble(fields[5]);
                    double service = Double.parseDouble(fields[6]);
                    customers.add(new Customer(id, x, y, demand, ready, due, service));
                } catch (NumberFormatException ignored) {
                    // Header line with 7 tokens (if any)
                }
            }
        }

        if (vehicleCount == null || capacity == null) {
            throw new IllegalArgumentException("VEHICLE block not found in " + path);
        }
        if (customers.isEmpty() || customers.get(0).id != 0) {
            throw new IllegalArgumentException("CUSTOMER table must start with depot (id 0) in " + path);
        }
        Customer depot = customers.get(0);
        List<Customer> orders = customers.subList(1, customers.size());
        return new SolomonInstance(name, vehicleCount, capacity, depot, List.copyOf(orders));
    }

    private static int requireIntExact(double v, String field) {
        if (!Double.isFinite(v) || v != Math.rint(v) || v < 0) {
            throw new IllegalArgumentException("Expected non-negative integer for " + field + ", got " + v);
        }
        return (int) Math.rint(v);
    }

    private static String clockString(double units) {
        int s = requireIntExact(units, "time");
        return String.format(Locale.ROOT, "%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60);
    }

    private static Location location(int index, String id) {
        return Location.Builder.newInstance().setId(id).setIndex(index).build();
    }

    private static void writePrettyJson(Path path, Object data) throws IOException {
        Files.writeString(path, PRETTY_MAPPER.writeValueAsString(data) + "\n", StandardCharsets.UTF_8);
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format(Locale.ROOT, "%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String formatNumber(double v) {
        if (v == Math.rint(v) && Math.abs(v) < 1e12) {
            return String.format(Locale.ROOT, "%d", (long) Math.rint(v));
        }
        return Double.toString(v);
    }

    private static String formatNumberTag(double v) {
        return formatNumber(v).replace('.', 'p');
    }

    private static CliConfig parseArgs(String[] args) {
        List<Path> instances = new ArrayList<>();
        List<ArmSpec> arms = null;
        List<Long> seeds = null;
        int iterations = DEFAULT_ITERATIONS;
        List<Double> deltas = List.of(DEFAULT_DELTA);
        Path outDir = Path.of("target", "load-emission-experiment");

        for (int i = 0; i < args.length; i++) {
            String flag = args[i];
            switch (flag) {
                case "--help", "-h" -> {
                    printUsage();
                    System.exit(0);
                }
                case "--instance", "--instances" -> {
                    String val = requireArg(args, ++i, flag);
                    for (String tok : val.split(",")) {
                        if (!tok.isBlank()) {
                            instances.add(Path.of(tok.trim()));
                        }
                    }
                }
                case "--arms" -> arms = parseArms(requireArg(args, ++i, flag));
                case "--seeds" -> seeds = parseSeeds(requireArg(args, ++i, flag));
                case "--iterations" -> iterations = Integer.parseInt(requireArg(args, ++i, flag));
                case "--delta" -> deltas = parseDeltas(requireArg(args, ++i, flag));
                case "--out" -> outDir = Path.of(requireArg(args, ++i, flag));
                default -> {
                    if (!flag.startsWith("-")) {
                        instances.add(Path.of(flag));
                    } else {
                        throw new IllegalArgumentException("Unknown argument: " + flag);
                    }
                }
            }
        }

        if (instances.isEmpty()) {
            throw new IllegalArgumentException("At least one Solomon instance path must be provided (--instances)");
        }
        if (iterations <= 0) {
            throw new IllegalArgumentException("--iterations must be > 0, got " + iterations);
        }
        if (arms == null) {
            arms = List.of(ArmSpec.parse("M0_CO2"), ArmSpec.parse("M1_CO2"));
        }
        if (seeds == null) {
            seeds = List.of(1L, 2L, 3L, 4L, 5L);
        }
        return new CliConfig(instances, arms, seeds, iterations, deltas, outDir);
    }

    private static String requireArg(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[idx];
    }

    private static List<ArmSpec> parseArms(String spec) {
        List<ArmSpec> list = new ArrayList<>();
        for (String raw : spec.split(",")) {
            String tok = raw.trim();
            if (tok.isEmpty()) {
                continue;
            }
            if ("ALL".equalsIgnoreCase(tok)) {
                list.add(ArmSpec.parse("M0_CO2"));
                list.add(ArmSpec.parse("M1_CO2"));
                for (double lam : MIX_LAMBDAS) {
                    list.add(new ArmSpec("M0_MIX_l" + formatNumber(lam), false, true, lam));
                    list.add(new ArmSpec("M1_MIX_l" + formatNumber(lam), true, true, lam));
                }
            } else if ("MIX".equalsIgnoreCase(tok)) {
                for (double lam : MIX_LAMBDAS) {
                    list.add(new ArmSpec("M0_MIX_l" + formatNumber(lam), false, true, lam));
                    list.add(new ArmSpec("M1_MIX_l" + formatNumber(lam), true, true, lam));
                }
            } else {
                list.add(ArmSpec.parse(tok));
            }
        }
        if (list.isEmpty()) {
            throw new IllegalArgumentException("No arms parsed from: " + spec);
        }
        return list;
    }

    private static List<Long> parseSeeds(String spec) {
        List<Long> list = new ArrayList<>();
        for (String raw : spec.split(",")) {
            String tok = raw.trim();
            if (tok.isEmpty()) {
                continue;
            }
            int rangeSep = tok.indexOf("..");
            if (rangeSep > 0) {
                long from = Long.parseLong(tok.substring(0, rangeSep).trim());
                long to = Long.parseLong(tok.substring(rangeSep + 2).trim());
                for (long s = from; s <= to; s++) {
                    list.add(s);
                }
            } else {
                list.add(Long.parseLong(tok));
            }
        }
        if (list.isEmpty()) {
            throw new IllegalArgumentException("No seeds parsed from: " + spec);
        }
        return list;
    }

    private static List<Double> parseDeltas(String spec) {
        List<Double> list = new ArrayList<>();
        for (String raw : spec.split(",")) {
            String tok = raw.trim();
            if (!tok.isEmpty()) {
                double d = Double.parseDouble(tok);
                if (!Double.isFinite(d) || d < 0.0 || d >= 1.0) {
                    throw new IllegalArgumentException("delta must be in [0, 1), got " + d);
                }
                list.add(d);
            }
        }
        if (list.isEmpty()) {
            throw new IllegalArgumentException("No deltas parsed from: " + spec);
        }
        return list;
    }

    private static void printUsage() {
        System.out.println("Usage: LoadEmissionExperiment --instances <path[,path...]> "
                + "[--arms M0_CO2,M1_CO2|MIX|ALL|M0_MIX_l<x>|M1_MIX_l<x>] "
                + "[--seeds 1,2|1..5] [--iterations 2000] [--delta 0.124] [--out <dir>]");
    }

    private record CliConfig(
            List<Path> instancePaths,
            List<ArmSpec> arms,
            List<Long> seeds,
            int iterations,
            List<Double> deltas,
            Path outDir) {
    }

    private record ArmSpec(String name, boolean isM1, boolean isMix, double lambda) {
        static ArmSpec parse(String raw) {
            if ("M0_CO2".equals(raw)) {
                return new ArmSpec("M0_CO2", false, false, 1.0);
            }
            if ("M1_CO2".equals(raw)) {
                return new ArmSpec("M1_CO2", true, false, 1.0);
            }
            if (raw.startsWith("M0_MIX_l") || raw.startsWith("M1_MIX_l")) {
                boolean isM1 = raw.startsWith("M1_");
                double lam = Double.parseDouble(raw.substring("M0_MIX_l".length()));
                if (!Double.isFinite(lam) || lam < 0.0) {
                    throw new IllegalArgumentException("Invalid lambda in arm: " + raw);
                }
                return new ArmSpec(raw, isM1, true, lam);
            }
            throw new IllegalArgumentException(
                    "Unknown arm '" + raw + "'; expected M0_CO2, M1_CO2, M0_MIX_l<lambda>, or M1_MIX_l<lambda>");
        }
    }

    private record Customer(int id, double x, double y, int demand, double ready, double due, double service) {
    }

    private record SolomonInstance(String name, int vehicleCount, int capacity, Customer depot, List<Customer> customers) {
    }

    private record DistanceBundle(
            DenseCostMatrix matrix,
            double[][] distMeters,
            double[][] timeSeconds,
            double maxDistanceMeters) {
    }

    private record ExtractedLeg(double distanceMeters, double timeSeconds) {
    }

    private record ExtractedRoute(String vehicleId, List<String> stops, List<ExtractedLeg> legs) {
    }

    private record RunResult(
            List<ExtractedRoute> routes,
            List<String> unassignedIds,
            double distanceKm,
            double co2Em0Kg,
            double co2Em1Kg,
            double objective,
            double runtimeSeconds) {
    }
}
