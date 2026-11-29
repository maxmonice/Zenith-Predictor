package com.zenith.research;

import com.zenith.TestcontainersConfig;
import com.zenith.ingestion.research.FeedFetcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** M3.2 analysis (near-duplicates, coin links, events) against real PostgreSQL. Synthetic stories only. */
@SpringBootTest(properties = {"zenith.admin.username=admin", "zenith.admin.password=integration-test-password",
    "zenith.research.allow-unverified-terms=true", "zenith.research.contact=Test Runner runner@example.invalid"})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Import(TestcontainersConfig.class)
class ResearchAnalysisIntegrationTest {

    static final String COINDESK = "https://www.coindesk.com/arc/outboundfeeds/rss/";
    static final String BITMAG = "https://bitcoinmagazine.com/feed";
    static final String CRYPTOSLATE = "https://cryptoslate.com/feed/";
    static final String SEC = "https://www.sec.gov/news/pressreleases.rss";
    static final String THE_BLOCK = "https://www.theblock.co/rss.xml";
    static final String BITCOIN_CORE = "https://github.com/bitcoin/bitcoin/releases.atom";

    static final String HALT = "The exchange said it had halted withdrawals for several hours after detecting unusual activity in one of "
        + "its hot wallets. Customer balances were not affected and Bitcoin deposits resumed later in the day.";

    @MockitoBean FeedFetcher fetcher;
    @MockitoBean Clock clock;
    @Autowired ResearchService research;
    @Autowired ResearchAnalysis analysis;
    @Autowired JdbcClient db;
    @Autowired MockMvc mvc;

    final Map<String, String> bodies = new HashMap<>();
    long btc, eth, sol, link;

    @BeforeEach
    void reset() {
        // Not "truncate coin … cascade": feed.coin_id references coin, so that would empty the seeded feeds too.
        db.sql("truncate eval_label, coin_confirmation, claim_coin, claim, document_sentiment, extraction_run, document_coin, document_sighting, document, "
            + "event, job_run restart identity").update();
        db.sql("delete from universe_membership").update();
        db.sql("delete from coin_alias where alias = 'Firedancer'").update();
        db.sql("update feed set enabled = true, etag = null, last_modified = null, last_polled_at = null, consecutive_failures = 0, "
            + "last_error = null, coin_id = null").update();
        db.sql("update source set terms_status = 'PROHIBITED' where name = 'The Block'").update();
        btc = member("BTC", "Bitcoin");
        eth = member("ETH", "Ethereum");
        sol = member("SOL", "Solana");
        link = member("LINK", "Chainlink");
        db.sql("update feed set coin_id = ? where url = ?").params(btc, BITCOIN_CORE).update();
        when(clock.getZone()).thenReturn(ZoneOffset.UTC);
        when(clock.instant()).thenReturn(Instant.parse("2026-11-29T06:00:00Z"));
        bodies.clear();
        when(fetcher.fetch(anyString(), any(), any(), any())).thenAnswer(inv -> new FeedFetcher.Result(false,
            bodies.getOrDefault(inv.<String>getArgument(0), rss("")).getBytes(StandardCharsets.UTF_8), null, null));
    }

    private long member(String symbol, String name) {
        long id = db.sql("select id from coin where symbol = ? and name = ?").params(symbol, name).query(Long.class).optional()
            .orElseGet(() -> db.sql("insert into coin (symbol, name) values (?, ?) returning id").params(symbol, name).query(Long.class).single());
        db.sql("insert into universe_membership (coin_id, valid_from, rule_version, reason) values (?, date '2026-11-01', 'v3', 't')")
            .param(id).update();
        return id;
    }

    static String rss(String items) {
        return "<rss version=\"2.0\"><channel><title>t</title>" + items + "</channel></rss>";
    }

    static String item(String title, String link, String date, String text) {
        return "<item><title>" + title + "</title><link>" + link + "</link><pubDate>" + date + "</pubDate><description><![CDATA["
            + text + "]]></description></item>";
    }

