package com.pulsehr.tenant.api.dto;

import com.pulsehr.tenant.feature.FeatureKey;
import jakarta.validation.constraints.NotNull;

public record UpsertFeatureRequest(
        @NotNull FeatureKey featureKey,
        boolean enabled,
        String configJson
) {
}
