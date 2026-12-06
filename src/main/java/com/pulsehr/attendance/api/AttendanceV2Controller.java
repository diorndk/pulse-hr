package com.pulsehr.attendance.api;

import com.pulsehr.attendance.api.dto.AsyncClockInResponse;
import com.pulsehr.attendance.api.dto.AttendanceEventStatusResponse;
import com.pulsehr.attendance.api.dto.ClockInRequest;
import com.pulsehr.attendance.domain.PunchType;
import com.pulsehr.attendance.service.AsyncAttendanceService;
import com.pulsehr.common.security.ClientIpResolver;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * High-Throughput Async Attendance Endpoint (V2 — Redis + Apache Kafka -> 202 Accepted)
 * with observable terminal event status lookup ({@code GET /api/v2/attendance/events/{eventId}}).
 */
@RestController
@RequestMapping("/api/v2/attendance")
public class AttendanceV2Controller {

    private final AsyncAttendanceService asyncAttendanceService;
    private final ClientIpResolver clientIpResolver;

    public AttendanceV2Controller(AsyncAttendanceService asyncAttendanceService,
                                  ClientIpResolver clientIpResolver) {
        this.asyncAttendanceService = asyncAttendanceService;
        this.clientIpResolver = clientIpResolver;
    }

    @PostMapping("/clock-in")
    public ResponseEntity<AsyncClockInResponse> clockInAsync(
            @Valid @RequestBody ClockInRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            HttpServletRequest servletRequest
    ) {
        String clientIp = clientIpResolver.resolve(servletRequest);
        AsyncClockInResponse response = asyncAttendanceService.enqueuePunch(
                PunchType.CLOCK_IN, request, idempotencyKey, clientIp
        );
        return ResponseEntity.accepted().body(response);
    }

    @PostMapping("/punch")
    public ResponseEntity<AsyncClockInResponse> punchAsync(
            @RequestParam PunchType type,
            @Valid @RequestBody ClockInRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            HttpServletRequest servletRequest
    ) {
        String clientIp = clientIpResolver.resolve(servletRequest);
        AsyncClockInResponse response = asyncAttendanceService.enqueuePunch(
                type, request, idempotencyKey, clientIp
        );
        return ResponseEntity.accepted().body(response);
    }

    @GetMapping("/events/{eventId}")
    public ResponseEntity<AttendanceEventStatusResponse> getEventStatus(@PathVariable String eventId) {
        return ResponseEntity.ok(asyncAttendanceService.getEventStatus(eventId));
    }
}
