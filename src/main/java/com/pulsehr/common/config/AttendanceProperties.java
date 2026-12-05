package com.pulsehr.common.config;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Type-safe & immutable configuration untuk domain Attendance.
 *
 * <p><b>TEACHING NOTE (Java 21 Record + Fail-Fast Startup):</b>
 * <ul>
 *   <li>Menggunakan Java {@code record} menjamin konfigurasi bersifat <b>immutable</b>
 *       (thread-safe secara otomatis tanpa {@code synchronized} atau {@code volatile}).</li>
 *   <li>Anotasi {@code @Validated} memastikan aplikasi langsung gagal saat startup (fail-fast)
 *       jika ada konfigurasi yang salah di environment variable/YAML, bukan meledak diam-diam
 *       saat karyawan mulai absen jam 08:00.</li>
 * </ul>
 */
@Validated
@ConfigurationProperties(prefix = "pulsehr.attendance")
public record AttendanceProperties(
        @DecimalMin("-90.0") @DecimalMax("90.0") double officeLatitude,
        @DecimalMin("-180.0") @DecimalMax("180.0") double officeLongitude,
        @Positive double allowedRadiusMeters,
        @Positive int maxEarlyClockInMinutes
) {
}
