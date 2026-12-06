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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;

/**
 * REST Controller for monthly Payroll batch execution &amp; paginated slip retrieval.
 *
 * <p>Defaults to asynchronous execution ({@code 202 Accepted} + {@code Location} header) so large
 * enterprise runs never hit HTTP reverse-proxy timeouts, while supporting {@code ?async=false} for
 * small synchronous runs.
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
            @Valid @RequestBody RunPayrollRequest request,
            @RequestParam(defaultValue = "true") boolean async
    ) {
        if (async) {
            PayrollRunResponse response = payrollBatchEngine.triggerMonthlyPayrollAsync(request);
            return ResponseEntity.accepted()
                    .location(URI.create("/api/v1/payroll/runs/" + response.id()))
                    .body(response);
        }
        PayrollRunResponse response = payrollBatchEngine.runMonthlyPayroll(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @GetMapping("/runs/{runId}")
    public ResponseEntity<PayrollRunResponse> getPayrollRun(@PathVariable Long runId) {
        return ResponseEntity.ok(payrollBatchEngine.getPayrollRun(runId));
    }

    @GetMapping("/runs/{runId}/items")
    public ResponseEntity<List<PayrollItemResponse>> getPayrollItems(
            @PathVariable Long runId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "200") int size
    ) {
        return ResponseEntity.ok(payrollBatchEngine.getPayrollItems(runId, page, size));
    }
}
