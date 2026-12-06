package com.pulsehr.common.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.employee.service.EmployeeCacheService;
import com.pulsehr.tenant.domain.Tenant;
import com.pulsehr.tenant.domain.TenantPlanTier;
import com.pulsehr.tenant.domain.TenantStatus;
import com.pulsehr.tenant.repository.TenantFeatureFlagRepository;
import com.pulsehr.tenant.repository.TenantRepository;
import com.pulsehr.tenant.service.TenantConfigCacheService;
import com.pulsehr.tenant.webhook.WebhookUrlValidator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("Security Hardening: Anti-IDOR, Trusted Proxy IP, SSRF Guard & Zero-DB Tenant Cache")
class SecurityHardeningTest {

    @Mock
    private EmployeeCacheService employeeCacheService;
    @Mock
    private TenantRepository tenantRepository;
    @Mock
    private TenantFeatureFlagRepository featureFlagRepository;
    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOps;

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("Anti-IDOR: ROLE_EMPLOYEE (employee_id=1) attempting to act on employeeId=2 must be blocked with 403")
    void shouldBlockCrossEmployeeIdorForStandardEmployeeRole() {
        Jwt jwt = new Jwt("token", Instant.now(), Instant.now().plusSeconds(300),
                Map.of("alg", "RS256"),
                Map.of("sub", "budi", "tenant_id", 1L, "employee_id", 1L));
        SecurityContextHolder.getContext().setAuthentication(
                new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority("ROLE_EMPLOYEE")))
        );

        SecurityPrincipalResolver resolver = new SecurityPrincipalResolver(employeeCacheService);

        assertThat(resolver.resolveAuthorizedEmployeeId(null)).isEqualTo(1L);
        assertThat(resolver.resolveAuthorizedEmployeeId(1L)).isEqualTo(1L);

        assertThatThrownBy(() -> resolver.resolveAuthorizedEmployeeId(2L))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                .isEqualTo(ErrorCode.FORBIDDEN_ACCESS);
    }

    @Test
    @DisplayName("Anti-IDOR: ROLE_HR_ADMIN can manage any employeeId within their tenant")
    void shouldAllowHrAdminToAccessColleagueEmployeeId() {
        Jwt jwt = new Jwt("token", Instant.now(), Instant.now().plusSeconds(300),
                Map.of("alg", "RS256"),
                Map.of("sub", "hr-pulse", "tenant_id", 1L));
        SecurityContextHolder.getContext().setAuthentication(
                new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority("ROLE_HR_ADMIN")))
        );

        SecurityPrincipalResolver resolver = new SecurityPrincipalResolver(employeeCacheService);
        assertThat(resolver.resolveAuthorizedEmployeeId(999L)).isEqualTo(999L);
    }

    @Test
    @DisplayName("ClientIpResolver: should ignore spoofed X-Forwarded-For from public peer and honor reverse proxy headers")
    void shouldResolveClientIpSafelyWithoutTrustingPublicSpoofing() {
        ClientIpResolver resolver = new ClientIpResolver(true);

        // Direct internet attacker spoofing corporate IP in X-Forwarded-For -> ignored!
        MockHttpServletRequest directPublicRequest = new MockHttpServletRequest();
        directPublicRequest.setRemoteAddr("203.0.113.55");
        directPublicRequest.addHeader("X-Forwarded-For", "10.20.30.40");
        assertThat(resolver.resolve(directPublicRequest)).isEqualTo("203.0.113.55");

        // Request arriving via internal Nginx LB (172.18.0.5) -> honors X-Real-IP!
        MockHttpServletRequest proxiedRequest = new MockHttpServletRequest();
        proxiedRequest.setRemoteAddr("172.18.0.5");
        proxiedRequest.addHeader("X-Real-IP", "198.51.100.77");
        assertThat(resolver.resolve(proxiedRequest)).isEqualTo("198.51.100.77");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://example.com/hook",
            "https://localhost:8080/actuator/prometheus",
            "https://127.0.0.1/internal",
            "https://169.254.169.254/latest/meta-data/",
            "https://10.0.0.15/admin",
            "https://192.168.1.1/router",
            "https://internal.service.local/api"
    })
    @DisplayName("SSRF Guard: should block http, localhost, loopback, RFC1918 private, and cloud metadata webhook URLs")
    void shouldRejectUnsafeWebhookTargets(String maliciousUrl) {
        assertThatThrownBy(() -> WebhookUrlValidator.validateAndParse(maliciousUrl, false))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(ex -> ((BusinessRuleViolationException) ex).getErrorCode())
                .isEqualTo(ErrorCode.WEBHOOK_URL_FORBIDDEN);
    }

    @Test
    @DisplayName("Zero-DB Hot Path: TenantConfigCacheService.getActiveTenant should hit DB once and serve subsequent calls from L1")
    void shouldServeActiveTenantFromL1CacheWithZeroRepeatedDbQueries() {
        Tenant tenant = new Tenant(1L, "PULSE", "Pulse Corp", TenantPlanTier.ENTERPRISE,
                TenantStatus.ACTIVE, 300, 8, null, null, null);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(tenantRepository.findById(1L)).thenReturn(Optional.of(tenant));
        when(featureFlagRepository.findAllByTenantId(1L)).thenReturn(List.of());

        TenantConfigCacheService cacheService = new TenantConfigCacheService(
                tenantRepository, featureFlagRepository, redisTemplate, new ObjectMapper()
        );

        cacheService.getActiveTenant(1L);
        cacheService.getActiveTenant(1L);
        cacheService.getActiveTenant(1L);

        verify(tenantRepository, times(1)).findById(1L);
    }
}
