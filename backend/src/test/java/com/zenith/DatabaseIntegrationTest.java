package com.zenith;

import com.zenith.security.AppUserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Real PostgreSQL 16: Flyway V1 applies, JPA mappings validate, admin is bootstrapped. Skipped without Docker. */
@SpringBootTest(properties = {
    "zenith.admin.username=admin",
    "zenith.admin.password=integration-test-password"
})
@Testcontainers(disabledWithoutDocker = true)
class DatabaseIntegrationTest {

    @Container @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired AppUserRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired JdbcTemplate jdbc;

    @Test
    void adminIsCreatedOnceWithHashedPassword() {
        assertThat(users.count()).isEqualTo(1);
        assertThat(encoder.matches("integration-test-password", users.findByUsername("admin").orElseThrow().getPasswordHash())).isTrue();
    }

    @Test
    void candleConstraintsRejectBadRows() {
        jdbc.update("insert into source(name, type) values ('test-src', 'DATA_PROVIDER')");
        jdbc.update("insert into coin(symbol, name) values ('TST', 'Test')");
        String insert = "insert into daily_candle(coin_id, day, open, high, low, close, source_id, retrieved_at, quality) "
            + "values ((select id from coin where symbol='TST'), date '2026-01-01', ?, ?, ?, ?, (select id from source where name='test-src'), now(), ?)";

        assertThatThrownBy(() -> jdbc.update(insert, null, null, null, 0, "CLOSE_ONLY"))      // close must be > 0
            .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(insert, null, null, null, 10, "FULL"))           // FULL needs OHLC
            .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(insert, 10, 9, 11, 10, "FULL"))                  // high < low
            .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.update(insert, 10, 12, 9, 11, "FULL")).isEqualTo(1);
    }
}
