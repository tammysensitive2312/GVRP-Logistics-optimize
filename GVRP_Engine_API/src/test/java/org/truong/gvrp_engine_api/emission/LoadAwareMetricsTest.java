package org.truong.gvrp_engine_api.emission;

import com.graphhopper.jsprit.core.problem.Location;
import com.graphhopper.jsprit.core.problem.VehicleRoutingProblem;
import com.graphhopper.jsprit.core.problem.job.Service;
import com.graphhopper.jsprit.core.problem.solution.VehicleRoutingProblemSolution;
import com.graphhopper.jsprit.core.problem.solution.route.VehicleRoute;
import com.graphhopper.jsprit.core.problem.vehicle.VehicleImpl;
import com.graphhopper.jsprit.core.problem.vehicle.VehicleTypeImpl;
import com.graphhopper.jsprit.core.util.Coordinate;
import com.graphhopper.jsprit.core.util.VehicleRoutingTransportCostsMatrix;
import org.junit.jupiter.api.Test;
import org.truong.gvrp_engine_api.model.Depot;
import org.truong.gvrp_engine_api.model.DistanceTimeMatrix;
import org.truong.gvrp_engine_api.model.OptimizationConfig;
import org.truong.gvrp_engine_api.model.OptimizationContext;
import org.truong.gvrp_engine_api.model.Order;
import org.truong.gvrp_engine_api.model.SolutionMetrics;
import org.truong.gvrp_engine_api.model.Vehicle;
import org.truong.gvrp_engine_api.model.VehicleType;
import org.truong.gvrp_engine_api.service.GreenVRPCostCalculator;
import org.truong.gvrp_engine_api.service.SolutionMetricsCalculator;
import org.truong.gvrp_engine_api.utils.AppConstant;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.truong.gvrp_engine_api.utils.AppConstant.DEMAND_SCALE;

class LoadAwareMetricsTest {

    private static final double REL_TOL = 1e-9;

