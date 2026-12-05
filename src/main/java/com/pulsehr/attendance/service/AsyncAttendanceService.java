package com.pulsehr.attendance.service;

import com.pulsehr.attendance.api.dto.AsyncClockInResponse;
import com.pulsehr.attendance.api.dto.ClockInRequest;
import com.pulsehr.attendance.domain.policy.AttendanceValidationPolicy;
import com.pulsehr.attendance.domain.policy.ClockInContext;
import com.pulsehr.attendance.domain.policy.PunctualityEvaluator;
import com.pulsehr.attendance.domain.policy.PunctualityEvaluator.PunctualityResult;
import com.pulsehr.attendance.messaging.AttendanceClockInEvent;
import com.pulsehr.attendance.messaging.AttendanceEventProducer;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.common.observability.CorrelationIdFilter;
import com.pulsehr.common.redis.RedisIdempotencyService;
import com.pulsehr.common.redis.RedisRateLimiter;
import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.service.EmployeeCacheService;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * High-Throughput Spike-Ready Attendance Service (Jalur V2 — Zero PostgreSQL Hit di Hot Path!).
 *
 * <p><b>TEACHING NOTE (Arsitektur Low-Latency Saat Jam 08:00 Pagi):</b>
 * Bandingkan jalur V1 ({@link AttendanceService}) vs jalur V2 ini:
 * <ul>
 *   <li><b>V1 (Sync):</b> Setiap request menembak PostgreSQL minimal 3x (SELECT employee+shift, SELECT exists,
 *       INSERT attendance). Saat 2.000 orang absen bersamaan, HikariCP pool (10 koneksi) jadi bottleneck!</li>
 *   <li><b>V2 (Async Event-Driven + Redis):</b>
 *       <ol>
 *         <li>Cek <b>Redis Rate Limiter</b> (~0.5ms) -> blokir spam/retry storm.</li>
 *         <li>Cek <b>Redis Atomic Idempotency</b> (~0.5ms) -> tolak duplikat sebelum proses berat.</li>
 *         <li>Baca Employee + Shift dari <b>Redis Cache-Aside</b> (~0.5ms) -> ZERO query PostgreSQL!</li>
 *         <li>Validasi semua {@link AttendanceValidationPolicy} + {@link PunctualityEvaluator} di CPU (~0.1ms).</li>
 *         <li>Kirim {@link AttendanceClockInEvent} ke <b>Apache Kafka</b> (~2-5ms) & balas {@code 202 Accepted}!</li>
 *       </ol>
 *       Total latency p95 turun drastis ke &lt; 15-30ms dan PostgreSQL sepenuhnya terlindungi dari spike!
 *   </li>
 * </ul>
 */
@Service
public class AsyncAttendanceService {

    private static final int RATE_LIMIT_MAX_REQUESTS = 5;
    private static final Duration RATE_LIMIT_WINDOW = Duration.ofSeconds(10);
    private static final Duration IDEMPOTENCY_TTL = Duration.ofHours(24);

    private final RedisRateLimiter rateLimiter;
    private final RedisIdempotencyService idempotencyService;
    private final EmployeeCacheService employeeCacheService;
    private final List<AttendanceValidationPolicy> validationPolicies;
    private final PunctualityEvaluator punctualityEvaluator;
    private final AttendanceEventProducer eventProducer;
    private final Clock clock;

    public AsyncAttendanceService(RedisRateLimiter rateLimiter,
                                  RedisIdempotencyService idempotencyService,
                                  EmployeeCacheService employeeCacheService,
                                  List<AttendanceValidationPolicy> validationPolicies,
                                  PunctualityEvaluator punctualityEvaluator,
                                  AttendanceEventProducer eventProducer,
                                  Clock clock) {
        this.rateLimiter = rateLimiter;
        this.idempotencyService = idempotencyService;
        this.employeeCacheService = employeeCacheService;
        this.validationPolicies = List.copyOf(validationPolicies);
        this.punctualityEvaluator = punctualityEvaluator;
        this.eventProducer = eventProducer;
        this.clock = clock;
    }

    /**
     * Memvalidasi & memasukkan clock-in ke antrean Kafka dengan latensi ultra-rendah.
     */
    public AsyncClockInResponse enqueueClockIn(ClockInRequest request, String idempotencyKey) {
        // 1. Distributed Rate Limiting per employee
        String rateLimitSubject = "attendance:clockin:emp:" + request.employeeId();
        if (!rateLimiter.isAllowed(rateLimitSubject, RATE_LIMIT_MAX_REQUESTS, RATE_LIMIT_WINDOW)) {
            throw new BusinessRuleViolationException(
                    ErrorCode.RATE_LIMIT_EXCEEDED,
                    "Too many clock-in attempts for employee " + request.employeeId() + ". Please wait a moment."
            );
        }

        // 2. Atomic Redis Idempotency Guard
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
            // 3. Read Employee + Shift dari Redis Cache-Aside (fallback ke DB lewat Circuit Breaker jika Redis down)
            Employee employee = employeeCacheService.getEmployeeWithShift(request.employeeId());

            Instant now = Instant.now(clock);
            LocalDate workDate = LocalDate.ofInstant(now, employee.getShift().getZoneId());

            // 4. Jalankan semua Strategy validation policies di memory
            ClockInContext context = new ClockInContext(
                    employee, workDate, now, request.latitude(), request.longitude()
            );
            for (AttendanceValidationPolicy policy : validationPolicies) {
                policy.validate(context);
            }

            // 5. Evaluasi ketepatan waktu
            PunctualityResult punctuality = punctualityEvaluator.evaluate(employee.getShift(), workDate, now);

            // 6. Publish event ke Kafka (keyed by employeeId untuk menjamin ordering!)
            String eventId = UUID.randomUUID().toString();
            AttendanceClockInEvent event = new AttendanceClockInEvent(
                    eventId,
                    employee.getId(),
                    workDate,
                    now,
                    request.latitude(),
                    request.longitude(),
                    punctuality.status(),
                    punctuality.lateMinutes(),
                    normalizeBlank(idempotencyKey),
                    MDC.get(CorrelationIdFilter.MDC_KEY)
            );
            eventProducer.publishClockIn(event);

            if (idempotencyKey != null && !idempotencyKey.isBlank()) {
                idempotencyService.markCompleted(idempotencyKey, eventId, IDEMPOTENCY_TTL);
            }

            return new AsyncClockInResponse(
                    eventId,
                    employee.getId(),
                    workDate,
                    now,
                    punctuality.status(),
                    punctuality.lateMinutes(),
                    "Clock-in accepted for asynchronous processing"
            );
        } catch (RuntimeException ex) {
            // Lepaskan idempotency key jika gagal validasi atau Kafka error agar client boleh memperbaiki & retry
            idempotencyService.releaseOnFailure(idempotencyKey);
            throw ex;
        }
    }

    private String normalizeBlank(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }
}
