package com.pulsehr.common.exception;

/**
 * Dilempar ketika entity/resource yang diminta tidak ditemukan.
 */
public class ResourceNotFoundException extends DomainException {

    public ResourceNotFoundException(ErrorCode errorCode, String message) {
        super(errorCode, message);
    }
}
