package com.sai.hirely.security.ratelimit;

import com.sai.hirely.security.details.AccountType;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

/**
 * Applies the login and signup rules. Two independent buckets are checked, because they stop different attacks:
 * per IP (one machine, many accounts) and per account email (many machines, one account). Both must have budget.
 *
 * <p>The email is hashed before it goes into a Redis key so addresses are not stored there.
 */
@Component
public class AuthRateLimiter {
    public static final String LOGIN = "login";
    public static final String SIGNUP = "signup";

    private final RateLimiter limiter;

    public AuthRateLimiter(RateLimiter limiter) {
        this.limiter = limiter;
    }

    /** @param action {@link #LOGIN} or {@link #SIGNUP}; selects the {@code <action>-ip} and {@code <action>-email} rules */
    public void check(String action, AccountType type, HttpServletRequest request, String email) {
        enforce(limiter.tryAcquire(action + "-ip", request.getRemoteAddr()));
        if (email != null && !email.isBlank()) {
            enforce(limiter.tryAcquire(action + "-email", type + ":" + sha256(email.trim().toLowerCase(Locale.ROOT))));
        }
    }

    private static void enforce(RateLimiter.Decision d) {
        if (!d.allowed()) {
            throw new TooManyRequestsException(d.retryAfterSeconds());
        }
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
