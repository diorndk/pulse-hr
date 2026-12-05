package com.pulsehr.payroll.domain;

import com.pulsehr.common.model.BaseAuditableEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;

/**
 * Aggregate Root untuk 1 eksekusi batch penggajian bulanan (mis. periode 2026-12).
 */
@Entity
@Table(
        name = "payroll_runs",
        uniqueConstraints = @UniqueConstraint(
                name = "uq_payroll_runs_period",
                columnNames = {"period_year", "period_month"}
        )
)
public class PayrollRun extends BaseAuditableEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "period_year", nullable = false)
    private int periodYear;

    @Column(name = "period_month", nullable = false)
    private int periodMonth;

    @Enumerated(EnumType.STRING)
    @Column(name = "execution_mode", nullable = false, length = 32)
    private ExecutionMode executionMode;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private PayrollRunStatus status;

    @Column(name = "total_employees", nullable = false)
    private int totalEmployees;

    @Column(name = "processed_count", nullable = false)
    private int processedCount;

    @Column(name = "failed_count", nullable = false)
    private int failedCount;

    @Column(name = "total_net_payout", nullable = false, precision = 18, scale = 2)
    private BigDecimal totalNetPayout;

    @Column(name = "duration_millis")
    private Long durationMillis;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    protected PayrollRun() {
    }

    public static PayrollRun start(int periodYear,
                                   int periodMonth,
                                   ExecutionMode executionMode,
                                   int totalEmployees,
                                   Instant startedAt) {
        PayrollRun run = new PayrollRun();
        run.periodYear = periodYear;
        run.periodMonth = periodMonth;
        run.executionMode = Objects.requireNonNull(executionMode);
        run.status = PayrollRunStatus.PROCESSING;
        run.totalEmployees = totalEmployees;
        run.processedCount = 0;
        run.failedCount = 0;
        run.totalNetPayout = BigDecimal.ZERO;
        run.startedAt = Objects.requireNonNull(startedAt);
        return run;
    }

    /**
     * Menyelesaikan batch payroll dengan hasil agregasi yang thread-safe dari semua worker.
     */
    public void finish(int processedCount,
                       int failedCount,
                       BigDecimal totalNetPayout,
                       Instant completedAt,
                       long durationMillis) {
        this.processedCount = processedCount;
        this.failedCount = failedCount;
        this.totalNetPayout = Objects.requireNonNull(totalNetPayout);
        this.completedAt = Objects.requireNonNull(completedAt);
        this.durationMillis = durationMillis;
        this.status = failedCount > 0
                ? PayrollRunStatus.COMPLETED_WITH_ERRORS
                : PayrollRunStatus.COMPLETED;
    }

    public Long getId() {
        return id;
    }

    public int getPeriodYear() {
        return periodYear;
    }

    public int getPeriodMonth() {
        return periodMonth;
    }

    public ExecutionMode getExecutionMode() {
        return executionMode;
    }

    public PayrollRunStatus getStatus() {
        return status;
    }

    public int getTotalEmployees() {
        return totalEmployees;
    }

    public int getProcessedCount() {
        return processedCount;
    }

    public int getFailedCount() {
        return failedCount;
    }

    public BigDecimal getTotalNetPayout() {
        return totalNetPayout;
    }

    public Long getDurationMillis() {
        return durationMillis;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }
}
