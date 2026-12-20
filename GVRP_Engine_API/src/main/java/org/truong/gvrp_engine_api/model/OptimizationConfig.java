package org.truong.gvrp_engine_api.model;

import lombok.*;
import org.truong.gvrp_engine_api.emission.EmissionModelType;
import org.truong.gvrp_engine_api.service.GreenVRPCostCalculator;

import java.util.HashMap;
import java.util.Map;

@Getter
@Setter
@AllArgsConstructor
@NoArgsConstructor
public class OptimizationConfig {

    private Double costWeight;
    private Double co2Weight;

    private Integer maxIterations;     // Jsprit iterations (default: 2000)
    private Integer numThreads;        // Parallel threads (default: 4)
    private Integer timeoutSeconds;    // Max execution time

    private Boolean strictTimeWindows;
    private Double unassignedJobPenalty;

    private Boolean enableParetoAnalysis;

    /**
     * Seed cho Jsprit (ruin & recreate). null = ngau nhien (giu hanh vi cu);
     * co gia tri = tai lap. Tai lap bit-by-bit CHI dam bao khi numThreads=1.
     */
    private Long seed;

    /**
     * Opt-in emission model. null defaults to M0_DISTANCE.
     */
    private EmissionModelType emissionModel;

    /**
     * Optional per-vehicle-type load emission asymmetry delta in [0, 1) for M1.
     * Missing vehicle type IDs default to 0.0.
     */
    private Map<Long, Double> loadEmissionDeltaByVehicleTypeId;

    @Deprecated
    private Double distanceWeight;

    /**
     * Get effective weights with defaults
     */
    public double[] getEffectiveWeights() {
        double cost = costWeight != null ? costWeight : 0.7;
        double co2 = co2Weight != null ? co2Weight : 0.3;
        return GreenVRPCostCalculator.normalizeWeights(cost, co2);
    }

    /**
     * Clone config for multi-run
     */
    public OptimizationConfig clone() {
        OptimizationConfig copy = new OptimizationConfig();
        copy.costWeight = this.costWeight;
        copy.co2Weight = this.co2Weight;
        copy.maxIterations = this.maxIterations;
        copy.numThreads = this.numThreads;
        copy.timeoutSeconds = this.timeoutSeconds;
        copy.enableParetoAnalysis = this.enableParetoAnalysis;
        copy.strictTimeWindows = this.strictTimeWindows;
        copy.unassignedJobPenalty = this.unassignedJobPenalty;
        copy.seed = this.seed;
        copy.emissionModel = this.emissionModel;
        copy.loadEmissionDeltaByVehicleTypeId = this.loadEmissionDeltaByVehicleTypeId != null
                ? new HashMap<>(this.loadEmissionDeltaByVehicleTypeId)
                : null;
        return copy;
    }
}
