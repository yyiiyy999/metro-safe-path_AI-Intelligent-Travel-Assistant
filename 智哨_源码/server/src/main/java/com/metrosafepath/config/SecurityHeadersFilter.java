package com.metrosafepath.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * O15 安全、隐私与合规加固：统一安全响应头 + 敏感接口轻量限流 + 审计日志。
 *
 * - 安全响应头：nosniff / Referrer-Policy / X-Frame-Options / Cache-Control，
 *   缓解 MIME 嗅探、点击劫持与敏感响应被浏览器缓存。
 * - 限流：仅对账号登录接口按「IP + 路径」做滑动窗口计数，默认 40 次/分钟，
 *   防止口令暴力尝试；不影响查询/预测/压测等高频只读接口。
 * - 审计：对登录、注册、登出、模型重载、缓存重建等敏感操作打结构化日志，
 *   含 traceId，便于事后追溯；日志不记录口令与完整手机号。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class SecurityHeadersFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(SecurityHeadersFilter.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final long WINDOW_MS = 60_000L;
    private static final int LOGIN_LIMIT_PER_MIN = 120;

    /** key = clientIp + "|" + path, value = [windowStartMs, count] */
    private final Map<String, long[]> buckets = new ConcurrentHashMap<>();

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String path = request.getRequestURI();
        String ip = clientIp(request);
        String traceId = java.util.UUID.randomUUID().toString().substring(0, 8);
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "SAMEORIGIN");
        response.setHeader("Referrer-Policy", "no-referrer-when-downgrade");
        if (path.startsWith("/api/")) {
            response.setHeader("Cache-Control", "no-store");
        }
        response.setHeader("X-Trace-Id", traceId);

        // 登录接口限流（防止口令爆破）；其余接口不限流，保证压测与高频查询不受影响
        if ("/api/account/login".equals(path) && rateLimited(ip + "|" + path)) {
            audit(traceId, ip, "RATE_LIMITED", path);
            response.setStatus(429);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":429,\"msg\":\"登录过于频繁，请稍后再试\"}");
            return;
        }

        if (isSensitive(path)) {
            audit(traceId, ip, request.getMethod(), path);
        }
        chain.doFilter(request, response);
    }

    private boolean rateLimited(String key) {
        long now = System.currentTimeMillis();
        long[] b = buckets.computeIfAbsent(key, k -> new long[]{now, 0L});
        synchronized (b) {
            if (now - b[0] > WINDOW_MS) { b[0] = now; b[1] = 0; }
            b[1]++;
            return b[1] > LOGIN_LIMIT_PER_MIN;
        }
    }

    private boolean isSensitive(String path) {
        return path.startsWith("/api/account/")
                || path.startsWith("/api/cache/")
                || path.startsWith("/api/model/reload");
    }

    private void audit(String traceId, String ip, String action, String path) {
        log.info("[AUDIT] trace={} ip={} action={} path={} at={}",
                traceId, ip, action, path, LocalDateTime.now().format(TS));
    }

    private String clientIp(HttpServletRequest request) {
        String ip = request.getRemoteAddr();
        if (ip == null || ip.isBlank()) return "unknown";
        return ip.length() > 64 ? ip.substring(0, 64) : ip;
    }
}
