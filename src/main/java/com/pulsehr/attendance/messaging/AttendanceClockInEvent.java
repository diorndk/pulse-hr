package com.pulsehr.attendance.messaging;

import com.pulsehr.attendance.domain.AttendanceStatus;
import com.pulsehr.attendance.domain.PunchType;

import java.time.Instant;
import java.time.LocalDate;

/**
 * Immutable Kafka event payload for all 4 daily attendance spikes
 * ({@code CLOCK_IN}, {@code BREAK_OUT}, {@code BREAK_IN}, {@code CLOCK_OUT}).
 * Partitioned by {@code tenantId:employeeId} to guarantee strict FIFO ordering per employee.
 */
public record AttendanceClockInEvent(
        String eventId,
        Long tenantId,
        Long employeeId,
        PunchType punchType,
        LocalDate workDate,
        Instant clockInAt,
        double latitude,
        double longitude,
        AttendanceStatus status,
        int lateMinutes,
        String idempotencyKey,
        String correlationId
) {
    public AttendanceClockInEvent {
        if (punchType == null) {
            punchType = PunchType.CLOCK_IN;
        }
    }

    public AttendanceClockInEvent(String eventId,
                                  Long tenantId,
                                  Long employeeId,
                                  LocalDate workDate,
                                  Instant clockInAt,
                                  double latitude,
                                  double longitude,
                                  AttendanceStatus status,
                                  int lateMinutes,
                                  String idempotencyKey,
                                  String correlationId) {
        this(eventId, tenantId, employeeId, PunchType.CLOCK_IN, workDate, clockInAt,
                latitude, longitude, status, lateMinutes, idempotencyKey, correlationId);
    }
}
