package com.pulsehr.attendance.domain.policy;

import com.pulsehr.employee.domain.Employee;

import java.time.Instant;
import java.time.LocalDate;

/**
 * Immutable context object yang dikirimkan ke setiap {@link AttendanceValidationPolicy}.
 *
 * <p><b>TEACHING NOTE (Parameter Object Pattern + Immutability):</b>
 * Jika suatu hari kita menambahkan validasi baru (mis. IP address atau deviceId),
 * kita cukup menambahkan field di record ini tanpa mengubah signature method di 10 class policy!
 * Karena berbentuk {@code record}, objek ini 100% immutable dan aman dipakai lintas thread.
 */
public record ClockInContext(
        Employee employee,
        LocalDate workDate,
        Instant clockInAt,
        double latitude,
        double longitude
) {
}
