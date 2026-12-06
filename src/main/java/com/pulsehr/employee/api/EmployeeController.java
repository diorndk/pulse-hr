package com.pulsehr.employee.api;

import com.pulsehr.employee.api.dto.CreateEmployeeRequest;
import com.pulsehr.employee.api.dto.EmployeeResponse;
import com.pulsehr.employee.api.dto.EmployeeSelfResponse;
import com.pulsehr.employee.api.dto.UpdateEmployeeRequest;
import com.pulsehr.employee.service.EmployeeService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Multi-tenant Employee profile API with role-separated DTOs:
 * {@code /me} serves redacted {@link EmployeeSelfResponse} for employees, while
 * administrative endpoints are restricted to {@code HR_ADMIN} / {@code TENANT_ADMIN}.
 */
@RestController
@RequestMapping("/api/v1/employees")
public class EmployeeController {

    private final EmployeeService employeeService;

    public EmployeeController(EmployeeService employeeService) {
        this.employeeService = employeeService;
    }

    @GetMapping("/me")
    public ResponseEntity<EmployeeSelfResponse> getSelfProfile() {
        return ResponseEntity.ok(employeeService.getSelfProfile());
    }

    @PostMapping
    public ResponseEntity<EmployeeResponse> create(@Valid @RequestBody CreateEmployeeRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(employeeService.create(request));
    }

    @GetMapping
    public ResponseEntity<List<EmployeeResponse>> listActive() {
        return ResponseEntity.ok(employeeService.listActive());
    }

    @GetMapping("/{employeeId}")
    public ResponseEntity<EmployeeResponse> getById(@PathVariable Long employeeId) {
        return ResponseEntity.ok(employeeService.getById(employeeId));
    }

    @PutMapping("/{employeeId}")
    public ResponseEntity<EmployeeResponse> update(
            @PathVariable Long employeeId,
            @Valid @RequestBody UpdateEmployeeRequest request) {
        return ResponseEntity.ok(employeeService.update(employeeId, request));
    }

    @DeleteMapping("/{employeeId}")
    public ResponseEntity<EmployeeResponse> deactivate(@PathVariable Long employeeId) {
        return ResponseEntity.ok(employeeService.deactivate(employeeId));
    }
}
