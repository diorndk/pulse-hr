package com.pulsehr.attendance.service;

import com.pulsehr.attendance.api.dto.AttendanceResponse;
import com.pulsehr.attendance.api.dto.ClockInRequest;
import com.pulsehr.attendance.api.dto.ClockOutRequest;
import com.pulsehr.attendance.domain.AttendanceRecord;
import com.pulsehr.attendance.domain.policy.AttendancePolicyPipeline;
import com.pulsehr.attendance.domain.policy.ClockInContext;
import com.pulsehr.attendance.domain.policy.PunctualityEvaluator;
import com.pulsehr.attendance.domain.policy.PunctualityEvaluator.PunctualityResult;
import com.pulsehr.attendance.repository.AttendanceRepository;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.common.exception.ResourceNotFoundException;
import com.pulsehr.common.security.SecurityPrincipalResolver;
import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.repository.EmployeeRepository;
import com.pulsehr.tenant.context.TenantContext;
import com.pulsehr.tenant.feature.TenantFeatureContext;
import com.pulsehr.tenant.service.TenantConfigCacheService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * Synchronous multi-tenant Attendance use-case orchestrator (V1 strong-consistency path).
 */
@Service
public class AttendanceService {

    private static final Logger log = LoggerFactory.getLogger(AttendanceService.class);

    private final EmployeeRepository employeeRepository;
    private final AttendanceRepository attendanceRepository;
    private final AttendancePolicyPipeline policyPipeline;
    private final PunctualityEvaluator punctualityEvaluator;
    private final TenantConfigCacheService tenantConfigCacheService;
    private final SecurityPrincipalResolver principalResolver;
    private final Clock clock;

    public AttendanceService(EmployeeRepository employeeRepository,
                             AttendanceRepository attendanceRepository,
                             AttendancePolicyPipeline policyPipeline,
                             PunctualityEvaluator punctualityEvaluator,
                             TenantConfigCacheService tenantConfigCacheService,
                             Clock clock) {
        this(employeeRepository, attendanceRepository, policyPipeline, punctualityEvaluator,
                tenantConfigCacheService, null, clock);
    }

    @Autowired
    public AttendanceService(EmployeeRepository employeeRepository,
                             AttendanceRepository attendanceRepository,
                             AttendancePolicyPipeline policyPipeline,
                             PunctualityEvaluator punctualityEvaluator,
                             TenantConfigCacheService tenantConfigCacheService,
                             SecurityPrincipalResolver principalResolver,
                             Clock clock) {
        this.employeeRepository = employeeRepository;
        this.attendanceRepository = attendanceRepository;
        this.policyPipeline = policyPipeline;
        this.punctualityEvaluator = punctualityEvaluator;
        this.tenantConfigCacheService = tenantConfigCacheService;
        this.principalResolver = principalResolver;
        this.clock = clock;
    }

    @Transactional
    public AttendanceResponse clockIn(ClockInRequest request, String idempotencyKey) {
        return clockIn(request, idempotencyKey, null);
    }

    @Transactional
    public AttendanceResponse clockIn(ClockInRequest request, String idempotencyKey, String resolvedClientIp) {
        Long tenantId = TenantContext.currentTenantId();
        Long targetEmployeeId = authorizeEmployeeAccess(request.employeeId());

        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            Optional<AttendanceRecord> existingByKey =
                    attendanceRepository.findByTenantIdAndIdempotencyKey(tenantId, idempotencyKey.trim());
            if (existingByKey.isPresent()) {
                AttendanceRecord existing = existingByKey.get();
                if (!existing.getEmployeeId().equals(targetEmployeeId)) {
                    throw new BusinessRuleViolationException(
                            ErrorCode.IDEMPOTENCY_CONFLICT,
                            "Idempotency-Key has already been used for a different attendance operation"
                    );
                }
                log.info("Idempotent replay hit for tenantId={} key={} employeeId={}",
                        tenantId, idempotencyKey, targetEmployeeId);
                return AttendanceResponse.from(existing);
            }
        }

