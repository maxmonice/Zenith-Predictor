package com.zenith.ingestion.provider;

import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

/**
 * Persistent rolling-hour request budget for a quota-limited provider. Every call is logged, so the cap holds across
 * restarts; provider blocks (402/429 with Retry-After) are stored and honoured by every caller.
 */
public class RequestBudget {

    private final String provider;
    private final int perHour;
    private final JdbcClient db;
    private final Clock clock;

    public RequestBudget(String provider, int perHour, JdbcClient db, Clock clock) {
        this.provider = provider;
        this.perHour = perHour;
        this.db = db;
        this.clock = clock;
    }

    /** Records one call and returns true if allowed now; false if blocked or the hourly budget is spent. */
    public synchronized boolean tryAcquire() {
        if (blockedUntil().isPresent() || remaining() <= 0) return false;
        db.sql("insert into provider_request_log (provider, requested_at) values (?, ?)").params(provider, ts(clock.instant())).update();
        return true;
    }

    /** Calls still allowed in the current rolling hour (0 while blocked). */
    public int remaining() {
        if (blockedUntil().isPresent()) return 0;
        long used = db.sql("select count(*) from provider_request_log where provider = ? and requested_at > ?")
            .params(provider, ts(clock.instant().minus(Duration.ofHours(1)))).query(Long.class).single();
        return (int) Math.max(0, perHour - used);
    }

    public Optional<Instant> blockedUntil() {
        return db.sql("select blocked_until from provider_quota where provider = ? and blocked_until > ?")
            .params(provider, ts(clock.instant())).query(OffsetDateTime.class).optional().map(OffsetDateTime::toInstant);
    }

    /** Stores a provider-imposed block; never shortens an existing one. */
    public void block(Duration duration, String reason) {
        Instant until = clock.instant().plus(duration);
        db.sql("""
            insert into provider_quota (provider, blocked_until, reason, updated_at) values (?, ?, ?, now())
            on conflict (provider) do update set
                blocked_until = greatest(coalesce(provider_quota.blocked_until, excluded.blocked_until), excluded.blocked_until),
                reason = excluded.reason, updated_at = now()""")
            .params(provider, ts(until), reason == null ? null : reason.substring(0, Math.min(500, reason.length()))).update();
    }

    public String provider() { return provider; }

    public int perHour() { return perHour; }

    private static OffsetDateTime ts(Instant i) {
        return OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }
}
