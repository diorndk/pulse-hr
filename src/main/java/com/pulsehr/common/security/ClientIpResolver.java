package com.pulsehr.common.security;

import jakarta.servlet.http.HttpServletRequest;

import java.net.InetAddress;

/**
 * Resolves the real client IP address on the server side rather than trusting JSON request fields.
 *
 * <p>{@code X-Forwarded-For} / {@code X-Real-IP} is honored ONLY when the immediate TCP peer
 * ({@code remoteAddr}) is a private/loopback reverse proxy and trusted proxy forwarding is enabled.
 */
public class ClientIpResolver {

    private final boolean trustPrivateProxies;

    public ClientIpResolver(boolean trustPrivateProxies) {
        this.trustPrivateProxies = trustPrivateProxies;
    }

    public String resolve(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        String remoteAddr = request.getRemoteAddr();
        if (trustPrivateProxies && isTrustedProxyPeer(remoteAddr)) {
            String xff = request.getHeader("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                // Rightmost or leftmost? Behind our single Nginx LB ($proxy_add_x_forwarded_for),
                // if X-Real-IP is set by Nginx from $remote_addr, prefer X-Real-IP to prevent client XFF prepending!
                String realIp = request.getHeader("X-Real-IP");
                if (realIp != null && !realIp.isBlank()) {
                    return realIp.trim();
                }
                int commaIdx = xff.indexOf(',');
                return (commaIdx > 0 ? xff.substring(0, commaIdx) : xff).trim();
            }
            String realIp = request.getHeader("X-Real-IP");
            if (realIp != null && !realIp.isBlank()) {
                return realIp.trim();
            }
        }
        return remoteAddr;
    }

    private boolean isTrustedProxyPeer(String ip) {
        if (ip == null || ip.isBlank()) {
            return false;
        }
        try {
            InetAddress addr = InetAddress.getByName(ip);
            return addr.isLoopbackAddress() || addr.isSiteLocalAddress();
        } catch (Exception ignored) {
            return false;
        }
    }
}
