package com.pulsehr.attendance.service;

import com.pulsehr.attendance.api.dto.AsyncClockInResponse;
import com.pulsehr.attendance.api.dto.AttendanceEventStatusResponse;
import com.pulsehr.attendance.api.dto.ClockInRequest;
import com.pulsehr.attendance.domain.AttendanceStatus;
import com.pulsehr.attendance.domain.PunchType;
import com.pulsehr.attendance.domain.policy.AttendancePolicyPipeline;
import com.pulsehr.attendance.domain.policy.ClockInContext;
import com.pulsehr.attendance.domain.policy.PunctualityEvaluator;
import com.pulsehr.attendance.domain.policy.PunctualityEvaluator.PunctualityResult;
import com.pulsehr.attendance.messaging.AttendanceClockInEvent;
import com.pulsehr.attendance.messaging.AttendanceEventProducer;
import com.pulsehr.attendance.messaging.ProcessedEvent;
import com.pulsehr.attendance.messaging.ProcessedEventRepository;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.common.exception.ResourceNotFoundException;
import com.pulsehr.common.observability.CorrelationIdFilter;
import com.pulsehr.common.redis.RedisIdempotencyService;
import com.pulsehr.common.redis.RedisIdempotencyService.PendingEventMeta;
import com.pulsehr.common.redis.RedisRateLimiter;
import com.pulsehr.common.redis.RedisRateLimiter.DualBucketDecision;
import com.pulsehr.common.security.SecurityPrincipalResolver;
import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.service.EmployeeCacheService;
import com.pulsehr.tenant.context.TenantContext;
import com.pulsehr.tenant.feature.TenantFeatureContext;
import com.pulsehr.tenant.service.TenantConfigCacheService;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

/**
 * High-Throughput Spike-Ready Multi-Tenant Attendance Service (V2 — Zero PostgreSQL Hit in Hot Path).
 *
 * <p>Hardened with JWT anti-IDOR ownership checks, server-resolved client IP &amp; WFH flags,
 * single-RTT dual-bucket rate limiting with Circuit Breaker protection, and observable per-event
 * outcome status ({@code GET /api/v2/attendance/events/{eventId}}).
 */
@Service
public class AsyncAttendanceService {

    private static final int EMPLOYEE_RATE_LIMIT_MAX_REQUESTS = 5;
    private static final Duration EMPLOYEE_RATE_LIMIT_WINDOW = Duration.ofSeconds(10);
    private static final Duration TENANT_RATE_LIMIT_WINDOW = Duration.ofMinutes(1);
    private static final Duration IDEMPOTENCY_TTL = Duration.ofHours(24);

    private final RedisRateLimiter rateLimiter;
    private final RedisIdempotencyService idempotencyService;
    private final EmployeeCacheService employeeCacheService;
    private final TenantConfigCacheService tenantConfigCacheService;
    private final AttendancePolicyPipeline policyPipeline;
    private final PunctualityEvaluator punctualityEvaluator;
    private final AttendanceEventProducer eventProducer;
    private final ProcessedEventRepository processedEventRepository;
    private final SecurityPrincipalResolver principalResolver;
    private final Clock clock;

    public AsyncAttendanceService(RedisRateLimiter rateLimiter,
                                  RedisIdempotencyService idempotencyService,
                                  EmployeeCacheService employeeCacheService,
                                  TenantConfigCacheService tenantConfigCacheService,
                                  AttendancePolicyPipeline policyPipeline,
                                  PunctualityEvaluator punctualityEvaluator,
                                  AttendanceEventProducer eventProducer,
                                  Clock clock) {
        this(rateLimiter, idempotencyService, employeeCacheService, tenantConfigCacheService,
                policyPipeline, punctualityEvaluator, eventProducer, null, null, clock);
    }

    @Autowired
    public AsyncAttendanceService(RedisRateLimiter rateLimiter,
                                  RedisIdempotencyService idempotencyService,
                                  EmployeeCacheService employeeCacheService,
                                  TenantConfigCacheService tenantConfigCacheService,
                                  AttendancePolicyPipeline policyPipeline,
                                  PunctualityEvaluator punctualityEvaluator,
                                  AttendanceEventProducer eventProducer,
                                  ProcessedEventRepository processedEventRepository,
                                  SecurityPrincipalResolver principalResolver,
                                  Clock clock) {
        this.rateLimiter = rateLimiter;
        this.idempotencyService = idempotencyService;
        this.employeeCacheService = employeeCacheService;
        this.tenantConfigCacheService = tenantConfigCacheService;
        this.policyPipeline = policyPipeline;
        this.punctualityEvaluator = punctualityEvaluator;
        this.eventProducer = eventProducer;
        this.processedEventRepository = processedEventRepository;
        this.principalResolver = principalResolver;
        this.clock = clock;
    }

    public AsyncClockInResponse enqueueClockIn(ClockInRequest request, String idempotencyKey) {
        return enqueuePunch(PunchType.CLOCK_IN, request, idempotencyKey, null);
    }

    public AsyncClockInResponse enqueuePunch(PunchType punchType, ClockInRequest request, String idempotencyKey) {
        return enqueuePunch(punchType, request, idempotencyKey, null);
    }

