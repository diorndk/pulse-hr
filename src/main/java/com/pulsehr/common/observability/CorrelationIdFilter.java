package com.pulsehr.common.observability;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * Filter HTTP untuk menyuntikkan {@code correlationId} ke SLF4J {@link MDC} (Mapped Diagnostic Context).
 *
 * <p><b>TEACHING NOTE (Observability & ThreadLocal Trap!):</b>
 * Saat 500 karyawan absen bersamaan, log dari ratusan thread bercampur aduk.
 * Dengan {@code correlationId} di MDC, kamu bisa melakukan {@code grep cid=abc-123} untuk melihat
 * jejak 1 request lengkap dari Controller -> Service -> Redis -> Kafka!
 *
 * <p><b>JEBAKAN SENIOR SE (Memory Leak & Context Pollution di Thread Pool):</b>
 * {@link MDC} disimpan di dalam {@link ThreadLocal}. Karena Tomcat me-reuse worker thread
 * di thread pool, kamu <b>WAJIB memanggil {@code MDC.remove(...)} di blok {@code finally}</b>!
 * Jika lupa, request berikutnya yang memakai thread yang sama akan mewarisi {@code correlationId}
 * milik user sebelumnya!
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorrelationIdFilter extends OncePerRequestFilter {

    public static final String CORRELATION_ID_HEADER = "X-Correlation-Id";
    public static final String MDC_KEY = "correlationId";

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String correlationId = request.getHeader(CORRELATION_ID_HEADER);
        if (correlationId == null || correlationId.isBlank()) {
            correlationId = UUID.randomUUID().toString();
        }

        MDC.put(MDC_KEY, correlationId);
        response.setHeader(CORRELATION_ID_HEADER, correlationId);
        try {
            filterChain.doFilter(request, response);
        } finally {
            // KRUSIAL: Bersihkan ThreadLocal agar tidak bocor ke request berikutnya di Tomcat pool!
            MDC.remove(MDC_KEY);
        }
    }
}
