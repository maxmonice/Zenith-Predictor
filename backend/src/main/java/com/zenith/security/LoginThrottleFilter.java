package com.zenith.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;

/** Throttles POST /api/auth/login; runs after CsrfFilter so CSRF is still enforced first. */
public class LoginThrottleFilter extends OncePerRequestFilter {

    private final LoginThrottle throttle;

    public LoginThrottleFilter(LoginThrottle throttle) {
        this.throttle = throttle;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !("POST".equals(request.getMethod()) && (request.getContextPath() + "/api/auth/login").equals(request.getRequestURI()));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String user = req.getParameter("username");
        String key = req.getRemoteAddr() + "|" + (user == null ? "" : user.toLowerCase(Locale.ROOT));
        Duration wait = throttle.lockedFor(key);
        if (wait != null) { // same response whether or not the username exists
            res.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            res.setHeader("Retry-After", String.valueOf(Math.max(1, (wait.toMillis() + 999) / 1000)));
            res.setContentType("text/plain");
            res.getWriter().write("Too many failed login attempts");
            return;
        }
        chain.doFilter(req, res);
        int status = res.getStatus();
        if (status == HttpStatus.UNAUTHORIZED.value()) throttle.recordFailure(key);
        else if (status == HttpStatus.NO_CONTENT.value()) throttle.recordSuccess(key);
    }
}
