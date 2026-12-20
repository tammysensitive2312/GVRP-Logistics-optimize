package org.truong.gvrp_engine_api.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.*;

@Getter
@Setter
@AllArgsConstructor
@NoArgsConstructor
public class UnassignedOrder {
    private Long orderId;
    private String orderCode;
    private String reason;

    /**
     * Machine-readable screening code, e.g. {@code LEZ_TIME_RESTRICTED} (LEZ-002).
     * Omitted from the callback when null, so ordinary results are unchanged.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String reasonCode;

    /** The constructor that predates {@link #reasonCode}. */
    public UnassignedOrder(Long orderId, String orderCode, String reason) {
        this(orderId, orderCode, reason, null);
    }
}
