package com.pulsehr.attendance.domain.policy;

import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Policy #1 (Urutan paling awal — {@code @Order(1)}): Memastikan karyawan berstatus ACTIVE.
 *
 * <p><b>TEACHING NOTE (Fail-Fast Ordering):</b>
 * Selalu jalankan validasi termurah (in-memory boolean check, ~nanodetik) terlebih dahulu
 * sebelum menjalankan kalkulasi trigonometri geofence atau panggilan external service!
 */
@Component
@Order(1)
public class ActiveEmployeePolicy implements AttendanceValidationPolicy {

    @Override
    public void validate(ClockInContext context) {
        if (!context.employee().isEligibleForAttendance()) {
            throw new BusinessRuleViolationException(
                    ErrorCode.EMPLOYEE_NOT_ACTIVE,
                    "Employee " + context.employee().getEmployeeCode()
                            + " is not active (current status: " + context.employee().getStatus() + ")"
            );
        }
    }
}