    /*
     * Hand-computed 1-route, 3-stop fixture:
     *   VehicleType id=9003, capacity Q = 5000 kg, e_ref = 350.0 g CO2/km, delta = 0.124
     *   e_empty = (1 - 0.124) * 350 = 306.6 g/km
     *   s       = 2 * 0.124 * 350 / 5000 = 0.01736 g/(km * kg)
     *
     *   Orders:
     *     order-1: q1 = 3000 kg
     *     order-2: q2 = 1500 kg
     *     order-3: q3 =  500 kg
     *     total route demand = 5000 kg
     *
     *   Symmetric matrix distances (metres):
     *     d(depot, 1) = 4000, d(1, 2) = 6000, d(2, 3) = 8000, d(3, depot) = 10000
     *     d(depot, 2) = 5000, d(1, 3) = 7000
     *     Total route distance D = 4000 + 6000 + 8000 + 10000 = 28000 m = 28.0 km
     *
     *   M0 emission (both forward and reversed order):
     *     totalCo2Kg = 28.0 * 350.0 / 1000.0 = 9.8 kg
     *     co2CostVnd = (9.8 / 1000.0) * 150000.0 = 1470.0 VND
     *
     *   M1 arc form — forward route [order-1, order-2, order-3]:
     *     Leg 1 (depot -> 1): d1 =  4 km, L1 = 3000 + 1500 + 500 = 5000 kg
     *       E1 = 4 * (306.6 + 0.01736 * 5000) = 4 * (306.6 + 86.8) = 4 * 393.4   = 1573.60 g
     *     Leg 2 (1 -> 2):     d2 =  6 km, L2 = 1500 + 500        = 2000 kg
     *       E2 = 6 * (306.6 + 0.01736 * 2000) = 6 * (306.6 + 34.72) = 6 * 341.32 = 2047.92 g
     *     Leg 3 (2 -> 3):     d3 =  8 km, L3 = 500               =  500 kg
     *       E3 = 8 * (306.6 + 0.01736 *  500) = 8 * (306.6 +  8.68) = 8 * 315.28 = 2522.24 g
     *     Leg 4 (3 -> depot): d4 = 10 km, L4 = 0 kg
     *       E4 = 10 * 306.6                                                      = 3066.00 g
     *     Sum = 1573.60 + 2047.92 + 2522.24 + 3066.00 = 9209.76 g = 9.20976 kg
     *     co2CostVndLoadAware = (9.20976 / 1000.0) * 150000.0 = 1381.464 VND
     *
     *   M1 arc form — reversed route [order-3, order-2, order-1]:
     *     Leg 1 (depot -> 3): d1 = 10 km, L1 = 500 + 1500 + 3000 = 5000 kg
     *       E1 = 10 * (306.6 + 0.01736 * 5000) = 10 * 393.4  = 3934.00 g
     *     Leg 2 (3 -> 2):     d2 =  8 km, L2 = 1500 + 3000       = 4500 kg
     *       E2 =  8 * (306.6 + 0.01736 * 4500) =  8 * 384.72 = 3077.76 g
     *     Leg 3 (2 -> 1):     d3 =  6 km, L3 = 3000              = 3000 kg
     *       E3 =  6 * (306.6 + 0.01736 * 3000) =  6 * 358.68 = 2152.08 g
     *     Leg 4 (1 -> depot): d4 =  4 km, L4 = 0 kg
     *       E4 =  4 * 306.6                                  = 1226.40 g
     *     Sum = 3934.00 + 3077.76 + 2152.08 + 1226.40 = 10390.24 g = 10.39024 kg
     *     co2CostVndLoadAware = (10.39024 / 1000.0) * 150000.0 = 1558.536 VND
     */
    private static final double EXPECTED_M0_CO2_KG = 9.8;
    private static final double EXPECTED_M0_CO2_COST_VND = 1470.0;
    private static final double EXPECTED_FWD_M1_CO2_KG = 9.20976;
    private static final double EXPECTED_FWD_M1_CO2_COST_VND = 1381.464;
    private static final double EXPECTED_REV_M1_CO2_KG = 10.39024;
    private static final double EXPECTED_REV_M1_CO2_COST_VND = 1558.536;

    private record ThreeStopFixture(
            VehicleRoutingProblemSolution forwardSolution,
            VehicleRoutingProblemSolution reversedSolution,
            OptimizationContext context,
            DistanceTimeMatrix matrix
    ) {
    }

