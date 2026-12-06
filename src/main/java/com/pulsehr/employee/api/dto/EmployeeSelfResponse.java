package com.pulsehr.employee.api.dto;

import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.domain.EmployeeStatus;

/**
 * Redacted self-service employee profile DTO for {@code GET /api/v1/employees/me}
 * (intentionally excludes {@code baseMonthlySalary} to prevent salary data exposure).
 */
public record EmployeeSelfResponse(
        Long id,
        Long tenantId,
        String employeeCode,
        String fullName,
        String email,
        EmployeeStatus status,
        Long shiftId,
        String shiftCode,
        boolean wfhEligible,
        String customAttributesJson
) {
    public static EmployeeSelfResponse from(Employee employee) {
        return new EmployeeSelfResponse(
                employee.getId(),
                employee.getTenantId(),
                employee.getEmployeeCode(),
                employee.getFullName(),
                employee.getEmail(),
                employee.getStatus(),
                employee.getShift().getId(),
                employee.getShift().getCode(),
                employee.isWfhAuthorized(),
                employee.getCustomAttributesJson()
        );
    }
}