    static String atom(String title, String link, String date, String text) {
        return "<feed xmlns=\"http://www.w3.org/2005/Atom\"><entry><id>" + link + "</id><link href=\"" + link + "\"/><title>" + title
            + "</title><published>" + date + "</published><content>" + text + "</content></entry></feed>";
    }

    private long docId(String title) {
        return db.sql("select id from document where title = ?").param(title).query(Long.class).single();
    }

    private String row(String sql, Object... params) {
        return db.sql(sql).params(params).query(String.class).single();
    }

    private void ingestScenario() {
        bodies.put(COINDESK, rss(
            item("Exchange halts withdrawals after hot wallet alert", "https://coindesk.com/halt", "Sun, 29 Nov 2026 01:00:00 GMT", HALT)
            + item("Solana validators ship client update", "https://coindesk.com/sol", "Sun, 29 Nov 2026 02:00:00 GMT",
                "Solana validators began rolling out a new client release on Sunday.")
            + item("Click the LINK in our newsletter", "https://coindesk.com/newsletter", "Sun, 29 Nov 2026 03:00:00 GMT",
                "Our weekly newsletter is out.")));
        // Syndicated copy of the same text by another publisher, an hour later.
        bodies.put(BITMAG, rss(
            item("Exchange halts withdrawals after hot wallet alert", "https://bitcoinmagazine.com/halt", "Sun, 29 Nov 2026 02:00:00 GMT", HALT)));
        // Independent coverage of the same story, in other words.
        bodies.put(CRYPTOSLATE, rss(
            item("Exchange halts withdrawals as hot wallet alert triggers pause", "https://cryptoslate.com/halt", "Sun, 29 Nov 2026 04:00:00 GMT",
                "A major exchange paused Bitcoin withdrawals while it investigated suspicious hot wallet transfers.")
            + item("Exchange halts withdrawals after hot wallet alert, again", "https://cryptoslate.com/halt-later", "Fri, 04 Dec 2025 01:00:00 GMT",
                "Bitcoin withdrawals were halted after a wallet alert, an older incident.")));
        bodies.put(SEC, rss(item("SEC charges promoter over Bitcoin mining scheme", "https://www.sec.gov/n/1", "Sat, 28 Nov 2026 20:00:00 GMT",
            "The Commission charged a promoter who offered unregistered Bitcoin mining contracts.")));
        bodies.put(BITCOIN_CORE, atom("v30.1", "https://github.com/bitcoin/bitcoin/releases/tag/v30.1", "2026-11-28T10:00:00Z", "Maintenance release"));
        research.poll(true);
    }

    @Test
    void syndicatedCopiesCollapseAndIndependentCoverageConfirmsTheEvent() {
        ingestScenario();
        var report = analysis.process();

        long original = db.sql("select id from document where url = 'https://coindesk.com/halt'").query(Long.class).single();
        long copy = db.sql("select id from document where url = 'https://bitcoinmagazine.com/halt'").query(Long.class).single();
        long independent = docId("Exchange halts withdrawals as hot wallet alert triggers pause");
        assertThat(report.duplicates()).isEqualTo(1);
        assertThat(row("select duplicate_of::text from document where id = ?", copy)).isEqualTo(String.valueOf(original));
        long event = Long.parseLong(row("select event_id::text from document where id = ?", original));
        assertThat(row("select string_agg(id::text, ',' order by id) from document where event_id = ?", event))
            .isEqualTo(java.util.stream.LongStream.of(original, copy, independent).sorted()
                .mapToObj(String::valueOf).collect(java.util.stream.Collectors.joining(",")));
        // Two publishers wrote it (the copy does not count): confirmed, origin is the earliest publisher timestamp.
        assertThat(row("select independent_origin_count || '/' || status || '/' || origin_document_id from event where id = ?", event))
            .isEqualTo("2/CONFIRMED/" + original);
        // The same headline a year earlier is a different event (outside the 48 h window).
        assertThat(row("select (event_id <> ?)::text from document where url = 'https://cryptoslate.com/halt-later'", event)).isEqualTo("true");
    }

