package com.pulsehr.tenant.webhook;

import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import com.pulsehr.tenant.feature.TenantFeatureContext;
import com.pulsehr.tenant.service.TenantConfigCacheService;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;

/**
 * Tier-3 Tenant Extension: SSRF-hardened, per-tenant circuit-broken, replay-safe HMAC-SHA256
 * outbound webhook dispatcher.
 */
@Component
public class TenantWebhookDispatcher {

    private static final Logger log = LoggerFactory.getLogger(TenantWebhookDispatcher.class);
    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private final TenantConfigCacheService tenantConfigCacheService;
    private final CircuitBreakerRegistry circuitBreakerRegistry;
    private final Clock clock;
    private final boolean allowHttpScheme;
    private final HttpClient httpClient;

    public TenantWebhookDispatcher(TenantConfigCacheService tenantConfigCacheService) {
        this(tenantConfigCacheService, null, Clock.systemUTC(), false);
    }

    @Autowired
    public TenantWebhookDispatcher(
            TenantConfigCacheService tenantConfigCacheService,
            CircuitBreakerRegistry circuitBreakerRegistry,
            Clock clock,
            @Value("${pulsehr.webhook.allow-http:false}") boolean allowHttpScheme) {
        this.tenantConfigCacheService = tenantConfigCacheService;
        this.circuitBreakerRegistry = circuitBreakerRegistry;
        this.clock = clock;
        this.allowHttpScheme = allowHttpScheme;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public void dispatch(Long tenantId, String targetUrl, String eventId, String payload) {
        TenantFeatureContext tenant = tenantConfigCacheService.getActiveTenant(tenantId);
        URI safeUri = WebhookUrlValidator.validateAndParse(targetUrl, allowHttpScheme);

        long epochSeconds = Instant.now(clock).getEpochSecond();
        String signature = signPayload(epochSeconds, payload, tenant.webhookSecret());

        Runnable networkCall = () -> sendHttpPost(tenantId, safeUri, eventId, epochSeconds, signature, payload);
        if (circuitBreakerRegistry != null) {
            CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker("tenantWebhook:" + tenantId, "tenantWebhook");
            cb.executeRunnable(networkCall);
        } else {
            networkCall.run();
        }
    }

    private void sendHttpPost(Long tenantId,
                              URI safeUri,
                              String eventId,
                              long epochSeconds,
                              String signature,
                              String payload) {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(safeUri)
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "application/json")
                .header("X-PulseHR-Event-Id", eventId)
                .header("X-PulseHR-Tenant-Id", String.valueOf(tenantId))
                .header("X-PulseHR-Timestamp", String.valueOf(epochSeconds))
                .header("X-PulseHR-Signature", signature)
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();

        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("Webhook returned HTTP " + response.statusCode());
            }
            log.info("Dispatched webhook eventId={} tenantId={} to {} (status={})",
                    eventId, tenantId, safeUri, response.statusCode());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Webhook delivery interrupted for eventId=" + eventId, ie);
        } catch (Exception ex) {
            throw new IllegalStateException("Webhook delivery failed for eventId=" + eventId + ": " + ex.getMessage(), ex);
        }
    }

    /**
     * Generates replay-safe timestamped HMAC-SHA256 signature ({@code t=<epoch>,v1=<hex>}).
     * Refuses blank secrets so unsigned webhooks can never be emitted.
     */
    public static String signPayload(long timestampEpochSeconds, String payload, String secret) {
        if (secret == null || secret.isBlank()) {
            throw new BusinessRuleViolationException(
                    ErrorCode.WEBHOOK_SECRET_REQUIRED,
                    "Webhook signing secret must be configured before dispatching tenant webhooks"
            );
        }
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));
            String signedContent = timestampEpochSeconds + "." + payload;
            byte[] digest = mac.doFinal(signedContent.getBytes(StandardCharsets.UTF_8));
            return "t=" + timestampEpochSeconds + ",v1=" + HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256 webhook signature", ex);
        }
    }
}
