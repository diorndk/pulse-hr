package com.pulsehr.attendance.domain.policy;

import com.pulsehr.attendance.domain.AttendanceStatus;
import com.pulsehr.employee.domain.Shift;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;

/**
 * Pure Domain Service untuk menentukan ketepatan waktu ({@code ON_TIME} vs {@code LATE})
 * dan jumlah menit keterlambatan berdasarkan {@link Shift}.
 *
 * <p><b>TEACHING NOTE (Boundary Condition & Business Precision):</b>
 * Aturan keterlambatan sering jadi sumber bug halus (off-by-one error) dan sengketa payroll!
 * Mari kita definisikan secara eksplisit dan uji semua boundary-nya di unit test:
 * <ul>
 *   <li>Shift mulai 09:00, grace period 15 menit → deadline = 09:15:00.</li>
 *   <li>Clock-in 09:15:00 (tepat di batas) → {@code ON_TIME}, {@code lateMinutes = 0}.</li>
 *   <li>Clock-in 09:15:01 (lewat 1 detik) → {@code LATE}. Menit telat dihitung dari
 *       {@code shiftStart} (09:00) dengan pembulatan ke atas (ceiling), yaitu 16 menit
 *       (atau minimal 1 menit jika melewati deadline).</li>
 * </ul>
 */
@Component
public class PunctualityEvaluator {

    /**
     * Value Object hasil evaluasi punctuality — immutable Java 21 Record.
     */
    public record PunctualityResult(AttendanceStatus status, int lateMinutes) {
    }

    /**
     * Mengevaluasi apakah {@code clockInAt} masih dalam toleransi shift pada {@code workDate}.
     */
    public PunctualityResult evaluate(Shift shift, LocalDate workDate, Instant clockInAt) {
        Instant graceDeadline = shift.graceDeadlineOn(workDate);

        if (!clockInAt.isAfter(graceDeadline)) {
            return new PunctualityResult(AttendanceStatus.ON_TIME, 0);
        }

        // Terlambat: hitung durasi keterlambatan dari jam mulai shift resmi (ceiling ke menit terdekat)
        Instant shiftStart = shift.shiftStartInstantOn(workDate);
        long lateSeconds = Duration.between(shiftStart, clockInAt).getSeconds();
        int lateMinutes = (int) Math.ceil(lateSeconds / 60.0);

        return new PunctualityResult(AttendanceStatus.LATE, Math.max(1, lateMinutes));
    }
}
