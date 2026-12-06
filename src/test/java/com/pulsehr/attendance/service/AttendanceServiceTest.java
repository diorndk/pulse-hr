package com.pulsehr.attendance.service;

import com.pulsehr.attendance.api.dto.AttendanceResponse;
import com.pulsehr.attendance.api.dto.ClockInRequest;
import com.pulsehr.attendance.api.dto.ClockOutRequest;
import com.pulsehr.attendance.domain.AttendanceRecord;
import com.pulsehr.attendance.domain.AttendanceStatus;
import com.pulsehr.attendance.domain.policy.ActiveEmployeePolicy;
import com.pulsehr.attendance.domain.policy.AttendancePolicyPipeline;
import com.pulsehr.attendance.domain.policy.GeofenceValidationPolicy;
import com.pulsehr.attendance.domain.policy.PunctualityEvaluator;
import com.pulsehr.attendance.domain.policy.ShiftWindowPolicy;
import com.pulsehr.attendance.repository.AttendanceRepository;
import com.pulsehr.common.config.AttendanceProperties;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.common.exception.ResourceNotFoundException;
import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.domain.EmployeeStatus;
import com.pulsehr.employee.domain.Shift;
import com.pulsehr.employee.repository.EmployeeRepository;
import com.pulsehr.tenant.feature.TenantFeatureContext;
import com.pulsehr.tenant.service.TenantConfigCacheService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("AttendanceService Use Cases")
class AttendanceServiceTest {

    @Mock
    private EmployeeRepository employeeRepository;

    @Mock
    private AttendanceRepository attendanceRepository;

    @Mock
    private TenantConfigCacheService tenantConfigCacheService;

    private AttendancePolicyPipeline realPolicyPipeline;
    private PunctualityEvaluator realPunctualityEvaluator;

    private Shift regularShift;
    private Employee activeEmployee;
    private Employee suspendedEmployee;

    @BeforeEach
    void setUp() {
        AttendanceProperties properties = new AttendanceProperties(-6.200000, 106.816666, 200.0, 120);
        realPolicyPipeline = new AttendancePolicyPipeline(List.of(
                new ActiveEmployeePolicy(),
                new ShiftWindowPolicy(properties),
                new GeofenceValidationPolicy(properties)
        ));
        realPunctualityEvaluator = new PunctualityEvaluator();

        regularShift = new Shift(
                1L, "REGULAR_WIB", "Regular Shift",
                LocalTime.of(9, 0), LocalTime.of(18, 0), 15, "Asia/Jakarta"
        );
        activeEmployee = new Employee(
                1L, "EMP-001", "Budi Santoso", "budi@pulsehr.local",
                EmployeeStatus.ACTIVE, regularShift, new BigDecimal("15000000")
        );
        suspendedEmployee = new Employee(
                3L, "EMP-003", "Andi Wijaya", "andi@pulsehr.local",
                EmployeeStatus.SUSPENDED, regularShift, new BigDecimal("12000000")
        );
    }

    private AttendanceService serviceAt(String isoUtcTimestamp) {
        Clock fixedClock = Clock.fixed(Instant.parse(isoUtcTimestamp), ZoneOffset.UTC);
        return new AttendanceService(
                employeeRepository,
                attendanceRepository,
                realPolicyPipeline,
                realPunctualityEvaluator,
                tenantConfigCacheService,
                fixedClock
        );
    }

    @Nested
    @DisplayName("clockIn()")
    class ClockInTests {

        @Test
        @DisplayName("should record ON_TIME attendance when active employee clocks in inside office before grace deadline")
        void shouldClockInOnTimeSuccessfully() {
            AttendanceService service = serviceAt("2026-12-03T02:05:00Z");
            ClockInRequest request = new ClockInRequest(1L, -6.200100, 106.816700);
            LocalDate expectedWorkDate = LocalDate.of(2026, 12, 3);

            when(attendanceRepository.findByTenantIdAndIdempotencyKey(1L, "req-key-1")).thenReturn(Optional.empty());
            when(employeeRepository.findByTenantIdAndIdWithShift(1L, 1L)).thenReturn(Optional.of(activeEmployee));
            when(tenantConfigCacheService.getActiveTenant(1L)).thenReturn(TenantFeatureContext.defaultContext(1L));
            when(attendanceRepository.existsByTenantIdAndEmployeeIdAndWorkDate(1L, 1L, expectedWorkDate)).thenReturn(false);
            when(attendanceRepository.save(any(AttendanceRecord.class)))
                    .thenAnswer(invocation -> invocation.getArgument(0));

            AttendanceResponse response = service.clockIn(request, "req-key-1");

            ArgumentCaptor<AttendanceRecord> savedCaptor = ArgumentCaptor.forClass(AttendanceRecord.class);
            verify(attendanceRepository).save(savedCaptor.capture());

            AttendanceRecord saved = savedCaptor.getValue();
            assertThat(saved.getTenantId()).isEqualTo(1L);
            assertThat(saved.getEmployeeId()).isEqualTo(1L);
            assertThat(saved.getWorkDate()).isEqualTo(expectedWorkDate);
            assertThat(saved.getStatus()).isEqualTo(AttendanceStatus.ON_TIME);
            assertThat(saved.getLateMinutes()).isZero();
            assertThat(saved.getIdempotencyKey()).isEqualTo("req-key-1");

            assertThat(response.status()).isEqualTo(AttendanceStatus.ON_TIME);
            assertThat(response.lateMinutes()).isZero();
        }

