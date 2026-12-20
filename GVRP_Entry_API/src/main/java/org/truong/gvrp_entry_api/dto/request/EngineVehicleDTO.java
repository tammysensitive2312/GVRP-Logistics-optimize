package org.truong.gvrp_entry_api.dto.request;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
public class EngineVehicleDTO {
    private Long id;
    private String vehicleLicensePlate;

    private Long vehicleTypeId;
    private Long startDepotId;
    private Long endDepotId;

    /**
     * LEZ skills compiled by Entry ({@code LEZ_<zoneKey>}): one per enabled zone
     * the vehicle is <em>not</em> {@code ALL_DAY} restricted in. Omitted when
     * empty, so jobs without zones send exactly the previous payload.
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Set<String> lezSkills = new LinkedHashSet<>();

    /**
     * Forbidden {@code [start, end)} minute intervals of the service date per zone key,
     * for every zone the vehicle may enter but not at every hour (LEZ-002, verdict
     * {@code PARTIAL} without missing data). Omitted when empty, so jobs without
     * time-of-day restrictions send exactly the previous payload.
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, List<int[]>> lezForbidden = new LinkedHashMap<>();
}
