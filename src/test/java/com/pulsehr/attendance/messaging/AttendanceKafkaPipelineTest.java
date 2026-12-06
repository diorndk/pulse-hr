package com.pulsehr.attendance.messaging;

import com.pulsehr.attendance.api.dto.AsyncClockInResponse;
import com.pulsehr.attendance.api.dto.ClockInRequest;
import com.pulsehr.attendance.domain.AttendanceRecord;
import com.pulsehr.attendance.domain.AttendanceStatus;
import com.pulsehr.attendance.domain.PunchType;
import com.pulsehr.attendance.domain.policy.ActiveEmployeePolicy;
import com.pulsehr.attendance.domain.policy.AttendancePolicyPipeline;
import com.pulsehr.attendance.domain.policy.GeofenceValidationPolicy;
import com.pulsehr.attendance.domain.policy.PunctualityEvaluator;
import com.pulsehr.attendance.domain.policy.ShiftWindowPolicy;
import com.pulsehr.attendance.repository.AttendanceRepository;
import com.pulsehr.attendance.service.AsyncAttendanceService;
import com.pulsehr.common.config.AttendanceProperties;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.common.outbox.OutboxEvent;
import com.pulsehr.common.outbox.OutboxEventRepository;
import com.pulsehr.common.outbox.OutboxEventStatus;
import com.pulsehr.common.outbox.OutboxRelayScheduler;
import com.pulsehr.common.redis.RedisIdempotencyService;
import com.pulsehr.common.redis.RedisRateLimiter;
import com.pulsehr.common.redis.RedisRateLimiter.DualBucketDecision;
import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.domain.EmployeeStatus;
import com.pulsehr.employee.domain.Shift;
import com.pulsehr.employee.service.EmployeeCacheService;
import com.pulsehr.tenant.feature.TenantFeatureContext;
import com.pulsehr.tenant.service.TenantConfigCacheService;
import com.pulsehr.tenant.webhook.TenantWebhookDispatcher;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("Kafka Async Pipeline, Observable Event Outcomes & Lane-Isolated Outbox")
class AttendanceKafkaPipelineTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-03T02:05:00Z");
    private final Clock fixedClock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    @Mock
    private RedisRateLimiter rateLimiter;
    @Mock
    private RedisIdempotencyService idempotencyService;
    @Mock
    private EmployeeCacheService employeeCacheService;
    @Mock
    private TenantConfigCacheService tenantConfigCacheService;
    @Mock
    private AttendanceEventProducer eventProducer;
    @Mock
    private AttendanceRepository attendanceRepository;
    @Mock
    private ProcessedEventRepository processedEventRepository;
    @Mock
    private OutboxEventRepository outboxEventRepository;
    @Mock
    private KafkaTemplate<String, Object> kafkaTemplate;
    @Mock
    private TenantWebhookDispatcher webhookDispatcher;

    private Employee activeEmployee;
    private AsyncAttendanceService asyncService;
    private TransactionTemplate directTxTemplate;

    @BeforeEach
    void setUp() {
        AttendanceProperties props = new AttendanceProperties(-6.200000, 106.816666, 200.0, 120);
        Shift shift = new Shift(1L, "REG", "Regular", LocalTime.of(9, 0), LocalTime.of(18, 0), 15, "Asia/Jakarta");
        activeEmployee = new Employee(1L, "EMP-1", "Budi", "budi@pulsehr.local", EmployeeStatus.ACTIVE, shift, new BigDecimal("15000000"));

        directTxTemplate = new TransactionTemplate() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                return action.doInTransaction(mock(TransactionStatus.class));
            }

            @Override
            public void executeWithoutResult(Consumer<TransactionStatus> action) {
                action.accept(mock(TransactionStatus.class));
            }
        };

        asyncService = new AsyncAttendanceService(
                rateLimiter,
                idempotencyService,
                employeeCacheService,
                tenantConfigCacheService,
                new AttendancePolicyPipeline(List.of(
                        new ActiveEmployeePolicy(),
                        new ShiftWindowPolicy(props),
                        new GeofenceValidationPolicy(props)
                )),
                new PunctualityEvaluator(),
                eventProducer,
                fixedClock
        );
    }

    @Nested
    @DisplayName("AsyncAttendanceService (V2 Hot Path)")
    class AsyncProducerPathTests {

        @Test
        @DisplayName("should validate in memory via Redis cache and enqueue Kafka event with ZERO DB hits")
        void shouldEnqueueClockInEventToKafka() {
            when(tenantConfigCacheService.getActiveTenant(1L)).thenReturn(TenantFeatureContext.defaultContext(1L));
            when(rateLimiter.evaluateDualBucket(anyString(), anyInt(), any(Duration.class),
                    anyString(), anyInt(), any(Duration.class))).thenReturn(DualBucketDecision.ALLOWED);
            when(idempotencyService.tryAcquire(eq("idem-v2-1"), any(Duration.class))).thenReturn(true);
            when(employeeCacheService.getEmployeeWithShift(1L)).thenReturn(activeEmployee);

            AsyncClockInResponse response = asyncService.enqueueClockIn(
                    new ClockInRequest(1L, -6.200000, 106.816666),
                    "idem-v2-1"
            );

            ArgumentCaptor<AttendanceClockInEvent> eventCaptor = ArgumentCaptor.forClass(AttendanceClockInEvent.class);
            verify(eventProducer).publishClockIn(eventCaptor.capture());

            assertThat(response.evaluatedStatus()).isEqualTo(AttendanceStatus.ON_TIME);
            assertThat(eventCaptor.getValue().tenantId()).isEqualTo(1L);
            assertThat(eventCaptor.getValue().employeeId()).isEqualTo(1L);
            assertThat(eventCaptor.getValue().idempotencyKey()).isEqualTo("idem-v2-1");
            verify(idempotencyService).recordPendingEvent(eq(response.eventId()), eq(1L), eq(PunchType.CLOCK_IN), any(Duration.class));
            verify(idempotencyService).markCompleted(eq("idem-v2-1"), eq(response.eventId()), any(Duration.class));
        }

        @Test
        @DisplayName("should reject with RATE_LIMIT_EXCEEDED (429) before touching Employee cache or Kafka")
        void shouldBlockWhenRateLimitExceeded() {
            when(tenantConfigCacheService.getActiveTenant(1L)).thenReturn(TenantFeatureContext.defaultContext(1L));
            when(rateLimiter.evaluateDualBucket(anyString(), anyInt(), any(Duration.class),
                    anyString(), anyInt(), any(Duration.class))).thenReturn(DualBucketDecision.SUBJECT_LIMITED);

            assertThatThrownBy(() -> asyncService.enqueueClockIn(new ClockInRequest(1L, -6.2, 106.8166), "k1"))
                    .isInstanceOf(BusinessRuleViolationException.class)
                    .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                    .isEqualTo(ErrorCode.RATE_LIMIT_EXCEEDED);

            verifyNoInteractions(employeeCacheService, eventProducer);
        }

        @Test
        @DisplayName("should release Redis idempotency key when geofence validation fails so user can move closer and retry")
        void shouldReleaseIdempotencyKeyOnValidationFailure() {
            when(tenantConfigCacheService.getActiveTenant(1L)).thenReturn(TenantFeatureContext.defaultContext(1L));
            when(rateLimiter.evaluateDualBucket(anyString(), anyInt(), any(Duration.class),
                    anyString(), anyInt(), any(Duration.class))).thenReturn(DualBucketDecision.ALLOWED);
            when(idempotencyService.tryAcquire(eq("idem-fail"), any(Duration.class))).thenReturn(true);
            when(employeeCacheService.getEmployeeWithShift(1L)).thenReturn(activeEmployee);

            assertThatThrownBy(() -> asyncService.enqueueClockIn(
                    new ClockInRequest(1L, -6.250000, 106.816666),
                    "idem-fail"
            ))
                    .isInstanceOf(BusinessRuleViolationException.class)
                    .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                    .isEqualTo(ErrorCode.OUTSIDE_GEOFENCE);

            verify(idempotencyService).releaseOnFailure("idem-fail");
            verifyNoInteractions(eventProducer);
        }
    }

    @Nested
    @DisplayName("AttendanceEventConsumer (Observable Outcomes & Non-Silent Error Handling)")
    class IdempotentConsumerTests {

        @Test
        @DisplayName("should persist AttendanceRecord + PERSISTED ProcessedEvent on first delivery and skip redelivered duplicate")
        void shouldDeduplicateRedeliveredKafkaEvent() {
            SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
            AttendanceEventConsumer consumer = new AttendanceEventConsumer(
                    attendanceRepository, processedEventRepository, directTxTemplate, fixedClock, meterRegistry
            );

            AttendanceClockInEvent event = new AttendanceClockInEvent(
                    "evt-uuid-1", 1L, 1L, LocalDate.of(2026, 12, 3), FIXED_NOW,
                    -6.2, 106.8166, AttendanceStatus.ON_TIME, 0, "idem-1", "cid-1"
            );

            when(processedEventRepository.existsById("evt-uuid-1")).thenReturn(false);
            when(attendanceRepository.findByTenantIdAndIdempotencyKey(1L, "idem-1")).thenReturn(Optional.empty());
            when(attendanceRepository.existsByTenantIdAndEmployeeIdAndWorkDate(1L, 1L, LocalDate.of(2026, 12, 3)))
                    .thenReturn(false);

            consumer.handleClockInEvent(event);

            ArgumentCaptor<ProcessedEvent> peCaptor = ArgumentCaptor.forClass(ProcessedEvent.class);
            verify(attendanceRepository).save(any(AttendanceRecord.class));
            verify(processedEventRepository).save(peCaptor.capture());
            assertThat(peCaptor.getValue().getOutcome()).isEqualTo(EventOutcome.PERSISTED);
            assertThat(meterRegistry.counter("pulsehr.attendance.kafka.consumed").count()).isEqualTo(1.0);

            when(processedEventRepository.existsById("evt-uuid-1")).thenReturn(true);
            consumer.handleClockInEvent(event);

            verify(attendanceRepository, times(1)).save(any(AttendanceRecord.class));
            assertThat(meterRegistry.counter("pulsehr.attendance.kafka.duplicates_skipped").count()).isEqualTo(1.0);
        }

        @Test
        @DisplayName("should record REJECTED outcome with reason (no silent drop!) when CLOCK_OUT arrives without CLOCK_IN")
        void shouldRecordRejectedOutcomeInsteadOfDroppingSilently() {
            SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
            AttendanceEventConsumer consumer = new AttendanceEventConsumer(
                    attendanceRepository, processedEventRepository, directTxTemplate, fixedClock, meterRegistry
            );

            AttendanceClockInEvent orphanClockOut = new AttendanceClockInEvent(
                    "evt-orphan-out", 1L, 1L, PunchType.CLOCK_OUT, LocalDate.of(2026, 12, 3), FIXED_NOW,
                    -6.2, 106.8166, AttendanceStatus.COMPLETED, 0, null, "cid-2"
            );

            when(processedEventRepository.existsById("evt-orphan-out")).thenReturn(false);
            when(attendanceRepository.findByTenantIdAndEmployeeIdAndWorkDateForUpdate(1L, 1L, LocalDate.of(2026, 12, 3)))
                    .thenReturn(Optional.empty());

            consumer.handleClockInEvent(orphanClockOut);

            ArgumentCaptor<ProcessedEvent> peCaptor = ArgumentCaptor.forClass(ProcessedEvent.class);
            verify(processedEventRepository).save(peCaptor.capture());
            assertThat(peCaptor.getValue().getOutcome()).isEqualTo(EventOutcome.REJECTED);
            assertThat(peCaptor.getValue().getReason()).contains("ATT_NOT_FOUND");
            assertThat(meterRegistry.counter("pulsehr.attendance.kafka.rejected").count()).isEqualTo(1.0);
        }

        @Test
        @DisplayName("should rethrow non-unique DataIntegrityViolationException (e.g. FK violation) so DefaultErrorHandler retries -> DLT")
        void shouldRethrowNonDuplicateIntegrityFailureToTriggerRetryAndDlt() {
            SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
            AttendanceEventConsumer consumer = new AttendanceEventConsumer(
                    attendanceRepository, processedEventRepository, directTxTemplate, fixedClock, meterRegistry
            );

            AttendanceClockInEvent badEvent = new AttendanceClockInEvent(
                    "evt-fk-fail", 1L, 999999L, LocalDate.of(2026, 12, 3), FIXED_NOW,
                    -6.2, 106.8166, AttendanceStatus.ON_TIME, 0, null, "cid-3"
            );

            when(processedEventRepository.existsById("evt-fk-fail")).thenReturn(false);
            when(attendanceRepository.existsByTenantIdAndEmployeeIdAndWorkDate(1L, 999999L, LocalDate.of(2026, 12, 3)))
                    .thenReturn(false);
            when(attendanceRepository.save(any())).thenThrow(
                    new DataIntegrityViolationException("insert or update on table violates foreign key constraint fk_employee")
            );

            assertThatThrownBy(() -> consumer.handleClockInEvent(badEvent))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }
    }

    @Nested
    @DisplayName("OutboxRelayScheduler (Lane-Isolated SKIP LOCKED + Backoff)")
    class OutboxRelayTests {

        @Test
        @DisplayName("should claim Kafka lane via SKIP LOCKED, publish outside TX, and transition to PUBLISHED")
        void shouldRelayPendingOutboxEvent() {
            OutboxEvent pending = OutboxEvent.pending(
                    "PAYROLL_RUN", "10", "PAYROLL_COMPLETED",
                    "payroll.completed.v1", "1:2026-12", "{\"id\":10}", FIXED_NOW
            );
            when(outboxEventRepository.lockClaimableKafkaBatchSkipLocked(eq(50), any(), any()))
                    .thenReturn(List.of(pending));
            when(outboxEventRepository.lockClaimableWebhookBatchSkipLocked(eq(50), any(), any()))
                    .thenReturn(List.of());
            when(outboxEventRepository.saveAll(any())).thenAnswer(inv -> inv.getArgument(0));
            when(kafkaTemplate.send("payroll.completed.v1", "1:2026-12", "{\"id\":10}"))
                    .thenReturn(CompletableFuture.completedFuture(null));

            OutboxRelayScheduler scheduler = new OutboxRelayScheduler(
                    outboxEventRepository, kafkaTemplate, webhookDispatcher, directTxTemplate, fixedClock, 50
            );

            int count = scheduler.publishPendingEvents();

            assertThat(count).isEqualTo(1);
            assertThat(pending.getStatus()).isEqualTo(OutboxEventStatus.PUBLISHED);
            assertThat(pending.getPublishedAt()).isEqualTo(FIXED_NOW);
        }

        @Test
        @DisplayName("should schedule exponential nextAttemptAt backoff and mark FAILED after 5 consecutive failures")
        void shouldApplyBackoffAndMarkFailedAfterMaxRetries() {
            OutboxEvent event = OutboxEvent.pending(
                    "PAYROLL_RUN", "11", "PAYROLL_COMPLETED",
                    "payroll.completed.v1", "1:2026-12", "{\"id\":11}", FIXED_NOW
            );
            when(outboxEventRepository.lockClaimableKafkaBatchSkipLocked(eq(50), any(), any()))
                    .thenReturn(List.of(event));
            when(outboxEventRepository.lockClaimableWebhookBatchSkipLocked(eq(50), any(), any()))
                    .thenReturn(List.of());
            when(outboxEventRepository.saveAll(any())).thenAnswer(inv -> inv.getArgument(0));
            when(kafkaTemplate.send(anyString(), anyString(), any()))
                    .thenReturn(CompletableFuture.failedFuture(new RuntimeException("Broker offline")));

            OutboxRelayScheduler scheduler = new OutboxRelayScheduler(
                    outboxEventRepository, kafkaTemplate, webhookDispatcher, directTxTemplate, fixedClock, 50
            );

            scheduler.publishPendingEvents();
            assertThat(event.getRetryCount()).isEqualTo(1);
            assertThat(event.getStatus()).isEqualTo(OutboxEventStatus.PENDING);
            assertThat(event.getNextAttemptAt()).isEqualTo(FIXED_NOW.plusSeconds(2));

            for (int i = 1; i < 5; i++) {
                scheduler.publishPendingEvents();
            }

            assertThat(event.getRetryCount()).isEqualTo(5);
            assertThat(event.getStatus()).isEqualTo(OutboxEventStatus.FAILED);
            assertThat(event.getLastError()).contains("Broker offline");
        }
    }
}
