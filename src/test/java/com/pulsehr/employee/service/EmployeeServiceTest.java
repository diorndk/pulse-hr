package com.pulsehr.employee.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.employee.api.dto.CreateEmployeeRequest;
import com.pulsehr.employee.api.dto.EmployeeResponse;
import com.pulsehr.employee.api.dto.UpdateEmployeeRequest;
import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.domain.EmployeeStatus;
import com.pulsehr.employee.domain.Shift;
import com.pulsehr.employee.repository.EmployeeRepository;
import com.pulsehr.employee.repository.ShiftRepository;
import com.pulsehr.tenant.context.TenantContext;
import com.pulsehr.tenant.domain.TenantPlanTier;
import com.pulsehr.tenant.domain.TenantStatus;
import com.pulsehr.tenant.feature.CustomAttributeValidator;
import com.pulsehr.tenant.feature.TenantFeatureContext;
import com.pulsehr.tenant.service.TenantConfigCacheService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("EmployeeService Lifecycle (Create, Update, Soft-Delete & Cache Eviction)")
class EmployeeServiceTest {

    @Mock
    private EmployeeRepository employeeRepository;
    @Mock
    private ShiftRepository shiftRepository;
    @Mock
    private EmployeeCacheService employeeCacheService;
    @Mock
    private TenantConfigCacheService tenantConfigCacheService;

    private EmployeeService employeeService;
    private Shift shift;
    private TenantFeatureContext acmeTenant;

    @BeforeEach
    void setUp() {
        employeeService = new EmployeeService(
                employeeRepository,
                shiftRepository,
                employeeCacheService,
                tenantConfigCacheService,
                new CustomAttributeValidator(new ObjectMapper())
        );
        shift = new Shift(10L, 2L, "REG", "Regular", LocalTime.of(9, 0), LocalTime.of(18, 0), 15, "Asia/Jakarta");
        acmeTenant = new TenantFeatureContext(
                2L, "ACME_CORP", TenantPlanTier.GROWTH, TenantStatus.ACTIVE, 120, 4,
                null, null, "{\"badgeNumber\":\"STRING\",\"remoteEligible\":\"BOOLEAN\"}", Map.of()
        );
    }

    @Test
    @DisplayName("should create employee after validating tenant JSONB custom attribute schema")
    void shouldCreateEmployeeWithValidCustomAttributes() {
        when(tenantConfigCacheService.getActiveTenant(2L)).thenReturn(acmeTenant);
        when(shiftRepository.findByTenantIdAndId(2L, 10L)).thenReturn(Optional.of(shift));
        when(employeeRepository.save(any(Employee.class))).thenAnswer(inv -> inv.getArgument(0));

        EmployeeResponse response = TenantContext.callWithTenant(2L, () -> employeeService.create(
                new CreateEmployeeRequest(
                        "EMP-99", "Dina Putri", "DINA@ACME.LOCAL", 10L,
                        new BigDecimal("16000000.00"), "{\"badgeNumber\":\"ACME-99\",\"remoteEligible\":true}"
                )
        ));

        assertThat(response.tenantId()).isEqualTo(2L);
        assertThat(response.email()).isEqualTo("dina@acme.local");
        assertThat(response.status()).isEqualTo(EmployeeStatus.ACTIVE);
        assertThat(response.customAttributesJson()).contains("ACME-99");
    }

    @Test
    @DisplayName("should reject employee creation when custom attribute violates tenant schema")
    void shouldRejectInvalidCustomAttributes() {
        when(tenantConfigCacheService.getActiveTenant(2L)).thenReturn(acmeTenant);

        assertThatThrownBy(() -> TenantContext.callWithTenant(2L, () -> employeeService.create(
                new CreateEmployeeRequest(
                        "EMP-99", "Dina Putri", "dina@acme.local", 10L,
                        new BigDecimal("16000000.00"), "{\"unknownField\":\"nope\"}"
                )
        )))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_CUSTOM_ATTRIBUTE);

        verifyNoInteractions(employeeRepository);
    }

    @Test
    @DisplayName("should update employee profile and evict L1/L2 cache")
    void shouldUpdateEmployeeAndEvictCache() {
        Employee existing = new Employee(5L, 2L, "EMP-5", "Old Name", "old@acme.local",
                EmployeeStatus.ACTIVE, shift, new BigDecimal("12000000.00"), "{}");

        when(tenantConfigCacheService.getActiveTenant(2L)).thenReturn(acmeTenant);
        when(employeeRepository.findByTenantIdAndIdWithShift(2L, 5L)).thenReturn(Optional.of(existing));
        when(shiftRepository.findByTenantIdAndId(2L, 10L)).thenReturn(Optional.of(shift));
        when(employeeRepository.save(any(Employee.class))).thenAnswer(inv -> inv.getArgument(0));

        EmployeeResponse updated = TenantContext.callWithTenant(2L, () -> employeeService.update(
                5L,
                new UpdateEmployeeRequest("New Name", "new@acme.local", 10L,
                        new BigDecimal("14000000.00"), "{\"badgeNumber\":\"ACME-05\"}")
        ));

        assertThat(updated.fullName()).isEqualTo("New Name");
        assertThat(updated.baseMonthlySalary()).isEqualByComparingTo("14000000.00");
        verify(employeeCacheService).evict(5L);
    }

    @Test
    @DisplayName("should soft-delete employee to TERMINATED and evict cache immediately")
    void shouldSoftDeleteEmployeeAndEvictCache() {
        Employee existing = new Employee(5L, 2L, "EMP-5", "Budi", "budi@acme.local",
                EmployeeStatus.ACTIVE, shift, new BigDecimal("12000000.00"), "{}");

        when(employeeRepository.findByTenantIdAndIdWithShift(2L, 5L)).thenReturn(Optional.of(existing));
        when(employeeRepository.save(any(Employee.class))).thenAnswer(inv -> inv.getArgument(0));

        EmployeeResponse deactivated = TenantContext.callWithTenant(2L, () -> employeeService.deactivate(5L));

        assertThat(deactivated.status()).isEqualTo(EmployeeStatus.TERMINATED);
        assertThat(existing.isEligibleForAttendance()).isFalse();
        verify(employeeCacheService).evict(5L);
    }
}
