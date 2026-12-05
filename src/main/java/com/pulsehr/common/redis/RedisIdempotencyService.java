package com.pulsehr.common.redis;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Optional;

/**
 * Atomic Idempotency Guard berbasis Redis ({@code SET key value NX EX ttl}).
 *
 * <p><b>TEACHING NOTE (Atomicity di Distributed Systems):</b>
 * Saat jam 08:00 pagi, jari karyawan mengetuk tombol "Absen Masuk" 3 kali karena jaringan lambat.
 * Jika kita menulis:
 * <pre>{@code
 * if (!redis.hasKey(key)) {      // <-- RACE CONDITION WINDOW!
 *     redis.set(key, "IN_PROGRESS");
 * }
 * }</pre>
 * Dua request dari 2 pod Kubernetes bisa sama-sama melihat {@code hasKey == false}!
 *
 * <p><b>Solusi Atomic:</b> {@code SET key value NX EX ttl} ({@code setIfAbsent}) dijalankan sebagai
 * <b>1 operasi atomik</b> di single-threaded event loop Redis. Hanya TEPAT SATU request yang akan
 * menerima {@code true}!
 *
 * <p><b>Graceful Degradation (Resilience):</b>
 * Jika Redis sedang down, kita melakukan <i>fail-open</i> (log warning dan biarkan request lanjut
 * ke PostgreSQL, karena tabel {@code attendance_records} tetap punya {@code UNIQUE (idempotency_key)}
 * dan {@code UNIQUE (employee_id, work_date)} sebagai pertahanan terakhir!).
 */
@Service
public class RedisIdempotencyService {

    private static final Logger log = LoggerFactory.getLogger(RedisIdempotencyService.class);
    private static final String KEY_PREFIX = "pulsehr:idempotency:";
    private static final String IN_PROGRESS_MARKER = "IN_PROGRESS";

    private final StringRedisTemplate redisTemplate;

    public RedisIdempotencyService(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * Mencoba mengklaim idempotency key secara atomik.
     *
     * @param idempotencyKey kunci unik dari header {@code Idempotency-Key}
     * @param ttl            masa berlaku key (mis. 24 jam)
     * @return {@code true} jika key baru saja diklaim oleh request ini (lanjut proses),
     *         {@code false} jika key sudah pernah dipakai/sedang diproses oleh request lain.
     */
    public boolean tryAcquire(String idempotencyKey, Duration ttl) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return true;
        }
        try {
            Boolean acquired = redisTemplate.opsForValue()
                    .setIfAbsent(KEY_PREFIX + idempotencyKey.trim(), IN_PROGRESS_MARKER, ttl);
            return Boolean.TRUE.equals(acquired);
        } catch (Exception ex) {
            log.warn("Redis unavailable during idempotency check for key={}; falling back to DB constraints. Reason: {}",
                    idempotencyKey, ex.getMessage());
            return true;
        }
    }

    /**
     * Menyimpan hasil akhir (mis. payload JSON atau status COMPLETED) setelah proses sukses.
     */
    public void markCompleted(String idempotencyKey, String serializedResponse, Duration ttl) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return;
        }
        try {
            redisTemplate.opsForValue().set(KEY_PREFIX + idempotencyKey.trim(), serializedResponse, ttl);
        } catch (Exception ex) {
            log.warn("Failed to persist completed idempotency result to Redis for key={}: {}",
                    idempotencyKey, ex.getMessage());
        }
    }

    /**
     * Membaca hasil yang pernah disimpan (jika ada), atau {@code IN_PROGRESS} jika request pertama
     * belum selesai.
     */
    public Optional<String> getExistingValue(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(redisTemplate.opsForValue().get(KEY_PREFIX + idempotencyKey.trim()));
        } catch (Exception ex) {
            log.warn("Redis unavailable reading idempotency key={}: {}", idempotencyKey, ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Menghapus key jika proses gagal karena transient error (agar client boleh retry dengan key yang sama).
     */
    public void releaseOnFailure(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return;
        }
        try {
            redisTemplate.delete(KEY_PREFIX + idempotencyKey.trim());
        } catch (Exception ex) {
            log.warn("Failed to release idempotency key={} on failure: {}", idempotencyKey, ex.getMessage());
        }
    }

    public boolean isInProgressMarker(String value) {
        return IN_PROGRESS_MARKER.equals(value);
    }
}
