package com.pulsehr.payroll.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulsehr.attendance.domain.AttendanceRecord;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.employee.domain.Employee;
import com.pulsehr.tenant.feature.FeatureKey;
import com.pulsehr.tenant.feature.TenantFeatureContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Pure, stateless, thread-safe Payroll Calculation Engine with tenant-pluggable
 * custom formula allowances and tax strategies.
 */
@Component
public class PayrollCalculator {

    private static final BigDecimal WORKING_HOURS_PER_MONTH = new BigDecimal("173");
    private static final BigDecimal MINUTES_PER_HOUR = new BigDecimal("60");
    private static final BigDecimal OVERTIME_MULTIPLIER = new BigDecimal("1.5");
    private static final int STANDARD_WORKDAY_MINUTES = 540;

    private static final BigDecimal TIER_1_LIMIT = new BigDecimal("5000000.00");
    private static final BigDecimal TIER_2_LIMIT = new BigDecimal("20000000.00");
    private static final BigDecimal RATE_TIER_1 = new BigDecimal("0.05");
    private static final BigDecimal RATE_TIER_2 = new BigDecimal("0.15");
    private static final BigDecimal RATE_TIER_3 = new BigDecimal("0.25");

    private static final Logger log = LoggerFactory.getLogger(PayrollCalculator.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final SafeFormulaEvaluator formulaEvaluator;

    public PayrollCalculator() {
        this(new SafeFormulaEvaluator());
    }

    @Autowired
    public PayrollCalculator(SafeFormulaEvaluator formulaEvaluator) {
        this.formulaEvaluator = formulaEvaluator;
    }

    public PayrollItem calculate(Long payrollRunId, Employee employee, List<AttendanceRecord> records) {
        return calculate(payrollRunId, employee, records, TenantFeatureContext.defaultContext(employee.getTenantId()));
    }

    public PayrollItem calculate(Long payrollRunId,
                                 Employee employee,
                                 List<AttendanceRecord> records,
                                 TenantFeatureContext tenantFeatures) {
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

        BigDecimal totalWorkingMinutesPerMonth = WORKING_HOURS_PER_MONTH.multiply(MINUTES_PER_HOUR);

        BigDecimal lateDeduction = baseSalary
                .multiply(BigDecimal.valueOf(totalLateMinutes))
                .divide(totalWorkingMinutesPerMonth, 2, RoundingMode.HALF_UP);

        BigDecimal overtimePay = baseSalary
                .multiply(BigDecimal.valueOf(totalOvertimeMinutes))
                .multiply(OVERTIME_MULTIPLIER)
                .divide(totalWorkingMinutesPerMonth, 2, RoundingMode.HALF_UP);

        BigDecimal customAllowance = evaluateTenantCustomAllowance(
                tenantFeatures, baseSalary, workedDays, totalLateMinutes, overtimePay
        );

        BigDecimal grossIncome = baseSalary
                .add(overtimePay)
                .add(customAllowance)
                .subtract(lateDeduction)
                .max(BigDecimal.ZERO);

        BigDecimal taxDeduction = calculateTenantTax(grossIncome, tenantFeatures);
        BigDecimal netSalary = grossIncome.subtract(taxDeduction).max(BigDecimal.ZERO)
                .setScale(2, RoundingMode.HALF_UP);

        return PayrollItem.calculated(
                payrollRunId,
                employee.getId(),
                baseSalary.setScale(2, RoundingMode.HALF_UP),
                workedDays,
                totalLateMinutes,
                lateDeduction,
                overtimePay.add(customAllowance).setScale(2, RoundingMode.HALF_UP),
                taxDeduction,
                netSalary
        );
    }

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

    private BigDecimal evaluateTenantCustomAllowance(TenantFeatureContext tenantFeatures,
                                                     BigDecimal baseSalary,
                                                     int workedDays,
                                                     int totalLateMinutes,
                                                     BigDecimal overtimePay) {
        if (tenantFeatures == null || !tenantFeatures.isFeatureEnabled(FeatureKey.CUSTOM_PAYROLL_FORMULA, false)) {
            return BigDecimal.ZERO;
        }
        Optional<String> configJson = tenantFeatures.getFeatureConfigJson(FeatureKey.CUSTOM_PAYROLL_FORMULA);
        if (configJson.isEmpty()) {
            return BigDecimal.ZERO;
        }
        try {
            String formula = OBJECT_MAPPER.readTree(configJson.get()).path("formula").asText("");
            if (formula.isBlank()) {
                return BigDecimal.ZERO;
            }
            return formulaEvaluator.evaluate(formula, Map.of(
                    "baseSalary", baseSalary.doubleValue(),
                    "workedDays", workedDays,
                    "totalLateMinutes", totalLateMinutes,
                    "overtimePay", overtimePay.doubleValue()
            )).max(BigDecimal.ZERO);
        } catch (BusinessRuleViolationException ex) {
            throw ex;
        } catch (Exception ex) {
            log.warn("Invalid CUSTOM_PAYROLL_FORMULA JSON config for tenantId={}: {}",
                    tenantFeatures.tenantId(), ex.getMessage());
            return BigDecimal.ZERO;
        }
    }

    private BigDecimal calculateTenantTax(BigDecimal grossIncome, TenantFeatureContext tenantFeatures) {
        if (tenantFeatures != null && tenantFeatures.isFeatureEnabled(FeatureKey.PAYROLL_FLAT_TAX, false)) {
            Optional<String> configJson = tenantFeatures.getFeatureConfigJson(FeatureKey.PAYROLL_FLAT_TAX);
            if (configJson.isPresent()) {
                try {
                    JsonNode node = OBJECT_MAPPER.readTree(configJson.get());
                    double flatRate = node.path("rate").asDouble(0.10);
                    return grossIncome.multiply(BigDecimal.valueOf(flatRate))
                            .setScale(2, RoundingMode.HALF_UP);
                } catch (Exception ex) {
                    log.warn("Invalid PAYROLL_FLAT_TAX JSON config for tenantId={}; using progressive tax: {}",
                            tenantFeatures.tenantId(), ex.getMessage());
                }
            }
        }
        return calculateProgressiveTax(grossIncome);
    }
}
