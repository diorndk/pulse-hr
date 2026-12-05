package com.pulsehr.payroll.domain;

/**
 * Mode eksekusi multithreading untuk {@code PayrollBatchEngine}.
 * Memungkinkan perbandingan langsung (benchmark via K6 & test) antara
 * Bounded Platform {@code ThreadPoolExecutor} vs Java 21 {@code Virtual Threads}!
 */
public enum ExecutionMode {
    PLATFORM_THREADS,
    VIRTUAL_THREADS
}
