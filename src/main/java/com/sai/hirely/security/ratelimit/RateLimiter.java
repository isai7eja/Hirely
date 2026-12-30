package com.sai.hirely.security.ratelimit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Token-bucket rate limiter backed by Redis. The whole decision runs in one Lua script
 * ({@code redis/rate-limit.lua}), so it is atomic across threads and app instances, and it uses Redis's own clock.
 *
 * <p>Fails open: if Redis is unreachable the request is allowed and a warning is logged. This limiter is a
 * protection, not a source of truth, so an outage must not lock everyone out of login.
 */
@Service
public class RateLimiter {
    private static final Logger log = LoggerFactory.getLogger(RateLimiter.class);

    public record Decision(boolean allowed, long retryAfterSeconds) {
        static final Decision ALLOW = new Decision(true, 0);
    }

    private final StringRedisTemplate redis;
    private final RateLimitProperties props;
    private final DefaultRedisScript<List> script;

    public RateLimiter(StringRedisTemplate redis, RateLimitProperties props) {
        this.redis = redis;
        this.props = props;
        this.script = new DefaultRedisScript<>();
        this.script.setLocation(new ClassPathResource("redis/rate-limit.lua"));
        this.script.setResultType(List.class);
    }

    /** Takes one token from the bucket {@code key} using the limits of {@code rule}. */
    public Decision tryAcquire(String rule, String key) {
        if (!props.isEnabled()) {
            return Decision.ALLOW;
        }
        RateLimitProperties.Rule r = props.getRules().get(rule);
        if (r == null || r.getCapacity() <= 0 || r.getWindow() == null || r.getWindow().isZero()) {
            log.warn("Rate-limit rule '{}' is missing or invalid; not limiting", rule);
            return Decision.ALLOW;
        }
        try {
            List<?> res = redis.execute(script, List.of("rl:" + rule + ":" + key),
                    Integer.toString(r.getCapacity()), Long.toString(r.getWindow().toMillis()));
            if (res == null || res.size() < 2) {
                return Decision.ALLOW;
            }
            boolean allowed = ((Number) res.get(0)).longValue() == 1;
            long retryMs = ((Number) res.get(1)).longValue();
            return allowed ? Decision.ALLOW : new Decision(false, Math.max(1, (retryMs + 999) / 1000));
        } catch (RuntimeException e) {
            log.warn("Rate limiter unavailable ({}); allowing request for rule '{}'", e.getClass().getSimpleName(), rule);
            return Decision.ALLOW;
        }
    }
}