    private ThreeStopFixture buildThreeStopFixture(double q1, double q2, double q3) {
        Location depotLoc = Location.Builder.newInstance().setId("depot-1").setIndex(0)
                .setCoordinate(Coordinate.newInstance(0.0, 0.0)).build();
        Location o1Loc = Location.Builder.newInstance().setId("order-1").setIndex(1)
                .setCoordinate(Coordinate.newInstance(0.04, 0.0)).build();
        Location o2Loc = Location.Builder.newInstance().setId("order-2").setIndex(2)
                .setCoordinate(Coordinate.newInstance(0.10, 0.0)).build();
        Location o3Loc = Location.Builder.newInstance().setId("order-3").setIndex(3)
                .setCoordinate(Coordinate.newInstance(0.18, 0.0)).build();
        List<Location> allLocations = List.of(depotLoc, o1Loc, o2Loc, o3Loc);

        double[][] dist = {
                {0.0, 4000.0, 5000.0, 10000.0},
                {4000.0, 0.0, 6000.0, 7000.0},
                {5000.0, 6000.0, 0.0, 8000.0},
                {10000.0, 7000.0, 8000.0, 0.0}
        };
        double[][] time = new double[4][4];
        VehicleRoutingTransportCostsMatrix.Builder vrpCostBuilder =
                VehicleRoutingTransportCostsMatrix.Builder.newInstance(true);
        for (int i = 0; i < 4; i++) {
            for (int j = 0; j < 4; j++) {
                time[i][j] = dist[i][j] / 10.0;
                vrpCostBuilder.addTransportDistance(allLocations.get(i).getId(), allLocations.get(j).getId(), dist[i][j]);
                vrpCostBuilder.addTransportTime(allLocations.get(i).getId(), allLocations.get(j).getId(), time[i][j]);
            }
        }

        int rawCapacity = 5000;
        VehicleTypeImpl jspritType = VehicleTypeImpl.Builder.newInstance("type-9003")
                .addCapacityDimension(0, rawCapacity * DEMAND_SCALE)
                .setCostPerDistance(8.0)
                .build();
        VehicleImpl jspritVehicle = VehicleImpl.Builder.newInstance("vehicle-1")
                .setStartLocation(depotLoc)
                .setEndLocation(depotLoc)
                .setReturnToDepot(true)
                .setType(jspritType)
                .build();

        Service s1 = Service.Builder.newInstance("order-1").setLocation(o1Loc)
                .addSizeDimension(0, (int) Math.round(q1 * DEMAND_SCALE)).build();
        Service s2 = Service.Builder.newInstance("order-2").setLocation(o2Loc)
                .addSizeDimension(0, (int) Math.round(q2 * DEMAND_SCALE)).build();
        Service s3 = Service.Builder.newInstance("order-3").setLocation(o3Loc)
                .addSizeDimension(0, (int) Math.round(q3 * DEMAND_SCALE)).build();

        VehicleRoutingProblem vrp = VehicleRoutingProblem.Builder.newInstance()
                .addVehicle(jspritVehicle)
                .addJob(s1).addJob(s2).addJob(s3)
                .setRoutingCost(vrpCostBuilder.build())
                .setFleetSize(VehicleRoutingProblem.FleetSize.FINITE)
                .build();

        VehicleRoute fwdRoute = VehicleRoute.Builder.newInstance(jspritVehicle)
                .setJobActivityFactory(vrp.getJobActivityFactory())
                .addService(s1).addService(s2).addService(s3)
                .build();
        VehicleRoute revRoute = VehicleRoute.Builder.newInstance(jspritVehicle)
                .setJobActivityFactory(vrp.getJobActivityFactory())
                .addService(s3).addService(s2).addService(s1)
                .build();

        VehicleRoutingProblemSolution fwdSol = new VehicleRoutingProblemSolution(
                List.of(fwdRoute), Collections.emptyList(), 0.0);
        VehicleRoutingProblemSolution revSol = new VehicleRoutingProblemSolution(
                List.of(revRoute), Collections.emptyList(), 0.0);

        Depot depotDTO = new Depot();
        depotDTO.setId(1L);
        depotDTO.setName("Depot");
        depotDTO.setLatitude(0.0);
        depotDTO.setLongitude(0.0);

        Order o1 = new Order();
        o1.setId(1L);
        o1.setOrderCode("ORD-1");
        o1.setDemand(q1);
        Order o2 = new Order();
        o2.setId(2L);
        o2.setOrderCode("ORD-2");
        o2.setDemand(q2);
        Order o3 = new Order();
        o3.setId(3L);
        o3.setOrderCode("ORD-3");
        o3.setDemand(q3);

        VehicleType vtDTO = new VehicleType();
        vtDTO.setId(9003L);
        vtDTO.setTypeName("5T Truck");
        vtDTO.setCapacity(rawCapacity);
        vtDTO.setFixedCost(200_000.0);
        vtDTO.setCostPerKm(8_000.0);
        vtDTO.setCostPerHour(100_000.0);
        vtDTO.setEmissionFactor(350.0);
        vtDTO.setMaxDuration(12.0);

        Vehicle vDTO = new Vehicle();
        vDTO.setId(1L);
        vDTO.setVehicleTypeId(9003L);
        vDTO.setStartDepotId(1L);
        vDTO.setEndDepotId(1L);

        OptimizationContext context = new OptimizationContext(
                allLocations,
                Map.of(1L, depotDTO),
                Map.of(1L, o1, 2L, o2, 3L, o3),
                Map.of(9003L, vtDTO),
                Map.of(1L, vDTO)
        );
        DistanceTimeMatrix matrix = new DistanceTimeMatrix(dist, time, allLocations);

        return new ThreeStopFixture(fwdSol, revSol, context, matrix);
    }

