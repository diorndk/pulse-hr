package com.pulsehr.payroll.api.dto;

import com.pulsehr.payroll.domain.PayrollItem;
import com.pulsehr.payroll.domain.PayrollItemStatus;

import java.math.BigDecimal;

public record PayrollItemResponse(
        Long id,
        Long payrollRunId,
        Long employeeId,
        BigDecimal baseSalary,
        int workedDays,
        int totalLateMinutes,
        BigDecimal lateDeduction,
        BigDecimal overtimePay,
        BigDecimal taxDeduction,
        BigDecimal netSalary,
        PayrollItemStatus status,
        String errorMessage
) {
    public static PayrollItemResponse from(PayrollItem item) {
        return new PayrollItemResponse(
                item.getId(),
                item.getPayrollRunId(),
                item.getEmployeeId(),
                item.getBaseSalary(),
                item.getWorkedDays(),
                item.getTotalLateMinutes(),
                item.getLateDeduction(),
                item.getOvertimePay(),
                item.getTaxDeduction(),
                item.getNetSalary(),
                item.getStatus(),
                item.getErrorMessage()
        );
    }
}
