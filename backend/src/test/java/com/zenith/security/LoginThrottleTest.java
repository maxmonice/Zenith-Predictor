package com.zenith.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class LoginThrottleTest {

    static class FakeClock extends Clock {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(java.time.ZoneId z) { return this; }
        public Instant instant() { return now; }
        void advance(Duration d) { now = now.plus(d); }
    }

    final FakeClock clock = new FakeClock();
    final LoginThrottle t = new LoginThrottle(3, Duration.ofMinutes(10), Duration.ofMinutes(5), 4, clock);

    void fail(String k, int n) { for (int i = 0; i < n; i++) t.recordFailure(k); }

    @Test void locksAfterMaxFailuresAndExpires() {
        fail("a", 2);
        assertThat(t.lockedFor("a")).isNull();
        fail("a", 1);
        assertThat(t.lockedFor("a")).isEqualTo(Duration.ofMinutes(5));
        clock.advance(Duration.ofMinutes(5));
        assertThat(t.lockedFor("a")).isNull();
        fail("a", 2); // counter restarted, not permanent
        assertThat(t.lockedFor("a")).isNull();
    }

    @Test void failuresOutsideWindowDoNotAccumulate() {
        fail("a", 2);
        clock.advance(Duration.ofMinutes(11));
        fail("a", 2);
        assertThat(t.lockedFor("a")).isNull();
    }

    @Test void successClearsAndKeysAreIndependent() {
        fail("a", 2);
        t.recordSuccess("a");
        fail("a", 2);
        assertThat(t.lockedFor("a")).isNull();
        fail("b", 3);
        assertThat(t.lockedFor("b")).isNotNull();
        assertThat(t.lockedFor("a")).isNull();
    }

    @Test void capEvictsOldest() {
        for (String k : new String[] {"1", "2", "3", "4", "5"}) fail(k, 1);
        assertThat(t.size()).isEqualTo(4);
    }

    @Test void filterReturns429WithRetryAfterAndSkipsChain() throws Exception {
        LoginThrottleFilter f = new LoginThrottleFilter(t);
        for (int i = 0; i < 3; i++) {
            MockHttpServletResponse r = new MockHttpServletResponse();
            f.doFilter(login("Bob"), r, new MockFilterChain() {
                @Override public void doFilter(jakarta.servlet.ServletRequest q, jakarta.servlet.ServletResponse s) {
                    ((MockHttpServletResponse) s).setStatus(401);
                }
            });
            assertThat(r.getStatus()).isEqualTo(401);
        }
        MockHttpServletResponse r = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        f.doFilter(login("bOB"), r, chain); // case-insensitive username
        assertThat(r.getStatus()).isEqualTo(429);
        assertThat(r.getHeader("Retry-After")).isEqualTo("300");
        assertThat(chain.getRequest()).isNull();
    }

    private static MockHttpServletRequest login(String user) {
        MockHttpServletRequest q = new MockHttpServletRequest("POST", "/api/auth/login");
        q.setRemoteAddr("10.0.0.1");
        q.setParameter("username", user);
        return q;
    }
}
