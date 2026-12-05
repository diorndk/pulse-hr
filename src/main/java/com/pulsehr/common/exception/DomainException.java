package com.pulsehr.common.exception;

/**
 * Base class untuk semua domain exception di PulseHR.
 *
 * <p><b>TEACHING NOTE (Exception Hierarchy & Transactional Rollback):</b>
 * Menggunakan {@code RuntimeException} (unchecked) karena:
 * <ol>
 *   <li>Secara default, {@code @Transactional} di Spring <b>hanya melakukan rollback otomatis</b>
 *       untuk {@code RuntimeException} dan {@code Error}, BUKAN checked exception!</li>
 *   <li>Membuat signature method domain tetap bersih tanpa polusi {@code throws ...}.</li>
 * </ol>
 */
public abstract class DomainException extends RuntimeException {

    private final ErrorCode errorCode;

    protected DomainException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }
}
