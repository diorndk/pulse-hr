package com.pulsehr.employee.api.dto;

import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.domain.EmployeeStatus;

import java.math.BigDecimal;

public record EmployeeResponse(
        Long id,
        Long tenantId,
        String employeeCode,
        String fullName,
        String email,
        EmployeeStatus status,
        Long shiftId,
        String shiftCode,
        BigDecimal baseMonthlySalary,
        String customAttributesJson
) {
    public static EmployeeResponse from(Employee employee) {
        return new EmployeeResponse(
                employee.getId(),
                employee.getTenantId(),
                employee.getEmployeeCode(),
                employee.getFullName(),
                employee.getEmail(),
                employee.getStatus(),
                employee.getShift().getId(),
                employee.getShift().getCode(),
                employee.getBaseMonthlySalary(),
                employee.getCustomAttributesJson()
        );
    }
}
