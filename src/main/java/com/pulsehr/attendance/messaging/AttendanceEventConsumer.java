package com.pulsehr.attendance.messaging;

import com.pulsehr.attendance.domain.AttendanceRecord;
import com.pulsehr.attendance.domain.PunchType;
import com.pulsehr.attendance.repository.AttendanceRepository;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.tenant.context.TenantContext;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

/**
 * Idempotent, observable Kafka consumer for all 4 daily attendance punch types.
 *
 * <p>Correctness guarantees:
 * <ul>
 *   <li>Records terminal outcome ({@code PERSISTED}, {@code DUPLICATE}, or {@code REJECTED} with reason)
 *       in {@code processed_events} so clients and reconciliation jobs never suffer silent drops.</li>
 *   <li>Distinguishes genuine unique-constraint race conditions ({@code SQLState 23505}) from schema/FK/DB
 *       errors, rethrowing unexpected exceptions to {@code DefaultErrorHandler} for exponential backoff + DLT!</li>
 * </ul>
 */
@Component
public class AttendanceEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(AttendanceEventConsumer.class);
    public static final String CONSUMER_GROUP = "pulsehr-attendance-consumer";
    private static final String SQLSTATE_UNIQUE_VIOLATION = "23505";

    private final AttendanceRepository attendanceRepository;
    private final ProcessedEventRepository processedEventRepository;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final Counter consumedCounter;
    private final Counter duplicateSkippedCounter;
    private final Counter rejectedCounter;
    private final Counter dltReceivedCounter;

    public AttendanceEventConsumer(AttendanceRepository attendanceRepository,
                                   ProcessedEventRepository processedEventRepository,
                                   TransactionTemplate transactionTemplate,
                                   Clock clock,
                                   MeterRegistry meterRegistry) {
        this.attendanceRepository = attendanceRepository;
        this.processedEventRepository = processedEventRepository;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
        this.consumedCounter = Counter.builder("pulsehr.attendance.kafka.consumed")
                .description("Total attendance events persisted by Kafka consumer")
                .register(meterRegistry);
        this.duplicateSkippedCounter = Counter.builder("pulsehr.attendance.kafka.duplicates_skipped")
                .description("Total duplicate Kafka events safely skipped by idempotent consumer")
                .register(meterRegistry);
        this.rejectedCounter = Counter.builder("pulsehr.attendance.kafka.rejected")
                .description("Total async attendance events rejected due to invalid business state")
                .register(meterRegistry);
        this.dltReceivedCounter = Counter.builder("pulsehr.attendance.kafka.dlt_received")
                .description("Total attendance messages routed to Dead Letter Topic")
                .register(meterRegistry);
    }

    @KafkaListener(
            topics = "${pulsehr.kafka.attendance-clock-in-topic:attendance.clock-in.v1}",
            groupId = CONSUMER_GROUP,
            autoStartup = "${pulsehr.kafka.enabled:true}"
    )
    public void handleClockInEvent(AttendanceClockInEvent event) {
        if (event.correlationId() != null) {
            MDC.put("correlationId", event.correlationId());
        }
        Long tenantId = event.tenantId() != null ? event.tenantId() : TenantContext.DEFAULT_TENANT_ID;
        try (TenantContext.TenantScope ignored = TenantContext.open(tenantId)) {
            try {
                transactionTemplate.executeWithoutResult(status -> persistEventInTransaction(tenantId, event));
            } catch (DataIntegrityViolationException integrityEx) {
                if (!isUniqueConstraintViolation(integrityEx)) {
                    log.error("Non-duplicate DB integrity error for eventId={} tenantId={} employeeId={}; escalating to retry/DLT",
                            event.eventId(), tenantId, event.employeeId(), integrityEx);
                    throw integrityEx;
                }
                duplicateSkippedCounter.increment();
                String causeMsg = integrityEx.getMostSpecificCause().getMessage();
                log.warn("Concurrent unique constraint race resolved for eventId={} tenantId={} employeeId={}: {}",
                        event.eventId(), tenantId, event.employeeId(), causeMsg);
                recordDuplicateSafely(event, "Unique constraint race: " + causeMsg);
            }
        } finally {
            MDC.remove("correlationId");
        }
    }

    private void persistEventInTransaction(Long tenantId, AttendanceClockInEvent event) {
        if (processedEventRepository.existsById(event.eventId())) {
            duplicateSkippedCounter.increment();
            log.info("Skipping already processed eventId={} tenantId={} employeeId={}",
                    event.eventId(), tenantId, event.employeeId());
            return;
        }

        if (event.punchType() == PunchType.CLOCK_IN) {
            handleClockIn(tenantId, event);
        } else {
            handleSubsequentPunch(tenantId, event);
        }
    }

    private void handleClockIn(Long tenantId, AttendanceClockInEvent event) {
        Instant now = Instant.now(clock);
        if (event.idempotencyKey() != null && !event.idempotencyKey().isBlank()
                && attendanceRepository.findByTenantIdAndIdempotencyKey(tenantId, event.idempotencyKey()).isPresent()) {
            duplicateSkippedCounter.increment();
            processedEventRepository.save(ProcessedEvent.duplicate(
                    event, "Duplicate Idempotency-Key: " + event.idempotencyKey(), CONSUMER_GROUP, now));
            return;
        }

        if (attendanceRepository.existsByTenantIdAndEmployeeIdAndWorkDate(tenantId, event.employeeId(), event.workDate())) {
            duplicateSkippedCounter.increment();
            log.warn("Employee {} in tenant {} already has attendance on {}; recording DUPLICATE for eventId={}",
                    event.employeeId(), tenantId, event.workDate(), event.eventId());
            processedEventRepository.save(ProcessedEvent.duplicate(
                    event, "ATT_ALREADY_CLOCKED_IN: Already clocked in on " + event.workDate(), CONSUMER_GROUP, now));
            return;
        }

        AttendanceRecord record = AttendanceRecord.clockIn(
                tenantId,
                event.employeeId(),
                event.workDate(),
                event.clockInAt(),
                event.latitude(),
                event.longitude(),
                event.status(),
                event.lateMinutes(),
                event.idempotencyKey()
        );

        attendanceRepository.save(record);
        processedEventRepository.save(ProcessedEvent.persisted(event, CONSUMER_GROUP, now));
        consumedCounter.increment();
        log.info("Persisted async CLOCK_IN eventId={} tenantId={} employeeId={} status={}",
                event.eventId(), tenantId, event.employeeId(), event.status());
    }

    private void handleSubsequentPunch(Long tenantId, AttendanceClockInEvent event) {
        Instant now = Instant.now(clock);
        Optional<AttendanceRecord> existingOpt = attendanceRepository
                .findByTenantIdAndEmployeeIdAndWorkDateForUpdate(tenantId, event.employeeId(), event.workDate());
        if (existingOpt.isEmpty()) {
            rejectedCounter.increment();
            String reason = "ATT_NOT_FOUND: No existing clock-in found on " + event.workDate();
            log.warn("Rejected async {} eventId={} tenantId={} employeeId={}: {}",
                    event.punchType(), event.eventId(), tenantId, event.employeeId(), reason);
            processedEventRepository.save(ProcessedEvent.rejected(event, reason, CONSUMER_GROUP, now));
            return;
        }

        AttendanceRecord record = existingOpt.get();
        try {
            switch (event.punchType()) {
                case BREAK_OUT -> record.breakOut(event.clockInAt());
                case BREAK_IN -> record.breakIn(event.clockInAt());
                case CLOCK_OUT -> record.clockOut(event.clockInAt(), event.latitude(), event.longitude());
                case CLOCK_IN -> { }
            }
        } catch (BusinessRuleViolationException stateEx) {
            rejectedCounter.increment();
            String reason = stateEx.getErrorCode().getCode() + ": " + stateEx.getMessage();
            log.warn("Rejected invalid punch transition eventId={} type={} tenantId={} employeeId={}: {}",
                    event.eventId(), event.punchType(), tenantId, event.employeeId(), reason);
            processedEventRepository.save(ProcessedEvent.rejected(event, reason, CONSUMER_GROUP, now));
            return;
        }

        attendanceRepository.save(record);
        processedEventRepository.save(ProcessedEvent.persisted(event, CONSUMER_GROUP, now));
        consumedCounter.increment();
        log.info("Persisted async {} eventId={} tenantId={} employeeId={}",
                event.punchType(), event.eventId(), tenantId, event.employeeId());
    }

    private void recordDuplicateSafely(AttendanceClockInEvent event, String reason) {
        try {
            transactionTemplate.executeWithoutResult(status -> {
                if (!processedEventRepository.existsById(event.eventId())) {
                    processedEventRepository.save(ProcessedEvent.duplicate(
                            event, reason, CONSUMER_GROUP, Instant.now(clock)));
                }
            });
        } catch (Exception ex) {
            log.debug("Could not persist duplicate marker for eventId={}: {}", event.eventId(), ex.getMessage());
        }
    }

    static boolean isUniqueConstraintViolation(DataIntegrityViolationException ex) {
        Throwable current = ex;
        while (current != null) {
            if (current instanceof SQLException sqlEx && SQLSTATE_UNIQUE_VIOLATION.equals(sqlEx.getSQLState())) {
                return true;
            }
            String msg = current.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase();
                if (lower.contains("uq_attendance_")
                        || lower.contains("processed_events")
                        || lower.contains("unique constraint")
                        || lower.contains("duplicate key")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    @KafkaListener(
            topics = "${pulsehr.kafka.attendance-clock-in-dlt:attendance.clock-in.v1.dlt}",
            groupId = CONSUMER_GROUP + "-dlt",
            containerFactory = "dltKafkaListenerContainerFactory",
            autoStartup = "${pulsehr.kafka.enabled:true}"
    )
    public void handleDeadLetterEvent(byte[] rawPayload) {
        dltReceivedCounter.increment();
        String preview = rawPayload != null
                ? new String(rawPayload, StandardCharsets.UTF_8)
                : "<null>";
        log.error("[ALERT][DLT] Attendance event moved to Dead Letter Topic for inspection: {}", preview);
    }
}
