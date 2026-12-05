package com.pulsehr.payroll.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulsehr.attendance.domain.AttendanceRecord;
import com.pulsehr.attendance.repository.AttendanceRepository;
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
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Parallel Payroll Batch Engine — Mahkota Pembelajaran <b>Advanced Java 21 Multithreading &amp; Concurrency</b>!
 *
 * <p><b>5 PELAJARAN SENIOR SE DI DALAM CLASS INI:</b>
 * <ol>
 *   <li><b>JANGAN Bungkus Distributed Lock di Dalam {@code @Transactional}!</b>
 *       Jika {@code @Transactional} berada di luar {@code try (var lock = ...)}, maka Redis lock
 *       terlepas SEBELUM Spring AOP melakukan {@code COMMIT} ke PostgreSQL -> pod lain bisa masuk
 *       dan membaca data belum ter-commit!
 *       Maka kita melepas {@code @Transactional} di method luar dan memakai {@link TransactionTemplate}
 *       untuk transaksi-transaksi pendek yang tepat di dalam cakupan lock!</li>
 *   <li><b>Hibernate Session / EntityManager TIDAK Thread-Safe:</b>
 *       Kita TIDAK pernah membagi 1 transaksi JPA ke banyak worker thread.
 *       Alurnya: <i>TX 1 (bulk read)</i> -> <i>Parallel Compute (zero DB connection held!)</i> ->
 *       <i>TX 2 (batch save + finalize + OutboxEvent atomik)</i>.</li>
 *   <li><b>{@link Semaphore} Backpressure untuk Virtual Threads:</b>
 *       Java 21 Virtual Threads bisa meluncurkan 10.000 task secara instan. Tanpa {@link Semaphore}
 *       (mis. max 8 concurrent permits), ribuan virtual thread bisa langsung membanjiri downstream
 *       service/DB pool dan menyebabkan timeout berantai!</li>
 *   <li><b>Thread-Safe Accumulation Tanpa {@code synchronized}:</b>
 *       Menggunakan {@link AtomicInteger} untuk counter dan {@link ConcurrentHashMap} / immutable stream
 *       reduction untuk menjumlahkan {@code totalNetPayout} — nol lock contention, nol race condition!</li>
 *   <li><b>Partial Failure Isolation + Transactional Outbox:</b>
 *       Jika 1 karyawan punya data korup, 9.999 karyawan lain tetap selesai dihitung; dan event
 *       {@code payroll.completed.v1} disimpan ke {@code outbox_events} dalam transaksi commit yang sama!</li>
 * </ol>
 */
@Service
public class PayrollBatchEngine {

    private static final Logger log = LoggerFactory.getLogger(PayrollBatchEngine.class);

    private final EmployeeRepository employeeRepository;
    private final AttendanceRepository attendanceRepository;
    private final PayrollRunRepository payrollRunRepository;
    private final PayrollItemRepository payrollItemRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final PayrollCalculator payrollCalculator;
    private final RedisDistributedLock distributedLock;
    private final ExecutorService platformExecutor;
    private final ExecutorService virtualExecutor;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final MeterRegistry meterRegistry;
    private final int maxConcurrency;
    private final Duration lockTtl;
    private final String payrollCompletedTopic;

    public PayrollBatchEngine(
            EmployeeRepository employeeRepository,
            AttendanceRepository attendanceRepository,
            PayrollRunRepository payrollRunRepository,
            PayrollItemRepository payrollItemRepository,
            OutboxEventRepository outboxEventRepository,
            PayrollCalculator payrollCalculator,
            RedisDistributedLock distributedLock,
            @Qualifier("payrollPlatformExecutor") ExecutorService platformExecutor,
            @Qualifier("payrollVirtualExecutor") ExecutorService virtualExecutor,
            TransactionTemplate transactionTemplate,
            ObjectMapper objectMapper,
            Clock clock,
            MeterRegistry meterRegistry,
            @Value("${pulsehr.payroll.max-db-concurrency:8}") int maxConcurrency,
            @Value("${pulsehr.payroll.lock-ttl-seconds:300}") long lockTtlSeconds,
            @Value("${pulsehr.kafka.payroll-completed-topic:payroll.completed.v1}") String payrollCompletedTopic) {
        this.employeeRepository = employeeRepository;
        this.attendanceRepository = attendanceRepository;
        this.payrollRunRepository = payrollRunRepository;
        this.payrollItemRepository = payrollItemRepository;
        this.outboxEventRepository = outboxEventRepository;
        this.payrollCalculator = payrollCalculator;
        this.distributedLock = distributedLock;
        this.platformExecutor = platformExecutor;
        this.virtualExecutor = virtualExecutor;
        this.transactionTemplate = transactionTemplate;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.meterRegistry = meterRegistry;
        this.maxConcurrency = maxConcurrency;
        this.lockTtl = Duration.ofSeconds(lockTtlSeconds);
        this.payrollCompletedTopic = payrollCompletedTopic;
    }

