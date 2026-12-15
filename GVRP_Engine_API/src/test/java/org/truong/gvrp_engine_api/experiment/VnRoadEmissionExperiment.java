package org.truong.gvrp_engine_api.experiment;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.graphhopper.jsprit.core.algorithm.VehicleRoutingAlgorithm;
import com.graphhopper.jsprit.core.algorithm.box.Jsprit;
import com.graphhopper.jsprit.core.algorithm.state.StateManager;
import com.graphhopper.jsprit.core.problem.Location;
import com.graphhopper.jsprit.core.problem.VehicleRoutingProblem;
import com.graphhopper.jsprit.core.problem.constraint.ConstraintManager;
import com.graphhopper.jsprit.core.problem.constraint.HardActivityConstraint;
import com.graphhopper.jsprit.core.problem.cost.VehicleRoutingTransportCosts;
import com.graphhopper.jsprit.core.problem.job.Job;
import com.graphhopper.jsprit.core.problem.job.Service;
import com.graphhopper.jsprit.core.problem.misc.JobInsertionContext;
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
import org.truong.gvrp_engine_api.utils.AppConstant;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

/**
 * Experiment runner for comparing M0 (distance-based) and M1 (load-dependent) emission
 * objectives on coordinate-free Vietnam road-network instances with heterogeneous fleets.
 *
 * <p>Privacy rule (AGENTS.md §15): rejects any input instance containing node coordinates
 * ({@code lat}/{@code lon}/{@code lng}) and never prints or emits coordinates.
 */
public final class VnRoadEmissionExperiment {

    public static final int DEMAND_SCALE = AppConstant.DEMAND_SCALE;
    public static final double CARBON_PRICE_VND_PER_TON = AppConstant.CARBON_PRICE_PER_TON;
    public static final List<Double> DEFAULT_LAMBDAS = List.of(1.0, 100.0, 1000.0);
    public static final int DEFAULT_ITERATIONS = 2000;
    public static final int DEFAULT_THREADS = 1;
    private static final long DEFAULT_EARLIEST_START_S = 8L * 3600L;
    private static final double DEFAULT_FALLBACK_DURATION_H = 12.0;

    private static final Set<String> FORBIDDEN_COORD_KEYS = Set.of(
            "lat", "lon", "lng", "latitude", "longitude"
    );

    private static final ObjectMapper CANONICAL_MAPPER = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
    private static final ObjectMapper PRETTY_MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private VnRoadEmissionExperiment() {
    }

    public static void main(String[] args) throws Exception {
        CliConfig cfg = parseArgs(args);
        run(cfg);
    }

