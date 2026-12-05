package com.pulsehr.attendance.api;

import com.pulsehr.attendance.api.dto.AsyncClockInResponse;
import com.pulsehr.attendance.api.dto.ClockInRequest;
import com.pulsehr.attendance.service.AsyncAttendanceService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * High-Throughput Async Attendance Endpoint (V2 — Redis + Apache Kafka).
 * Mengembalikan {@code 202 Accepted} untuk menangani burst traffic ribuan absen bersamaan di jam 08:00.
 */
@RestController
@RequestMapping("/api/v2/attendance")
public class AttendanceV2Controller {

    private final AsyncAttendanceService asyncAttendanceService;

    public AttendanceV2Controller(AsyncAttendanceService asyncAttendanceService) {
        this.asyncAttendanceService = asyncAttendanceService;
    }

    @PostMapping("/clock-in")
    public ResponseEntity<AsyncClockInResponse> clockInAsync(
            @Valid @RequestBody ClockInRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) {
        AsyncClockInResponse response = asyncAttendanceService.enqueueClockIn(request, idempotencyKey);
        return ResponseEntity.accepted().body(response);
    }
}
