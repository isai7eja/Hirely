package com.sai.hirely.security.refresh;

import com.sai.hirely.dto.auth.AuthenticationResponse;
import com.sai.hirely.security.JwtService;
import com.sai.hirely.security.details.CustomUserDetails;
import com.sai.hirely.security.details.UserDetailsServiceFactory;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;

/** Login sessions: short-lived access JWT + rotating, Redis-backed refresh token in an httpOnly cookie. */
@Service
public class AuthSessionService {

    private final JwtService jwtService;
    private final RefreshTokenStore store;
    private final RefreshProperties props;
    private final UserDetailsServiceFactory userDetailsFactory;

    public AuthSessionService(JwtService jwtService, RefreshTokenStore store, RefreshProperties props,
                              UserDetailsServiceFactory userDetailsFactory) {
        this.jwtService = jwtService;
        this.store = store;
        this.props = props;
        this.userDetailsFactory = userDetailsFactory;
    }

    /** Login / signup: new family, refresh cookie on the response, access token in the body. */
    public AuthenticationResponse start(CustomUserDetails user, HttpServletResponse res) {
        String refresh = store.issueNewFamily(user.getType(), user.getId(), user.getUsername());
        setCookie(res, refresh, props.ttl());
        return new AuthenticationResponse(jwtService.generateToken(user), user.getUsername());
    }

    public AuthenticationResponse refresh(String raw, HttpServletResponse res) {
        if (raw == null || raw.isBlank()) {
            throw unauthorized(res, false);
        }
        RefreshTokenStore.Consumed c = store.consume(raw);
        switch (c.status()) {
            case MISSING -> throw unauthorized(res, true);
            case USED -> {
                long sinceUse = System.currentTimeMillis() - c.usedAtMs();
                if (sinceUse <= props.reuseGrace().toMillis()) {
                    // Probably two tabs racing on the same cookie. Reject this call, leave the family
                    // and the cookie alone: the winner's new cookie is already on its way to the browser.
                    throw unauthorized(res, false);
                }
                // A token that was already rotated away is being replayed later: treat as theft.
                store.revokeFamily(c.record().familyId());
                throw unauthorized(res, true);
            }
            case OK -> { /* fall through */ }
        }
        RefreshTokenStore.Record rec = c.record();
        if (store.isFamilyRevoked(rec.familyId()) || store.isIssuedBeforeCutoff(rec)
                || rec.familyExpiresAtMs() <= System.currentTimeMillis()) {
            throw unauthorized(res, true);
        }
        // Re-check the account every refresh: deleted accounts stop here, role changes take effect here.
        CustomUserDetails user;
        try {
            user = (CustomUserDetails) userDetailsFactory.getUserDetailsService(rec.type()).loadUserByUsername(rec.email());
        } catch (Exception e) {
            store.revokeFamily(rec.familyId());
            throw unauthorized(res, true);
        }
        String next = store.rotate(rec);
        long remaining = rec.familyExpiresAtMs() - System.currentTimeMillis();
        setCookie(res, next, Duration.ofMillis(Math.max(1, remaining)));
        return new AuthenticationResponse(jwtService.generateToken(user), user.getUsername());
    }

    /** Ends this device's session. Idempotent; never fails. */
    public void logout(String raw, HttpServletResponse res) {
        if (raw != null && !raw.isBlank()) {
            store.peek(raw).ifPresent(r -> store.revokeFamily(r.familyId()));
        }
        clearCookie(res);
    }

    /** Ends every session of this account. */
    public void logoutAll(CustomUserDetails user, HttpServletResponse res) {
        store.revokeAllFor(user.getType(), user.getId());
        clearCookie(res);
    }

    private ResponseStatusException unauthorized(HttpServletResponse res, boolean clear) {
        if (clear) clearCookie(res);
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Session expired. Please sign in again.");
    }

    private void setCookie(HttpServletResponse res, String value, Duration maxAge) {
        res.addHeader(HttpHeaders.SET_COOKIE, build(value, maxAge).toString());
    }

    private void clearCookie(HttpServletResponse res) {
        res.addHeader(HttpHeaders.SET_COOKIE, build("", Duration.ZERO).toString());
    }

    private ResponseCookie build(String value, Duration maxAge) {
        RefreshProperties.Cookie c = props.getCookie();
        ResponseCookie.ResponseCookieBuilder b = ResponseCookie.from(c.getName(), value)
                .httpOnly(true)
                .secure(c.isSecure())
                .sameSite(c.getSameSite())
                .path(c.getPath())
                .maxAge(maxAge);
        if (c.getDomain() != null && !c.getDomain().isBlank()) b.domain(c.getDomain());
        return b.build();
    }
}
