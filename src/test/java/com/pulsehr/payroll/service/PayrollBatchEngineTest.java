package com.pulsehr.payroll.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.pulsehr.attendance.repository.AttendanceRepository;
import com.pulsehr.common.concurrency.AsyncExecutorConfig;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.common.outbox.OutboxEvent;
import com.pulsehr.common.outbox.OutboxEventRepository;
import com.pulsehr.common.redis.RedisDistributedLock;
import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.domain.EmployeeStatus;
import com.pulsehr.employee.domain.Shift;
import com.pulsehr.employee.repository.EmployeeRepository;
import com.pulsehr.payroll.api.dto.PayrollRunResponse;
import com.pulsehr.payroll.api.dto.RunPayrollRequest;
import com.pulsehr.payroll.domain.ExecutionMode;
import com.pulsehr.payroll.domain.PayrollCalculator;
import com.pulsehr.payroll.domain.PayrollItem;
import com.pulsehr.payroll.domain.PayrollItemStatus;
import com.pulsehr.payroll.domain.PayrollRun;
import com.pulsehr.payroll.domain.PayrollRunStatus;
import com.pulsehr.payroll.repository.PayrollItemRepository;
import com.pulsehr.payroll.repository.PayrollRunRepository;
import com.pulsehr.tenant.feature.TenantFeatureContext;
import com.pulsehr.tenant.service.TenantConfigCacheService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("Chunked, Checkpoint-Resumable Multi-Tenant PayrollBatchEngine")
class PayrollBatchEngineTest {

    @Mock
    private EmployeeRepository employeeRepository;
    @Mock
    private AttendanceRepository attendanceRepository;
    @Mock
    private PayrollRunRepository payrollRunRepository;
    @Mock
    private PayrollItemRepository payrollItemRepository;
    @Mock
    private OutboxEventRepository outboxEventRepository;
    @Mock
    private TenantConfigCacheService tenantConfigCacheService;
    @Mock
    private RedisDistributedLock distributedLock;

    private ExecutorService platformExecutor;
    private ExecutorService virtualExecutor;
    private TransactionTemplate directTransactionTemplate;
    private SimpleMeterRegistry meterRegistry;
    private PayrollBatchEngine engine;

    private static final Instant FIXED_NOW = Instant.parse("2026-12-31T10:00:00Z");
    private final Clock fixedClock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    @BeforeEach
    void setUp() {
        AsyncExecutorConfig executorConfig = new AsyncExecutorConfig();
        platformExecutor = executorConfig.payrollPlatformExecutor();
        virtualExecutor = executorConfig.payrollVirtualExecutor();
        meterRegistry = new SimpleMeterRegistry();

        directTransactionTemplate = new TransactionTemplate() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                return action.doInTransaction(mock(TransactionStatus.class));
            }

