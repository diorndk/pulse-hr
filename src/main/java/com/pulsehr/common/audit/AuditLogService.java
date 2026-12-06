package com.pulsehr.common.audit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;

/**
 * Records tamper-evident audit entries for sensitive HR, Payroll, and Tenant configuration changes.
 */
@Service
public class AuditLogService {

    private static final Logger log = LoggerFactory.getLogger(AuditLogService.class);

    private final AuditLogRepository auditLogRepository;
    private final Clock clock;

    public AuditLogService(AuditLogRepository auditLogRepository, Clock clock) {
        this.auditLogRepository = auditLogRepository;
        this.clock = clock;
    }

    public void record(String action, String targetType, String targetId, String detail, String clientIp) {
        String actor = currentActorSubject();
        AuditLog entry = AuditLog.of(actor, action, targetType, targetId, detail, clientIp, Instant.now(clock));
        auditLogRepository.save(entry);
        log.info("[AUDIT] actor={} action={} target={}:{} detail={}", actor, action, targetType, targetId, detail);
    }

    public static String currentActorSubject() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof JwtAuthenticationToken jwtAuth) {
            Object preferred = jwtAuth.getToken().getClaims().get("preferred_username");
            if (preferred instanceof String s && !s.isBlank()) {
                return s;
            }
            return jwtAuth.getName();
        }
        return auth != null ? auth.getName() : "system";
    }
}
