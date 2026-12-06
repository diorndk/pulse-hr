package com.pulsehr.tenant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulsehr.attendance.domain.AttendanceRecord;
import com.pulsehr.attendance.domain.AttendanceStatus;
import com.pulsehr.attendance.domain.policy.ActiveEmployeePolicy;
import com.pulsehr.attendance.domain.policy.AttendancePolicyPipeline;
import com.pulsehr.attendance.domain.policy.ClockInContext;
import com.pulsehr.attendance.domain.policy.GeofenceValidationPolicy;
import com.pulsehr.attendance.domain.policy.IpWhitelistValidationPolicy;
import com.pulsehr.attendance.domain.policy.ShiftWindowPolicy;
import com.pulsehr.common.config.AttendanceProperties;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.domain.EmployeeStatus;
import com.pulsehr.employee.domain.Shift;
import com.pulsehr.payroll.domain.PayrollCalculator;
import com.pulsehr.payroll.domain.PayrollItem;
import com.pulsehr.payroll.domain.SafeFormulaEvaluator;
import com.pulsehr.tenant.domain.TenantPlanTier;
import com.pulsehr.tenant.domain.TenantStatus;
import com.pulsehr.tenant.feature.CustomAttributeValidator;
import com.pulsehr.tenant.feature.FeatureKey;
import com.pulsehr.tenant.feature.TenantFeatureContext;
import com.pulsehr.tenant.feature.TenantFeatureContext.FeatureConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Proves that multiple companies can activate wildly different custom attendance & payroll rules
 * on the exact same engine with ZERO code branching and ZERO interference.
 */
@DisplayName("Zero-Breaking Multi-Tenant Custom Feature Engine")
class CustomFeatureEngineTest {

    private AttendancePolicyPipeline pipeline;
    private PayrollCalculator payrollCalculator;
    private CustomAttributeValidator customAttributeValidator;
    private SafeFormulaEvaluator formulaEvaluator;
    private Shift regularShift;

    @BeforeEach
    void setUp() {
        AttendanceProperties props = new AttendanceProperties(-6.200000, 106.816666, 200.0, 120);
        pipeline = new AttendancePolicyPipeline(List.of(
                new ActiveEmployeePolicy(),
                new ShiftWindowPolicy(props),
                new GeofenceValidationPolicy(props),
                new IpWhitelistValidationPolicy()
        ));
        formulaEvaluator = new SafeFormulaEvaluator();
        payrollCalculator = new PayrollCalculator(formulaEvaluator);
        customAttributeValidator = new CustomAttributeValidator(new ObjectMapper());
        regularShift = new Shift(1L, 1L, "REG", "Regular", LocalTime.of(9, 0), LocalTime.of(18, 0), 15, "Asia/Jakarta");
    }

