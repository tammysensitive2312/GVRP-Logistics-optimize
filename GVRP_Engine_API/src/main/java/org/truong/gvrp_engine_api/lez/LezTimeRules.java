package org.truong.gvrp_engine_api.lez;

import org.truong.gvrp_engine_api.model.Depot;
import org.truong.gvrp_engine_api.model.EngineOptimizationRequest;
import org.truong.gvrp_engine_api.model.Order;
import org.truong.gvrp_engine_api.model.Vehicle;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Time-of-day zone restrictions of one optimisation request (LEZ-002 design §2, §3).
 *
 * <p>For every vehicle with a time restriction, the forbidden windows that apply at
 * each location (order or depot) inside a restricted zone, in seconds of the service
 * date. The engine stays law-free: it knows zone keys, membership and minutes only,
 * all compiled by Entry. Immutable and thread-safe.
 *
 * <p>Identifiers follow {@code OptimizationService}: vehicles {@code vehicle-<id>},
 * orders {@code order-<id>}, depots {@code depot-<id>}.
 */
public final class LezTimeRules {

    public static final int MAX_ZONE_KEY_LENGTH = 64;
    public static final int MAX_INTERVALS_PER_ZONE = 48;
    public static final int MAX_ZONES_PER_ENTRY = 100;
    public static final int DAY_MINUTES = 1440;
    /** Presence at or after this second of the service date cannot be judged: fail closed. */
    public static final double DAY_SECONDS = DAY_MINUTES * 60d;

    /** One forbidden window {@code [start, end)} in seconds of the service date. */
    public record Window(double start, double end, String zoneKey) {
    }

    private static final LezTimeRules NONE = new LezTimeRules(Map.of());

    /** vehicle id → location id → forbidden windows sorted by start. */
    private final Map<String, Map<String, List<Window>>> windowsByVehicle;

    private LezTimeRules(Map<String, Map<String, List<Window>>> windowsByVehicle) {
        this.windowsByVehicle = windowsByVehicle;
    }

    /** Rules of a request without time-of-day restrictions. */
    public static LezTimeRules none() {
        return NONE;
    }

    public static String vehicleId(Long id) {
        return "vehicle-" + id;
    }

    public static String orderLocationId(Long id) {
        return "order-" + id;
    }

    public static String depotLocationId(Long id) {
        return "depot-" + id;
    }

    /**
     * Refuses malformed LEZ fields before the job is queued (design §2.3): an interval
     * that is not two integers with {@code 0 <= start < end <= 1440}, an empty interval
     * list, a blank or over-long zone key, or more entries than the bounds allow.
     *
     * @throws IllegalArgumentException naming the vehicle, order or depot
     */
    public static void validate(EngineOptimizationRequest request) {
        if (request == null) {
            return;
        }
        if (request.getVehicles() != null) {
            for (Vehicle vehicle : request.getVehicles()) {
                if (vehicle == null || vehicle.getLezForbidden() == null) {
                    continue;
                }
                String owner = "Vehicle " + vehicle.getId();
                Map<String, List<int[]>> forbidden = vehicle.getLezForbidden();
                if (forbidden.size() > MAX_ZONES_PER_ENTRY) {
                    throw new IllegalArgumentException(owner + ": lez_forbidden lists more than "
                            + MAX_ZONES_PER_ENTRY + " zones");
                }
                for (Map.Entry<String, List<int[]>> entry : forbidden.entrySet()) {
                    requireZoneKey(entry.getKey(), owner);
                    List<int[]> intervals = entry.getValue();
                    if (intervals == null || intervals.isEmpty()) {
                        throw new IllegalArgumentException(owner + ": lez_forbidden." + entry.getKey()
                                + " must list at least one interval");
                    }
                    if (intervals.size() > MAX_INTERVALS_PER_ZONE) {
                        throw new IllegalArgumentException(owner + ": lez_forbidden." + entry.getKey()
                                + " lists more than " + MAX_INTERVALS_PER_ZONE + " intervals");
                    }
                    for (int[] interval : intervals) {
                        if (interval == null || interval.length != 2 || interval[0] < 0
                                || interval[1] > DAY_MINUTES || interval[0] >= interval[1]) {
                            throw new IllegalArgumentException(owner + ": lez_forbidden." + entry.getKey()
                                    + " needs [start, end] minutes with 0 <= start < end <= " + DAY_MINUTES);
                        }
                    }
                }
            }
        }
        if (request.getOrders() != null) {
            for (Order order : request.getOrders()) {
                if (order != null) {
                    requireZoneKeys(order.getLezZones(), "Order " + order.getId());
                }
            }
        }
        if (request.getDepots() != null) {
            for (Depot depot : request.getDepots()) {
                if (depot != null) {
                    requireZoneKeys(depot.getLezZones(), "Depot " + depot.getId());
                }
            }
        }
    }

