package org.truong.gvrp_engine_api.model;

import lombok.*;

import java.util.LinkedHashSet;
import java.util.Set;

@Getter
@Setter
@AllArgsConstructor
@NoArgsConstructor
public class Depot {
    private Long id;
    private String name;
    private String address;
    private Double latitude;
    private Double longitude;

    /**
     * Keys of the zones the depot lies in where some vehicle of the request is
     * restricted by time of day (LEZ-002); empty otherwise.
     */
    private Set<String> lezZones = new LinkedHashSet<>();

    /** The constructor that predates {@link #lezZones}. */
    public Depot(Long id, String name, String address, Double latitude, Double longitude) {
        this(id, name, address, latitude, longitude, new LinkedHashSet<>());
    }
}