    @Test
    void m1HandComputedThreeStopRouteMatchesArcFormAndDiffersFromM0() {
        ThreeStopFixture f = buildThreeStopFixture(3000.0, 1500.0, 500.0);
        OptimizationConfig config = new OptimizationConfig();
        config.setEmissionModel(EmissionModelType.M1_LOAD_DEPENDENT);
        config.setLoadEmissionDeltaByVehicleTypeId(Map.of(9003L, 0.124));

        SolutionMetrics metrics = SolutionMetricsCalculator.calculate(
                f.forwardSolution(), f.context(), f.matrix(), config);

        assertEquals("M1", metrics.getEmissionModel());
        assertEquals(EXPECTED_M0_CO2_KG, metrics.getTotalCo2Kg(), 1e-12);
        assertEquals(EXPECTED_M0_CO2_COST_VND, metrics.getCo2CostVnd(), 1e-12);

        assertNotNull(metrics.getTotalCo2KgLoadAware());
        assertNotNull(metrics.getCo2CostVndLoadAware());
        assertEquals(EXPECTED_FWD_M1_CO2_KG, metrics.getTotalCo2KgLoadAware(),
                REL_TOL * EXPECTED_FWD_M1_CO2_KG);
        assertEquals(EXPECTED_FWD_M1_CO2_COST_VND, metrics.getCo2CostVndLoadAware(),
                REL_TOL * EXPECTED_FWD_M1_CO2_COST_VND);
        assertTrue(metrics.getTotalCo2KgLoadAware() < metrics.getTotalCo2Kg(),
                "Heavy-first M1 CO2 must be strictly lower than M0 CO2");
    }

    @Test
    void m0ConfigLeavesLoadAwareFieldsNullAndTotalCo2Unchanged() {
        ThreeStopFixture f = buildThreeStopFixture(3000.0, 1500.0, 500.0);

        OptimizationConfig explicitM0 = new OptimizationConfig();
        explicitM0.setEmissionModel(EmissionModelType.M0_DISTANCE);
        explicitM0.setLoadEmissionDeltaByVehicleTypeId(Map.of(9003L, 0.124));

        SolutionMetrics m0Metrics = SolutionMetricsCalculator.calculate(
                f.forwardSolution(), f.context(), f.matrix(), explicitM0);
        assertEquals("M0", m0Metrics.getEmissionModel());
        assertNull(m0Metrics.getTotalCo2KgLoadAware());
        assertNull(m0Metrics.getCo2CostVndLoadAware());
        assertEquals(EXPECTED_M0_CO2_KG, m0Metrics.getTotalCo2Kg(), 1e-12);
        assertEquals(EXPECTED_M0_CO2_COST_VND, m0Metrics.getCo2CostVnd(), 1e-12);

        OptimizationConfig nullModelConfig = new OptimizationConfig();
        nullModelConfig.setLoadEmissionDeltaByVehicleTypeId(Map.of(9003L, 0.124));
        SolutionMetrics nullModelMetrics = SolutionMetricsCalculator.calculate(
                f.forwardSolution(), f.context(), f.matrix(), nullModelConfig);
        assertEquals("M0", nullModelMetrics.getEmissionModel());
        assertNull(nullModelMetrics.getTotalCo2KgLoadAware());
        assertNull(nullModelMetrics.getCo2CostVndLoadAware());
        assertEquals(EXPECTED_M0_CO2_KG, nullModelMetrics.getTotalCo2Kg(), 1e-12);
    }

