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
        Instant clockOutAt,
        AttendanceStatus status,
        int lateMinutes,
        Integer workDurationMinutes
) {

    public static AttendanceResponse from(AttendanceRecord record) {
        return new AttendanceResponse(
                record.getId(),
                record.getEmployeeId(),
                record.getWorkDate(),
                record.getClockInAt(),
                record.getClockOutAt(),
                record.getStatus(),
                record.getLateMinutes(),
                record.getWorkDurationMinutes()
        );
    }
}
