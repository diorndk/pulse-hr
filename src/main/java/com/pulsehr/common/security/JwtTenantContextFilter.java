package com.pulsehr.common.security;

import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.tenant.context.TenantContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Enforces strict JWT-only tenant resolution for all authenticated requests.
 *
 * <p>Rejects tokens missing {@code tenant_id} (403) and actively blocks client-side
 * {@code X-Tenant-Id} header spoofing attempts when the header disagrees with the signed JWT claim.
 */
public class JwtTenantContextFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(JwtTenantContextFilter.class);
    public static final String TENANT_CLAIM = "tenant_id";
    public static final String TENANT_HEADER = "X-Tenant-Id";

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (!(auth instanceof JwtAuthenticationToken jwtAuth)) {
            filterChain.doFilter(request, response);
            return;
        }

        Long jwtTenantId = extractPositiveLongClaim(jwtAuth.getToken(), TENANT_CLAIM);
        if (jwtTenantId == null) {
            log.warn("Rejected JWT without valid '{}' claim for subject={} uri={}",
                    TENANT_CLAIM, jwtAuth.getName(), request.getRequestURI());
            writeForbiddenProblem(response, ErrorCode.TENANT_CONTEXT_MISSING,
                    "Authenticated token is missing a valid tenant_id claim");
            return;
        }

        String rawHeaderTenant = request.getHeader(TENANT_HEADER);
        if (rawHeaderTenant != null && !rawHeaderTenant.isBlank()
                && !rawHeaderTenant.trim().equals(String.valueOf(jwtTenantId))) {
            log.warn("Blocked X-Tenant-Id spoofing attempt: header={} jwtTenantId={} subject={} uri={}",
                    rawHeaderTenant, jwtTenantId, jwtAuth.getName(), request.getRequestURI());
            writeForbiddenProblem(response, ErrorCode.TENANT_SPOOFING_DETECTED,
                    "X-Tenant-Id header does not match authenticated JWT tenant_id");
            return;
        }

        response.setHeader(TENANT_HEADER, String.valueOf(jwtTenantId));
        try (TenantContext.TenantScope ignored = TenantContext.open(jwtTenantId)) {
            filterChain.doFilter(request, response);
        }
    }

    static Long extractPositiveLongClaim(Jwt jwt, String claimName) {
        Object claim = jwt.getClaims().get(claimName);
        if (claim instanceof Number number) {
            long val = number.longValue();
            return val > 0 ? val : null;
        }
        if (claim instanceof String text && !text.isBlank()) {
            try {
                long val = Long.parseLong(text.trim());
                return val > 0 ? val : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private void writeForbiddenProblem(HttpServletResponse response, ErrorCode code, String detail) throws IOException {
        response.setStatus(code.getHttpStatus().value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.getWriter().write(String.format(
                "{\"title\":\"%s\",\"status\":%d,\"detail\":\"%s\",\"errorCode\":\"%s\"}",
                code.name(), code.getHttpStatus().value(), detail, code.getCode()
        ));
    }
}
