package com.pulsehr.attendance.domain.policy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.tenant.feature.FeatureKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/**
 * Policy #4 (Tenant Custom Plugin): Enforces corporate IP whitelisting for companies that enable
 * {@link FeatureKey#IP_WHITELIST_CHECK}. Companies that do not enable this feature incur zero overhead.
 */
@Component
@Order(4)
public class IpWhitelistValidationPolicy implements AttendanceValidationPolicy {

    private static final Logger log = LoggerFactory.getLogger(IpWhitelistValidationPolicy.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @Override
    public Optional<FeatureKey> requiredFeature() {
        return Optional.of(FeatureKey.IP_WHITELIST_CHECK);
    }

    @Override
    public boolean enabledByDefault() {
        return false;
    }

    @Override
    public void validate(ClockInContext context) {
        if (context.wfh() && context.tenantFeatures().isFeatureEnabled(FeatureKey.WFH_EXEMPTION, false)) {
            return;
        }

        Set<String> allowedIps = context.tenantFeatures()
                .getFeatureConfigJson(FeatureKey.IP_WHITELIST_CHECK)
                .map(this::parseAllowedIps)
                .orElse(Set.of());
        if (allowedIps.isEmpty()) {
            return;
        }

        if (context.clientIp() == null || !allowedIps.contains(context.clientIp().trim())) {
            throw new BusinessRuleViolationException(
                    ErrorCode.IP_NOT_WHITELISTED,
                    "Client IP '" + context.clientIp() + "' is not in tenant office IP whitelist"
            );
        }
    }

    private Set<String> parseAllowedIps(String configJson) {
        Set<String> ips = new HashSet<>();
        try {
            JsonNode array = OBJECT_MAPPER.readTree(configJson).path("allowedIps");
            if (array.isArray()) {
                for (JsonNode ipNode : array) {
                    if (ipNode.isTextual()) {
                        ips.add(ipNode.asText().trim());
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("Invalid IP_WHITELIST_CHECK JSON config; skipping IP check: {}", ex.getMessage());
            return Set.of();
        }
        return ips;
    }
}
