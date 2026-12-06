package com.pulsehr.attendance.api.dto;

import com.pulsehr.attendance.domain.PunchType;

import java.time.Instant;

/**
 * End-to-end delivery & processing status DTO for asynchronous V2 attendance events
 * ({@code PENDING}, {@code PERSISTED}, {@code DUPLICATE}, or {@code REJECTED}).
 */
public record AttendanceEventStatusResponse(
        String eventId,
        Long employeeId,
        PunchType punchType,
        String status,
        String reason,
        Instant processedAt
) {
}