    static Path run(CliConfig cfg) throws Exception {
        Files.createDirectories(cfg.outDir);
        Path bundlesDir = cfg.outDir.resolve("bundles");
        Path routesDir = cfg.outDir.resolve("routes");
        Files.createDirectories(bundlesDir);
        Files.createDirectories(routesDir);

        List<String> mappingHeaders = buildMappingHeaders(cfg);
        String csvHeader = "instance,fleet,n_orders,arm,delta,lambda,seed,iterations,"
                + "routes,unassigned,distance_km,co2_em0_kg,co2_em1_kg,money_cost_vnd,objective,runtime_s";

        List<String> csvLines = new ArrayList<>();
        for (String h : mappingHeaders) {
            System.out.println(h);
            csvLines.add(h);
        }
        System.out.println(csvHeader);
        csvLines.add(csvHeader);

        for (Path instancePath : cfg.instancePaths) {
            VnInstance instance = parseInstance(instancePath);

            for (String fleetName : cfg.fleetNames) {
                List<VehicleTypeSpec> fleetTypes = instance.fleets.get(fleetName);
                if (fleetTypes == null || fleetTypes.isEmpty()) {
                    throw new IllegalArgumentException(
                            "Fleet '" + fleetName + "' not found or empty in instance " + instance.instanceId);
                }

                Map<String, Object> bundle = buildGvrpBundle(instance, fleetName, fleetTypes);
                String instanceSha256 = String.valueOf(((Map<?, ?>) bundle.get("meta")).get("sha256"));
                Path bundlePath = bundlesDir.resolve(instance.instanceId + "_" + fleetName + ".json");
                writePrettyJson(bundlePath, bundle);

                String deltaLabel = summarizeDeltaLabel(fleetTypes);
                List<ArmSpec> arms = buildArms(cfg.lambdas);

                for (ArmSpec arm : arms) {
                    for (long seed : cfg.seeds) {
                        RunResult res = solveSingle(
                                instance, fleetTypes, arm, seed, cfg.iterations, cfg.threads);

                        String runId = String.format(
                                Locale.ROOT,
                                "%s_%s_%s_seed%d",
                                instance.instanceId, fleetName, arm.name, seed);

                        Map<String, Object> routeSet = buildRouteSetJson(
                                instance, fleetName, fleetTypes, arm, seed, cfg.iterations,
                                runId, instanceSha256, res);
                        Path routePath = routesDir.resolve(runId + ".json");
                        writePrettyJson(routePath, routeSet);

                        String row = String.format(
                                Locale.ROOT,
                                "%s,%s,%d,%s,%s,%s,%d,%d,%d,%d,%.9f,%.9f,%.9f,%.6f,%.9f,%.3f",
                                instance.instanceId,
                                fleetName,
                                instance.orders.size(),
                                arm.name,
                                deltaLabel,
                                formatNumber(arm.lambda),
                                seed,
                                cfg.iterations,
                                res.routes.size(),
                                res.unassignedIds.size(),
                                res.distanceKm,
                                res.co2Em0Kg,
                                res.co2Em1Kg,
                                res.moneyCostVnd,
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
        return csvPath;
    }

    private static List<String> buildMappingHeaders(CliConfig cfg) {
        return List.of(
                String.format(
                        Locale.ROOT,
                        "# mapping: DEMAND_SCALE=%d (scaledDemand=round(demand*%d), scaledCapacity=capacity*%d, matching OptimizationService/GreenVRPCostCalculator); "
                                + "service_s used directly in seconds (production OptimizationService multiplies DB minutes by 60); "
                                + "null tw_start_s/tw_end_s: both null -> unset [0,inf) matching OptimizationService, one-sided -> [tw_start,inf) or [0,tw_end]",
                        DEMAND_SCALE, DEMAND_SCALE, DEMAND_SCALE),
                String.format(
                        Locale.ROOT,
                        "# mapping: shift/time: earliestStart=shift.start_s (differs from production hardcoded 08:00 to honor instance shift); "
                                + "if max_duration_h!=null (<=24h guard kept), latestArrival=min(shift.end_s, earliestStart+round(max_duration_h*3600)); "
                                + "if max_duration_h==null, latestArrival=shift.end_s (differs from production 12h fallback to honor null limit); "
                                + "max_distance_km enforced via HardActivityConstraint (Priority.HIGH, zero tolerance so gvrp_eval strict > never fails on 1e-6m slack)",
                        Locale.ROOT),
                String.format(
                        Locale.ROOT,
                        "# mapping: objective=fixed + c_km*km + c_h*h + lambda*P*CO2_t (P=%.0f VND/t, w_money=1.0, w_co2=lambda); "
                                + "M0 uses e_ref and kappa=0; M1 uses e_empty=(1-delta)*e_ref and LoadDependentEmissionWiring (kappa=lambda*P*s/1e9); "
                                + "jsprit sets transportTime+waitingTime=c_h/3600 and serviceTime=0 (mirrors GreenVRPCostCalculator), whereas reported money_cost_vnd and gvrp_eval price full route duration (driving+waiting+service per SolutionMetricsCalculator/E-D1); "
                                + "unassigned_penalty=(maxFixed + 2*maxDist*maxCostPerM + 2*maxTime*maxCostPerS)*(11-priority) identical across M0/M1 for same lambda (VND scale; KI-036 raw-metre noise note applies); "
                                + "jsprit FAST_REGRET+REGRET_INSERTION, FINITE fleet, dense matrix (no cluster-first), threads=%d",
                        CARBON_PRICE_VND_PER_TON, cfg.threads)
        );
    }

    private static RunResult solveSingle(
            VnInstance instance,
            List<VehicleTypeSpec> fleetTypes,
            ArmSpec arm,
            long seed,
            int iterations,
            int threads) {

        VehicleRoutingProblem.Builder vrpBuilder = VehicleRoutingProblem.Builder.newInstance()
                .setFleetSize(VehicleRoutingProblem.FleetSize.FINITE)
                .setRoutingCost(new MatrixBasedTransportCosts(instance.matrix));

        Map<String, VehicleTypeSpec> typeByJspritTypeId = new LinkedHashMap<>();
        Map<String, Double> kappaByTypeId = new LinkedHashMap<>();
        Map<String, Double> vehicleMaxDistancesM = new LinkedHashMap<>();
        Map<String, VehicleTypeSpec> typeByVehicleId = new LinkedHashMap<>();

        Location depotLoc = location(0, "0");
        long earliestStart = instance.shiftStartS != null ? instance.shiftStartS : DEFAULT_EARLIEST_START_S;

        double maxCostPerMeter = 0.0;
        double maxCostPerSecond = 0.0;
        double maxFixedCost = 0.0;

        for (VehicleTypeSpec vt : fleetTypes) {
            int scaledCapacity = Math.multiplyExact(vt.capacity, DEMAND_SCALE);
            LoadDependentEmission emissionScaled =
                    new LoadDependentEmission(vt.eRefGPerKm, vt.delta, scaledCapacity);

            double eDist = arm.isM1 ? emissionScaled.eEmpty() : vt.eRefGPerKm;
            double costPerMeter = (vt.costPerKmVnd / 1000.0)
                    + (arm.lambda * CARBON_PRICE_VND_PER_TON * eDist / 1_000_000_000.0);
            double costPerSecond = vt.costPerHourVnd / 3600.0;
            double kappa = arm.isM1 ? emissionScaled.kappa(arm.lambda, CARBON_PRICE_VND_PER_TON) : 0.0;

            String jspritTypeId = "type-" + vt.typeId;
            typeByJspritTypeId.put(jspritTypeId, vt);
            kappaByTypeId.put(jspritTypeId, kappa);

            double vtMaxCostPerM = (vt.costPerKmVnd / 1000.0)
                    + (arm.lambda * CARBON_PRICE_VND_PER_TON * emissionScaled.eFull() / 1_000_000_000.0);
            if (vtMaxCostPerM > maxCostPerMeter) {
                maxCostPerMeter = vtMaxCostPerM;
            }
            if (costPerSecond > maxCostPerSecond) {
                maxCostPerSecond = costPerSecond;
            }
            if (vt.fixedCostVnd > maxFixedCost) {
                maxFixedCost = vt.fixedCostVnd;
            }

            VehicleTypeImpl jspritType = VehicleTypeImpl.Builder.newInstance(jspritTypeId)
                    .addCapacityDimension(0, scaledCapacity)
                    .setFixedCost(vt.fixedCostVnd)
                    .setCostPerDistance(costPerMeter)
                    .setCostPerTransportTime(costPerSecond)
                    .setCostPerWaitingTime(costPerSecond)
                    .setCostPerServiceTime(0.0)
                    .build();

            long latestArrival = resolveLatestArrival(earliestStart, instance.shiftEndS, vt);
            for (int k = 1; k <= vt.count; k++) {
                String vehicleId = vt.typeId + "_" + k;
                typeByVehicleId.put(vehicleId, vt);
                if (vt.maxDistanceKm != null) {
                    vehicleMaxDistancesM.put(vehicleId, vt.maxDistanceKm * 1000.0);
                }
                vrpBuilder.addVehicle(VehicleImpl.Builder.newInstance(vehicleId)
                        .setStartLocation(depotLoc)
                        .setEndLocation(depotLoc)
                        .setType(jspritType)
                        .setReturnToDepot(true)
                        .setEarliestStart(earliestStart)
                        .setLatestArrival(latestArrival)
                        .build());
            }
        }

        Map<String, OrderNode> orderById = new LinkedHashMap<>();
        double totalDemand = 0.0;
        for (OrderNode order : instance.orders) {
            orderById.put(order.id, order);
            totalDemand += order.rawDemand;
            int scaledDemand = (int) Math.round(order.rawDemand * DEMAND_SCALE);

            Service.Builder sb = Service.Builder.newInstance(order.id)
                    .setLocation(location(order.nodeIndex, order.id))
                    .addSizeDimension(0, scaledDemand)
                    .setServiceTime(order.serviceS);

            if (order.twStartS != null && order.twEndS != null) {
                sb.setTimeWindow(TimeWindow.newInstance(order.twStartS, order.twEndS));
            } else if (order.twStartS != null) {
                sb.setTimeWindow(TimeWindow.newInstance(order.twStartS, Double.MAX_VALUE));
            } else if (order.twEndS != null) {
                sb.setTimeWindow(TimeWindow.newInstance(0.0, order.twEndS));
            }
            vrpBuilder.addJob(sb.build());
        }

        VehicleRoutingProblem vrp = vrpBuilder.build();

        double armPenaltyBase = maxFixedCost
                + 2.0 * instance.maxDistMeters * maxCostPerMeter
                + 2.0 * instance.maxTimeSeconds * maxCostPerSecond;

        Jsprit.Builder builder = Jsprit.Builder.newInstance(vrp);
        builder.setRandom(new Random(seed));
        builder.setProperty(Jsprit.Parameter.ITERATIONS, String.valueOf(iterations))
                .setProperty(Jsprit.Parameter.THREADS, String.valueOf(threads))
                .setProperty(Jsprit.Parameter.FAST_REGRET, "true")
                .setProperty(Jsprit.Parameter.CONSTRUCTION, String.valueOf(Jsprit.Construction.REGRET_INSERTION));

        StateManager stateManager = new StateManager(vrp);
        ConstraintManager constraintManager = new ConstraintManager(vrp, stateManager);

        if (!vehicleMaxDistancesM.isEmpty()) {
            constraintManager.addConstraint(
                    new StrictMaxDistanceConstraint(vrp.getTransportCosts(), vehicleMaxDistancesM),
                    ConstraintManager.Priority.HIGH);
        }

        LoadDependentEmissionWiring.WiredComponents wired = LoadDependentEmissionWiring.install(
                builder,
                stateManager,
                constraintManager,
                vrp,
                kappaByTypeId,
                armPenaltyBase);
        builder.setStateAndConstraintManager(stateManager, constraintManager);

        VehicleRoutingAlgorithm algo = builder.buildAlgorithm();
        long t0 = System.nanoTime();
        VehicleRoutingProblemSolution best = Solutions.bestOf(algo.searchSolutions());
        double runtimeSeconds = (System.nanoTime() - t0) / 1_000_000_000.0;

        double objective = wired.objectiveFunction().getCosts(best);

        // Independently recompute all physical, emission, and monetary metrics from stop sequences.
        List<ExtractedRoute> extractedRoutes = new ArrayList<>();
        double totalDistanceMeters = 0.0;
        double totalCo2Em0Kg = 0.0;
        double totalCo2Em1Kg = 0.0;
        double totalFixedVnd = 0.0;
        double totalDistanceCostVnd = 0.0;
        double totalTimeCostVnd = 0.0;
        double deliveredDemand = 0.0;

        for (VehicleRoute route : best.getRoutes()) {
            List<TourActivity> activities = route.getActivities();
            if (activities.isEmpty()) {
                continue;
            }
            String vehicleId = route.getVehicle().getId();
            VehicleTypeSpec vt = typeByVehicleId.get(vehicleId);
            if (vt == null) {
                throw new IllegalStateException("Unknown vehicle in solution: " + vehicleId);
            }
            LoadDependentEmission rawEmission =
                    new LoadDependentEmission(vt.eRefGPerKm, vt.delta, vt.capacity);

            List<String> stops = new ArrayList<>(activities.size());
            double[] rawDemands = new double[activities.size()];
            double[] arcDistancesMeters = new double[activities.size() + 1];
            List<ExtractedLeg> legs = new ArrayList<>(activities.size() + 1);

            int prevIdx = 0;
            double routeDistMeters = 0.0;
            double routeStartS = route.getStart().getEndTime();
            double simClock = routeStartS;

            for (int aIdx = 0; aIdx < activities.size(); aIdx++) {
                TourActivity act = activities.get(aIdx);
                int curIdx = act.getLocation().getIndex();
                String jobId = ((TourActivity.JobActivity) act).getJob().getId();
                OrderNode order = orderById.get(jobId);
                if (order == null) {
                    throw new IllegalStateException("Unknown order id in route: " + jobId);
                }

                double dMeters = instance.distMeters[prevIdx][curIdx];
                double tSecs = instance.timeSeconds[prevIdx][curIdx];
                arcDistancesMeters[aIdx] = dMeters;
                routeDistMeters += dMeters;
                rawDemands[aIdx] = order.rawDemand;
                deliveredDemand += order.rawDemand;
                stops.add(jobId);
                legs.add(new ExtractedLeg(dMeters, tSecs));

                double arrive = simClock + tSecs;
                double wait = order.twStartS != null ? Math.max(0.0, order.twStartS - arrive) : 0.0;
                simClock = arrive + wait + order.serviceS;
                prevIdx = curIdx;
            }

            double returnMeters = instance.distMeters[prevIdx][0];
            double returnSecs = instance.timeSeconds[prevIdx][0];
            arcDistancesMeters[activities.size()] = returnMeters;
            routeDistMeters += returnMeters;
            legs.add(new ExtractedLeg(returnMeters, returnSecs));
            simClock += returnSecs;

            double routeDistKm = routeDistMeters / 1000.0;
            if (vt.maxDistanceKm != null && routeDistKm > vt.maxDistanceKm) {
                throw new IllegalStateException(String.format(
                        Locale.ROOT,
                        "Vehicle %s exceeded max_distance_km: %.6f > %.6f",
                        vehicleId, routeDistKm, vt.maxDistanceKm));
            }

            double routeDurationHours = (simClock - routeStartS) / 3600.0;
            totalDistanceMeters += routeDistMeters;
            totalCo2Em0Kg += (routeDistKm * vt.eRefGPerKm) / 1000.0;
            totalCo2Em1Kg += rawEmission.routeGramsArcForm(arcDistancesMeters, rawDemands) / 1000.0;
            totalFixedVnd += vt.fixedCostVnd;
            totalDistanceCostVnd += routeDistKm * vt.costPerKmVnd;
            totalTimeCostVnd += routeDurationHours * vt.costPerHourVnd;

            String startTimeClock = clockString(Math.round(routeStartS));
            extractedRoutes.add(new ExtractedRoute(vehicleId, vt.typeId, startTimeClock, stops, legs));
        }

        List<String> unassignedIds = new ArrayList<>();
        for (Job job : best.getUnassignedJobs()) {
            unassignedIds.add(job.getId());
        }

        double distanceKm = totalDistanceMeters / 1000.0;
        double moneyCostVnd = totalFixedVnd + totalDistanceCostVnd + totalTimeCostVnd;

        return new RunResult(
                extractedRoutes,
                unassignedIds,
                distanceKm,
                totalCo2Em0Kg,
                totalCo2Em1Kg,
                moneyCostVnd,
                totalFixedVnd,
                totalDistanceCostVnd,
                totalTimeCostVnd,
                deliveredDemand,
                totalDemand,
                objective,
                runtimeSeconds);
    }

    private static long resolveLatestArrival(long earliestStart, Long shiftEndS, VehicleTypeSpec vt) {
        if (vt.maxDurationH != null) {
            if (!Double.isFinite(vt.maxDurationH) || vt.maxDurationH <= 0.0) {
                throw new IllegalArgumentException(
                        "VehicleType " + vt.typeId + " max_duration_h must be > 0, got " + vt.maxDurationH);
            }
            if (vt.maxDurationH > 24.0) {
                throw new IllegalStateException(String.format(
                        Locale.ROOT,
                        "VehicleType %s: max_duration_h=%.1f exceeds 24h guard",
                        vt.typeId, vt.maxDurationH));
            }
            long byDuration = earliestStart + Math.round(vt.maxDurationH * 3600.0);
            return shiftEndS != null ? Math.min(shiftEndS, byDuration) : byDuration;
        }
        if (shiftEndS != null) {
            return shiftEndS;
        }
        return earliestStart + Math.round(DEFAULT_FALLBACK_DURATION_H * 3600.0);
    }

    private static Map<String, Object> buildGvrpBundle(
            VnInstance instance,
            String fleetName,
            List<VehicleTypeSpec> fleetTypes) throws IOException {

        Map<String, Object> root = new TreeMap<>();
        long shiftStart = instance.shiftStartS != null ? instance.shiftStartS : DEFAULT_EARLIEST_START_S;

        Map<String, Object> params = new TreeMap<>();
        params.put("carbon_price_vnd_per_t", CARBON_PRICE_VND_PER_TON);
        params.put("coordinates", "planar");
        params.put("default_shift_start", clockString(shiftStart));
        params.put("emission_model_id", "EM1-load-linear-v1");
        params.put("time_window_mode", "STRICT");
        root.put("params", params);

        Map<String, Object> depot = new TreeMap<>();
        depot.put("id", "0");
        depot.put("lat", 0.0);
        depot.put("lng", 0.0);
        root.put("depots", List.of(depot));

        List<Map<String, Object>> vtList = new ArrayList<>(fleetTypes.size());
        List<Map<String, Object>> vehicles = new ArrayList<>();

        for (VehicleTypeSpec vt : fleetTypes) {
            Map<String, Object> capObj = new TreeMap<>();
            capObj.put("unit", "unit");
            capObj.put("value", (double) vt.capacity);

            Map<String, Object> efObj = new TreeMap<>();
            efObj.put("provenance", "vn-road fleet '" + fleetName + "' type '" + vt.name + "' (id=" + vt.typeId + ")");
            efObj.put("unit", "g_co2_per_km");
            efObj.put("value", vt.eRefGPerKm);

            Map<String, Object> elObj = new TreeMap<>();
            elObj.put("delta", vt.delta);
            elObj.put("provenance", "DESNZ 2025 v1 / instance fleet spec for type '" + vt.name + "'");

            Map<String, Object> vtObj = new TreeMap<>();
            vtObj.put("capacity", capObj);
            vtObj.put("cost_per_hour_vnd", vt.costPerHourVnd);
            vtObj.put("cost_per_km_vnd", vt.costPerKmVnd);
            vtObj.put("emission_factor", efObj);
            vtObj.put("emission_load", elObj);
            vtObj.put("fixed_cost_vnd", vt.fixedCostVnd);
            vtObj.put("id", vt.typeId);
            vtObj.put("max_distance_km", vt.maxDistanceKm);
            vtObj.put("max_duration_h", vt.maxDurationH);
            vtObj.put("skills", List.of());
            vtList.add(vtObj);

            long latestArrival = resolveLatestArrival(shiftStart, instance.shiftEndS, vt);
            String shiftStartClock = clockString(shiftStart);
            String shiftEndClock = clockString(instance.shiftEndS != null ? instance.shiftEndS : latestArrival);

            for (int k = 1; k <= vt.count; k++) {
                Map<String, Object> v = new TreeMap<>();
                v.put("end_depot_id", "0");
                v.put("id", vt.typeId + "_" + k);
                v.put("lez_skills", List.of());
                v.put("shift_end", shiftEndClock);
                v.put("shift_start", shiftStartClock);
                v.put("start_depot_id", "0");
                v.put("vehicle_type_id", vt.typeId);
                vehicles.add(v);
            }
        }
        root.put("vehicle_types", vtList);
        root.put("vehicles", vehicles);

        List<Map<String, Object>> orders = new ArrayList<>(instance.orders.size());
        for (OrderNode order : instance.orders) {
            Map<String, Object> demand = new TreeMap<>();
            demand.put("unit", "unit");
            demand.put("value", order.rawDemand);

            Map<String, Object> o = new TreeMap<>();
            o.put("demand", demand);
            o.put("id", order.id);
            o.put("lat", 0.0);
            o.put("lez_skills", List.of());
            o.put("lng", 0.0);
            o.put("node_index", order.nodeIndex);
            o.put("required_skills", List.of());
            o.put("service_time_s", order.serviceS);
            o.put("tw_end", order.twEndS != null ? clockString(Math.round(order.twEndS)) : null);
            o.put("tw_start", order.twStartS != null ? clockString(Math.round(order.twStartS)) : null);
            orders.add(o);
        }
        root.put("orders", orders);

        root.put("distance_m", toListMatrix(instance.distMeters));
        root.put("time_s", toListMatrix(instance.timeSeconds));
        if (instance.matrixProvenance != null) {
            root.put("matrix_provenance", instance.matrixProvenance);
        }

        String canonicalSha = sha256Hex(CANONICAL_MAPPER.writeValueAsBytes(root));

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("instance_id", instance.instanceId);
        meta.put("fleet", fleetName);
        meta.put("source", instance.source);
        meta.put("notes", List.of(
                "Coordinate-free road-network bundle (lat/lng set to 0.0 privacy placeholders)",
                "Matrices distance_m and time_s come from GraphHopper car+CH via RoadMatrixBuilder",
                "Heterogeneous fleet with per-type e_ref_g_per_km and delta"));
        meta.put("sha256", canonicalSha);

        Map<String, Object> full = new LinkedHashMap<>();
        full.put("meta", meta);
        full.putAll(root);
        return full;
    }

    private static Map<String, Object> buildRouteSetJson(
            VnInstance instance,
            String fleetName,
            List<VehicleTypeSpec> fleetTypes,
            ArmSpec arm,
            long seed,
            int iterations,
            String runId,
            String instanceSha256,
            RunResult res) {

        Map<String, Double> deltaByType = new LinkedHashMap<>();
        for (VehicleTypeSpec vt : fleetTypes) {
            deltaByType.put(vt.typeId, vt.delta);
        }

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("producer", "gvrp-engine-vn-experiment");
        meta.put("producer_version", null);
        meta.put("run_id", runId);
        meta.put("instance", instance.instanceId);
        meta.put("fleet", fleetName);
        meta.put("arm", arm.name);
        meta.put("deltas_by_type", deltaByType);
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
            ro.put("vehicle_type_id", r.vehicleTypeId);
            ro.put("start_time", r.startTime);
            ro.put("stops", r.stops);
            ro.put("legs", legObjs);
            routeObjs.add(ro);
        }

        Map<String, Object> reported = new LinkedHashMap<>();
        reported.put("distance_km", res.distanceKm);
        reported.put("co2_kg", res.co2Em1Kg);
        reported.put("co2_kg_em0", res.co2Em0Kg);
        reported.put("co2_kg_em1", res.co2Em1Kg);
        reported.put("total_cost_vnd", res.moneyCostVnd);
        reported.put("fixed_cost_vnd", res.fixedCostVnd);
        reported.put("distance_cost_vnd", res.distanceCostVnd);
        reported.put("time_cost_vnd", res.timeCostVnd);
        reported.put("vehicles_used", res.routes.size());
        reported.put("served_orders", instance.orders.size() - res.unassignedIds.size());
        reported.put("unserved_orders", res.unassignedIds.size());
        reported.put("delivered_demand", res.deliveredDemand);
        reported.put("total_demand", res.totalDemand);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("meta", meta);
        root.put("leg_units", legUnits);
        root.put("routes", routeObjs);
        root.put("unassigned", res.unassignedIds);
        root.put("reported", reported);
        return root;
    }

    static VnInstance parseInstance(Path path) throws IOException {
        Map<String, Object> root = PRETTY_MAPPER.readValue(
                Files.readString(path, StandardCharsets.UTF_8), MAP_TYPE);

        String instanceId = root.get("instance_id") != null
                ? String.valueOf(root.get("instance_id")).trim()
                : stripExtension(path.getFileName().toString());
        if (instanceId.isEmpty()) {
            throw new IllegalArgumentException("Blank instance_id in " + path);
        }

        Object rawNodesObj = root.get("nodes");
        if (!(rawNodesObj instanceof List<?> rawNodes) || rawNodes.size() < 2) {
            throw new IllegalArgumentException("Instance must have >= 2 nodes (depot + orders): " + path);
        }

        // Privacy guard: reject any node containing coordinate keys without logging values.
        for (int i = 0; i < rawNodes.size(); i++) {
            Object item = rawNodes.get(i);
            if (!(item instanceof Map<?, ?> nodeMap)) {
                throw new IllegalArgumentException("Node at index " + i + " must be an object in " + path);
            }
            for (Object k : nodeMap.keySet()) {
                if (FORBIDDEN_COORD_KEYS.contains(String.valueOf(k).toLowerCase(Locale.ROOT))) {
                    throw new IllegalArgumentException(
                            "Privacy violation: coordinate field '" + k + "' present at node index "
                                    + i + " in " + path.getFileName());
                }
            }
        }

        List<OrderNode> orders = new ArrayList<>(rawNodes.size() - 1);
        Set<String> seenOrderIds = new LinkedHashSet<>();
        for (int i = 1; i < rawNodes.size(); i++) {
            @SuppressWarnings("unchecked")
            Map<String, Object> node = (Map<String, Object>) rawNodes.get(i);
            String orderId = node.get("id") != null ? String.valueOf(node.get("id")) : String.valueOf(i);
            if (!seenOrderIds.add(orderId)) {
                throw new IllegalArgumentException("Duplicate order id '" + orderId + "' in " + path);
            }
            double demand = requireNonNegFinite(node.get("demand"), "nodes[" + i + "].demand");
            double serviceS = requireNonNegFinite(node.get("service_s"), "nodes[" + i + "].service_s");
            Double twStartS = optionalNonNegFinite(node.get("tw_start_s"), "nodes[" + i + "].tw_start_s");
            Double twEndS = optionalNonNegFinite(node.get("tw_end_s"), "nodes[" + i + "].tw_end_s");
            if (twStartS != null && twEndS != null && twEndS < twStartS) {
                throw new IllegalArgumentException(
                        "Invalid time window at node index " + i + ": tw_end_s < tw_start_s");
            }
            orders.add(new OrderNode(i, orderId, demand, serviceS, twStartS, twEndS));
        }

        int nTotal = rawNodes.size();
        double[][] distMeters = parseMatrix(root.get("distance_m"), nTotal, "distance_m");
        double[][] timeSeconds = parseMatrix(root.get("time_s"), nTotal, "time_s");

        double maxDistMeters = 0.0;
        double maxTimeSeconds = 0.0;
        for (int i = 0; i < nTotal; i++) {
            for (int j = 0; j < nTotal; j++) {
                if (i == j) {
                    continue;
                }
                if (distMeters[i][j] > maxDistMeters) {
                    maxDistMeters = distMeters[i][j];
                }
                if (timeSeconds[i][j] > maxTimeSeconds) {
                    maxTimeSeconds = timeSeconds[i][j];
                }
            }
        }

        Object rawFleetsObj = root.get("fleets");
        if (!(rawFleetsObj instanceof Map<?, ?> rawFleets) || rawFleets.isEmpty()) {
            throw new IllegalArgumentException("Instance must contain non-empty 'fleets' map: " + path);
        }
        Map<String, List<VehicleTypeSpec>> fleets = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : rawFleets.entrySet()) {
            String fleetName = String.valueOf(entry.getKey());
            if (!(entry.getValue() instanceof List<?> rawTypes) || rawTypes.isEmpty()) {
                throw new IllegalArgumentException("Fleet '" + fleetName + "' must be a non-empty list");
            }
            List<VehicleTypeSpec> parsedTypes = new ArrayList<>(rawTypes.size());
            Set<String> seenTypeIds = new LinkedHashSet<>();
            for (int t = 0; t < rawTypes.size(); t++) {
                if (!(rawTypes.get(t) instanceof Map<?, ?> rawVt)) {
                    throw new IllegalArgumentException("Invalid vehicle type entry in fleet " + fleetName);
                }
                VehicleTypeSpec vt = parseVehicleType(rawVt, fleetName + "[" + t + "]");
                if (!seenTypeIds.add(vt.typeId)) {
                    throw new IllegalArgumentException(
                            "Duplicate type_id '" + vt.typeId + "' in fleet " + fleetName);
                }
                parsedTypes.add(vt);
            }
            fleets.put(fleetName, List.copyOf(parsedTypes));
        }

        Long shiftStartS = null;
        Long shiftEndS = null;
        if (root.get("shift") instanceof Map<?, ?> shiftMap) {
            Double ss = optionalNonNegFinite(shiftMap.get("start_s"), "shift.start_s");
            Double se = optionalNonNegFinite(shiftMap.get("end_s"), "shift.end_s");
            if (ss != null) {
                shiftStartS = Math.round(ss);
            }
            if (se != null) {
                shiftEndS = Math.round(se);
            }
            if (shiftStartS != null && shiftEndS != null && shiftEndS < shiftStartS) {
                throw new IllegalArgumentException("Invalid shift: end_s < start_s");
            }
        }

        return new VnInstance(
                instanceId,
                root.get("source"),
                List.copyOf(orders),
                Map.copyOf(fleets),
                shiftStartS,
                shiftEndS,
                distMeters,
                timeSeconds,
                new DenseCostMatrix(distMeters, timeSeconds),
                maxDistMeters,
                maxTimeSeconds,
                root.get("matrix_provenance"));
    }

    private static VehicleTypeSpec parseVehicleType(Map<?, ?> raw, String where) {
        String typeId = requireString(raw.get("type_id"), where + ".type_id");
        String name = raw.get("name") != null ? String.valueOf(raw.get("name")) : typeId;
        int count = requirePositiveInt(raw.get("count"), where + ".count");
        int capacity = requirePositiveInt(raw.get("capacity"), where + ".capacity");
        double fixedCost = requireNonNegFinite(raw.get("fixed_cost_vnd"), where + ".fixed_cost_vnd");
        double costPerKm = requireNonNegFinite(raw.get("cost_per_km_vnd"), where + ".cost_per_km_vnd");
        double costPerHour = requireNonNegFinite(raw.get("cost_per_hour_vnd"), where + ".cost_per_hour_vnd");
        Double maxDurationH = optionalPositiveFinite(raw.get("max_duration_h"), where + ".max_duration_h");
        Double maxDistanceKm = optionalPositiveFinite(raw.get("max_distance_km"), where + ".max_distance_km");
        double eRef = requireNonNegFinite(raw.get("e_ref_g_per_km"), where + ".e_ref_g_per_km");
        double delta = requireNonNegFinite(raw.get("delta"), where + ".delta");
        if (delta >= 1.0) {
            throw new IllegalArgumentException(where + ".delta must be in [0, 1), got " + delta);
        }
        return new VehicleTypeSpec(
                typeId, name, count, capacity,
                fixedCost, costPerKm, costPerHour,
                maxDurationH, maxDistanceKm, eRef, delta);
    }

    private static double[][] parseMatrix(Object raw, int n, String field) {
        if (!(raw instanceof List<?> rows) || rows.size() != n) {
            throw new IllegalArgumentException("Matrix '" + field + "' must have " + n + " rows");
        }
        double[][] out = new double[n][n];
        for (int i = 0; i < n; i++) {
            if (!(rows.get(i) instanceof List<?> cols) || cols.size() != n) {
                throw new IllegalArgumentException(
                        "Matrix '" + field + "' row " + i + " must have " + n + " columns");
            }
            for (int j = 0; j < n; j++) {
                out[i][j] = requireNonNegFinite(cols.get(j), field + "[" + i + "][" + j + "]");
            }
        }
        return out;
    }

    private static List<List<Double>> toListMatrix(double[][] arr) {
        List<List<Double>> outer = new ArrayList<>(arr.length);
        for (double[] row : arr) {
            List<Double> inner = new ArrayList<>(row.length);
            for (double v : row) {
                inner.add(v);
            }
            outer.add(inner);
        }
        return outer;
    }

    private static String summarizeDeltaLabel(List<VehicleTypeSpec> types) {
        Set<String> formatted = new LinkedHashSet<>();
        for (VehicleTypeSpec vt : types) {
            formatted.add(formatNumber(vt.delta));
        }
        return formatted.size() == 1 ? formatted.iterator().next() : "hetero";
    }

    private static List<ArmSpec> buildArms(List<Double> lambdas) {
        List<ArmSpec> arms = new ArrayList<>(lambdas.size() * 2);
        for (double lam : lambdas) {
            String tag = formatNumber(lam);
            arms.add(new ArmSpec("M0_MIX_l" + tag, false, lam));
            arms.add(new ArmSpec("M1_MIX_l" + tag, true, lam));
        }
        return arms;
    }

    private static String requireString(Object raw, String field) {
        if (raw == null || String.valueOf(raw).isBlank()) {
            throw new IllegalArgumentException("Missing required string '" + field + "'");
        }
        return String.valueOf(raw).trim();
    }

    private static int requirePositiveInt(Object raw, String field) {
        if (!(raw instanceof Number num)) {
            throw new IllegalArgumentException("Missing integer '" + field + "'");
        }
        double v = num.doubleValue();
        if (!Double.isFinite(v) || v != Math.rint(v) || v <= 0.0 || v > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Expected positive integer for '" + field + "', got " + v);
        }
        return (int) Math.rint(v);
    }

    private static double requireNonNegFinite(Object raw, String field) {
        if (!(raw instanceof Number num)) {
            throw new IllegalArgumentException("Missing number '" + field + "'");
        }
        double v = num.doubleValue();
        if (!Double.isFinite(v) || v < 0.0) {
            throw new IllegalArgumentException("Expected finite >= 0 for '" + field + "', got " + v);
        }
        return v;
    }

    private static Double optionalNonNegFinite(Object raw, String field) {
        if (raw == null) {
            return null;
        }
        return requireNonNegFinite(raw, field);
    }

    private static Double optionalPositiveFinite(Object raw, String field) {
        if (raw == null) {
            return null;
        }
        double v = requireNonNegFinite(raw, field);
        if (v <= 0.0) {
            throw new IllegalArgumentException("Expected > 0 for '" + field + "', got " + v);
        }
        return v;
    }

    private static Location location(int index, String id) {
        return Location.Builder.newInstance().setId(id).setIndex(index).build();
    }

    private static String clockString(long totalSeconds) {
        if (totalSeconds < 0) {
            throw new IllegalArgumentException("Negative clock seconds: " + totalSeconds);
        }
        long hours = totalSeconds / 3600L;
        long mins = (totalSeconds % 3600L) / 60L;
        long secs = totalSeconds % 60L;
        return String.format(Locale.ROOT, "%02d:%02d:%02d", hours, mins, secs);
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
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

    static CliConfig parseArgs(String[] args) {
        List<Path> instances = new ArrayList<>();
        List<String> fleets = new ArrayList<>();
        List<Double> lambdas = null;
        List<Long> seeds = null;
        int iterations = DEFAULT_ITERATIONS;
        int threads = DEFAULT_THREADS;
        Path outDir = Path.of("target", "vn", "out");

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
                case "--fleet", "--fleets" -> {
                    String val = requireArg(args, ++i, flag);
                    for (String tok : val.split(",")) {
                        if (!tok.isBlank()) {
                            fleets.add(tok.trim());
                        }
                    }
                }
                case "--lambdas" -> lambdas = parseLambdas(requireArg(args, ++i, flag));
                case "--seeds" -> seeds = parseSeeds(requireArg(args, ++i, flag));
                case "--iterations" -> iterations = Integer.parseInt(requireArg(args, ++i, flag));
                case "--threads" -> threads = Integer.parseInt(requireArg(args, ++i, flag));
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
            throw new IllegalArgumentException("At least one instance JSON path is required (--instances)");
        }
        if (fleets.isEmpty()) {
            throw new IllegalArgumentException("At least one fleet name is required (--fleet)");
        }
        if (iterations <= 0) {
            throw new IllegalArgumentException("--iterations must be > 0, got " + iterations);
        }
        if (threads <= 0) {
            throw new IllegalArgumentException("--threads must be > 0, got " + threads);
        }
        if (lambdas == null) {
            lambdas = DEFAULT_LAMBDAS;
        }
        if (seeds == null) {
            seeds = List.of(1L, 2L, 3L, 4L, 5L);
        }
        return new CliConfig(instances, fleets, lambdas, seeds, iterations, threads, outDir);
    }

    private static String requireArg(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[idx];
    }

    private static List<Double> parseLambdas(String spec) {
        List<Double> out = new ArrayList<>();
        for (String raw : spec.split(",")) {
            String tok = raw.trim();
            if (!tok.isEmpty()) {
                double lam = Double.parseDouble(tok);
                if (!Double.isFinite(lam) || lam < 0.0) {
                    throw new IllegalArgumentException("Invalid lambda: " + tok);
                }
                out.add(lam);
            }
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException("No lambdas parsed from: " + spec);
        }
        return out;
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

    private static void printUsage() {
        System.out.println("Usage: VnRoadEmissionExperiment --instances <path[,path...]> --fleet <name[,name...]> "
                + "[--lambdas 1,100,1000] [--seeds 1..5] [--iterations 2000] [--threads 1] [--out <dir>]");
    }

    /**
     * Mirrors {@code OptimizationService.MaxDistanceConstraint} with zero slack so that
     * {@code gvrp_eval}'s strict {@code distance_km > max_distance_km} check is always respected.
     */
    private static final class StrictMaxDistanceConstraint implements HardActivityConstraint {
        private final VehicleRoutingTransportCosts costs;
        private final Map<String, Double> vehicleMaxDistancesM;

        StrictMaxDistanceConstraint(
                VehicleRoutingTransportCosts costs,
                Map<String, Double> vehicleMaxDistancesM) {
            this.costs = Objects.requireNonNull(costs);
            this.vehicleMaxDistancesM = Objects.requireNonNull(vehicleMaxDistancesM);
        }

        @Override
        public ConstraintsStatus fulfilled(
                JobInsertionContext context,
                TourActivity prevAct,
                TourActivity newAct,
                TourActivity nextAct,
                double departureTime) {
            var vehicle = context.getNewVehicle();
            Double limitMeters = vehicleMaxDistancesM.get(vehicle.getId());
            if (limitMeters == null) {
                return ConstraintsStatus.FULFILLED;
            }

            double distance = 0.0;
            Location previous = vehicle.getStartLocation();
            boolean inserted = false;
            for (TourActivity activity : context.getRoute().getActivities()) {
                if (activity == nextAct) {
                    distance += costs.getDistance(previous, newAct.getLocation(), departureTime, vehicle);
                    previous = newAct.getLocation();
                    inserted = true;
                }
                distance += costs.getDistance(previous, activity.getLocation(), departureTime, vehicle);
                previous = activity.getLocation();
            }
            if (!inserted) {
                distance += costs.getDistance(previous, newAct.getLocation(), departureTime, vehicle);
                previous = newAct.getLocation();
            }
            if (vehicle.isReturnToDepot()) {
                distance += costs.getDistance(previous, vehicle.getEndLocation(), departureTime, vehicle);
            }
            return Double.isFinite(distance) && distance <= limitMeters
                    ? ConstraintsStatus.FULFILLED
                    : ConstraintsStatus.NOT_FULFILLED;
        }
    }

    record CliConfig(
            List<Path> instancePaths,
            List<String> fleetNames,
            List<Double> lambdas,
            List<Long> seeds,
            int iterations,
            int threads,
            Path outDir) {
    }

    private record ArmSpec(String name, boolean isM1, double lambda) {
    }

    private record OrderNode(
            int nodeIndex,
            String id,
            double rawDemand,
            double serviceS,
            Double twStartS,
            Double twEndS) {
    }

    private record VehicleTypeSpec(
            String typeId,
            String name,
            int count,
            int capacity,
            double fixedCostVnd,
            double costPerKmVnd,
            double costPerHourVnd,
            Double maxDurationH,
            Double maxDistanceKm,
            double eRefGPerKm,
            double delta) {
    }

    static final class VnInstance {
        final String instanceId;
        final Object source;
        final List<OrderNode> orders;
        final Map<String, List<VehicleTypeSpec>> fleets;
        final Long shiftStartS;
        final Long shiftEndS;
        final double[][] distMeters;
        final double[][] timeSeconds;
        final DenseCostMatrix matrix;
        final double maxDistMeters;
        final double maxTimeSeconds;
        final Object matrixProvenance;

        VnInstance(
                String instanceId,
                Object source,
                List<OrderNode> orders,
                Map<String, List<VehicleTypeSpec>> fleets,
                Long shiftStartS,
                Long shiftEndS,
                double[][] distMeters,
                double[][] timeSeconds,
                DenseCostMatrix matrix,
                double maxDistMeters,
                double maxTimeSeconds,
                Object matrixProvenance) {
            this.instanceId = instanceId;
            this.source = source;
            this.orders = orders;
            this.fleets = fleets;
            this.shiftStartS = shiftStartS;
            this.shiftEndS = shiftEndS;
            this.distMeters = distMeters;
            this.timeSeconds = timeSeconds;
            this.matrix = matrix;
            this.maxDistMeters = maxDistMeters;
            this.maxTimeSeconds = maxTimeSeconds;
            this.matrixProvenance = matrixProvenance;
        }
    }

    private record ExtractedLeg(double distanceMeters, double timeSeconds) {
    }

    private record ExtractedRoute(
            String vehicleId,
            String vehicleTypeId,
            String startTime,
            List<String> stops,
            List<ExtractedLeg> legs) {
    }

    private record RunResult(
            List<ExtractedRoute> routes,
            List<String> unassignedIds,
            double distanceKm,
            double co2Em0Kg,
            double co2Em1Kg,
            double moneyCostVnd,
            double fixedCostVnd,
            double distanceCostVnd,
            double timeCostVnd,
            double deliveredDemand,
            double totalDemand,
            double objective,
            double runtimeSeconds) {
    }
}
