package com.zenith;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V9–V11 on a fresh database and on existing data: terms, footer correction, provenance, constraints, quarantine, and the
 * guarded deletion of PROHIBITED content (V11).
 */
@Testcontainers(disabledWithoutDocker = true)
class ResearchMigrationTest {

    @Container // per test: each test migrates its own database
    PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final String TERMS = "Agave (Solana validator)=UNVERIFIED,Bitcoin Core=UNVERIFIED,Bitcoin Magazine=UNVERIFIED,"
        + "CoinDesk=UNVERIFIED,Cointelegraph=PROHIBITED,CryptoSlate=PERMITTED,Decrypt=PROHIBITED,Ethereum Foundation Blog=PROHIBITED,"
        + "The Block=PROHIBITED,U.S. SEC=CONDITIONAL,go-ethereum=UNVERIFIED";

    @Test
    void aFreshDatabaseStartsWithTermsEnforcedAndNothingQuarantined() throws Exception {
        assertThat(Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .locations("classpath:db/migration").load().migrate().success).isTrue();
        try (Connection c = connect(); Statement s = c.createStatement()) {
            assertThat(one(s, "select string_agg(name || '=' || terms_status, ',' order by name collate \"C\") from source where type <> 'DATA_PROVIDER'"))
                .isEqualTo(TERMS);
            assertThat(one(s, "select string_agg(s.name, ',' order by s.name) from feed f join source s on s.id = f.source_id where not f.enabled"))
                .isEqualTo("Cointelegraph,Decrypt,Ethereum Foundation Blog,The Block");
            assertThat(one(s, "select count(*) from document")).isEqualTo("0");
            assertThat(one(s, "select count(*) from research_document")).isEqualTo("0");
        }
    }

    @Test
    void v9ClassifiesTermsCleansFootersAndKeepsEveryDocument() throws Exception {
        Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .locations("classpath:db/migration").target("8").load().migrate();
        String bmTitle = "Bitcoin Holds Range";
        String longBody = "word ".repeat(120).strip(); // 599 chars
        try (Connection c = connect()) {
            insert(c, "CryptoSlate", "https://cryptoslate.com/a", "Tether burned",
                "Tether burned 4 billion USDT. Read the full story on CryptoSlate Understand the crypto stories that matter. Get The Catalyst in your inbox");
            insert(c, "Bitcoin Magazine", "https://bitcoinmagazine.com/a", bmTitle,
                longBody + " This post " + bmTitle + " first appeared on Bitcoin Magazine and is written by Jane Doe.");
            insert(c, "CoinDesk", "https://coindesk.com/a", "Post office",
                "The post office first appeared on Main Street in 1901, and this post covers it.");
            insert(c, "Decrypt", "https://decrypt.co/a", "Prohibited story", "Collected before the terms check.");
            insert(c, "U.S. SEC", "https://www.sec.gov/n/1", "SEC release", "Collected without a declared contact.");
        }

        flyway("10").migrate(); // V11 is covered by the tests below

        try (Connection c = connect(); Statement s = c.createStatement()) {
            assertThat(one(s, "select string_agg(name || '=' || terms_status, ',' order by name collate \"C\") from source where type <> 'DATA_PROVIDER'"))
                .isEqualTo(TERMS);
            assertThat(one(s, "select count(*) from feed f join source s on s.id = f.source_id where s.terms_status = 'PROHIBITED' and f.enabled"))
                .isEqualTo("0");
            assertThat(one(s, "select count(*) from document")).isEqualTo("5"); // nothing deleted
            // Quarantine: prohibited content is invisible to research reads; SEC content is not prohibited and stays usable.
            assertThat(one(s, "select string_agg(title, ',' order by title) from research_document"))
                .isEqualTo("Bitcoin Holds Range,Post office,SEC release,Tether burned");
            assertThat(one(s, "select text from document where url = 'https://cryptoslate.com/a'")).isEqualTo("Tether burned 4 billion USDT.");
            assertThat(one(s, "select text from document where url = 'https://bitcoinmagazine.com/a'")).isEqualTo(longBody);
            // Excerpt recomputed with the ingestion rule: cut at the last space within 400 chars, plus an ellipsis.
            assertThat(one(s, "select excerpt from document where url = 'https://bitcoinmagazine.com/a'"))
                .isEqualTo(longBody.substring(0, longBody.lastIndexOf(' ', 399)) + "…");
            assertThat(one(s, "select content_hash from document where url = 'https://bitcoinmagazine.com/a'"))
                .isEqualTo(sha256(bmTitle + "\n" + longBody));
            assertThat(one(s, "select text from document where url = 'https://coindesk.com/a'"))
                .isEqualTo("The post office first appeared on Main Street in 1901, and this post covers it.");
            assertThat(one(s, "select count(*) from document_sighting where listed_url is not null")).isEqualTo("5");

            assertThatThrownBy(() -> s.execute("update document set canonical_url = 'https://other.test/x' where url = 'https://coindesk.com/a'"))
                .isInstanceOf(SQLException.class).hasMessageContaining("document_canonical_hash_matches");
            assertThatThrownBy(() -> s.execute("update document set published_at = null where url = 'https://coindesk.com/a'"))
                .isInstanceOf(SQLException.class).hasMessageContaining("document_published_basis_matches");
        }
    }

