package com.pulsehr.tenant;

import com.pulsehr.attendance.domain.AttendanceRecord;
import com.pulsehr.attendance.domain.AttendanceStatus;
import com.pulsehr.attendance.repository.AttendanceRepository;
import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.domain.EmployeeStatus;
import com.pulsehr.employee.domain.Shift;
import com.pulsehr.employee.repository.EmployeeRepository;
import com.pulsehr.employee.repository.ShiftRepository;
import com.pulsehr.tenant.context.TenantContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies strict multi-tenant data isolation at the JPA repository layer:
 * 1. Two companies can use the exact same shift code, employee code, email, and idempotency key.
 * 2. Tenant A cannot read Tenant B's employees, attendance records, or keyset payroll chunks.
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@DisplayName("Multi-Tenant Data Isolation & Keyset Pagination")
class MultiTenantIsolationTest {

    @Autowired
    private ShiftRepository shiftRepository;

    @Autowired
    private EmployeeRepository employeeRepository;

    @Autowired
    private AttendanceRepository attendanceRepository;

    private Employee tenantAEmployee;
    private Employee tenantBEmployee;

    @BeforeEach
    void setUp() {
        attendanceRepository.deleteAll();
        employeeRepository.deleteAll();
        shiftRepository.deleteAll();

        // Both Tenant 1 and Tenant 2 use the EXACT same shift code, employee code, and email!
        Shift shiftA = shiftRepository.save(new Shift(
                null, 1L, "REGULAR", "Regular Shift", LocalTime.of(9, 0), LocalTime.of(18, 0), 15, "Asia/Jakarta"
        ));
        Shift shiftB = shiftRepository.save(new Shift(
                null, 2L, "REGULAR", "Regular Shift", LocalTime.of(9, 0), LocalTime.of(18, 0), 15, "Asia/Jakarta"
        ));

        tenantAEmployee = employeeRepository.save(new Employee(
                null, 1L, "EMP-001", "Alice (Company A)", "hr@shared-domain.test",
                EmployeeStatus.ACTIVE, shiftA, new BigDecimal("15000000.00"), "{\"department\":\"Engineering\"}"
        ));
        tenantBEmployee = employeeRepository.save(new Employee(
                null, 2L, "EMP-001", "Bob (Company B)", "hr@shared-domain.test",
                EmployeeStatus.ACTIVE, shiftB, new BigDecimal("20000000.00"), "{\"badgeNumber\":\"ACME-99\"}"
        ));
    }

    @Test
    @DisplayName("should isolate employee lookups and prevent cross-tenant access")
    void shouldIsolateEmployeesAcrossTenants() {
        assertThat(employeeRepository.findByTenantIdAndIdWithShift(1L, tenantAEmployee.getId())).isPresent();
        assertThat(employeeRepository.findByTenantIdAndIdWithShift(1L, tenantBEmployee.getId())).isEmpty();
        assertThat(employeeRepository.findByTenantIdAndIdWithShift(2L, tenantAEmployee.getId())).isEmpty();
        assertThat(employeeRepository.findByTenantIdAndIdWithShift(2L, tenantBEmployee.getId())).isPresent();
    }

    @Test
    @DisplayName("should allow identical idempotency keys across different tenants without collision")
    void shouldAllowSameIdempotencyKeyAcrossDifferentTenants() {
        LocalDate date = LocalDate.of(2026, 12, 10);
        Instant now = Instant.parse("2026-12-10T02:00:00Z");

        attendanceRepository.saveAndFlush(AttendanceRecord.clockIn(
                1L, tenantAEmployee.getId(), date, now, -6.2, 106.8, AttendanceStatus.ON_TIME, 0, "shared-idem-key"
        ));
        attendanceRepository.saveAndFlush(AttendanceRecord.clockIn(
                2L, tenantBEmployee.getId(), date, now, -6.2, 106.8, AttendanceStatus.ON_TIME, 0, "shared-idem-key"
        ));

        assertThat(attendanceRepository.findByTenantIdAndIdempotencyKey(1L, "shared-idem-key"))
                .get().extracting(AttendanceRecord::getEmployeeId).isEqualTo(tenantAEmployee.getId());
        assertThat(attendanceRepository.findByTenantIdAndIdempotencyKey(2L, "shared-idem-key"))
                .get().extracting(AttendanceRecord::getEmployeeId).isEqualTo(tenantBEmployee.getId());
    }

    @Test
    @DisplayName("should isolate keyset payroll chunks per tenant")
    void shouldIsolateKeysetChunksPerTenant() {
        List<Employee> tenantAChunk = employeeRepository.findChunkByTenantIdAndStatusAfterId(
                1L, EmployeeStatus.ACTIVE, 0L, PageRequest.of(0, 50)
        );
        List<Employee> tenantBChunk = employeeRepository.findChunkByTenantIdAndStatusAfterId(
                2L, EmployeeStatus.ACTIVE, 0L, PageRequest.of(0, 50)
        );

        assertThat(tenantAChunk).extracting(Employee::getFullName).containsExactly("Alice (Company A)");
        assertThat(tenantBChunk).extracting(Employee::getFullName).containsExactly("Bob (Company B)");
    }

    @Test
    @DisplayName("TenantContext.open should restore previous tenant cleanly on close")
    void shouldRestorePreviousTenantScope() {
        try (TenantContext.TenantScope outer = TenantContext.open(10L)) {
            assertThat(TenantContext.currentTenantId()).isEqualTo(10L);
            try (TenantContext.TenantScope inner = TenantContext.open(20L)) {
                assertThat(TenantContext.currentTenantId()).isEqualTo(20L);
            }
            assertThat(TenantContext.currentTenantId()).isEqualTo(10L);
        }
        assertThat(TenantContext.currentTenantIdOrNull()).isNull();
    }
}
