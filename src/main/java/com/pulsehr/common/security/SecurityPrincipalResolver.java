package com.pulsehr.common.security;

import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.employee.service.EmployeeCacheService;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Optional;

/**
 * Enforces object-level authorization (anti-IDOR) between JWT subjects and {@code Employee} records.
 *
 * <p>Standard {@code ROLE_EMPLOYEE} callers may ONLY act on or view their own {@code employeeId}
 * (resolved from the verified JWT {@code employee_id} claim or L1/L2 cached {@code idp_subject}/{@code email}
 * mapping). {@code ROLE_HR_ADMIN} and {@code ROLE_TENANT_ADMIN} may manage any employee within their tenant.
 */
@Component
public class SecurityPrincipalResolver {

    public static final String EMPLOYEE_ID_CLAIM = "employee_id";

    private final EmployeeCacheService employeeCacheService;

    public SecurityPrincipalResolver(EmployeeCacheService employeeCacheService) {
        this.employeeCacheService = employeeCacheService;
    }

    public Long resolveAuthorizedEmployeeId(Long requestedEmployeeId) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) {
            if (requestedEmployeeId == null) {
                throw new BusinessRuleViolationException(
                        ErrorCode.FORBIDDEN_ACCESS,
                        "Authenticated employee identity is required"
                );
            }
            return requestedEmployeeId;
        }

        if (hasPrivilegedHrRole(auth.getAuthorities())) {
            if (requestedEmployeeId != null) {
                return requestedEmployeeId;
            }
            return resolveOwnEmployeeIdFromAuth(auth)
                    .orElseThrow(() -> new BusinessRuleViolationException(
                            ErrorCode.VALIDATION_ERROR,
                            "employeeId is required when admin account is not linked to an employee record"
                    ));
        }

        Long ownEmployeeId = resolveOwnEmployeeIdFromAuth(auth)
                .orElseThrow(() -> new BusinessRuleViolationException(
                        ErrorCode.FORBIDDEN_ACCESS,
                        "Authenticated user is not linked to an employee profile in this tenant"
                ));

        if (requestedEmployeeId != null && !requestedEmployeeId.equals(ownEmployeeId)) {
            throw new BusinessRuleViolationException(
                    ErrorCode.FORBIDDEN_ACCESS,
                    "Employees are not permitted to access or record attendance for another employee"
            );
        }
        return ownEmployeeId;
    }

    public Long requireCurrentEmployeeId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) {
            throw new BusinessRuleViolationException(
                    ErrorCode.FORBIDDEN_ACCESS,
                    "Authenticated employee identity is required"
            );
        }
        return resolveOwnEmployeeIdFromAuth(auth)
                .orElseThrow(() -> new BusinessRuleViolationException(
                        ErrorCode.FORBIDDEN_ACCESS,
                        "Authenticated user is not linked to an employee profile in this tenant"
                ));
    }

    public boolean isCurrentCallerPrivilegedHr() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && hasPrivilegedHrRole(auth.getAuthorities());
    }

    private Optional<Long> resolveOwnEmployeeIdFromAuth(Authentication auth) {
        if (!(auth instanceof JwtAuthenticationToken jwtAuth)) {
            return Optional.empty();
        }
        Jwt jwt = jwtAuth.getToken();
        Long claimEmployeeId = JwtTenantContextFilter.extractPositiveLongClaim(jwt, EMPLOYEE_ID_CLAIM);
        if (claimEmployeeId != null) {
            return Optional.of(claimEmployeeId);
        }

        String subject = jwt.getSubject();
        String preferredUsername = jwt.getClaimAsString("preferred_username");
        String email = jwt.getClaimAsString("email");
        return employeeCacheService.resolveEmployeeIdByIdentity(subject, preferredUsername, email);
    }

    private boolean hasPrivilegedHrRole(Collection<? extends GrantedAuthority> authorities) {
        if (authorities == null) {
            return false;
        }
        for (GrantedAuthority authority : authorities) {
            String role = authority.getAuthority();
            if ("ROLE_HR_ADMIN".equals(role) || "ROLE_TENANT_ADMIN".equals(role)) {
                return true;
            }
        }
        return false;
    }
}
