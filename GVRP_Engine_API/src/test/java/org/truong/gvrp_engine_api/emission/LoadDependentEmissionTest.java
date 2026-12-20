package org.truong.gvrp_engine_api.emission;

import org.junit.jupiter.api.Test;
import org.truong.gvrp_engine_api.utils.AppConstant;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class LoadDependentEmissionTest {

    @Test
    void validatesConstructorAndMethodInputsFailLoud() {
        assertThrows(IllegalArgumentException.class, () -> new LoadDependentEmission(-1.0, 0.1, 100));
        assertThrows(IllegalArgumentException.class, () -> new LoadDependentEmission(Double.NaN, 0.1, 100));
        assertThrows(IllegalArgumentException.class, () -> new LoadDependentEmission(Double.POSITIVE_INFINITY, 0.1, 100));
        assertThrows(IllegalArgumentException.class, () -> new LoadDependentEmission(350.0, -0.01, 100));
        assertThrows(IllegalArgumentException.class, () -> new LoadDependentEmission(350.0, 1.0, 100));
        assertThrows(IllegalArgumentException.class, () -> new LoadDependentEmission(350.0, Double.NaN, 100));
        assertThrows(IllegalArgumentException.class, () -> new LoadDependentEmission(350.0, 0.1, 0));
        assertThrows(IllegalArgumentException.class, () -> new LoadDependentEmission(350.0, 0.1, -10));

        LoadDependentEmission model = new LoadDependentEmission(350.0, 0.124, 50_000);
        assertEquals(306.60, model.eEmpty(), 1e-12);
        assertEquals(393.40, model.eFull(), 1e-12);
        assertEquals(0.5 * (model.eEmpty() + model.eFull()), model.eRef(), 1e-12);

        assertThrows(IllegalArgumentException.class, () -> model.arcGrams(-1.0, 100.0));
        assertThrows(IllegalArgumentException.class, () -> model.arcGrams(100.0, -1.0));
        assertThrows(IllegalArgumentException.class, () -> model.kappa(-0.1, AppConstant.CARBON_PRICE_PER_TON));
        assertThrows(IllegalArgumentException.class, () -> model.kappa(1.0, -1.0));
        assertThrows(IllegalArgumentException.class, () -> model.routeGramsArcForm(
                new double[]{100.0, 200.0}, new int[]{10, 20}));
        assertThrows(IllegalArgumentException.class, () -> model.routeGramsClosedForm(
                100.0, new double[]{50.0}, new int[]{10, 20}));
    }

    @Test
    void T1_closedFormEqualsArcForm() {
        Random rng = new Random(20261215L);

        // Edge case: empty routes
        LoadDependentEmission sample = new LoadDependentEmission(350.0, 0.124, 50_000);
        assertEquals(0.0, sample.routeGramsArcForm(new double[0], new int[0]), 0.0);
        assertEquals(0.0, sample.routeGramsClosedForm(new double[0], new int[0]), 0.0);
        assertEquals(
                sample.routeGramsArcForm(new double[]{1234.5}, new int[0]),
                sample.routeGramsClosedForm(new double[]{1234.5}, new int[0]),
                1e-12);

        for (int trial = 0; trial < 1000; trial++) {
            double eRef = 50.0 + rng.nextDouble() * 400.0;
            double delta = rng.nextDouble() * 0.99;
            int stops = 1 + rng.nextInt(40);
            int[] sizes = new int[stops];
            int totalLoad = 0;
            for (int k = 0; k < stops; k++) {
                sizes[k] = 1 + rng.nextInt(500);
                totalLoad += sizes[k];
            }
            int capacity = totalLoad + rng.nextInt(1000);

            double[] arcDistances = new double[stops + 1];
            double[] arrivals = new double[stops];
            double totalDist = 0.0;
            for (int t = 0; t < stops + 1; t++) {
                arcDistances[t] = 50.0 + rng.nextDouble() * 15_000.0;
                totalDist += arcDistances[t];
                if (t < stops) {
                    arrivals[t] = totalDist;
                }
            }

            LoadDependentEmission model = new LoadDependentEmission(eRef, delta, capacity);
            double arcForm = model.routeGramsArcForm(arcDistances, sizes);
            double closedFromArcs = model.routeGramsClosedForm(arcDistances, sizes);
            double closedFromArrivals = model.routeGramsClosedForm(totalDist, arrivals, sizes);

            double scale = Math.max(1.0, Math.abs(arcForm));
            assertEquals(arcForm, closedFromArcs, 1e-12 * scale, "Trial " + trial + " arc vs closedFromArcs");
            assertEquals(arcForm, closedFromArrivals, 1e-12 * scale, "Trial " + trial + " arc vs closedFromArrivals");
        }
    }

    @Test
    void T4_heavyFirstBeatsLightFirst() {
        // Symmetric triangle: depot=(0,0), A=(1000,0), B=(0,1000) in metres.
        // Both Depot->A->B->Depot and Depot->B->A->Depot have identical distance = 2000 + 1000*sqrt(2).
        double dDepotA = 1000.0;
        double dDepotB = 1000.0;
        double dAB = Math.hypot(1000.0, 1000.0);

        int qHeavy = 800; // scaled units (80 kg)
        int qLight = 100; // scaled units (10 kg)

        double[] arcDistancesHeavyFirst = {dDepotA, dAB, dDepotB};
        int[] sizesHeavyFirst = {qHeavy, qLight};

        double[] arcDistancesLightFirst = {dDepotB, dAB, dDepotA};
        int[] sizesLightFirst = {qLight, qHeavy};

        double eRef = 350.0;
        double delta = 0.124;
        int capacity = 1000;

        LoadDependentEmission m0 = new LoadDependentEmission(eRef, 0.0, capacity);
        double m0HeavyFirst = m0.routeGramsArcForm(arcDistancesHeavyFirst, sizesHeavyFirst);
        double m0LightFirst = m0.routeGramsArcForm(arcDistancesLightFirst, sizesLightFirst);
        assertEquals(m0HeavyFirst, m0LightFirst, 1e-12);

        LoadDependentEmission m1 = new LoadDependentEmission(eRef, delta, capacity);
        double m1HeavyFirst = m1.routeGramsArcForm(arcDistancesHeavyFirst, sizesHeavyFirst);
        double m1LightFirst = m1.routeGramsArcForm(arcDistancesLightFirst, sizesLightFirst);

        assertTrue(m1HeavyFirst < m1LightFirst,
                "Heavy-first M1 (" + m1HeavyFirst + ") must be strictly lower than light-first (" + m1LightFirst + ")");

        double expectedDiffGrams = m1.slopePerUnit() * (qHeavy - qLight) * dAB / 1000.0;
        assertEquals(expectedDiffGrams, m1LightFirst - m1HeavyFirst, 1e-12);
    }
}