        @Test
        @DisplayName("should record LATE attendance with accurate lateMinutes when past grace deadline")
        void shouldClockInLateWhenPastGracePeriod() {
            AttendanceService service = serviceAt("2026-12-03T02:20:00Z");
            ClockInRequest request = new ClockInRequest(1L, -6.200000, 106.816666);

            when(employeeRepository.findByTenantIdAndIdWithShift(1L, 1L)).thenReturn(Optional.of(activeEmployee));
            when(tenantConfigCacheService.getActiveTenant(1L)).thenReturn(TenantFeatureContext.defaultContext(1L));
            when(attendanceRepository.existsByTenantIdAndEmployeeIdAndWorkDate(1L, 1L, LocalDate.of(2026, 12, 3))).thenReturn(false);
            when(attendanceRepository.save(any(AttendanceRecord.class)))
                    .thenAnswer(invocation -> invocation.getArgument(0));

            AttendanceResponse response = service.clockIn(request, null);

            assertThat(response.status()).isEqualTo(AttendanceStatus.LATE);
            assertThat(response.lateMinutes()).isEqualTo(20);
        }

        @Test
        @DisplayName("should return existing record immediately on Idempotency-Key replay without querying Employee DB")
        void shouldReturnExistingRecordOnIdempotencyReplay() {
            AttendanceService service = serviceAt("2026-12-03T02:05:00Z");
            AttendanceRecord existing = AttendanceRecord.clockIn(
                    1L,
                    LocalDate.of(2026, 12, 3),
                    Instant.parse("2026-12-03T02:04:00Z"),
                    -6.2, 106.8166,
                    AttendanceStatus.ON_TIME,
                    0,
                    "duplicate-retry-key"
            );
            when(attendanceRepository.findByTenantIdAndIdempotencyKey(1L, "duplicate-retry-key"))
                    .thenReturn(Optional.of(existing));

            AttendanceResponse response = service.clockIn(
                    new ClockInRequest(1L, -6.2, 106.8166),
                    "duplicate-retry-key"
            );

            assertThat(response.clockInAt()).isEqualTo(Instant.parse("2026-12-03T02:04:00Z"));
            verifyNoInteractions(employeeRepository);
            verify(attendanceRepository, never()).save(any());
        }

        @Test
        @DisplayName("should fail fast for SUSPENDED employee and never write to attendance repository")
        void shouldRejectSuspendedEmployee() {
            AttendanceService service = serviceAt("2026-12-03T02:00:00Z");
            when(employeeRepository.findByTenantIdAndIdWithShift(1L, 3L)).thenReturn(Optional.of(suspendedEmployee));
            when(tenantConfigCacheService.getActiveTenant(1L)).thenReturn(TenantFeatureContext.defaultContext(1L));

            assertThatThrownBy(() -> service.clockIn(new ClockInRequest(3L, -6.2, 106.8166), null))
                    .isInstanceOf(BusinessRuleViolationException.class)
                    .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                    .isEqualTo(ErrorCode.EMPLOYEE_NOT_ACTIVE);

            verify(attendanceRepository, never()).save(any());
        }

