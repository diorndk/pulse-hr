package com.pulsehr.common.exception;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Global exception handler yang menerjemahkan exception menjadi format standar
 * <b>RFC 7807 / RFC 9457 ({@link ProblemDetail})</b>.
 *
 * <p><b>TEACHING NOTE (Security & Observability):</b>
 * <ul>
 *   <li>Controller dan Service TIDAK perlu dipenuhi blok {@code try/catch} yang berulang.</li>
 *   <li>Untuk {@link DomainException}, log cukup di level {@code WARN} (itu error bisnis/client,
 *       bukan bug server — jangan spam alert PagerDuty/Sentry!).</li>
 *   <li>Untuk exception tak terduga ({@code Exception.class}), log stack trace di level {@code ERROR},
 *       tetapi JANGAN pernah membocorkan pesan internal SQL/stack trace ke response client!</li>
 * </ul>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /**
     * Menangani semua exception bisnis terstruktur dari domain layer.
     */
    @ExceptionHandler(DomainException.class)
    public ProblemDetail handleDomainException(DomainException ex) {
        ErrorCode errorCode = ex.getErrorCode();
        log.warn("Domain rule violation [{}]: {}", errorCode.getCode(), ex.getMessage());

        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                errorCode.getHttpStatus(),
                ex.getMessage()
        );
        problem.setTitle(errorCode.name());
        problem.setType(URI.create("https://pulsehr.local/errors/" + errorCode.getCode().toLowerCase()));
        problem.setProperty("errorCode", errorCode.getCode());
        problem.setProperty("timestamp", Instant.now());
        return problem;
    }

    /**
     * Menangani kegagalan Bean Validation (@Valid pada request DTO).
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ProblemDetail handleValidationException(MethodArgumentNotValidException ex) {
        Map<String, String> fieldErrors = ex.getBindingResult().getFieldErrors().stream()
                .collect(Collectors.toMap(
                        FieldError::getField,
                        err -> err.getDefaultMessage() != null ? err.getDefaultMessage() : "Invalid value",
                        (first, second) -> first
                ));

        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.BAD_REQUEST,
                "Request validation failed"
        );
        problem.setTitle("VALIDATION_ERROR");
        problem.setProperty("errorCode", ErrorCode.VALIDATION_ERROR.getCode());
        problem.setProperty("fieldErrors", fieldErrors);
        problem.setProperty("timestamp", Instant.now());
        return problem;
    }

    /**
     * Menangani race condition yang lolos ke level database constraint (mis. unique constraint violation).
     *
     * <p><b>TEACHING NOTE (Concurrency Safety Net):</b>
     * Jika 2 request clock-in masuk bersamaan dalam 1 milidetik, pengecekan {@code existsBy...()} di aplikasi
     * bisa sama-sama mengembalikan {@code false}. Database constraint {@code uq_attendance_employee_work_date}
     * akan menolak insert kedua dan melempar {@link DataIntegrityViolationException}, yang kita ubah menjadi
     * 409 CONFLICT yang bersih untuk client!
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ProblemDetail handleDataIntegrityViolation(DataIntegrityViolationException ex) {
        log.warn("Database integrity conflict detected: {}", ex.getMostSpecificCause().getMessage());

        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.CONFLICT,
                "Resource conflict detected. The operation may have already been processed."
        );
        problem.setTitle("DATA_CONFLICT");
        problem.setProperty("errorCode", ErrorCode.DATA_CONFLICT.getCode());
        problem.setProperty("timestamp", Instant.now());
        return problem;
    }

    @ExceptionHandler(ObjectOptimisticLockingFailureException.class)
    public ProblemDetail handleOptimisticLockingFailure(ObjectOptimisticLockingFailureException ex) {
        log.warn("Optimistic lock conflict detected: {}", ex.getMessage());

        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.CONFLICT,
                "The resource was modified concurrently by another request. Please retry."
        );
        problem.setTitle("CONCURRENT_MODIFICATION");
        problem.setProperty("errorCode", ErrorCode.CONCURRENT_MODIFICATION.getCode());
        problem.setProperty("timestamp", Instant.now());
        return problem;
    }

    /**
     * Fallback handler untuk error tak terduga (bug, DB down, dll).
     */
    @ExceptionHandler(Exception.class)
    public ProblemDetail handleUnexpectedException(Exception ex) {
        log.error("Unhandled internal server error", ex);

        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "An unexpected internal error occurred. Please contact support."
        );
        problem.setTitle("INTERNAL_SERVER_ERROR");
        problem.setProperty("timestamp", Instant.now());
        return problem;
    }
}
