package com.pulsehr.common.redis;

import com.pulsehr.attendance.domain.PunchType;
import com.pulsehr.tenant.context.TenantContext;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Atomic Idempotency Guard & Async Event Pending-Status Tracker backed by Redis ({@code SET NX EX})
 * and protected by Resilience4j Circuit Breaker ({@code redisCache}) so Redis outages fail-fast
 * in microseconds instead of stalling request threads on socket timeouts.
 */
@Service
public class RedisIdempotencyService {

    private static final Logger log = LoggerFactory.getLogger(RedisIdempotencyService.class);
    private static final String IN_PROGRESS_MARKER = "IN_PROGRESS";

    private final StringRedisTemplate redisTemplate;
    private final CircuitBreakerRegistry circuitBreakerRegistry;

    public RedisIdempotencyService(StringRedisTemplate redisTemplate) {
        this(redisTemplate, null);
    }

    @Autowired
    public RedisIdempotencyService(StringRedisTemplate redisTemplate,
                                   CircuitBreakerRegistry circuitBreakerRegistry) {
        this.redisTemplate = redisTemplate;
        this.circuitBreakerRegistry = circuitBreakerRegistry;
    }

    public record PendingEventMeta(Long employeeId, PunchType punchType) {
    }

    public boolean tryAcquire(String idempotencyKey, Duration ttl) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return true;
        }
        String fullKey = buildIdempotencyKey(idempotencyKey);
        try {
            Boolean acquired = executeWithCircuitBreaker(
                    () -> redisTemplate.opsForValue().setIfAbsent(fullKey, IN_PROGRESS_MARKER, ttl)
            );
            return Boolean.TRUE.equals(acquired);
        } catch (Exception ex) {
            log.warn("Redis unavailable/open during idempotency check for key={}; falling back to DB constraints: {}",
                    idempotencyKey, ex.getMessage());
            return true;
        }
    }

    public void markCompleted(String idempotencyKey, String serializedResponse, Duration ttl) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return;
        }
        String fullKey = buildIdempotencyKey(idempotencyKey);
        try {
            executeWithCircuitBreaker(() -> {
                redisTemplate.opsForValue().set(fullKey, serializedResponse, ttl);
                return null;
            });
        } catch (Exception ex) {
            log.warn("Failed to persist completed idempotency result to Redis for key={}: {}",
                    idempotencyKey, ex.getMessage());
        }
    }

    public Optional<String> getExistingValue(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return Optional.empty();
        }
        String fullKey = buildIdempotencyKey(idempotencyKey);
        try {
            return Optional.ofNullable(executeWithCircuitBreaker(() -> redisTemplate.opsForValue().get(fullKey)));
        } catch (Exception ex) {
            log.warn("Redis unavailable reading idempotency key={}: {}", idempotencyKey, ex.getMessage());
            return Optional.empty();
        }
    }

    public void releaseOnFailure(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return;
        }
        String fullKey = buildIdempotencyKey(idempotencyKey);
        try {
            executeWithCircuitBreaker(() -> redisTemplate.delete(fullKey));
        } catch (Exception ex) {
            log.warn("Failed to release idempotency key={} on failure: {}", idempotencyKey, ex.getMessage());
        }
    }

    public void recordPendingEvent(String eventId, Long employeeId, PunchType punchType, Duration ttl) {
        if (eventId == null || employeeId == null || punchType == null) {
            return;
        }
        String key = buildEventStatusKey(eventId);
        String value = employeeId + ":" + punchType.name();
        try {
            executeWithCircuitBreaker(() -> {
                redisTemplate.opsForValue().set(key, value, ttl);
                return null;
            });
        } catch (Exception ex) {
            log.debug("Skipped Redis pending-event marker for eventId={}: {}", eventId, ex.getMessage());
        }
    }

    public Optional<PendingEventMeta> getPendingEvent(String eventId) {
        if (eventId == null || eventId.isBlank()) {
            return Optional.empty();
        }
        String key = buildEventStatusKey(eventId);
        try {
            String raw = executeWithCircuitBreaker(() -> redisTemplate.opsForValue().get(key));
            if (raw == null || !raw.contains(":")) {
                return Optional.empty();
            }
            String[] parts = raw.split(":", 2);
            return Optional.of(new PendingEventMeta(Long.parseLong(parts[0]), PunchType.valueOf(parts[1])));
        } catch (Exception ex) {
            log.debug("Redis unavailable reading pending event marker eventId={}: {}", eventId, ex.getMessage());
            return Optional.empty();
        }
    }

    public boolean isInProgressMarker(String value) {
        return IN_PROGRESS_MARKER.equals(value);
    }

    private <T> T executeWithCircuitBreaker(Supplier<T> action) {
        if (circuitBreakerRegistry == null) {
            return action.get();
        }
        return circuitBreakerRegistry.circuitBreaker("redisCache").executeSupplier(action);
    }

    private String buildIdempotencyKey(String idempotencyKey) {
        return "pulsehr:t:" + TenantContext.currentTenantId() + ":idempotency:" + idempotencyKey.trim();
    }

    private String buildEventStatusKey(String eventId) {
        return "pulsehr:t:" + TenantContext.currentTenantId() + ":att-event:" + eventId.trim();
    }
}
