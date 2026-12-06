package com.pulsehr.attendance.messaging;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * Kafka Producer untuk event absensi masuk ({@link AttendanceClockInEvent}).
 *
 * <p><b>TEACHING NOTE (Partition Key Strategy):</b>
 * Kita menggunakan {@code String.valueOf(event.employeeId())} sebagai <b>partition key</b>.
 * Kafka menghitung {@code murmur2(key) % numPartitions}, sehingga seluruh event karyawan X
 * (clock-in, break, clock-out) PASTI mendarat di partisi yang sama dan tidak pernah tertukar urutannya!
 */
@Component
public class AttendanceEventProducer {

    private static final Logger log = LoggerFactory.getLogger(AttendanceEventProducer.class);

    private final KafkaTemplate<String, Object> kafkaTemplate;
    private final String clockInTopic;
    private final Counter publishedCounter;

    public AttendanceEventProducer(
            KafkaTemplate<String, Object> kafkaTemplate,
            @Value("${pulsehr.kafka.attendance-clock-in-topic:attendance.clock-in.v1}") String clockInTopic,
            MeterRegistry meterRegistry) {
        this.kafkaTemplate = kafkaTemplate;
        this.clockInTopic = clockInTopic;
        this.publishedCounter = Counter.builder("pulsehr.attendance.kafka.published")
                .description("Total attendance clock-in events published to Kafka")
                .register(meterRegistry);
    }

    /**
     * Mengirim event ke Kafka dengan timeout terkontrol (3 detik) agar thread HTTP tidak menggantung
     * jika seluruh broker Kafka sedang unreachable.
     */
    public void publishClockIn(AttendanceClockInEvent event) {
        String partitionKey = event.tenantId() + ":" + event.employeeId();
        try {
            kafkaTemplate.send(clockInTopic, partitionKey, event).get(3, TimeUnit.SECONDS);
            publishedCounter.increment();
            log.info("Published AttendanceClockInEvent eventId={} tenantId={} employeeId={} to topic={}",
                    event.eventId(), event.tenantId(), event.employeeId(), clockInTopic);
        } catch (Exception ex) {
            log.error("Failed to publish AttendanceClockInEvent eventId={} tenantId={} employeeId={}: {}",
                    event.eventId(), event.tenantId(), event.employeeId(), ex.getMessage());
            throw new IllegalStateException("Unable to enqueue attendance event to Kafka", ex);
        }
    }
}
