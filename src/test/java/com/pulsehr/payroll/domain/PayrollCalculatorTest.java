package com.pulsehr.payroll.domain;

import com.pulsehr.attendance.domain.AttendanceRecord;
import com.pulsehr.attendance.domain.AttendanceStatus;
import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.domain.EmployeeStatus;
import com.pulsehr.employee.domain.Shift;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pure Unit Test untuk {@link PayrollCalculator} — memverifikasi akurasi {@link BigDecimal}
 * pada pajak progresif, lembur 1.5x, dan potongan keterlambatan.
 */
@DisplayName("Day 5: PayrollCalculator BigDecimal Financial Precision")
class PayrollCalculatorTest {

    private final PayrollCalculator calculator = new PayrollCalculator();

    @ParameterizedTest(name = "gross={0} -> expectedTax={1}")
    @CsvSource({
            "0.00,        0.00",
            "4000000.00,  200000.00",   // 5% * 4jt
            "5000000.00,  250000.00",   // 5% * 5jt (tepat batas tier 1)
            "15000000.00, 1750000.00",  // (5% * 5jt = 250rb) + (15% * 10jt = 1.5jt) = 1.75jt
            "25000000.00, 3750000.00"   // 250rb + (15% * 15jt = 2.25jt) + (25% * 5jt = 1.25jt) = 3.75jt
    })
    @DisplayName("should calculate progressive tax accurately across all 3 brackets")
    void shouldCalculateProgressiveTax(String gross, String expectedTax) {
        BigDecimal tax = calculator.calculateProgressiveTax(new BigDecimal(gross));
        assertThat(tax).isEqualByComparingTo(new BigDecimal(expectedTax));
    }

    @Test
    @DisplayName("should compute overtime pay (1.5x), late deduction, tax, and net salary accurately")
    void shouldCalculateFullMonthlyPayslip() {
        Shift shift = new Shift(1L, "REG", "Regular", LocalTime.of(9, 0), LocalTime.of(18, 0), 15, "Asia/Jakarta");
        Employee emp = new Employee(1L, "EMP-1", "Budi", "budi@pulsehr.local", EmployeeStatus.ACTIVE, shift, new BigDecimal("17300000.00"));
        // Gaji 17.300.000 / 173 jam = Rp 100.000 / jam! (mudah diverifikasi manual!)

        // Hari 1: Masuk 09:00, pulang 20:00 -> durasi 660 menit (lembur 120 menit = 2 jam -> 2 * 100rb * 1.5 = 300rb)
        AttendanceRecord day1 = AttendanceRecord.clockIn(
                1L, LocalDate.of(2026, 12, 1), Instant.parse("2026-12-01T02:00:00Z"),
                -6.2, 106.8166, AttendanceStatus.ON_TIME, 0, null
        );
        day1.clockOut(Instant.parse("2026-12-01T13:00:00Z"), -6.2, 106.8166);

        // Hari 2: Telat 60 menit (potongan = 100rb), pulang tepat waktu (durasi 480 menit, tanpa lembur)
        AttendanceRecord day2 = AttendanceRecord.clockIn(
                1L, LocalDate.of(2026, 12, 2), Instant.parse("2026-12-02T03:00:00Z"),
                -6.2, 106.8166, AttendanceStatus.LATE, 60, null
        );
        day2.clockOut(Instant.parse("2026-12-02T11:00:00Z"), -6.2, 106.8166);

        PayrollItem item = calculator.calculate(99L, emp, List.of(day1, day2));

        assertThat(item.getWorkedDays()).isEqualTo(2);
        assertThat(item.getTotalLateMinutes()).isEqualTo(60);
        assertThat(item.getLateDeduction()).isEqualByComparingTo("100000.00");
        assertThat(item.getOvertimePay()).isEqualByComparingTo("300000.00");
        // Gross = 17.300.000 + 300.000 - 100.000 = 17.500.000
        // Tax = 250.000 (tier 1) + 15% * 12.500.000 (1.875.000) = 2.125.000
        assertThat(item.getTaxDeduction()).isEqualByComparingTo("2125000.00");
        // Net = 17.500.000 - 2.125.000 = 15.375.000
        assertThat(item.getNetSalary()).isEqualByComparingTo("15375000.00");
        assertThat(item.getStatus()).isEqualTo(PayrollItemStatus.CALCULATED);
    }
}
