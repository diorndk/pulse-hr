package com.pulsehr.tenant.api.dto;

import com.pulsehr.tenant.domain.Tenant;
import com.pulsehr.tenant.domain.TenantPlanTier;
import com.pulsehr.tenant.domain.TenantStatus;

public record TenantResponse(
        Long id,
        String code,
        String name,
        TenantPlanTier planTier,
        TenantStatus status,
        int rateLimitPerMinute,
        int maxPayrollConcurrency,
        String webhookUrl,
        String customAttributeSchemaJson
) {
    public static TenantResponse from(Tenant tenant) {
        return new TenantResponse(
                tenant.getId(),
                tenant.getCode(),
                tenant.getName(),
                tenant.getPlanTier(),
                tenant.getStatus(),
                tenant.getRateLimitPerMinute(),
                tenant.getMaxPayrollConcurrency(),
                tenant.getWebhookUrl(),
                tenant.getCustomAttributeSchemaJson()
        );
    }
}
