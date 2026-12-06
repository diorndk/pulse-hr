package com.pulsehr.tenant.api.dto;

import com.pulsehr.tenant.domain.TenantPlanTier;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;

public record CreateTenantRequest(
        @NotBlank String code,
        @NotBlank String name,
        TenantPlanTier planTier,
        @Positive Integer rateLimitPerMinute,
        @Positive Integer maxPayrollConcurrency,
        String webhookUrl,
        String webhookSecret,
        String customAttributeSchemaJson
) {
}
