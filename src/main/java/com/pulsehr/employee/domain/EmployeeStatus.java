package com.pulsehr.employee.domain;

/**
 * Status kepegawaian karyawan.
 * Hanya karyawan dengan status {@link #ACTIVE} yang diizinkan melakukan absensi.
 */
public enum EmployeeStatus {
    ACTIVE,
    ON_LEAVE,
    SUSPENDED,
    TERMINATED
}
