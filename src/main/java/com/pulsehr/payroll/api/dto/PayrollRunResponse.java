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
        long lastEmployeeId,
        String errorSummary,
        Long durationMillis,
        Instant startedAt,
        Instant completedAt
) {
    public PayrollRunResponse(Long id,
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
                              Instant completedAt) {
        this(id, periodYear, periodMonth, executionMode, status, totalEmployees,
                processedCount, failedCount, totalNetPayout, 0L, null, durationMillis, startedAt, completedAt);
    }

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
                run.getLastEmployeeId(),
                run.getErrorSummary(),
                run.getDurationMillis(),
                run.getStartedAt(),
                run.getCompletedAt()
        );
    }
}
