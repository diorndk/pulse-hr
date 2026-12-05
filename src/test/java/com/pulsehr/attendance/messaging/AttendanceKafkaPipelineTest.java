package com.pulsehr.attendance.messaging;

import com.pulsehr.attendance.api.dto.AsyncClockInResponse;
import com.pulsehr.attendance.api.dto.ClockInRequest;
import com.pulsehr.attendance.domain.AttendanceRecord;
import com.pulsehr.attendance.domain.AttendanceStatus;
import com.pulsehr.attendance.domain.policy.ActiveEmployeePolicy;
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
import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.domain.EmployeeStatus;
import com.pulsehr.employee.domain.Shift;
import com.pulsehr.employee.service.EmployeeCacheService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;
import org.springframework.kafka.core.KafkaTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * DAY 4 LAB: Unit Tests untuk Apache Kafka Event-Driven Pipeline,
 * Idempotent Consumer, dan Transactional Outbox Relay!
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("Day 4: Kafka Async Pipeline, Idempotent Consumer & Transactional Outbox")
class AttendanceKafkaPipelineTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-03T02:05:00Z"); // 09:05 WIB
    private final Clock fixedClock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    @Mock
    private RedisRateLimiter rateLimiter;
    @Mock
    private RedisIdempotencyService idempotencyService;
    @Mock
    private EmployeeCacheService employeeCacheService;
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

    private Employee activeEmployee;
    private AsyncAttendanceService asyncService;

    @BeforeEach
    void setUp() {
        AttendanceProperties props = new AttendanceProperties(-6.200000, 106.816666, 200.0, 120);
        Shift shift = new Shift(1L, "REG", "Regular", LocalTime.of(9, 0), LocalTime.of(18, 0), 15, "Asia/Jakarta");
        activeEmployee = new Employee(1L, "EMP-1", "Budi", "budi@pulsehr.local", EmployeeStatus.ACTIVE, shift, new BigDecimal("15000000"));

        asyncService = new AsyncAttendanceService(
                rateLimiter,
                idempotencyService,
                employeeCacheService,
                List.of(new ActiveEmployeePolicy(), new ShiftWindowPolicy(props), new GeofenceValidationPolicy(props)),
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
            when(rateLimiter.isAllowed(anyString(), anyInt(), any(Duration.class))).thenReturn(true);
            when(idempotencyService.tryAcquire(eq("idem-v2-1"), any(Duration.class))).thenReturn(true);
            when(employeeCacheService.getEmployeeWithShift(1L)).thenReturn(activeEmployee);

            AsyncClockInResponse response = asyncService.enqueueClockIn(
                    new ClockInRequest(1L, -6.200000, 106.816666),
                    "idem-v2-1"
            );

            ArgumentCaptor<AttendanceClockInEvent> eventCaptor = ArgumentCaptor.forClass(AttendanceClockInEvent.class);
            verify(eventProducer).publishClockIn(eventCaptor.capture());

            assertThat(response.evaluatedStatus()).isEqualTo(AttendanceStatus.ON_TIME);
            assertThat(eventCaptor.getValue().employeeId()).isEqualTo(1L);
            assertThat(eventCaptor.getValue().idempotencyKey()).isEqualTo("idem-v2-1");
            verify(idempotencyService).markCompleted(eq("idem-v2-1"), eq(response.eventId()), any(Duration.class));
        }

        @Test
        @DisplayName("should reject with RATE_LIMIT_EXCEEDED (429) before touching Redis cache or Kafka")
        void shouldBlockWhenRateLimitExceeded() {
            when(rateLimiter.isAllowed(anyString(), anyInt(), any(Duration.class))).thenReturn(false);

            assertThatThrownBy(() -> asyncService.enqueueClockIn(new ClockInRequest(1L, -6.2, 106.8166), "k1"))
                    .isInstanceOf(BusinessRuleViolationException.class)
                    .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                    .isEqualTo(ErrorCode.RATE_LIMIT_EXCEEDED);

            verifyNoInteractions(employeeCacheService, eventProducer);
        }

        @Test
        @DisplayName("should release Redis idempotency key when geofence validation fails so user can move closer and retry")
        void shouldReleaseIdempotencyKeyOnValidationFailure() {
            when(rateLimiter.isAllowed(anyString(), anyInt(), any(Duration.class))).thenReturn(true);
            when(idempotencyService.tryAcquire(eq("idem-fail"), any(Duration.class))).thenReturn(true);
            when(employeeCacheService.getEmployeeWithShift(1L)).thenReturn(activeEmployee);

            assertThatThrownBy(() -> asyncService.enqueueClockIn(
                    new ClockInRequest(1L, -6.250000, 106.816666), // Jauh di luar geofence!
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
    @DisplayName("AttendanceEventConsumer (Idempotent Consumer)")
    class IdempotentConsumerTests {

        @Test
        @DisplayName("should persist AttendanceRecord + ProcessedEvent on first delivery and skip redelivered duplicate")
        void shouldDeduplicateRedeliveredKafkaEvent() {
            SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
            AttendanceEventConsumer consumer = new AttendanceEventConsumer(
                    attendanceRepository, processedEventRepository, fixedClock, meterRegistry
            );

            AttendanceClockInEvent event = new AttendanceClockInEvent(
                    "evt-uuid-1", 1L, LocalDate.of(2026, 12, 3), FIXED_NOW,
                    -6.2, 106.8166, AttendanceStatus.ON_TIME, 0, "idem-1", "cid-1"
            );

            // Delivery #1: belum pernah diproses
            when(processedEventRepository.existsById("evt-uuid-1")).thenReturn(false);
            when(attendanceRepository.existsByEmployeeIdAndWorkDate(1L, LocalDate.of(2026, 12, 3))).thenReturn(false);

            consumer.handleClockInEvent(event);

            verify(attendanceRepository).save(any(AttendanceRecord.class));
            verify(processedEventRepository).save(any(ProcessedEvent.class));
            assertThat(meterRegistry.counter("pulsehr.attendance.kafka.consumed").count()).isEqualTo(1.0);

            // Delivery #2 (simulasi Kafka rebalance / at-least-once redelivery): sudah ada di processed_events!
            when(processedEventRepository.existsById("evt-uuid-1")).thenReturn(true);

            consumer.handleClockInEvent(event);

            // Pastikan TIDAK ada save kedua & counter duplicates_skipped bertambah!
            verify(attendanceRepository, org.mockito.Mockito.times(1)).save(any(AttendanceRecord.class));
            assertThat(meterRegistry.counter("pulsehr.attendance.kafka.duplicates_skipped").count()).isEqualTo(1.0);
        }
    }

    @Nested
    @DisplayName("OutboxRelayScheduler (Transactional Outbox Pattern)")
    class OutboxRelayTests {

        @Test
        @DisplayName("should publish PENDING outbox event to Kafka and transition status to PUBLISHED")
        void shouldRelayPendingOutboxEvent() {
            OutboxEvent pending = OutboxEvent.pending(
                    "PAYROLL_RUN", "10", "PAYROLL_COMPLETED",
                    "payroll.completed.v1", "2026-12", "{\"id\":10}", FIXED_NOW
            );
            when(outboxEventRepository.findByStatusOrderByCreatedAtAsc(eq(OutboxEventStatus.PENDING), any(Pageable.class)))
                    .thenReturn(List.of(pending));
            when(kafkaTemplate.send("payroll.completed.v1", "2026-12", "{\"id\":10}"))
                    .thenReturn(CompletableFuture.completedFuture(null));

            OutboxRelayScheduler scheduler = new OutboxRelayScheduler(outboxEventRepository, kafkaTemplate, fixedClock, 50);

            int count = scheduler.publishPendingEvents();

            assertThat(count).isEqualTo(1);
            assertThat(pending.getStatus()).isEqualTo(OutboxEventStatus.PUBLISHED);
            assertThat(pending.getPublishedAt()).isEqualTo(FIXED_NOW);
        }

        @Test
        @DisplayName("should increment retryCount and mark FAILED after 5 consecutive Kafka publish failures")
        void shouldMarkFailedAfterMaxRetries() {
            OutboxEvent event = OutboxEvent.pending(
                    "PAYROLL_RUN", "11", "PAYROLL_COMPLETED",
                    "payroll.completed.v1", "2026-12", "{\"id\":11}", FIXED_NOW
            );
            when(outboxEventRepository.findByStatusOrderByCreatedAtAsc(eq(OutboxEventStatus.PENDING), any(Pageable.class)))
                    .thenReturn(List.of(event));
            when(kafkaTemplate.send(anyString(), anyString(), any()))
                    .thenReturn(CompletableFuture.failedFuture(new RuntimeException("Broker offline")));

            OutboxRelayScheduler scheduler = new OutboxRelayScheduler(outboxEventRepository, kafkaTemplate, fixedClock, 50);

            for (int i = 0; i < 5; i++) {
                scheduler.publishPendingEvents();
            }

            assertThat(event.getRetryCount()).isEqualTo(5);
            assertThat(event.getStatus()).isEqualTo(OutboxEventStatus.FAILED);
            assertThat(event.getLastError()).contains("Broker offline");
        }
    }
}
