package com.pulsehr.common.outbox;

import com.pulsehr.payroll.service.PayrollBatchEngine;
import com.pulsehr.tenant.webhook.TenantWebhookDispatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

/**
 * Multi-pod safe, non-blocking Transactional Outbox Relay with isolated lanes &amp; crash recovery.
 *
 * <p>Production hardening:
 * <ul>
 *   <li><b>Lane Isolation:</b> Claims internal Kafka domain events separately from external
 *       customer Webhooks so slow/broken tenant endpoints can never head-of-line block Kafka events.</li>
 *   <li><b>Stale Lock Reclamation:</b> Automatically reclaims {@code PROCESSING} rows whose
 *       {@code locked_at} is older than 60s (recovering events if a pod died mid-flight).</li>
 *   <li><b>Parallel Virtual-Thread Webhook Dispatch:</b> Executes webhook HTTP calls concurrently
 *       outside any database transaction.</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(name = "pulsehr.kafka.enabled", havingValue = "true", matchIfMissing = true)
public class OutboxRelayScheduler {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayScheduler.class);
    private static final Duration STALE_LOCK_TIMEOUT = Duration.ofSeconds(60);

    private final OutboxEventRepository outboxEventRepository;
    private final KafkaTemplate<String, Object> kafkaTemplate;
    private final TenantWebhookDispatcher webhookDispatcher;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final int batchSize;

    public OutboxRelayScheduler(OutboxEventRepository outboxEventRepository,
                                KafkaTemplate<String, Object> kafkaTemplate,
                                TenantWebhookDispatcher webhookDispatcher,
                                TransactionTemplate transactionTemplate,
                                Clock clock,
                                @Value("${pulsehr.outbox.batch-size:50}") int batchSize) {
        this.outboxEventRepository = outboxEventRepository;
        this.kafkaTemplate = kafkaTemplate;
        this.webhookDispatcher = webhookDispatcher;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${pulsehr.outbox.poll-interval-ms:2000}")
    public int publishPendingEvents() {
        int kafkaPublished = relayLane(
                (now, staleCutoff) -> outboxEventRepository.lockClaimableKafkaBatchSkipLocked(batchSize, now, staleCutoff),
                false
        );
        int webhooksPublished = relayLane(
                (now, staleCutoff) -> outboxEventRepository.lockClaimableWebhookBatchSkipLocked(batchSize, now, staleCutoff),
                true
        );
        int total = kafkaPublished + webhooksPublished;
        if (total > 0) {
            log.info("Relayed {} outbox event(s) (kafka={}, webhooks={})", total, kafkaPublished, webhooksPublished);
        }
        return total;
    }

    private int relayLane(BiFunction<Instant, Instant, List<OutboxEvent>> claimQuery, boolean parallelDispatch) {
        Instant claimNow = Instant.now(clock);
        Instant staleCutoff = claimNow.minus(STALE_LOCK_TIMEOUT);

        // Phase 1 (Short TX): Claim disjoint batch with SKIP LOCKED and mark PROCESSING
        List<OutboxEvent> claimedEvents = transactionTemplate.execute(status -> {
            List<OutboxEvent> batch = claimQuery.apply(claimNow, staleCutoff);
            for (OutboxEvent event : batch) {
                event.markProcessing(claimNow);
            }
            return batch.isEmpty() ? List.of() : outboxEventRepository.saveAll(batch);
        });

        if (claimedEvents == null || claimedEvents.isEmpty()) {
            return 0;
        }

        // Phase 2 (NO DB TX HELD): Dispatch over network
        AtomicInteger publishedCount = new AtomicInteger(0);
        if (parallelDispatch && claimedEvents.size() > 1) {
            try (ExecutorService vExec = Executors.newVirtualThreadPerTaskExecutor()) {
                List<CompletableFuture<Void>> tasks = claimedEvents.stream()
                        .map(event -> CompletableFuture.runAsync(() -> dispatchSingle(event, publishedCount), vExec))
                        .toList();
                CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new)).join();
            }
        } else {
            for (OutboxEvent event : claimedEvents) {
                dispatchSingle(event, publishedCount);
            }
        }

        // Phase 3 (Short TX): Persist final status (PUBLISHED, PENDING with backoff, or FAILED)
        transactionTemplate.executeWithoutResult(status -> outboxEventRepository.saveAll(claimedEvents));
        return publishedCount.get();
    }

    private void dispatchSingle(OutboxEvent event, AtomicInteger publishedCount) {
        try {
            if (PayrollBatchEngine.WEBHOOK_EVENT_TYPE.equals(event.getEventType())) {
                webhookDispatcher.dispatch(event.getTenantId(), event.getTopic(), event.getEventId(), event.getPayload());
            } else {
                kafkaTemplate.send(event.getTopic(), event.getPartitionKey(), event.getPayload())
                        .get(5, TimeUnit.SECONDS);
            }
            event.markPublished(Instant.now(clock));
            publishedCount.incrementAndGet();
        } catch (Exception ex) {
            log.error("Failed to relay outbox eventId={} type={} target={} (attempt {}): {}",
                    event.getEventId(), event.getEventType(), event.getTopic(),
                    event.getRetryCount() + 1, ex.getMessage());
            event.recordPublishFailure(ex.getMessage(), Instant.now(clock));
        }
    }
}
