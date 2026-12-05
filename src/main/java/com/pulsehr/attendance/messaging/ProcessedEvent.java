package com.pulsehr.attendance.messaging;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * Entity untuk tabel {@code processed_events} (Idempotent Consumer Pattern).
 *
 * <p><b>TEACHING NOTE (Kenapa "Exactly-Once" di Distributed Systems dicapai lewat At-Least-Once + Idempotency?):</b>
 * Kafka consumer pada dasarnya memberikan <b>At-Least-Once delivery</b> (jika consumer crash setelah
 * DB commit tetapi sebelum offset di-commit ke Kafka, message yang sama akan dikirim ulang).
 * Dengan menyimpan {@code eventId} ke tabel {@code processed_events} <b>di dalam transaksi DB yang sama</b>
 * dengan insert {@code attendance_records}, pemrosesan ulang message yang sama akan langsung terdeteksi
 * dan di-skip dengan aman!
 */
@Entity
@Table(name = "processed_events")
public class ProcessedEvent {

    @Id
    @Column(name = "event_id", nullable = false, length = 64)
    private String eventId;

    @Column(name = "consumer_group", nullable = false, length = 100)
    private String consumerGroup;

    @Column(name = "processed_at", nullable = false)
    private Instant processedAt;

    protected ProcessedEvent() {
    }

    public ProcessedEvent(String eventId, String consumerGroup, Instant processedAt) {
        this.eventId = eventId;
        this.consumerGroup = consumerGroup;
        this.processedAt = processedAt;
    }

    public String getEventId() {
        return eventId;
    }

    public String getConsumerGroup() {
        return consumerGroup;
    }

    public Instant getProcessedAt() {
        return processedAt;
    }
}
