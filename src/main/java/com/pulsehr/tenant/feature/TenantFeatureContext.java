package com.pulsehr.tenant.feature;

import com.pulsehr.tenant.domain.TenantPlanTier;
import com.pulsehr.tenant.domain.TenantStatus;

import java.util.Map;
import java.util.Optional;

/**
 * Immutable snapshot of a tenant's quotas and active custom features.
 * Cached in L1 (in-memory) + L2 (Redis) so every request evaluates tenant rules with zero DB queries.
 */
public record TenantFeatureContext(
        Long tenantId,
        String tenantCode,
        TenantPlanTier planTier,
        TenantStatus status,
        int rateLimitPerMinute,
        int maxPayrollConcurrency,
        String webhookUrl,
        String webhookSecret,
        String customAttributeSchemaJson,
        Map<String, FeatureConfig> features
) {

    public record FeatureConfig(boolean enabled, String configJson) {
    }

    public static TenantFeatureContext defaultContext(Long tenantId) {
        return new TenantFeatureContext(
                tenantId,
                "DEFAULT",
                TenantPlanTier.ENTERPRISE,
                TenantStatus.ACTIVE,
                300,
                8,
                null,
                null,
                null,
                Map.of(FeatureKey.GEOFENCE_CHECK.name(), new FeatureConfig(true, null))
        );
    }

    public boolean isFeatureEnabled(FeatureKey key, boolean defaultValue) {
        FeatureConfig config = features.get(key.name());
        return config != null ? config.enabled() : defaultValue;
    }

    public Optional<String> getFeatureConfigJson(FeatureKey key) {
        FeatureConfig config = features.get(key.name());
        if (config == null || !config.enabled() || config.configJson() == null || config.configJson().isBlank()) {
            return Optional.empty();
        }
        return Optional.of(config.configJson());
    }
}
