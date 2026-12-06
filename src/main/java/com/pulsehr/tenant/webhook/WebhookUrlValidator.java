package com.pulsehr.tenant.webhook;

import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;

/**
 * Blocks Server-Side Request Forgery (SSRF) on tenant-supplied outbound webhook URLs.
 *
 * <p>Enforces {@code https://} (unless explicitly overridden in local tests) and rejects all
 * loopback, RFC1918 private, link-local / cloud metadata ({@code 169.254.169.254}), ULA IPv6,
 * multicast, and unspecified IP addresses both at configuration time and immediately prior to dispatch.
 */
public final class WebhookUrlValidator {

    private WebhookUrlValidator() {
    }

    public static URI validateAndParse(String rawUrl, boolean allowHttpScheme) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new BusinessRuleViolationException(ErrorCode.WEBHOOK_URL_FORBIDDEN, "Webhook URL must not be blank");
        }

        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (IllegalArgumentException ex) {
            throw new BusinessRuleViolationException(ErrorCode.WEBHOOK_URL_FORBIDDEN, "Malformed webhook URL");
        }

        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("https")
                || (allowHttpScheme && scheme.equalsIgnoreCase("http")))) {
            throw new BusinessRuleViolationException(
                    ErrorCode.WEBHOOK_URL_FORBIDDEN,
                    "Webhook URL must use https scheme"
            );
        }

        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new BusinessRuleViolationException(ErrorCode.WEBHOOK_URL_FORBIDDEN, "Webhook URL must include a valid host");
        }

        String lowerHost = host.toLowerCase();
        if ("localhost".equals(lowerHost) || lowerHost.endsWith(".local") || lowerHost.endsWith(".internal")) {
            throw new BusinessRuleViolationException(
                    ErrorCode.WEBHOOK_URL_FORBIDDEN,
                    "Webhook host '" + host + "' points to a forbidden internal/local domain"
            );
        }

        InetAddress[] resolvedAddresses;
        try {
            resolvedAddresses = InetAddress.getAllByName(host);
        } catch (Exception ex) {
            throw new BusinessRuleViolationException(
                    ErrorCode.WEBHOOK_URL_FORBIDDEN,
                    "Unable to resolve webhook host: " + host
            );
        }

        for (InetAddress address : resolvedAddresses) {
            if (isForbiddenInternalAddress(address)) {
                throw new BusinessRuleViolationException(
                        ErrorCode.WEBHOOK_URL_FORBIDDEN,
                        "Webhook target resolves to a forbidden private, loopback, or metadata IP address"
                );
            }
        }
        return uri;
    }

    static boolean isForbiddenInternalAddress(InetAddress address) {
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        byte[] raw = address.getAddress();
        if (raw.length == 4) {
            int b0 = raw[0] & 0xFF;
            int b1 = raw[1] & 0xFF;
            // Carrier-Grade NAT 100.64.0.0/10 & AWS/Cloud metadata 169.254.0.0/16
            if (b0 == 100 && (b1 >= 64 && b1 <= 127)) {
                return true;
            }
            if (b0 == 169 && b1 == 254) {
                return true;
            }
        } else if (address instanceof Inet6Address) {
            int firstByte = raw[0] & 0xFF;
            // IPv6 Unique Local Addresses fc00::/7 (fc00..fdff)
            if ((firstByte & 0xFE) == 0xFC) {
                return true;
            }
        }
        return false;
    }
}
