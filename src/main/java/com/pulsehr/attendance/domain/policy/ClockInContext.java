package com.pulsehr.attendance.domain.policy;

import com.pulsehr.employee.domain.Employee;
import com.pulsehr.tenant.feature.TenantFeatureContext;

import java.time.Instant;
import java.time.LocalDate;

/**
 * Immutable context passed to every {@link AttendanceValidationPolicy}.
 */
public record ClockInContext(
        Employee employee,
        LocalDate workDate,
        Instant clockInAt,
        double latitude,
        double longitude,
        boolean wfh,
        String clientIp,
        TenantFeatureContext tenantFeatures
) {
    public ClockInContext(Employee employee,
                          LocalDate workDate,
                          Instant clockInAt,
                          double latitude,
                          double longitude) {
        this(employee, workDate, clockInAt, latitude, longitude, false, null,
                TenantFeatureContext.defaultContext(employee.getTenantId()));
    }
}
