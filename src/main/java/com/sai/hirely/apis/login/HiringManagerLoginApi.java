package com.sai.hirely.apis.login;
import com.sai.hirely.dto.auth.AuthenticationRequest;
import com.sai.hirely.dto.auth.AuthenticationResponse;
import com.sai.hirely.security.JwtService;
import com.sai.hirely.security.details.CustomUserDetails;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.web.bind.annotation.*;

@RestController
public class HiringManagerLoginApi {
    private final JwtService jwtService;
    private final com.sai.hirely.security.refresh.AuthSessionService sessions;
    private final com.sai.hirely.security.ratelimit.AuthRateLimiter rateLimiter;
    private final DaoAuthenticationProvider authenticationProvider;
    private final com.sai.hirely.service.company.HiringManagerService hiringManagerService;
    private final com.sai.hirely.mappers.HiringManagerMapper hiringManagerMapper;

    public HiringManagerLoginApi(com.sai.hirely.security.ratelimit.AuthRateLimiter rateLimiter,
            com.sai.hirely.security.refresh.AuthSessionService sessions,
            JwtService jwtService,
                             @Qualifier("hiringManagerAuthenticationProvider") DaoAuthenticationProvider authenticationProvider,
                             com.sai.hirely.service.company.HiringManagerService hiringManagerService,
                             com.sai.hirely.mappers.HiringManagerMapper hiringManagerMapper) {
        this.jwtService = jwtService;
        this.sessions = sessions;
        this.rateLimiter = rateLimiter;
        this.authenticationProvider = authenticationProvider;
        this.hiringManagerService = hiringManagerService;
        this.hiringManagerMapper = hiringManagerMapper;
    }

    @PostMapping("/login/hiring-manager")
    public ResponseEntity<AuthenticationResponse> hiringManagerLogin(
            @Valid @RequestBody AuthenticationRequest request,
            jakarta.servlet.http.HttpServletRequest httpRequest,
            jakarta.servlet.http.HttpServletResponse response) {
        rateLimiter.check(com.sai.hirely.security.ratelimit.AuthRateLimiter.LOGIN, com.sai.hirely.security.details.AccountType.HIRING_MANAGER, httpRequest, request.username());
        Authentication auth = authenticationProvider.authenticate(new UsernamePasswordAuthenticationToken(
                request.username(),request.password()
        ));
        return ResponseEntity.ok(sessions.start((CustomUserDetails) auth.getPrincipal(), response));
    }

    @PostMapping("/signup/hiring-manager")
    public ResponseEntity<AuthenticationResponse> hiringManagerSignUp(
            @RequestBody com.sai.hirely.dto.auth.HiringManagerSignupRequest request,
            jakarta.servlet.http.HttpServletRequest httpRequest,
            jakarta.servlet.http.HttpServletResponse response) {
        rateLimiter.check(com.sai.hirely.security.ratelimit.AuthRateLimiter.SIGNUP, com.sai.hirely.security.details.AccountType.HIRING_MANAGER, httpRequest, request.email());
        com.sai.hirely.models.company.HiringManager savedManager = hiringManagerService.addHiringManager(
                hiringManagerMapper.toEntity(request),
                request.departmentId()
        );
        CustomUserDetails userDetails = new CustomUserDetails(
                savedManager.getId(),
                savedManager.getEmail(),
                savedManager.getPassword(),
                java.util.Collections.singletonList(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_HIRING_MANAGER")),
                com.sai.hirely.security.details.AccountType.HIRING_MANAGER
        );
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(sessions.start(userDetails, response));
    }
}
