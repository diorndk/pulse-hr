package com.pulsehr.employee.service;

import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.domain.EmployeeStatus;
import com.pulsehr.employee.domain.Shift;

import java.math.BigDecimal;
import java.time.LocalTime;

/**
 * Flat, immutable JSON-friendly DTO yang disimpan di Redis untuk profil Employee + Shift.
 *
 * <p><b>TEACHING NOTE (JANGAN PERNAH Simpan JPA Entity Langsung di Redis!):</b>
 * Menyimpan entity Hibernate ke Redis (terutama pakai Java Serialization) sering meledak karena:
 * <ul>
 *   <li>{@code LazyInitializationException} atau proxy Hibernate ikut ter-serialize.</li>
 *   <li>Deploy baru yang mengubah 1 field entity langsung merusak deserialization seluruh cache lama!</li>
 * </ul>
 * Dengan menyimpan JSON DTO datar seperti {@code CachedEmployeeProfile}, ukuran payload kecil (~250 byte),
 * manusiawi dibaca lewat {@code redis-cli GET}, dan aman saat rolling deployment!
 */
public record CachedEmployeeProfile(
        Long employeeId,
        String employeeCode,
        String fullName,
        String email,
        EmployeeStatus status,
        BigDecimal baseMonthlySalary,
        Long shiftId,
        String shiftCode,
        String shiftName,
        LocalTime shiftStartTime,
        LocalTime shiftEndTime,
        int gracePeriodMinutes,
        String shiftTimezone
) {

    public static CachedEmployeeProfile from(Employee employee) {
        Shift shift = employee.getShift();
        return new CachedEmployeeProfile(
                employee.getId(),
                employee.getEmployeeCode(),
                employee.getFullName(),
                employee.getEmail(),
                employee.getStatus(),
                employee.getBaseMonthlySalary(),
                shift.getId(),
                shift.getCode(),
                shift.getName(),
                shift.getStartTime(),
                shift.getEndTime(),
                shift.getGracePeriodMinutes(),
                shift.getTimezone()
        );
    }

    /**
     * Merekonstruksi domain object {@link Employee} & {@link Shift} yang ringan (detached, in-memory)
     * agar semua {@code AttendanceValidationPolicy} dan {@code PunctualityEvaluator} bisa langsung memakainya
     * tanpa perlu menyentuh PostgreSQL sama sekali saat spike jam 08:00!
     */
    public Employee toDomainEmployee() {
        Shift shift = new Shift(
                shiftId,
                shiftCode,
                shiftName,
                shiftStartTime,
                shiftEndTime,
                gracePeriodMinutes,
                shiftTimezone
        );
        return new Employee(
                employeeId,
                employeeCode,
                fullName,
                email,
                status,
                shift,
                baseMonthlySalary
        );
    }
}
