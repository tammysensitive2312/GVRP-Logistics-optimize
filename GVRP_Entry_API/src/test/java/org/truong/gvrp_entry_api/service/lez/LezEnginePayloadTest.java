package org.truong.gvrp_entry_api.service.lez;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import org.junit.jupiter.api.Test;
import org.truong.gvrp_entry_api.dto.request.EngineCallbackRequest;
import org.truong.gvrp_entry_api.dto.request.EngineDepotDTO;
import org.truong.gvrp_entry_api.dto.request.EngineOrderDTO;
import org.truong.gvrp_entry_api.dto.request.EngineVehicleDTO;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.truong.gvrp_entry_api.service.lez.LezFixtures.allDay;
import static org.truong.gvrp_entry_api.service.lez.LezFixtures.allowed;
import static org.truong.gvrp_entry_api.service.lez.LezFixtures.compilation;
import static org.truong.gvrp_entry_api.service.lez.LezFixtures.noZones;
import static org.truong.gvrp_entry_api.service.lez.LezFixtures.partial;
import static org.truong.gvrp_entry_api.service.lez.LezFixtures.square;
import static org.truong.gvrp_entry_api.service.lez.LezFixtures.zone;

/**
 * LEZ-002 AC-001, AC-007 and BR-084/085: the time-of-day fields of the engine request,
 * their JSON names, and the Entry reasons that depend on them.
 */
class LezEnginePayloadTest {

    private static final long PARTIAL_V = 1L;
    private static final long ALLOWED_V = 2L;
    private static final long BANNED_V = 3L;

    private static EngineOrderDTO order(long id) {
        EngineOrderDTO order = new EngineOrderDTO();
        order.setId(id);
        return order;
    }

    private static EngineVehicleDTO vehicle(long id) {
        EngineVehicleDTO vehicle = new EngineVehicleDTO();
        vehicle.setId(id);
        return vehicle;
    }

    private static EngineDepotDTO depot(long id) {
        EngineDepotDTO depot = new EngineDepotDTO();
        depot.setId(id);
        return depot;
    }

    private static CompiledRestrictions restrictions(CompiledRestrictions.VehicleRestriction... verdicts) {
        CompiledRestrictions restrictions = compilation("hash",
                zone("Z1", square(106.005, 9.995, 106.015, 10.005), "Old Quarter"), verdicts);
        restrictions.getOrderZones().put(11L, List.of("Z1"));
        restrictions.getDepotZones().put(1L, List.of("Z1"));
        return restrictions;
    }

    private static CompiledRestrictions.VehicleRestriction missingData(
            CompiledRestrictions.VehicleRestriction restriction) {
        restriction.getMissingAttributes().add("EMISSION_STANDARD");
        return restriction;
    }

    @Test
    void ac001_partialVehicleCarriesItsForbiddenMinutes_andZoneMembersCarryTheZone() {
        List<EngineOrderDTO> orders = List.of(order(11L), order(12L));
        List<EngineVehicleDTO> vehicles = List.of(vehicle(PARTIAL_V), vehicle(ALLOWED_V), vehicle(BANNED_V));
        List<EngineDepotDTO> depots = List.of(depot(1L), depot(2L));

        LezEnginePayload.apply(orders, vehicles, depots, restrictions(
                partial(PARTIAL_V, "Z1", new int[]{360, 540}), allowed(ALLOWED_V, "Z1"), allDay(BANNED_V, "Z1")));

        assertThat(orders.get(0).getLezSkills()).containsExactly("LEZ_Z1");
        assertThat(orders.get(0).getLezZones()).containsExactly("Z1");
        assertThat(orders.get(1).getLezSkills()).isEmpty();
        assertThat(orders.get(1).getLezZones()).isEmpty();
        assertThat(depots.get(0).getLezZones()).containsExactly("Z1");
        assertThat(depots.get(1).getLezZones()).isEmpty();

        assertThat(vehicles.get(0).getLezSkills()).containsExactly("LEZ_Z1");
        assertThat(vehicles.get(0).getLezForbidden()).containsOnlyKeys("Z1");
        assertThat(vehicles.get(0).getLezForbidden().get("Z1")).containsExactly(new int[]{360, 540});
        assertThat(vehicles.get(1).getLezSkills()).containsExactly("LEZ_Z1");
        assertThat(vehicles.get(1).getLezForbidden()).isEmpty();
        assertThat(vehicles.get(2).getLezSkills()).isEmpty();
        assertThat(vehicles.get(2).getLezForbidden()).isEmpty();
    }

    @Test
    void forbiddenMinutesAreCopied() {
        CompiledRestrictions.VehicleRestriction restriction = partial(PARTIAL_V, "Z1", new int[]{360, 540});
        List<EngineVehicleDTO> vehicles = List.of(vehicle(PARTIAL_V));

        LezEnginePayload.apply(List.of(order(11L)), vehicles, List.of(), restrictions(restriction));
        restriction.getForbidden().get(0)[0] = 0;

        assertThat(vehicles.get(0).getLezForbidden().get("Z1").get(0)).containsExactly(360, 540);
    }

