package com.pulsehr.common.outbox;

/**
 * Siklus hidup event di tabel {@code outbox_events}.
 */
public enum OutboxEventStatus {
    PENDING,
    PROCESSING,
    PUBLISHED,
    FAILED
}
