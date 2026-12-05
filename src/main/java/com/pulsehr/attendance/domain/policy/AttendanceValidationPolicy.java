package com.pulsehr.attendance.domain.policy;

/**
 * Strategy Pattern interface untuk aturan validasi sebelum karyawan diizinkan clock-in.
 *
 * <p><b>TEACHING NOTE (SOLID — Open/Closed Principle & Strategy Pattern):</b>
 * Daripada menumpuk 10 blok {@code if/else} panjang di dalam {@code AttendanceService.clockIn()},
 * setiap aturan bisnis dipecah menjadi satu class policy yang kecil, fokus (Single Responsibility),
 * dan mudah di-unit test secara terpisah!
 *
 * <p><b>Keuntungan di Production & Interview:</b>
 * <ul>
 *   <li>Menambah aturan baru (mis. Face Recognition Check atau Office Wi-Fi Check) cukup
 *       membuat 1 class baru bertanda {@code @Component} — <b>nol perubahan</b> di {@code AttendanceService}!</li>
 *   <li>Spring secara otomatis menyuntikkan {@code List<AttendanceValidationPolicy>} sesuai
 *       urutan {@code @Order}, sehingga validasi termurah (status karyawan) selalu jalan lebih dulu
 *       sebelum validasi berat (fail-fast).</li>
 * </ul>
 */
public interface AttendanceValidationPolicy {

    /**
     * Memvalidasi context clock-in. Harus melempar {@code BusinessRuleViolationException}
     * jika aturan dilanggar.
     */
    void validate(ClockInContext context);
}
