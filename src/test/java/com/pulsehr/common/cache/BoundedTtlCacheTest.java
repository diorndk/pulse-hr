package com.pulsehr.common.cache;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("BoundedTtlCache (L1 In-Memory Cache)")
class BoundedTtlCacheTest {

    @Test
    @DisplayName("should serve hits, track stats, evict explicitly, and enforce maxEntries bound")
    void shouldBoundSizeAndTrackHits() {
        BoundedTtlCache<String, String> cache = new BoundedTtlCache<>(10, Duration.ofMinutes(5));

        assertThat(cache.get("k1")).isEmpty();
        cache.put("k1", "v1");
        assertThat(cache.get("k1")).contains("v1");
        assertThat(cache.hitCount()).isEqualTo(1);
        assertThat(cache.missCount()).isEqualTo(1);

        cache.evict("k1");
        assertThat(cache.get("k1")).isEmpty();

        for (int i = 0; i < 25; i++) {
            cache.put("key-" + i, "val-" + i);
        }
        assertThat(cache.size()).isLessThanOrEqualTo(10);
    }

    @Test
    @DisplayName("should expire entries after zero TTL")
    void shouldExpireEntries() {
        BoundedTtlCache<String, String> cache = new BoundedTtlCache<>(10, Duration.ZERO);
        cache.put("k1", "v1");
        assertThat(cache.get("k1")).isEmpty();
    }
}
