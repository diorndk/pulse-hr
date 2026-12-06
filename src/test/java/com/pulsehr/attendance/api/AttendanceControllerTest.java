package com.pulsehr.attendance.api;

import com.pulsehr.attendance.api.dto.AttendanceResponse;
import com.pulsehr.attendance.domain.AttendanceStatus;
import com.pulsehr.attendance.service.AttendanceService;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.common.exception.GlobalExceptionHandler;
import com.pulsehr.common.security.SecurityConfig;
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

import java.time.Instant;
import java.time.LocalDate;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = AttendanceController.class)
@Import({GlobalExceptionHandler.class, SecurityConfig.class})
@DisplayName("AttendanceController HTTP & OAuth2 Security Contract")
class AttendanceControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AttendanceService attendanceService;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @Test
    @DisplayName("POST /api/v1/attendance/clock-in -> 401 Unauthorized when no JWT is provided")
    void shouldReturn401WithoutJwt() throws Exception {
        mockMvc.perform(post("/api/v1/attendance/clock-in")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"employeeId": 1, "latitude": -6.200000, "longitude": 106.816666}
                                """))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(attendanceService);
    }

    @Test
    @DisplayName("POST /api/v1/attendance/clock-in -> 201 Created when payload & JWT are valid")
    void shouldReturn201OnValidClockIn() throws Exception {
        AttendanceResponse mockResponse = new AttendanceResponse(
                10L, 1L, LocalDate.of(2026, 12, 3),
                Instant.parse("2026-12-03T02:00:00Z"),
                null,
                AttendanceStatus.ON_TIME,
                0,
                null
        );
        when(attendanceService.clockIn(any(), eq("idem-abc-123"), any())).thenReturn(mockResponse);

        mockMvc.perform(post("/api/v1/attendance/clock-in")
                        .with(jwt().jwt(j -> j.claim("tenant_id", 1L))
                                .authorities(new SimpleGrantedAuthority("ROLE_EMPLOYEE")))
                        .header("Idempotency-Key", "idem-abc-123")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "employeeId": 1,
                                  "latitude": -6.200000,
                                  "longitude": 106.816666
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(10))
                .andExpect(jsonPath("$.status").value("ON_TIME"))
                .andExpect(jsonPath("$.lateMinutes").value(0));
    }

    @Test
    @DisplayName("POST /api/v1/attendance/clock-in -> 400 Bad Request when latitude is out of bounds")
    void shouldReturn400WhenBeanValidationFails() throws Exception {
        mockMvc.perform(post("/api/v1/attendance/clock-in")
                        .with(jwt().jwt(j -> j.claim("tenant_id", 1L))
                                .authorities(new SimpleGrantedAuthority("ROLE_EMPLOYEE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "employeeId": 1,
                                  "latitude": 120.0,
                                  "longitude": 106.816666
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("COMMON_VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors.latitude").exists());

        verifyNoInteractions(attendanceService);
    }

    @Test
    @DisplayName("POST /api/v1/attendance/clock-in -> 422 Unprocessable Entity with RFC 7807 ProblemDetail when outside geofence")
    void shouldReturn422ProblemDetailOnDomainViolation() throws Exception {
        when(attendanceService.clockIn(any(), any(), any()))
                .thenThrow(new BusinessRuleViolationException(
                        ErrorCode.OUTSIDE_GEOFENCE,
                        "Clock-in location is 556.00 meters from office"
                ));

        mockMvc.perform(post("/api/v1/attendance/clock-in")
                        .with(jwt().jwt(j -> j.claim("tenant_id", 1L))
                                .authorities(new SimpleGrantedAuthority("ROLE_EMPLOYEE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "employeeId": 1,
                                  "latitude": -6.205000,
                                  "longitude": 106.816666
                                }
                                """))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.title").value("OUTSIDE_GEOFENCE"))
                .andExpect(jsonPath("$.errorCode").value("ATT_OUTSIDE_GEOFENCE"))
                .andExpect(jsonPath("$.detail").value("Clock-in location is 556.00 meters from office"));
    }

    @Test
    @DisplayName("OPTIONS preflight allows configured frontend origin and rejects untrusted origins")
    void shouldEnforceCorsOriginWhitelistOnPreflight() throws Exception {
        mockMvc.perform(options("/api/v1/attendance/clock-in")
                        .header("Origin", "http://localhost:5173")
                        .header("Access-Control-Request-Method", "POST")
                        .header("Access-Control-Request-Headers", "Authorization, Content-Type, Idempotency-Key"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:5173"));

        mockMvc.perform(options("/api/v1/attendance/clock-in")
                        .header("Origin", "https://untrusted.example")
                        .header("Access-Control-Request-Method", "POST"))
                .andExpect(status().isForbidden());
    }
}
