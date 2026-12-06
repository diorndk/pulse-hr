package com.pulsehr.common.redis;

import com.pulsehr.employee.service.EmployeeCacheService;
import com.pulsehr.tenant.service.TenantConfigCacheService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.nio.charset.StandardCharsets;

/**
 * Subscribes every application replica to Redis Pub/Sub cache invalidation channels so L1
 * in-memory caches stay coherent across pods when employee profiles or tenant flags change.
 */
@Configuration
@ConditionalOnProperty(name = "pulsehr.redis.pubsub.enabled", havingValue = "true", matchIfMissing = true)
public class RedisCacheInvalidationConfig {

    private static final Logger log = LoggerFactory.getLogger(RedisCacheInvalidationConfig.class);

    @Bean
    public RedisMessageListenerContainer cacheInvalidationListenerContainer(
            RedisConnectionFactory connectionFactory,
            EmployeeCacheService employeeCacheService,
            TenantConfigCacheService tenantConfigCacheService) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.setRecoveryInterval(5_000L);

        container.addMessageListener((message, pattern) -> {
            String key = new String(message.getBody(), StandardCharsets.UTF_8);
            employeeCacheService.evictLocalKey(key);
            log.debug("Evicted local L1 employee cache key={}", key);
        }, new ChannelTopic(EmployeeCacheService.EVICT_CHANNEL));

        container.addMessageListener((message, pattern) -> {
            String rawTenantId = new String(message.getBody(), StandardCharsets.UTF_8);
            try {
                tenantConfigCacheService.evictLocal(Long.parseLong(rawTenantId.trim()));
                log.debug("Evicted local L1 tenant config cache tenantId={}", rawTenantId);
            } catch (NumberFormatException ignored) {
                log.warn("Ignored malformed tenant eviction message: {}", rawTenantId);
            }
        }, new ChannelTopic(TenantConfigCacheService.EVICT_CHANNEL));

        return container;
    }
}
