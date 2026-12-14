package org.truong.gvrp_engine_api.emission;

import com.graphhopper.jsprit.core.algorithm.VehicleRoutingAlgorithm;
import com.graphhopper.jsprit.core.problem.Location;
import com.graphhopper.jsprit.core.problem.VehicleRoutingProblem;
import com.graphhopper.jsprit.core.problem.job.Service;
import com.graphhopper.jsprit.core.problem.solution.VehicleRoutingProblemSolution;
import com.graphhopper.jsprit.core.problem.vehicle.VehicleImpl;
import com.graphhopper.jsprit.core.problem.vehicle.VehicleTypeImpl;
import com.graphhopper.jsprit.core.util.Coordinate;
import com.graphhopper.jsprit.core.util.Solutions;
import org.junit.jupiter.api.Test;
import org.truong.gvrp_engine_api.config.EngineLimits;
import org.truong.gvrp_engine_api.distance_matrix.MatrixBasedTransportCosts;
import org.truong.gvrp_engine_api.distance_matrix.MatrixMask;
import org.truong.gvrp_engine_api.job.JobRegistry;
import org.truong.gvrp_engine_api.model.*;
import org.truong.gvrp_engine_api.service.GreenVRPCostCalculator;
import org.truong.gvrp_engine_api.service.OptimizationService;
import org.truong.gvrp_engine_api.utils.AppConstant;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LoadEmissionProductionWiringTest {

    @Test
    void T7_defaultPathUnchanged() {
        VehicleType vt = new VehicleType();
        vt.setId(9003L);
        vt.setTypeName("5T Truck");
        vt.setCapacity(5000);
        vt.setFixedCost(200_000.0);
        vt.setCostPerKm(8_000.0);
        vt.setCostPerHour(120_000.0);
        vt.setEmissionFactor(350.0);

        double wC = 0.7;
        double wE = 0.3;

        VehicleTypeImpl existing = GreenVRPCostCalculator.buildGreenVehicleType(vt, wC, wE);
        VehicleTypeImpl explicit = GreenVRPCostCalculator.buildGreenVehicleType(vt, wC, wE, vt.getEmissionFactor());

        assertEquals(existing.getTypeId(), explicit.getTypeId());
        assertEquals(existing.getCapacityDimensions(), explicit.getCapacityDimensions());
        assertEquals(existing.getVehicleCostParams().fix, explicit.getVehicleCostParams().fix, 0.0);
        assertEquals(existing.getVehicleCostParams().perDistanceUnit, explicit.getVehicleCostParams().perDistanceUnit, 0.0);
        assertEquals(existing.getVehicleCostParams().perTransportTimeUnit, explicit.getVehicleCostParams().perTransportTimeUnit, 0.0);
        assertEquals(existing.getVehicleCostParams().perWaitingTimeUnit, explicit.getVehicleCostParams().perWaitingTimeUnit, 0.0);

        OptimizationConfig cfg = new OptimizationConfig();
        cfg.setCostWeight(0.7);
        cfg.setCo2Weight(0.3);
        OptimizationConfig clonedDefault = cfg.clone();
        assertNull(clonedDefault.getEmissionModel());
        assertNull(clonedDefault.getLoadEmissionDeltaByVehicleTypeId());

        cfg.setEmissionModel(EmissionModelType.M1_LOAD_DEPENDENT);
        cfg.setLoadEmissionDeltaByVehicleTypeId(Map.of(9003L, 0.124));
        OptimizationConfig clonedM1 = cfg.clone();
        assertEquals(EmissionModelType.M1_LOAD_DEPENDENT, clonedM1.getEmissionModel());
        assertEquals(0.124, clonedM1.getLoadEmissionDeltaByVehicleTypeId().get(9003L), 0.0);
        assertNotSame(cfg.getLoadEmissionDeltaByVehicleTypeId(), clonedM1.getLoadEmissionDeltaByVehicleTypeId());
    }

    @Test
    void optInM1WiresEmptyEmissionFactorAndExcludesSentinelFromPenaltyBase() throws Exception {
        Depot depot = new Depot();
        depot.setId(1L);
        depot.setName("Depot");
        depot.setLatitude(10.0);
        depot.setLongitude(106.0);

        Order o1 = new Order();
        o1.setId(10L);
        o1.setOrderCode("ORD-10");
        o1.setLatitude(10.01);
        o1.setLongitude(106.0);
        o1.setDemand(100.0);
        o1.setServiceTime(5);

        Order o2 = new Order();
        o2.setId(20L);
        o2.setOrderCode("ORD-20");
        o2.setLatitude(10.0);
        o2.setLongitude(106.01);
        o2.setDemand(50.0);
        o2.setServiceTime(5);

        VehicleType vt = new VehicleType();
        vt.setId(9003L);
        vt.setTypeName("5T Truck");
        vt.setCapacity(5000);
        vt.setFixedCost(100_000.0);
        vt.setCostPerKm(8_000.0);
        vt.setCostPerHour(100_000.0);
        vt.setEmissionFactor(350.0);

        Vehicle v = new Vehicle();
        v.setId(1L);
        v.setVehicleTypeId(9003L);
        v.setStartDepotId(1L);
        v.setEndDepotId(1L);

        List<Location> locs = List.of(
                Location.Builder.newInstance().setId("depot-1").setIndex(0).setCoordinate(Coordinate.newInstance(106.0, 10.0)).build(),
                Location.Builder.newInstance().setId("order-10").setIndex(1).setCoordinate(Coordinate.newInstance(106.0, 10.01)).build(),
                Location.Builder.newInstance().setId("order-20").setIndex(2).setCoordinate(Coordinate.newInstance(106.01, 10.0)).build()
        );

        double[][] dist = {
                {0.0, 1100.0, 1100.0},
                {1100.0, 0.0, 1555.0},
                {1100.0, 1555.0, 0.0}
        };
        double[][] time = {
                {0.0, 110.0, 110.0},
                {110.0, 0.0, 155.5},
                {110.0, 155.5, 0.0}
        };
        DistanceTimeMatrix matrix = new DistanceTimeMatrix(dist, time, locs);
        OptimizationContext context = new OptimizationContext(
                locs,
                Map.of(1L, depot),
                Map.of(10L, o1, 20L, o2),
                Map.of(9003L, vt),
                Map.of(1L, v)
        );

        JobRegistry registry = new JobRegistry();
        OptimizationService service = new OptimizationService(null, null, registry, null, EngineLimits.defaults());

        Method buildVrpMethod = OptimizationService.class.getDeclaredMethod(
                "buildGreenVRP", OptimizationContext.class, DistanceTimeMatrix.class, OptimizationConfig.class);
        buildVrpMethod.setAccessible(true);
        Method createAlgMethod = OptimizationService.class.getDeclaredMethod(
                "createAlgorithm",
                VehicleRoutingProblem.class,
                OptimizationContext.class,
                OptimizationConfig.class,
                Map.class,
                JobRegistry.JobHandle.class);
        createAlgMethod.setAccessible(true);

        OptimizationConfig m0Config = new OptimizationConfig();
        m0Config.setCostWeight(0.7);
        m0Config.setCo2Weight(0.3);
        m0Config.setSeed(1L);
        m0Config.setNumThreads(1);
        m0Config.setMaxIterations(50);

        VehicleRoutingProblem m0Vrp = (VehicleRoutingProblem) buildVrpMethod.invoke(service, context, matrix, m0Config);
        double m0PerDist = m0Vrp.getVehicles().iterator().next().getType().getVehicleCostParams().perDistanceUnit;
        double expectedM0PerDist = 0.7 * 8.0 + 0.3 * 350.0 * AppConstant.CARBON_PRICE_PER_TON / 1e9;
        assertEquals(expectedM0PerDist, m0PerDist, 1e-12);

        OptimizationConfig m1Config = new OptimizationConfig();
        m1Config.setCostWeight(0.7);
        m1Config.setCo2Weight(0.3);
        m1Config.setSeed(1L);
        m1Config.setNumThreads(1);
        m1Config.setMaxIterations(50);
        m1Config.setEmissionModel(EmissionModelType.M1_LOAD_DEPENDENT);
        m1Config.setLoadEmissionDeltaByVehicleTypeId(Map.of(9003L, 0.124));

        VehicleRoutingProblem m1Vrp = (VehicleRoutingProblem) buildVrpMethod.invoke(service, context, matrix, m1Config);
        double m1PerDist = m1Vrp.getVehicles().iterator().next().getType().getVehicleCostParams().perDistanceUnit;
        double eEmpty = (1.0 - 0.124) * 350.0;
        double expectedM1PerDist = 0.7 * 8.0 + 0.3 * eEmpty * AppConstant.CARBON_PRICE_PER_TON / 1e9;
        assertEquals(expectedM1PerDist, m1PerDist, 1e-12);

        VehicleRoutingAlgorithm alg = (VehicleRoutingAlgorithm) createAlgMethod.invoke(
                service, m1Vrp, context, m1Config, null, registry.register(1L));
        VehicleRoutingProblemSolution sol = Solutions.bestOf(alg.searchSolutions());
        assertTrue(sol.getUnassignedJobs().isEmpty());

        // Sentinel filtering check for KI-034
        double[][] sentinelDist = {
                {0.0, 1000.0, 1000.0},
                {1000.0, 0.0, MatrixMask.PRUNED_METERS},
                {1000.0, MatrixMask.PRUNED_METERS, 0.0}
        };
        MatrixBasedTransportCosts sentinelCosts = new MatrixBasedTransportCosts(sentinelDist, time);
        VehicleRoutingProblem sentinelVrp = VehicleRoutingProblem.Builder.newInstance()
                .addVehicle(VehicleImpl.Builder.newInstance("v-s").setStartLocation(locs.get(0)).build())
                .addJob(Service.Builder.newInstance("o-10").setLocation(locs.get(1)).build())
                .addJob(Service.Builder.newInstance("o-20").setLocation(locs.get(2)).build())
                .setRoutingCost(sentinelCosts)
                .build();
        double threshold = MatrixMask.PRUNED_METERS / 2.0;
        assertEquals(2000.0, LoadDependentEmissionWiring.computePenaltyBase(sentinelVrp, threshold), 0.0);
    }
}
