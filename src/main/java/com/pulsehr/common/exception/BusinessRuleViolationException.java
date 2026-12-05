package com.pulsehr.common.exception;

/**
 * Dilempar ketika sebuah aksi melanggar aturan bisnis/invariant domain
 * (mis. absen di luar radius kantor, karyawan berstatus SUSPENDED, atau double clock-in).
 */
public class BusinessRuleViolationException extends DomainException {

    public BusinessRuleViolationException(ErrorCode errorCode, String message) {
        super(errorCode, message);
    }
}
