package com.pulsehr.attendance.api.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

/**
 * Request DTO untuk operasi Clock-In.
 *
 * <p><b>TEACHING NOTE (Never Expose JPA Entity Directly in API!):</b>
 * Memisahkan DTO dari JPA Entity mencegah:
 * <ul>
 *   <li><b>Mass Assignment Vulnerability</b> (client memanipulasi field sensitif seperti {@code status} atau {@code lateMinutes}).</li>
 *   <li><b>Accidental Lazy Loading / Infinite JSON Recursion</b> saat Jackson men-serialize entity.</li>
 *   <li>Breaking API contract ketika struktur tabel database berubah.</li>
 * </ul>
 */
public record ClockInRequest(
        @NotNull(message = "employeeId is required")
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
