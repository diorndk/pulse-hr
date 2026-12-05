package com.pulsehr.common.exception;

import org.springframework.http.HttpStatus;

/**
 * Katalog terpusat untuk semua error code bisnis di PulseHR.
 *
 * <p><b>TEACHING NOTE (API Design Production-Grade):</b>
 * Gunakan machine-readable {@code code} yang stabil lengkap dengan HTTP status semantik:
 * <ul>
 *   <li>400 BAD_REQUEST: Validasi input/DTO gagal.</li>
 *   <li>404 NOT_FOUND: Resource tidak ada.</li>
 *   <li>409 CONFLICT: Melanggar uniqueness/state/distributed lock (double clock-in, payroll run ganda).</li>
 *   <li>422 UNPROCESSABLE_ENTITY: Format JSON valid, tapi melanggar aturan bisnis (di luar geofence, suspended).</li>
 *   <li>429 TOO_MANY_REQUESTS: Rate limit Redis terlampaui saat spike/burst.</li>
 * </ul>
 */
public enum ErrorCode {
    EMPLOYEE_NOT_FOUND("EMP_NOT_FOUND", HttpStatus.NOT_FOUND),
    ATTENDANCE_NOT_FOUND("ATT_NOT_FOUND", HttpStatus.NOT_FOUND),
    PAYROLL_NOT_FOUND("PAY_NOT_FOUND", HttpStatus.NOT_FOUND),

    EMPLOYEE_NOT_ACTIVE("EMP_NOT_ACTIVE", HttpStatus.UNPROCESSABLE_ENTITY),
    OUTSIDE_GEOFENCE("ATT_OUTSIDE_GEOFENCE", HttpStatus.UNPROCESSABLE_ENTITY),
    TOO_EARLY_TO_CLOCK_IN("ATT_TOO_EARLY_TO_CLOCK_IN", HttpStatus.UNPROCESSABLE_ENTITY),
    INVALID_CLOCK_OUT_TIME("ATT_INVALID_CLOCK_OUT_TIME", HttpStatus.UNPROCESSABLE_ENTITY),

    ALREADY_CLOCKED_IN("ATT_ALREADY_CLOCKED_IN", HttpStatus.CONFLICT),
    ALREADY_CLOCKED_OUT("ATT_ALREADY_CLOCKED_OUT", HttpStatus.CONFLICT),
    IDEMPOTENCY_CONFLICT("COMMON_IDEMPOTENCY_IN_PROGRESS", HttpStatus.CONFLICT),
    LOCK_ACQUISITION_FAILED("COMMON_LOCK_BUSY", HttpStatus.CONFLICT),
    PAYROLL_ALREADY_PROCESSED("PAY_ALREADY_PROCESSED", HttpStatus.CONFLICT),

    RATE_LIMIT_EXCEEDED("COMMON_RATE_LIMIT_EXCEEDED", HttpStatus.TOO_MANY_REQUESTS),
    VALIDATION_ERROR("COMMON_VALIDATION_ERROR", HttpStatus.BAD_REQUEST);

    private final String code;
    private final HttpStatus httpStatus;

    ErrorCode(String code, HttpStatus httpStatus) {
        this.code = code;
        this.httpStatus = httpStatus;
    }

    public String getCode() {
        return code;
    }

    public HttpStatus getHttpStatus() {
        return httpStatus;
    }
}