    @Test
    void eventsNeedALinkedCoinAndRegulatorsOrOfficialFeedsConfirmAlone() {
        ingestScenario();
        analysis.process();

        assertThat(row("select coalesce(event_id::text, 'none') from document where url = 'https://coindesk.com/newsletter'")).isEqualTo("none");
        assertThat(row("select status || '/' || method from document_coin where document_id = ?", docId("Click the LINK in our newsletter")))
            .isEqualTo("AMBIGUOUS/TICKER");
        assertThat(row("select e.independent_origin_count || '/' || e.status from event e join document d on d.event_id = e.id where d.url = ?",
            "https://www.sec.gov/n/1")).isEqualTo("1/CONFIRMED");
        assertThat(row("select e.status || '/' || c.method from event e join document d on d.event_id = e.id "
            + "join document_coin c on c.document_id = d.id where d.title = 'v30.1'")).isEqualTo("CONFIRMED/OFFICIAL_FEED");
        assertThat(row("select e.status from event e join document d on d.event_id = e.id where d.url = 'https://coindesk.com/sol'"))
            .isEqualTo("UNCONFIRMED");
    }

    @Test
    void quarantinedContentIsNeverAnalysed() {
        db.sql("update source set terms_status = 'PERMITTED' where name = 'The Block'").update();
        bodies.put(THE_BLOCK, rss(item("Bitcoin scoop", "https://www.theblock.co/post/1", "Sun, 29 Nov 2026 01:00:00 GMT", "x")));
        research.poll(true);
        db.sql("update source set terms_status = 'PROHIBITED' where name = 'The Block'").update();

        analysis.process();

        assertThat(row("select coalesce(analysis_version::text, 'never') || '/' || coalesce(event_id::text, 'none') from document "
            + "where url = 'https://www.theblock.co/post/1'")).isEqualTo("never/none");
        assertThat(db.sql("select count(*) from document_coin").query(Long.class).single()).isZero();
    }

