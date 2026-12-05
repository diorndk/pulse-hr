package com.pulsehr.attendance.domain.policy;

import com.pulsehr.common.config.AttendanceProperties;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.employee.domain.Shift;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Policy #2: Memastikan karyawan tidak clock-in terlalu dini sebelum window shift dibuka.
 */
@Component
@Order(2)
public class ShiftWindowPolicy implements AttendanceValidationPolicy {

    private final AttendanceProperties properties;

    public ShiftWindowPolicy(AttendanceProperties properties) {
        this.properties = properties;
    }

    @Override
    public void validate(ClockInContext context) {
        Shift shift = context.employee().getShift();
        Instant earliestAllowed = shift.earliestAllowedClockInOn(
                context.workDate(),
                properties.maxEarlyClockInMinutes()
        );

        if (context.clockInAt().isBefore(earliestAllowed)) {
            throw new BusinessRuleViolationException(
                    ErrorCode.TOO_EARLY_TO_CLOCK_IN,
                    "Clock-in is not allowed before " + earliestAllowed
                            + " for shift " + shift.getCode()
            );
        }
    }
}
