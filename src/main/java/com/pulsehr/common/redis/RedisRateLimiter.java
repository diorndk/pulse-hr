package com.pulsehr.common.redis;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;

/**
 * Distributed Rate Limiter berbasis <b>Atomic Lua Script</b> di Redis.
 *
 * <p><b>TEACHING NOTE (Kenapa WAJIB pakai Lua Script di Redis?):</b>
 * Bayangkan kamu menulis rate limiter secara naive di Java:
 * <pre>{@code
 * Long count = redis.incr(key);       // Step 1
 * if (count == 1) redis.expire(key);  // Step 2 — BAGAIMANA JIKA POD CRASH DI ANTARA STEP 1 & 2?!
 * }</pre>
 * Jika pod crash setelah Step 1 sebelum Step 2, key tersebut tidak akan pernah punya TTL dan
 * karyawan tersebut akan <b>terblokir selamanya</b>!
 *
 * <p><b>Solusi Production:</b> Redis mengeksekusi Lua Script secara <b>100% atomik</b> (tidak ada
 * command lain yang bisa menyela di tengah script) dalam <b>1 network round-trip</b>!
 */
@Service
public class RedisRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RedisRateLimiter.class);
    private static final String KEY_PREFIX = "pulsehr:ratelimit:";

    /**
     * Lua script atomik:
     * 1. INCR counter pada KEYS[1].
     * 2. Jika nilai == 1 (key baru lahir), langsung pasang PEXPIRE ARGV[1] (milidetik).
     * 3. Kembalikan 1 jika masih <= maxRequests (ARGV[2]), atau 0 jika melebihi batas.
     */
    private static final DefaultRedisScript<Long> FIXED_WINDOW_SCRIPT = new DefaultRedisScript<>(
            """
            local current = redis.call('INCR', KEYS[1])
            if current == 1 then
                redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            if current > tonumber(ARGV[2]) then
                return 0
            end
            return 1
            """,
            Long.class
    );

    private final StringRedisTemplate redisTemplate;

    public RedisRateLimiter(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * Mengecek apakah request untuk {@code subjectKey} (mis. {@code attendance:emp:1})
     * masih berada dalam kuota {@code maxRequests} per {@code window}.
     *
     * @return {@code true} jika diizinkan, {@code false} jika kena rate limit (429 Too Many Requests).
     */
    public boolean isAllowed(String subjectKey, int maxRequests, Duration window) {
        try {
            Long allowed = redisTemplate.execute(
                    FIXED_WINDOW_SCRIPT,
                    List.of(KEY_PREFIX + subjectKey),
                    String.valueOf(window.toMillis()),
                    String.valueOf(maxRequests)
            );
            return Long.valueOf(1L).equals(allowed);
        } catch (Exception ex) {
            // Fail-open agar absensi karyawan tidak lumpuh total hanya karena Redis restart
            log.warn("Redis rate limiter unavailable for subject={}; failing open. Reason: {}",
                    subjectKey, ex.getMessage());
            return true;
        }
    }
}
