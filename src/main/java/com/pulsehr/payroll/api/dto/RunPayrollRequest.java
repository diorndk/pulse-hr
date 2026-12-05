package com.pulsehr.payroll.api.dto;

import com.pulsehr.payroll.domain.ExecutionMode;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * Request DTO untuk menjalankan batch penggajian bulanan.
 * {@code executionMode} opsional (default {@link ExecutionMode#VIRTUAL_THREADS}) agar kamu bisa
 * membandingkan langsung performa {@code PLATFORM_THREADS} vs {@code VIRTUAL_THREADS}!
 */
public record RunPayrollRequest(
        @NotNull(message = "year is required")
        @Min(value = 2020, message = "year must be >= 2020")
        @Max(value = 2100, message = "year must be <= 2100")
        Integer year,

        @NotNull(message = "month is required")
        @Min(value = 1, message = "month must be between 1 and 12")
        @Max(value = 12, message = "month must be between 1 and 12")
        Integer month,

        ExecutionMode executionMode
) {
    public ExecutionMode resolvedExecutionMode() {
        return executionMode != null ? executionMode : ExecutionMode.VIRTUAL_THREADS;
    }
}
