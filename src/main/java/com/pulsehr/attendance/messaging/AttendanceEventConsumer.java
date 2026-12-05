package com.pulsehr.attendance.messaging;

import com.pulsehr.attendance.domain.AttendanceRecord;
import com.pulsehr.attendance.repository.AttendanceRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;

/**
 * Kafka Consumer untuk memproses {@link AttendanceClockInEvent} secara asynchronous ke PostgreSQL.
 *
 * <p><b>TEACHING NOTES (High-Throughput Write Buffering + Idempotent Consumer):</b>
 * <ol>
 *   <li><b>Kenapa arsitektur ini tahan banting saat spike jam 08:00?</b>
 *       API menerima 5.000 request/detik dan cukup menulis ke Kafka (append-only sequential log -> super cepat).
 *       Consumer kemudian "menyedot" dari Kafka dengan kecepatan yang nyaman bagi PostgreSQL
 *       (<b>Load Leveling / Queue-Based Load Leveling Pattern</b>)!</li>
 *   <li><b>Idempotent Consumer:</b>
 *       Sebelum menulis ke {@code attendance_records}, kita cek {@code processedEventRepository.existsById(eventId)}.
 *       Jika sudah pernah diproses (mis. karena rebalance/retry), langsung return sukses tanpa error!</li>
 *   <li><b>Poison Pill vs Duplicate Business Constraint:</b>
 *       Jika {@code DataIntegrityViolationException} terjadi (mis. karyawan sudah absen hari ini via jalur v1),
 *       kita anggap duplikat bisnis dan TIDAK melempar ulang ke DLT. Namun jika DB mati/timeout,
 *       exception dilempar agar {@link KafkaConfig#kafkaErrorHandler} melakukan retry + DLT!</li>
 * </ol>
 */
@Component
public class AttendanceEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(AttendanceEventConsumer.class);
    private static final String CONSUMER_GROUP = "pulsehr-attendance-consumer";

    private final AttendanceRepository attendanceRepository;
    private final ProcessedEventRepository processedEventRepository;
    private final Clock clock;
    private final Counter consumedCounter;
    private final Counter duplicateSkippedCounter;

    public AttendanceEventConsumer(AttendanceRepository attendanceRepository,
                                   ProcessedEventRepository processedEventRepository,
                                   Clock clock,
                                   MeterRegistry meterRegistry) {
        this.attendanceRepository = attendanceRepository;
        this.processedEventRepository = processedEventRepository;
        this.clock = clock;
        this.consumedCounter = Counter.builder("pulsehr.attendance.kafka.consumed")
                .description("Total attendance clock-in events persisted by Kafka consumer")
                .register(meterRegistry);
        this.duplicateSkippedCounter = Counter.builder("pulsehr.attendance.kafka.duplicates_skipped")
                .description("Total duplicate Kafka events safely skipped by idempotent consumer")
                .register(meterRegistry);
    }

    /**
     * Memproses event clock-in secara atomik: cek deduplikasi -> simpan attendance -> catat processed_event.
     */
    @KafkaListener(
            topics = "${pulsehr.kafka.attendance-clock-in-topic:attendance.clock-in.v1}",
            groupId = CONSUMER_GROUP,
            autoStartup = "${pulsehr.kafka.enabled:true}"
    )
    @Transactional
    public void handleClockInEvent(AttendanceClockInEvent event) {
        if (event.correlationId() != null) {
            MDC.put("correlationId", event.correlationId());
        }
        try {
            // 1. Idempotent Consumer check: sudah pernah diproses?
            if (processedEventRepository.existsById(event.eventId())) {
                duplicateSkippedCounter.increment();
                log.info("Skipping already processed eventId={} employeeId={}",
                        event.eventId(), event.employeeId());
                return;
            }

            // 2. Cek apakah sudah ada absensi di hari yang sama (mis. lewat endpoint sync v1)
            if (attendanceRepository.existsByEmployeeIdAndWorkDate(event.employeeId(), event.workDate())) {
                duplicateSkippedCounter.increment();
                log.warn("Employee {} already has attendance on {}; marking eventId={} processed",
                        event.employeeId(), event.workDate(), event.eventId());
                processedEventRepository.save(new ProcessedEvent(event.eventId(), CONSUMER_GROUP, Instant.now(clock)));
                return;
            }

            // 3. Persist AttendanceRecord + ProcessedEvent dalam 1 transaksi ACID
            AttendanceRecord record = AttendanceRecord.clockIn(
                    event.employeeId(),
                    event.workDate(),
                    event.clockInAt(),
                    event.latitude(),
                    event.longitude(),
                    event.status(),
                    event.lateMinutes(),
                    event.idempotencyKey()
            );

            try {
                attendanceRepository.save(record);
                processedEventRepository.save(new ProcessedEvent(event.eventId(), CONSUMER_GROUP, Instant.now(clock)));
                consumedCounter.increment();
                log.info("Persisted async clock-in eventId={} employeeId={} status={}",
                        event.eventId(), event.employeeId(), event.status());
            } catch (DataIntegrityViolationException duplicateEx) {
                // Race condition di level DB constraint -> treat as safely deduplicated
                duplicateSkippedCounter.increment();
                log.warn("Duplicate constraint hit while persisting eventId={} employeeId={}: {}",
                        event.eventId(), event.employeeId(), duplicateEx.getMostSpecificCause().getMessage());
            }
        } finally {
            MDC.remove("correlationId");
        }
    }

    /**
     * Dead Letter Topic (DLT) listener untuk alerting/audit terhadap event yang gagal setelah semua retry.
     */
    @KafkaListener(
            topics = "${pulsehr.kafka.attendance-clock-in-dlt:attendance.clock-in.v1.dlt}",
            groupId = CONSUMER_GROUP + "-dlt",
            autoStartup = "${pulsehr.kafka.enabled:true}"
    )
    public void handleDeadLetterEvent(String rawPayload) {
        log.error("[ALERT][DLT] Attendance event moved to Dead Letter Topic for manual inspection: {}", rawPayload);
    }
}
