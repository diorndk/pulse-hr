package com.pulsehr.attendance.domain.policy;

import com.pulsehr.attendance.domain.AttendanceStatus;
import com.pulsehr.attendance.domain.policy.PunctualityEvaluator.PunctualityResult;
import com.pulsehr.employee.domain.Shift;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Parameterized Boundary Tests untuk {@link PunctualityEvaluator}.
 *
 * <p><b>TEACHING NOTE (Boundary Value Analysis — Teknik Wajib Senior SE):</b>
 * Sebagian besar bug production bersembunyi tepat di batas kondisi (off-by-one: {@code <} vs {@code <=}).
 * Dengan {@code @ParameterizedTest} + {@code @CsvSource}, kita menguji 6 titik batas sekaligus
 * dalam 1 method test yang super bersih dan mudah dibaca:
 * <ul>
 *   <li>Datang lebih awal (08:45 WIB) -> ON_TIME, 0 menit</li>
 *   <li>Tepat jam mulai (09:00:00 WIB) -> ON_TIME, 0 menit</li>
 *   <li>Tepat batas akhir grace period (09:15:00 WIB) -> ON_TIME, 0 menit</li>
 *   <li>Lewat 1 detik dari grace period (09:15:01 WIB) -> LATE, 16 menit</li>
 *   <li>Telat 1 jam penuh (10:00:00 WIB) -> LATE, 60 menit</li>
 * </ul>
 * Catatan konversi zona waktu: Asia/Jakarta = UTC+7, jadi 09:00:00 WIB = 02:00:00 UTC.
 */
@DisplayName("PunctualityEvaluator Boundary Conditions")
class PunctualityEvaluatorTest {

    private final PunctualityEvaluator evaluator = new PunctualityEvaluator();

    private final Shift regularJakartaShift = new Shift(
            1L,
            "REGULAR_WIB",
            "Regular Office Shift",
            LocalTime.of(9, 0),
            LocalTime.of(18, 0),
            15,
            "Asia/Jakarta"
    );

    @ParameterizedTest(name = "clockInUtc={0} -> expectedStatus={1}, expectedLateMinutes={2}")
    @CsvSource({
            // 08:45:00 WIB (early)
            "2026-12-03T01:45:00Z, ON_TIME, 0",
            // 09:00:00 WIB (exact start)
            "2026-12-03T02:00:00Z, ON_TIME, 0",
            // 09:14:59 WIB (1s before grace deadline)
            "2026-12-03T02:14:59Z, ON_TIME, 0",
            // 09:15:00 WIB (exact grace deadline — inclusive!)
            "2026-12-03T02:15:00Z, ON_TIME, 0",
            // 09:15:01 WIB (1s past grace deadline -> LATE, ceiling 15m1s = 16m)
            "2026-12-03T02:15:01Z, LATE,    16",
            // 10:00:00 WIB (60 minutes late)
            "2026-12-03T03:00:00Z, LATE,    60"
    })
    @DisplayName("should evaluate punctuality accurately across grace period boundaries")
    void shouldEvaluatePunctualityBoundaries(String clockInUtc,
                                             AttendanceStatus expectedStatus,
                                             int expectedLateMinutes) {
        // Arrange
        LocalDate workDate = LocalDate.of(2026, 12, 3);
        Instant clockInAt = Instant.parse(clockInUtc);

        // Act
        PunctualityResult result = evaluator.evaluate(regularJakartaShift, workDate, clockInAt);

        // Assert
        assertThat(result.status()).isEqualTo(expectedStatus);
        assertThat(result.lateMinutes()).isEqualTo(expectedLateMinutes);
    }
}
