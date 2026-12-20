package org.truong.gvrp_engine_api.lez;

import org.junit.jupiter.api.Test;
import org.truong.gvrp_engine_api.model.EngineOptimizationRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** LEZ-002 design §2: request fields to forbidden windows per vehicle and location. */
class LezTimeRulesTest {

    @Test
    void requestWithoutLezFields_hasNoRules() {
        LezTimeRules rules = new LezTestSupport.Rules().order(1L).depot(1L).build();

        assertSame(LezTimeRules.none(), rules);
        assertFalse(rules.isActive());
        assertFalse(rules.restricts("vehicle-1"));
        assertTrue(rules.windowsAt("vehicle-1", "order-1").isEmpty());
    }

    @Test
    void forbiddenZoneWithoutAnyLocation_hasNoRules() {
        LezTimeRules rules = new LezTestSupport.Rules()
                .forbid(1L, "Z9", 480, 600)
                .order(1L, "Z1")
                .build();

        assertFalse(rules.isActive(), "a window in a zone that no order or depot is in restricts nothing");
    }

    @Test
    void windowsApplyToTheVehicleAtLocationsInsideTheZone_inSeconds() {
        LezTimeRules rules = new LezTestSupport.Rules()
                .forbid(1L, "Z1", 360, 540)
                .order(1L, "Z1")
                .order(2L)
                .depot(1L, "Z1")
                .build();

        assertTrue(rules.isActive());
        assertTrue(rules.restricts("vehicle-1"));
        assertFalse(rules.restricts("vehicle-2"));
        assertEquals(List.of(new LezTimeRules.Window(21_600, 32_400, "Z1")), rules.windowsAt("vehicle-1", "order-1"));
        assertEquals(List.of(new LezTimeRules.Window(21_600, 32_400, "Z1")), rules.windowsAt("vehicle-1", "depot-1"));
        assertTrue(rules.windowsAt("vehicle-1", "order-2").isEmpty());
        assertTrue(rules.windowsAt("vehicle-2", "order-1").isEmpty());
        assertEquals(Set.of("Z1"), rules.zonesAt("vehicle-1", "order-1"));
    }

    @Test
    void windowsOfOverlappingZonesAreMergedInStartOrder() {
        LezTimeRules rules = new LezTestSupport.Rules()
                .forbid(1L, "Z1", 960, 1140, 420, 540)
                .forbid(1L, "Z2", 600, 660)
                .order(1L, "Z1", "Z2")
                .build();

        List<LezTimeRules.Window> windows = rules.windowsAt("vehicle-1", "order-1");
        assertEquals(List.of(
                new LezTimeRules.Window(25_200, 32_400, "Z1"),
                new LezTimeRules.Window(36_000, 39_600, "Z2"),
                new LezTimeRules.Window(57_600, 68_400, "Z1")), windows);
    }

    @Test
    void validRequest_passesValidation() {
        EngineOptimizationRequest request = new LezTestSupport.Rules()
                .forbid(1L, "Z1", 0, 1440)
                .order(1L, "Z1")
                .request();

        assertDoesNotThrow(() -> LezTimeRules.validate(request));
    }

    @Test
    void malformedIntervals_areRefused() {
        assertRefused(new LezTestSupport.Rules().forbid(1L, "Z1", 540, 540).order(1L, "Z1"));
        assertRefused(new LezTestSupport.Rules().forbid(1L, "Z1", 600, 540).order(1L, "Z1"));
        assertRefused(new LezTestSupport.Rules().forbid(1L, "Z1", -1, 540).order(1L, "Z1"));
        assertRefused(new LezTestSupport.Rules().forbid(1L, "Z1", 480, 1441).order(1L, "Z1"));

        EngineOptimizationRequest threeNumbers = new LezTestSupport.Rules().forbid(1L, "Z1", 480, 540).request();
        threeNumbers.getVehicles().get(0).getLezForbidden().get("Z1").set(0, new int[]{480, 540, 600});
        assertThrows(IllegalArgumentException.class, () -> LezTimeRules.validate(threeNumbers));

        EngineOptimizationRequest empty = new LezTestSupport.Rules().forbid(1L, "Z1").request();
        assertThrows(IllegalArgumentException.class, () -> LezTimeRules.validate(empty));
    }

    @Test
    void zoneKeysAndSizesAreBounded() {
        assertRefused(new LezTestSupport.Rules().forbid(1L, " ", 480, 540));
        assertRefused(new LezTestSupport.Rules().order(1L, "Z".repeat(LezTimeRules.MAX_ZONE_KEY_LENGTH + 1)));
        assertRefused(new LezTestSupport.Rules().depot(1L, ""));

        int[] tooMany = new int[2 * (LezTimeRules.MAX_INTERVALS_PER_ZONE + 1)];
        for (int i = 0; i <= LezTimeRules.MAX_INTERVALS_PER_ZONE; i++) {
            tooMany[2 * i] = i * 10;
            tooMany[2 * i + 1] = i * 10 + 5;
        }
        assertRefused(new LezTestSupport.Rules().forbid(1L, "Z1", tooMany));

        List<String> zones = new ArrayList<>();
        for (int i = 0; i <= LezTimeRules.MAX_ZONES_PER_ENTRY; i++) {
            zones.add("Z" + i);
        }
        assertRefused(new LezTestSupport.Rules().order(1L, zones.toArray(String[]::new)));
    }

    @Test
    void refusalNamesTheVehicle() {
        EngineOptimizationRequest request = new LezTestSupport.Rules().forbid(42L, "Z1", 600, 540).request();

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> LezTimeRules.validate(request));
        assertTrue(error.getMessage().contains("42"), error.getMessage());
        assertTrue(error.getMessage().contains("lez_forbidden"), error.getMessage());
    }

    private static void assertRefused(LezTestSupport.Rules rules) {
        EngineOptimizationRequest request = rules.request();
        assertThrows(IllegalArgumentException.class, () -> LezTimeRules.validate(request));
        assertThrows(IllegalArgumentException.class, () -> LezTimeRules.from(request));
    }
}
