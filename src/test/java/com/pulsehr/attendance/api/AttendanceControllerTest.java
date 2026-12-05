package com.pulsehr.attendance.api;

import com.pulsehr.attendance.api.dto.AttendanceResponse;
import com.pulsehr.attendance.domain.AttendanceStatus;
import com.pulsehr.attendance.service.AttendanceService;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.common.exception.GlobalExceptionHandler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.LocalDate;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Web Slice Test untuk {@link AttendanceController}.
 *
 * <p><b>TEACHING NOTE ({@code @WebMvcTest} Slice Testing):</b>
 * Kita TIDAK menyalakan database, Hibernate, atau seluruh aplikasi!
 * {@code @WebMvcTest} hanya memuat layer HTTP (Controller, Jackson, Bean Validation, dan
 * {@link GlobalExceptionHandler}) untuk memastikan:
 * <ol>
 *   <li>Routing URL, HTTP method, dan status code (201/400/409/422) sesuai kontrak API.</li>
 *   <li>{@code @Valid} menolak payload invalid SEBELUM menyentuh Service.</li>
 *   <li>Format error RFC 7807 ({@code ProblemDetail}) konsisten saat domain exception terjadi.</li>
 * </ol>
 */
@WebMvcTest(controllers = AttendanceController.class)
@Import(GlobalExceptionHandler.class)
@DisplayName("AttendanceController HTTP Contract")
class AttendanceControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AttendanceService attendanceService;

    @Test
    @DisplayName("POST /api/v1/attendance/clock-in -> 201 Created when payload is valid")
    void shouldReturn201OnValidClockIn() throws Exception {
        // Arrange
        AttendanceResponse mockResponse = new AttendanceResponse(
                10L, 1L, LocalDate.of(2026, 12, 3),
                Instant.parse("2026-12-03T02:00:00Z"),
                null,
                AttendanceStatus.ON_TIME,
                0,
                null
        );
        when(attendanceService.clockIn(any(), eq("idem-abc-123"))).thenReturn(mockResponse);

        // Act & Assert
        mockMvc.perform(post("/api/v1/attendance/clock-in")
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

        // Pastikan service tidak pernah dipanggil jika validasi HTTP gagal
        verifyNoInteractions(attendanceService);
    }

    @Test
    @DisplayName("POST /api/v1/attendance/clock-in -> 422 Unprocessable Entity with RFC 7807 ProblemDetail when outside geofence")
    void shouldReturn422ProblemDetailOnDomainViolation() throws Exception {
        when(attendanceService.clockIn(any(), any()))
                .thenThrow(new BusinessRuleViolationException(
                        ErrorCode.OUTSIDE_GEOFENCE,
                        "Clock-in location is 556.00 meters from office"
                ));

        mockMvc.perform(post("/api/v1/attendance/clock-in")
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
}
