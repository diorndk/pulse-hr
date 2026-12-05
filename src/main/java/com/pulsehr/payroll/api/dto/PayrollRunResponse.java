package com.pulsehr.payroll.api.dto;

import com.pulsehr.payroll.domain.ExecutionMode;
import com.pulsehr.payroll.domain.PayrollRun;
import com.pulsehr.payroll.domain.PayrollRunStatus;

import java.math.BigDecimal;
import java.time.Instant;

public record PayrollRunResponse(
        Long id,
        int periodYear,
        int periodMonth,
        ExecutionMode executionMode,
        PayrollRunStatus status,
        int totalEmployees,
        int processedCount,
        int failedCount,
        BigDecimal totalNetPayout,
        Long durationMillis,
        Instant startedAt,
        Instant completedAt
) {
    public static PayrollRunResponse from(PayrollRun run) {
        return new PayrollRunResponse(
                run.getId(),
                run.getPeriodYear(),
                run.getPeriodMonth(),
                run.getExecutionMode(),
                run.getStatus(),
                run.getTotalEmployees(),
                run.getProcessedCount(),
                run.getFailedCount(),
                run.getTotalNetPayout(),
                run.getDurationMillis(),
                run.getStartedAt(),
                run.getCompletedAt()
        );
    }
}