        @Test
        @DisplayName("should reject clock-in when employee is too early before shift window")
        void shouldRejectTooEarlyClockIn() {
            AttendanceService service = serviceAt("2026-12-02T23:30:00Z");
            when(employeeRepository.findByTenantIdAndIdWithShift(1L, 1L)).thenReturn(Optional.of(activeEmployee));
            when(tenantConfigCacheService.getActiveTenant(1L)).thenReturn(TenantFeatureContext.defaultContext(1L));

            assertThatThrownBy(() -> service.clockIn(new ClockInRequest(1L, -6.2, 106.8166), null))
                    .isInstanceOf(BusinessRuleViolationException.class)
                    .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                    .isEqualTo(ErrorCode.TOO_EARLY_TO_CLOCK_IN);

            verify(attendanceRepository, never()).save(any());
        }

        @Test
        @DisplayName("should reject duplicate clock-in on the same workDate with ALREADY_CLOCKED_IN")
        void shouldRejectDuplicateClockInOnSameDay() {
            AttendanceService service = serviceAt("2026-12-03T02:05:00Z");
            LocalDate workDate = LocalDate.of(2026, 12, 3);
            when(employeeRepository.findByTenantIdAndIdWithShift(1L, 1L)).thenReturn(Optional.of(activeEmployee));
            when(tenantConfigCacheService.getActiveTenant(1L)).thenReturn(TenantFeatureContext.defaultContext(1L));
            when(attendanceRepository.existsByTenantIdAndEmployeeIdAndWorkDate(1L, 1L, workDate)).thenReturn(true);

            assertThatThrownBy(() -> service.clockIn(new ClockInRequest(1L, -6.2, 106.8166), null))
                    .isInstanceOf(BusinessRuleViolationException.class)
                    .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                    .isEqualTo(ErrorCode.ALREADY_CLOCKED_IN);

            verify(attendanceRepository, never()).save(any());
        }

        @Test
        @DisplayName("should throw EMPLOYEE_NOT_FOUND when employee does not exist")
        void shouldThrowWhenEmployeeNotFound() {
            AttendanceService service = serviceAt("2026-12-03T02:05:00Z");
            when(employeeRepository.findByTenantIdAndIdWithShift(1L, 999L)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.clockIn(new ClockInRequest(999L, -6.2, 106.8166), null))
                    .isInstanceOf(ResourceNotFoundException.class)
                    .extracting(ex -> ((ResourceNotFoundException) ex).getErrorCode())
                    .isEqualTo(ErrorCode.EMPLOYEE_NOT_FOUND);
        }
    }

    @Nested
    @DisplayName("clockOut()")
    class ClockOutTests {

        @Test
        @DisplayName("should complete attendance record and compute work duration")
        void shouldClockOutSuccessfully() {
            AttendanceService service = serviceAt("2026-12-03T11:00:00Z");
            LocalDate workDate = LocalDate.of(2026, 12, 3);
            AttendanceRecord existingRecord = AttendanceRecord.clockIn(
                    1L, workDate, Instant.parse("2026-12-03T02:00:00Z"),
                    -6.2, 106.8166, AttendanceStatus.ON_TIME, 0, null
            );

            when(employeeRepository.findByTenantIdAndIdWithShift(1L, 1L)).thenReturn(Optional.of(activeEmployee));
            when(attendanceRepository.findByTenantIdAndEmployeeIdAndWorkDateForUpdate(1L, 1L, workDate))
                    .thenReturn(Optional.of(existingRecord));
            when(attendanceRepository.save(any(AttendanceRecord.class)))
                    .thenAnswer(invocation -> invocation.getArgument(0));

            AttendanceResponse response = service.clockOut(new ClockOutRequest(1L, -6.2, 106.8166));

            assertThat(response.status()).isEqualTo(AttendanceStatus.COMPLETED);
            assertThat(response.workDurationMinutes()).isEqualTo(540);
            verify(attendanceRepository).save(existingRecord);
        }

        @Test
        @DisplayName("should throw ATTENDANCE_NOT_FOUND if employee attempts clock-out without clocking in")
        void shouldThrowWhenNoClockInExists() {
            AttendanceService service = serviceAt("2026-12-03T11:00:00Z");
            LocalDate workDate = LocalDate.of(2026, 12, 3);
            when(employeeRepository.findByTenantIdAndIdWithShift(1L, 1L)).thenReturn(Optional.of(activeEmployee));
            when(attendanceRepository.findByTenantIdAndEmployeeIdAndWorkDateForUpdate(1L, 1L, workDate))
                    .thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.clockOut(new ClockOutRequest(1L, -6.2, 106.8166)))
                    .isInstanceOf(ResourceNotFoundException.class)
                    .extracting(ex -> ((ResourceNotFoundException) ex).getErrorCode())
                    .isEqualTo(ErrorCode.ATTENDANCE_NOT_FOUND);
        }
    }
}
