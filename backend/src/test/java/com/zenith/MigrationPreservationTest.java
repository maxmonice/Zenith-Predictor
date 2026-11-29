package com.zenith;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** V4–V6 must be additive: data written under V3 (the first M2.2 schema) survives the upgrade unchanged. */
@Testcontainers(disabledWithoutDocker = true)
class MigrationPreservationTest {

    @Container // per test: each test migrates from an empty database
    PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Test
    void v3DataSurvivesV4() throws Exception {
        flyway("3").migrate();
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute("insert into app_user (username, password_hash) values ('admin', '{bcrypt}x')");
            s.execute("insert into coin (symbol, name) values ('BTC', 'Bitcoin')");
            s.execute("insert into coin_provider_ref (coin_id, provider, external_id) values (1, 'coinmarketcap', '1')");
            s.execute("insert into coin_provider_ref (coin_id, provider, external_id, quote_asset, verified_at, verification) "
                + "values (1, 'binance', 'BTCUSDT', 'USDT', now(), 'close 59500, 0.05%')");
            s.execute("insert into market_snapshot (coin_id, captured_at, price_usd, source_id, retrieved_at) "
                + "values (1, timestamptz '2026-11-28 00:45:00Z', 59471, (select id from source where name = 'CoinMarketCap'), now())");
            s.execute("insert into universe_membership (coin_id, valid_from, rule_version, reason) values (1, date '2026-11-01', 'v2', 'always included')");
            s.execute("insert into job_run (job_name, started_at, status) values ('universe-rebuild', now(), 'SUCCEEDED')");
        }

        assertThat(flyway(null).migrate().migrationsExecuted).isEqualTo(4); // V4 + V5 + V6 + V7

        try (Connection c = connect(); Statement s = c.createStatement()) {
            assertThat(one(s, "select count(*) from app_user")).isEqualTo("1");
            assertThat(one(s, "select count(*) from coin")).isEqualTo("1");
            assertThat(one(s, "select count(*) from job_run")).isEqualTo("1");
            assertThat(one(s, "select string_agg(provider || '=' || external_id || '/' || status || '/' || match_method, ',' order by provider) "
                + "from coin_provider_ref")).isEqualTo("binance=BTCUSDT/ACTIVE/LEGACY_SYMBOL_PRICE,coinmarketcap=1/ACTIVE/PRIMARY_CREATED");
            assertThat(one(s, "select verification from coin_provider_ref where provider = 'binance'")).isEqualTo("close 59500, 0.05%");
            assertThat(one(s, "select price_usd::text || '/' || circulating_supply_basis || '/' || fdv_basis from market_snapshot"))
                .isEqualTo("59471.000000000000000000/REPORTED/REPORTED");
            assertThat(one(s, "select valid_from || '/' || last_confirmed || '/' || reason from universe_membership"))
                .isEqualTo("2026-11-01/2026-11-01/always included");
            assertThat(one(s, "select count(*) from source where name in ('CoinPaprika', 'CoinLore')")).isEqualTo("2");

            // Only ACTIVE mappings must be unique; history rows can repeat an external id.
            s.execute("insert into coin (symbol, name) values ('BTC2', 'Other')");
            assertThatThrownBy(() -> s.execute("insert into coin_provider_ref (coin_id, provider, external_id) values (2, 'binance', 'BTCUSDT')"))
                .isInstanceOf(SQLException.class);
            s.execute("insert into coin_provider_ref (coin_id, provider, external_id, status, inactive_reason) "
                + "values (2, 'binance', 'BTCUSDT', 'INACTIVE', 'superseded')");
        }
    }

    @Test
    void v6SupersedesOnlyReplacedCyclesAndAttributesOnlyCoinLoreNotes() throws Exception {
        flyway("5").migrate();
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute("insert into universe_cycle (provider, started_at, candidates, status) values "
                + "('coinpaprika', timestamptz '2026-11-29 00:16Z', 60, 'ENRICHING'), "
                + "('coinpaprika', timestamptz '2026-11-29 01:16Z', 60, 'COMPLETE'), "
                + "('other', timestamptz '2026-11-29 02:00Z', 5, 'ENRICHING')");
            s.execute("insert into coin (symbol, name) values ('BTC', 'Bitcoin')");
            s.execute("insert into market_snapshot (coin_id, captured_at, price_usd, source_id, retrieved_at, circulating_supply_basis, "
                + "fdv_basis, cross_check_status, cross_check_note) values "
                + "(1, timestamptz '2026-11-29 00:16Z', 1, (select id from source where name = 'CoinPaprika'), timestamptz '2026-11-29 00:16Z', "
                + "'DERIVED', 'DERIVED_MAX_SUPPLY', 'OK', 'CoinLore id 90: price 1'), "
                + "(1, timestamptz '2026-11-29 01:16Z', 1, (select id from source where name = 'CoinPaprika'), timestamptz '2026-11-29 01:16Z', "
                + "'DERIVED', 'DERIVED_MAX_SUPPLY', 'UNAVAILABLE', 'timeout')");
        }

        assertThat(flyway("6").migrate().migrationsExecuted).isEqualTo(1);

        try (Connection c = connect(); Statement s = c.createStatement()) {
            assertThat(one(s, "select string_agg(id || ':' || status || ':' || coalesce((superseded_at at time zone 'UTC')::text, '-'), ',' order by id) from universe_cycle"))
                .isEqualTo("1:SUPERSEDED:2026-11-29 01:16:00,2:COMPLETE:-,3:ENRICHING:-");
            assertThat(one(s, "select string_agg(coalesce(x.name, '-') || '/' || coalesce((ms.cross_check_at at time zone 'UTC')::text, '-'), ',' order by ms.captured_at) "
                + "from market_snapshot ms left join source x on x.id = ms.cross_check_source_id"))
                .isEqualTo("CoinLore/2026-11-29 00:16:00,-/-");
            assertThat(one(s, "select count(*) from market_snapshot where circulating_supply_basis = 'DERIVED'")).isEqualTo("2");
            assertThatThrownBy(() -> s.execute("insert into universe_cycle (provider, started_at, candidates, status) "
                + "values ('other', now(), 1, 'ENRICHING')")).isInstanceOf(SQLException.class);
        }
    }

    private Flyway flyway(String target) {
        var cfg = Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .locations("classpath:db/migration");
        if (target != null) cfg.target(target);
        return cfg.load();
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    private static String one(Statement s, String sql) throws SQLException {
        try (ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }
}