    /** Validated rules of the request; {@link #none()} when nothing is restricted. */
    public static LezTimeRules from(EngineOptimizationRequest request) {
        validate(request);
        if (request == null || request.getVehicles() == null) {
            return NONE;
        }

        Map<String, Set<String>> zonesByLocation = new HashMap<>();
        if (request.getOrders() != null) {
            for (Order order : request.getOrders()) {
                if (order != null && order.getLezZones() != null && !order.getLezZones().isEmpty()) {
                    zonesByLocation.put(orderLocationId(order.getId()), new LinkedHashSet<>(order.getLezZones()));
                }
            }
        }
        if (request.getDepots() != null) {
            for (Depot depot : request.getDepots()) {
                if (depot != null && depot.getLezZones() != null && !depot.getLezZones().isEmpty()) {
                    zonesByLocation.put(depotLocationId(depot.getId()), new LinkedHashSet<>(depot.getLezZones()));
                }
            }
        }
        if (zonesByLocation.isEmpty()) {
            return NONE;
        }

        Map<String, Map<String, List<Window>>> result = new HashMap<>();
        for (Vehicle vehicle : request.getVehicles()) {
            if (vehicle == null || vehicle.getLezForbidden() == null || vehicle.getLezForbidden().isEmpty()) {
                continue;
            }
            Map<String, List<Window>> byLocation = new HashMap<>();
            for (Map.Entry<String, Set<String>> location : zonesByLocation.entrySet()) {
                List<Window> windows = new ArrayList<>();
                for (String zoneKey : location.getValue()) {
                    List<int[]> intervals = vehicle.getLezForbidden().get(zoneKey);
                    if (intervals == null) {
                        continue;
                    }
                    for (int[] interval : intervals) {
                        windows.add(new Window(interval[0] * 60d, interval[1] * 60d, zoneKey));
                    }
                }
                if (!windows.isEmpty()) {
                    windows.sort(Comparator.comparingDouble(Window::start).thenComparingDouble(Window::end));
                    byLocation.put(location.getKey(), List.copyOf(windows));
                }
            }
            if (!byLocation.isEmpty()) {
                result.put(vehicleId(vehicle.getId()), Map.copyOf(byLocation));
            }
        }
        return result.isEmpty() ? NONE : new LezTimeRules(Map.copyOf(result));
    }

    /** True when some vehicle has a forbidden window at some location of the request. */
    public boolean isActive() {
        return !windowsByVehicle.isEmpty();
    }

    /** True when the vehicle has a forbidden window at some location of the request. */
    public boolean restricts(String vehicleId) {
        return vehicleId != null && windowsByVehicle.containsKey(vehicleId);
    }

    /** Forbidden windows of the vehicle at the location, sorted by start; empty when none. */
    public List<Window> windowsAt(String vehicleId, String locationId) {
        Map<String, List<Window>> byLocation = vehicleId == null ? null : windowsByVehicle.get(vehicleId);
        if (byLocation == null || locationId == null) {
            return List.of();
        }
        return byLocation.getOrDefault(locationId, List.of());
    }

    /** Zone keys whose windows restrict the vehicle at the location, in window order. */
    public Set<String> zonesAt(String vehicleId, String locationId) {
        Set<String> zones = new LinkedHashSet<>();
        for (Window window : windowsAt(vehicleId, locationId)) {
            zones.add(window.zoneKey());
        }
        return zones;
    }

    private static void requireZoneKeys(Collection<String> keys, String owner) {
        if (keys == null) {
            return;
        }
        if (keys.size() > MAX_ZONES_PER_ENTRY) {
            throw new IllegalArgumentException(owner + ": lez_zones lists more than " + MAX_ZONES_PER_ENTRY + " zones");
        }
        for (String key : keys) {
            requireZoneKey(key, owner);
        }
    }

    private static void requireZoneKey(String key, String owner) {
        if (key == null || key.isBlank() || key.length() > MAX_ZONE_KEY_LENGTH) {
            throw new IllegalArgumentException(owner + ": LEZ zone keys must be 1-" + MAX_ZONE_KEY_LENGTH
                    + " characters");
        }
    }
}
