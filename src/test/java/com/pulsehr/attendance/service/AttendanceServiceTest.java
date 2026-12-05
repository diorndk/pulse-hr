package com.pulsehr.attendance.service;

import com.pulsehr.attendance.api.dto.AttendanceResponse;
import com.pulsehr.attendance.api.dto.ClockInRequest;
import com.pulsehr.attendance.api.dto.ClockOutRequest;
import com.pulsehr.attendance.domain.AttendanceRecord;
import com.pulsehr.attendance.domain.AttendanceStatus;
import com.pulsehr.attendance.domain.policy.ActiveEmployeePolicy;
import com.pulsehr.attendance.domain.policy.AttendanceValidationPolicy;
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

/**
 * Unit Test untuk {@link AttendanceService} dengan Mockito + Fixed {@link Clock}.
 *
 * <p><b>TEACHING NOTES (Aturan Emas Unit Testing untuk Interview Senior SE):</b>
 * <ol>
 *   <li><b>Mock HANYA I/O boundaries (Repository, External API, Kafka, Redis) — JANGAN mock pure domain logic!</b>
 *       Perhatikan bahwa di {@code setUp()}, kita hanya me-mock {@code EmployeeRepository} dan
 *       {@code AttendanceRepository}. Untuk {@code PunctualityEvaluator} dan semua {@code AttendanceValidationPolicy},
 *       kita menggunakan <b>real object</b>!
 *       <i>Kenapa?</i> Jika semua di-mock, test jadi rapuh (coupled ke implementasi internal) dan
 *       tidak mendeteksi bug ketika kolaborasi antar policy rusak!</li>
 *   <li><b>Bekukan waktu dengan {@code Clock.fixed(...)}</b> agar test 100% reproducible di mesin mana pun
 *       dan timezone mana pun.</li>
 *   <li><b>Gunakan {@code ArgumentCaptor}</b> untuk memverifikasi isi sebenarnya dari object yang dikirim
 *       ke {@code attendanceRepository.save(...)}.</li>
 *   <li><b>Gunakan {@code verify(..., never())}</b> pada skenario error untuk memastikan tidak ada
 *       side-effect (write ke DB) ketika validasi gagal!</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AttendanceService Use Cases")
class AttendanceServiceTest {

    @Mock
    private EmployeeRepository employeeRepository;

    @Mock
    private AttendanceRepository attendanceRepository;

    private AttendanceProperties properties;
    private List<AttendanceValidationPolicy> realPolicies;
    private PunctualityEvaluator realPunctualityEvaluator;

    private Shift regularShift;
    private Employee activeEmployee;
    private Employee suspendedEmployee;

    @BeforeEach
    void setUp() {
        properties = new AttendanceProperties(-6.200000, 106.816666, 200.0, 120);
        realPolicies = List.of(
                new ActiveEmployeePolicy(),
                new ShiftWindowPolicy(properties),
                new GeofenceValidationPolicy(properties)
        );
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

    /**
     * Helper factory untuk membuat AttendanceService dengan waktu yang "dibekukan" pada Instant tertentu.
     */
    private AttendanceService serviceAt(String isoUtcTimestamp) {
        Clock fixedClock = Clock.fixed(Instant.parse(isoUtcTimestamp), ZoneOffset.UTC);
        return new AttendanceService(
                employeeRepository,
                attendanceRepository,
                realPolicies,
                realPunctualityEvaluator,
                fixedClock
        );
    }

    @Nested
    @DisplayName("clockIn()")
    class ClockInTests {

        @Test
        @DisplayName("should record ON_TIME attendance when active employee clocks in inside office before grace deadline")
        void shouldClockInOnTimeSuccessfully() {
            // Arrange: 09:05:00 WIB = 02:05:00 UTC (masih dalam grace period 09:15)
            AttendanceService service = serviceAt("2026-12-03T02:05:00Z");
            ClockInRequest request = new ClockInRequest(1L, -6.200100, 106.816700);
            LocalDate expectedWorkDate = LocalDate.of(2026, 12, 3);

            when(attendanceRepository.findByIdempotencyKey("req-key-1")).thenReturn(Optional.empty());
            when(employeeRepository.findByIdWithShift(1L)).thenReturn(Optional.of(activeEmployee));
            when(attendanceRepository.existsByEmployeeIdAndWorkDate(1L, expectedWorkDate)).thenReturn(false);
            when(attendanceRepository.save(any(AttendanceRecord.class)))
                    .thenAnswer(invocation -> invocation.getArgument(0));

            // Act
            AttendanceResponse response = service.clockIn(request, "req-key-1");

            // Assert: verifikasi response + inspect entity yang benar-benar disimpan dengan ArgumentCaptor
            ArgumentCaptor<AttendanceRecord> savedCaptor = ArgumentCaptor.forClass(AttendanceRecord.class);
            verify(attendanceRepository).save(savedCaptor.capture());

            AttendanceRecord saved = savedCaptor.getValue();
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
            // Arrange: 09:20:00 WIB = 02:20:00 UTC (20 menit setelah jam masuk 09:00)
            AttendanceService service = serviceAt("2026-12-03T02:20:00Z");
            ClockInRequest request = new ClockInRequest(1L, -6.200000, 106.816666);

            when(employeeRepository.findByIdWithShift(1L)).thenReturn(Optional.of(activeEmployee));
            when(attendanceRepository.existsByEmployeeIdAndWorkDate(1L, LocalDate.of(2026, 12, 3))).thenReturn(false);
            when(attendanceRepository.save(any(AttendanceRecord.class)))
                    .thenAnswer(invocation -> invocation.getArgument(0));

            // Act
            AttendanceResponse response = service.clockIn(request, null);

            // Assert
            assertThat(response.status()).isEqualTo(AttendanceStatus.LATE);
            assertThat(response.lateMinutes()).isEqualTo(20);
        }

        @Test
        @DisplayName("should return existing record immediately on Idempotency-Key replay without querying Employee DB")
        void shouldReturnExistingRecordOnIdempotencyReplay() {
            // Arrange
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
            when(attendanceRepository.findByIdempotencyKey("duplicate-retry-key"))
                    .thenReturn(Optional.of(existing));

            // Act
            AttendanceResponse response = service.clockIn(
                    new ClockInRequest(1L, -6.2, 106.8166),
                    "duplicate-retry-key"
            );

            // Assert: tidak ada query employee dan tidak ada save baru!
            assertThat(response.clockInAt()).isEqualTo(Instant.parse("2026-12-03T02:04:00Z"));
            verifyNoInteractions(employeeRepository);
            verify(attendanceRepository, never()).save(any());
        }

        @Test
        @DisplayName("should fail fast for SUSPENDED employee and never write to attendance repository")
        void shouldRejectSuspendedEmployee() {
            // Arrange
            AttendanceService service = serviceAt("2026-12-03T02:00:00Z");
            when(employeeRepository.findByIdWithShift(3L)).thenReturn(Optional.of(suspendedEmployee));

            // Act & Assert
            assertThatThrownBy(() -> service.clockIn(new ClockInRequest(3L, -6.2, 106.8166), null))
                    .isInstanceOf(BusinessRuleViolationException.class)
                    .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                    .isEqualTo(ErrorCode.EMPLOYEE_NOT_ACTIVE);

            verify(attendanceRepository, never()).save(any());
        }

        @Test
        @DisplayName("should reject clock-in when employee is too early before shift window")
        void shouldRejectTooEarlyClockIn() {
            // Arrange: 06:30 WIB (00:30 UTC -1 -> 23:30 UTC prev day) -> lebih dari 120 menit sebelum 09:00 WIB
            AttendanceService service = serviceAt("2026-12-02T23:30:00Z"); // 06:30:00 WIB on 2026-12-03
            when(employeeRepository.findByIdWithShift(1L)).thenReturn(Optional.of(activeEmployee));

            // Act & Assert
            assertThatThrownBy(() -> service.clockIn(new ClockInRequest(1L, -6.2, 106.8166), null))
                    .isInstanceOf(BusinessRuleViolationException.class)
                    .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                    .isEqualTo(ErrorCode.TOO_EARLY_TO_CLOCK_IN);

            verify(attendanceRepository, never()).save(any());
        }

        @Test
        @DisplayName("should reject duplicate clock-in on the same workDate with ALREADY_CLOCKED_IN")
        void shouldRejectDuplicateClockInOnSameDay() {
            // Arrange
            AttendanceService service = serviceAt("2026-12-03T02:05:00Z");
            LocalDate workDate = LocalDate.of(2026, 12, 3);
            when(employeeRepository.findByIdWithShift(1L)).thenReturn(Optional.of(activeEmployee));
            when(attendanceRepository.existsByEmployeeIdAndWorkDate(1L, workDate)).thenReturn(true);

            // Act & Assert
            assertThatThrownBy(() -> service.clockIn(new ClockInRequest(1L, -6.2, 106.8166), null))
                    .isInstanceOf(BusinessRuleViolationException.class)
                    .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                    .isEqualTo(ErrorCode.ALREADY_CLOCKED_IN);

            verify(attendanceRepository, never()).save(any());
        }

        @Test
        @DisplayName("should throw EMPLOYEE_NOT_FOUND when employee does not exist")
        void shouldThrowWhenEmployeeNotFound() {
            // Arrange
            AttendanceService service = serviceAt("2026-12-03T02:05:00Z");
            when(employeeRepository.findByIdWithShift(999L)).thenReturn(Optional.empty());

            // Act & Assert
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
            // Arrange: Clock-out jam 18:00 WIB (11:00 UTC), setelah clock-in jam 09:00 WIB (02:00 UTC)
            AttendanceService service = serviceAt("2026-12-03T11:00:00Z");
            LocalDate workDate = LocalDate.of(2026, 12, 3);
            AttendanceRecord existingRecord = AttendanceRecord.clockIn(
                    1L, workDate, Instant.parse("2026-12-03T02:00:00Z"),
                    -6.2, 106.8166, AttendanceStatus.ON_TIME, 0, null
            );

            when(employeeRepository.findByIdWithShift(1L)).thenReturn(Optional.of(activeEmployee));
            when(attendanceRepository.findByEmployeeIdAndWorkDateForUpdate(1L, workDate))
                    .thenReturn(Optional.of(existingRecord));
            when(attendanceRepository.save(any(AttendanceRecord.class)))
                    .thenAnswer(invocation -> invocation.getArgument(0));

            // Act
            AttendanceResponse response = service.clockOut(new ClockOutRequest(1L, -6.2, 106.8166));

            // Assert
            assertThat(response.status()).isEqualTo(AttendanceStatus.COMPLETED);
            assertThat(response.workDurationMinutes()).isEqualTo(540);
            verify(attendanceRepository).save(existingRecord);
        }

        @Test
        @DisplayName("should throw ATTENDANCE_NOT_FOUND if employee attempts clock-out without clocking in")
        void shouldThrowWhenNoClockInExists() {
            // Arrange
            AttendanceService service = serviceAt("2026-12-03T11:00:00Z");
            LocalDate workDate = LocalDate.of(2026, 12, 3);
            when(employeeRepository.findByIdWithShift(1L)).thenReturn(Optional.of(activeEmployee));
            when(attendanceRepository.findByEmployeeIdAndWorkDateForUpdate(1L, workDate)).thenReturn(Optional.empty());

            // Act & Assert
            assertThatThrownBy(() -> service.clockOut(new ClockOutRequest(1L, -6.2, 106.8166)))
                    .isInstanceOf(ResourceNotFoundException.class)
                    .extracting(ex -> ((ResourceNotFoundException) ex).getErrorCode())
                    .isEqualTo(ErrorCode.ATTENDANCE_NOT_FOUND);
        }
    }
}
