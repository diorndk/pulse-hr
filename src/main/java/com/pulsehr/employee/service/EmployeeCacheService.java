package com.pulsehr.employee.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulsehr.common.cache.BoundedTtlCache;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.common.exception.ResourceNotFoundException;
import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.repository.EmployeeRepository;
import com.pulsehr.tenant.context.TenantContext;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 2-Level Cache-Aside Service (L1 BoundedTtlCache + L2 Redis) for tenant-scoped Employee + Shift
 * and JWT identity-to-employee resolution.
 */
@Service
public class EmployeeCacheService {

    private static final Logger log = LoggerFactory.getLogger(EmployeeCacheService.class);
    public static final String EVICT_CHANNEL = "pulsehr:cache:employee:evict";
    private static final long BASE_TTL_SECONDS = 900L;
    private static final long MAX_JITTER_SECONDS = 120L;
    private static final int LOCK_STRIPES = 1024;

    private final StringRedisTemplate redisTemplate;
    private final EmployeeRepository employeeRepository;
    private final ObjectMapper objectMapper;
    private final BoundedTtlCache<String, Employee> l1Cache = new BoundedTtlCache<>(2_000, Duration.ofSeconds(30));
    private final BoundedTtlCache<String, Long> identityCache = new BoundedTtlCache<>(2_000, Duration.ofMinutes(5));
    private final ReentrantLock[] lockStripes;

    public EmployeeCacheService(StringRedisTemplate redisTemplate,
                                EmployeeRepository employeeRepository,
                                ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.employeeRepository = employeeRepository;
        this.objectMapper = objectMapper;
        this.lockStripes = new ReentrantLock[LOCK_STRIPES];
        for (int i = 0; i < LOCK_STRIPES; i++) {
            this.lockStripes[i] = new ReentrantLock();
        }
    }

    @CircuitBreaker(name = "redisCache", fallbackMethod = "loadDirectlyFromDatabase")
    public Employee getEmployeeWithShift(Long employeeId) {
        Long tenantId = TenantContext.currentTenantId();
        String cacheKey = buildCacheKey(tenantId, employeeId);

        Optional<Employee> l1Hit = l1Cache.get(cacheKey);
        if (l1Hit.isPresent()) {
            return l1Hit.get();
        }

        String cachedJson = redisTemplate.opsForValue().get(cacheKey);
        if (cachedJson != null) {
            Employee employee = deserialize(cachedJson);
            l1Cache.put(cacheKey, employee);
            return employee;
        }

        ReentrantLock lock = stripeFor(cacheKey);
        lock.lock();
        try {
            Optional<Employee> l1Recheck = l1Cache.get(cacheKey);
            if (l1Recheck.isPresent()) {
                return l1Recheck.get();
            }

            String recheckedJson = redisTemplate.opsForValue().get(cacheKey);
            if (recheckedJson != null) {
                Employee employee = deserialize(recheckedJson);
                l1Cache.put(cacheKey, employee);
                return employee;
            }

            Employee employee = fetchFromDbOrThrow(tenantId, employeeId);

            long ttlWithJitter = BASE_TTL_SECONDS + ThreadLocalRandom.current().nextLong(MAX_JITTER_SECONDS);
            String json = serialize(CachedEmployeeProfile.from(employee));
            redisTemplate.opsForValue().set(cacheKey, json, Duration.ofSeconds(ttlWithJitter));
            l1Cache.put(cacheKey, employee);

            return employee;
        } finally {
            lock.unlock();
        }
    }

    public Employee loadDirectlyFromDatabase(Long employeeId, Throwable cause) {
        Long tenantId = TenantContext.currentTenantId();
        log.warn("Redis cache circuit fallback triggered for tenantId={} employeeId={} (reason: {})",
                tenantId, employeeId, cause.getMessage());
        return fetchFromDbOrThrow(tenantId, employeeId);
    }

    /**
     * Resolves an authenticated JWT user's {@code employeeId} by {@code idpSubject}, {@code preferredUsername},
     * or {@code email}, cached in L1 to avoid repetitive database lookups.
     */
    public Optional<Long> resolveEmployeeIdByIdentity(String subject, String preferredUsername, String email) {
        Long tenantId = TenantContext.currentTenantId();
        String lookupToken = firstNonBlank(preferredUsername, subject, email);
        if (lookupToken == null) {
            return Optional.empty();
        }
        String l1Key = tenantId + ":" + lookupToken.toLowerCase();
        Optional<Long> cached = identityCache.get(l1Key);
        if (cached.isPresent()) {
            return cached;
        }

        Optional<Long> resolved = Optional.empty();
        if (subject != null && !subject.isBlank()) {
            resolved = employeeRepository.findIdByTenantIdAndIdpSubject(tenantId, subject.trim());
        }
        if (resolved.isEmpty() && preferredUsername != null && !preferredUsername.isBlank()) {
            resolved = employeeRepository.findIdByTenantIdAndIdpSubject(tenantId, preferredUsername.trim());
        }
        if (resolved.isEmpty() && email != null && !email.isBlank()) {
            resolved = employeeRepository.findIdByTenantIdAndEmailIgnoreCase(tenantId, email.trim());
        }

        resolved.ifPresent(id -> identityCache.put(l1Key, id));
        return resolved;
    }

    public void evict(Long employeeId) {
        Long tenantId = TenantContext.currentTenantId();
        String cacheKey = buildCacheKey(tenantId, employeeId);
        l1Cache.evict(cacheKey);
        try {
            redisTemplate.delete(cacheKey);
            redisTemplate.convertAndSend(EVICT_CHANNEL, cacheKey);
        } catch (Exception ex) {
            log.warn("Failed to evict employee cache for key={}: {}", cacheKey, ex.getMessage());
        }
    }

    public void evictLocalKey(String cacheKey) {
        if (cacheKey != null) {
            l1Cache.evict(cacheKey);
        }
    }

    static String buildCacheKey(Long tenantId, Long employeeId) {
        return "pulsehr:t:" + tenantId + ":employee:profile:" + employeeId;
    }

    private ReentrantLock stripeFor(String cacheKey) {
        return lockStripes[Math.floorMod(cacheKey.hashCode(), LOCK_STRIPES)];
    }

    private Employee fetchFromDbOrThrow(Long tenantId, Long employeeId) {
        return employeeRepository.findByTenantIdAndIdWithShift(tenantId, employeeId)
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

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.trim();
            }
        }
        return null;
    }
}
