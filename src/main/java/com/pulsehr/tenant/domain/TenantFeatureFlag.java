package com.pulsehr.tenant.domain;

import com.pulsehr.common.model.BaseAuditableEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.SequenceGenerator;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.util.Objects;

/**
 * Per-tenant feature toggle and JSON configuration payload.
 * Allows each company to enable/disable or parameterize features without touching core code.
 */
@Entity
@Table(
        name = "tenant_feature_flags",
        uniqueConstraints = @UniqueConstraint(
                name = "uq_tenant_feature_key",
                columnNames = {"tenant_id", "feature_key"}
        )
)
public class TenantFeatureFlag extends BaseAuditableEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "tenant_feature_flag_seq_gen")
    @SequenceGenerator(name = "tenant_feature_flag_seq_gen", sequenceName = "tenant_feature_flag_seq", allocationSize = 50)
    private Long id;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @Column(name = "feature_key", nullable = false, length = 64)
    private String featureKey;

    @Column(name = "enabled", nullable = false)
    private boolean enabled;

    @Column(name = "config_json", columnDefinition = "TEXT")
    private String configJson;

    protected TenantFeatureFlag() {
    }

    public TenantFeatureFlag(Long tenantId, String featureKey, boolean enabled, String configJson) {
        this.tenantId = Objects.requireNonNull(tenantId, "tenantId must not be null");
        this.featureKey = Objects.requireNonNull(featureKey, "featureKey must not be null");
        this.enabled = enabled;
        this.configJson = configJson;
    }

    public void update(boolean enabled, String configJson) {
        this.enabled = enabled;
        this.configJson = configJson;
    }

    public Long getId() {
        return id;
    }

    public Long getTenantId() {
        return tenantId;
    }

    public String getFeatureKey() {
        return featureKey;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public String getConfigJson() {
        return configJson;
    }
}
