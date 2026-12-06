package com.pulsehr.common.redis;

import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.tenant.context.TenantContext;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Production-Grade Distributed Lock backed by Redis ({@code SET NX PX} + Owner-Verified Lua Unlock
 * + Owner-Verified Lua Lease Renewal) with strict <b>fail-closed</b> semantics on Redis failure.
 */
@Service
public class RedisDistributedLock {

    private static final Logger log = LoggerFactory.getLogger(RedisDistributedLock.class);

    private static final DefaultRedisScript<Long> SAFE_UNLOCK_SCRIPT = new DefaultRedisScript<>(
            """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            else
                return 0
            end
            """,
            Long.class
    );

    private static final DefaultRedisScript<Long> SAFE_RENEW_SCRIPT = new DefaultRedisScript<>(
            """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('PEXPIRE', KEYS[1], ARGV[2])
            else
                return 0
            end
            """,
            Long.class
    );

    private final StringRedisTemplate redisTemplate;
    private final CircuitBreakerRegistry circuitBreakerRegistry;

    public RedisDistributedLock(StringRedisTemplate redisTemplate) {
        this(redisTemplate, null);
    }

    @Autowired
    public RedisDistributedLock(StringRedisTemplate redisTemplate,
                                CircuitBreakerRegistry circuitBreakerRegistry) {
        this.redisTemplate = redisTemplate;
        this.circuitBreakerRegistry = circuitBreakerRegistry;
    }

    public class LockHandle implements AutoCloseable {
        private final String fullKey;
        private final String ownerToken;

        private LockHandle(String fullKey, String ownerToken) {
            this.fullKey = fullKey;
            this.ownerToken = ownerToken;
        }

        public String getOwnerToken() {
            return ownerToken;
        }

        public boolean renew(Duration ttl) {
            return renewLease(fullKey, ownerToken, ttl);
        }

        @Override
        public void close() {
            unlock(fullKey, ownerToken);
        }
    }

    /**
     * Attempts to acquire the distributed lock. If Redis is unreachable or the circuit breaker is open,
     * fails closed with {@link ErrorCode#LOCK_ACQUISITION_FAILED} (409) rather than 500 or allowing unsafe execution.
     */
    public Optional<LockHandle> tryLock(String lockName, Duration ttl) {
        String fullKey = buildKey(lockName);
        String ownerToken = UUID.randomUUID().toString();

        Boolean acquired;
        try {
            acquired = executeWithCircuitBreaker(
                    () -> redisTemplate.opsForValue().setIfAbsent(fullKey, ownerToken, ttl)
            );
        } catch (Exception ex) {
            log.error("Distributed lock store unavailable for key={}; failing closed (409): {}", fullKey, ex.getMessage());
            throw new BusinessRuleViolationException(
                    ErrorCode.LOCK_ACQUISITION_FAILED,
                    "Distributed lock service is temporarily unavailable; refusing critical batch execution safely"
            );
        }

        if (Boolean.TRUE.equals(acquired)) {
            log.info("Acquired distributed lock key={} token={}", fullKey, ownerToken);
            return Optional.of(new LockHandle(fullKey, ownerToken));
        }

        log.warn("Failed to acquire distributed lock key={} (already held by another worker)", fullKey);
        return Optional.empty();
    }

    public boolean renewLease(String fullKey, String ownerToken, Duration ttl) {
        try {
            Long result = executeWithCircuitBreaker(() -> redisTemplate.execute(
                    SAFE_RENEW_SCRIPT,
                    List.of(fullKey),
                    ownerToken,
                    String.valueOf(ttl.toMillis())
            ));
            return Long.valueOf(1L).equals(result);
        } catch (Exception ex) {
            log.warn("Error renewing distributed lock key={}: {}", fullKey, ex.getMessage());
            return false;
        }
    }

    public boolean unlock(String fullKey, String ownerToken) {
        try {
            Long result = redisTemplate.execute(
                    SAFE_UNLOCK_SCRIPT,
                    List.of(fullKey),
                    ownerToken
            );
            boolean released = Long.valueOf(1L).equals(result);
            if (!released) {
                log.warn("Lock key={} was NOT released (either already expired or owned by another worker)", fullKey);
            }
            return released;
        } catch (Exception ex) {
            log.error("Error releasing distributed lock key={}: {}", fullKey, ex.getMessage());
            return false;
        }
    }

    private <T> T executeWithCircuitBreaker(Supplier<T> action) {
        if (circuitBreakerRegistry == null) {
            return action.get();
        }
        return circuitBreakerRegistry.circuitBreaker("redisCache").executeSupplier(action);
    }

    private String buildKey(String lockName) {
        return "pulsehr:t:" + TenantContext.currentTenantId() + ":lock:" + lockName;
    }
}