    /**
     * Menjalankan proses penggajian bulanan secara paralel & terproteksi Distributed Lock.
     */
    public PayrollRunResponse runMonthlyPayroll(RunPayrollRequest request) {
        int year = request.year();
        int month = request.month();
        ExecutionMode mode = request.resolvedExecutionMode();
        String lockKey = String.format("payroll:%04d-%02d", year, month);

        // 1. Akuisisi Redis Distributed Lock (auto-released via try-with-resources + Lua owner verification!)
        RedisDistributedLock.LockHandle lockHandle = distributedLock.tryLock(lockKey, lockTtl)
                .orElseThrow(() -> new BusinessRuleViolationException(
                        ErrorCode.LOCK_ACQUISITION_FAILED,
                        "Payroll for period " + year + "-" + String.format("%02d", month)
                                + " is currently being processed by another worker"
                ));

        Timer.Sample timerSample = Timer.start(meterRegistry);
        try (lockHandle) {
            Instant startedAt = Instant.now(clock);
            long startNanos = System.nanoTime();

            // 2. TX 1 (Singkat): Validasi periode belum diproses + bulk load employees & attendance
            PayrollBatchInput batchInput = transactionTemplate.execute(status -> prepareBatchInput(year, month, mode, startedAt));
            if (batchInput == null) {
                throw new IllegalStateException("Failed to initialize payroll batch input");
            }

            // 3. PARALLEL PHASE (ZERO DB connection ditahan selama komputasi!)
            ExecutorService executor = (mode == ExecutionMode.VIRTUAL_THREADS) ? virtualExecutor : platformExecutor;
            Semaphore backpressure = new Semaphore(maxConcurrency);
            AtomicInteger processedCounter = new AtomicInteger(0);
            AtomicInteger failedCounter = new AtomicInteger(0);
            ConcurrentHashMap<Long, PayrollItem> computedByEmployee = new ConcurrentHashMap<>();

            List<CompletableFuture<Void>> futures = batchInput.employees().stream()
                    .map(employee -> CompletableFuture.runAsync(() -> {
                        boolean acquired = false;
                        try {
                            // Backpressure: batasi max task concurrent agar downstream/CPU tidak kolaps
                            backpressure.acquire();
                            acquired = true;

                            List<AttendanceRecord> employeeAttendance = batchInput.attendanceByEmployee()
                                    .getOrDefault(employee.getId(), List.of());

                            PayrollItem item = payrollCalculator.calculate(
                                    batchInput.payrollRun().getId(),
                                    employee,
                                    employeeAttendance
                            );
                            computedByEmployee.put(employee.getId(), item);
                            processedCounter.incrementAndGet();
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            failedCounter.incrementAndGet();
                            computedByEmployee.put(employee.getId(), PayrollItem.failed(
                                    batchInput.payrollRun().getId(),
                                    employee.getId(),
                                    employee.getBaseMonthlySalary(),
                                    "Worker interrupted"
                            ));
                        } catch (Exception ex) {
                            // Partial Failure Isolation: 1 karyawan gagal TIDAK mematikan karyawan lain!
                            log.error("Payroll calculation failed for employeeId={}: {}", employee.getId(), ex.getMessage());
                            failedCounter.incrementAndGet();
                            computedByEmployee.put(employee.getId(), PayrollItem.failed(
                                    batchInput.payrollRun().getId(),
                                    employee.getId(),
                                    employee.getBaseMonthlySalary(),
                                    ex.getMessage()
                            ));
                        } finally {
                            if (acquired) {
                                backpressure.release();
                            }
                        }
                    }, executor))
                    .toList();

            // Fan-In: tunggu seluruh worker selesai
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();

            // 4. Reduksi thread-safe total payout (immutable BigDecimal reduction)
            List<PayrollItem> allItems = List.copyOf(computedByEmployee.values());
            BigDecimal totalNetPayout = allItems.stream()
                    .filter(item -> item.getStatus() == PayrollItemStatus.CALCULATED)
                    .map(PayrollItem::getNetSalary)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);

            long durationMillis = Math.max(1L, Duration.ofNanos(System.nanoTime() - startNanos).toMillis());
            Instant completedAt = Instant.now(clock);

            // 5. TX 2 (Singkat & Atomik): Batch save PayrollItems + finalize PayrollRun + insert OutboxEvent!
            PayrollRun finalizedRun = transactionTemplate.execute(status -> finalizeBatchAtomically(
                    batchInput.payrollRun(),
                    allItems,
                    processedCounter.get(),
                    failedCounter.get(),
                    totalNetPayout,
                    completedAt,
                    durationMillis
            ));

            timerSample.stop(Timer.builder("pulsehr.payroll.batch.duration")
                    .tag("executionMode", mode.name())
                    .description("Duration of monthly payroll batch execution")
                    .register(meterRegistry));

            log.info("Payroll completed: runId={} period={}-{} mode={} processed={} failed={} payout={} durationMs={}",
                    finalizedRun.getId(), year, month, mode, processedCounter.get(), failedCounter.get(),
                    totalNetPayout, durationMillis);

            return PayrollRunResponse.from(finalizedRun);
        }
    }

    @Transactional(readOnly = true)
    public PayrollRunResponse getPayrollRun(Long runId) {
        PayrollRun run = payrollRunRepository.findById(runId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        ErrorCode.PAYROLL_NOT_FOUND,
                        "Payroll run not found with id: " + runId
                ));
        return PayrollRunResponse.from(run);
    }

    @Transactional(readOnly = true)
    public List<PayrollItemResponse> getPayrollItems(Long runId) {
        if (!payrollRunRepository.existsById(runId)) {
            throw new ResourceNotFoundException(
                    ErrorCode.PAYROLL_NOT_FOUND,
                    "Payroll run not found with id: " + runId
            );
        }
        return payrollItemRepository.findAllByPayrollRunIdOrderByEmployeeIdAsc(runId).stream()
                .map(PayrollItemResponse::from)
                .toList();
    }

    private PayrollBatchInput prepareBatchInput(int year, int month, ExecutionMode mode, Instant startedAt) {
        if (payrollRunRepository.existsByPeriodYearAndPeriodMonth(year, month)) {
            throw new BusinessRuleViolationException(
                    ErrorCode.PAYROLL_ALREADY_PROCESSED,
                    "Payroll for period " + year + "-" + String.format("%02d", month) + " has already been processed"
            );
        }

        // 1 query JOIN FETCH untuk semua employee aktif + 1 query bulk attendance sebulan penuh (ZERO N+1!)
        List<Employee> activeEmployees = employeeRepository.findAllByStatusWithShift(EmployeeStatus.ACTIVE);

        YearMonth yearMonth = YearMonth.of(year, month);
        LocalDate startDate = yearMonth.atDay(1);
        LocalDate endDate = yearMonth.atEndOfMonth();

        List<AttendanceRecord> monthlyRecords = attendanceRepository
                .findAllByWorkDateBetweenOrderByEmployeeIdAscWorkDateAsc(startDate, endDate);

        Map<Long, List<AttendanceRecord>> attendanceByEmployee = monthlyRecords.stream()
                .collect(Collectors.groupingBy(AttendanceRecord::getEmployeeId));

        PayrollRun run = payrollRunRepository.save(
                PayrollRun.start(year, month, mode, activeEmployees.size(), startedAt)
        );

        return new PayrollBatchInput(run, activeEmployees, attendanceByEmployee);
    }

    private PayrollRun finalizeBatchAtomically(PayrollRun run,
                                               List<PayrollItem> items,
                                               int processedCount,
                                               int failedCount,
                                               BigDecimal totalNetPayout,
                                               Instant completedAt,
                                               long durationMillis) {
        // Hibernate batch_size=50 otomatis mengelompokkan INSERT ini menjadi batch SQL!
        payrollItemRepository.saveAll(items);

        run.finish(processedCount, failedCount, totalNetPayout, completedAt, durationMillis);
        PayrollRun savedRun = payrollRunRepository.save(run);

        // Transactional Outbox: simpan event di transaksi DB YANG SAMA (100% atomik!)
        OutboxEvent outboxEvent = OutboxEvent.pending(
                "PAYROLL_RUN",
                String.valueOf(savedRun.getId()),
                "PAYROLL_COMPLETED",
                payrollCompletedTopic,
                savedRun.getPeriodYear() + "-" + savedRun.getPeriodMonth(),
                serializeSummary(savedRun),
                completedAt
        );
        outboxEventRepository.save(outboxEvent);

        return savedRun;
    }

    private String serializeSummary(PayrollRun run) {
        try {
            return objectMapper.writeValueAsString(PayrollRunResponse.from(run));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize PayrollRun outbox payload", ex);
        }
    }

    private record PayrollBatchInput(
            PayrollRun payrollRun,
            List<Employee> employees,
            Map<Long, List<AttendanceRecord>> attendanceByEmployee
    ) {
    }
}
