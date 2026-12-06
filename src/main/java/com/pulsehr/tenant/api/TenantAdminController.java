package com.pulsehr.tenant.api;

import com.pulsehr.tenant.api.dto.CreateTenantRequest;
import com.pulsehr.tenant.api.dto.TenantResponse;
import com.pulsehr.tenant.api.dto.UpdateTenantRequest;
import com.pulsehr.tenant.api.dto.UpsertFeatureRequest;
import com.pulsehr.tenant.context.TenantContext;
import com.pulsehr.tenant.feature.TenantFeatureContext;
import com.pulsehr.tenant.service.TenantConfigCacheService;
import com.pulsehr.tenant.service.TenantProfileService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Admin API for company onboarding, profile lifecycle (create/update/soft-delete),
 * and per-tenant custom feature flags.
 */
@RestController
@RequestMapping("/api/v1/tenants")
public class TenantAdminController {

    private final TenantConfigCacheService tenantConfigCacheService;
    private final TenantProfileService tenantProfileService;

    public TenantAdminController(TenantConfigCacheService tenantConfigCacheService,
                                 TenantProfileService tenantProfileService) {
        this.tenantConfigCacheService = tenantConfigCacheService;
        this.tenantProfileService = tenantProfileService;
    }

    @PostMapping
    public ResponseEntity<TenantResponse> createTenant(@Valid @RequestBody CreateTenantRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(tenantProfileService.createTenant(request));
    }

    @GetMapping("/current/profile")
    public ResponseEntity<TenantResponse> getCurrentProfile() {
        return ResponseEntity.ok(tenantProfileService.getProfile(TenantContext.currentTenantId()));
    }

    @PutMapping("/current/profile")
    public ResponseEntity<TenantResponse> updateCurrentProfile(@Valid @RequestBody UpdateTenantRequest request) {
        return ResponseEntity.ok(tenantProfileService.updateProfile(TenantContext.currentTenantId(), request));
    }

    @DeleteMapping("/current/profile")
    public ResponseEntity<TenantResponse> deactivateCurrentTenant() {
        return ResponseEntity.ok(tenantProfileService.deactivate(TenantContext.currentTenantId()));
    }

    @GetMapping("/current/features")
    public ResponseEntity<TenantFeatureContext> getCurrentTenantFeatures() {
        return ResponseEntity.ok(tenantConfigCacheService.getActiveTenant(TenantContext.currentTenantId()));
    }

    @PutMapping("/current/features")
    public ResponseEntity<TenantFeatureContext> upsertFeature(@Valid @RequestBody UpsertFeatureRequest request) {
        TenantFeatureContext updated = tenantConfigCacheService.upsertFeatureFlag(
                TenantContext.currentTenantId(),
                request.featureKey(),
                request.enabled(),
                request.configJson()
        );
        return ResponseEntity.ok(updated);
    }
}
