package com.pulsehr.employee.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.common.exception.ResourceNotFoundException;
import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.repository.EmployeeRepository;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Cache-Aside Service untuk data Employee + Shift di Redis, lengkap dengan 3 pola pertahanan Senior SE:
 * <ol>
 *   <li><b>Cache Stampede (Dogpile) Protection</b> — per-key {@link ReentrantLock} (Single-Flight pattern)
 *       sehingga jika 500 thread masuk bersamaan saat cache kosong/expired untuk key yang sama,
 *       HANYA 1 thread yang menembak PostgreSQL sementara 499 lainnya membaca hasil cache!</li>
 *   <li><b>Cache Avalanche Protection (TTL Jitter)</b> — menambahkan random jitter (0..120 detik) pada
 *       TTL 15 menit agar ribuan key karyawan tidak expired di detik yang persis sama!</li>
 *   <li><b>Circuit Breaker + Graceful Fallback (Resilience4j)</b> — jika Redis mati atau lambat,
 *       circuit terbuka dan traffic langsung fallback ke PostgreSQL tanpa error 500 ke user!</li>
 * </ol>
 *
 * <p><b>TEACHING NOTE (Kenapa pakai {@code ReentrantLock}, BUKAN {@code synchronized}?):</b>
 * Di Java 21, melakukan blocking I/O (seperti query DB / network Redis) di dalam blok {@code synchronized}
 * menyebabkan <b>Virtual Thread Pinning</b> (carrier OS thread terkunci). Dengan {@link ReentrantLock},
 * Virtual Thread bisa di-<i>unmount</i> dengan mulus!
 */
@Service
public class EmployeeCacheService {

    private static final Logger log = LoggerFactory.getLogger(EmployeeCacheService.class);
    private static final String KEY_PREFIX = "pulsehr:employee:profile:";
    private static final long BASE_TTL_SECONDS = 900L; // 15 menit
    private static final long MAX_JITTER_SECONDS = 120L;

    private final StringRedisTemplate redisTemplate;
    private final EmployeeRepository employeeRepository;
    private final ObjectMapper objectMapper;

    /**
     * Per-key lock map untuk mencegah Cache Stampede tanpa memblokir karyawan lain
     * (fine-grained locking per employeeId, bukan global lock!).
     */
    private final ConcurrentHashMap<Long, ReentrantLock> keyLocks = new ConcurrentHashMap<>();

    public EmployeeCacheService(StringRedisTemplate redisTemplate,
                                EmployeeRepository employeeRepository,
                                ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.employeeRepository = employeeRepository;
        this.objectMapper = objectMapper;
    }

    /**
     * Mengambil profil Employee + Shift melalui Cache-Aside (Redis -> fallback PostgreSQL).
     * Dilindungi {@code @CircuitBreaker(name = "redisCache")} agar saat Redis down,
     * kita berhenti membuang waktu menunggu timeout 500ms di setiap request!
     */
    @CircuitBreaker(name = "redisCache", fallbackMethod = "loadDirectlyFromDatabase")
    public Employee getEmployeeWithShift(Long employeeId) {
        String cacheKey = KEY_PREFIX + employeeId;

        // 1. Fast path: coba baca dari Redis (tanpa lock!)
        String cachedJson = redisTemplate.opsForValue().get(cacheKey);
        if (cachedJson != null) {
            return deserialize(cachedJson);
        }

        // 2. Cache MISS: akuisisi per-key ReentrantLock (Single-Flight anti stampede)
        ReentrantLock lock = keyLocks.computeIfAbsent(employeeId, ignored -> new ReentrantLock());
        lock.lock();
        try {
            // Double-checked locking: cek lagi di Redis — siapa tahu thread sebelumnya baru saja mengisinya!
            String recheckedJson = redisTemplate.opsForValue().get(cacheKey);
            if (recheckedJson != null) {
                return deserialize(recheckedJson);
            }

            // 3. Load dari PostgreSQL (1 single JOIN FETCH query)
            Employee employee = fetchFromDbOrThrow(employeeId);

            // 4. Populate Redis dengan TTL + random jitter (anti Cache Avalanche)
            long ttlWithJitter = BASE_TTL_SECONDS + ThreadLocalRandom.current().nextLong(MAX_JITTER_SECONDS);
            String json = serialize(CachedEmployeeProfile.from(employee));
            redisTemplate.opsForValue().set(cacheKey, json, Duration.ofSeconds(ttlWithJitter));

            return employee;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Fallback method untuk Resilience4j Circuit Breaker ketika Redis gagal atau circuit berstatus OPEN.
     * Signature WAJIB sama dengan method asli ditambah parameter {@link Throwable}.
     */
    public Employee loadDirectlyFromDatabase(Long employeeId, Throwable cause) {
        log.warn("Redis cache circuit fallback triggered for employeeId={} (reason: {})",
                employeeId, cause.getMessage());
        return fetchFromDbOrThrow(employeeId);
    }

    /**
     * Cache Invalidation eksplisit: dipanggil setiap kali data Employee/Shift diubah oleh HR Admin.
     */
    public void evict(Long employeeId) {
        try {
            redisTemplate.delete(KEY_PREFIX + employeeId);
        } catch (Exception ex) {
            log.warn("Failed to evict employee cache for id={}: {}", employeeId, ex.getMessage());
        }
    }

    private Employee fetchFromDbOrThrow(Long employeeId) {
        return employeeRepository.findByIdWithShift(employeeId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        ErrorCode.EMPLOYEE_NOT_FOUND,
                        "Employee not found with id: " + employeeId
                ));
    }

    private String serialize(CachedEmployeeProfile profile) {
        try {
            return objectMapper.writeValueAsString(profile);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize CachedEmployeeProfile", ex);
        }
    }

    private Employee deserialize(String json) {
        try {
            return objectMapper.readValue(json, CachedEmployeeProfile.class).toDomainEmployee();
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to deserialize CachedEmployeeProfile", ex);
        }
    }
}
