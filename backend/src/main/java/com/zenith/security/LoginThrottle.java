package com.zenith.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/** In-memory failed-login counter per key; see SecurityConfig for the limits of this approach. */
public class LoginThrottle {

    private static final class Entry {
        int failures;
        Instant windowStart;
        Instant lockedUntil;
    }

    private final int maxFailures;
    private final Duration window;
    private final Duration lockout;
    private final int maxKeys;
    private final Clock clock;
    private final Map<String, Entry> entries = new LinkedHashMap<>(); // insertion order = oldest first

    public LoginThrottle(int maxFailures, Duration window, Duration lockout, int maxKeys, Clock clock) {
        this.maxFailures = maxFailures;
        this.window = window;
        this.lockout = lockout;
        this.maxKeys = maxKeys;
        this.clock = clock;
    }

    /** Remaining lockout, or null if the key may attempt a login. */
    public synchronized Duration lockedFor(String key) {
        Entry e = entries.get(key);
        if (e == null) return null;
        Instant now = clock.instant();
        if (e.lockedUntil != null && now.isBefore(e.lockedUntil)) return Duration.between(now, e.lockedUntil);
        if (expired(e, now)) entries.remove(key);
        return null;
    }

    public synchronized void recordFailure(String key) {
        Instant now = clock.instant();
        Entry e = entries.get(key);
        if (e != null && expired(e, now)) { entries.remove(key); e = null; }
        if (e == null) {
            if (entries.size() >= maxKeys) evict(now);
            e = new Entry();
            e.windowStart = now;
            entries.put(key, e);
        }
        if (++e.failures >= maxFailures) {
            e.lockedUntil = now.plus(lockout);
            e.failures = 0;
            e.windowStart = now;
        }
    }

    public synchronized void recordSuccess(String key) {
        entries.remove(key);
    }

    synchronized int size() {
        return entries.size();
    }

    private boolean expired(Entry e, Instant now) {
        if (e.lockedUntil != null && now.isBefore(e.lockedUntil)) return false;
        return !now.isBefore(e.windowStart.plus(window));
    }

    private void evict(Instant now) {
        for (Iterator<Entry> it = entries.values().iterator(); it.hasNext(); ) {
            if (expired(it.next(), now)) it.remove();
        }
        if (entries.size() >= maxKeys) { // still full: drop the oldest
            Iterator<String> it = entries.keySet().iterator();
            it.next();
            it.remove();
        }
    }
}
