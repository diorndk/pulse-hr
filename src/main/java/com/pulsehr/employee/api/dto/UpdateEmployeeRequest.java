package com.pulsehr.employee.api.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.math.BigDecimal;

public record UpdateEmployeeRequest(
        @NotBlank String fullName,
        @NotBlank @Email String email,
        @NotNull @Positive Long shiftId,
        @NotNull @DecimalMin("0.00") BigDecimal baseMonthlySalary,
        String customAttributesJson,
        String idpSubject,
        Boolean wfhEligible
) {
    public UpdateEmployeeRequest(String fullName,
                                 String email,
                                 Long shiftId,
                                 BigDecimal baseMonthlySalary,
                                 String customAttributesJson) {
        this(fullName, email, shiftId, baseMonthlySalary, customAttributesJson, null, null);
    }
}