    @Test
    void oldSignatureCallMatchesDefaultM0Behavior() {
        ThreeStopFixture f = buildThreeStopFixture(3000.0, 1500.0, 500.0);

        SolutionMetrics oldSig = SolutionMetricsCalculator.calculate(
                f.forwardSolution(), f.context(), f.matrix());
        OptimizationConfig m0Config = new OptimizationConfig();
        m0Config.setEmissionModel(EmissionModelType.M0_DISTANCE);
        SolutionMetrics newSigM0 = SolutionMetricsCalculator.calculate(
                f.forwardSolution(), f.context(), f.matrix(), m0Config);

        assertEquals("M0", oldSig.getEmissionModel());
        assertNull(oldSig.getTotalCo2KgLoadAware());
        assertNull(oldSig.getCo2CostVndLoadAware());
        assertEquals(newSigM0, oldSig);
    }

    @Test
    void reversingStopOrderChangesM1MetricAsPredictedAndLeavesM0Unchanged() {
        ThreeStopFixture f = buildThreeStopFixture(3000.0, 1500.0, 500.0);
        OptimizationConfig m1Config = new OptimizationConfig();
        m1Config.setEmissionModel(EmissionModelType.M1_LOAD_DEPENDENT);
        m1Config.setLoadEmissionDeltaByVehicleTypeId(Map.of(9003L, 0.124));

        SolutionMetrics fwd = SolutionMetricsCalculator.calculate(
                f.forwardSolution(), f.context(), f.matrix(), m1Config);
        SolutionMetrics rev = SolutionMetricsCalculator.calculate(
                f.reversedSolution(), f.context(), f.matrix(), m1Config);

        assertEquals(fwd.getTotalDistance(), rev.getTotalDistance(), 1e-12);
        assertEquals(fwd.getTotalCo2Kg(), rev.getTotalCo2Kg(), 1e-12);
        assertEquals(EXPECTED_M0_CO2_KG, rev.getTotalCo2Kg(), 1e-12);

        assertEquals(EXPECTED_REV_M1_CO2_KG, rev.getTotalCo2KgLoadAware(),
                REL_TOL * EXPECTED_REV_M1_CO2_KG);
        assertEquals(EXPECTED_REV_M1_CO2_COST_VND, rev.getCo2CostVndLoadAware(),
                REL_TOL * EXPECTED_REV_M1_CO2_COST_VND);
        assertTrue(rev.getTotalCo2KgLoadAware() > fwd.getTotalCo2KgLoadAware(),
                "Light-first reversed route must have strictly higher M1 CO2 than heavy-first");
        assertTrue(rev.getCo2CostVndLoadAware() > fwd.getCo2CostVndLoadAware());
    }

