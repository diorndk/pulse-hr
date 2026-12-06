package com.pulsehr.attendance.api.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

/**
 * Request DTO for Clock-In / Punch operations.
 *
 * <p>Security hardening: {@code clientIp} and {@code wfh} are intentionally excluded from client
 * input — IP is resolved from the TCP/reverse-proxy layer and WFH eligibility is read from the
 * HR-controlled {@code Employee} profile on the server.
 */
public record ClockInRequest(
        @Positive(message = "employeeId must be positive")
        Long employeeId,

        @NotNull(message = "latitude is required")
        @DecimalMin(value = "-90.0", message = "latitude must be >= -90")
        @DecimalMax(value = "90.0", message = "latitude must be <= 90")
        Double latitude,

        @NotNull(message = "longitude is required")
        @DecimalMin(value = "-180.0", message = "longitude must be >= -180")
        @DecimalMax(value = "180.0", message = "longitude must be <= 180")
        Double longitude
) {
}
