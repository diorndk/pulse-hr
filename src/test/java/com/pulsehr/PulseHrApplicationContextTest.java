package com.pulsehr;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/**
 * Full Spring ApplicationContext wiring smoke test: catches missing @Autowired, ambiguous beans,
 * or misconfigured properties before running against real infrastructure.
 */
@SpringBootTest
@ActiveProfiles("test")
@DisplayName("Full ApplicationContext Wiring Smoke Test")
class PulseHrApplicationContextTest {

    @Test
    @DisplayName("should bootstrap entire Spring Boot ApplicationContext without wiring errors")
    void contextLoads() {
    }
}