    @Test
    void deltaZeroAndMissingDeltaContributeM0Emission() {
        ThreeStopFixture f = buildThreeStopFixture(3000.0, 1500.0, 500.0);

        // Explicit delta = 0.0 under M1 -> equals M0 to 1e-9 relative
        OptimizationConfig zeroDeltaConfig = new OptimizationConfig();
        zeroDeltaConfig.setEmissionModel(EmissionModelType.M1_LOAD_DEPENDENT);
        zeroDeltaConfig.setLoadEmissionDeltaByVehicleTypeId(Map.of(9003L, 0.0));

        SolutionMetrics zeroDeltaMetrics = SolutionMetricsCalculator.calculate(
                f.forwardSolution(), f.context(), f.matrix(), zeroDeltaConfig);
        assertEquals("M1", zeroDeltaMetrics.getEmissionModel());
        assertEquals(zeroDeltaMetrics.getTotalCo2Kg(), zeroDeltaMetrics.getTotalCo2KgLoadAware(),
                REL_TOL * zeroDeltaMetrics.getTotalCo2Kg());
        assertEquals(zeroDeltaMetrics.getCo2CostVnd(), zeroDeltaMetrics.getCo2CostVndLoadAware(),
                REL_TOL * zeroDeltaMetrics.getCo2CostVnd());

        // Missing delta entry in map -> type without delta contributes M0 emission
        OptimizationConfig missingDeltaConfig = new OptimizationConfig();
        missingDeltaConfig.setEmissionModel(EmissionModelType.M1_LOAD_DEPENDENT);
        missingDeltaConfig.setLoadEmissionDeltaByVehicleTypeId(Map.of(9999L, 0.20));

        SolutionMetrics missingDeltaMetrics = SolutionMetricsCalculator.calculate(
                f.forwardSolution(), f.context(), f.matrix(), missingDeltaConfig);
        assertEquals("M1", missingDeltaMetrics.getEmissionModel());
        assertEquals(missingDeltaMetrics.getTotalCo2Kg(), missingDeltaMetrics.getTotalCo2KgLoadAware(),
                REL_TOL * missingDeltaMetrics.getTotalCo2Kg());

        // Heterogeneous 2-route check: type 9003 has delta=0.124, type 9004 has no delta entry (M0)
        Location depotLoc = f.context().allLocations().get(0);
        Location o1Loc = f.context().allLocations().get(1);
        Location o2Loc = f.context().allLocations().get(2);
        Location o3Loc = f.context().allLocations().get(3);

        VehicleTypeImpl jspritType1 = VehicleTypeImpl.Builder.newInstance("type-9003")
                .addCapacityDimension(0, 5000 * DEMAND_SCALE).setCostPerDistance(8.0).build();
        VehicleTypeImpl jspritType2 = VehicleTypeImpl.Builder.newInstance("type-9004")
                .addCapacityDimension(0, 2000 * DEMAND_SCALE).setCostPerDistance(5.0).build();
        VehicleImpl v1 = VehicleImpl.Builder.newInstance("vehicle-1")
                .setStartLocation(depotLoc).setEndLocation(depotLoc).setReturnToDepot(true).setType(jspritType1).build();
        VehicleImpl v2 = VehicleImpl.Builder.newInstance("vehicle-2")
                .setStartLocation(depotLoc).setEndLocation(depotLoc).setReturnToDepot(true).setType(jspritType2).build();

        Service s1 = Service.Builder.newInstance("order-1").setLocation(o1Loc)
                .addSizeDimension(0, 3000 * DEMAND_SCALE).build();
        Service s2 = Service.Builder.newInstance("order-2").setLocation(o2Loc)
                .addSizeDimension(0, 1500 * DEMAND_SCALE).build();
        Service s3 = Service.Builder.newInstance("order-3").setLocation(o3Loc)
                .addSizeDimension(0, 500 * DEMAND_SCALE).build();

        VehicleRoutingTransportCostsMatrix.Builder vrpCosts = VehicleRoutingTransportCostsMatrix.Builder.newInstance(true);
        List<Location> locs = f.context().allLocations();
        for (int i = 0; i < locs.size(); i++) {
            for (int j = 0; j < locs.size(); j++) {
                double d = f.matrix().distance(i, j);
                vrpCosts.addTransportDistance(locs.get(i).getId(), locs.get(j).getId(), d);
                vrpCosts.addTransportTime(locs.get(i).getId(), locs.get(j).getId(), f.matrix().time(i, j));
            }
        }
        VehicleRoutingProblem heteroVrp = VehicleRoutingProblem.Builder.newInstance()
                .addVehicle(v1).addVehicle(v2)
                .addJob(s1).addJob(s2).addJob(s3)
                .setRoutingCost(vrpCosts.build())
                .build();

        VehicleRoute r1 = VehicleRoute.Builder.newInstance(v1)
                .setJobActivityFactory(heteroVrp.getJobActivityFactory())
                .addService(s1).addService(s2).build();
        VehicleRoute r2 = VehicleRoute.Builder.newInstance(v2)
                .setJobActivityFactory(heteroVrp.getJobActivityFactory())
                .addService(s3).build();

        VehicleType vt9004 = new VehicleType();
        vt9004.setId(9004L);
        vt9004.setTypeName("Van");
        vt9004.setCapacity(2000);
        vt9004.setFixedCost(100_000.0);
        vt9004.setCostPerKm(5_000.0);
        vt9004.setCostPerHour(50_000.0);
        vt9004.setEmissionFactor(200.0);
        vt9004.setMaxDuration(12.0);

        Vehicle v2Dto = new Vehicle();
        v2Dto.setId(2L);
        v2Dto.setVehicleTypeId(9004L);
        v2Dto.setStartDepotId(1L);
        v2Dto.setEndDepotId(1L);

        OptimizationContext heteroCtx = new OptimizationContext(
                locs,
                f.context().depotDTOs(),
                f.context().orderDTOs(),
                Map.of(9003L, f.context().vehicleTypeDTOs().get(9003L), 9004L, vt9004),
                Map.of(1L, f.context().vehicleDTOs().get(1L), 2L, v2Dto)
        );
        VehicleRoutingProblemSolution heteroSol = new VehicleRoutingProblemSolution(
                List.of(r1, r2), Collections.emptyList(), 0.0);

        OptimizationConfig heteroConfig = new OptimizationConfig();
        heteroConfig.setEmissionModel(EmissionModelType.M1_LOAD_DEPENDENT);
        heteroConfig.setLoadEmissionDeltaByVehicleTypeId(Map.of(9003L, 0.124));

        SolutionMetrics heteroMetrics = SolutionMetricsCalculator.calculate(
                heteroSol, heteroCtx, f.matrix(), heteroConfig);

        // Route 1: depot->1->2->depot (4, 6, 5 km), demands 3000, 1500 kg, type 9003 (delta=0.124)
        double r1M1Kg = new LoadDependentEmission(350.0, 0.124, 5000)
                .routeGramsArcForm(new double[]{4000.0, 6000.0, 5000.0}, new double[]{3000.0, 1500.0}) / 1000.0;
        // Route 2: depot->3->depot (10, 10 km = 20 km), type 9004 (no delta => M0 at 200 g/km = 4.0 kg)
        double r2M0Kg = GreenVRPCostCalculator.calculateRouteCO2(20.0, vt9004);
        double expectedHeteroKg = r1M1Kg + r2M0Kg;

        assertEquals(expectedHeteroKg, heteroMetrics.getTotalCo2KgLoadAware(), REL_TOL * expectedHeteroKg);
    }

