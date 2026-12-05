package com.pulsehr.attendance.domain.policy;

import com.pulsehr.common.config.AttendanceProperties;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Policy #3: Memvalidasi koordinat GPS karyawan berada dalam radius geofence kantor
 * menggunakan rumus <b>Haversine</b>.
 *
 * <p><b>TEACHING NOTE (Pure Function & Testability):</b>
 * Perhatikan method {@link #calculateDistanceMeters(double, double, double, double)} bersifat
 * <b>stateless & pure</b> (input sama selalu menghasilkan output sama, tanpa side-effect).
 * Di sistem concurrent high-throughput, stateless component seperti ini 100% <b>thread-safe</b>
 * meskipun menjadi singleton Spring bean yang dipanggil 5.000 thread secara bersamaan!
 */
@Component
@Order(3)
public class GeofenceValidationPolicy implements AttendanceValidationPolicy {

    private static final double EARTH_RADIUS_METERS = 6_371_000.0;

    private final AttendanceProperties properties;

    public GeofenceValidationPolicy(AttendanceProperties properties) {
        this.properties = properties;
    }

    @Override
    public void validate(ClockInContext context) {
        double distanceMeters = calculateDistanceMeters(
                properties.officeLatitude(),
                properties.officeLongitude(),
                context.latitude(),
                context.longitude()
        );

        if (distanceMeters > properties.allowedRadiusMeters()) {
            throw new BusinessRuleViolationException(
                    ErrorCode.OUTSIDE_GEOFENCE,
                    String.format(
                            "Clock-in location is %.2f meters from office (max allowed: %.2f meters)",
                            distanceMeters,
                            properties.allowedRadiusMeters()
                    )
            );
        }
    }

    /**
     * Menghitung jarak garis lengkung permukaan bumi antara dua koordinat GPS (dalam meter)
     * menggunakan Haversine formula.
     */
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
