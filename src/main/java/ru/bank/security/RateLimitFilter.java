package ru.bank.security;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import org.springframework.web.filter.OncePerRequestFilter;
import ru.bank.config.AppProperties;

/**
 * Ограничение частоты запросов по IP до аутентификации; отдельный, более строгий лимит для /api/auth/**.
 * Состояние в памяти экземпляра. При нескольких репликах основной лимит выносится на API Gateway / Redis.
 * За обратным прокси нужен корректный client IP (forward-headers-strategy), иначе лимит общий на прокси.
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private final AppProperties.RateLimit cfg;
    private final Cache<String, TokenBucket> general = Caffeine.newBuilder()
            .maximumSize(100_000).expireAfterAccess(Duration.ofMinutes(10)).build();
    private final Cache<String, TokenBucket> login = Caffeine.newBuilder()
            .maximumSize(100_000).expireAfterAccess(Duration.ofMinutes(10)).build();

    public RateLimitFilter(AppProperties props) {
        this.cfg = props.rateLimit();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String ip = request.getRemoteAddr();
        boolean isLogin = request.getRequestURI().startsWith("/api/auth/");
        TokenBucket bucket = isLogin
                ? login.get(ip, k -> new TokenBucket(cfg.loginCapacity(), cfg.loginRefillPerMinute() / 60.0))
                : general.get(ip, k -> new TokenBucket(cfg.capacity(), cfg.refillPerSecond()));
        if (!bucket.tryConsume()) {
            response.setHeader("Retry-After", "1");
            FilterResponses.write(response, 429, "RATE_LIMITED", "Too many requests");
            return;
        }
        chain.doFilter(request, response);
    }
}
