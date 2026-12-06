package com.pulsehr.common.outbox;

import com.pulsehr.tenant.context.TenantContext;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.SequenceGenerator;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "outbox_events")
public class OutboxEvent {

    private static final int MAX_RETRIES = 5;

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "outbox_event_seq_gen")
    @SequenceGenerator(name = "outbox_event_seq_gen", sequenceName = "outbox_event_seq", allocationSize = 50)
    private Long id;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @Column(name = "event_id", nullable = false, unique = true, length = 64)
    private String eventId;

    @Column(name = "aggregate_type", nullable = false, length = 64)
    private String aggregateType;

    @Column(name = "aggregate_id", nullable = false, length = 64)
    private String aggregateId;

    @Column(name = "event_type", nullable = false, length = 100)
    private String eventType;

    @Column(name = "topic", nullable = false, length = 128)
    private String topic;

    @Column(name = "partition_key", nullable = false, length = 64)
    private String partitionKey;

    @Column(name = "payload", nullable = false, columnDefinition = "TEXT")
    private String payload;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private OutboxEventStatus status;

    @Column(name = "retry_count", nullable = false)
    private int retryCount;

    @Column(name = "last_error", length = 500)
    private String lastError;

    @Column(name = "locked_at")
    private Instant lockedAt;

    @Column(name = "next_attempt_at")
    private Instant nextAttemptAt;

    @Column(name = "published_at")
    private Instant publishedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected OutboxEvent() {
    }

    public static OutboxEvent pending(String aggregateType,
                                      String aggregateId,
                                      String eventType,
                                      String topic,
                                      String partitionKey,
                                      String payload,
                                      Instant now) {
        OutboxEvent event = new OutboxEvent();
        event.tenantId = TenantContext.currentTenantId();
        event.eventId = UUID.randomUUID().toString();
        event.aggregateType = Objects.requireNonNull(aggregateType);
        event.aggregateId = Objects.requireNonNull(aggregateId);
        event.eventType = Objects.requireNonNull(eventType);
        event.topic = Objects.requireNonNull(topic);
        event.partitionKey = Objects.requireNonNull(partitionKey);
        event.payload = Objects.requireNonNull(payload);
        event.status = OutboxEventStatus.PENDING;
        event.retryCount = 0;
        event.createdAt = Objects.requireNonNull(now);
        event.nextAttemptAt = now;
        return event;
    }

    public void markProcessing(Instant now) {
        this.status = OutboxEventStatus.PROCESSING;
        this.lockedAt = now;
    }

    public void markPublished(Instant now) {
        this.status = OutboxEventStatus.PUBLISHED;
        this.publishedAt = now;
        this.lockedAt = null;
        this.nextAttemptAt = null;
        this.lastError = null;
    }

    public void recordPublishFailure(String errorMessage, Instant now) {
        this.retryCount++;
        this.lockedAt = null;
        this.lastError = errorMessage != null && errorMessage.length() > 500
                ? errorMessage.substring(0, 500)
                : errorMessage;
        if (this.retryCount >= MAX_RETRIES) {
            this.status = OutboxEventStatus.FAILED;
            this.nextAttemptAt = null;
        } else {
            this.status = OutboxEventStatus.PENDING;
            long backoffSeconds = Math.min(300L, 1L << this.retryCount);
            this.nextAttemptAt = now.plusSeconds(backoffSeconds);
        }
    }

    public Long getId() {
        return id;
    }

    public Long getTenantId() {
        return tenantId;
    }

    public Instant getLockedAt() {
        return lockedAt;
    }

    public Instant getNextAttemptAt() {
        return nextAttemptAt;
    }

    public String getEventId() {
        return eventId;
    }

    public String getAggregateType() {
        return aggregateType;
    }

    public String getAggregateId() {
        return aggregateId;
    }

    public String getEventType() {
        return eventType;
    }

    public String getTopic() {
        return topic;
    }

    public String getPartitionKey() {
        return partitionKey;
    }

    public String getPayload() {
        return payload;
    }

    public OutboxEventStatus getStatus() {
        return status;
    }

    public int getRetryCount() {
        return retryCount;
    }

    public String getLastError() {
        return lastError;
    }

    public Instant getPublishedAt() {
        return publishedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
