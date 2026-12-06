package com.pulsehr.attendance.domain;

import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Pure Unit Test untuk Aggregate Root {@link AttendanceRecord}.
 *
 * <p><b>TEACHING NOTE (Unit Testing Pyramid — Level Terbawah & Tercepat):</b>
 * Perhatikan class ini <b>TIDAK memakai {@code @SpringBootTest} dan TIDAK memakai Mockito!</b>
 * Mengapa? Karena Domain Entity seharusnya 100% pure Java. Test seperti ini berjalan
 * dalam hitungan <b>milidetik</b> dan memverifikasi aturan bisnis paling inti (domain invariants).
 *
 * <p>Pola penulisan setiap test mengikuti <b>AAA Pattern</b>:
 * <ul>
 *   <li><b>Arrange</b>: Siapkan data/objek awal.</li>
 *   <li><b>Act</b>: Jalankan tepat 1 method yang diuji.</li>
 *   <li><b>Assert</b>: Verifikasi hasil/state/exception dengan AssertJ.</li>
 * </ul>
 */
@DisplayName("AttendanceRecord Domain Invariants")
class AttendanceRecordTest {

    private static final LocalDate WORK_DATE = LocalDate.of(2026, 12, 3);
    private static final Instant CLOCK_IN_TIME = Instant.parse("2026-12-03T02:00:00Z"); // 09:00 WIB

    @Nested
    @DisplayName("When clocking out")
    class ClockOutBehavior {

        @Test
        @DisplayName("should transition ON_TIME record to COMPLETED and compute work duration accurately")
        void shouldTransitionOnTimeToCompleted() {
            // Arrange
            AttendanceRecord record = AttendanceRecord.clockIn(
                    1L, WORK_DATE, CLOCK_IN_TIME, -6.2, 106.8166,
                    AttendanceStatus.ON_TIME, 0, "idem-1"
            );
            Instant clockOutTime = Instant.parse("2026-12-03T11:00:00Z"); // 18:00 WIB (9 jam = 540 menit)

            // Act
            record.clockOut(clockOutTime, -6.2001, 106.8167);

            // Assert
            assertThat(record.isClockedOut()).isTrue();
            assertThat(record.getClockOutAt()).isEqualTo(clockOutTime);
            assertThat(record.getWorkDurationMinutes()).isEqualTo(540);
            assertThat(record.getStatus()).isEqualTo(AttendanceStatus.COMPLETED);
        }

        @Test
        @DisplayName("should preserve LATE status even after successful clock-out (for payroll deduction audit)")
        void shouldPreserveLateStatusOnClockOut() {
            // Arrange
            AttendanceRecord record = AttendanceRecord.clockIn(
                    1L, WORK_DATE, CLOCK_IN_TIME.plusSeconds(1800), -6.2, 106.8166,
                    AttendanceStatus.LATE, 30, "idem-2"
            );
            Instant clockOutTime = Instant.parse("2026-12-03T11:00:00Z");

            // Act
            record.clockOut(clockOutTime, -6.2, 106.8166);

            // Assert
            assertThat(record.getStatus()).isEqualTo(AttendanceStatus.LATE);
            assertThat(record.getLateMinutes()).isEqualTo(30);
            assertThat(record.getWorkDurationMinutes()).isEqualTo(510);
        }

        @Test
        @DisplayName("should reject second clock-out attempt with ALREADY_CLOCKED_OUT")
        void shouldRejectDuplicateClockOut() {
            // Arrange
            AttendanceRecord record = AttendanceRecord.clockIn(
                    1L, WORK_DATE, CLOCK_IN_TIME, -6.2, 106.8166,
                    AttendanceStatus.ON_TIME, 0, null
            );
            record.clockOut(CLOCK_IN_TIME.plusSeconds(28800), -6.2, 106.8166);

            // Act & Assert
            assertThatThrownBy(() -> record.clockOut(CLOCK_IN_TIME.plusSeconds(29000), -6.2, 106.8166))
                    .isInstanceOf(BusinessRuleViolationException.class)
                    .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                    .isEqualTo(ErrorCode.ALREADY_CLOCKED_OUT);
        }

        @Test
        @DisplayName("should reject clock-out time earlier than clock-in time")
        void shouldRejectClockOutBeforeClockIn() {
            // Arrange
            AttendanceRecord record = AttendanceRecord.clockIn(
                    1L, WORK_DATE, CLOCK_IN_TIME, -6.2, 106.8166,
                    AttendanceStatus.ON_TIME, 0, null
            );
            Instant invalidEarlierTime = CLOCK_IN_TIME.minusSeconds(1);

            // Act & Assert
            assertThatThrownBy(() -> record.clockOut(invalidEarlierTime, -6.2, 106.8166))
                    .isInstanceOf(BusinessRuleViolationException.class)
                    .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                    .isEqualTo(ErrorCode.INVALID_CLOCK_OUT_TIME);
        }
    }

    @Nested
    @DisplayName("4-Punch Daily Flow (CLOCK_IN -> BREAK_OUT -> BREAK_IN -> CLOCK_OUT)")
    class BreakPunchBehavior {

        @Test
        @DisplayName("should subtract lunch break duration from total workDurationMinutes")
        void shouldTrackBreakAndSubtractFromWorkDuration() {
            AttendanceRecord record = AttendanceRecord.clockIn(
                    1L, WORK_DATE, CLOCK_IN_TIME, -6.2, 106.8166, AttendanceStatus.ON_TIME, 0, null
            );

            // 12:00 WIB -> 13:00 WIB lunch break (60 minutes)
            record.breakOut(Instant.parse("2026-12-03T05:00:00Z"));
            assertThat(record.getStatus()).isEqualTo(AttendanceStatus.ON_BREAK);

            record.breakIn(Instant.parse("2026-12-03T06:00:00Z"));
            assertThat(record.getStatus()).isEqualTo(AttendanceStatus.ON_TIME);
            assertThat(record.getBreakDurationMinutes()).isEqualTo(60);

            // 18:00 WIB clock-out: 9h gross - 1h break = 480 net minutes
            record.clockOut(Instant.parse("2026-12-03T11:00:00Z"), -6.2, 106.8166);
            assertThat(record.getStatus()).isEqualTo(AttendanceStatus.COMPLETED);
            assertThat(record.getWorkDurationMinutes()).isEqualTo(480);
        }

        @Test
        @DisplayName("should reject clock-out while employee is still ON_BREAK")
        void shouldRejectClockOutWhileOnBreak() {
            AttendanceRecord record = AttendanceRecord.clockIn(
                    1L, WORK_DATE, CLOCK_IN_TIME, -6.2, 106.8166, AttendanceStatus.ON_TIME, 0, null
            );
            record.breakOut(Instant.parse("2026-12-03T05:00:00Z"));

            assertThatThrownBy(() -> record.clockOut(Instant.parse("2026-12-03T11:00:00Z"), -6.2, 106.8166))
                    .isInstanceOf(BusinessRuleViolationException.class)
                    .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                    .isEqualTo(ErrorCode.INVALID_PUNCH_TRANSITION);
        }
    }
}
