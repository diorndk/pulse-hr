package com.pulsehr.employee.api.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.math.BigDecimal;

public record CreateEmployeeRequest(
        @NotBlank String employeeCode,
        @NotBlank String fullName,
        @NotBlank @Email String email,
        @NotNull @Positive Long shiftId,
        @NotNull @DecimalMin("0.00") BigDecimal baseMonthlySalary,
        String customAttributesJson,
        String idpSubject,
        Boolean wfhEligible
) {
    public CreateEmployeeRequest(String employeeCode,
                                 String fullName,
                                 String email,
                                 Long shiftId,
                                 BigDecimal baseMonthlySalary,
                                 String customAttributesJson) {
        this(employeeCode, fullName, email, shiftId, baseMonthlySalary, customAttributesJson, null, Boolean.FALSE);
    }
}
