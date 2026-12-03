package com.zenith.security;

import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.logout.HttpStatusReturningLogoutSuccessHandler;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;

/**
 * Session-cookie auth for a same-origin SPA. JSON-style status codes instead of redirects;
 * CSRF token in the XSRF-TOKEN cookie, echoed back by the client in X-XSRF-TOKEN.
 */
@Configuration
public class SecurityConfig {

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http,
            @Value("${zenith.security.login-throttle.enabled:true}") boolean throttleEnabled,
            @Value("${zenith.security.login-throttle.max-failures:10}") int maxFailures,
            @Value("${zenith.security.login-throttle.window:10m}") Duration window,
            @Value("${zenith.security.login-throttle.lockout:5m}") Duration lockout) throws Exception {
        if (throttleEnabled) {
            http.addFilterBefore(new LoginThrottleFilter(new LoginThrottle(maxFailures, window, lockout, 10_000, Clock.systemUTC())),
                UsernamePasswordAuthenticationFilter.class);
        }
        http
            .authorizeHttpRequests(auth -> auth
                // /error is Spring's error dispatch: without this, a 403 (e.g. bad CSRF) surfaces as 401.
                .requestMatchers("/api/auth/csrf", "/error").permitAll()
                .anyRequest().authenticated())
            // shortcut: login throttling is in-memory, keyed by remote address + username, on one instance only: state resets on
            // restart, and behind a reverse proxy the remote address is the proxy's (so all users share it); upgrade to a shared
            // store plus trusted X-Forwarded-For handling before multi-instance or proxied deploys.
            .formLogin(form -> form
                .loginProcessingUrl("/api/auth/login")
                .successHandler((req, res, auth) -> res.setStatus(HttpStatus.NO_CONTENT.value()))
                .failureHandler((req, res, ex) -> res.setStatus(HttpStatus.UNAUTHORIZED.value())))
            .logout(logout -> logout
                .logoutUrl("/api/auth/logout")
                .logoutSuccessHandler(new HttpStatusReturningLogoutSuccessHandler(HttpStatus.NO_CONTENT)))
            .exceptionHandling(ex -> ex.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
            // Plain (non-XOR) handler: the SPA echoes the raw cookie value, which is safe for a header-borne token.
            .csrf(csrf -> csrf
                .csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
                .csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler()));
        return http.build();
    }

    @Bean
    UserDetailsService userDetailsService(AppUserRepository users) {
        return username -> users.findByUsername(username)
            .map(u -> User.withUsername(u.getUsername()).password(u.getPasswordHash()).build())
            .orElseThrow(() -> new UsernameNotFoundException(username));
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder(); // bcrypt, stored with {bcrypt} prefix
    }
}
