package cn.niubackup.server;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Minimal in-memory token-bucket rate limit for the unauthenticated
 * credential endpoints (walkthrough #5): account register/login/refresh,
 * admin login and QR-ticket creation are reachable from the public
 * interface and previously accepted unlimited attempts — with a BCrypt
 * verification per login attempt, that is both a password-guessing and a
 * CPU-exhaustion vector. Limits are per (client IP, path); exceeding the
 * limit answers 429 {"error":"rate_limited"}.
 *
 * Client IP is the connection's remote address: the current deployment
 * has no reverse proxy in front of the server, so X-Forwarded-For would
 * be client-controlled and worthless. If a proxy is ever put in front,
 * switch to its first X-Forwarded-For hop here.
 *
 * Single-instance deployment, so a local ConcurrentHashMap is enough;
 * no external rate-limit store is warranted.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RateLimitFilter extends OncePerRequestFilter {

    /** Requests per minute per (IP, path) for each guarded POST path. */
    private static final Map<String, Integer> LIMITS_PER_MINUTE = Map.of(
            "/api/auth/register", 10,
            "/api/auth/login", 10,
            "/api/auth/refresh", 10,
            "/api/admin/login", 5,
            "/api/pc-login/tickets", 10);

    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp,
                                    FilterChain chain) throws ServletException, IOException {
        Integer limit = "POST".equals(req.getMethod())
                ? LIMITS_PER_MINUTE.get(req.getRequestURI())
                : null;
        if (limit == null) {
            chain.doFilter(req, resp);
            return;
        }
        String key = req.getRemoteAddr() + "|" + req.getRequestURI();
        Bucket bucket = buckets.computeIfAbsent(key, k -> {
            evictStaleIfHuge();
            return new Bucket(limit);
        });
        if (!bucket.tryConsume(limit)) {
            resp.setStatus(429);
            resp.setContentType("application/json");
            resp.getWriter().write("{\"error\":\"rate_limited\"}");
            return;
        }
        chain.doFilter(req, resp);
    }

    /** Keep the map from growing without bound under IP churn. */
    private void evictStaleIfHuge() {
        if (buckets.size() < 8192) return;
        long cutoff = System.nanoTime() - 10L * 60 * 1_000_000_000L;
        buckets.entrySet().removeIf(e -> e.getValue().lastRefillNanos < cutoff);
    }

    /** Classic token bucket: capacity = per-minute limit, continuous refill. */
    private static final class Bucket {
        private double tokens;
        private long lastRefillNanos;

        Bucket(int capacity) {
            this.tokens = capacity;
            this.lastRefillNanos = System.nanoTime();
        }

        synchronized boolean tryConsume(int limitPerMinute) {
            long now = System.nanoTime();
            double refill = (now - lastRefillNanos) / 1_000_000_000.0 * (limitPerMinute / 60.0);
            tokens = Math.min(limitPerMinute, tokens + refill);
            lastRefillNanos = now;
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }
}
