package com.pulsehr.attendance.domain.policy;

import com.pulsehr.common.config.AttendanceProperties;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.domain.EmployeeStatus;
import com.pulsehr.employee.domain.Shift;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * Unit test untuk {@link GeofenceValidationPolicy}.
 * Menguji keakuratan rumus Haversine serta validasi di dalam & di luar radius kantor.
 */
@DisplayName("GeofenceValidationPolicy")
class GeofenceValidationPolicyTest {

    // Koordinat kantor: Jakarta Pusat (-6.200000, 106.816666), radius 200 meter
    private final AttendanceProperties properties = new AttendanceProperties(
            -6.200000, 106.816666, 200.0, 120
    );
    private final GeofenceValidationPolicy policy = new GeofenceValidationPolicy(properties);

    private Employee sampleEmployee() {
        Shift shift = new Shift(1L, "REGULAR_WIB", "Regular", LocalTime.of(9, 0), LocalTime.of(18, 0), 15, "Asia/Jakarta");
        return new Employee(1L, "EMP-001", "Budi", "budi@pulsehr.local", EmployeeStatus.ACTIVE, shift, new BigDecimal("15000000"));
    }

    @Test
    @DisplayName("should return 0 meters for identical coordinates")
    void shouldCalculateZeroDistanceForSamePoint() {
        double distance = policy.calculateDistanceMeters(-6.200000, 106.816666, -6.200000, 106.816666);
        assertThat(distance).isCloseTo(0.0, within(0.001));
    }

    @Test
    @DisplayName("should pass validation when employee is within 200m office radius (~111m away)")
    void shouldPassWhenInsideRadius() {
        // 0.001 derajat latitude ~= 111.19 meter (masih < 200m)
        ClockInContext context = new ClockInContext(
                sampleEmployee(),
                LocalDate.of(2026, 12, 3),
                Instant.parse("2026-12-03T02:00:00Z"),
                -6.201000,
                106.816666
        );

        assertThatCode(() -> policy.validate(context)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("should throw OUTSIDE_GEOFENCE when employee is outside 200m radius (~556m away)")
    void shouldRejectWhenOutsideRadius() {
        // 0.005 derajat latitude ~= 556 meter (melebihi 200m)
        ClockInContext context = new ClockInContext(
                sampleEmployee(),
                LocalDate.of(2026, 12, 3),
                Instant.parse("2026-12-03T02:00:00Z"),
                -6.205000,
                106.816666
        );

        assertThatThrownBy(() -> policy.validate(context))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                .isEqualTo(ErrorCode.OUTSIDE_GEOFENCE);
    }
}
