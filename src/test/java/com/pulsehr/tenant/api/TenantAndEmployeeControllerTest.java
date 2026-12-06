package com.pulsehr.tenant.api;

import com.pulsehr.common.exception.GlobalExceptionHandler;
import com.pulsehr.common.security.SecurityConfig;
import com.pulsehr.employee.api.EmployeeController;
import com.pulsehr.employee.api.dto.EmployeeResponse;
import com.pulsehr.employee.api.dto.EmployeeSelfResponse;
import com.pulsehr.employee.domain.EmployeeStatus;
import com.pulsehr.employee.service.EmployeeService;
import com.pulsehr.tenant.api.dto.TenantResponse;
import com.pulsehr.tenant.domain.TenantPlanTier;
import com.pulsehr.tenant.domain.TenantStatus;
import com.pulsehr.tenant.service.TenantConfigCacheService;
import com.pulsehr.tenant.service.TenantProfileService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {TenantAdminController.class, EmployeeController.class})
@Import({GlobalExceptionHandler.class, SecurityConfig.class})
@DisplayName("Tenant & Employee Profile API Contracts, RBAC & Salary Privacy")
class TenantAndEmployeeControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private TenantConfigCacheService tenantConfigCacheService;
    @MockitoBean
    private TenantProfileService tenantProfileService;
    @MockitoBean
    private EmployeeService employeeService;
    @MockitoBean
    private JwtDecoder jwtDecoder;

    @Test
    @DisplayName("POST /api/v1/tenants -> 201 Created for TENANT_ADMIN")
    void shouldCreateTenantForTenantAdmin() throws Exception {
        when(tenantProfileService.createTenant(any())).thenReturn(new TenantResponse(
                3L, "NUSANTARA", "PT Nusantara Digital", TenantPlanTier.ENTERPRISE,
                TenantStatus.ACTIVE, 500, 8, null, "{\"npwp\":\"STRING\"}"
        ));

        mockMvc.perform(post("/api/v1/tenants")
                        .with(jwt().jwt(j -> j.claim("tenant_id", 1L))
                                .authorities(new SimpleGrantedAuthority("ROLE_TENANT_ADMIN")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "NUSANTARA",
                                  "name": "PT Nusantara Digital",
                                  "planTier": "ENTERPRISE",
                                  "rateLimitPerMinute": 500,
                                  "maxPayrollConcurrency": 8,
                                  "customAttributeSchemaJson": "{\\"npwp\\":\\"STRING\\"}"
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value("NUSANTARA"))
                .andExpect(jsonPath("$.status").value("ACTIVE"));
    }

    @Test
    @DisplayName("DELETE /api/v1/tenants/current/profile -> 200 OK with SUSPENDED soft-delete status")
    void shouldSoftDeleteTenantProfile() throws Exception {
        when(tenantProfileService.deactivate(2L)).thenReturn(new TenantResponse(
                2L, "ACME_CORP", "Acme Innovation Ltd", TenantPlanTier.GROWTH,
                TenantStatus.SUSPENDED, 120, 4, null, null
        ));

        mockMvc.perform(delete("/api/v1/tenants/current/profile")
                        .with(jwt().jwt(j -> j.claim("tenant_id", 2L))
                                .authorities(new SimpleGrantedAuthority("ROLE_TENANT_ADMIN"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUSPENDED"));
    }

    @Test
    @DisplayName("Salary Leak Protection: EMPLOYEE gets 403 on /api/v1/employees & /employees/{id}, but 200 without salary on /me")
    void shouldBlockSalaryEndpointsForEmployeeAndServeRedactedSelfProfile() throws Exception {
        mockMvc.perform(get("/api/v1/employees")
                        .with(jwt().jwt(j -> j.claim("tenant_id", 1L))
                                .authorities(new SimpleGrantedAuthority("ROLE_EMPLOYEE"))))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/v1/employees/2")
                        .with(jwt().jwt(j -> j.claim("tenant_id", 1L))
                                .authorities(new SimpleGrantedAuthority("ROLE_EMPLOYEE"))))
                .andExpect(status().isForbidden());

        when(employeeService.getSelfProfile()).thenReturn(new EmployeeSelfResponse(
                1L, 1L, "EMP-001", "Budi Santoso", "budi@pulsehr.local",
                EmployeeStatus.ACTIVE, 1L, "REGULAR_WIB", false, "{}"
        ));

        mockMvc.perform(get("/api/v1/employees/me")
                        .with(jwt().jwt(j -> j.claim("tenant_id", 1L))
                                .authorities(new SimpleGrantedAuthority("ROLE_EMPLOYEE"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.employeeCode").value("EMP-001"))
                .andExpect(jsonPath("$.baseMonthlySalary").doesNotExist());
    }

    @Test
    @DisplayName("POST /api/v1/employees -> 403 Forbidden for standard EMPLOYEE role")
    void shouldForbidEmployeeFromCreatingEmployees() throws Exception {
        mockMvc.perform(post("/api/v1/employees")
                        .with(jwt().jwt(j -> j.claim("tenant_id", 2L))
                                .authorities(new SimpleGrantedAuthority("ROLE_EMPLOYEE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"employeeCode":"E9","fullName":"Test","email":"t@acme.local","shiftId":1,"baseMonthlySalary":10000000}
                                """))
                .andExpect(status().isForbidden());

        verifyNoInteractions(employeeService);
    }

    @Test
    @DisplayName("PUT /api/v1/employees/{id} & DELETE /api/v1/employees/{id} -> 200 OK for HR_ADMIN")
    void shouldUpdateAndSoftDeleteEmployeeForHrAdmin() throws Exception {
        when(employeeService.update(eq(5L), any())).thenReturn(new EmployeeResponse(
                5L, 2L, "EMP-5", "Updated Name", "updated@acme.local",
                EmployeeStatus.ACTIVE, 1L, "REG", new BigDecimal("15000000.00"), "{}"
        ));
        when(employeeService.deactivate(5L)).thenReturn(new EmployeeResponse(
                5L, 2L, "EMP-5", "Updated Name", "updated@acme.local",
                EmployeeStatus.TERMINATED, 1L, "REG", new BigDecimal("15000000.00"), "{}"
        ));

        mockMvc.perform(put("/api/v1/employees/5")
                        .with(jwt().jwt(j -> j.claim("tenant_id", 2L))
                                .authorities(new SimpleGrantedAuthority("ROLE_HR_ADMIN")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fullName":"Updated Name","email":"updated@acme.local","shiftId":1,"baseMonthlySalary":15000000}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fullName").value("Updated Name"));

        mockMvc.perform(delete("/api/v1/employees/5")
                        .with(jwt().jwt(j -> j.claim("tenant_id", 2L))
                                .authorities(new SimpleGrantedAuthority("ROLE_HR_ADMIN"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("TERMINATED"));
    }
}
