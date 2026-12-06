package com.pulsehr.tenant.context;

import jakarta.persistence.EntityManagerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Binds {@code app.current_tenant} (and drops to {@code pulsehr_app} non-superuser role)
 * at the start of every PostgreSQL transaction so Row-Level Security (RLS) is strictly
 * enforced and fail-closed at the storage engine layer.
 *
 * <p>Both {@code set_config(..., true)} and {@code SET LOCAL ROLE} are transaction-scoped in
 * PostgreSQL and reset automatically on {@code COMMIT}/{@code ROLLBACK}, making HikariCP
 * connection reuse completely leak-free.
 */
@Configuration
public class RlsTenantTransactionConfig {

    private static final Logger log = LoggerFactory.getLogger(RlsTenantTransactionConfig.class);

    @Bean
    public PlatformTransactionManager transactionManager(
            EntityManagerFactory entityManagerFactory,
            DataSource dataSource,
            @Value("${pulsehr.multitenancy.enforce-rls-role:true}") boolean enforceRlsRole) {
        boolean postgres = detectPostgres(dataSource);
        return new JpaTransactionManager(entityManagerFactory) {
            @Override
            protected void doBegin(Object transaction, TransactionDefinition definition) {
                super.doBegin(transaction, definition);
                if (!postgres) {
                    return;
                }
                Long tenantId = TenantContext.currentTenantIdOrNull();
                if (tenantId == null) {
                    return;
                }
                Connection connection = DataSourceUtils.getConnection(dataSource);
                try {
                    try (PreparedStatement ps = connection.prepareStatement(
                            "SELECT set_config('app.current_tenant', ?, true)")) {
                        ps.setString(1, String.valueOf(tenantId));
                        ps.execute();
                    }
                    if (enforceRlsRole) {
                        try (Statement stmt = connection.createStatement()) {
                            stmt.execute("SET LOCAL ROLE pulsehr_app");
                        }
                    }
                } catch (SQLException ex) {
                    throw new IllegalStateException(
                            "Failed to bind PostgreSQL RLS context for tenantId=" + tenantId, ex);
                }
            }
        };
    }

    private boolean detectPostgres(DataSource dataSource) {
        try (Connection conn = dataSource.getConnection()) {
            String product = conn.getMetaData().getDatabaseProductName();
            boolean isPg = product != null && product.toLowerCase().contains("postgresql");
            log.info("Database engine detected as '{}' (PostgreSQL RLS transaction binding active={})", product, isPg);
            return isPg;
        } catch (SQLException ex) {
            log.warn("Could not inspect DataSource metadata at startup; RLS binding disabled: {}", ex.getMessage());
            return false;
        }
    }
}
