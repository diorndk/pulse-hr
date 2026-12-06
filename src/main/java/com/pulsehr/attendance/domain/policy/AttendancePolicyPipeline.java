package com.pulsehr.attendance.domain.policy;

import com.pulsehr.tenant.feature.FeatureKey;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * Dynamic Chain-of-Responsibility pipeline that runs all mandatory policies plus only the
 * custom policies enabled for the active tenant.
 */
@Component
public class AttendancePolicyPipeline {

    private final List<AttendanceValidationPolicy> policies;

    public AttendancePolicyPipeline(List<AttendanceValidationPolicy> policies) {
        this.policies = List.copyOf(policies);
    }

    public void validate(ClockInContext context) {
        for (AttendanceValidationPolicy policy : policies) {
            Optional<FeatureKey> requiredFeature = policy.requiredFeature();
            if (requiredFeature.isPresent()
                    && !context.tenantFeatures().isFeatureEnabled(requiredFeature.get(), policy.enabledByDefault())) {
                continue;
            }
            policy.validate(context);
        }
    }
}
