package com.pulsehr.common.redis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.domain.EmployeeStatus;
import com.pulsehr.employee.domain.Shift;
import com.pulsehr.employee.repository.EmployeeRepository;
import com.pulsehr.employee.service.EmployeeCacheService;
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
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * DAY 3 LAB: Unit &amp; Concurrency Tests untuk semua primitif Redis:
 * Idempotency (SET NX EX), Rate Limiter (Lua), Distributed Lock (Owner-verified Lua),
 * dan Cache-Aside + Single-Flight Stampede Protection!
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("Day 3: Redis Primitives & Cache Stampede Protection")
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
    @DisplayName("RedisIdempotencyService")
    class IdempotencyTests {

        @Test
        @DisplayName("should acquire new key atomically and reject duplicate key")
        void shouldAcquireOnceAndRejectDuplicate() {
            when(redisTemplate.opsForValue()).thenReturn(valueOps);
            when(valueOps.setIfAbsent(eq("pulsehr:idempotency:k1"), eq("IN_PROGRESS"), any(Duration.class)))
                    .thenReturn(true, false);

            RedisIdempotencyService service = new RedisIdempotencyService(redisTemplate);

            assertThat(service.tryAcquire("k1", Duration.ofHours(24))).isTrue();
            assertThat(service.tryAcquire("k1", Duration.ofHours(24))).isFalse();
        }

        @Test
        @DisplayName("should fail-open safely when Redis is unreachable (DB unique constraint remains safety net)")
        void shouldFailOpenWhenRedisDown() {
            when(redisTemplate.opsForValue()).thenThrow(new RedisConnectionFailureException("Connection refused"));

            RedisIdempotencyService service = new RedisIdempotencyService(redisTemplate);

            assertThat(service.tryAcquire("k2", Duration.ofHours(24))).isTrue();
        }
    }

    @Nested
    @DisplayName("RedisRateLimiter")
    class RateLimiterTests {

        @Test
        @DisplayName("should allow when Lua script returns 1 and block when Lua script returns 0")
        void shouldEnforceLuaRateLimit() {
            when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any()))
                    .thenReturn(1L, 0L);

            RedisRateLimiter limiter = new RedisRateLimiter(redisTemplate);

            assertThat(limiter.isAllowed("emp:1", 5, Duration.ofSeconds(10))).isTrue();
            assertThat(limiter.isAllowed("emp:1", 5, Duration.ofSeconds(10))).isFalse();
        }
    }

    @Nested
    @DisplayName("RedisDistributedLock")
    class DistributedLockTests {

        @Test
        @DisplayName("should acquire lock and release safely via Lua script with exact ownerToken in try-with-resources")
        void shouldAcquireAndSafeUnlockViaTryWithResources() {
            when(redisTemplate.opsForValue()).thenReturn(valueOps);
            when(valueOps.setIfAbsent(eq("pulsehr:lock:payroll:2026-12"), anyString(), eq(Duration.ofSeconds(60))))
                    .thenReturn(true);
            when(redisTemplate.execute(any(RedisScript.class), eq(List.of("pulsehr:lock:payroll:2026-12")), anyString()))
                    .thenReturn(1L);

            RedisDistributedLock lockService = new RedisDistributedLock(redisTemplate);

            String capturedToken;
            try (RedisDistributedLock.LockHandle handle = lockService
                    .tryLock("payroll:2026-12", Duration.ofSeconds(60))
                    .orElseThrow()) {
                capturedToken = handle.getOwnerToken();
                assertThat(capturedToken).isNotBlank();
            }

            // Pastikan Lua unlock dipanggil dengan ownerToken yang PERSIS sama (anti lock-theft!)
            verify(redisTemplate).execute(
                    any(RedisScript.class),
                    eq(List.of("pulsehr:lock:payroll:2026-12")),
                    eq(capturedToken)
            );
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
    @DisplayName("EmployeeCacheService (Single-Flight Cache Stampede Protection)")
    class CacheStampedeTests {

        @Test
        @DisplayName("10 concurrent threads hitting cold cache should query PostgreSQL ONLY ONCE!")
        void shouldPreventCacheStampedeWithSingleFlightLock() throws Exception {
            // Arrange: simulasikan in-memory Redis store sederhana
            AtomicReference<String> fakeRedisStore = new AtomicReference<>(null);
            when(redisTemplate.opsForValue()).thenReturn(valueOps);
            when(valueOps.get("pulsehr:employee:profile:1")).thenAnswer(inv -> fakeRedisStore.get());
            org.mockito.Mockito.doAnswer(inv -> {
                fakeRedisStore.set(inv.getArgument(1));
                return null;
            }).when(valueOps).set(eq("pulsehr:employee:profile:1"), anyString(), any(Duration.class));

            Shift shift = new Shift(1L, "REG", "Regular", LocalTime.of(9, 0), LocalTime.of(18, 0), 15, "Asia/Jakarta");
            Employee emp = new Employee(1L, "EMP-1", "Budi", "budi@pulsehr.local", EmployeeStatus.ACTIVE, shift, new BigDecimal("15000000"));
            when(employeeRepository.findByIdWithShift(1L)).thenAnswer(inv -> {
                Thread.sleep(50); // Simulasi latensi query DB 50ms saat stampede!
                return Optional.of(emp);
            });

            EmployeeCacheService cacheService = new EmployeeCacheService(redisTemplate, employeeRepository, objectMapper);

            int threads = 10;
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch startGun = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(threads);

            try {
                List<Future<Employee>> futures = new java.util.ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        startGun.await();
                        return cacheService.getEmployeeWithShift(1L);
                    }));
                }

                ready.await();
                startGun.countDown();

                for (Future<Employee> f : futures) {
                    assertThat(f.get().getEmployeeCode()).isEqualTo("EMP-1");
                }
            } finally {
                pool.shutdown();
            }

            // BUKTI SINGLE-FLIGHT: Dari 10 thread serentak pada cache kosong, DB hanya di-hit TEPAT 1 KALI!
            verify(employeeRepository, times(1)).findByIdWithShift(1L);
        }

        @Test
        @DisplayName("fallback method loadDirectlyFromDatabase should serve traffic seamlessly when Redis circuit opens")
        void shouldFallbackToDatabaseWhenRedisDown() {
            Shift shift = new Shift(1L, "REG", "Regular", LocalTime.of(9, 0), LocalTime.of(18, 0), 15, "Asia/Jakarta");
            Employee emp = new Employee(1L, "EMP-1", "Budi", "budi@pulsehr.local", EmployeeStatus.ACTIVE, shift, new BigDecimal("15000000"));
            when(employeeRepository.findByIdWithShift(1L)).thenReturn(Optional.of(emp));

            EmployeeCacheService cacheService = new EmployeeCacheService(redisTemplate, employeeRepository, objectMapper);

            Employee result = cacheService.loadDirectlyFromDatabase(1L, new RedisConnectionFailureException("Redis down"));
            assertThat(result.getEmployeeCode()).isEqualTo("EMP-1");
        }
    }
}