    @Test
    void unscaledFractionalDemandsAreNotRoundedByDemandScale() {
        double q1 = 12.34;
        double q2 = 56.78;
        double q3 = 30.88;
        ThreeStopFixture f = buildThreeStopFixture(q1, q2, q3);

        OptimizationConfig m1Config = new OptimizationConfig();
        m1Config.setEmissionModel(EmissionModelType.M1_LOAD_DEPENDENT);
        m1Config.setLoadEmissionDeltaByVehicleTypeId(Map.of(9003L, 0.124));

        SolutionMetrics metrics = SolutionMetricsCalculator.calculate(
                f.forwardSolution(), f.context(), f.matrix(), m1Config);

        double expectedKg = new LoadDependentEmission(350.0, 0.124, 5000)
                .routeGramsArcForm(
                        new double[]{4000.0, 6000.0, 8000.0, 10000.0},
                        new double[]{q1, q2, q3}) / 1000.0;

        assertEquals(expectedKg, metrics.getTotalCo2KgLoadAware(), REL_TOL * expectedKg);
        assertEquals(
                (expectedKg / 1000.0) * AppConstant.CARBON_PRICE_PER_TON,
                metrics.getCo2CostVndLoadAware(),
                REL_TOL * metrics.getCo2CostVndLoadAware());
    }
}
