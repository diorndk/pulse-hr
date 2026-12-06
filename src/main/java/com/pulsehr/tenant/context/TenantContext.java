package com.pulsehr.tenant.context;

import org.slf4j.MDC;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * Thread-scoped holder for the active tenant identifier with guaranteed cleanup via {@link TenantScope}.
 *
 * <p>Uses explicit {@code ThreadLocal} + {@link AutoCloseable} rather than preview {@code ScopedValue}
 * so the project compiles on standard Java 21 LTS without {@code --enable-preview}. Cross-thread
 * propagation for Virtual/Platform thread pools is handled explicitly via {@link #wrap(Runnable)}.
 */
public final class TenantContext {

    public static final Long DEFAULT_TENANT_ID = 1L;
    public static final String MDC_KEY = "tenantId";

    private static final ThreadLocal<Long> CURRENT_TENANT = new ThreadLocal<>();

    private TenantContext() {
    }

    public static TenantScope open(Long tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Long previousTenant = CURRENT_TENANT.get();
        String previousMdc = MDC.get(MDC_KEY);
        CURRENT_TENANT.set(tenantId);
        MDC.put(MDC_KEY, String.valueOf(tenantId));
        return new TenantScope(previousTenant, previousMdc);
    }

    public static Long currentTenantId() {
        Long tenantId = CURRENT_TENANT.get();
        return tenantId != null ? tenantId : DEFAULT_TENANT_ID;
    }

    public static Long currentTenantIdOrNull() {
        return CURRENT_TENANT.get();
    }

    public static <T> T callWithTenant(Long tenantId, Supplier<T> action) {
        try (TenantScope ignored = open(tenantId)) {
            return action.get();
        }
    }

    public static void runWithTenant(Long tenantId, Runnable action) {
        try (TenantScope ignored = open(tenantId)) {
            action.run();
        }
    }

    /**
     * Captures the caller's tenant and correlation MDC so async worker threads (Virtual or Platform)
     * never lose tenant isolation or distributed tracing context.
     */
    public static Runnable wrap(Runnable task) {
        Long capturedTenantId = currentTenantId();
        String capturedCorrelationId = MDC.get("correlationId");
        return () -> {
            String previousCid = MDC.get("correlationId");
            if (capturedCorrelationId != null) {
                MDC.put("correlationId", capturedCorrelationId);
            }
            try (TenantScope ignored = open(capturedTenantId)) {
                task.run();
            } finally {
                if (previousCid != null) {
                    MDC.put("correlationId", previousCid);
                } else {
                    MDC.remove("correlationId");
                }
            }
        };
    }

    public static final class TenantScope implements AutoCloseable {
        private final Long previousTenant;
        private final String previousMdc;

        private TenantScope(Long previousTenant, String previousMdc) {
            this.previousTenant = previousTenant;
            this.previousMdc = previousMdc;
        }

        @Override
        public void close() {
            if (previousTenant != null) {
                CURRENT_TENANT.set(previousTenant);
            } else {
                CURRENT_TENANT.remove();
            }
            if (previousMdc != null) {
                MDC.put(MDC_KEY, previousMdc);
            } else {
                MDC.remove(MDC_KEY);
            }
        }
    }
}
