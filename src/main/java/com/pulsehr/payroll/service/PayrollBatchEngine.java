package com.pulsehr.payroll.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulsehr.attendance.domain.AttendanceRecord;
import com.pulsehr.attendance.repository.AttendanceRepository;
import com.pulsehr.common.audit.AuditLogService;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.common.exception.ResourceNotFoundException;
import com.pulsehr.common.outbox.OutboxEvent;
import com.pulsehr.common.outbox.OutboxEventRepository;
import com.pulsehr.common.redis.RedisDistributedLock;
import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.domain.EmployeeStatus;
import com.pulsehr.employee.repository.EmployeeRepository;
import com.pulsehr.payroll.api.dto.PayrollItemResponse;
import com.pulsehr.payroll.api.dto.PayrollRunResponse;
import com.pulsehr.payroll.api.dto.RunPayrollRequest;
import com.pulsehr.payroll.domain.ExecutionMode;
import com.pulsehr.payroll.domain.PayrollCalculator;
import com.pulsehr.payroll.domain.PayrollItem;
import com.pulsehr.payroll.domain.PayrollItemStatus;
import com.pulsehr.payroll.domain.PayrollRun;
import com.pulsehr.payroll.repository.PayrollItemRepository;
import com.pulsehr.payroll.repository.PayrollRunRepository;
import com.pulsehr.tenant.context.TenantContext;
import com.pulsehr.tenant.feature.FeatureKey;
import com.pulsehr.tenant.feature.TenantFeatureContext;
import com.pulsehr.tenant.service.TenantConfigCacheService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Chunked, Checkpoint-Resumable Multi-Tenant Payroll Batch Engine.
 *
 * <p>Production guarantees:
 * <ul>
 *   <li><b>Non-blocking Async Trigger ({@code 202 Accepted}):</b> Initializes run &amp; acquires distributed lock
 *       synchronously (failing fast with {@code 409} on contention/duplicate), then executes chunks off-thread
 *       so HTTP reverse proxies never time out ({@code 504}).</li>
 *   <li><b>Crash-Safe Checkpoint Resume:</b> Persists {@code last_employee_id} and {@code heartbeat_at} atomically
 *       inside each chunk transaction; if a pod dies mid-batch, retrying resumes from the exact keyset cursor
 *       without double-calculating or stranding the period in {@code PROCESSING}.</li>
 *   <li><b>Enforced Lease Renewal:</b> Verifies {@link RedisDistributedLock.LockHandle#renew(Duration)} return
 *       value between chunks and halts immediately if lock ownership is lost.</li>
 * </ul>
 */
@Service
public class PayrollBatchEngine {

    private static final Logger log = LoggerFactory.getLogger(PayrollBatchEngine.class);
    public static final String WEBHOOK_EVENT_TYPE = "WEBHOOK_DISPATCH";
    private static final Duration STALE_HEARTBEAT_THRESHOLD = Duration.ofSeconds(60);

    private final EmployeeRepository employeeRepository;
    private final AttendanceRepository attendanceRepository;
    private final PayrollRunRepository payrollRunRepository;
    private final PayrollItemRepository payrollItemRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final PayrollCalculator payrollCalculator;
    private final TenantConfigCacheService tenantConfigCacheService;
    private final RedisDistributedLock distributedLock;
    private final ExecutorService platformExecutor;
    private final ExecutorService virtualExecutor;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final MeterRegistry meterRegistry;
    private final AuditLogService auditLogService;
    private final int maxComputeConcurrency;
    private final int chunkSize;
    private final Duration lockTtl;
    private final String payrollCompletedTopic;

    public PayrollBatchEngine(
            EmployeeRepository employeeRepository,
            AttendanceRepository attendanceRepository,
            PayrollRunRepository payrollRunRepository,
            PayrollItemRepository payrollItemRepository,
            OutboxEventRepository outboxEventRepository,
            PayrollCalculator payrollCalculator,
            TenantConfigCacheService tenantConfigCacheService,
            RedisDistributedLock distributedLock,
            ExecutorService platformExecutor,
            ExecutorService virtualExecutor,
            TransactionTemplate transactionTemplate,
            ObjectMapper objectMapper,
            Clock clock,
            MeterRegistry meterRegistry,
            int maxComputeConcurrency,
            int chunkSize,
            long lockTtlSeconds,
            String payrollCompletedTopic) {
        this(employeeRepository, attendanceRepository, payrollRunRepository, payrollItemRepository,
                outboxEventRepository, payrollCalculator, tenantConfigCacheService, distributedLock,
                platformExecutor, virtualExecutor, transactionTemplate, objectMapper, clock,
                meterRegistry, null, maxComputeConcurrency, chunkSize, lockTtlSeconds, payrollCompletedTopic);
    }

    @Autowired
    public PayrollBatchEngine(
            EmployeeRepository employeeRepository,
            AttendanceRepository attendanceRepository,
            PayrollRunRepository payrollRunRepository,
            PayrollItemRepository payrollItemRepository,
            OutboxEventRepository outboxEventRepository,
            PayrollCalculator payrollCalculator,
            TenantConfigCacheService tenantConfigCacheService,
            RedisDistributedLock distributedLock,
            @Qualifier("payrollPlatformExecutor") ExecutorService platformExecutor,
            @Qualifier("payrollVirtualExecutor") ExecutorService virtualExecutor,
            TransactionTemplate transactionTemplate,
            ObjectMapper objectMapper,
            Clock clock,
            MeterRegistry meterRegistry,
            AuditLogService auditLogService,
            @Value("${pulsehr.payroll.max-db-concurrency:8}") int maxComputeConcurrency,
            @Value("${pulsehr.payroll.chunk-size:200}") int chunkSize,
            @Value("${pulsehr.payroll.lock-ttl-seconds:300}") long lockTtlSeconds,
            @Value("${pulsehr.kafka.payroll-completed-topic:payroll.completed.v1}") String payrollCompletedTopic) {
        this.employeeRepository = employeeRepository;
        this.attendanceRepository = attendanceRepository;
        this.payrollRunRepository = payrollRunRepository;
        this.payrollItemRepository = payrollItemRepository;
        this.outboxEventRepository = outboxEventRepository;
        this.payrollCalculator = payrollCalculator;
        this.tenantConfigCacheService = tenantConfigCacheService;
        this.distributedLock = distributedLock;
        this.platformExecutor = platformExecutor;
        this.virtualExecutor = virtualExecutor;
        this.transactionTemplate = transactionTemplate;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.meterRegistry = meterRegistry;
        this.auditLogService = auditLogService;
        this.maxComputeConcurrency = Math.max(1, maxComputeConcurrency);
        this.chunkSize = Math.max(1, chunkSize);
        this.lockTtl = Duration.ofSeconds(lockTtlSeconds);
        this.payrollCompletedTopic = payrollCompletedTopic;
    }

    /**
     * Enqueues monthly payroll execution asynchronously after synchronously claiming the period lock
     * and persisting/resuming the {@link PayrollRun} header.
     */
    public PayrollRunResponse triggerMonthlyPayrollAsync(RunPayrollRequest request) {
        Long tenantId = TenantContext.currentTenantId();
        int year = request.year();
        int month = request.month();
        ExecutionMode mode = request.resolvedExecutionMode();

        RedisDistributedLock.LockHandle lockHandle = acquirePeriodLock(year, month);
        boolean handedOffToAsyncWorker = false;
        try {
            TenantFeatureContext tenantFeatures = tenantConfigCacheService.getActiveTenant(tenantId);
            Instant startedAt = Instant.now(clock);
            PayrollRun payrollRun = transactionTemplate.execute(
                    status -> initializeOrResumePayrollRun(tenantId, year, month, mode, startedAt)
            );
            if (payrollRun == null) {
                throw new IllegalStateException("Failed to initialize payroll run");
            }

            recordAudit("PAYROLL_TRIGGERED_ASYNC", String.valueOf(payrollRun.getId()),
                    "period=" + year + "-" + month + " resumeCursor=" + payrollRun.getLastEmployeeId());

            CompletableFuture.runAsync(TenantContext.wrap(() -> {
                try (lockHandle) {
                    executeChunksAndFinalize(tenantId, payrollRun, tenantFeatures, mode, lockHandle);
                } catch (Exception ex) {
                    log.error("Async payroll batch failed for tenantId={} runId={}: {}",
                            tenantId, payrollRun.getId(), ex.getMessage(), ex);
                    markRunFailedSafely(payrollRun.getId(), tenantId, ex.getMessage());
                }
            }), virtualExecutor);

            handedOffToAsyncWorker = true;
            return PayrollRunResponse.from(payrollRun);
        } finally {
            if (!handedOffToAsyncWorker) {
                lockHandle.close();
            }
        }
    }

    /**
     * Synchronous monthly payroll execution (used by {@code ?async=false} and deterministic tests).
     */
    public PayrollRunResponse runMonthlyPayroll(RunPayrollRequest request) {
        Long tenantId = TenantContext.currentTenantId();
        int year = request.year();
        int month = request.month();
        ExecutionMode mode = request.resolvedExecutionMode();

        RedisDistributedLock.LockHandle lockHandle = acquirePeriodLock(year, month);
        try (lockHandle) {
            TenantFeatureContext tenantFeatures = tenantConfigCacheService.getActiveTenant(tenantId);
            Instant startedAt = Instant.now(clock);

            PayrollRun payrollRun = transactionTemplate.execute(
                    status -> initializeOrResumePayrollRun(tenantId, year, month, mode, startedAt)
            );
            if (payrollRun == null) {
                throw new IllegalStateException("Failed to initialize payroll run");
            }

            recordAudit("PAYROLL_TRIGGERED_SYNC", String.valueOf(payrollRun.getId()),
                    "period=" + year + "-" + month + " resumeCursor=" + payrollRun.getLastEmployeeId());

            try {
                PayrollRun finalized = executeChunksAndFinalize(tenantId, payrollRun, tenantFeatures, mode, lockHandle);
                return PayrollRunResponse.from(finalized);
            } catch (RuntimeException ex) {
                markRunFailedSafely(payrollRun.getId(), tenantId, ex.getMessage());
                throw ex;
            }
        }
    }

    private PayrollRun executeChunksAndFinalize(Long tenantId,
                                                PayrollRun payrollRun,
                                                TenantFeatureContext tenantFeatures,
                                                ExecutionMode mode,
                                                RedisDistributedLock.LockHandle lockHandle) {
        Timer.Sample timerSample = Timer.start(meterRegistry);
        long startNanos = System.nanoTime();
        int year = payrollRun.getPeriodYear();
        int month = payrollRun.getPeriodMonth();

        YearMonth yearMonth = YearMonth.of(year, month);
        LocalDate startDate = yearMonth.atDay(1);
        LocalDate endDate = yearMonth.atEndOfMonth();

        // Bound CPU-intensive worker threads per tenant so batch compute does not starve sibling tenants
        int effectiveComputePermits = Math.min(maxComputeConcurrency, tenantFeatures.maxPayrollConcurrency());
        ExecutorService executor = (mode == ExecutionMode.VIRTUAL_THREADS) ? virtualExecutor : platformExecutor;
        Semaphore computeBulkhead = new Semaphore(effectiveComputePermits);

        long lastEmployeeId = payrollRun.getLastEmployeeId();
        while (true) {
            final long cursor = lastEmployeeId;
            ChunkInput chunk = transactionTemplate.execute(
                    status -> loadEmployeeChunk(tenantId, cursor, startDate, endDate)
            );
            if (chunk == null || chunk.employees().isEmpty()) {
                break;
            }

            ConcurrentHashMap<Long, PayrollItem> chunkResults = new ConcurrentHashMap<>();
            AtomicInteger chunkProcessed = new AtomicInteger(0);
            AtomicInteger chunkFailed = new AtomicInteger(0);

            List<CompletableFuture<Void>> futures = chunk.employees().stream()
                    .map(employee -> CompletableFuture.runAsync(TenantContext.wrap(() -> {
                        boolean acquired = false;
                        try {
                            computeBulkhead.acquire();
                            acquired = true;

                            List<AttendanceRecord> employeeAttendance = chunk.attendanceByEmployee()
                                    .getOrDefault(employee.getId(), List.of());

                            PayrollItem item = payrollCalculator.calculate(
                                    payrollRun.getId(),
                                    employee,
                                    employeeAttendance,
                                    tenantFeatures
                            );
                            chunkResults.put(employee.getId(), item);
                            chunkProcessed.incrementAndGet();
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            chunkFailed.incrementAndGet();
                            chunkResults.put(employee.getId(), PayrollItem.failed(
                                    payrollRun.getId(),
                                    employee.getId(),
                                    employee.getBaseMonthlySalary(),
                                    "Worker interrupted"
                            ));
                        } catch (Exception ex) {
                            log.error("Payroll calculation failed for tenantId={} employeeId={}: {}",
                                    tenantId, employee.getId(), ex.getMessage());
                            chunkFailed.incrementAndGet();
                            chunkResults.put(employee.getId(), PayrollItem.failed(
                                    payrollRun.getId(),
                                    employee.getId(),
                                    employee.getBaseMonthlySalary(),
                                    ex.getMessage()
                            ));
                        } finally {
                            if (acquired) {
                                computeBulkhead.release();
                            }
                        }
                    }), executor))
                    .toList();

            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();

            List<PayrollItem> chunkItems = List.copyOf(chunkResults.values());
            BigDecimal chunkPayout = chunkItems.stream()
                    .filter(item -> item.getStatus() == PayrollItemStatus.CALCULATED)
                    .map(PayrollItem::getNetSalary)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);

            long chunkLastId = chunk.employees().getLast().getId();
            Instant beatNow = Instant.now(clock);

            // Atomically persist chunk items + checkpoint cursor so crash recovery never double-pays!
            transactionTemplate.executeWithoutResult(status -> {
                payrollItemRepository.saveAll(chunkItems);
                payrollRun.recordChunkProgress(chunkLastId, chunkProcessed.get(), chunkFailed.get(), chunkPayout, beatNow);
                payrollRunRepository.save(payrollRun);
            });

            lastEmployeeId = chunkLastId;
            if (chunk.employees().size() < chunkSize) {
                break;
            }

            if (!lockHandle.renew(lockTtl)) {
                throw new BusinessRuleViolationException(
                        ErrorCode.LOCK_ACQUISITION_FAILED,
                        "Lost distributed payroll lock lease at checkpoint employeeId=" + lastEmployeeId
                );
            }
        }

        long durationMillis = Math.max(1L, Duration.ofNanos(System.nanoTime() - startNanos).toMillis());
        Instant completedAt = Instant.now(clock);

        PayrollRun finalizedRun = transactionTemplate.execute(status -> finalizeRunAtomically(
                payrollRun,
                tenantFeatures,
                payrollRun.getProcessedCount(),
                payrollRun.getFailedCount(),
                payrollRun.getTotalNetPayout(),
                completedAt,
                durationMillis
        ));

        timerSample.stop(Timer.builder("pulsehr.payroll.batch.duration")
                .tag("executionMode", mode.name())
                .tag("planTier", tenantFeatures.planTier().name())
                .description("Duration of monthly payroll batch execution")
                .register(meterRegistry));

        log.info("Payroll completed: tenantId={} runId={} period={}-{} mode={} processed={} failed={} payout={} durationMs={}",
                tenantId, finalizedRun.getId(), year, month, mode,
                finalizedRun.getProcessedCount(), finalizedRun.getFailedCount(),
                finalizedRun.getTotalNetPayout(), durationMillis);

        return finalizedRun;
    }

    @Transactional(readOnly = true)
    public PayrollRunResponse getPayrollRun(Long runId) {
        Long tenantId = TenantContext.currentTenantId();
        PayrollRun run = payrollRunRepository.findByTenantIdAndId(tenantId, runId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        ErrorCode.PAYROLL_NOT_FOUND,
                        "Payroll run not found with id: " + runId
                ));
        return PayrollRunResponse.from(run);
    }

    @Transactional(readOnly = true)
    public List<PayrollItemResponse> getPayrollItems(Long runId, int page, int size) {
        Long tenantId = TenantContext.currentTenantId();
        if (!payrollRunRepository.existsByTenantIdAndId(tenantId, runId)) {
            throw new ResourceNotFoundException(
                    ErrorCode.PAYROLL_NOT_FOUND,
                    "Payroll run not found with id: " + runId
            );
        }
        int safePage = Math.max(0, page);
        int safeSize = Math.clamp(size, 1, 1_000);
        return payrollItemRepository.findByTenantIdAndPayrollRunIdOrderByEmployeeIdAsc(
                        tenantId, runId, PageRequest.of(safePage, safeSize))
                .stream()
                .map(PayrollItemResponse::from)
                .toList();
    }

    private RedisDistributedLock.LockHandle acquirePeriodLock(int year, int month) {
        String lockKey = String.format("payroll:%04d-%02d", year, month);
        return distributedLock.tryLock(lockKey, lockTtl)
                .orElseThrow(() -> new BusinessRuleViolationException(
                        ErrorCode.LOCK_ACQUISITION_FAILED,
                        "Payroll for period " + year + "-" + String.format("%02d", month)
                                + " is currently being processed by another worker"
                ));
    }

    private PayrollRun initializeOrResumePayrollRun(Long tenantId,
                                                    int year,
                                                    int month,
                                                    ExecutionMode mode,
                                                    Instant now) {
        Optional<PayrollRun> existingOpt =
                payrollRunRepository.findByTenantIdAndPeriodYearAndPeriodMonth(tenantId, year, month);

        int totalEmployees = (int) employeeRepository.countByTenantIdAndStatus(tenantId, EmployeeStatus.ACTIVE);

        if (existingOpt.isPresent()) {
            PayrollRun existing = existingOpt.get();
            if (existing.isTerminal()) {
                throw new BusinessRuleViolationException(
                        ErrorCode.PAYROLL_ALREADY_PROCESSED,
                        "Payroll for period " + year + "-" + String.format("%02d", month) + " has already been processed"
                );
            }
            if (!existing.isRecoverable(now, STALE_HEARTBEAT_THRESHOLD)) {
                throw new BusinessRuleViolationException(
                        ErrorCode.LOCK_ACQUISITION_FAILED,
                        "Payroll for period " + year + "-" + String.format("%02d", month) + " is actively running"
                );
            }
            log.warn("Resuming interrupted payroll runId={} tenantId={} from checkpoint lastEmployeeId={}",
                    existing.getId(), tenantId, existing.getLastEmployeeId());
            existing.resumeFromCheckpoint(mode, totalEmployees, now);
            return payrollRunRepository.save(existing);
        }

        if (payrollRunRepository.existsByTenantIdAndPeriodYearAndPeriodMonth(tenantId, year, month)) {
            throw new BusinessRuleViolationException(
                    ErrorCode.PAYROLL_ALREADY_PROCESSED,
                    "Payroll for period " + year + "-" + String.format("%02d", month) + " has already been processed"
            );
        }
        return payrollRunRepository.save(PayrollRun.start(tenantId, year, month, mode, totalEmployees, now));
    }

    private void markRunFailedSafely(Long runId, Long tenantId, String errorMessage) {
        if (runId == null) {
            return;
        }
        try {
            transactionTemplate.executeWithoutResult(status ->
                    payrollRunRepository.findByTenantIdAndId(tenantId, runId).ifPresent(run -> {
                        if (!run.isTerminal()) {
                            run.markFailed(errorMessage, Instant.now(clock));
                            payrollRunRepository.save(run);
                        }
                    })
            );
        } catch (Exception ex) {
            log.error("Failed to record FAILED status on PayrollRun id={}: {}", runId, ex.getMessage());
        }
    }

    private ChunkInput loadEmployeeChunk(Long tenantId, long lastId, LocalDate startDate, LocalDate endDate) {
        List<Employee> employees = employeeRepository.findChunkByTenantIdAndStatusAfterId(
                tenantId, EmployeeStatus.ACTIVE, lastId, PageRequest.of(0, chunkSize)
        );
        if (employees.isEmpty()) {
            return new ChunkInput(List.of(), Map.of());
        }

        List<Long> employeeIds = employees.stream().map(Employee::getId).toList();
        List<AttendanceRecord> records = attendanceRepository
                .findAllByTenantIdAndEmployeeIdInAndWorkDateBetweenOrderByEmployeeIdAscWorkDateAsc(
                        tenantId, employeeIds, startDate, endDate
                );

        Map<Long, List<AttendanceRecord>> byEmployee = records.stream()
                .collect(Collectors.groupingBy(AttendanceRecord::getEmployeeId));

        return new ChunkInput(employees, byEmployee);
    }

    private PayrollRun finalizeRunAtomically(PayrollRun run,
                                             TenantFeatureContext tenantFeatures,
                                             int processedCount,
                                             int failedCount,
                                             BigDecimal totalNetPayout,
                                             Instant completedAt,
                                             long durationMillis) {
        run.finish(processedCount, failedCount, totalNetPayout, completedAt, durationMillis);
        PayrollRun savedRun = payrollRunRepository.save(run);

        String payload = serializeSummary(savedRun);
        String partitionKey = savedRun.getTenantId() + ":" + savedRun.getPeriodYear() + "-" + savedRun.getPeriodMonth();

        outboxEventRepository.save(OutboxEvent.pending(
                "PAYROLL_RUN",
                String.valueOf(savedRun.getId()),
                "PAYROLL_COMPLETED",
                payrollCompletedTopic,
                partitionKey,
                payload,
                completedAt
        ));

        if (tenantFeatures.isFeatureEnabled(FeatureKey.OUTBOUND_WEBHOOK, false)
                && tenantFeatures.webhookUrl() != null && !tenantFeatures.webhookUrl().isBlank()) {
            outboxEventRepository.save(OutboxEvent.pending(
                    "PAYROLL_RUN",
                    String.valueOf(savedRun.getId()),
                    WEBHOOK_EVENT_TYPE,
                    tenantFeatures.webhookUrl(),
                    String.valueOf(savedRun.getTenantId()),
                    payload,
                    completedAt
            ));
        }

        return savedRun;
    }

    private String serializeSummary(PayrollRun run) {
        try {
            return objectMapper.writeValueAsString(PayrollRunResponse.from(run));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize PayrollRun outbox payload", ex);
        }
    }

    private void recordAudit(String action, String targetId, String detail) {
        if (auditLogService != null) {
            auditLogService.record(action, "PAYROLL_RUN", targetId, detail, null);
        }
    }

    private record ChunkInput(
            List<Employee> employees,
            Map<Long, List<AttendanceRecord>> attendanceByEmployee
    ) {
    }
}
