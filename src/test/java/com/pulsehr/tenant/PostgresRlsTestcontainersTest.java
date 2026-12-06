package com.pulsehr.tenant;

import com.pulsehr.employee.domain.Employee;
import com.pulsehr.employee.domain.EmployeeStatus;
import com.pulsehr.employee.repository.EmployeeRepository;
import com.pulsehr.tenant.context.TenantContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-End PostgreSQL 17 + Flyway V1..V5 + FORCE ROW LEVEL SECURITY verification.
 *
 * <p>{@code disabledWithoutDocker = true} skips gracefully in restricted offline sandboxes while
 * running automatically on developer workstations and CI runners with Docker access.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "pulsehr.kafka.enabled=false",
        "pulsehr.redis.pubsub.enabled=false"
})
@DisplayName("PostgreSQL 17 Flyway Migrations & Fail-Closed Row-Level Security (Testcontainers)")
class PostgresRlsTestcontainersTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("pulsehr_rls_test")
            .withUsername("pulsehr")
            .withPassword("pulsehr_test_pw");

    @DynamicPropertySource
    static void registerPgProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private EmployeeRepository employeeRepository;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Test
    @DisplayName("FORCE RLS + pulsehr_app role should isolate raw findAll() strictly to active TenantContext")
    void shouldEnforceStorageLevelRowLevelSecurityEvenOnUnscopedFindAll() {
        // Seeded employees in V1 belong to tenant 1; tenant 2 has 0 employees initially.
        // Calling unscoped employeeRepository.findAll() (NO WHERE tenant_id = ?) MUST still isolate rows via Postgres RLS!
        List<Employee> tenant1Rows = TenantContext.callWithTenant(1L,
                () -> transactionTemplate.execute(status -> employeeRepository.findAll()));
        List<Employee> tenant2Rows = TenantContext.callWithTenant(2L,
                () -> transactionTemplate.execute(status -> employeeRepository.findAll()));

        assertThat(tenant1Rows).isNotEmpty().allMatch(e -> e.getTenantId().equals(1L));
        assertThat(tenant2Rows).isEmpty();
        assertThat(tenant1Rows).anyMatch(e -> e.getStatus() == EmployeeStatus.ACTIVE && "budi".equals(e.getIdpSubject()));
    }
}
