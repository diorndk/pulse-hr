package com.pulsehr.common.redis;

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
import java.util.function.Supplier;

/**
 * Distributed Rate Limiter backed by atomic Redis Token Bucket Lua scripts and protected by
 * Resilience4j Circuit Breaker ({@code redisCache}) so a dead Redis node fails open in microseconds
 * instead of adding multi-second timeout latency to hot endpoints.
 */
@Service
public class RedisRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RedisRateLimiter.class);

    private static final DefaultRedisScript<Long> TOKEN_BUCKET_SCRIPT = new DefaultRedisScript<>(
            """
            local capacity = tonumber(ARGV[1])
            local refillPerMs = tonumber(ARGV[2])
            local nowMs = tonumber(ARGV[3])
            local ttlMs = tonumber(ARGV[4])

            local data = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
            local tokens = tonumber(data[1])
            local lastTs = tonumber(data[2])

            if tokens == nil then
                tokens = capacity
                lastTs = nowMs
            else
                local elapsed = math.max(0, nowMs - lastTs)
                tokens = math.min(capacity, tokens + (elapsed * refillPerMs))
                lastTs = nowMs
            end

            if tokens < 1 then
                redis.call('HSET', KEYS[1], 'tokens', tokens, 'ts', lastTs)
                redis.call('PEXPIRE', KEYS[1], ttlMs)
                return 0
            end

            tokens = tokens - 1
            redis.call('HSET', KEYS[1], 'tokens', tokens, 'ts', lastTs)
            redis.call('PEXPIRE', KEYS[1], ttlMs)
            return 1
            """,
            Long.class
    );

    /**
     * Single-RTT Dual Token Bucket Lua Script (Tenant + Employee quotas evaluated atomically in 1 hop!):
     * Returns 1 if allowed, -1 if tenant bucket exhausted, -2 if employee bucket exhausted.
     * Note: hash tags {@code {t:tenantId}} ensure both keys hash to the same slot on Redis Cluster!
     */
    private static final DefaultRedisScript<Long> DUAL_BUCKET_SCRIPT = new DefaultRedisScript<>(
            """
            local cap1 = tonumber(ARGV[1])
            local ref1 = tonumber(ARGV[2])
            local ttl1 = tonumber(ARGV[3])
            local cap2 = tonumber(ARGV[4])
            local ref2 = tonumber(ARGV[5])
            local ttl2 = tonumber(ARGV[6])
            local nowMs = tonumber(ARGV[7])

            local d1 = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
            local t1 = tonumber(d1[1])
            local ts1 = tonumber(d1[2])
            if t1 == nil then t1 = cap1 else t1 = math.min(cap1, t1 + math.max(0, nowMs - ts1) * ref1) end
            if t1 < 1 then
                redis.call('HSET', KEYS[1], 'tokens', t1, 'ts', nowMs)
                redis.call('PEXPIRE', KEYS[1], ttl1)
                return -1
            end

            local d2 = redis.call('HMGET', KEYS[2], 'tokens', 'ts')
            local t2 = tonumber(d2[1])
            local ts2 = tonumber(d2[2])
            if t2 == nil then t2 = cap2 else t2 = math.min(cap2, t2 + math.max(0, nowMs - ts2) * ref2) end
            if t2 < 1 then
                redis.call('HSET', KEYS[2], 'tokens', t2, 'ts', nowMs)
                redis.call('PEXPIRE', KEYS[2], ttl2)
                return -2
            end

            redis.call('HSET', KEYS[1], 'tokens', t1 - 1, 'ts', nowMs)
            redis.call('PEXPIRE', KEYS[1], ttl1)
            redis.call('HSET', KEYS[2], 'tokens', t2 - 1, 'ts', nowMs)
            redis.call('PEXPIRE', KEYS[2], ttl2)
            return 1
            """,
            Long.class
    );

    public enum DualBucketDecision {
        ALLOWED,
        TENANT_LIMITED,
        SUBJECT_LIMITED
    }

    private final StringRedisTemplate redisTemplate;
    private final CircuitBreakerRegistry circuitBreakerRegistry;

    public RedisRateLimiter(StringRedisTemplate redisTemplate) {
        this(redisTemplate, null);
    }

    @Autowired
    public RedisRateLimiter(StringRedisTemplate redisTemplate,
                            CircuitBreakerRegistry circuitBreakerRegistry) {
        this.redisTemplate = redisTemplate;
        this.circuitBreakerRegistry = circuitBreakerRegistry;
    }

    public boolean isAllowed(String subjectKey, int maxRequests, Duration window) {
        double refillPerMs = (double) maxRequests / Math.max(1L, window.toMillis());
        long ttlMs = Math.max(window.toMillis() * 2, 10_000L);
        String key = "pulsehr:{t:" + TenantContext.currentTenantId() + "}:ratelimit:" + subjectKey;

        try {
            Long allowed = executeWithCircuitBreaker(() -> redisTemplate.execute(
                    TOKEN_BUCKET_SCRIPT,
                    List.of(key),
                    String.valueOf(maxRequests),
                    String.valueOf(refillPerMs),
                    String.valueOf(System.currentTimeMillis()),
                    String.valueOf(ttlMs)
            ));
            return Long.valueOf(1L).equals(allowed);
        } catch (Exception ex) {
            log.warn("Redis rate limiter unavailable/open for key={}; failing open. Reason: {}", key, ex.getMessage());
            return true;
        }
    }

    public DualBucketDecision evaluateDualBucket(String tenantSubject,
                                                 int tenantMax,
                                                 Duration tenantWindow,
                                                 String employeeSubject,
                                                 int employeeMax,
                                                 Duration employeeWindow) {
        Long tenantId = TenantContext.currentTenantId();
        String key1 = "pulsehr:{t:" + tenantId + "}:ratelimit:" + tenantSubject;
        String key2 = "pulsehr:{t:" + tenantId + "}:ratelimit:" + employeeSubject;

        double ref1 = (double) tenantMax / Math.max(1L, tenantWindow.toMillis());
        long ttl1 = Math.max(tenantWindow.toMillis() * 2, 10_000L);
        double ref2 = (double) employeeMax / Math.max(1L, employeeWindow.toMillis());
        long ttl2 = Math.max(employeeWindow.toMillis() * 2, 10_000L);

        try {
            Long code = executeWithCircuitBreaker(() -> redisTemplate.execute(
                    DUAL_BUCKET_SCRIPT,
                    List.of(key1, key2),
                    String.valueOf(tenantMax),
                    String.valueOf(ref1),
                    String.valueOf(ttl1),
                    String.valueOf(employeeMax),
                    String.valueOf(ref2),
                    String.valueOf(ttl2),
                    String.valueOf(System.currentTimeMillis())
            ));
            if (Long.valueOf(-1L).equals(code)) {
                return DualBucketDecision.TENANT_LIMITED;
            }
            if (Long.valueOf(-2L).equals(code)) {
                return DualBucketDecision.SUBJECT_LIMITED;
            }
            return DualBucketDecision.ALLOWED;
        } catch (Exception ex) {
            log.warn("Redis dual-bucket limiter unavailable/open for tenantId={}; failing open: {}",
                    tenantId, ex.getMessage());
            return DualBucketDecision.ALLOWED;
        }
    }

    private <T> T executeWithCircuitBreaker(Supplier<T> action) {
        if (circuitBreakerRegistry == null) {
            return action.get();
        }
        return circuitBreakerRegistry.circuitBreaker("redisCache").executeSupplier(action);
    }
}
