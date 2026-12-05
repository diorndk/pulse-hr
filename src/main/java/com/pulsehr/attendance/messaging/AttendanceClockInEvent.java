package com.pulsehr.attendance.messaging;

import com.pulsehr.attendance.domain.AttendanceStatus;

import java.time.Instant;
import java.time.LocalDate;

/**
 * Immutable Event Payload yang dikirim ke Kafka topic {@code attendance.clock-in.v1}.
 *
 * <p><b>TEACHING NOTE (Event Schema Design):</b>
 * <ul>
 *   <li>Selalu sertakan {@code eventId} (UUID unik) agar consumer bisa melakukan deduplikasi
 *       (Idempotent Consumer Pattern).</li>
 *   <li>Selalu sertakan {@code correlationId} agar tracing lintas async boundary (HTTP -> Kafka -> Consumer)
 *       tetap tersambung di log!</li>
 *   <li>Gunakan {@code employeeId} sebagai Kafka <b>Message Key</b> (bukan random key!), sehingga semua event
 *       milik karyawan yang sama selalu masuk ke <b>partisi yang sama</b> dan diproses berurutan (FIFO).</li>
 * </ul>
 */
public record AttendanceClockInEvent(
        String eventId,
        Long employeeId,
        LocalDate workDate,
        Instant clockInAt,
        double latitude,
        double longitude,
        AttendanceStatus status,
        int lateMinutes,
        String idempotencyKey,
        String correlationId
) {
}
