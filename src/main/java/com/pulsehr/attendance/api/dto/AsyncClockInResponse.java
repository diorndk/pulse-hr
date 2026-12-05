package com.pulsehr.attendance.api.dto;

import com.pulsehr.attendance.domain.AttendanceStatus;

import java.time.Instant;
import java.time.LocalDate;

/**
 * Response DTO untuk endpoint High-Throughput Async Clock-In ({@code POST /api/v2/attendance/clock-in}).
 * Mengembalikan HTTP {@code 202 Accepted} begitu event diterima Kafka (tanpa menunggu DB write!).
 */
public record AsyncClockInResponse(
        String eventId,
        Long employeeId,
        LocalDate workDate,
        Instant acceptedAt,
        AttendanceStatus evaluatedStatus,
        int lateMinutes,
        String message
) {
}
