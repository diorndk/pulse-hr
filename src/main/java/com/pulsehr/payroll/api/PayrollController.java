package com.pulsehr.payroll.api;

import com.pulsehr.payroll.api.dto.PayrollItemResponse;
import com.pulsehr.payroll.api.dto.PayrollRunResponse;
import com.pulsehr.payroll.api.dto.RunPayrollRequest;
import com.pulsehr.payroll.service.PayrollBatchEngine;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * REST Controller untuk operasi Payroll batch akhir bulan.
 */
@RestController
@RequestMapping("/api/v1/payroll")
public class PayrollController {

    private final PayrollBatchEngine payrollBatchEngine;

    public PayrollController(PayrollBatchEngine payrollBatchEngine) {
        this.payrollBatchEngine = payrollBatchEngine;
    }

    @PostMapping("/runs")
    public ResponseEntity<PayrollRunResponse> triggerMonthlyPayroll(
            @Valid @RequestBody RunPayrollRequest request
    ) {
        PayrollRunResponse response = payrollBatchEngine.runMonthlyPayroll(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @GetMapping("/runs/{runId}")
    public ResponseEntity<PayrollRunResponse> getPayrollRun(@PathVariable Long runId) {
        return ResponseEntity.ok(payrollBatchEngine.getPayrollRun(runId));
    }

    @GetMapping("/runs/{runId}/items")
    public ResponseEntity<List<PayrollItemResponse>> getPayrollItems(@PathVariable Long runId) {
        return ResponseEntity.ok(payrollBatchEngine.getPayrollItems(runId));
    }
}
