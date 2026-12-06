package com.pulsehr.employee.service;

import com.pulsehr.common.audit.AuditLogService;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.common.exception.ResourceNotFoundException;
import com.pulsehr.common.security.SecurityPrincipalResolver;
import com.pulsehr.employee.api.dto.CreateEmployeeRequest;
import com.pulsehr.employee.api.dto.EmployeeResponse;
import com.pulsehr.employee.api.dto.EmployeeSelfResponse;
import com.pulsehr.employee.api.dto.UpdateEmployeeRequest;
import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.domain.EmployeeStatus;
import com.pulsehr.employee.domain.Shift;
import com.pulsehr.employee.repository.EmployeeRepository;
import com.pulsehr.employee.repository.ShiftRepository;
import com.pulsehr.tenant.context.TenantContext;
import com.pulsehr.tenant.feature.CustomAttributeValidator;
import com.pulsehr.tenant.feature.TenantFeatureContext;
import com.pulsehr.tenant.service.TenantConfigCacheService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Multi-tenant Employee profile lifecycle service (create, read, self-read, update, soft-delete).
 * Validates tenant-defined JSONB custom attributes, records audit trail, and evicts L1/L2 cache on mutations.
 */
@Service
public class EmployeeService {

    private final EmployeeRepository employeeRepository;
    private final ShiftRepository shiftRepository;
    private final EmployeeCacheService employeeCacheService;
    private final TenantConfigCacheService tenantConfigCacheService;
    private final CustomAttributeValidator customAttributeValidator;
    private final SecurityPrincipalResolver principalResolver;
    private final AuditLogService auditLogService;

    public EmployeeService(EmployeeRepository employeeRepository,
                           ShiftRepository shiftRepository,
                           EmployeeCacheService employeeCacheService,
                           TenantConfigCacheService tenantConfigCacheService,
                           CustomAttributeValidator customAttributeValidator) {
        this(employeeRepository, shiftRepository, employeeCacheService, tenantConfigCacheService,
                customAttributeValidator, null, null);
    }

    @Autowired
    public EmployeeService(EmployeeRepository employeeRepository,
                           ShiftRepository shiftRepository,
                           EmployeeCacheService employeeCacheService,
                           TenantConfigCacheService tenantConfigCacheService,
                           CustomAttributeValidator customAttributeValidator,
                           SecurityPrincipalResolver principalResolver,
                           AuditLogService auditLogService) {
        this.employeeRepository = employeeRepository;
        this.shiftRepository = shiftRepository;
        this.employeeCacheService = employeeCacheService;
        this.tenantConfigCacheService = tenantConfigCacheService;
        this.customAttributeValidator = customAttributeValidator;
        this.principalResolver = principalResolver;
        this.auditLogService = auditLogService;
    }

    @Transactional
    public EmployeeResponse create(CreateEmployeeRequest request) {
        Long tenantId = TenantContext.currentTenantId();
        TenantFeatureContext tenant = tenantConfigCacheService.getActiveTenant(tenantId);
        customAttributeValidator.validate(tenant.customAttributeSchemaJson(), request.customAttributesJson());

        Shift shift = shiftRepository.findByTenantIdAndId(tenantId, request.shiftId())
                .orElseThrow(() -> new ResourceNotFoundException(
                        ErrorCode.SHIFT_NOT_FOUND,
                        "Shift not found with id: " + request.shiftId()));

        Employee employee = new Employee(
                null,
                tenantId,
                request.employeeCode().trim(),
                request.fullName().trim(),
                request.email().trim().toLowerCase(),
                EmployeeStatus.ACTIVE,
                shift,
                request.baseMonthlySalary(),
                request.customAttributesJson(),
                request.idpSubject(),
                Boolean.TRUE.equals(request.wfhEligible()));

        Employee saved = employeeRepository.save(employee);
        recordAudit("EMPLOYEE_CREATED", String.valueOf(saved.getId()),
                "code=" + saved.getEmployeeCode() + " salary=" + saved.getBaseMonthlySalary());
        return EmployeeResponse.from(saved);
    }

    @Transactional(readOnly = true)
    public List<EmployeeResponse> listActive() {
        Long tenantId = TenantContext.currentTenantId();
        return employeeRepository.findAllByTenantIdAndStatusWithShift(tenantId, EmployeeStatus.ACTIVE).stream()
                .map(EmployeeResponse::from)
                .toList();
    }

    @Transactional(readOnly = true)
    public EmployeeResponse getById(Long employeeId) {
        Long tenantId = TenantContext.currentTenantId();
        return EmployeeResponse.from(findOrThrow(tenantId, employeeId));
    }

    public EmployeeSelfResponse getSelfProfile() {
        Long selfEmployeeId = principalResolver.requireCurrentEmployeeId();
        return EmployeeSelfResponse.from(employeeCacheService.getEmployeeWithShift(selfEmployeeId));
    }

    @Transactional
    public EmployeeResponse update(Long employeeId, UpdateEmployeeRequest request) {
        Long tenantId = TenantContext.currentTenantId();
        TenantFeatureContext tenant = tenantConfigCacheService.getActiveTenant(tenantId);
        customAttributeValidator.validate(tenant.customAttributeSchemaJson(), request.customAttributesJson());

        Employee employee = findOrThrow(tenantId, employeeId);
        Shift shift = shiftRepository.findByTenantIdAndId(tenantId, request.shiftId())
                .orElseThrow(() -> new ResourceNotFoundException(
                        ErrorCode.SHIFT_NOT_FOUND,
                        "Shift not found with id: " + request.shiftId()));

        String updatedIdpSubject = request.idpSubject() != null ? request.idpSubject() : employee.getIdpSubject();
        boolean updatedWfh = request.wfhEligible() != null ? request.wfhEligible() : employee.isWfhEligible();

        employee.updateProfile(
                request.fullName().trim(),
                request.email().trim().toLowerCase(),
                shift,
                request.baseMonthlySalary(),
                request.customAttributesJson(),
                updatedIdpSubject,
                updatedWfh);

        Employee saved = employeeRepository.save(employee);
        employeeCacheService.evict(employeeId);
        recordAudit("EMPLOYEE_UPDATED", String.valueOf(employeeId),
                "salary=" + saved.getBaseMonthlySalary() + " wfh=" + saved.isWfhEligible());
        return EmployeeResponse.from(saved);
    }

    @Transactional
    public EmployeeResponse deactivate(Long employeeId) {
        Long tenantId = TenantContext.currentTenantId();
        Employee employee = findOrThrow(tenantId, employeeId);
        employee.deactivate();
        Employee saved = employeeRepository.save(employee);
        employeeCacheService.evict(employeeId);
        recordAudit("EMPLOYEE_DEACTIVATED", String.valueOf(employeeId), "status=TERMINATED");
        return EmployeeResponse.from(saved);
    }

    private Employee findOrThrow(Long tenantId, Long employeeId) {
        return employeeRepository.findByTenantIdAndIdWithShift(tenantId, employeeId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        ErrorCode.EMPLOYEE_NOT_FOUND,
                        "Employee not found with id: " + employeeId));
    }

    private void recordAudit(String action, String targetId, String detail) {
        if (auditLogService != null) {
            auditLogService.record(action, "EMPLOYEE", targetId, detail, null);
        }
    }
}
