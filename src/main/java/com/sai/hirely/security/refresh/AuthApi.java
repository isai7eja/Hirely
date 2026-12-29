package com.sai.hirely.security.refresh;

import com.sai.hirely.dto.auth.AuthenticationResponse;
import com.sai.hirely.security.details.CustomUserDetails;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

@RestController
@RequestMapping("/auth")
public class AuthApi {

    private final AuthSessionService sessions;
    private final RefreshProperties props;
    private final CorsConfiguration originPolicy = new CorsConfiguration();

    public AuthApi(AuthSessionService sessions, RefreshProperties props,
                   @Value("${app.cors.allowed-origin}") String allowedOrigins) {
        this.sessions = sessions;
        this.props = props;
        this.originPolicy.setAllowedOriginPatterns(List.of(allowedOrigins.split(",")));
    }

    /** Exchanges the refresh cookie for a new access token (and a rotated cookie). */
    @PostMapping("/refresh")
    public ResponseEntity<AuthenticationResponse> refresh(HttpServletRequest req, HttpServletResponse res) {
        requireTrustedOrigin(req);
        return ResponseEntity.ok(sessions.refresh(cookie(req), res));
    }

    /** Ends this device's session. */
    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest req, HttpServletResponse res) {
        requireTrustedOrigin(req);
        sessions.logout(cookie(req), res);
        return ResponseEntity.noContent().build();
    }

    /** Ends every session of the signed-in account (needs a valid access token). */
    @PostMapping("/logout-all")
    public ResponseEntity<Void> logoutAll(@AuthenticationPrincipal CustomUserDetails user,
                                          HttpServletRequest req, HttpServletResponse res) {
        requireTrustedOrigin(req);
        sessions.logoutAll(user, res);
        return ResponseEntity.noContent().build();
    }

    /**
     * Cookie-authenticated endpoints must not be drivable from another site. SameSite already blocks that in
     * modern browsers; this is the second lock (and the only one if SameSite has to be None for cross-site hosting).
     * Requests without an Origin header (curl, server-to-server) carry no ambient browser cookies, so they pass.
     */
    private void requireTrustedOrigin(HttpServletRequest req) {
        String origin = req.getHeader("Origin");
        if (origin != null && originPolicy.checkOrigin(origin) == null) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Origin not allowed");
        }
    }

    private String cookie(HttpServletRequest req) {
        if (req.getCookies() == null) return null;
        for (var c : req.getCookies()) {
            if (c.getName().equals(props.getCookie().getName())) return c.getValue();
        }
        return null;
    }
}
