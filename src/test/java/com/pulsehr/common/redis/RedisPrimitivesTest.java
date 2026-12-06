package com.pulsehr.common.redis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.common.redis.RedisRateLimiter.DualBucketDecision;
import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.domain.EmployeeStatus;
import com.pulsehr.employee.domain.Shift;
import com.pulsehr.employee.repository.EmployeeRepository;
import com.pulsehr.employee.service.EmployeeCacheService;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@SuppressWarnings("unchecked")
@ExtendWith(MockitoExtension.class)
@DisplayName("Tenant-Scoped Redis Primitives, Circuit Breaker Fail-Fast & Fail-Closed Lock")
class RedisPrimitivesTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOps;

    @Mock
    private EmployeeRepository employeeRepository;

    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
    }

    @Nested
    @DisplayName("RedisIdempotencyService + CircuitBreaker")
    class IdempotencyTests {

        @Test
        @DisplayName("should acquire tenant-scoped key atomically and reject duplicate key")
        void shouldAcquireOnceAndRejectDuplicate() {
            when(redisTemplate.opsForValue()).thenReturn(valueOps);
            when(valueOps.setIfAbsent(eq("pulsehr:t:1:idempotency:k1"), eq("IN_PROGRESS"), any(Duration.class)))
                    .thenReturn(true, false);

            RedisIdempotencyService service = new RedisIdempotencyService(redisTemplate);

            assertThat(service.tryAcquire("k1", Duration.ofHours(24))).isTrue();
            assertThat(service.tryAcquire("k1", Duration.ofHours(24))).isFalse();
        }

        @Test
        @DisplayName("should fail-fast with ZERO Redis network calls when redisCache Circuit Breaker is OPEN")
        void shouldFailOpenInstantlyWhenCircuitBreakerIsOpen() {
            CircuitBreakerRegistry registry = CircuitBreakerRegistry.ofDefaults();
            registry.circuitBreaker("redisCache").transitionToOpenState();

            RedisIdempotencyService service = new RedisIdempotencyService(redisTemplate, registry);

            assertThat(service.tryAcquire("k2", Duration.ofHours(24))).isTrue();
            verifyNoInteractions(redisTemplate);
        }
    }

    @Nested
    @DisplayName("RedisRateLimiter (Single & Dual Token Bucket + CircuitBreaker)")
    class RateLimiterTests {

        @Test
        @DisplayName("should allow when Token Bucket Lua returns 1 and block when 0")
        void shouldEnforceLuaRateLimit() {
            when(redisTemplate.execute(any(RedisScript.class), eq(List.of("pulsehr:{t:1}:ratelimit:emp:1")), any(), any(), any(), any()))
                    .thenReturn(1L, 0L);

            RedisRateLimiter limiter = new RedisRateLimiter(redisTemplate);

            assertThat(limiter.isAllowed("emp:1", 5, Duration.ofSeconds(10))).isTrue();
            assertThat(limiter.isAllowed("emp:1", 5, Duration.ofSeconds(10))).isFalse();
        }

        @Test
        @DisplayName("Dual Bucket: should evaluate tenant + employee buckets in 1 RTT and short-circuit when CB is OPEN")
        void shouldEvaluateDualBucketAndShortCircuitWhenCbOpen() {
            CircuitBreakerRegistry registry = CircuitBreakerRegistry.ofDefaults();
            registry.circuitBreaker("redisCache").transitionToOpenState();

            RedisRateLimiter limiter = new RedisRateLimiter(redisTemplate, registry);

            DualBucketDecision decision = limiter.evaluateDualBucket(
                    "tenant:clockin", 300, Duration.ofMinutes(1),
                    "emp:1", 5, Duration.ofSeconds(10)
            );
            assertThat(decision).isEqualTo(DualBucketDecision.ALLOWED);
            verifyNoInteractions(redisTemplate);
        }
    }

    @Nested
    @DisplayName("RedisDistributedLock (Owner-Verified Unlock + Fail-Closed 409 on Outage)")
    class DistributedLockTests {

        @Test
        @DisplayName("should acquire lock, renew lease, and release via Lua script with exact ownerToken")
        void shouldAcquireRenewAndSafeUnlockViaTryWithResources() {
            String expectedKey = "pulsehr:t:1:lock:payroll:2026-12";
            when(redisTemplate.opsForValue()).thenReturn(valueOps);
            when(valueOps.setIfAbsent(eq(expectedKey), anyString(), eq(Duration.ofSeconds(60))))
                    .thenReturn(true);
            when(redisTemplate.execute(any(RedisScript.class), eq(List.of(expectedKey)), anyString(), anyString()))
                    .thenReturn(1L);
            when(redisTemplate.execute(any(RedisScript.class), eq(List.of(expectedKey)), anyString()))
                    .thenReturn(1L);

            RedisDistributedLock lockService = new RedisDistributedLock(redisTemplate);

            String capturedToken;
            try (RedisDistributedLock.LockHandle handle = lockService
                    .tryLock("payroll:2026-12", Duration.ofSeconds(60))
                    .orElseThrow()) {
                capturedToken = handle.getOwnerToken();
                assertThat(capturedToken).isNotBlank();
                assertThat(handle.renew(Duration.ofSeconds(60))).isTrue();
            }

            verify(redisTemplate).execute(any(RedisScript.class), eq(List.of(expectedKey)), eq(capturedToken), eq("60000"));
            verify(redisTemplate).execute(any(RedisScript.class), eq(List.of(expectedKey)), eq(capturedToken));
        }

        @Test
        @DisplayName("Fail-Closed Guarantee: should throw 409 LOCK_ACQUISITION_FAILED (never 500!) when Redis is unreachable")
        void shouldFailClosedWith409WhenRedisDown() {
            when(redisTemplate.opsForValue()).thenThrow(new RedisConnectionFailureException("Redis connection refused"));

            RedisDistributedLock lockService = new RedisDistributedLock(redisTemplate);

            assertThatThrownBy(() -> lockService.tryLock("payroll:2026-12", Duration.ofSeconds(60)))
                    .isInstanceOf(BusinessRuleViolationException.class)
                    .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                    .isEqualTo(ErrorCode.LOCK_ACQUISITION_FAILED);
        }

        @Test
        @DisplayName("should return Optional.empty() when lock is already held by another pod")
        void shouldReturnEmptyWhenLockContended() {
            when(redisTemplate.opsForValue()).thenReturn(valueOps);
            when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(false);

            RedisDistributedLock lockService = new RedisDistributedLock(redisTemplate);

            Optional<RedisDistributedLock.LockHandle> handle = lockService.tryLock("payroll:2026-12", Duration.ofSeconds(60));
            assertThat(handle).isEmpty();
        }
    }

    @Nested
    @DisplayName("EmployeeCacheService (L1 + L2 + Striped Lock Single-Flight)")
    class CacheStampedeTests {

        @Test
        @DisplayName("10 concurrent threads hitting cold cache should query PostgreSQL ONLY ONCE")
        void shouldPreventCacheStampedeWithSingleFlightLock() throws Exception {
            String expectedKey = "pulsehr:t:1:employee:profile:1";
            AtomicReference<String> fakeRedisStore = new AtomicReference<>(null);
            when(redisTemplate.opsForValue()).thenReturn(valueOps);
            when(valueOps.get(expectedKey)).thenAnswer(inv -> fakeRedisStore.get());
            org.mockito.Mockito.doAnswer(inv -> {
                fakeRedisStore.set(inv.getArgument(1));
                return null;
            }).when(valueOps).set(eq(expectedKey), anyString(), any(Duration.class));

            Shift shift = new Shift(1L, "REG", "Regular", LocalTime.of(9, 0), LocalTime.of(18, 0), 15, "Asia/Jakarta");
            Employee emp = new Employee(1L, "EMP-1", "Budi", "budi@pulsehr.local", EmployeeStatus.ACTIVE, shift, new BigDecimal("15000000"));

            CountDownLatch dbEntered = new CountDownLatch(1);
            CountDownLatch allowDbReturn = new CountDownLatch(1);
            when(employeeRepository.findByTenantIdAndIdWithShift(1L, 1L)).thenAnswer(inv -> {
                dbEntered.countDown();
                allowDbReturn.await(5, TimeUnit.SECONDS);
                return Optional.of(emp);
            });

            EmployeeCacheService cacheService = new EmployeeCacheService(redisTemplate, employeeRepository, objectMapper);

            int threads = 10;
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch startGun = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(threads);

            try {
                List<Future<Employee>> futures = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        startGun.await();
                        return cacheService.getEmployeeWithShift(1L);
                    }));
                }

                ready.await(5, TimeUnit.SECONDS);
                startGun.countDown();
                assertThat(dbEntered.await(5, TimeUnit.SECONDS)).isTrue();
                allowDbReturn.countDown();

                for (Future<Employee> f : futures) {
                    assertThat(f.get(5, TimeUnit.SECONDS).getEmployeeCode()).isEqualTo("EMP-1");
                }
            } finally {
                pool.shutdown();
            }

            verify(employeeRepository, times(1)).findByTenantIdAndIdWithShift(1L, 1L);
        }
    }
}
