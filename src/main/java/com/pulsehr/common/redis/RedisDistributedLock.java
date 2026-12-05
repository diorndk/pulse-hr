package com.pulsehr.common.redis;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Production-Grade Distributed Lock berbasis Redis ({@code SET NX PX} + <b>Owner-Verified Lua Unlock</b>).
 *
 * <p><b>TEACHING NOTE (Pertanyaan Favorit Interview Senior SE — "Bug Klasik Distributed Lock"):</b>
 * Kenapa saat {@code unlock()} kita TIDAK boleh langsung memanggil {@code redis.delete(lockKey)}?
 *
 * <p><b>Skenario Bencana Tanpa Owner Token:</b>
 * <ol>
 *   <li>Pod A mengunci {@code payroll:2026-12} dengan TTL 30 detik.</li>
 *   <li>Pod A mengalami GC pause selama 35 detik -> Lock di Redis expired otomatis!</li>
 *   <li>Pod B masuk dan berhasil mengunci {@code payroll:2026-12} lalu mulai menghitung gaji.</li>
 *   <li>Pod A bangun dari GC pause, menyelesaikan blok {@code finally}, dan memanggil {@code DEL payroll:2026-12}
 *       -> <b>Pod A BARU SAJA MENGHAPUS LOCK MILIK POD B!</b></li>
 *   <li>Pod C masuk dan menjalankan payroll bersamaan dengan Pod B -> <b>Gaji terbayar ganda!</b></li>
 * </ol>
 *
 * <p><b>Solusi Aman:</b>
 * Setiap caller menyimpan {@code ownerToken} (UUID unik) sebagai value lock, dan saat unlock
 * menjalankan <b>Lua Script atomik</b> yang hanya menghapus key JIKA value di Redis masih sama
 * dengan {@code ownerToken} miliknya!
 */
@Service
public class RedisDistributedLock {

    private static final Logger log = LoggerFactory.getLogger(RedisDistributedLock.class);
    private static final String KEY_PREFIX = "pulsehr:lock:";

    /**
     * Compare-And-Delete atomik dalam Lua:
     * Hanya hapus lock jika pemiliknya masih sama dengan ARGV[1].
     */
    private static final DefaultRedisScript<Long> SAFE_UNLOCK_SCRIPT = new DefaultRedisScript<>(
            """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            else
                return 0
            end
            """,
            Long.class
    );

    private final StringRedisTemplate redisTemplate;

    public RedisDistributedLock(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * Handle lock yang implement {@link AutoCloseable} sehingga bisa dipakai dengan
     * {@code try-with-resources} (mustahil lupa melepaskan lock!).
     */
    public final class LockHandle implements AutoCloseable {
        private final String fullKey;
        private final String ownerToken;

        private LockHandle(String fullKey, String ownerToken) {
            this.fullKey = fullKey;
            this.ownerToken = ownerToken;
        }

        public String getOwnerToken() {
            return ownerToken;
        }

        @Override
        public void close() {
            unlock(fullKey, ownerToken);
        }
    }

    /**
     * Mencoba memperoleh distributed lock secara non-blocking.
     *
     * @param lockName nama resource yang dikunci (mis. {@code payroll:2026-12})
     * @param ttl      batas waktu maksimal lock (mencegah deadlock jika pod mati mendadak)
     * @return {@link Optional} berisi {@link LockHandle} jika berhasil, atau kosong jika sedang dipegang pod lain.
     */
    public Optional<LockHandle> tryLock(String lockName, Duration ttl) {
        String fullKey = KEY_PREFIX + lockName;
        String ownerToken = UUID.randomUUID().toString();

        Boolean acquired = redisTemplate.opsForValue().setIfAbsent(fullKey, ownerToken, ttl);
        if (Boolean.TRUE.equals(acquired)) {
            log.info("Acquired distributed lock key={} token={}", fullKey, ownerToken);
            return Optional.of(new LockHandle(fullKey, ownerToken));
        }

        log.warn("Failed to acquire distributed lock key={} (already held by another worker)", fullKey);
        return Optional.empty();
    }

    /**
     * Melepaskan lock secara aman menggunakan Lua Compare-And-Delete.
     */
    public boolean unlock(String fullKey, String ownerToken) {
        try {
            Long result = redisTemplate.execute(
                    SAFE_UNLOCK_SCRIPT,
                    List.of(fullKey),
                    ownerToken
            );
            boolean released = Long.valueOf(1L).equals(result);
            if (!released) {
                log.warn("Lock key={} was NOT released (either already expired or owned by another worker)", fullKey);
            }
            return released;
        } catch (Exception ex) {
            log.error("Error releasing distributed lock key={}: {}", fullKey, ex.getMessage());
            return false;
        }
    }
}