    private static void insert(Connection c, String source, String url, String title, String text) throws Exception {
        String canonical = url.replace("https://www.", "https://");
        try (PreparedStatement p = c.prepareStatement("""
                insert into document (source_id, first_feed_id, url, canonical_url, canonical_url_hash, title, excerpt, text, text_origin,
                    published_at, published_at_basis, retrieved_at, content_hash)
                select s.id, f.id, ?, ?, ?, ?, left(?, 400), ?, 'FEED', now(), 'PROVIDER', now(), ?
                from source s join feed f on f.source_id = s.id where s.name = ? limit 1""")) {
            p.setString(1, url);
            p.setString(2, canonical);
            p.setString(3, sha256(canonical));
            p.setString(4, title);
            p.setString(5, text);
            p.setString(6, text);
            p.setString(7, sha256(title + "\n" + text));
            p.setString(8, source);
            assertThat(p.executeUpdate()).isEqualTo(1);
        }
        try (Statement s = c.createStatement()) {
            s.execute("insert into document_sighting (document_id, feed_id, first_seen_at) select id, first_feed_id, now() from document where url = '" + url + "'");
        }
    }

    private static String sha256(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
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

    // ------------------------------------------------------------------ V11: guarded deletion

    private Flyway flyway(String target) {
        var cfg = Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .locations("classpath:db/migration");
        if (target != null) cfg.target(target);
        return cfg.load();
    }

    /** {@code n} documents with one sighting each from a PROHIBITED source's feed, spread over the four prohibited sources. */
    private static void prohibited(Statement s, int n) throws SQLException {
        s.execute("""
            insert into document (source_id, first_feed_id, url, canonical_url, canonical_url_hash, title, text, text_origin,
                published_at, published_at_basis, retrieved_at, content_hash)
            select f.source_id, f.id, 'https://' || f.id || '.prohibited.test/' || i, 'https://' || f.id || '.prohibited.test/' || i,
                   encode(sha256(convert_to('https://' || f.id || '.prohibited.test/' || i, 'UTF8')), 'hex'),
                   'Story ' || i, 'Body ' || i, 'FEED', now(), 'PROVIDER', now(), 'x'
            from generate_series(1, %d) i
            join lateral (select f.id, f.source_id from feed f join source s on s.id = f.source_id
                          where s.terms_status = 'PROHIBITED' order by f.id offset (i %% 4) limit 1) f on true""".formatted(n));
        s.execute("""
            insert into document_sighting (document_id, feed_id, listed_url, first_seen_at)
            select d.id, d.first_feed_id, d.url, now() from document d join source s on s.id = d.source_id
            where s.terms_status = 'PROHIBITED'""");
    }

    private static final String RETAINED = """
        select string_agg(d.id || ':' || s.name || ':' || d.title || ':' || d.content_hash, '|' order by d.id)
        from document d join source s on s.id = d.source_id where s.terms_status <> 'PROHIBITED'""";

    @Test
    void v11DeletesExactlyTheApprovedProhibitedContentAndKeepsEverythingElse() throws Exception {
        flyway("10").migrate();
        String retainedBefore;
        try (Connection c = connect(); Statement s = c.createStatement()) {
            insert(c, "CryptoSlate", "https://cryptoslate.com/kept", "Kept story", "Kept text.");
            insert(c, "U.S. SEC", "https://www.sec.gov/kept", "SEC release", "Public domain.");
            insert(c, "CoinDesk", "https://coindesk.com/kept", "Unverified story", "Kept text.");
            prohibited(s, 735);
            assertThat(one(s, "select count(*) from document")).isEqualTo("738");
            assertThat(one(s, "select count(*) from document_sighting")).isEqualTo("738");
            retainedBefore = one(s, RETAINED);
        }

        assertThat(flyway(null).migrate().migrationsExecuted).isEqualTo(1);

        try (Connection c = connect(); Statement s = c.createStatement()) {
            assertThat(one(s, "select count(*) from document d join source s on s.id = d.source_id where s.terms_status = 'PROHIBITED'")).isEqualTo("0");
            assertThat(one(s, "select count(*) from document_sighting x join feed f on f.id = x.feed_id join source s on s.id = f.source_id "
                + "where s.terms_status = 'PROHIBITED'")).isEqualTo("0");
            assertThat(one(s, RETAINED)).isEqualTo(retainedBefore); // same ids, sources, titles and hashes
            assertThat(one(s, "select count(*) from document_sighting")).isEqualTo("3");
            assertThat(one(s, "select count(*) from research_document")).isEqualTo("3");
            assertThat(one(s, "select title from research_document d join source s on s.id = d.source_id where s.name = 'U.S. SEC'"))
                .isEqualTo("SEC release");
            // Sources and feeds keep their terms record.
            assertThat(one(s, "select string_agg(name || '=' || terms_status, ',' order by name collate \"C\") from source where type <> 'DATA_PROVIDER'"))
                .isEqualTo(TERMS);
            assertThat(one(s, "select count(*) from feed f join source s on s.id = f.source_id where s.terms_status = 'PROHIBITED' and not f.enabled"))
                .isEqualTo("4");
        }
    }

    @Test
    void v11AbortsAndChangesNothingWhenTheCountsAreNotTheApprovedOnes() throws Exception {
        flyway("10").migrate();
        try (Connection c = connect(); Statement s = c.createStatement()) {
            prohibited(s, 734);
        }

        assertThatThrownBy(() -> flyway(null).migrate()).hasMessageContaining("V11 aborted: expected 735 documents and 735 sightings")
            .hasMessageContaining("found 734 and 734");

        try (Connection c = connect(); Statement s = c.createStatement()) {
            assertThat(one(s, "select count(*) from document")).isEqualTo("734");
            assertThat(one(s, "select count(*) from document_sighting")).isEqualTo("734");
            assertThat(one(s, "select max(version::int) from flyway_schema_history where success")).isEqualTo("10");
        }
    }

    @Test
    void v11AbortsWhenSightingsDoNotMatchTheApprovedSet() throws Exception {
        flyway("10").migrate();
        try (Connection c = connect(); Statement s = c.createStatement()) {
            insert(c, "CryptoSlate", "https://cryptoslate.com/kept", "Kept story", "Kept text.");
            prohibited(s, 735);
            // A prohibited feed also listed a permitted document: 736 sightings would be deleted, not 735.
            s.execute("insert into document_sighting (document_id, feed_id, first_seen_at) select d.id, f.id, now() "
                + "from document d, feed f join source s on s.id = f.source_id where d.url = 'https://cryptoslate.com/kept' "
                + "and s.name = 'Decrypt' limit 1");
        }

        assertThatThrownBy(() -> flyway(null).migrate()).hasMessageContaining("found 735 and 736");

        try (Connection c = connect(); Statement s = c.createStatement()) {
            assertThat(one(s, "select count(*) from document")).isEqualTo("736");
        }
    }
}