        Employee employee = employeeRepository.findByTenantIdAndIdWithShift(tenantId, targetEmployeeId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        ErrorCode.EMPLOYEE_NOT_FOUND,
                        "Employee not found with id: " + targetEmployeeId
                ));

        TenantFeatureContext tenantFeatures = tenantConfigCacheService.getActiveTenant(tenantId);

        Instant now = Instant.now(clock);
        LocalDate workDate = LocalDate.ofInstant(now, employee.getShift().getZoneId());

        ClockInContext context = new ClockInContext(
                employee,
                workDate,
                now,
                request.latitude(),
                request.longitude(),
                employee.isWfhAuthorized(),
                resolvedClientIp,
                tenantFeatures
        );
        policyPipeline.validate(context);

        if (attendanceRepository.existsByTenantIdAndEmployeeIdAndWorkDate(tenantId, employee.getId(), workDate)) {
            throw new BusinessRuleViolationException(
                    ErrorCode.ALREADY_CLOCKED_IN,
                    "Employee " + employee.getEmployeeCode() + " has already clocked in on " + workDate
            );
        }

        PunctualityResult punctuality = punctualityEvaluator.evaluate(employee.getShift(), workDate, now);

        AttendanceRecord record = AttendanceRecord.clockIn(
                tenantId,
                employee.getId(),
                workDate,
                now,
                request.latitude(),
                request.longitude(),
                punctuality.status(),
                punctuality.lateMinutes(),
                normalizeBlank(idempotencyKey)
        );

        AttendanceRecord saved = attendanceRepository.save(record);
        log.info("Clock-in recorded: tenantId={} employeeId={} workDate={} status={} lateMinutes={}",
                tenantId, employee.getId(), workDate, saved.getStatus(), saved.getLateMinutes());
        return AttendanceResponse.from(saved);
    }

    @Transactional
    public AttendanceResponse breakOut(ClockOutRequest request) {
        Long tenantId = TenantContext.currentTenantId();
        Long targetEmployeeId = authorizeEmployeeAccess(request.employeeId());
        AttendanceRecord record = loadTodayRecordForUpdate(tenantId, targetEmployeeId);
        record.breakOut(Instant.now(clock));
        AttendanceRecord saved = attendanceRepository.save(record);
        log.info("Break-out recorded: tenantId={} employeeId={} workDate={}",
                tenantId, targetEmployeeId, saved.getWorkDate());
        return AttendanceResponse.from(saved);
    }

    @Transactional
    public AttendanceResponse breakIn(ClockOutRequest request) {
        Long tenantId = TenantContext.currentTenantId();
        Long targetEmployeeId = authorizeEmployeeAccess(request.employeeId());
        AttendanceRecord record = loadTodayRecordForUpdate(tenantId, targetEmployeeId);
        record.breakIn(Instant.now(clock));
        AttendanceRecord saved = attendanceRepository.save(record);
        log.info("Break-in recorded: tenantId={} employeeId={} workDate={} breakDurationMinutes={}",
                tenantId, targetEmployeeId, saved.getWorkDate(), saved.getBreakDurationMinutes());
        return AttendanceResponse.from(saved);
    }

    @Transactional
    public AttendanceResponse clockOut(ClockOutRequest request) {
        Long tenantId = TenantContext.currentTenantId();
        Long targetEmployeeId = authorizeEmployeeAccess(request.employeeId());
        AttendanceRecord record = loadTodayRecordForUpdate(tenantId, targetEmployeeId);

        record.clockOut(Instant.now(clock), request.latitude(), request.longitude());

        AttendanceRecord saved = attendanceRepository.save(record);
        log.info("Clock-out recorded: tenantId={} employeeId={} workDate={} workDurationMinutes={}",
                tenantId, targetEmployeeId, saved.getWorkDate(), saved.getWorkDurationMinutes());
        return AttendanceResponse.from(saved);
    }

    @Transactional(readOnly = true)
    public List<AttendanceResponse> getHistory(Long employeeId, LocalDate startDate, LocalDate endDate) {
        Long tenantId = TenantContext.currentTenantId();
        Long targetEmployeeId = authorizeEmployeeAccess(employeeId);
        return attendanceRepository
                .findAllByTenantIdAndEmployeeIdAndWorkDateBetweenOrderByWorkDateAsc(tenantId, targetEmployeeId, startDate, endDate)
                .stream()
                .map(AttendanceResponse::from)
                .toList();
    }

    private Long authorizeEmployeeAccess(Long requestedEmployeeId) {
        if (principalResolver != null) {
            return principalResolver.resolveAuthorizedEmployeeId(requestedEmployeeId);
        }
        if (requestedEmployeeId == null) {
            throw new BusinessRuleViolationException(ErrorCode.VALIDATION_ERROR, "employeeId is required");
        }
        return requestedEmployeeId;
    }

    private AttendanceRecord loadTodayRecordForUpdate(Long tenantId, Long employeeId) {
        Employee employee = employeeRepository.findByTenantIdAndIdWithShift(tenantId, employeeId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        ErrorCode.EMPLOYEE_NOT_FOUND,
                        "Employee not found with id: " + employeeId
                ));

        Instant now = Instant.now(clock);
        LocalDate workDate = LocalDate.ofInstant(now, employee.getShift().getZoneId());

        return attendanceRepository
                .findByTenantIdAndEmployeeIdAndWorkDateForUpdate(tenantId, employee.getId(), workDate)
                .orElseThrow(() -> new ResourceNotFoundException(
                        ErrorCode.ATTENDANCE_NOT_FOUND,
                        "No clock-in record found for employee " + employee.getEmployeeCode() + " on " + workDate
                ));
    }

    private String normalizeBlank(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }
}
