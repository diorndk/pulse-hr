package com.pulsehr.tenant.service;

import com.pulsehr.common.audit.AuditLogService;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.common.exception.ResourceNotFoundException;
import com.pulsehr.tenant.api.dto.CreateTenantRequest;
import com.pulsehr.tenant.api.dto.TenantResponse;
import com.pulsehr.tenant.api.dto.UpdateTenantRequest;
import com.pulsehr.tenant.domain.Tenant;
import com.pulsehr.tenant.domain.TenantPlanTier;
import com.pulsehr.tenant.domain.TenantStatus;
import com.pulsehr.tenant.repository.TenantRepository;
import com.pulsehr.tenant.webhook.WebhookUrlValidator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TenantProfileService {

    private final TenantRepository tenantRepository;
    private final TenantConfigCacheService tenantConfigCacheService;
    private final AuditLogService auditLogService;
    private final boolean allowHttpWebhooks;

    public TenantProfileService(TenantRepository tenantRepository,
                                TenantConfigCacheService tenantConfigCacheService) {
        this(tenantRepository, tenantConfigCacheService, null, false);
    }

    @Autowired
    public TenantProfileService(TenantRepository tenantRepository,
                                TenantConfigCacheService tenantConfigCacheService,
                                AuditLogService auditLogService,
                                @Value("${pulsehr.webhook.allow-http:false}") boolean allowHttpWebhooks) {
        this.tenantRepository = tenantRepository;
        this.tenantConfigCacheService = tenantConfigCacheService;
        this.auditLogService = auditLogService;
        this.allowHttpWebhooks = allowHttpWebhooks;
    }

    @Transactional
    public TenantResponse createTenant(CreateTenantRequest request) {
        validateWebhookSettings(request.webhookUrl(), request.webhookSecret());
        Tenant tenant = new Tenant(
                null,
                request.code().trim().toUpperCase(),
                request.name().trim(),
                request.planTier() != null ? request.planTier() : TenantPlanTier.STARTER,
                TenantStatus.ACTIVE,
                request.rateLimitPerMinute() != null ? request.rateLimitPerMinute() : 120,
                request.maxPayrollConcurrency() != null ? request.maxPayrollConcurrency() : 4,
                normalizeBlank(request.webhookUrl()),
                normalizeBlank(request.webhookSecret()),
                request.customAttributeSchemaJson()
        );
        Tenant saved = tenantRepository.save(tenant);
        recordAudit("TENANT_CREATED", String.valueOf(saved.getId()), "code=" + saved.getCode());
        return TenantResponse.from(saved);
    }

    @Transactional(readOnly = true)
    public TenantResponse getProfile(Long tenantId) {
        return TenantResponse.from(findOrThrow(tenantId));
    }

    @Transactional
    public TenantResponse updateProfile(Long tenantId, UpdateTenantRequest request) {
        Tenant tenant = findOrThrow(tenantId);
        String effectiveSecret = (request.webhookSecret() != null && !request.webhookSecret().isBlank())
                ? request.webhookSecret().trim()
                : tenant.getWebhookSecret();
        validateWebhookSettings(request.webhookUrl(), effectiveSecret);

        tenant.updateProfile(
                request.name().trim(),
                request.planTier() != null ? request.planTier() : tenant.getPlanTier(),
                request.rateLimitPerMinute() != null ? request.rateLimitPerMinute() : tenant.getRateLimitPerMinute(),
                request.maxPayrollConcurrency() != null ? request.maxPayrollConcurrency() : tenant.getMaxPayrollConcurrency(),
                normalizeBlank(request.webhookUrl()),
                effectiveSecret,
                request.customAttributeSchemaJson()
        );
        Tenant saved = tenantRepository.save(tenant);
        tenantConfigCacheService.evict(tenantId);
        recordAudit("TENANT_UPDATED", String.valueOf(tenantId), "tier=" + saved.getPlanTier());
        return TenantResponse.from(saved);
    }

    @Transactional
    public TenantResponse deactivate(Long tenantId) {
        Tenant tenant = findOrThrow(tenantId);
        tenant.deactivate();
        Tenant saved = tenantRepository.save(tenant);
        tenantConfigCacheService.evict(tenantId);
        recordAudit("TENANT_SUSPENDED", String.valueOf(tenantId), "status=SUSPENDED");
        return TenantResponse.from(saved);
    }

    private void validateWebhookSettings(String webhookUrl, String webhookSecret) {
        if (webhookUrl == null || webhookUrl.isBlank()) {
            return;
        }
        WebhookUrlValidator.validateAndParse(webhookUrl, allowHttpWebhooks);
        if (webhookSecret == null || webhookSecret.isBlank()) {
            throw new BusinessRuleViolationException(
                    ErrorCode.WEBHOOK_SECRET_REQUIRED,
                    "webhookSecret is required whenever webhookUrl is configured"
            );
        }
    }

    private Tenant findOrThrow(Long tenantId) {
        return tenantRepository.findById(tenantId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        ErrorCode.TENANT_NOT_FOUND,
                        "Tenant not found with id: " + tenantId
                ));
    }

    private void recordAudit(String action, String targetId, String detail) {
        if (auditLogService != null) {
            auditLogService.record(action, "TENANT", targetId, detail, null);
        }
    }

    private static String normalizeBlank(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }
}
