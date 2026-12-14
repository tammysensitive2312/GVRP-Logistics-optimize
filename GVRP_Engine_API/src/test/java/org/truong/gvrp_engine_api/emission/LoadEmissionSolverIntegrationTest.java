package org.truong.gvrp_engine_api.emission;

import com.graphhopper.jsprit.core.algorithm.VehicleRoutingAlgorithm;
import com.graphhopper.jsprit.core.algorithm.box.Jsprit;
import com.graphhopper.jsprit.core.algorithm.state.StateManager;
import com.graphhopper.jsprit.core.problem.Location;
import com.graphhopper.jsprit.core.problem.VehicleRoutingProblem;
import com.graphhopper.jsprit.core.problem.constraint.ConstraintManager;
import com.graphhopper.jsprit.core.problem.job.Job;
import com.graphhopper.jsprit.core.problem.job.Service;
import com.graphhopper.jsprit.core.problem.misc.JobInsertionContext;
import com.graphhopper.jsprit.core.problem.solution.VehicleRoutingProblemSolution;
import com.graphhopper.jsprit.core.problem.solution.route.VehicleRoute;
import com.graphhopper.jsprit.core.problem.solution.route.activity.TourActivity;
import com.graphhopper.jsprit.core.problem.vehicle.VehicleImpl;
import com.graphhopper.jsprit.core.problem.vehicle.VehicleTypeImpl;
import com.graphhopper.jsprit.core.util.Solutions;
import org.junit.jupiter.api.Test;
import org.truong.gvrp_engine_api.distance_matrix.MatrixBasedTransportCosts;
import org.truong.gvrp_engine_api.utils.AppConstant;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class LoadEmissionSolverIntegrationTest {

    private static MatrixBasedTransportCosts buildEuclideanMatrixCosts(List<Location> locations) {
        int n = locations.size();
        double[][] dist = new double[n][n];
        double[][] time = new double[n][n];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                double dx = locations.get(i).getCoordinate().getX() - locations.get(j).getCoordinate().getX();
                double dy = locations.get(i).getCoordinate().getY() - locations.get(j).getCoordinate().getY();
                double d = Math.hypot(dx, dy);
                dist[i][j] = d;
                time[i][j] = d / 10.0; // 10 m/s
            }
        }
        return new MatrixBasedTransportCosts(dist, time);
    }

    @Test
    void T2_insertionDeltaMatchesBruteForceIncludingStartEndAndEmptyRoute() {
        Random rng = new Random(42L);
        List<Location> locations = new ArrayList<>();
        locations.add(Location.Builder.newInstance().setId("depot").setIndex(0).setCoordinate(
                com.graphhopper.jsprit.core.util.Coordinate.newInstance(0.0, 0.0)).build());
        for (int i = 1; i <= 9; i++) {
            double x = -5000.0 + rng.nextDouble() * 10_000.0;
            double y = -5000.0 + rng.nextDouble() * 10_000.0;
            locations.add(Location.Builder.newInstance().setId("c" + i).setIndex(i).setCoordinate(
                    com.graphhopper.jsprit.core.util.Coordinate.newInstance(x, y)).build());
        }
        MatrixBasedTransportCosts transportCosts = buildEuclideanMatrixCosts(locations);

        int capacity = 10_000;
        LoadDependentEmission emission = new LoadDependentEmission(350.0, 0.124, capacity);
        double co2Weight = 0.3;
        double costWeight = 0.7;
        double kappa = emission.kappa(co2Weight, AppConstant.CARBON_PRICE_PER_TON);
        double eEmptyPerMeter = costWeight * 5.0 + co2Weight * emission.eEmpty() * AppConstant.CARBON_PRICE_PER_TON / 1e9;

        VehicleTypeImpl vehicleType = VehicleTypeImpl.Builder.newInstance("type-1")
                .addCapacityDimension(0, capacity)
                .setCostPerDistance(eEmptyPerMeter)
                .setCostPerTransportTime(costWeight * 0.02)
                .setFixedCost(costWeight * 100_000.0)
                .build();

        VehicleImpl vehicle = VehicleImpl.Builder.newInstance("v1")
                .setStartLocation(locations.get(0))
                .setEndLocation(locations.get(0))
                .setReturnToDepot(true)
                .setType(vehicleType)
                .build();

        List<Service> services = new ArrayList<>();
        VehicleRoutingProblem.Builder vrpBuilder = VehicleRoutingProblem.Builder.newInstance()
                .addVehicle(vehicle)
                .setRoutingCost(transportCosts)
                .setFleetSize(VehicleRoutingProblem.FleetSize.FINITE);

        for (int i = 1; i <= 9; i++) {
            int size = 50 + rng.nextInt(400);
            Service s = Service.Builder.newInstance("s" + i)
                    .setLocation(locations.get(i))
                    .addSizeDimension(0, size)
                    .build();
            services.add(s);
            vrpBuilder.addJob(s);
        }

        VehicleRoutingProblem vrp = vrpBuilder.build();
        Map<String, Double> kappaMap = Map.of("type-1", kappa);

        StateManager stateManager = new StateManager(vrp);
        ConstraintManager constraintManager = new ConstraintManager(vrp, stateManager);
        Jsprit.Builder algBuilder = Jsprit.Builder.newInstance(vrp);
        LoadDependentEmissionWiring.WiredComponents wired = LoadDependentEmissionWiring.install(
                algBuilder, stateManager, constraintManager, vrp, kappaMap, 20_000.0);
        LoadEmissionInsertionCost insertionCost = wired.insertionCost();
        LoadAwareSolutionCostCalculator calculator = wired.objectiveFunction();

        // Build a 4-stop route using vrp.getJobActivityFactory() so activity indices are populated.
        List<Service> routed = services.subList(0, 4);
        List<Service> unrouted = services.subList(4, 9);

        VehicleRoute.Builder routeBuilder = VehicleRoute.Builder.newInstance(vehicle)
                .setJobActivityFactory(vrp.getJobActivityFactory());
        for (Service s : routed) {
            routeBuilder.addService(s);
        }
        VehicleRoute route = routeBuilder.build();
        stateManager.reCalculateStates(route);

        double loadBefore = calculator.routeLoadCost(route);
        double totalBefore = calculator.getCosts(new VehicleRoutingProblemSolution(List.of(route), 0.0));

        for (Service candidate : unrouted) {
            TourActivity newAct = vrp.getActivities(candidate).get(0);
            JobInsertionContext insertionContext = new JobInsertionContext(route, candidate, vehicle, null, 0.0);

            for (int pos = 0; pos <= routed.size(); pos++) {
                TourActivity prevAct = pos == 0 ? route.getStart() : route.getActivities().get(pos - 1);
                TourActivity nextAct = pos == routed.size() ? route.getEnd() : route.getActivities().get(pos);

                double delta = insertionCost.getCosts(insertionContext, prevAct, newAct, nextAct, 0.0);

                // Rebuild route with candidate inserted at pos
                VehicleRoute.Builder afterBuilder = VehicleRoute.Builder.newInstance(vehicle)
                        .setJobActivityFactory(vrp.getJobActivityFactory());
                for (int idx = 0; idx <= routed.size(); idx++) {
                    if (idx == pos) {
                        afterBuilder.addService(candidate);
                    }
                    if (idx < routed.size()) {
                        afterBuilder.addService(routed.get(idx));
                    }
                }
                VehicleRoute routeAfter = afterBuilder.build();

                double loadAfter = calculator.routeLoadCost(routeAfter);
                double expectedLoadDelta = loadAfter - loadBefore;
                double scale = Math.max(1.0, Math.abs(expectedLoadDelta));
                assertEquals(expectedLoadDelta, delta, 1e-9 * scale,
                        "Mismatch at pos=" + pos + " for job=" + candidate.getId());

                // Also verify against full objective difference minus base transport cost delta
                double totalAfter = calculator.getCosts(new VehicleRoutingProblemSolution(List.of(routeAfter), 0.0));
                double transportDelta =
                        transportCosts.getTransportCost(prevAct.getLocation(), newAct.getLocation(), 0.0, null, vehicle)
                                + transportCosts.getTransportCost(newAct.getLocation(), nextAct.getLocation(), 0.0, null, vehicle)
                                - transportCosts.getTransportCost(prevAct.getLocation(), nextAct.getLocation(), 0.0, null, vehicle);
                double fullObjectiveDeltaMinusBase = (totalAfter - totalBefore) - transportDelta;
                assertEquals(fullObjectiveDeltaMinusBase, delta, 1e-9 * Math.max(1.0, Math.abs(fullObjectiveDeltaMinusBase)),
                        "Full objective delta mismatch at pos=" + pos + " for job=" + candidate.getId());
            }
        }

        // Empty route check
        VehicleRoute emptyRoute = VehicleRoute.emptyRoute();
        stateManager.reCalculateStates(emptyRoute);
        for (Service candidate : unrouted) {
            TourActivity newAct = vrp.getActivities(candidate).get(0);
            VehicleRoute emptyWithVehicle = VehicleRoute.Builder.newInstance(vehicle)
                    .setJobActivityFactory(vrp.getJobActivityFactory())
                    .build();
            JobInsertionContext ctx = new JobInsertionContext(emptyRoute, candidate, vehicle, null, 0.0);
            double delta = insertionCost.getCosts(ctx, emptyWithVehicle.getStart(), newAct, emptyWithVehicle.getEnd(), 0.0);

            VehicleRoute oneStopRoute = VehicleRoute.Builder.newInstance(vehicle)
                    .setJobActivityFactory(vrp.getJobActivityFactory())
                    .addService(candidate)
                    .build();
            double expected = calculator.routeLoadCost(oneStopRoute);
            assertEquals(expected, delta, 1e-9 * Math.max(1.0, Math.abs(expected)));
        }

        // Missing vehicle type id throws
        VehicleTypeImpl unknownType = VehicleTypeImpl.Builder.newInstance("type-unknown")
                .addCapacityDimension(0, capacity).build();
        VehicleImpl unknownVehicle = VehicleImpl.Builder.newInstance("v-unknown")
                .setStartLocation(locations.get(0)).setType(unknownType).build();
        TourActivity someAct = vrp.getActivities(unrouted.get(0)).get(0);
        JobInsertionContext badCtx = new JobInsertionContext(emptyRoute, unrouted.get(0), unknownVehicle, null, 0.0);
        assertThrows(IllegalArgumentException.class, () ->
                insertionCost.getCosts(badCtx, route.getStart(), someAct, route.getEnd(), 0.0));
        VehicleRoute badRoute = VehicleRoute.Builder.newInstance(unknownVehicle)
                .setJobActivityFactory(vrp.getJobActivityFactory()).addService(unrouted.get(0)).build();
        assertThrows(IllegalArgumentException.class, () ->
                calculator.getCosts(new VehicleRoutingProblemSolution(List.of(badRoute), 0.0)));
    }

    @Test
    void T3_deltaZeroReducesToM0() {
        List<Location> locations = new ArrayList<>();
        double[][] coords = {
                {0, 0}, {1000, 0}, {2500, 500}, {0, 1500}, {-1200, 800}, {3000, -1000}
        };
        for (int i = 0; i < coords.length; i++) {
            locations.add(Location.Builder.newInstance().setId("l" + i).setIndex(i)
                    .setCoordinate(com.graphhopper.jsprit.core.util.Coordinate.newInstance(coords[i][0], coords[i][1]))
                    .build());
        }
        MatrixBasedTransportCosts costs = buildEuclideanMatrixCosts(locations);

        LoadDependentEmission truckEm = new LoadDependentEmission(350.0, 0.0, 50_000);
        LoadDependentEmission vanEm = new LoadDependentEmission(190.0, 0.0, 8_740);
        double wC = 0.7;
        double wE = 0.3;

        VehicleTypeImpl truckType = VehicleTypeImpl.Builder.newInstance("type-1")
                .addCapacityDimension(0, truckEm.capacity())
                .setCostPerDistance(wC * 8.0 + wE * truckEm.eRef() * AppConstant.CARBON_PRICE_PER_TON / 1e9)
                .setCostPerTransportTime(wC * 0.03)
                .setFixedCost(wC * 200_000.0)
                .build();
        VehicleTypeImpl vanType = VehicleTypeImpl.Builder.newInstance("type-2")
                .addCapacityDimension(0, vanEm.capacity())
                .setCostPerDistance(wC * 4.0 + wE * vanEm.eRef() * AppConstant.CARBON_PRICE_PER_TON / 1e9)
                .setCostPerTransportTime(wC * 0.02)
                .setFixedCost(wC * 80_000.0)
                .build();

        VehicleImpl truck = VehicleImpl.Builder.newInstance("v1")
                .setStartLocation(locations.get(0)).setType(truckType).build();
        VehicleImpl van = VehicleImpl.Builder.newInstance("v2")
                .setStartLocation(locations.get(0)).setType(vanType).build();

        Service s1 = Service.Builder.newInstance("s1").setLocation(locations.get(1)).addSizeDimension(0, 200).setPriority(1).build();
        Service s2 = Service.Builder.newInstance("s2").setLocation(locations.get(2)).addSizeDimension(0, 300).setPriority(2).build();
        Service s3 = Service.Builder.newInstance("s3").setLocation(locations.get(3)).addSizeDimension(0, 150).setPriority(3).build();
        Service s4 = Service.Builder.newInstance("s4").setLocation(locations.get(4)).addSizeDimension(0, 250).setPriority(5).build();
        Service s5 = Service.Builder.newInstance("s5").setLocation(locations.get(5)).addSizeDimension(0, 400).setPriority(4).build();

        VehicleRoutingProblem vrp = VehicleRoutingProblem.Builder.newInstance()
                .addVehicle(truck).addVehicle(van)
                .addJob(s1).addJob(s2).addJob(s3).addJob(s4).addJob(s5)
                .setRoutingCost(costs)
                .setFleetSize(VehicleRoutingProblem.FleetSize.FINITE)
                .build();

        VehicleRoute r1 = VehicleRoute.Builder.newInstance(truck).setJobActivityFactory(vrp.getJobActivityFactory())
                .addService(s1).addService(s2).build();
        VehicleRoute r2 = VehicleRoute.Builder.newInstance(van).setJobActivityFactory(vrp.getJobActivityFactory())
                .addService(s3).addService(s4).build();
        VehicleRoutingProblemSolution solution = new VehicleRoutingProblemSolution(List.of(r1, r2), 0.0);
        solution.getUnassignedJobs().add(s5);

        double maxCosts = 5000.0;
        double penaltyBase = 2.0 * maxCosts;
        Map<String, Double> kappas = Map.of(
                "type-1", truckEm.kappa(wE, AppConstant.CARBON_PRICE_PER_TON),
                "type-2", vanEm.kappa(wE, AppConstant.CARBON_PRICE_PER_TON));
        assertEquals(0.0, kappas.get("type-1"), 0.0);
        assertEquals(0.0, kappas.get("type-2"), 0.0);

        LoadAwareSolutionCostCalculator m1Calc = new LoadAwareSolutionCostCalculator(vrp, kappas, penaltyBase);

        // Plain jsprit 1.8 default objective formula (Jsprit.java:762-792)
        double plainM0Cost = 0.0;
        for (VehicleRoute route : solution.getRoutes()) {
            plainM0Cost += route.getVehicle().getType().getVehicleCostParams().fix;
            TourActivity prev = route.getStart();
            for (TourActivity act : route.getActivities()) {
                plainM0Cost += vrp.getTransportCosts().getTransportCost(
                        prev.getLocation(), act.getLocation(), prev.getEndTime(), route.getDriver(), route.getVehicle());
                plainM0Cost += vrp.getActivityCosts().getActivityCost(
                        act, act.getArrTime(), route.getDriver(), route.getVehicle());
                prev = act;
            }
            plainM0Cost += vrp.getTransportCosts().getTransportCost(
                    prev.getLocation(), route.getEnd().getLocation(), prev.getEndTime(), route.getDriver(), route.getVehicle());
        }
        for (Job j : solution.getUnassignedJobs()) {
            plainM0Cost += maxCosts * 2.0 * (11 - j.getPriority());
        }

        assertEquals(plainM0Cost, m1Calc.getCosts(solution), 1e-12 * Math.max(1.0, plainM0Cost));
    }

    @Test
    void T5_jspritFindsBruteForceOptimumSmall() {
        // 6 customers arranged on a circle of radius 2000 m around depot (0, 0).
        // Under symmetric distances, every perimeter tour has equal M0 distance/cost,
        // while M1 strictly prefers serving the heavy wing first before the light wing.
        List<Location> locations = new ArrayList<>();
        locations.add(Location.Builder.newInstance().setId("depot").setIndex(0)
                .setCoordinate(com.graphhopper.jsprit.core.util.Coordinate.newInstance(0.0, 0.0)).build());
        double radius = 2000.0;
        int[] sizes = {20, 20, 20, 1500, 1500, 1500}; // c1..c3 light, c4..c6 heavy
        for (int i = 0; i < 6; i++) {
            double angle = Math.toRadians(i * 60.0);
            locations.add(Location.Builder.newInstance().setId("c" + (i + 1)).setIndex(i + 1)
                    .setCoordinate(com.graphhopper.jsprit.core.util.Coordinate.newInstance(
                            radius * Math.cos(angle), radius * Math.sin(angle)))
                    .build());
        }
        MatrixBasedTransportCosts costs = buildEuclideanMatrixCosts(locations);

        int capacity = 10_000;
        double eRef = 350.0;
        double delta = 0.246;
        double wC = AppConstant.EPSILON;
        double wE = 1.0 - wC;
        LoadDependentEmission emission = new LoadDependentEmission(eRef, delta, capacity);
        double kappa = emission.kappa(wE, AppConstant.CARBON_PRICE_PER_TON);
        double perMeterM1 = wC * 5.0 + wE * emission.eEmpty() * AppConstant.CARBON_PRICE_PER_TON / 1e9;
        double perMeterM0 = wC * 5.0 + wE * eRef * AppConstant.CARBON_PRICE_PER_TON / 1e9;

        VehicleTypeImpl m1Type = VehicleTypeImpl.Builder.newInstance("type-1")
                .addCapacityDimension(0, capacity)
                .setCostPerDistance(perMeterM1)
                .setCostPerTransportTime(0.0)
                .setFixedCost(0.0)
                .build();
        VehicleImpl vehicle = VehicleImpl.Builder.newInstance("v1")
                .setStartLocation(locations.get(0))
                .setEndLocation(locations.get(0))
                .setReturnToDepot(true)
                .setType(m1Type)
                .build();

        List<Service> services = new ArrayList<>();
        VehicleRoutingProblem.Builder vrpBuilder = VehicleRoutingProblem.Builder.newInstance()
                .addVehicle(vehicle)
                .setRoutingCost(costs)
                .setFleetSize(VehicleRoutingProblem.FleetSize.FINITE);
        for (int i = 0; i < 6; i++) {
            Service s = Service.Builder.newInstance("c" + (i + 1))
                    .setLocation(locations.get(i + 1))
                    .addSizeDimension(0, sizes[i])
                    .build();
            services.add(s);
            vrpBuilder.addJob(s);
        }
        VehicleRoutingProblem vrp = vrpBuilder.build();

        // Enumerate all 6! = 720 permutations for M1 and M0
        List<int[]> perms = new ArrayList<>(720);
        permute(new int[]{0, 1, 2, 3, 4, 5}, 0, perms);
        assertEquals(720, perms.size());

        double bestM1Cost = Double.POSITIVE_INFINITY;
        int[] bestM1Order = null;
        double bestM0Cost = Double.POSITIVE_INFINITY;
        int[] bestM0Order = null;

        for (int[] order : perms) {
            double totalDist = 0.0;
            double weightedArrival = 0.0;
            int prevIdx = 0;
            for (int custPos : order) {
                int locIdx = custPos + 1;
                totalDist += costs.getDistance(locations.get(prevIdx), locations.get(locIdx), 0.0, vehicle);
                weightedArrival += (double) sizes[custPos] * totalDist;
                prevIdx = locIdx;
            }
            totalDist += costs.getDistance(locations.get(prevIdx), locations.get(0), 0.0, vehicle);

            double m1Obj = perMeterM1 * totalDist + kappa * weightedArrival;
            double m0Obj = perMeterM0 * totalDist;
            if (m1Obj < bestM1Cost) {
                bestM1Cost = m1Obj;
                bestM1Order = order.clone();
            }
            if (m0Obj < bestM0Cost) {
                bestM0Cost = m0Obj;
                bestM0Order = order.clone();
            }
        }

        StateManager stateManager = new StateManager(vrp);
        ConstraintManager constraintManager = new ConstraintManager(vrp, stateManager);
        Jsprit.Builder algBuilder = Jsprit.Builder.newInstance(vrp)
                .setRandom(new Random(7L))
                .setProperty(Jsprit.Parameter.ITERATIONS, "500")
                .setProperty(Jsprit.Parameter.THREADS, "1")
                .setProperty(Jsprit.Parameter.FAST_REGRET, "true")
                .setProperty(Jsprit.Parameter.CONSTRUCTION, Jsprit.Construction.REGRET_INSERTION.toString());

        LoadDependentEmissionWiring.install(
                algBuilder, stateManager, constraintManager, vrp, Map.of("type-1", kappa));
        VehicleRoutingAlgorithm algorithm = algBuilder.buildAlgorithm();
        VehicleRoutingProblemSolution best = Solutions.bestOf(algorithm.searchSolutions());

        assertTrue(best.getUnassignedJobs().isEmpty(), "All 6 customers must be served");
        assertEquals(1, best.getRoutes().size());

        double relErr = Math.abs(best.getCost() - bestM1Cost) / bestM1Cost;
        assertTrue(relErr <= 1e-6, "jsprit cost=" + best.getCost() + " vs brute-force=" + bestM1Cost);

        List<String> solverOrder = best.getRoutes().iterator().next().getActivities().stream()
                .map(act -> act.getLocation().getId())
                .toList();
        List<String> m1OrderIds = Arrays.stream(bestM1Order).mapToObj(idx -> "c" + (idx + 1)).toList();
        List<String> m0OrderIds = Arrays.stream(bestM0Order).mapToObj(idx -> "c" + (idx + 1)).toList();

        assertNotEquals(m0OrderIds, m1OrderIds,
                "Expected M1 optimal order to differ from M0 optimal order");
        System.out.println("[T5] BruteForce M1 min=" + bestM1Cost + ", jsprit=" + best.getCost()
                + ", relErr=" + relErr + ", M1_order=" + m1OrderIds
                + ", M0_order=" + m0OrderIds + ", solver_order=" + solverOrder);
    }

    @Test
    void T6_objectiveMatchesIndependentRecompute() {
        Random rng = new Random(12345L);
        List<Location> locations = new ArrayList<>();
        locations.add(Location.Builder.newInstance().setId("depot").setIndex(0)
                .setCoordinate(com.graphhopper.jsprit.core.util.Coordinate.newInstance(0.0, 0.0)).build());
        for (int i = 1; i <= 30; i++) {
            double x = -8000.0 + rng.nextDouble() * 16_000.0;
            double y = -8000.0 + rng.nextDouble() * 16_000.0;
            locations.add(Location.Builder.newInstance().setId("o" + i).setIndex(i)
                    .setCoordinate(com.graphhopper.jsprit.core.util.Coordinate.newInstance(x, y)).build());
        }
        MatrixBasedTransportCosts costs = buildEuclideanMatrixCosts(locations);

        double wC = 0.7;
        double wE = 0.3;
        LoadDependentEmission truckEm = new LoadDependentEmission(350.0, 0.124, 50_000);
        LoadDependentEmission vanEm = new LoadDependentEmission(190.0, 0.067, 8_740);

        VehicleTypeImpl truckType = VehicleTypeImpl.Builder.newInstance("type-1")
                .addCapacityDimension(0, truckEm.capacity())
                .setCostPerDistance(wC * 8.0 + wE * truckEm.eEmpty() * AppConstant.CARBON_PRICE_PER_TON / 1e9)
                .setCostPerTransportTime(wC * 0.04)
                .setFixedCost(wC * 150_000.0)
                .build();
        VehicleTypeImpl vanType = VehicleTypeImpl.Builder.newInstance("type-2")
                .addCapacityDimension(0, vanEm.capacity())
                .setCostPerDistance(wC * 4.0 + wE * vanEm.eEmpty() * AppConstant.CARBON_PRICE_PER_TON / 1e9)
                .setCostPerTransportTime(wC * 0.02)
                .setFixedCost(wC * 60_000.0)
                .build();

        VehicleRoutingProblem.Builder vrpBuilder = VehicleRoutingProblem.Builder.newInstance()
                .addVehicle(VehicleImpl.Builder.newInstance("v1").setStartLocation(locations.get(0)).setType(truckType).build())
                .addVehicle(VehicleImpl.Builder.newInstance("v2").setStartLocation(locations.get(0)).setType(vanType).build())
                .addVehicle(VehicleImpl.Builder.newInstance("v3").setStartLocation(locations.get(0)).setType(vanType).build())
                .setRoutingCost(costs)
                .setFleetSize(VehicleRoutingProblem.FleetSize.FINITE);

        for (int i = 1; i <= 30; i++) {
            int size = 50 + rng.nextInt(400);
            vrpBuilder.addJob(Service.Builder.newInstance("o" + i)
                    .setLocation(locations.get(i))
                    .addSizeDimension(0, size)
                    .build());
        }
        VehicleRoutingProblem vrp = vrpBuilder.build();

        Map<String, Double> kappaMap = Map.of(
                "type-1", truckEm.kappa(wE, AppConstant.CARBON_PRICE_PER_TON),
                "type-2", vanEm.kappa(wE, AppConstant.CARBON_PRICE_PER_TON));
        Map<String, LoadDependentEmission> emissionByType = Map.of(
                "type-1", truckEm,
                "type-2", vanEm);
        Map<String, Double> fuelCostPerMeterByType = Map.of(
                "type-1", wC * 8.0,
                "type-2", wC * 4.0);

        StateManager stateManager = new StateManager(vrp);
        ConstraintManager constraintManager = new ConstraintManager(vrp, stateManager);
        Jsprit.Builder algBuilder = Jsprit.Builder.newInstance(vrp)
                .setRandom(new Random(99L))
                .setProperty(Jsprit.Parameter.ITERATIONS, "200")
                .setProperty(Jsprit.Parameter.THREADS, "1")
                .setProperty(Jsprit.Parameter.FAST_REGRET, "true")
                .setProperty(Jsprit.Parameter.CONSTRUCTION, Jsprit.Construction.REGRET_INSERTION.toString());

        LoadDependentEmissionWiring.WiredComponents wired =
                LoadDependentEmissionWiring.install(algBuilder, stateManager, constraintManager, vrp, kappaMap);
        VehicleRoutingProblemSolution best = Solutions.bestOf(algBuilder.buildAlgorithm().searchSolutions());

        // Independent recomputation using ARC FORM for CO2 + fixed + fuel + time + activity + unassigned
        double independentCost = 0.0;
        for (VehicleRoute route : best.getRoutes()) {
            var vehicle = route.getVehicle();
            String typeId = vehicle.getType().getTypeId();
            LoadDependentEmission em = emissionByType.get(typeId);
            double fuelPerMeter = fuelCostPerMeterByType.get(typeId);
            double timeCostPerSec = vehicle.getType().getVehicleCostParams().perTransportTimeUnit;

            independentCost += vehicle.getType().getVehicleCostParams().fix;

            int m = route.getActivities().size();
            double[] arcDistances = new double[m + 1];
            int[] sizes = new int[m];
            double routeTimeCost = 0.0;
            double routeActivityCost = 0.0;
            TourActivity prev = route.getStart();
            for (int k = 0; k < m; k++) {
                TourActivity act = route.getActivities().get(k);
                arcDistances[k] = costs.getDistance(prev.getLocation(), act.getLocation(), prev.getEndTime(), vehicle);
                routeTimeCost += timeCostPerSec * costs.getTransportTime(
                        prev.getLocation(), act.getLocation(), prev.getEndTime(), route.getDriver(), vehicle);
                routeActivityCost += vrp.getActivityCosts().getActivityCost(
                        act, act.getArrTime(), route.getDriver(), vehicle);
                sizes[k] = Math.abs(act.getSize().get(0));
                prev = act;
            }
            arcDistances[m] = costs.getDistance(prev.getLocation(), route.getEnd().getLocation(), prev.getEndTime(), vehicle);
            routeTimeCost += timeCostPerSec * costs.getTransportTime(
                    prev.getLocation(), route.getEnd().getLocation(), prev.getEndTime(), route.getDriver(), vehicle);

            double totalDist = Arrays.stream(arcDistances).sum();
            double co2Grams = em.routeGramsArcForm(arcDistances, sizes);
            double co2Vnd = (co2Grams / 1_000_000.0) * AppConstant.CARBON_PRICE_PER_TON;

            independentCost += fuelPerMeter * totalDist + wE * co2Vnd + routeTimeCost + routeActivityCost;
        }
        double penaltyBase = wired.objectiveFunction().getPenaltyBase();
        for (Job j : best.getUnassignedJobs()) {
            independentCost += penaltyBase * (11 - j.getPriority());
        }

        double scale = Math.max(1.0, Math.abs(independentCost));
        assertEquals(independentCost, best.getCost(), 1e-9 * scale);
        assertEquals(independentCost, wired.objectiveFunction().getCosts(best), 1e-9 * scale);
    }

    private static void permute(int[] arr, int start, List<int[]> out) {
        if (start == arr.length) {
            out.add(arr.clone());
            return;
        }
        for (int i = start; i < arr.length; i++) {
            int tmp = arr[start];
            arr[start] = arr[i];
            arr[i] = tmp;
            permute(arr, start + 1, out);
            tmp = arr[start];
            arr[start] = arr[i];
            arr[i] = tmp;
        }
    }
}