    @Test
    void withoutTimeOfDayVerdicts_noNewFieldIsSet() {
        List<EngineOrderDTO> orders = List.of(order(11L));
        List<EngineVehicleDTO> vehicles = List.of(vehicle(ALLOWED_V), vehicle(BANNED_V));
        List<EngineDepotDTO> depots = List.of(depot(1L));

        LezEnginePayload.apply(orders, vehicles, depots, restrictions(allowed(ALLOWED_V, "Z1"), allDay(BANNED_V, "Z1")));

        assertThat(orders.get(0).getLezZones()).isEmpty();
        assertThat(depots.get(0).getLezZones()).isEmpty();
        assertThat(vehicles).allSatisfy(vehicle -> assertThat(vehicle.getLezForbidden()).isEmpty());
    }

    @Test
    void withoutZones_nothingIsSet() {
        List<EngineOrderDTO> orders = List.of(order(11L));
        List<EngineVehicleDTO> vehicles = List.of(vehicle(PARTIAL_V));

        LezEnginePayload.apply(orders, vehicles, List.of(depot(1L)), noZones("hash"));

        assertThat(orders.get(0).getLezSkills()).isEmpty();
        assertThat(vehicles.get(0).getLezSkills()).isEmpty();
        assertThat(vehicles.get(0).getLezForbidden()).isEmpty();
    }

    @Test
    void ac007_partialVehicleWithMissingData_mayNotEnter_andTheOrderHasNoCompliantVehicle() {
        CompiledRestrictions restrictions = restrictions(missingData(partial(PARTIAL_V, "Z1", new int[]{360, 540})));
        List<EngineOrderDTO> orders = List.of(order(11L));
        List<EngineVehicleDTO> vehicles = List.of(vehicle(PARTIAL_V));

        LezEnginePayload.apply(orders, vehicles, List.of(depot(1L)), restrictions);

        assertThat(vehicles.get(0).getLezSkills()).isEmpty();
        assertThat(vehicles.get(0).getLezForbidden()).isEmpty();
        assertThat(orders.get(0).getLezZones()).isEmpty();
        assertThat(RouteComplianceService.noCompliantVehicle(restrictions, 11L)).isTrue();
    }

    @Test
    void partialVehicleWithCompleteData_isACompliantVehicle() {
        assertThat(RouteComplianceService.noCompliantVehicle(
                restrictions(partial(PARTIAL_V, "Z1", new int[]{360, 540})), 11L)).isFalse();
    }

    @Test
    void verdictTruthTable() {
        assertThat(allDay(1L, "Z1").mayEnter()).isFalse();
        assertThat(allowed(1L, "Z1").mayEnter()).isTrue();
        assertThat(allowed(1L, "Z1").timeRestricted()).isFalse();
        assertThat(missingData(allowed(1L, "Z1")).mayEnter()).isTrue();
        assertThat(partial(1L, "Z1", new int[]{360, 540}).timeRestricted()).isTrue();
        assertThat(missingData(partial(1L, "Z1", new int[]{360, 540})).mayEnter()).isFalse();
        assertThat(missingData(partial(1L, "Z1", new int[]{360, 540})).timeRestricted()).isFalse();
    }

    @Test
    void timeRestrictedReason_namesTheZone_andIsNullWithoutATimeRestrictedVehicle() {
        assertThat(RouteComplianceService.timeRestrictedReason(
                restrictions(partial(PARTIAL_V, "Z1", new int[]{360, 540})), 11L))
                .contains("\"Old Quarter\"");
        assertThat(RouteComplianceService.timeRestrictedReason(restrictions(allowed(ALLOWED_V, "Z1")), 11L))
                .isNull();

        CompiledRestrictions unusable = restrictions(partial(PARTIAL_V, "Z1", new int[]{360, 540}));
        unusable.getUnusableVehicles().add(new CompiledRestrictions.UnusableVehicle(PARTIAL_V, "parked", "Z1"));
        assertThat(RouteComplianceService.timeRestrictedReason(unusable, 11L)).isNull();
    }

    // ---------- JSON names (global SNAKE_CASE) ----------

    private static final ObjectMapper SNAKE = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

    @Test
    void newFieldsUseSnakeCase_andAreOmittedWhenEmpty() throws Exception {
        EngineVehicleDTO vehicle = vehicle(PARTIAL_V);
        EngineOrderDTO order = order(11L);
        EngineDepotDTO depot = depot(1L);
        assertThat(SNAKE.valueToTree(vehicle).has("lez_forbidden")).isFalse();
        assertThat(SNAKE.valueToTree(order).has("lez_zones")).isFalse();
        assertThat(SNAKE.valueToTree(depot).has("lez_zones")).isFalse();

        vehicle.getLezForbidden().put("Z1", List.of(new int[]{360, 540}));
        order.getLezZones().add("Z1");
        depot.getLezZones().add("Z1");
        JsonNode vehicleJson = SNAKE.valueToTree(vehicle);
        assertThat(vehicleJson.at("/lez_forbidden/Z1/0/1").asInt()).isEqualTo(540);
        assertThat(SNAKE.valueToTree(order).at("/lez_zones/0").asText()).isEqualTo("Z1");
        assertThat(SNAKE.valueToTree(depot).at("/lez_zones/0").asText()).isEqualTo("Z1");

        EngineCallbackRequest.UnassignedOrderData data = SNAKE.readValue(
                "{\"order_id\":12,\"reason\":\"r\",\"reason_code\":\"LEZ_TIME_RESTRICTED\"}",
                EngineCallbackRequest.UnassignedOrderData.class);
        assertThat(data.getReasonCode()).isEqualTo("LEZ_TIME_RESTRICTED");
    }
}
