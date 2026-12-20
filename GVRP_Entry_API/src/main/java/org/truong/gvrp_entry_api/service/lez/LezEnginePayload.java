package org.truong.gvrp_entry_api.service.lez;

import org.truong.gvrp_entry_api.dto.request.EngineDepotDTO;
import org.truong.gvrp_entry_api.dto.request.EngineOrderDTO;
import org.truong.gvrp_entry_api.dto.request.EngineVehicleDTO;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * LEZ fields of the engine request, derived only from the job's compiled
 * restrictions (LEZ-001 design §5.1, LEZ-002 design §2). Pure: no I/O.
 *
 * <ul>
 *   <li>{@code LEZ_<key>} skill on every order inside zone {@code key};</li>
 *   <li>{@code LEZ_<key>} skill on every vehicle that may enter zone {@code key} at
 *       some hour ({@link CompiledRestrictions.VehicleRestriction#mayEnter()});</li>
 *   <li>{@code lez_forbidden} on every vehicle restricted by time of day in a zone, and
 *       {@code lez_zones} on the orders and depots inside such zones only. A job
 *       without time-of-day restrictions therefore sends the previous payload.</li>
 * </ul>
 */
public final class LezEnginePayload {

    private LezEnginePayload() {
    }

    public static void apply(List<EngineOrderDTO> orders,
                             List<EngineVehicleDTO> vehicles,
                             List<EngineDepotDTO> depots,
                             CompiledRestrictions restrictions) {
        if (restrictions == null || !restrictions.hasZones()) {
            return;
        }
        for (EngineOrderDTO order : orders) {
            for (String key : restrictions.orderZoneKeys(order.getId())) {
                order.getLezSkills().add(CompiledRestrictions.skillOf(key));
            }
        }

        Set<String> timeRestrictedZones = new LinkedHashSet<>();
        for (EngineVehicleDTO vehicle : vehicles) {
            for (CompiledRestrictions.CompiledZone zone : restrictions.getZones()) {
                CompiledRestrictions.VehicleRestriction restriction =
                        restrictions.restriction(vehicle.getId(), zone.getKey());
                if (restriction == null || !restriction.mayEnter()) {
                    continue;
                }
                vehicle.getLezSkills().add(CompiledRestrictions.skillOf(zone.getKey()));
                if (restriction.timeRestricted()) {
                    vehicle.getLezForbidden().put(zone.getKey(), copyOf(restriction.getForbidden()));
                    timeRestrictedZones.add(zone.getKey());
                }
            }
        }
        if (timeRestrictedZones.isEmpty()) {
            return;
        }

        for (EngineOrderDTO order : orders) {
            for (String key : restrictions.orderZoneKeys(order.getId())) {
                if (timeRestrictedZones.contains(key)) {
                    order.getLezZones().add(key);
                }
            }
        }
        for (EngineDepotDTO depot : depots) {
            for (String key : restrictions.depotZoneKeys(depot.getId())) {
                if (timeRestrictedZones.contains(key)) {
                    depot.getLezZones().add(key);
                }
            }
        }
    }

    private static List<int[]> copyOf(List<int[]> intervals) {
        List<int[]> copy = new ArrayList<>(intervals.size());
        for (int[] interval : intervals) {
            copy.add(interval.clone());
        }
        return copy;
    }
}
