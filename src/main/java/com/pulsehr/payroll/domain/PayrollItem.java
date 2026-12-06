package com.pulsehr.payroll.domain;

import com.pulsehr.common.model.BaseAuditableEntity;
import com.pulsehr.tenant.context.TenantContext;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.SequenceGenerator;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * Slip gaji individual (PayrollItem) hasil perhitungan 1 karyawan pada 1 {@link PayrollRun}.
 */
@Entity
@Table(name = "payroll_items")
public class PayrollItem extends BaseAuditableEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "payroll_item_seq_gen")
    @SequenceGenerator(name = "payroll_item_seq_gen", sequenceName = "payroll_item_seq", allocationSize = 50)
    private Long id;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @Column(name = "payroll_run_id", nullable = false)
    private Long payrollRunId;

    @Column(name = "employee_id", nullable = false)
    private Long employeeId;

    @Column(name = "base_salary", nullable = false, precision = 15, scale = 2)
    private BigDecimal baseSalary;

    @Column(name = "worked_days", nullable = false)
    private int workedDays;

    @Column(name = "total_late_minutes", nullable = false)
    private int totalLateMinutes;

    @Column(name = "late_deduction", nullable = false, precision = 15, scale = 2)
    private BigDecimal lateDeduction;

    @Column(name = "overtime_pay", nullable = false, precision = 15, scale = 2)
    private BigDecimal overtimePay;

    @Column(name = "tax_deduction", nullable = false, precision = 15, scale = 2)
    private BigDecimal taxDeduction;

    @Column(name = "net_salary", nullable = false, precision = 15, scale = 2)
    private BigDecimal netSalary;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private PayrollItemStatus status;

    @Column(name = "error_message", length = 500)
    private String errorMessage;

    protected PayrollItem() {
    }

    public static PayrollItem calculated(Long payrollRunId,
                                         Long employeeId,
                                         BigDecimal baseSalary,
                                         int workedDays,
                                         int totalLateMinutes,
                                         BigDecimal lateDeduction,
                                         BigDecimal overtimePay,
                                         BigDecimal taxDeduction,
                                         BigDecimal netSalary) {
        PayrollItem item = new PayrollItem();
        item.tenantId = TenantContext.currentTenantId();
        item.payrollRunId = Objects.requireNonNull(payrollRunId);
        item.employeeId = Objects.requireNonNull(employeeId);
        item.baseSalary = Objects.requireNonNull(baseSalary);
        item.workedDays = workedDays;
        item.totalLateMinutes = totalLateMinutes;
        item.lateDeduction = Objects.requireNonNull(lateDeduction);
        item.overtimePay = Objects.requireNonNull(overtimePay);
        item.taxDeduction = Objects.requireNonNull(taxDeduction);
        item.netSalary = Objects.requireNonNull(netSalary);
        item.status = PayrollItemStatus.CALCULATED;
        return item;
    }

    /**
     * Factory untuk mencatat kegagalan perhitungan 1 karyawan tanpa mematikan seluruh batch payroll
     * (Partial Failure Isolation Pattern!).
     */
    public static PayrollItem failed(Long payrollRunId,
                                     Long employeeId,
                                     BigDecimal baseSalary,
                                     String errorMessage) {
        PayrollItem item = new PayrollItem();
        item.tenantId = TenantContext.currentTenantId();
        item.payrollRunId = Objects.requireNonNull(payrollRunId);
        item.employeeId = Objects.requireNonNull(employeeId);
        item.baseSalary = baseSalary != null ? baseSalary : BigDecimal.ZERO;
        item.workedDays = 0;
        item.totalLateMinutes = 0;
        item.lateDeduction = BigDecimal.ZERO;
        item.overtimePay = BigDecimal.ZERO;
        item.taxDeduction = BigDecimal.ZERO;
        item.netSalary = BigDecimal.ZERO;
        item.status = PayrollItemStatus.FAILED;
        item.errorMessage = errorMessage != null && errorMessage.length() > 500
                ? errorMessage.substring(0, 500)
                : errorMessage;
        return item;
    }

    public Long getId() {
        return id;
    }

    public Long getTenantId() {
        return tenantId;
    }

    public Long getPayrollRunId() {
        return payrollRunId;
    }

    public Long getEmployeeId() {
        return employeeId;
    }

    public BigDecimal getBaseSalary() {
        return baseSalary;
    }

    public int getWorkedDays() {
        return workedDays;
    }

    public int getTotalLateMinutes() {
        return totalLateMinutes;
    }

    public BigDecimal getLateDeduction() {
        return lateDeduction;
    }

    public BigDecimal getOvertimePay() {
        return overtimePay;
    }

    public BigDecimal getTaxDeduction() {
        return taxDeduction;
    }

    public BigDecimal getNetSalary() {
        return netSalary;
    }

    public PayrollItemStatus getStatus() {
        return status;
    }

    public String getErrorMessage() {
        return errorMessage;
    }
}
