package org.truong.gvrp_entry_api.dto.request;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;
import org.truong.gvrp_entry_api.entity.enums.VehicleSkill;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.util.LinkedHashSet;
import java.util.Set;

@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
public class EngineOrderDTO {
    private Long id;
    private String orderCode;

    private Double latitude;
    private Double longitude;

    private BigDecimal demand;

    private LocalTime timeWindowStart;
    private LocalTime timeWindowEnd;

    private Integer serviceTime;

    private Integer priority;

    private Set<VehicleSkill> requiredSkills = new LinkedHashSet<>();

    /**
     * LEZ skills compiled by Entry ({@code LEZ_<zoneKey>}): one per enabled zone
     * the order lies in. Omitted when empty, so jobs without zones send exactly
     * the previous payload.
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Set<String> lezSkills = new LinkedHashSet<>();

    /**
     * Keys of the zones the order lies in where some vehicle of the request is
     * restricted by time of day (LEZ-002). Omitted when empty.
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Set<String> lezZones = new LinkedHashSet<>();
}
