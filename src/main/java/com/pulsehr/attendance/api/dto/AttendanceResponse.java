package com.pulsehr.attendance.api.dto;

import com.pulsehr.attendance.domain.AttendanceRecord;
import com.pulsehr.attendance.domain.AttendanceStatus;

import java.time.Instant;
import java.time.LocalDate;

/**
 * Response DTO untuk data absensi karyawan.
 * Menggunakan Static Factory Method {@link #from(AttendanceRecord)} untuk mapping eksplisit & type-safe.
 */
public record AttendanceResponse(
        Long id,
        Long employeeId,
        LocalDate workDate,
        Instant clockInAt,
        Instant breakOutAt,
        Instant breakInAt,
        Instant clockOutAt,
        AttendanceStatus status,
        int lateMinutes,
        int breakDurationMinutes,
        Integer workDurationMinutes
) {

    public AttendanceResponse(Long id,
                              Long employeeId,
                              LocalDate workDate,
                              Instant clockInAt,
                              Instant clockOutAt,
                              AttendanceStatus status,
                              int lateMinutes,
                              Integer workDurationMinutes) {
        this(id, employeeId, workDate, clockInAt, null, null, clockOutAt, status, lateMinutes, 0, workDurationMinutes);
    }

    public static AttendanceResponse from(AttendanceRecord record) {
        return new AttendanceResponse(
                record.getId(),
                record.getEmployeeId(),
                record.getWorkDate(),
                record.getClockInAt(),
                record.getBreakOutAt(),
                record.getBreakInAt(),
                record.getClockOutAt(),
                record.getStatus(),
                record.getLateMinutes(),
                record.getBreakDurationMinutes(),
                record.getWorkDurationMinutes()
        );
    }
}
