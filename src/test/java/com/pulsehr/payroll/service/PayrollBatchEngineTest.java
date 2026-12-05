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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * =============================================================================
 * DAY 5 LAB: Advanced Java 21 Multithreading — PayrollBatchEngine Concurrency Test!
 * =============================================================================
 * Memverifikasi:
 * 1. Eksekusi paralel 50 karyawan menghasilkan payout identik &amp; akurat di KEDUA mode:
 *    {@code PLATFORM_THREADS} (Bounded ThreadPoolExecutor) &amp; {@code VIRTUAL_THREADS} (Java 21 Loom)!
 * 2. Distributed Lock contention menolak run ganda secara bersih ({@code LOCK_ACQUISITION_FAILED}).
 * 3. Partial Failure Isolation: 1 karyawan error tidak merusak 49 karyawan lainnya.
 * 4. Transactional Outbox event tersimpan atomik bersama finalisasi payroll run.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("Day 5: PayrollBatchEngine Multithreading (Platform vs Virtual Threads)")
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
    private RedisDistributedLock distributedLock;

    private ExecutorService platformExecutor;
    private ExecutorService virtualExecutor;
    private TransactionTemplate directTransactionTemplate;
    private SimpleMeterRegistry meterRegistry;
    private PayrollBatchEngine engine;

    private final Clock fixedClock = Clock.fixed(Instant.parse("2026-12-31T10:00:00Z"), ZoneOffset.UTC);

    @BeforeEach
    void setUp() {
        AsyncExecutorConfig executorConfig = new AsyncExecutorConfig();
        platformExecutor = executorConfig.payrollPlatformExecutor();
        virtualExecutor = executorConfig.payrollVirtualExecutor();
        meterRegistry = new SimpleMeterRegistry();

        // TransactionTemplate sederhana yang langsung mengeksekusi callback secara sinkron di unit test
        directTransactionTemplate = new TransactionTemplate() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                return action.doInTransaction(mock(TransactionStatus.class));
            }
        };

        engine = new PayrollBatchEngine(
                employeeRepository,
                attendanceRepository,
                payrollRunRepository,
                payrollItemRepository,
                outboxEventRepository,
                new PayrollCalculator(),
                distributedLock,
                platformExecutor,
                virtualExecutor,
                directTransactionTemplate,
                new ObjectMapper().registerModule(new JavaTimeModule()),
                fixedClock,
                meterRegistry,
                8,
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
    @DisplayName("should process 50 employees in parallel with exact BigDecimal accuracy in both PLATFORM_THREADS and VIRTUAL_THREADS")
    void shouldProcess50EmployeesConcurrentlyInBothModes(ExecutionMode mode) {
        // Arrange: 50 karyawan aktif masing-masing gaji 10.000.000
        // Pajak tiap karyawan = (5% * 5jt = 250rb) + (15% * 5jt = 750rb) = 1.000.000
        // Net tiap karyawan = 9.000.000 -> Total 50 karyawan HARUS TEPAT 450.000.000.00!
        Shift shift = new Shift(1L, "REG", "Regular", LocalTime.of(9, 0), LocalTime.of(18, 0), 15, "Asia/Jakarta");
        List<Employee> employees = new ArrayList<>();
        for (long i = 1; i <= 50; i++) {
            employees.add(new Employee(
                    i, "EMP-" + i, "Employee " + i, "emp" + i + "@pulsehr.local",
                    EmployeeStatus.ACTIVE, shift, new BigDecimal("10000000.00")
            ));
        }

        RedisDistributedLock.LockHandle mockHandle = mock(RedisDistributedLock.LockHandle.class);
        when(distributedLock.tryLock(eq("payroll:2026-12"), any(Duration.class))).thenReturn(Optional.of(mockHandle));
        when(payrollRunRepository.existsByPeriodYearAndPeriodMonth(2026, 12)).thenReturn(false);
        when(employeeRepository.findAllByStatusWithShift(EmployeeStatus.ACTIVE)).thenReturn(employees);
        when(attendanceRepository.findAllByWorkDateBetweenOrderByEmployeeIdAscWorkDateAsc(any(), any()))
                .thenReturn(List.of());
        when(payrollRunRepository.save(any(PayrollRun.class))).thenAnswer(inv -> {
            PayrollRun run = inv.getArgument(0);
            if (run.getId() == null) {
                ReflectionTestUtils.setField(run, "id", 77L);
            }
            return run;
        });

        // Act
        PayrollRunResponse response = engine.runMonthlyPayroll(new RunPayrollRequest(2026, 12, mode));

        // Assert: ZERO race condition dalam akumulasi 50 worker thread paralel!
        assertThat(response.status()).isEqualTo(PayrollRunStatus.COMPLETED);
        assertThat(response.executionMode()).isEqualTo(mode);
        assertThat(response.processedCount()).isEqualTo(50);
        assertThat(response.failedCount()).isZero();
        assertThat(response.totalNetPayout()).isEqualByComparingTo("450000000.00");

        // Pastikan Transactional Outbox event tersimpan!
        ArgumentCaptor<OutboxEvent> outboxCaptor = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outboxEventRepository).save(outboxCaptor.capture());
        assertThat(outboxCaptor.getValue().getTopic()).isEqualTo("payroll.completed.v1");
        assertThat(outboxCaptor.getValue().getPartitionKey()).isEqualTo("2026-12");

        // Pastikan Distributed Lock dilepaskan lewat try-with-resources!
        verify(mockHandle).close();
    }

    @Test
    @DisplayName("should isolate single corrupt employee failure without aborting remaining employees")
    void shouldIsolatePartialEmployeeFailure() {
        Shift shift = new Shift(1L, "REG", "Regular", LocalTime.of(9, 0), LocalTime.of(18, 0), 15, "Asia/Jakarta");
        Employee goodEmp = new Employee(1L, "EMP-1", "Good", "good@pulsehr.local", EmployeeStatus.ACTIVE, shift, new BigDecimal("10000000.00"));
        Employee corruptEmp = new Employee(2L, "EMP-2", "Corrupt", "bad@pulsehr.local", EmployeeStatus.ACTIVE, shift, new BigDecimal("-5000.00"));

        RedisDistributedLock.LockHandle mockHandle = mock(RedisDistributedLock.LockHandle.class);
        when(distributedLock.tryLock(eq("payroll:2026-11"), any(Duration.class))).thenReturn(Optional.of(mockHandle));
        when(payrollRunRepository.existsByPeriodYearAndPeriodMonth(2026, 11)).thenReturn(false);
        when(employeeRepository.findAllByStatusWithShift(EmployeeStatus.ACTIVE)).thenReturn(List.of(goodEmp, corruptEmp));
        when(attendanceRepository.findAllByWorkDateBetweenOrderByEmployeeIdAscWorkDateAsc(any(), any())).thenReturn(List.of());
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
