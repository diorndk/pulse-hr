package com.pulsehr.employee.service;

import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.domain.EmployeeStatus;
import com.pulsehr.employee.domain.Shift;

import java.math.BigDecimal;
import java.time.LocalTime;

/**
 * Flat, immutable JSON-friendly DTO cached in Redis for Employee + Shift profiles.
 */
public record CachedEmployeeProfile(
        Long tenantId,
        Long employeeId,
        String employeeCode,
        String fullName,
        String email,
        EmployeeStatus status,
        BigDecimal baseMonthlySalary,
        String customAttributesJson,
        String idpSubject,
        boolean wfhEligible,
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
                employee.getTenantId(),
                employee.getId(),
                employee.getEmployeeCode(),
                employee.getFullName(),
                employee.getEmail(),
                employee.getStatus(),
                employee.getBaseMonthlySalary(),
                employee.getCustomAttributesJson(),
                employee.getIdpSubject(),
                employee.isWfhEligible(),
                shift.getId(),
                shift.getCode(),
                shift.getName(),
                shift.getStartTime(),
                shift.getEndTime(),
                shift.getGracePeriodMinutes(),
                shift.getTimezone()
        );
    }

    public Employee toDomainEmployee() {
        Shift shift = new Shift(
                shiftId,
                tenantId,
                shiftCode,
                shiftName,
                shiftStartTime,
                shiftEndTime,
                gracePeriodMinutes,
                shiftTimezone
        );
        return new Employee(
                employeeId,
                tenantId,
                employeeCode,
                fullName,
                email,
                status,
                shift,
                baseMonthlySalary,
                customAttributesJson,
                idpSubject,
                wfhEligible
        );
    }
}
