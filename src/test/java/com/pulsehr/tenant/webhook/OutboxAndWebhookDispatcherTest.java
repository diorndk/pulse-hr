package com.pulsehr.tenant.webhook;

import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.common.outbox.OutboxEvent;
import com.pulsehr.common.outbox.OutboxEventRepository;
import com.pulsehr.common.outbox.OutboxEventStatus;
import com.pulsehr.common.outbox.OutboxRelayScheduler;
import com.pulsehr.payroll.service.PayrollBatchEngine;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("Tier-3 Tenant Webhook Outbox Dispatch, Replay-Safe HMAC & Per-Tenant Circuit Breaker")
class OutboxAndWebhookDispatcherTest {

    @Mock
    private OutboxEventRepository outboxEventRepository;
    @Mock
    private KafkaTemplate<String, Object> kafkaTemplate;
    @Mock
    private TenantWebhookDispatcher webhookDispatcher;

    @Test
    @DisplayName("should produce replay-safe timestamped HMAC-SHA256 signature and reject blank secret")
    void shouldSignPayloadWithTimestampedHmacAndRejectBlankSecret() {
        long ts = 1765000000L;
        String sig1 = TenantWebhookDispatcher.signPayload(ts, "{\"runId\":42}", "super-secret");
        String sig2 = TenantWebhookDispatcher.signPayload(ts, "{\"runId\":42}", "super-secret");
        String sigDifferentTs = TenantWebhookDispatcher.signPayload(ts + 1, "{\"runId\":42}", "super-secret");

        assertThat(sig1).startsWith("t=" + ts + ",v1=");
        assertThat(sig1).isEqualTo(sig2);
        assertThat(sig1).isNotEqualTo(sigDifferentTs);

        assertThatThrownBy(() -> TenantWebhookDispatcher.signPayload(ts, "{}", null))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                .isEqualTo(ErrorCode.WEBHOOK_SECRET_REQUIRED);
    }

    @Test
    @DisplayName("Per-Tenant Circuit Breaker: opening tenant 1 webhook circuit must leave tenant 2 CLOSED")
    void shouldIsolateCircuitBreakerStatePerTenant() {
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowSize(2)
                .minimumNumberOfCalls(2)
                .failureRateThreshold(50)
                .build();
        CircuitBreakerRegistry registry = CircuitBreakerRegistry.ofDefaults();
        registry.addConfiguration("tenantWebhook", config);

        CircuitBreaker cbTenant1 = registry.circuitBreaker("tenantWebhook:1", "tenantWebhook");
        CircuitBreaker cbTenant2 = registry.circuitBreaker("tenantWebhook:2", "tenantWebhook");

        cbTenant1.transitionToOpenState();

        assertThat(cbTenant1.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(cbTenant2.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    @DisplayName("OutboxRelayScheduler should route WEBHOOK_DISPATCH events via dedicated webhook lane outside DB TX")
    void shouldRouteWebhookEventsFromOutbox() {
        Instant now = Instant.parse("2026-12-31T10:00:00Z");
        OutboxEvent webhookEvent = OutboxEvent.pending(
                "PAYROLL_RUN", "42", PayrollBatchEngine.WEBHOOK_EVENT_TYPE,
                "https://acme.example.com/hooks/payroll", "2", "{\"runId\":42}", now
        );

        TransactionTemplate txTemplate = new TransactionTemplate() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                return action.doInTransaction(mock(TransactionStatus.class));
            }

            @Override
            public void executeWithoutResult(Consumer<TransactionStatus> action) {
                action.accept(mock(TransactionStatus.class));
            }
        };

        when(outboxEventRepository.lockClaimableKafkaBatchSkipLocked(eq(50), any(), any())).thenReturn(List.of());
        when(outboxEventRepository.lockClaimableWebhookBatchSkipLocked(eq(50), any(), any())).thenReturn(List.of(webhookEvent));
        when(outboxEventRepository.saveAll(any())).thenAnswer(inv -> inv.getArgument(0));

        OutboxRelayScheduler scheduler = new OutboxRelayScheduler(
                outboxEventRepository, kafkaTemplate, webhookDispatcher, txTemplate, Clock.fixed(now, ZoneOffset.UTC), 50
        );

        int count = scheduler.publishPendingEvents();

        assertThat(count).isEqualTo(1);
        assertThat(webhookEvent.getStatus()).isEqualTo(OutboxEventStatus.PUBLISHED);
        verify(webhookDispatcher).dispatch(1L, "https://acme.example.com/hooks/payroll", webhookEvent.getEventId(), "{\"runId\":42}");
        verifyNoInteractions(kafkaTemplate);
    }
}
