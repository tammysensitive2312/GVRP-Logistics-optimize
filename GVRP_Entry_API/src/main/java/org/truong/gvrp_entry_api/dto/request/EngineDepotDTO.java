package org.truong.gvrp_entry_api.dto.request;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

import java.util.LinkedHashSet;
import java.util.Set;

@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
public class EngineDepotDTO {
    private Long id;
    private String name;
    private String address;

    private Double latitude;
    private Double longitude;

    /**
     * Keys of the zones the depot lies in where some vehicle of the request is
     * restricted by time of day (LEZ-002). Omitted when empty.
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Set<String> lezZones = new LinkedHashSet<>();
}
