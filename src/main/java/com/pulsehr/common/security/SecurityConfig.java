package com.pulsehr.common.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Stateless OAuth2 Resource Server configuration (RS256 JWT via JWKS +
 * least-privilege RBAC).
 */
@Configuration
@EnableMethodSecurity
public class SecurityConfig {

    private final int serverPort;
    private final int managementPort;

    public SecurityConfig(
            @Value("${server.port:8080}") int serverPort,
            @Value("${management.server.port:${server.port:8080}}") int managementPort) {
        this.serverPort = serverPort;
        this.managementPort = managementPort;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        return http
                .cors(Customizer.withDefaults())
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(
                                "/actuator/health",
                                "/actuator/health/liveness",
                                "/actuator/health/readiness",
                                "/actuator/info")
                        .permitAll()
                        .requestMatchers("/actuator/prometheus", "/actuator/metrics/**")
                        .access((authentication, ctx) -> {
                            boolean onDedicatedInternalMgmtPort = managementPort != serverPort
                                    && ctx.getRequest().getLocalPort() == managementPort;
                            if (onDedicatedInternalMgmtPort) {
                                return new AuthorizationDecision(true);
                            }
                            var currentAuth = authentication.get();
                            boolean isAdmin = currentAuth != null && currentAuth.getAuthorities().stream()
                                    .anyMatch(a -> "ROLE_TENANT_ADMIN".equals(a.getAuthority()));
                            return new AuthorizationDecision(isAdmin);
                        })
                        .requestMatchers("/api/v1/tenants/**").hasRole("TENANT_ADMIN")
                        .requestMatchers("/api/v1/payroll/**").hasAnyRole("HR_ADMIN", "TENANT_ADMIN")
                        // Employees may ONLY read their own redacted profile (/me) — never colleagues'
                        // salaries!
                        .requestMatchers(HttpMethod.GET, "/api/v1/employees/me")
                        .hasAnyRole("EMPLOYEE", "HR_ADMIN", "TENANT_ADMIN")
                        .requestMatchers("/api/v1/employees/**").hasAnyRole("HR_ADMIN", "TENANT_ADMIN")
                        .requestMatchers("/api/v1/attendance/**", "/api/v2/attendance/**")
                        .hasAnyRole("EMPLOYEE", "HR_ADMIN", "TENANT_ADMIN")
                        .anyRequest().authenticated())
                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter())))
                .addFilterAfter(new JwtTenantContextFilter(), BearerTokenAuthenticationFilter.class)
                .build();
    }

    @Bean
    public ClientIpResolver clientIpResolver(
            @Value("${pulsehr.security.trust-private-proxies:true}") boolean trustPrivateProxies) {
        return new ClientIpResolver(trustPrivateProxies);
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource(
            @Value("${pulsehr.security.allowed-origins}") List<String> allowedOrigins) {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(allowedOrigins.stream().map(String::trim).filter(s -> !s.isEmpty()).toList());
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(
                List.of("Authorization", "Content-Type", "Idempotency-Key", "Accept", "X-Correlation-Id"));
        config.setExposedHeaders(List.of("Location", "X-Correlation-Id"));
        config.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", config);
        source.registerCorsConfiguration("/actuator/**", config);
        return source;
    }

    @Bean
    public Converter<Jwt, AbstractAuthenticationToken> jwtAuthenticationConverter() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(this::extractRoles);
        return converter;
    }

    private Collection<GrantedAuthority> extractRoles(Jwt jwt) {
        Set<GrantedAuthority> authorities = new HashSet<>();

        Object realmAccess = jwt.getClaims().get("realm_access");
        if (realmAccess instanceof Map<?, ?> map && map.get("roles") instanceof Collection<?> roles) {
            for (Object role : roles) {
                authorities.add(toRoleAuthority(String.valueOf(role)));
            }
        }

        Object flatRoles = jwt.getClaims().get("roles");
        if (flatRoles instanceof Collection<?> roles) {
            for (Object role : roles) {
                authorities.add(toRoleAuthority(String.valueOf(role)));
            }
        }

        return authorities;
    }

    private GrantedAuthority toRoleAuthority(String rawRole) {
        String upper = rawRole.trim().toUpperCase();
        return new SimpleGrantedAuthority(upper.startsWith("ROLE_") ? upper : "ROLE_" + upper);
    }
}
