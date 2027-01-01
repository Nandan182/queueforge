package io.queueforge.security;

import io.queueforge.crypto.CryptoUtil;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.function.IntSupplier;

public class RateLimitFilter extends OncePerRequestFilter {

    private final RateLimitService rateLimitService;
    private final Mode mode;
    private final IntSupplier limitPerMinute;

    public RateLimitFilter(RateLimitService rateLimitService, Mode mode, IntSupplier limitPerMinute) {
        this.rateLimitService = rateLimitService;
        this.mode = mode;
        this.limitPerMinute = limitPerMinute;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        if (mode == Mode.LOGIN) {
            String contextPath = request.getContextPath() == null ? "" : request.getContextPath();
            String path = request.getRequestURI().substring(contextPath.length());
            if (!HttpMethod.POST.matches(request.getMethod()) || !"/login".equals(path)) {
                filterChain.doFilter(request, response);
                return;
            }
            String key = "login:" + safeClientKey(request.getRemoteAddr());
            var result = rateLimitService.tryAcquire(key, limitPerMinute.getAsInt());
            if (!result.allowed()) {
                response.setStatus(429);
                response.setHeader("Retry-After", Long.toString(result.retryAfterSeconds()));
                response.setContentType(MediaType.TEXT_HTML_VALUE + ";charset=UTF-8");
                response.getWriter().write("""
                        <!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
                        <title>Too Many Attempts - QueueForge</title>
                        <link rel="stylesheet" href="/css/queueforge.css"></head>
                        <body class="standalone-body"><main class="auth-card"><h1>Too many sign-in attempts</h1>
                        <p class="muted">Please wait %d seconds before trying again.</p>
                        <a class="btn btn-secondary" href="/login">Back to sign in</a></main></body></html>
                        """.formatted(result.retryAfterSeconds()));
                return;
            }
            filterChain.doFilter(request, response);
            return;
        }

        // API mode: key by hash prefix of Authorization token (never store raw keys) or IP.
        String auth = request.getHeader("Authorization");
        String bucketId;
        if (auth != null && auth.startsWith("Bearer ") && auth.length() > 7 && auth.length() <= 263) {
            bucketId = "api-key:" + CryptoUtil.sha256Hex(auth.substring(7).trim()).substring(0, 16);
        } else {
            bucketId = "api-ip:" + safeClientKey(request.getRemoteAddr());
        }
        var result = rateLimitService.tryAcquire(bucketId, limitPerMinute.getAsInt());
        if (!result.allowed()) {
            response.setStatus(429);
            response.setHeader("Retry-After", Long.toString(result.retryAfterSeconds()));
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write("{\"error\":\"Too many requests\"}");
            return;
        }
        filterChain.doFilter(request, response);
    }

    private static String safeClientKey(String remoteAddr) {
        return (remoteAddr == null || remoteAddr.isBlank()) ? "unknown" : remoteAddr;
    }

    public enum Mode {
        API,
        LOGIN
    }
}
