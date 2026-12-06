package com.pulsehr.attendance.api;

import com.pulsehr.attendance.api.dto.AsyncClockInResponse;
import com.pulsehr.attendance.api.dto.AttendanceEventStatusResponse;
import com.pulsehr.attendance.domain.AttendanceStatus;
import com.pulsehr.attendance.domain.PunchType;
import com.pulsehr.attendance.service.AsyncAttendanceService;
import com.pulsehr.common.exception.GlobalExceptionHandler;
import com.pulsehr.common.security.SecurityConfig;
import com.pulsehr.payroll.api.PayrollController;
import com.pulsehr.payroll.api.dto.PayrollRunResponse;
import com.pulsehr.payroll.domain.ExecutionMode;
import com.pulsehr.payroll.domain.PayrollRunStatus;
import com.pulsehr.payroll.service.PayrollBatchEngine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {AttendanceV2Controller.class, PayrollController.class})
@Import({GlobalExceptionHandler.class, SecurityConfig.class})
@DisplayName("V2 Attendance 4-Punch, Async Event Status, OAuth2 RBAC & Zero-Trust Tenant Guard")
class AttendanceV2AndPayrollControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AsyncAttendanceService asyncAttendanceService;

    @MockitoBean
    private PayrollBatchEngine payrollBatchEngine;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @Test
    @DisplayName("POST /api/v2/attendance/punch?type=BREAK_OUT -> 202 Accepted when JWT carries valid tenant_id")
    void shouldAcceptAsyncBreakOutWithValidJwtTenant() throws Exception {
        when(asyncAttendanceService.enqueuePunch(eq(PunchType.BREAK_OUT), any(), eq("idem-break-1"), any()))
                .thenReturn(new AsyncClockInResponse(
                        "evt-break-1", 1L, LocalDate.of(2026, 12, 5),
                        Instant.parse("2026-12-05T05:00:00Z"),
                        AttendanceStatus.ON_BREAK, 0, "BREAK_OUT accepted"
                ));

        mockMvc.perform(post("/api/v2/attendance/punch")
                        .param("type", "BREAK_OUT")
                        .with(jwt().jwt(j -> j.claim("tenant_id", 2L))
                                .authorities(new SimpleGrantedAuthority("ROLE_EMPLOYEE")))
                        .header("Idempotency-Key", "idem-break-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"employeeId": 1, "latitude": -6.2, "longitude": 106.8}
                                """))
                .andExpect(status().isAccepted())
                .andExpect(header().string("X-Tenant-Id", "2"))
                .andExpect(jsonPath("$.eventId").value("evt-break-1"));
    }

    @Test
    @DisplayName("Zero-Trust Guard: should block spoofed X-Tenant-Id header mismatch with 403 AUTH_TENANT_SPOOFING")
    void shouldRejectMismatchedTenantHeaderSpoofingWith403() throws Exception {
        mockMvc.perform(post("/api/v2/attendance/punch")
                        .param("type", "CLOCK_IN")
                        .with(jwt().jwt(j -> j.claim("tenant_id", 2L))
                                .authorities(new SimpleGrantedAuthority("ROLE_EMPLOYEE")))
                        .header("X-Tenant-Id", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"employeeId": 1, "latitude": -6.2, "longitude": 106.8}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("AUTH_TENANT_SPOOFING"));

        verifyNoInteractions(asyncAttendanceService);
    }

    @Test
    @DisplayName("Zero-Trust Guard: should reject JWT without tenant_id claim with 403 TENANT_CONTEXT_MISSING")
    void shouldRejectJwtMissingTenantClaimWith403() throws Exception {
        mockMvc.perform(post("/api/v2/attendance/clock-in")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_EMPLOYEE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"employeeId": 1, "latitude": -6.2, "longitude": 106.8}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("TENANT_CONTEXT_MISSING"));

        verifyNoInteractions(asyncAttendanceService);
    }

    @Test
    @DisplayName("GET /api/v2/attendance/events/{eventId} -> 200 OK with terminal outcome status")
    void shouldReturnAsyncAttendanceEventOutcome() throws Exception {
        when(asyncAttendanceService.getEventStatus("evt-99"))
                .thenReturn(new AttendanceEventStatusResponse(
                        "evt-99", 1L, PunchType.CLOCK_OUT, "REJECTED",
                        "ATT_NOT_FOUND: No existing clock-in found", Instant.parse("2026-12-05T10:00:00Z")
                ));

        mockMvc.perform(get("/api/v2/attendance/events/evt-99")
                        .with(jwt().jwt(j -> j.claim("tenant_id", 1L))
                                .authorities(new SimpleGrantedAuthority("ROLE_EMPLOYEE"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.reason").value("ATT_NOT_FOUND: No existing clock-in found"));
    }

    @Test
    @DisplayName("POST /api/v1/payroll/runs -> 403 Forbidden when EMPLOYEE tries to trigger payroll")
    void shouldForbidEmployeeFromRunningPayroll() throws Exception {
        mockMvc.perform(post("/api/v1/payroll/runs")
                        .with(jwt().jwt(j -> j.claim("tenant_id", 2L))
                                .authorities(new SimpleGrantedAuthority("ROLE_EMPLOYEE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"year": 2026, "month": 12, "executionMode": "VIRTUAL_THREADS"}
                                """))
                .andExpect(status().isForbidden());

        verifyNoInteractions(payrollBatchEngine);
    }

    @Test
    @DisplayName("POST /api/v1/payroll/runs -> 202 Accepted + Location header by default for HR_ADMIN")
    void shouldReturn202AcceptedOnAsyncPayrollRunForHrAdmin() throws Exception {
        when(payrollBatchEngine.triggerMonthlyPayrollAsync(any()))
                .thenReturn(new PayrollRunResponse(
                        77L, 2026, 12, ExecutionMode.VIRTUAL_THREADS, PayrollRunStatus.PROCESSING,
                        50, 0, 0, BigDecimal.ZERO, null,
                        Instant.parse("2026-12-31T10:00:00Z"), null
                ));

        mockMvc.perform(post("/api/v1/payroll/runs")
                        .with(jwt().jwt(j -> j.claim("tenant_id", 2L))
                                .authorities(new SimpleGrantedAuthority("ROLE_HR_ADMIN")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"year": 2026, "month": 12, "executionMode": "VIRTUAL_THREADS"}
                                """))
                .andExpect(status().isAccepted())
                .andExpect(header().string("Location", "/api/v1/payroll/runs/77"))
                .andExpect(jsonPath("$.id").value(77))
                .andExpect(jsonPath("$.status").value("PROCESSING"));
    }

    @Test
    @DisplayName("OptimisticLockingFailureException -> 409 CONCURRENT_MODIFICATION ProblemDetail")
    void shouldMapOptimisticLockingFailureTo409() throws Exception {
        when(payrollBatchEngine.triggerMonthlyPayrollAsync(any()))
                .thenThrow(new ObjectOptimisticLockingFailureException("PayrollRun", 77L));

        mockMvc.perform(post("/api/v1/payroll/runs")
                        .with(jwt().jwt(j -> j.claim("tenant_id", 1L))
                                .authorities(new SimpleGrantedAuthority("ROLE_HR_ADMIN")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"year": 2026, "month": 12}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("COMMON_CONCURRENT_MODIFICATION"));
    }
}
