package com.pulsehr.common.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Background Relay yang membaca {@link OutboxEvent} berstatus {@code PENDING} dan mempublikasikannya ke Kafka.
 *
 * <p><b>TEACHING NOTE (Production Scaling Tip — Interview Bonus Point!):</b>
 * Jika aplikasi dijalankan di multi-pod Kubernetes (mis. 3 replica), 3 scheduler akan polling tabel
 * yang sama. Cara mengamankannya di production ada 2 opsi:
 * <ol>
 *   <li>Gunakan PostgreSQL {@code SELECT ... FOR UPDATE SKIP LOCKED} pada query native, sehingga
 *       tiap pod mengambil batch baris yang berbeda tanpa saling mengunci!</li>
 *   <li>Atau ganti polling scheduler dengan <b>Debezium CDC</b> yang membaca PostgreSQL WAL (Write-Ahead Log)
 *       secara real-time dengan zero polling load ke database!</li>
 * </ol>
 */
@Component
@ConditionalOnProperty(name = "pulsehr.kafka.enabled", havingValue = "true", matchIfMissing = true)
public class OutboxRelayScheduler {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayScheduler.class);

    private final OutboxEventRepository outboxEventRepository;
    private final KafkaTemplate<String, Object> kafkaTemplate;
    private final Clock clock;
    private final int batchSize;

    public OutboxRelayScheduler(OutboxEventRepository outboxEventRepository,
                                KafkaTemplate<String, Object> kafkaTemplate,
                                Clock clock,
                                @Value("${pulsehr.outbox.batch-size:50}") int batchSize) {
        this.outboxEventRepository = outboxEventRepository;
        this.kafkaTemplate = kafkaTemplate;
        this.clock = clock;
        this.batchSize = batchSize;
    }

    /**
     * Mempublikasikan batch event PENDING ke Kafka secara sinkron (menunggu ack broker max 5 detik)
     * sebelum menandai event sebagai {@code PUBLISHED}.
     */
    @Scheduled(fixedDelayString = "${pulsehr.outbox.poll-interval-ms:2000}")
    @Transactional
    public int publishPendingEvents() {
        List<OutboxEvent> pendingEvents = outboxEventRepository.findByStatusOrderByCreatedAtAsc(
                OutboxEventStatus.PENDING,
                PageRequest.of(0, batchSize)
        );

        int publishedCount = 0;
        for (OutboxEvent event : pendingEvents) {
            try {
                // Tunggu ack dari Kafka broker sebelum menandai PUBLISHED (menjamin tidak ada data loss!)
                kafkaTemplate.send(event.getTopic(), event.getPartitionKey(), event.getPayload())
                        .get(5, TimeUnit.SECONDS);

                event.markPublished(Instant.now(clock));
                outboxEventRepository.save(event);
                publishedCount++;
            } catch (Exception ex) {
                log.error("Failed to relay outbox eventId={} topic={} (attempt {}): {}",
                        event.getEventId(), event.getTopic(), event.getRetryCount() + 1, ex.getMessage());
                event.recordPublishFailure(ex.getMessage());
                outboxEventRepository.save(event);
            }
        }

        if (publishedCount > 0) {
            log.info("Relayed {} outbox event(s) to Kafka", publishedCount);
        }
        return publishedCount;
    }
}
