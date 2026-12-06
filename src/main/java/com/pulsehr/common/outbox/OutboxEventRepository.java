package com.pulsehr.common.outbox;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;

/**
 * Repository for {@code outbox_events} supporting multi-pod safe batch claiming via {@code SKIP LOCKED},
 * stale {@code PROCESSING} crash recovery,lane separation (Kafka vs Webhook), and retention pruning.
 */
public interface OutboxEventRepository extends JpaRepository<OutboxEvent, Long> {

    List<OutboxEvent> findByStatusOrderByCreatedAtAsc(OutboxEventStatus status, Pageable pageable);

    long countByStatus(OutboxEventStatus status);

    @Query(value = """
            SELECT * FROM outbox_events
            WHERE (
                    (status = 'PENDING' AND (next_attempt_at IS NULL OR next_attempt_at <= :now))
                 OR (status = 'PROCESSING' AND locked_at < :staleCutoff)
                  )
              AND event_type <> 'WEBHOOK_DISPATCH'
            ORDER BY created_at ASC
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<OutboxEvent> lockClaimableKafkaBatchSkipLocked(@Param("limit") int limit,
                                                        @Param("now") Instant now,
                                                        @Param("staleCutoff") Instant staleCutoff);

    @Query(value = """
            SELECT * FROM outbox_events
            WHERE (
                    (status = 'PENDING' AND (next_attempt_at IS NULL OR next_attempt_at <= :now))
                 OR (status = 'PROCESSING' AND locked_at < :staleCutoff)
                  )
              AND event_type = 'WEBHOOK_DISPATCH'
            ORDER BY created_at ASC
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<OutboxEvent> lockClaimableWebhookBatchSkipLocked(@Param("limit") int limit,
                                                          @Param("now") Instant now,
                                                          @Param("staleCutoff") Instant staleCutoff);

    @Modifying
    @Query("DELETE FROM OutboxEvent o WHERE o.status = com.pulsehr.common.outbox.OutboxEventStatus.PUBLISHED AND o.publishedAt < :cutoff")
    int deletePublishedBefore(@Param("cutoff") Instant cutoff);
}
