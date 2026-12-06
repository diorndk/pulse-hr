package com.pulsehr.tenant.domain;

import com.pulsehr.common.model.BaseAuditableEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.SequenceGenerator;
import jakarta.persistence.Table;

import java.util.Objects;

/**
 * Company / Tenant aggregate root holding isolation quotas, webhook settings,
 * and optional custom attribute schema definitions.
 */
@Entity
@Table(name = "tenants")
public class Tenant extends BaseAuditableEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "tenant_seq_gen")
    @SequenceGenerator(name = "tenant_seq_gen", sequenceName = "tenant_seq", allocationSize = 50)
    private Long id;

    @Column(name = "code", nullable = false, unique = true, length = 64)
    private String code;

    @Column(name = "name", nullable = false, length = 150)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(name = "plan_tier", nullable = false, length = 20)
    private TenantPlanTier planTier;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private TenantStatus status;

    @Column(name = "rate_limit_per_minute", nullable = false)
    private int rateLimitPerMinute;

    @Column(name = "max_payroll_concurrency", nullable = false)
    private int maxPayrollConcurrency;

    @Column(name = "webhook_url", length = 500)
    private String webhookUrl;

    @Column(name = "webhook_secret", length = 128)
    private String webhookSecret;

    @Column(name = "custom_attribute_schema_json", columnDefinition = "TEXT")
    private String customAttributeSchemaJson;

    protected Tenant() {
    }

    public Tenant(Long id,
                  String code,
                  String name,
                  TenantPlanTier planTier,
                  TenantStatus status,
                  int rateLimitPerMinute,
                  int maxPayrollConcurrency,
                  String webhookUrl,
                  String webhookSecret,
                  String customAttributeSchemaJson) {
        this.id = id;
        this.code = Objects.requireNonNull(code, "code must not be null");
        this.name = Objects.requireNonNull(name, "name must not be null");
        this.planTier = Objects.requireNonNull(planTier, "planTier must not be null");
        this.status = Objects.requireNonNull(status, "status must not be null");
        this.rateLimitPerMinute = Math.max(1, rateLimitPerMinute);
        this.maxPayrollConcurrency = Math.max(1, maxPayrollConcurrency);
        this.webhookUrl = webhookUrl;
        this.webhookSecret = webhookSecret;
        this.customAttributeSchemaJson = customAttributeSchemaJson;
    }

    public boolean isActive() {
        return this.status == TenantStatus.ACTIVE;
    }

    public void updateProfile(String name,
                              TenantPlanTier planTier,
                              int rateLimitPerMinute,
                              int maxPayrollConcurrency,
                              String webhookUrl,
                              String webhookSecret,
                              String customAttributeSchemaJson) {
        this.name = Objects.requireNonNull(name, "name must not be null");
        this.planTier = Objects.requireNonNull(planTier, "planTier must not be null");
        this.rateLimitPerMinute = Math.max(1, rateLimitPerMinute);
        this.maxPayrollConcurrency = Math.max(1, maxPayrollConcurrency);
        this.webhookUrl = webhookUrl;
        this.webhookSecret = webhookSecret;
        this.customAttributeSchemaJson = customAttributeSchemaJson;
    }

    public void deactivate() {
        this.status = TenantStatus.SUSPENDED;
    }

    public Long getId() {
        return id;
    }

    public String getCode() {
        return code;
    }

    public String getName() {
        return name;
    }

    public TenantPlanTier getPlanTier() {
        return planTier;
    }

    public TenantStatus getStatus() {
        return status;
    }

    public int getRateLimitPerMinute() {
        return rateLimitPerMinute;
    }

    public int getMaxPayrollConcurrency() {
        return maxPayrollConcurrency;
    }

    public String getWebhookUrl() {
        return webhookUrl;
    }

    public String getWebhookSecret() {
        return webhookSecret;
    }

    public String getCustomAttributeSchemaJson() {
        return customAttributeSchemaJson;
    }
}
