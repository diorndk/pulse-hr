package com.pulsehr.attendance.api;

import com.pulsehr.attendance.api.dto.AttendanceResponse;
import com.pulsehr.attendance.api.dto.ClockInRequest;
import com.pulsehr.attendance.api.dto.ClockOutRequest;
import com.pulsehr.attendance.service.AttendanceService;
import com.pulsehr.common.security.ClientIpResolver;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

/**
 * REST Controller for synchronous strong-consistency Attendance operations (V1).
 */
@RestController
@RequestMapping("/api/v1/attendance")
public class AttendanceController {

    private final AttendanceService attendanceService;
    private final ClientIpResolver clientIpResolver;

    public AttendanceController(AttendanceService attendanceService, ClientIpResolver clientIpResolver) {
        this.attendanceService = attendanceService;
        this.clientIpResolver = clientIpResolver;
    }

    @PostMapping("/clock-in")
    public ResponseEntity<AttendanceResponse> clockIn(
            @Valid @RequestBody ClockInRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            HttpServletRequest servletRequest
    ) {
        String clientIp = clientIpResolver.resolve(servletRequest);
        AttendanceResponse response = attendanceService.clockIn(request, idempotencyKey, clientIp);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @PostMapping("/break-out")
    public ResponseEntity<AttendanceResponse> breakOut(@Valid @RequestBody ClockOutRequest request) {
        return ResponseEntity.ok(attendanceService.breakOut(request));
    }

    @PostMapping("/break-in")
    public ResponseEntity<AttendanceResponse> breakIn(@Valid @RequestBody ClockOutRequest request) {
        return ResponseEntity.ok(attendanceService.breakIn(request));
    }

    @PostMapping("/clock-out")
    public ResponseEntity<AttendanceResponse> clockOut(@Valid @RequestBody ClockOutRequest request) {
        return ResponseEntity.ok(attendanceService.clockOut(request));
    }

    @GetMapping("/me")
    public ResponseEntity<List<AttendanceResponse>> getMyHistory(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate
    ) {
        return ResponseEntity.ok(attendanceService.getHistory(null, startDate, endDate));
    }

    @GetMapping("/employees/{employeeId}")
    public ResponseEntity<List<AttendanceResponse>> getHistory(
            @PathVariable Long employeeId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate
    ) {
        return ResponseEntity.ok(attendanceService.getHistory(employeeId, startDate, endDate));
    }
}
