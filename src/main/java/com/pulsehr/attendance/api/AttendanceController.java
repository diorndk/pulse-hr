package com.pulsehr.attendance.api;

import com.pulsehr.attendance.api.dto.AttendanceResponse;
import com.pulsehr.attendance.api.dto.ClockInRequest;
import com.pulsehr.attendance.api.dto.ClockOutRequest;
import com.pulsehr.attendance.service.AttendanceService;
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
 * REST Controller untuk endpoint Attendance.
 *
 * <p><b>TEACHING NOTE (Thin Controller Principle):</b>
 * Controller HANYA bertanggung jawab atas HTTP concern: routing, parsing request/header,
 * memicu {@code @Valid}, mendelegasikan ke Service, dan mengembalikan HTTP status code yang tepat.
 * ZERO business logic di sini!
 *
 * <p><b>API Versioning:</b>
 * Selalu gunakan prefix versi ({@code /api/v1/...}) sejak hari pertama agar saat di Hari 4 kita
 * menambahkan endpoint async ({@code /api/v2/attendance/clock-in} -> 202 Accepted via Kafka),
 * client lama tidak pecah.
 */
@RestController
@RequestMapping("/api/v1/attendance")
public class AttendanceController {

    private final AttendanceService attendanceService;

    public AttendanceController(AttendanceService attendanceService) {
        this.attendanceService = attendanceService;
    }

    /**
     * Endpoint Clock-In karyawan.
     * Mendukung header opsional {@code Idempotency-Key} untuk mencegah duplikasi saat client retry.
     */
    @PostMapping("/clock-in")
    public ResponseEntity<AttendanceResponse> clockIn(
            @Valid @RequestBody ClockInRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) {
        AttendanceResponse response = attendanceService.clockIn(request, idempotencyKey);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    /**
     * Endpoint Clock-Out karyawan.
     */
    @PostMapping("/clock-out")
    public ResponseEntity<AttendanceResponse> clockOut(
            @Valid @RequestBody ClockOutRequest request
    ) {
        AttendanceResponse response = attendanceService.clockOut(request);
        return ResponseEntity.ok(response);
    }

    /**
     * Endpoint melihat riwayat absensi karyawan dalam rentang tanggal.
     */
    @GetMapping("/employees/{employeeId}")
    public ResponseEntity<List<AttendanceResponse>> getHistory(
            @PathVariable Long employeeId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate
    ) {
        return ResponseEntity.ok(attendanceService.getHistory(employeeId, startDate, endDate));
    }
}
