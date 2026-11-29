package com.zenith;

import com.zenith.security.AppUserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Real PostgreSQL 16: Flyway migrations apply, JPA mappings validate, admin is bootstrapped. Skipped without Docker. */
@SpringBootTest(properties = {
    "zenith.admin.username=admin",
    "zenith.admin.password=integration-test-password"
})
@Testcontainers(disabledWithoutDocker = true)
@Import(TestcontainersConfig.class)
class DatabaseIntegrationTest {

    @Autowired AppUserRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired org.springframework.jdbc.core.simple.JdbcClient jdbcClient;

    @Test
    void requestBudgetIsPersistentAcrossInstancesAndHonoursProviderBlocks() {
        java.time.Instant t0 = java.time.Instant.parse("2026-11-29T00:00:00Z");
        var clock = java.time.Clock.fixed(t0, java.time.ZoneOffset.UTC);
        var budget = new com.zenith.ingestion.provider.RequestBudget("budget-test", 3, jdbcClient, clock);
        assertThat(budget.tryAcquire()).isTrue();
        assertThat(budget.tryAcquire()).isTrue();
        assertThat(budget.tryAcquire()).isTrue();
        assertThat(budget.tryAcquire()).isFalse();

        // A restart (new instance) still sees the calls made this hour.
        var restarted = new com.zenith.ingestion.provider.RequestBudget("budget-test", 3, jdbcClient, clock);
        assertThat(restarted.remaining()).isZero();

        // After the rolling hour, calls are allowed again — until the provider blocks us.
        var later = new com.zenith.ingestion.provider.RequestBudget("budget-test", 3, jdbcClient,
            java.time.Clock.fixed(t0.plusSeconds(3660), java.time.ZoneOffset.UTC));
        assertThat(later.remaining()).isEqualTo(3);
        later.block(java.time.Duration.ofHours(1), "402 soft_limit 60 requests per hour");
        later.block(java.time.Duration.ofMinutes(5), "shorter block must not shorten the existing one");
        assertThat(later.tryAcquire()).isFalse();
        assertThat(later.blockedUntil()).contains(t0.plusSeconds(3660 + 3600));
        assertThat(new com.zenith.ingestion.provider.RequestBudget("budget-test", 3, jdbcClient,
            java.time.Clock.fixed(t0.plusSeconds(3660 + 3601), java.time.ZoneOffset.UTC)).remaining()).isEqualTo(3);
    }

    @Test
    void adminIsCreatedOnceWithHashedPassword() {
        assertThat(users.count()).isEqualTo(1);
        assertThat(encoder.matches("integration-test-password", users.findByUsername("admin").orElseThrow().getPasswordHash())).isTrue();
    }

    @Test
    void candleConstraintsRejectBadRows() {
        jdbc.update("insert into source(name, type) values ('test-src', 'DATA_PROVIDER')");
        jdbc.update("insert into coin(symbol, name) values ('TST', 'Test')");
        String insert = "insert into daily_candle(coin_id, day, open, high, low, close, source_id, retrieved_at, quality, market_id, open_time, candle_kind, quote_asset) "
            + "values ((select id from coin where symbol='TST'), date '2026-01-01', ?, ?, ?, ?, (select id from source where name='test-src'), now(), ?, "
            + "'TSTUSDT', timestamptz '2026-01-01 00:00:00Z', 'VENUE', 'USDT')";

        assertThatThrownBy(() -> jdbc.update(insert, null, null, null, 0, "CLOSE_ONLY"))      // close must be > 0
            .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(insert, null, null, null, 10, "FULL"))           // FULL needs OHLC
            .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(insert, 10, 9, 11, 10, "FULL"))                  // high < low
            .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.update(insert, 10, 12, 9, 11, "FULL")).isEqualTo(1);
        assertThatThrownBy(() -> jdbc.update(insert.replace(", quote_asset)", ")").replace(", 'VENUE', 'USDT')", ", 'VENUE')")
                    .replace("date '2026-01-01'", "date '2026-01-02'"),
                10, 12, 9, 11, "FULL"))                                                         // quote asset is mandatory
            .isInstanceOf(DataIntegrityViolationException.class);
    }
}
