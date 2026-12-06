package com.pulsehr.attendance.domain.policy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulsehr.common.config.AttendanceProperties;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.tenant.feature.FeatureKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * Policy #3: Validates GPS distance from the office using Haversine formula.
 *
 * <p>Supports per-tenant coordinate &amp; radius overrides via {@code GEOFENCE_CHECK} feature config,
 * and automatically honors {@code WFH_EXEMPTION} when enabled for the tenant.
 */
@Component
@Order(3)
public class GeofenceValidationPolicy implements AttendanceValidationPolicy {

    private static final Logger log = LoggerFactory.getLogger(GeofenceValidationPolicy.class);
    private static final double EARTH_RADIUS_METERS = 6_371_000.0;
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final AttendanceProperties properties;

    public GeofenceValidationPolicy(AttendanceProperties properties) {
        this.properties = properties;
    }

    @Override
    public Optional<FeatureKey> requiredFeature() {
        return Optional.of(FeatureKey.GEOFENCE_CHECK);
    }

    @Override
    public void validate(ClockInContext context) {
        // WFH Exemption: if tenant enabled WFH_EXEMPTION and employee clocks in as WFH, skip geofence.
        if (context.wfh() && context.tenantFeatures().isFeatureEnabled(FeatureKey.WFH_EXEMPTION, false)) {
            return;
        }

        double officeLat = properties.officeLatitude();
        double officeLon = properties.officeLongitude();
        double maxRadius = properties.allowedRadiusMeters();

        Optional<String> configJson = context.tenantFeatures().getFeatureConfigJson(FeatureKey.GEOFENCE_CHECK);
        if (configJson.isPresent()) {
            try {
                JsonNode node = OBJECT_MAPPER.readTree(configJson.get());
                officeLat = node.path("officeLatitude").asDouble(officeLat);
                officeLon = node.path("officeLongitude").asDouble(officeLon);
                maxRadius = node.path("allowedRadiusMeters").asDouble(maxRadius);
            } catch (Exception ex) {
                log.warn("Invalid GEOFENCE_CHECK JSON config for tenantId={}; using defaults: {}",
                        context.tenantFeatures().tenantId(), ex.getMessage());
            }
        }

        double distanceMeters = calculateDistanceMeters(officeLat, officeLon, context.latitude(), context.longitude());
        if (distanceMeters > maxRadius) {
            throw new BusinessRuleViolationException(
                    ErrorCode.OUTSIDE_GEOFENCE,
                    String.format(
                            "Clock-in location is %.2f meters from office (max allowed: %.2f meters)",
                            distanceMeters,
                            maxRadius
                    )
            );
        }
    }

    public double calculateDistanceMeters(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);

        double sinLat = Math.sin(dLat / 2.0);
        double sinLon = Math.sin(dLon / 2.0);

        double a = (sinLat * sinLat)
                + Math.cos(Math.toRadians(lat1))
                * Math.cos(Math.toRadians(lat2))
                * (sinLon * sinLon);

        double c = 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(1.0 - a));
        return EARTH_RADIUS_METERS * c;
    }
}