    @Test
    void apiServesEventsAndDocumentsByCoinWithEvidence() throws Exception {
        ingestScenario();
        analysis.process();
        long original = db.sql("select id from document where url = 'https://coindesk.com/halt'").query(Long.class).single();

        mvc.perform(get("/api/research/events").param("coinId", String.valueOf(btc)).param("from", "2026-11-01").with(user("admin")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[?(@.title == 'Exchange halts withdrawals after hot wallet alert')].independentOrigins").value(2))
            .andExpect(jsonPath("$[?(@.title == 'Exchange halts withdrawals after hot wallet alert')].documents").value(3))
            .andExpect(jsonPath("$[?(@.title == 'Exchange halts withdrawals after hot wallet alert')].coins[0]").value("BTC"));
        mvc.perform(get("/api/research/events").param("coinId", String.valueOf(sol)).param("from", "2026-11-01").with(user("admin")))
            .andExpect(jsonPath("$.length()").value(1));
        mvc.perform(get("/api/research/documents").param("coinId", String.valueOf(link)).param("from", "2026-11-01").with(user("admin")))
            .andExpect(jsonPath("$.length()").value(0)); // an ambiguous mention is not coverage
        mvc.perform(get("/api/research/documents/" + original).with(user("admin")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.coins[0].symbol").value("BTC"))
            .andExpect(jsonPath("$.coins[0].field").value("TEXT"))
            .andExpect(jsonPath("$.coins[0].evidenceSpan").value("Bitcoin"))
            .andExpect(jsonPath("$.sightings[0].source").value("CoinDesk"))
            .andExpect(jsonPath("$.analysisVersion").value(ResearchAnalysis.VERSION));
        mvc.perform(get("/api/research/events/" + row("select event_id::text from document where id = ?", original)).with(user("admin")))
            .andExpect(jsonPath("$.documents.length()").value(3))
            .andExpect(jsonPath("$.documents[1].duplicateOf").value(original));
    }

    @Test
    void reanalysisAppliesNewAliasesWithoutMovingEvents() {
        bodies.put(COINDESK, rss(item("Firedancer reaches mainnet", "https://coindesk.com/fd", "Sun, 29 Nov 2026 01:00:00 GMT",
            "The validator client went live.") + item("Bitcoin steady", "https://coindesk.com/btc", "Sun, 29 Nov 2026 02:00:00 GMT", "x")));
        research.poll(true);
        analysis.process();
        String btcEvent = row("select event_id::text from document where url = 'https://coindesk.com/btc'");
        assertThat(row("select coalesce(event_id::text, 'none') from document where url = 'https://coindesk.com/fd'")).isEqualTo("none");

        db.sql("insert into coin_alias (coin_symbol, coin_name, alias, kind) values ('SOL', 'Solana', 'Firedancer', 'PROJECT')").update();
        analysis.requestReanalysis();
        var report = analysis.process();

        assertThat(report.analysed()).isEqualTo(2);
        assertThat(row("select status || '/' || method from document_coin where coin_id = ?", sol)).isEqualTo("LINKED/ALIAS");
        // An existing event membership is kept; a document that gains its first coin now gets an event.
        assertThat(row("select event_id::text from document where url = 'https://coindesk.com/btc'")).isEqualTo(btcEvent);
        assertThat(row("select (event_id is not null)::text from document where url = 'https://coindesk.com/fd'")).isEqualTo("true");
    }

    @Test
    void separateItemsFromOnePublisherAreNotMergedEvenWithSimilarTitles() {
        bodies.put(BITCOIN_CORE, "<feed xmlns=\"http://www.w3.org/2005/Atom\">"
            + "<entry><id>a</id><link href=\"https://github.com/bitcoin/bitcoin/releases/tag/v30.0\"/><title>Bitcoin Core v30.0 release</title>"
            + "<published>2026-11-28T10:00:00Z</published><content>Notes</content></entry>"
            + "<entry><id>b</id><link href=\"https://github.com/bitcoin/bitcoin/releases/tag/v30.1\"/><title>Bitcoin Core v30.1 release</title>"
            + "<published>2026-11-28T12:00:00Z</published><content>Notes</content></entry></feed>");
        bodies.put(COINDESK, rss(item("Bitcoin Core v30.1 release ships fixes", "https://coindesk.com/core", "Sun, 29 Nov 2026 01:00:00 GMT",
            "Developers shipped Bitcoin Core v30.1.")));
        research.poll(true);
        analysis.process();

        String v300 = row("select event_id::text from document where url = 'https://github.com/bitcoin/bitcoin/releases/tag/v30.0'");
        String v301 = row("select event_id::text from document where url = 'https://github.com/bitcoin/bitcoin/releases/tag/v30.1'");
        assertThat(v300).isNotEqualTo(v301);
        // Another publisher's coverage still joins the story it matches.
        assertThat(row("select event_id::text from document where url = 'https://coindesk.com/core'")).isIn(v300, v301);
    }

    @Test
    void analysisIsIdempotent() {
        ingestScenario();
        analysis.process();
        String before = row("select string_agg(id || ':' || coalesce(duplicate_of::text, '-') || ':' || coalesce(event_id::text, '-'), ',' order by id) from document");

        var again = analysis.process();

        assertThat(again.analysed()).isZero();
        assertThat(row("select string_agg(id || ':' || coalesce(duplicate_of::text, '-') || ':' || coalesce(event_id::text, '-'), ',' order by id) from document"))
            .isEqualTo(before);
    }
}