            @Override
            public void executeWithoutResult(Consumer<TransactionStatus> action) {
                action.accept(mock(TransactionStatus.class));
            }
        };

        engine = new PayrollBatchEngine(
                employeeRepository,
                attendanceRepository,
                payrollRunRepository,
                payrollItemRepository,
                outboxEventRepository,
                new PayrollCalculator(),
                tenantConfigCacheService,
                distributedLock,
                platformExecutor,
                virtualExecutor,
                directTransactionTemplate,
                new ObjectMapper().registerModule(new JavaTimeModule()),
                fixedClock,
                meterRegistry,
                8,
                25,
                300,
                "payroll.completed.v1"
        );
    }

    @AfterEach
    void tearDown() {
        platformExecutor.shutdownNow();
        virtualExecutor.shutdownNow();
    }

    @ParameterizedTest
    @EnumSource(ExecutionMode.class)
    @DisplayName("should process 50 employees across 2 keyset chunks, update checkpoints, and verify lock lease renewal")
    void shouldProcess50EmployeesConcurrentlyInBothModes(ExecutionMode mode) {
        Shift shift = new Shift(1L, "REG", "Regular", LocalTime.of(9, 0), LocalTime.of(18, 0), 15, "Asia/Jakarta");
        List<Employee> chunk1 = new ArrayList<>();
        List<Employee> chunk2 = new ArrayList<>();
        for (long i = 1; i <= 25; i++) {
            chunk1.add(new Employee(i, "EMP-" + i, "Employee " + i, "emp" + i + "@pulsehr.local",
                    EmployeeStatus.ACTIVE, shift, new BigDecimal("10000000.00")));
        }
        for (long i = 26; i <= 50; i++) {
            chunk2.add(new Employee(i, "EMP-" + i, "Employee " + i, "emp" + i + "@pulsehr.local",
                    EmployeeStatus.ACTIVE, shift, new BigDecimal("10000000.00")));
        }

        RedisDistributedLock.LockHandle mockHandle = mock(RedisDistributedLock.LockHandle.class);
        when(mockHandle.renew(Duration.ofSeconds(300))).thenReturn(true);
        when(distributedLock.tryLock(eq("payroll:2026-12"), any(Duration.class))).thenReturn(Optional.of(mockHandle));
        when(tenantConfigCacheService.getActiveTenant(1L)).thenReturn(TenantFeatureContext.defaultContext(1L));
        when(payrollRunRepository.findByTenantIdAndPeriodYearAndPeriodMonth(1L, 2026, 12)).thenReturn(Optional.empty());
        when(payrollRunRepository.existsByTenantIdAndPeriodYearAndPeriodMonth(1L, 2026, 12)).thenReturn(false);
        when(employeeRepository.countByTenantIdAndStatus(1L, EmployeeStatus.ACTIVE)).thenReturn(50L);
        when(employeeRepository.findChunkByTenantIdAndStatusAfterId(eq(1L), eq(EmployeeStatus.ACTIVE), eq(0L), any(Pageable.class)))
                .thenReturn(chunk1);
        when(employeeRepository.findChunkByTenantIdAndStatusAfterId(eq(1L), eq(EmployeeStatus.ACTIVE), eq(25L), any(Pageable.class)))
                .thenReturn(chunk2);
        when(employeeRepository.findChunkByTenantIdAndStatusAfterId(eq(1L), eq(EmployeeStatus.ACTIVE), eq(50L), any(Pageable.class)))
                .thenReturn(List.of());
        when(attendanceRepository.findAllByTenantIdAndEmployeeIdInAndWorkDateBetweenOrderByEmployeeIdAscWorkDateAsc(
                eq(1L), anyList(), any(), any())).thenReturn(List.of());
        when(payrollRunRepository.save(any(PayrollRun.class))).thenAnswer(inv -> {
            PayrollRun run = inv.getArgument(0);
            if (run.getId() == null) {
                ReflectionTestUtils.setField(run, "id", 77L);
            }
            return run;
        });

        PayrollRunResponse response = engine.runMonthlyPayroll(new RunPayrollRequest(2026, 12, mode));

        assertThat(response.status()).isEqualTo(PayrollRunStatus.COMPLETED);
        assertThat(response.executionMode()).isEqualTo(mode);
        assertThat(response.processedCount()).isEqualTo(50);
        assertThat(response.lastEmployeeId()).isEqualTo(50L);
        assertThat(response.failedCount()).isZero();
        assertThat(response.totalNetPayout()).isEqualByComparingTo("450000000.00");

        verify(mockHandle, times(2)).renew(Duration.ofSeconds(300));
        verify(mockHandle).close();

        ArgumentCaptor<OutboxEvent> outboxCaptor = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outboxEventRepository).save(outboxCaptor.capture());
        assertThat(outboxCaptor.getValue().getTopic()).isEqualTo("payroll.completed.v1");
        assertThat(outboxCaptor.getValue().getPartitionKey()).isEqualTo("1:2026-12");
    }

    @Test
    @DisplayName("Crash Recovery: should resume stale PROCESSING run from checkpoint lastEmployeeId without double-paying")
    void shouldResumeCrashedRunFromCheckpointWithoutDoublePaying() {
        Shift shift = new Shift(1L, "REG", "Regular", LocalTime.of(9, 0), LocalTime.of(18, 0), 15, "Asia/Jakarta");
        List<Employee> remainingChunk = new ArrayList<>();
        for (long i = 26; i <= 30; i++) {
            remainingChunk.add(new Employee(i, "EMP-" + i, "Employee " + i, "emp" + i + "@pulsehr.local",
                    EmployeeStatus.ACTIVE, shift, new BigDecimal("10000000.00")));
        }

        // Simulate run that crashed 5 minutes ago after completing employees 1..25 (payout 225,000,000.00)
        Instant crashedTime = FIXED_NOW.minusSeconds(300);
        PayrollRun interruptedRun = PayrollRun.start(1L, 2026, 10, ExecutionMode.VIRTUAL_THREADS, 30, crashedTime);
        ReflectionTestUtils.setField(interruptedRun, "id", 55L);
        interruptedRun.recordChunkProgress(25L, 25, 0, new BigDecimal("225000000.00"), crashedTime);

        RedisDistributedLock.LockHandle mockHandle = mock(RedisDistributedLock.LockHandle.class);
        when(distributedLock.tryLock(eq("payroll:2026-10"), any(Duration.class))).thenReturn(Optional.of(mockHandle));
        when(tenantConfigCacheService.getActiveTenant(1L)).thenReturn(TenantFeatureContext.defaultContext(1L));
        when(payrollRunRepository.findByTenantIdAndPeriodYearAndPeriodMonth(1L, 2026, 10))
                .thenReturn(Optional.of(interruptedRun));
        when(employeeRepository.countByTenantIdAndStatus(1L, EmployeeStatus.ACTIVE)).thenReturn(30L);
        when(employeeRepository.findChunkByTenantIdAndStatusAfterId(eq(1L), eq(EmployeeStatus.ACTIVE), eq(25L), any(Pageable.class)))
                .thenReturn(remainingChunk);
        when(attendanceRepository.findAllByTenantIdAndEmployeeIdInAndWorkDateBetweenOrderByEmployeeIdAscWorkDateAsc(
                eq(1L), anyList(), any(), any())).thenReturn(List.of());
        when(payrollRunRepository.save(any(PayrollRun.class))).thenAnswer(inv -> inv.getArgument(0));

        PayrollRunResponse resumed = engine.runMonthlyPayroll(new RunPayrollRequest(2026, 10, ExecutionMode.VIRTUAL_THREADS));

        assertThat(resumed.status()).isEqualTo(PayrollRunStatus.COMPLETED);
        assertThat(resumed.processedCount()).isEqualTo(30);
        assertThat(resumed.lastEmployeeId()).isEqualTo(30L);
        assertThat(resumed.totalNetPayout()).isEqualByComparingTo("270000000.00");
    }

    @Test
    @DisplayName("Lease Safety: should abort immediately and mark run FAILED if distributed lock renewal returns false")
    void shouldAbortAndMarkFailedWhenLockRenewalFails() {
        Shift shift = new Shift(1L, "REG", "Regular", LocalTime.of(9, 0), LocalTime.of(18, 0), 15, "Asia/Jakarta");
        List<Employee> chunk1 = new ArrayList<>();
        for (long i = 1; i <= 25; i++) {
            chunk1.add(new Employee(i, "EMP-" + i, "Employee " + i, "emp" + i + "@pulsehr.local",
                    EmployeeStatus.ACTIVE, shift, new BigDecimal("10000000.00")));
        }

        RedisDistributedLock.LockHandle mockHandle = mock(RedisDistributedLock.LockHandle.class);
        when(mockHandle.renew(Duration.ofSeconds(300))).thenReturn(false);
        when(distributedLock.tryLock(eq("payroll:2026-09"), any(Duration.class))).thenReturn(Optional.of(mockHandle));
        when(tenantConfigCacheService.getActiveTenant(1L)).thenReturn(TenantFeatureContext.defaultContext(1L));
        when(payrollRunRepository.findByTenantIdAndPeriodYearAndPeriodMonth(1L, 2026, 9)).thenReturn(Optional.empty());
        when(payrollRunRepository.existsByTenantIdAndPeriodYearAndPeriodMonth(1L, 2026, 9)).thenReturn(false);
        when(employeeRepository.countByTenantIdAndStatus(1L, EmployeeStatus.ACTIVE)).thenReturn(50L);
        when(employeeRepository.findChunkByTenantIdAndStatusAfterId(eq(1L), eq(EmployeeStatus.ACTIVE), eq(0L), any(Pageable.class)))
                .thenReturn(chunk1);
        when(attendanceRepository.findAllByTenantIdAndEmployeeIdInAndWorkDateBetweenOrderByEmployeeIdAscWorkDateAsc(
                eq(1L), anyList(), any(), any())).thenReturn(List.of());

        final PayrollRun[] capturedRun = new PayrollRun[1];
        when(payrollRunRepository.save(any(PayrollRun.class))).thenAnswer(inv -> {
            PayrollRun run = inv.getArgument(0);
            if (run.getId() == null) {
                ReflectionTestUtils.setField(run, "id", 99L);
            }
            capturedRun[0] = run;
            return run;
        });
        when(payrollRunRepository.findByTenantIdAndId(1L, 99L)).thenAnswer(inv -> Optional.ofNullable(capturedRun[0]));

        assertThatThrownBy(() -> engine.runMonthlyPayroll(new RunPayrollRequest(2026, 9, ExecutionMode.VIRTUAL_THREADS)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                .isEqualTo(ErrorCode.LOCK_ACQUISITION_FAILED);

        assertThat(capturedRun[0].getStatus()).isEqualTo(PayrollRunStatus.FAILED);
        assertThat(capturedRun[0].getLastEmployeeId()).isEqualTo(25L);
    }

    @Test
    @DisplayName("should isolate single corrupt employee failure without aborting remaining employees")
    void shouldIsolatePartialEmployeeFailure() {
        Shift shift = new Shift(1L, "REG", "Regular", LocalTime.of(9, 0), LocalTime.of(18, 0), 15, "Asia/Jakarta");
        Employee goodEmp = new Employee(1L, "EMP-1", "Good", "good@pulsehr.local", EmployeeStatus.ACTIVE, shift, new BigDecimal("10000000.00"));
        Employee corruptEmp = new Employee(2L, "EMP-2", "Corrupt", "bad@pulsehr.local", EmployeeStatus.ACTIVE, shift, new BigDecimal("-5000.00"));

        RedisDistributedLock.LockHandle mockHandle = mock(RedisDistributedLock.LockHandle.class);
        when(distributedLock.tryLock(eq("payroll:2026-11"), any(Duration.class))).thenReturn(Optional.of(mockHandle));
        when(tenantConfigCacheService.getActiveTenant(1L)).thenReturn(TenantFeatureContext.defaultContext(1L));
        when(payrollRunRepository.findByTenantIdAndPeriodYearAndPeriodMonth(1L, 2026, 11)).thenReturn(Optional.empty());
        when(payrollRunRepository.existsByTenantIdAndPeriodYearAndPeriodMonth(1L, 2026, 11)).thenReturn(false);
        when(employeeRepository.countByTenantIdAndStatus(1L, EmployeeStatus.ACTIVE)).thenReturn(2L);
        when(employeeRepository.findChunkByTenantIdAndStatusAfterId(eq(1L), eq(EmployeeStatus.ACTIVE), eq(0L), any(Pageable.class)))
                .thenReturn(List.of(goodEmp, corruptEmp));
        when(attendanceRepository.findAllByTenantIdAndEmployeeIdInAndWorkDateBetweenOrderByEmployeeIdAscWorkDateAsc(
                eq(1L), anyList(), any(), any())).thenReturn(List.of());
        when(payrollRunRepository.save(any(PayrollRun.class))).thenAnswer(inv -> {
            PayrollRun run = inv.getArgument(0);
            if (run.getId() == null) {
                ReflectionTestUtils.setField(run, "id", 88L);
            }
            return run;
        });

        PayrollRunResponse response = engine.runMonthlyPayroll(new RunPayrollRequest(2026, 11, ExecutionMode.VIRTUAL_THREADS));

        assertThat(response.status()).isEqualTo(PayrollRunStatus.COMPLETED_WITH_ERRORS);
        assertThat(response.processedCount()).isEqualTo(1);
        assertThat(response.failedCount()).isEqualTo(1);
        assertThat(response.totalNetPayout()).isEqualByComparingTo("9000000.00");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<PayrollItem>> itemsCaptor = ArgumentCaptor.forClass(List.class);
        verify(payrollItemRepository).saveAll(itemsCaptor.capture());
        assertThat(itemsCaptor.getValue())
                .anySatisfy(item -> {
                    assertThat(item.getEmployeeId()).isEqualTo(2L);
                    assertThat(item.getStatus()).isEqualTo(PayrollItemStatus.FAILED);
                    assertThat(item.getErrorMessage()).contains("Base salary cannot be negative");
                });
    }

    @Test
    @DisplayName("should reject concurrent trigger immediately with LOCK_ACQUISITION_FAILED (409) when lock is held")
    void shouldRejectWhenDistributedLockIsBusy() {
        when(distributedLock.tryLock(eq("payroll:2026-12"), any(Duration.class))).thenReturn(Optional.empty());

        assertThatThrownBy(() -> engine.runMonthlyPayroll(new RunPayrollRequest(2026, 12, ExecutionMode.VIRTUAL_THREADS)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                .isEqualTo(ErrorCode.LOCK_ACQUISITION_FAILED);

        verifyNoInteractions(employeeRepository, payrollRunRepository, payrollItemRepository);
    }
}
