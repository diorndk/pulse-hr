package com.pulsehr.common.outbox;

import com.pulsehr.attendance.messaging.ProcessedEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Automated retention housekeeping for unbounded operational tables ({@code processed_events}
 * and {@code PUBLISHED} {@code outbox_events}).
 */
@Component
public class DataRetentionScheduler {

    private static final Logger log = LoggerFactory.getLogger(DataRetentionScheduler.class);

    private final ProcessedEventRepository processedEventRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final Duration retentionWindow;

    public DataRetentionScheduler(
            ProcessedEventRepository processedEventRepository,
            OutboxEventRepository outboxEventRepository,
            TransactionTemplate transactionTemplate,
            Clock clock,
            @Value("${pulsehr.retention.days:7}") int retentionDays) {
        this.processedEventRepository = processedEventRepository;
        this.outboxEventRepository = outboxEventRepository;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
        this.retentionWindow = Duration.ofDays(Math.max(1, retentionDays));
    }

    @Scheduled(fixedDelayString = "${pulsehr.retention.cleanup-interval-ms:3600000}", initialDelay = 60_000L)
    public int purgeExpiredOperationalRecords() {
        Instant cutoff = Instant.now(clock).minus(retentionWindow);
        Integer purgedTotal = transactionTemplate.execute(status -> {
            int deletedProcessed = processedEventRepository.deleteProcessedBefore(cutoff);
            int deletedOutbox = outboxEventRepository.deletePublishedBefore(cutoff);
            if (deletedProcessed > 0 || deletedOutbox > 0) {
                log.info("Data retention purged {} processed_events and {} published outbox_events older than {}",
                        deletedProcessed, deletedOutbox, cutoff);
            }
            return deletedProcessed + deletedOutbox;
        });
        return purgedTotal != null ? purgedTotal : 0;
    }
}
