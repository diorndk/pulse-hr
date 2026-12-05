package com.pulsehr.payroll.domain;

import com.pulsehr.attendance.domain.AttendanceRecord;
import com.pulsehr.employee.domain.Employee;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

/**
 * Pure, Stateless, Thread-Safe Payroll Calculation Engine.
 *
 * <p><b>TEACHING NOTES (Concurrency + Financial Precision):</b>
 * <ol>
 *   <li><b>Lock-Free Thread Safety melalui Statelessness & Immutability:</b>
 *       Class ini TIDAK punya field mutable sama sekali! Semua variabel lokal hidup di stack
 *       masing-masing thread, dan {@link BigDecimal} bersifat immutable. Artinya 100 thread bisa
 *       memanggil {@link #calculate(Long, Employee, List)} bersamaan dengan <b>ZERO synchronization
 *       overhead & ZERO race condition</b>!</li>
 *   <li><b>Keakuratan Finansial ({@link BigDecimal} + {@link RoundingMode#HALF_UP}):</b>
 *       Semua pembagian wajib menentukan scale & {@link RoundingMode}; jika tidak, Java akan
 *       melempar {@code ArithmeticException: Non-terminating decimal expansion} (mis. 10 / 3)!</li>
 * </ol>
 */
@Component
public class PayrollCalculator {

    private static final BigDecimal WORKING_HOURS_PER_MONTH = new BigDecimal("173"); // Standar Depnaker RI
    private static final BigDecimal MINUTES_PER_HOUR = new BigDecimal("60");
    private static final BigDecimal OVERTIME_MULTIPLIER = new BigDecimal("1.5");
    private static final int STANDARD_WORKDAY_MINUTES = 540; // 9 jam (termasuk 1 jam istirahat)

    // Tier pajak progresif bulanan (disederhanakan dari PPh21 untuk kejelasan belajar)
    private static final BigDecimal TIER_1_LIMIT = new BigDecimal("5000000.00");
    private static final BigDecimal TIER_2_LIMIT = new BigDecimal("20000000.00");
    private static final BigDecimal RATE_TIER_1 = new BigDecimal("0.05");
    private static final BigDecimal RATE_TIER_2 = new BigDecimal("0.15");
    private static final BigDecimal RATE_TIER_3 = new BigDecimal("0.25");

    /**
     * Menghitung slip gaji 1 karyawan dari gaji pokok + daftar absensinya selama 1 bulan.
     */
    public PayrollItem calculate(Long payrollRunId, Employee employee, List<AttendanceRecord> records) {
        BigDecimal baseSalary = employee.getBaseMonthlySalary();
        if (baseSalary.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("Base salary cannot be negative for employee " + employee.getId());
        }

        int workedDays = records.size();
        int totalLateMinutes = 0;
        int totalOvertimeMinutes = 0;

        for (AttendanceRecord record : records) {
            totalLateMinutes += record.getLateMinutes();
            Integer duration = record.getWorkDurationMinutes();
            if (duration != null && duration > STANDARD_WORKDAY_MINUTES) {
                totalOvertimeMinutes += (duration - STANDARD_WORKDAY_MINUTES);
            }
        }

        // TEACHING NOTE (Financial Precision — "Multiply First, Divide Last!"):
        // Jangan membulatkan tarif per menit terlalu dini (`hourlyRate / 60` dengan scale 4),
        // karena 100_000 / 60 = 1666.6667 -> saat dikali 120 menit * 1.5 hasilnya meleset Rp 0.01 (300000.01)!
        // Kalikan pembilang dulu, lalu bagi sekali dengan (173 * 60) dan bulatkan HANYA di hasil akhir!
        BigDecimal totalWorkingMinutesPerMonth = WORKING_HOURS_PER_MONTH.multiply(MINUTES_PER_HOUR);

        BigDecimal lateDeduction = baseSalary
                .multiply(BigDecimal.valueOf(totalLateMinutes))
                .divide(totalWorkingMinutesPerMonth, 2, RoundingMode.HALF_UP);

        BigDecimal overtimePay = baseSalary
                .multiply(BigDecimal.valueOf(totalOvertimeMinutes))
                .multiply(OVERTIME_MULTIPLIER)
                .divide(totalWorkingMinutesPerMonth, 2, RoundingMode.HALF_UP);

        BigDecimal grossIncome = baseSalary
                .add(overtimePay)
                .subtract(lateDeduction)
                .max(BigDecimal.ZERO);

        BigDecimal taxDeduction = calculateProgressiveTax(grossIncome);
        BigDecimal netSalary = grossIncome.subtract(taxDeduction).max(BigDecimal.ZERO)
                .setScale(2, RoundingMode.HALF_UP);

        return PayrollItem.calculated(
                payrollRunId,
                employee.getId(),
                baseSalary.setScale(2, RoundingMode.HALF_UP),
                workedDays,
                totalLateMinutes,
                lateDeduction,
                overtimePay,
                taxDeduction,
                netSalary
        );
    }

    /**
     * Perhitungan pajak progresif berjenjang (tiered brackets):
     * <ul>
     *   <li>0 .. 5 jt       : 5%</li>
     *   <li>5 jt .. 20 jt   : 15%</li>
     *   <li>&gt; 20 jt      : 25%</li>
     * </ul>
     */
    public BigDecimal calculateProgressiveTax(BigDecimal grossMonthlyIncome) {
        if (grossMonthlyIncome.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }

        BigDecimal tax = BigDecimal.ZERO;

        BigDecimal tier1Taxable = grossMonthlyIncome.min(TIER_1_LIMIT);
        tax = tax.add(tier1Taxable.multiply(RATE_TIER_1));

        if (grossMonthlyIncome.compareTo(TIER_1_LIMIT) > 0) {
            BigDecimal tier2Taxable = grossMonthlyIncome.min(TIER_2_LIMIT).subtract(TIER_1_LIMIT);
            tax = tax.add(tier2Taxable.multiply(RATE_TIER_2));
        }

        if (grossMonthlyIncome.compareTo(TIER_2_LIMIT) > 0) {
            BigDecimal tier3Taxable = grossMonthlyIncome.subtract(TIER_2_LIMIT);
            tax = tax.add(tier3Taxable.multiply(RATE_TIER_3));
        }

        return tax.setScale(2, RoundingMode.HALF_UP);
    }
}