    @Test
    @DisplayName("Company A (Geofence ON) vs Company B (Geofence OFF + IP Whitelist ON + WFH Exemption)")
    void shouldApplyDifferentAttendancePoliciesPerTenantWithoutBreakingCore() {
        Employee empA = new Employee(1L, 1L, "E1", "Alice", "a@a.com", EmployeeStatus.ACTIVE, regularShift, new BigDecimal("10000000"), "{}");
        Employee empB = new Employee(2L, 2L, "E1", "Bob", "b@b.com", EmployeeStatus.ACTIVE, regularShift, new BigDecimal("10000000"), "{}");

        TenantFeatureContext companyA = TenantFeatureContext.defaultContext(1L);
        TenantFeatureContext companyB = new TenantFeatureContext(
                2L, "ACME", TenantPlanTier.GROWTH, TenantStatus.ACTIVE, 120, 4, null, null, null,
                Map.of(
                        FeatureKey.GEOFENCE_CHECK.name(), new FeatureConfig(false, null),
                        FeatureKey.IP_WHITELIST_CHECK.name(), new FeatureConfig(true, "{\"allowedIps\":[\"10.20.30.40\"]}"),
                        FeatureKey.WFH_EXEMPTION.name(), new FeatureConfig(true, null)
                )
        );

        Instant now = Instant.parse("2026-12-03T02:00:00Z"); // 09:00 WIB
        LocalDate workDate = LocalDate.of(2026, 12, 3);

        // Company A rejects remote coordinates (Geofence ON)
        assertThatThrownBy(() -> pipeline.validate(new ClockInContext(empA, workDate, now, -6.9000, 107.6000, false, "1.2.3.4", companyA)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                .isEqualTo(ErrorCode.OUTSIDE_GEOFENCE);

        // Company B rejects non-whitelisted office IP when not WFH
        assertThatThrownBy(() -> pipeline.validate(new ClockInContext(empB, workDate, now, -6.9000, 107.6000, false, "8.8.8.8", companyB)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                .isEqualTo(ErrorCode.IP_NOT_WHITELISTED);

        // Company B allows whitelisted IP even from far coordinates (Geofence OFF)
        assertThatCode(() -> pipeline.validate(new ClockInContext(empB, workDate, now, -6.9000, 107.6000, false, "10.20.30.40", companyB)))
                .doesNotThrowAnyException();

        // Company B allows any IP when WFH=true because WFH_EXEMPTION is enabled
        assertThatCode(() -> pipeline.validate(new ClockInContext(empB, workDate, now, -6.9000, 107.6000, true, "8.8.8.8", companyB)))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Company B custom payroll formula (workedDays * 50000) + 10% flat tax should compute accurately")
    void shouldApplyTenantCustomPayrollFormulaAndFlatTax() {
        Employee empB = new Employee(2L, 2L, "E2", "Bob", "b@b.com", EmployeeStatus.ACTIVE, regularShift, new BigDecimal("10000000.00"), "{}");
        TenantFeatureContext companyB = new TenantFeatureContext(
                2L, "ACME", TenantPlanTier.ENTERPRISE, TenantStatus.ACTIVE, 120, 4, null, null, null,
                Map.of(
                        FeatureKey.CUSTOM_PAYROLL_FORMULA.name(), new FeatureConfig(true, "{\"formula\":\"workedDays * 50000\"}"),
                        FeatureKey.PAYROLL_FLAT_TAX.name(), new FeatureConfig(true, "{\"rate\":0.10}")
                )
        );

        // 2 worked days -> meal allowance = 100,000 -> gross = 10,100,000 -> 10% flat tax = 1,010,000 -> net = 9,090,000
        List<AttendanceRecord> records = List.of(
                AttendanceRecord.clockIn(2L, 2L, LocalDate.of(2026, 12, 1), Instant.parse("2026-12-01T02:00:00Z"), -6.2, 106.8, AttendanceStatus.ON_TIME, 0, null),
                AttendanceRecord.clockIn(2L, 2L, LocalDate.of(2026, 12, 2), Instant.parse("2026-12-02T02:00:00Z"), -6.2, 106.8, AttendanceStatus.ON_TIME, 0, null)
        );

        PayrollItem item = payrollCalculator.calculate(10L, empB, records, companyB);

        assertThat(item.getOvertimePay()).isEqualByComparingTo("100000.00");
        assertThat(item.getTaxDeduction()).isEqualByComparingTo("1010000.00");
        assertThat(item.getNetSalary()).isEqualByComparingTo("9090000.00");
    }

    @Test
    @DisplayName("SafeFormulaEvaluator should block SpEL RCE injection attempts")
    void shouldBlockMaliciousSpelFormulaInjection() {
        assertThatThrownBy(() -> formulaEvaluator.evaluate(
                "T(java.lang.Runtime).getRuntime().exec('whoami')",
                Map.of("workedDays", 20)
        ))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_CUSTOM_FORMULA);
    }

    @Test
    @DisplayName("CustomAttributeValidator should enforce tenant JSON schema without DB migrations")
    void shouldValidateTenantCustomAttributes() {
        String schema = "{\"badgeNumber\":\"STRING\",\"remoteEligible\":\"BOOLEAN\"}";

        assertThatCode(() -> customAttributeValidator.validate(schema, "{\"badgeNumber\":\"ACME-1\",\"remoteEligible\":true}"))
                .doesNotThrowAnyException();

        assertThatThrownBy(() -> customAttributeValidator.validate(schema, "{\"badgeNumber\":12345}"))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_CUSTOM_ATTRIBUTE);

        assertThatThrownBy(() -> customAttributeValidator.validate(schema, "{\"unknownField\":\"abc\"}"))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_CUSTOM_ATTRIBUTE);
    }
}
