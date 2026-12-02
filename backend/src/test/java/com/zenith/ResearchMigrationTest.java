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

        assertThat(flyway("11").migrate().migrationsExecuted).isEqualTo(1);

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

    // ------------------------------------------------------------------ V14: extraction integrity

    /** Under V13: a document with a matcher link, an OK run with a claim and a v1 (shared-evidence) sentiment row, active. */
    private static long v13Extraction(Connection c, Statement s) throws Exception {
        insert(c, "CryptoSlate", "https://cryptoslate.com/v13", "Bitcoin steady", "Bitcoin held its range on Friday.");
        s.execute("insert into coin (symbol, name) values ('BTC', 'Bitcoin')");
        s.execute("insert into document_coin (document_id, coin_id, status, method, in_title, field, span_start, evidence_span) "
            + "select d.id, k.id, 'LINKED', 'NAME', true, 'TITLE', 0, 'Bitcoin' from document d, coin k where d.url = 'https://cryptoslate.com/v13'");
        s.execute("insert into extraction_run (document_id, attempt, status, prompt_version, prompt_sha256, schema_version, validator_version, "
            + "options, input_sha256, chunks, started_at, finished_at) select id, 1, 'OK', 'extraction-v1', 'h', '1', '1', '{}', 'i', 1, "
            + "timestamptz '2026-11-29 05:00Z', timestamptz '2026-11-29 05:01Z' from document where url = 'https://cryptoslate.com/v13'");
        s.execute("insert into claim (run_id, document_id, ordinal, text, claim_type, category, field, span_start, span_end, evidence_span, evidence_strength) "
            + "select r.id, r.document_id, 0, 'Bitcoin held its range', 'FACT', 'MARKET_MOVE', 'TEXT', 0, 33, 'Bitcoin held its range on Friday.', 'STRONG' "
            + "from extraction_run r");
        s.execute("insert into document_sentiment (run_id, document_id, coin_id, article_tone, market_sentiment_reported, implication, field, "
            + "span_start, evidence_span, evidence_strength) select r.id, r.document_id, k.id, 'NEUTRAL', 'NONE_REPORTED', 'NEUTRAL', 'TEXT', 0, "
            + "'Bitcoin held its range on Friday.', 'STRONG' from extraction_run r, coin k");
        s.execute("update document set active_run_id = (select id from extraction_run), extraction_status = 'DONE' where url = 'https://cryptoslate.com/v13'");
        return Long.parseLong(one(s, "select id from document where url = 'https://cryptoslate.com/v13'"));
    }

    private static final String V13_SNAPSHOT = """
        select (select string_agg(r.id || ':' || r.status || ':' || r.prompt_version, ',') from extraction_run r) || '|' ||
               (select string_agg(c.text || ':' || c.span_start || ':' || c.span_end || ':' || c.evidence_span, ',') from claim c) || '|' ||
               (select string_agg(s.article_tone || ':' || s.evidence_span || ':' || s.span_start, ',') from document_sentiment s) || '|' ||
               (select string_agg(m.status || ':' || m.method || ':' || m.evidence_span || ':' || m.field || ':' || m.span_start, ',') from document_coin m) || '|' ||
               (select string_agg(d.active_run_id || ':' || d.extraction_status, ',') from document d where d.active_run_id is not null)""";

    @Test
    void v14KeepsV13ExtractionDataAndMatchesUntouchedAndRecordsTheLatestAttempt() throws Exception {
        flyway("13").migrate();
        String before;
        try (Connection c = connect(); Statement s = c.createStatement()) {
            v13Extraction(c, s);
            before = one(s, V13_SNAPSHOT);
        }

        assertThat(flyway("14").migrate().migrationsExecuted).isEqualTo(1);

        try (Connection c = connect(); Statement s = c.createStatement()) {
            assertThat(one(s, V13_SNAPSHOT)).isEqualTo(before);
            // The v1 sentiment row keeps its single shared passage; no dimension is filled from it.
            assertThat(one(s, "select coalesce(tone_evidence, 'none') || '|' || coalesce(implication_evidence, 'none') || '|' || "
                + "coalesce(market_evidence, 'none') || '|' || evidence_span from document_sentiment"))
                .isEqualTo("none|none|none|Bitcoin held its range on Friday.");
            assertThat(one(s, "select last_attempt_status || '|' || (last_attempt_run_id = active_run_id) || '|' || (last_attempt_at at time zone 'UTC') "
                + "from document where active_run_id is not null")).isEqualTo("OK|true|2026-11-29 05:01:00");
            assertThat(one(s, "select count(*) from research_document")).isEqualTo("1");
            assertThat(one(s, "select to_regclass('coin_confirmation') is not null")).isEqualTo("t");
            // The database now refuses an unusable or foreign active run.
            assertThatThrownBy(() -> s.execute("insert into extraction_run (document_id, attempt, status, prompt_version, prompt_sha256, schema_version, "
                + "validator_version, options, input_sha256, chunks, started_at, finished_at) select id, 2, 'FAILED', 'v', 'h', '2', '2', '{}', 'i', 1, "
                + "now(), now() from document; update document set active_run_id = (select max(id) from extraction_run)"))
                .isInstanceOf(SQLException.class).hasMessageContaining("is not a usable run of document");
            // LLM_CONFIRMED is retired on document_coin.
            assertThatThrownBy(() -> s.execute("update document_coin set method = 'LLM_CONFIRMED'")).isInstanceOf(SQLException.class);
        }
    }

    @Test
    void v12DataUpgradesThroughV14Unchanged() throws Exception {
        flyway("12").migrate();
        String snapshot = """
            select (select string_agg(d.id || ':' || d.title || ':' || d.content_hash || ':' || coalesce(d.event_id::text, '-'), ',' order by d.id) from document d)
                || '|' || (select string_agg(m.document_id || ':' || m.status || ':' || m.method || ':' || m.evidence_span, ',') from document_coin m)
                || '|' || (select string_agg(e.id || ':' || e.title || ':' || e.status, ',') from event e)""";
        String before;
        try (Connection c = connect(); Statement s = c.createStatement()) {
            insert(c, "CryptoSlate", "https://cryptoslate.com/v12", "Bitcoin steady", "Bitcoin held its range on Friday.");
            s.execute("insert into coin (symbol, name) values ('BTC', 'Bitcoin')");
            s.execute("insert into document_coin (document_id, coin_id, status, method, in_title, field, span_start, evidence_span) "
                + "select d.id, k.id, 'LINKED', 'NAME', true, 'TITLE', 0, 'Bitcoin' from document d, coin k");
            s.execute("insert into event (title, origin_document_id, first_seen_at, last_seen_at, independent_origin_count, status, updated_at) "
                + "select title, id, now(), now(), 1, 'UNCONFIRMED', now() from document");
            s.execute("update document set event_id = (select id from event), analysis_version = 1");
            before = one(s, snapshot);
        }

        assertThat(flyway(null).migrate().migrationsExecuted).isEqualTo(3); // V13 + V14 + V15

        try (Connection c = connect(); Statement s = c.createStatement()) {
            assertThat(one(s, snapshot)).isEqualTo(before);
            assertThat(one(s, "select coalesce(last_attempt_status, 'never') || '|' || coalesce(active_run_id::text, 'none') from document"))
                .isEqualTo("never|none");
        }
    }

    @Test
    void aFailedV14RollsBackCompletelyAndChangesNothing() throws Exception {
        flyway("13").migrate();
        String before;
        try (Connection c = connect(); Statement s = c.createStatement()) {
            v13Extraction(c, s);
            // A V13-era AI confirmation written into document_coin: V14 must refuse rather than lose it.
            s.execute("update document_coin set method = 'LLM_CONFIRMED', confirmed_by_run_id = (select id from extraction_run)");
            before = one(s, V13_SNAPSHOT);
        }

        assertThatThrownBy(() -> flyway(null).migrate()).hasMessageContaining("V14 aborted");

        try (Connection c = connect(); Statement s = c.createStatement()) {
            assertThat(one(s, "select max(version::int) from flyway_schema_history where success")).isEqualTo("13");
            assertThat(one(s, V13_SNAPSHOT)).isEqualTo(before);
            assertThat(one(s, "select to_regclass('coin_confirmation') is null")).isEqualTo("t");
            assertThat(one(s, "select count(*) from information_schema.columns where table_name = 'document' and column_name = 'last_attempt_status'"))
                .isEqualTo("0");
        }
    }

    @Test
    void aFreshDatabaseHasTheV14Guards() throws Exception {
        flyway(null).migrate();
        try (Connection c = connect(); Statement s = c.createStatement()) {
            assertThat(one(s, "select count(*) from pg_trigger where tgname = 'document_active_run_guard'")).isEqualTo("1");
            assertThat(one(s, "select count(*) from pg_constraint where conname in ('document_sentiment_evidence_shape', "
                + "'document_coin_confirmed_by_run_retired')")).isEqualTo("2");
            assertThat(one(s, "select max(version::int) from flyway_schema_history where success")).isEqualTo("15");
        }
    }

    @Test
    void v14RunsUpgradeToV15UnchangedAndBecomeModelRunsWithNoRecordedCandidates() throws Exception {
        flyway("14").migrate();
        String before, claims;
        try (Connection c = connect(); Statement s = c.createStatement()) {
            v13Extraction(c, s);
            before = one(s, V13_SNAPSHOT);
            claims = one(s, "select string_agg(c.id || ':' || c.run_id || ':' || c.ordinal || ':' || c.text || ':' || c.span_start || ':' || c.span_end, ',' order by c.id) from claim c");
            // The upgrade below must run over real data, or "unchanged" would mean nothing.
            assertThat(before).isNotBlank().contains("extraction");
            assertThat(Integer.parseInt(one(s, "select count(*) from extraction_run"))).isGreaterThan(0);
            assertThat(Integer.parseInt(one(s, "select count(*) from claim"))).isGreaterThan(0);
            assertThat(one(s, "select count(*) from information_schema.columns where table_name = 'extraction_run' and column_name in ('origin', 'candidates')")).isEqualTo("0");
        }

        assertThat(flyway(null).migrate().migrationsExecuted).isEqualTo(1); // V15

        try (Connection c = connect(); Statement s = c.createStatement()) {
            assertThat(one(s, V13_SNAPSHOT)).as("no run, claim, sentiment, match or document changed").isEqualTo(before);
            assertThat(one(s, "select string_agg(c.id || ':' || c.run_id || ':' || c.ordinal || ':' || c.text || ':' || c.span_start || ':' || c.span_end, ',' order by c.id) from claim c"))
                .isEqualTo(claims);
            assertThat(one(s, "select count(*) from extraction_run where origin = 'MODEL' and derived_from_run_id is null and candidates is null"))
                .isEqualTo(one(s, "select count(*) from extraction_run"));
            assertThat(one(s, "select count(*) from pg_constraint where conname in ('extraction_run_derived_fk', 'extraction_run_origin_consistent', "
                + "'extraction_run_derived_older', 'extraction_run_derived_candidates', 'extraction_run_id_document')")).isEqualTo("5");
            assertThat(one(s, "select max(version::int) from flyway_schema_history where success")).isEqualTo("15");
            // PostgreSQL enforces the provenance rules on that very data: no run is derived without a source, from itself, or from another document.
            assertThatThrownBy(() -> s.execute("update extraction_run set origin = 'REVALIDATION'")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> s.execute("update extraction_run set derived_from_run_id = id")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> s.execute("update extraction_run set origin = 'REVALIDATION', derived_from_run_id = id, candidates = '[]'::jsonb"))
                .isInstanceOf(SQLException.class);
        }
    }
}