    public AsyncClockInResponse enqueuePunch(PunchType punchType,
                                             ClockInRequest request,
                                             String idempotencyKey,
                                             String resolvedClientIp) {
        Long tenantId = TenantContext.currentTenantId();
        Long targetEmployeeId = authorizeEmployeeAccess(request.employeeId());
        TenantFeatureContext tenantFeatures = tenantConfigCacheService.getActiveTenant(tenantId);

        // 1. Single-RTT Dual Token Bucket (Tenant noisy-neighbor guard + Employee burst guard)
        String employeeSubject = "attendance:punch:emp:" + targetEmployeeId;
        DualBucketDecision decision = rateLimiter.evaluateDualBucket(
                "tenant:clockin", tenantFeatures.rateLimitPerMinute(), TENANT_RATE_LIMIT_WINDOW,
                employeeSubject, EMPLOYEE_RATE_LIMIT_MAX_REQUESTS, EMPLOYEE_RATE_LIMIT_WINDOW
        );
        if (decision == DualBucketDecision.TENANT_LIMITED) {
            throw new BusinessRuleViolationException(
                    ErrorCode.RATE_LIMIT_EXCEEDED,
                    "Tenant rate limit exceeded for tenant " + tenantFeatures.tenantCode()
            );
        }
        if (decision == DualBucketDecision.SUBJECT_LIMITED) {
            throw new BusinessRuleViolationException(
                    ErrorCode.RATE_LIMIT_EXCEEDED,
                    "Too many attendance attempts for employee " + targetEmployeeId + ". Please wait a moment."
            );
        }

        // 2. Atomic tenant-scoped Redis Idempotency Guard
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            boolean acquired = idempotencyService.tryAcquire(idempotencyKey, IDEMPOTENCY_TTL);
            if (!acquired) {
                throw new BusinessRuleViolationException(
                        ErrorCode.IDEMPOTENCY_CONFLICT,
                        "Request with Idempotency-Key '" + idempotencyKey + "' is already accepted or in progress."
                );
            }
        }

        try {
            // 3. L1 + L2 Cache-Aside lookup (zero PostgreSQL hit)
            Employee employee = employeeCacheService.getEmployeeWithShift(targetEmployeeId);
            if (!employee.isEligibleForAttendance()) {
                throw new BusinessRuleViolationException(
                        ErrorCode.EMPLOYEE_NOT_ACTIVE,
                        "Employee " + employee.getEmployeeCode() + " is not active (current status: " + employee.getStatus() + ")"
                );
            }

            Instant now = Instant.now(clock);
            LocalDate workDate = LocalDate.ofInstant(now, employee.getShift().getZoneId());

            // 4. Dynamic tenant policy pipeline using server-trusted WFH & client IP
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
            if (punchType == PunchType.CLOCK_IN) {
                policyPipeline.validate(context);
            }

            // 5. Evaluate punctuality for CLOCK_IN
            AttendanceStatus evaluatedStatus = punchType == PunchType.BREAK_OUT
                    ? AttendanceStatus.ON_BREAK
                    : AttendanceStatus.COMPLETED;
            int lateMinutes = 0;
            if (punchType == PunchType.CLOCK_IN) {
                PunctualityResult punctuality = punctualityEvaluator.evaluate(employee.getShift(), workDate, now);
                evaluatedStatus = punctuality.status();
                lateMinutes = punctuality.lateMinutes();
            }

            // 6. Publish event to Kafka (partitioned by tenantId:employeeId for strict FIFO ordering!)
            String eventId = UUID.randomUUID().toString();
            AttendanceClockInEvent event = new AttendanceClockInEvent(
                    eventId,
                    tenantId,
                    employee.getId(),
                    punchType,
                    workDate,
                    now,
                    request.latitude(),
                    request.longitude(),
                    evaluatedStatus,
                    lateMinutes,
                    normalizeBlank(idempotencyKey),
                    MDC.get(CorrelationIdFilter.MDC_KEY)
            );
            eventProducer.publishClockIn(event);

            idempotencyService.recordPendingEvent(eventId, employee.getId(), punchType, IDEMPOTENCY_TTL);
            if (idempotencyKey != null && !idempotencyKey.isBlank()) {
                idempotencyService.markCompleted(idempotencyKey, eventId, IDEMPOTENCY_TTL);
            }

            return new AsyncClockInResponse(
                    eventId,
                    employee.getId(),
                    workDate,
                    now,
                    evaluatedStatus,
                    lateMinutes,
                    punchType + " accepted for asynchronous processing"
            );
        } catch (RuntimeException ex) {
            idempotencyService.releaseOnFailure(idempotencyKey);
            throw ex;
        }
    }

    @Transactional(readOnly = true)
    public AttendanceEventStatusResponse getEventStatus(String eventId) {
        Long tenantId = TenantContext.currentTenantId();
        if (processedEventRepository != null) {
            Optional<ProcessedEvent> processed = processedEventRepository.findByTenantIdAndEventId(tenantId, eventId);
            if (processed.isPresent()) {
                ProcessedEvent pe = processed.get();
                if (pe.getEmployeeId() != null) {
                    authorizeEmployeeAccess(pe.getEmployeeId());
                }
                return new AttendanceEventStatusResponse(
                        pe.getEventId(),
                        pe.getEmployeeId(),
                        pe.getPunchType(),
                        pe.getOutcome().name(),
                        pe.getReason(),
                        pe.getProcessedAt()
                );
            }
        }

        Optional<PendingEventMeta> pending = idempotencyService.getPendingEvent(eventId);
        if (pending.isPresent()) {
            PendingEventMeta meta = pending.get();
            authorizeEmployeeAccess(meta.employeeId());
            return new AttendanceEventStatusResponse(
                    eventId,
                    meta.employeeId(),
                    meta.punchType(),
                    "PENDING",
                    null,
                    null
            );
        }

        throw new ResourceNotFoundException(
                ErrorCode.ATTENDANCE_NOT_FOUND,
                "Attendance event not found with id: " + eventId
        );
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

    private String normalizeBlank(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }
}
