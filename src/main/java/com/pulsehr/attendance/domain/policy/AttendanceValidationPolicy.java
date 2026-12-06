package com.pulsehr.attendance.domain.policy;

import com.pulsehr.tenant.feature.FeatureKey;

import java.util.Optional;

/**
 * Strategy interface for clock-in validation rules.
 *
 * <p>Core policies return {@link Optional#empty()} from {@link #requiredFeature()} and always run.
 * Optional/tenant-customizable policies declare their {@link FeatureKey} so the pipeline activates
 * them dynamically per tenant without {@code if (tenantId == ...)} branching in core services.
 */
public interface AttendanceValidationPolicy {

    void validate(ClockInContext context);

    default Optional<FeatureKey> requiredFeature() {
        return Optional.empty();
    }

    default boolean enabledByDefault() {
        return true;
    }
}
