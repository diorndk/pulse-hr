package com.pulsehr.payroll.domain;

import com.pulsehr.common.model.BaseAuditableEntity;
import com.pulsehr.tenant.context.TenantContext;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.SequenceGenerator;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

@Entity
@Table(
        name = "payroll_runs",
        uniqueConstraints = @UniqueConstraint(
                name = "uq_payroll_runs_tenant_period",
                columnNames = {"tenant_id", "period_year", "period_month"}
        )
)
public class PayrollRun extends BaseAuditableEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "payroll_run_seq_gen")
    @SequenceGenerator(name = "payroll_run_seq_gen", sequenceName = "payroll_run_seq", allocationSize = 50)
    private Long id;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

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

    @Column(name = "last_employee_id", nullable = false)
    private long lastEmployeeId;

    @Column(name = "heartbeat_at")
    private Instant heartbeatAt;

    @Column(name = "error_summary", length = 500)
    private String errorSummary;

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
        return start(TenantContext.currentTenantId(), periodYear, periodMonth, executionMode, totalEmployees, startedAt);
    }

    public static PayrollRun start(Long tenantId,
                                   int periodYear,
                                   int periodMonth,
                                   ExecutionMode executionMode,
                                   int totalEmployees,
                                   Instant startedAt) {
        PayrollRun run = new PayrollRun();
        run.tenantId = Objects.requireNonNull(tenantId, "tenantId must not be null");
        run.periodYear = periodYear;
        run.periodMonth = periodMonth;
        run.executionMode = Objects.requireNonNull(executionMode);
        run.status = PayrollRunStatus.PROCESSING;
        run.totalEmployees = totalEmployees;
        run.processedCount = 0;
        run.failedCount = 0;
        run.totalNetPayout = BigDecimal.ZERO;
        run.lastEmployeeId = 0L;
        run.startedAt = Objects.requireNonNull(startedAt);
        run.heartbeatAt = startedAt;
        return run;
    }

    public boolean isTerminal() {
        return this.status == PayrollRunStatus.COMPLETED
                || this.status == PayrollRunStatus.COMPLETED_WITH_ERRORS;
    }

    public boolean isRecoverable(Instant now, Duration staleHeartbeatThreshold) {
        if (this.status == PayrollRunStatus.FAILED) {
            return true;
        }
        if (this.status == PayrollRunStatus.PROCESSING) {
            Instant lastBeat = this.heartbeatAt != null ? this.heartbeatAt : this.startedAt;
            return lastBeat == null || lastBeat.isBefore(now.minus(staleHeartbeatThreshold));
        }
        return false;
    }

    public void resumeFromCheckpoint(ExecutionMode mode, int totalEmployees, Instant now) {
        this.executionMode = Objects.requireNonNull(mode);
        this.totalEmployees = totalEmployees;
        this.status = PayrollRunStatus.PROCESSING;
        this.heartbeatAt = Objects.requireNonNull(now);
        this.errorSummary = null;
    }

    public void recordChunkProgress(long chunkLastEmployeeId,
                                    int chunkProcessed,
                                    int chunkFailed,
                                    BigDecimal chunkNetPayout,
                                    Instant heartbeatAt) {
        this.lastEmployeeId = chunkLastEmployeeId;
        this.processedCount += chunkProcessed;
        this.failedCount += chunkFailed;
        this.totalNetPayout = this.totalNetPayout.add(Objects.requireNonNull(chunkNetPayout));
        this.heartbeatAt = Objects.requireNonNull(heartbeatAt);
    }

    public void markFailed(String reason, Instant failedAt) {
        this.status = PayrollRunStatus.FAILED;
        this.heartbeatAt = Objects.requireNonNull(failedAt);
        this.errorSummary = reason != null && reason.length() > 500 ? reason.substring(0, 500) : reason;
    }

    public void finish(int processedCount,
                       int failedCount,
                       BigDecimal totalNetPayout,
                       Instant completedAt,
                       long durationMillis) {
        this.processedCount = processedCount;
        this.failedCount = failedCount;
        this.totalNetPayout = Objects.requireNonNull(totalNetPayout);
        this.completedAt = Objects.requireNonNull(completedAt);
        this.heartbeatAt = completedAt;
        this.durationMillis = durationMillis;
        this.errorSummary = null;
        this.status = failedCount > 0
                ? PayrollRunStatus.COMPLETED_WITH_ERRORS
                : PayrollRunStatus.COMPLETED;
    }

    public Long getId() {
        return id;
    }

    public Long getTenantId() {
        return tenantId;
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

    public long getLastEmployeeId() {
        return lastEmployeeId;
    }

    public Instant getHeartbeatAt() {
        return heartbeatAt;
    }

    public String getErrorSummary() {
        return errorSummary;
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
