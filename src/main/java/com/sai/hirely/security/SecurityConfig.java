package com.sai.hirely.security;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;

import static org.springframework.http.HttpMethod.GET;

@Configuration
public class SecurityConfig {

    private final JwtFilter jwtFilter;

    @Autowired
    public SecurityConfig(JwtFilter jwtFilter) {
        this.jwtFilter = jwtFilter;
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http, JwtFilter jwtFilter) throws Exception {
        http.cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        // Rule order matters: the first match wins, so keep specific rules above broader ones.
                        // Every route must be listed here; anything unlisted is denied (see the last line).
                        .requestMatchers("/actuator/**").permitAll()
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .requestMatchers("/login/**", "/signup/**").permitAll()
                        .requestMatchers("/auth/refresh", "/auth/logout").permitAll()   // authenticated by the refresh cookie, not a JWT
                        .requestMatchers("/auth/logout-all").authenticated()                // needs a valid access token (denyAll() would otherwise close it)
                        .requestMatchers("/error").permitAll()
                        .requestMatchers("/migrate-pass").permitAll()
                        // companies: public reads, everything else COMPANY (ownership is enforced in the controller/service)
                        .requestMatchers("/api/companies/me/**").hasRole("COMPANY")
                        .requestMatchers(GET, "/api/companies", "/api/companies/*").permitAll()
                        .requestMatchers("/api/companies/*").hasRole("COMPANY")
                        .requestMatchers("/api/departments/**").hasRole("COMPANY")
                        // candidate self-service
                        .requestMatchers("/api/candidates/**").hasRole("CANDIDATE")
                        .requestMatchers("/api/candidate-skills/**").hasRole("CANDIDATE")
                        .requestMatchers("/api/candidate-experiences/**").hasRole("CANDIDATE")
                        .requestMatchers("/api/files/upload/**").hasRole("CANDIDATE")
                        .requestMatchers("/api/notifications/**").hasRole("CANDIDATE")
                        .requestMatchers("/api/apply/**").hasRole("CANDIDATE")
                        .requestMatchers("/api/applications/me/**").hasRole("CANDIDATE")
                        // applications for a job (and their resumes): the job's company / hiring manager
                        .requestMatchers("/api/applications/**").hasAnyRole("HIRING_MANAGER", "COMPANY")
                        // job postings: public reads, COMPANY / HIRING_MANAGER writes
                        .requestMatchers("/api/post-job/mine").hasAnyRole("HIRING_MANAGER", "COMPANY")
                        .requestMatchers(GET, "/api/post-job/filter", "/api/post-job/*").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/post-job/filter").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/post-job").hasAnyRole("HIRING_MANAGER", "COMPANY")
                        .requestMatchers(HttpMethod.DELETE, "/api/post-job/*").hasAnyRole("HIRING_MANAGER", "COMPANY")
                        .requestMatchers("/api/hiring-managers/**").hasAnyRole("HIRING_MANAGER", "COMPANY")
                        // public catalogue and reviews
                        .requestMatchers(GET, "/api/catalog/**", "/api/skills").permitAll()
                        .requestMatchers(GET, "/api/company-reviews/company/*").permitAll()
                        .requestMatchers("/api/company-reviews/**").hasRole("CANDIDATE")
                        // deny by default: a route someone forgot to list is closed, not open to every logged-in account
                        .anyRequest().denyAll())
                // No/invalid credentials -> 401 (so the client can tell "sign in / refresh" from 403 "not allowed").
                .exceptionHandling(e -> e.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
    @Value("${app.cors.allowed-origin}")
    private String allowedOrigins;
    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(List.of("Authorization", "Content-Type", "Accept", "X-Requested-With", "Origin"));
        configuration.setExposedHeaders(List.of("Authorization"));
        configuration.setAllowCredentials(true);
        configuration.setMaxAge(3600L);
        configuration.setAllowedOriginPatterns(List.of(
                allowedOrigins.split(",")
        ));
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

}
