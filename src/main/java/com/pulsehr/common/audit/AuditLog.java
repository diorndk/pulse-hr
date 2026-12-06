package com.pulsehr.common.audit;

import com.pulsehr.tenant.context.TenantContext;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.SequenceGenerator;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.Objects;

/**
 * Append-only security & compliance audit trail entry for sensitive HR/Payroll mutations.
 */
@Entity
@Table(name = "audit_logs")
public class AuditLog {

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "audit_log_seq_gen")
    @SequenceGenerator(name = "audit_log_seq_gen", sequenceName = "audit_log_seq", allocationSize = 50)
    private Long id;

    @Column(name = "tenant_id", nullable = false, updatable = false)
    private Long tenantId;

    @Column(name = "actor_subject", nullable = false, length = 128, updatable = false)
    private String actorSubject;

    @Column(name = "action", nullable = false, length = 64, updatable = false)
    private String action;

    @Column(name = "target_type", nullable = false, length = 64, updatable = false)
    private String targetType;

    @Column(name = "target_id", nullable = false, length = 64, updatable = false)
    private String targetId;

    @Column(name = "detail", length = 1000, updatable = false)
    private String detail;

    @Column(name = "client_ip", length = 64, updatable = false)
    private String clientIp;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected AuditLog() {
    }

    public static AuditLog of(String actorSubject,
                              String action,
                              String targetType,
                              String targetId,
                              String detail,
                              String clientIp,
                              Instant now) {
        AuditLog entry = new AuditLog();
        entry.tenantId = TenantContext.currentTenantId();
        entry.actorSubject = (actorSubject == null || actorSubject.isBlank()) ? "system" : truncate(actorSubject, 128);
        entry.action = truncate(Objects.requireNonNull(action), 64);
        entry.targetType = truncate(Objects.requireNonNull(targetType), 64);
        entry.targetId = truncate(Objects.requireNonNull(targetId), 64);
        entry.detail = truncate(detail, 1000);
        entry.clientIp = truncate(clientIp, 64);
        entry.createdAt = Objects.requireNonNull(now);
        return entry;
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        return value.length() > maxLen ? value.substring(0, maxLen) : value;
    }

    public Long getId() {
        return id;
    }

    public Long getTenantId() {
        return tenantId;
    }

    public String getActorSubject() {
        return actorSubject;
    }

    public String getAction() {
        return action;
    }

    public String getTargetType() {
        return targetType;
    }

    public String getTargetId() {
        return targetId;
    }

    public String getDetail() {
        return detail;
    }

    public String getClientIp() {
        return clientIp;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
