package com.pulsehr.attendance.messaging;

import com.pulsehr.attendance.domain.PunchType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * Deduplication & terminal outcome ledger for consumed Kafka attendance events.
 *
 * <p>Guarantees both idempotency (preventing double execution on Kafka rebalance/redelivery)
 * and full end-to-end observability ({@code PERSISTED}, {@code DUPLICATE}, or {@code REJECTED} with reason)
 * so no accepted {@code 202} punch is ever silently lost.
 */
@Entity
@Table(name = "processed_events")
public class ProcessedEvent {

    @Id
    @Column(name = "event_id", nullable = false, length = 64)
    private String eventId;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId = 1L;

    @Column(name = "employee_id")
    private Long employeeId;

    @Enumerated(EnumType.STRING)
    @Column(name = "punch_type", length = 20)
    private PunchType punchType;

    @Enumerated(EnumType.STRING)
    @Column(name = "outcome", nullable = false, length = 20)
    private EventOutcome outcome = EventOutcome.PERSISTED;

    @Column(name = "reason", length = 500)
    private String reason;

    @Column(name = "consumer_group", nullable = false, length = 100)
    private String consumerGroup;

    @Column(name = "processed_at", nullable = false)
    private Instant processedAt;

    protected ProcessedEvent() {
    }

    public ProcessedEvent(String eventId, String consumerGroup, Instant processedAt) {
        this(eventId, 1L, null, PunchType.CLOCK_IN, EventOutcome.PERSISTED, null, consumerGroup, processedAt);
    }

    public ProcessedEvent(String eventId,
                          Long tenantId,
                          Long employeeId,
                          PunchType punchType,
                          EventOutcome outcome,
                          String reason,
                          String consumerGroup,
                          Instant processedAt) {
        this.eventId = eventId;
        this.tenantId = tenantId != null ? tenantId : 1L;
        this.employeeId = employeeId;
        this.punchType = punchType;
        this.outcome = outcome != null ? outcome : EventOutcome.PERSISTED;
        this.reason = reason != null && reason.length() > 500 ? reason.substring(0, 500) : reason;
        this.consumerGroup = consumerGroup;
        this.processedAt = processedAt;
    }

    public static ProcessedEvent persisted(AttendanceClockInEvent event, String consumerGroup, Instant now) {
        return new ProcessedEvent(event.eventId(), event.tenantId(), event.employeeId(),
                event.punchType(), EventOutcome.PERSISTED, null, consumerGroup, now);
    }

    public static ProcessedEvent duplicate(AttendanceClockInEvent event, String reason, String consumerGroup, Instant now) {
        return new ProcessedEvent(event.eventId(), event.tenantId(), event.employeeId(),
                event.punchType(), EventOutcome.DUPLICATE, reason, consumerGroup, now);
    }

    public static ProcessedEvent rejected(AttendanceClockInEvent event, String reason, String consumerGroup, Instant now) {
        return new ProcessedEvent(event.eventId(), event.tenantId(), event.employeeId(),
                event.punchType(), EventOutcome.REJECTED, reason, consumerGroup, now);
    }

    public String getEventId() {
        return eventId;
    }

    public Long getTenantId() {
        return tenantId;
    }

    public Long getEmployeeId() {
        return employeeId;
    }

    public PunchType getPunchType() {
        return punchType;
    }

    public EventOutcome getOutcome() {
        return outcome;
    }

    public String getReason() {
        return reason;
    }

    public String getConsumerGroup() {
        return consumerGroup;
    }

    public Instant getProcessedAt() {
        return processedAt;
    }
}
