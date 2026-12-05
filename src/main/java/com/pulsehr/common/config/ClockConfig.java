package com.pulsehr.common.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * Menyediakan {@link Clock} sebagai Spring Bean.
 *
 * <p><b>TEACHING NOTE (Interview Gold — Deterministic Testing):</b>
 * JANGAN PERNAH memanggil {@code Instant.now()} atau {@code LocalDateTime.now()} langsung
 * di dalam business logic (service/domain)!
 *
 * <p><b>Kenapa cara naive berbahaya?</b>
 * <ol>
 *   <li>Unit test menjadi <i>flaky</i> (lulus saat dijalankan jam 09:00, gagal saat CI/CD jalan jam 23:59).</li>
 *   <li>Mustahil menguji edge case waktu seperti: tepat 1 detik setelah grace period, pergantian hari
 *       (midnight), atau batas akhir bulan payroll (28/29 Feb).</li>
 * </ol>
 *
 * <p><b>Solusi Senior SE:</b>
 * Inject {@link Clock} via constructor. Di production, Spring menyuntikkan {@code Clock.systemUTC()}.
 * Di unit test, kita menyuntikkan {@code Clock.fixed(Instant.parse("..."), ZoneOffset.UTC)} sehingga
 * waktu 100% deterministik dan bisa kita "bekukan" di titik mana pun.
 */
@Configuration
public class ClockConfig {

    /**
     * Menggunakan UTC sebagai sumber kebenaran waktu di seluruh backend.
     * Konversi ke timezone lokal (mis. Asia/Jakarta) hanya dilakukan saat mengevaluasi
     * aturan bisnis berbasis jam shift atau saat menampilkan ke user.
     */
    @Bean
    public Clock systemClock() {
        return Clock.systemUTC();
    }
}
