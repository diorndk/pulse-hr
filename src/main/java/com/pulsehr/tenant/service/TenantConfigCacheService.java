package com.pulsehr.tenant.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulsehr.common.cache.BoundedTtlCache;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.common.exception.ResourceNotFoundException;
import com.pulsehr.tenant.domain.Tenant;
import com.pulsehr.tenant.domain.TenantFeatureFlag;
import com.pulsehr.tenant.domain.TenantStatus;
import com.pulsehr.tenant.feature.FeatureKey;
import com.pulsehr.tenant.feature.TenantFeatureContext;
import com.pulsehr.tenant.repository.TenantFeatureFlagRepository;
import com.pulsehr.tenant.repository.TenantRepository;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 2-Level Cache (L1 BoundedTtlCache + L2 Redis + Pub/Sub invalidation) for tenant metadata and
 * custom feature flags.
 *
 * <p>Serves hot-path lookups strictly through L1 -> L2 Redis -> PostgreSQL (zero DB hits on cache hit)
 * and fails closed on unknown or suspended tenants.
 */
@Service
public class TenantConfigCacheService {

    private static final Logger log = LoggerFactory.getLogger(TenantConfigCacheService.class);
    public static final String EVICT_CHANNEL = "pulsehr:cache:tenant:evict";
    private static final String REDIS_KEY_PREFIX = "pulsehr:tenant:config:";
    private static final Duration L2_TTL = Duration.ofMinutes(10);

    private final TenantRepository tenantRepository;
    private final TenantFeatureFlagRepository featureFlagRepository;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final CircuitBreakerRegistry circuitBreakerRegistry;
    private final BoundedTtlCache<Long, TenantFeatureContext> l1Cache = new BoundedTtlCache<>(1_000, Duration.ofSeconds(30));

    public TenantConfigCacheService(TenantRepository tenantRepository,
                                    TenantFeatureFlagRepository featureFlagRepository,
                                    StringRedisTemplate redisTemplate,
                                    ObjectMapper objectMapper) {
        this(tenantRepository, featureFlagRepository, redisTemplate, objectMapper, null);
    }

    @Autowired
    public TenantConfigCacheService(TenantRepository tenantRepository,
                                    TenantFeatureFlagRepository featureFlagRepository,
                                    StringRedisTemplate redisTemplate,
                                    ObjectMapper objectMapper,
                                    CircuitBreakerRegistry circuitBreakerRegistry) {
        this.tenantRepository = tenantRepository;
        this.featureFlagRepository = featureFlagRepository;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.circuitBreakerRegistry = circuitBreakerRegistry;
    }

    public TenantFeatureContext getTenantContext(Long tenantId) {
        Optional<TenantFeatureContext> l1Hit = l1Cache.get(tenantId);
        if (l1Hit.isPresent()) {
            return l1Hit.get();
        }

        String redisKey = REDIS_KEY_PREFIX + tenantId;
        try {
            String cachedJson = readRedisWithCircuitBreaker(redisKey);
            if (cachedJson != null) {
                TenantFeatureContext context = objectMapper.readValue(cachedJson, TenantFeatureContext.class);
                l1Cache.put(tenantId, context);
                return context;
            }
        } catch (Exception ex) {
            log.warn("Redis unavailable while reading tenant config for tenantId={}; falling back to DB: {}",
                    tenantId, ex.getMessage());
        }

        TenantFeatureContext loaded = loadFromDatabase(tenantId);
        l1Cache.put(tenantId, loaded);
        try {
            writeRedisWithCircuitBreaker(redisKey, objectMapper.writeValueAsString(loaded));
        } catch (Exception ex) {
            log.warn("Failed to populate Redis L2 cache for tenantId={}: {}", tenantId, ex.getMessage());
        }
        return loaded;
    }

    /**
     * Resolves an active tenant strictly through the L1/L2 cache hierarchy (zero DB query on hit!)
     * and rejects unknown (404) or suspended (403) tenants.
     */
    public TenantFeatureContext getActiveTenant(Long tenantId) {
        TenantFeatureContext context = getTenantContext(tenantId);
        if (context.status() != TenantStatus.ACTIVE) {
            throw new BusinessRuleViolationException(
                    ErrorCode.TENANT_SUSPENDED,
                    "Tenant " + context.tenantCode() + " is suspended"
            );
        }
        return context;
    }

    @Transactional
    public TenantFeatureContext upsertFeatureFlag(Long tenantId, FeatureKey featureKey, boolean enabled, String configJson) {
        if (!tenantRepository.existsById(tenantId)) {
            throw new ResourceNotFoundException(ErrorCode.TENANT_NOT_FOUND, "Tenant not found with id: " + tenantId);
        }
        TenantFeatureFlag flag = featureFlagRepository.findByTenantIdAndFeatureKey(tenantId, featureKey.name())
                .map(existing -> {
                    existing.update(enabled, configJson);
                    return existing;
                })
                .orElseGet(() -> new TenantFeatureFlag(tenantId, featureKey.name(), enabled, configJson));

        featureFlagRepository.save(flag);
        evict(tenantId);
        return getTenantContext(tenantId);
    }

    public void evict(Long tenantId) {
        l1Cache.evict(tenantId);
        try {
            redisTemplate.delete(REDIS_KEY_PREFIX + tenantId);
            redisTemplate.convertAndSend(EVICT_CHANNEL, String.valueOf(tenantId));
        } catch (Exception ex) {
            log.warn("Failed to broadcast tenant cache eviction for tenantId={}: {}", tenantId, ex.getMessage());
        }
    }

    public void evictLocal(Long tenantId) {
        if (tenantId != null) {
            l1Cache.evict(tenantId);
        }
    }

    private String readRedisWithCircuitBreaker(String key) {
        if (circuitBreakerRegistry == null) {
            return redisTemplate.opsForValue().get(key);
        }
        return circuitBreakerRegistry.circuitBreaker("redisCache")
                .executeSupplier(() -> redisTemplate.opsForValue().get(key));
    }

    private void writeRedisWithCircuitBreaker(String key, String value) {
        if (circuitBreakerRegistry == null) {
            redisTemplate.opsForValue().set(key, value, L2_TTL);
            return;
        }
        circuitBreakerRegistry.circuitBreaker("redisCache")
                .executeRunnable(() -> redisTemplate.opsForValue().set(key, value, L2_TTL));
    }

    private TenantFeatureContext loadFromDatabase(Long tenantId) {
        Tenant tenant = tenantRepository.findById(tenantId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        ErrorCode.TENANT_NOT_FOUND,
                        "Tenant not found with id: " + tenantId
                ));

        List<TenantFeatureFlag> flags = featureFlagRepository.findAllByTenantId(tenantId);
        Map<String, TenantFeatureContext.FeatureConfig> featureMap = new HashMap<>();
        for (TenantFeatureFlag flag : flags) {
            featureMap.put(flag.getFeatureKey(), new TenantFeatureContext.FeatureConfig(flag.isEnabled(), flag.getConfigJson()));
        }

        return new TenantFeatureContext(
                tenant.getId(),
                tenant.getCode(),
                tenant.getPlanTier(),
                tenant.getStatus(),
                tenant.getRateLimitPerMinute(),
                tenant.getMaxPayrollConcurrency(),
                tenant.getWebhookUrl(),
                tenant.getWebhookSecret(),
                tenant.getCustomAttributeSchemaJson(),
                Map.copyOf(featureMap)
        );
    }
}
