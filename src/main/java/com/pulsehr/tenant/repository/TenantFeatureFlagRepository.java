package com.pulsehr.tenant.repository;

import com.pulsehr.tenant.domain.TenantFeatureFlag;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface TenantFeatureFlagRepository extends JpaRepository<TenantFeatureFlag, Long> {

    List<TenantFeatureFlag> findAllByTenantId(Long tenantId);

    Optional<TenantFeatureFlag> findByTenantIdAndFeatureKey(Long tenantId, String featureKey);
}
