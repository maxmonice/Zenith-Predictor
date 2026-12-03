package com.zenith.research;

import com.zenith.TestcontainersConfig;
import com.zenith.ingestion.research.FeedFetcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Testcontainers;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.zenith.ingestion.research.FeedFetchException;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * M3.1 feed polling and document storage against real PostgreSQL (V8/V9 seed feeds and terms) with a mocked fetcher.
 * Unverified terms are allowed and a contact is configured here; the defaults are covered by ResearchTermsTest.
 */
@SpringBootTest(properties = {"zenith.admin.username=admin", "zenith.admin.password=integration-test-password",
    "zenith.research.allow-unverified-terms=true", "zenith.research.contact=Test Runner runner@example.invalid"})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Import(TestcontainersConfig.class)
class ResearchIntegrationTest {

    static final String COINDESK = "https://www.coindesk.com/arc/outboundfeeds/rss/";
    static final String DECRYPT = "https://decrypt.co/feed";             // PROHIBITED
    static final String BITMAG = "https://bitcoinmagazine.com/feed";     // UNVERIFIED (allowed in this test class)
    static final String CRYPTOSLATE = "https://cryptoslate.com/feed/";   // PERMITTED
    static final String THE_BLOCK = "https://www.theblock.co/rss.xml";
    static final String SEC = "https://www.sec.gov/news/pressreleases.rss";

    @MockitoBean FeedFetcher fetcher;
    @MockitoBean Clock clock;
    @MockitoSpyBean ResearchStore store;
    @Autowired ResearchService service;
    @Autowired JdbcClient db;
    @Autowired MockMvc mvc;

    Instant now = Instant.parse("2026-11-29T06:00:00Z");
    final Map<String, String> bodies = new HashMap<>();

    @BeforeEach
    void reset() {
        db.sql("truncate document_sighting, document, job_run restart identity cascade").update();
        db.sql("delete from feed where url like 'https://added.example.test/%'").update();
        db.sql("update feed set enabled = true, etag = null, last_modified = null, last_polled_at = null, last_success_at = null, "
            + "consecutive_failures = 0, last_error = null").update();
        db.sql("update source set terms_status = 'PROHIBITED' where name = 'The Block'").update();
        when(clock.getZone()).thenReturn(ZoneOffset.UTC);
        when(clock.instant()).thenAnswer(inv -> now);
        bodies.clear();
        when(fetcher.fetch(anyString(), any(), any(), any())).thenAnswer(inv -> {
            String body = bodies.getOrDefault(inv.<String>getArgument(0), rss(""));
            return new FeedFetcher.Result(false, body.getBytes(StandardCharsets.UTF_8), "\"etag-1\"", null);
        });
    }

    static String rss(String items) {
        return "<rss version=\"2.0\"><channel><title>t</title><language>en</language>" + items + "</channel></rss>";
    }

    static String item(String title, String link, String date, String html) {
        return "<item><title>" + title + "</title><link>" + link + "</link><guid>" + link + "</guid>"
            + (date == null ? "" : "<pubDate>" + date + "</pubDate>") + "<description><![CDATA[" + html + "]]></description></item>";
    }

    private long count(String sql, Object... params) {
        return db.sql(sql).params(params).query(Long.class).single();
    }

    @Test
    void itemsBecomeDocumentsWithPlainTextAndProvenance() throws Exception {
        bodies.put(COINDESK, rss(item("Bitcoin slips", "https://www.coindesk.com/markets/btc-slips/?utm_source=rss",
            "Sun, 29 Nov 2026 05:00:00 +0000", "<p>Bitcoin <b>fell</b>&nbsp;2% on Sunday.</p><script>x()</script>")));

        var report = service.poll(true);

        assertThat(report.failed()).isZero();
        assertThat(report.newDocuments()).isEqualTo(1);
        assertThat(db.sql("""
                select d.canonical_url || '|' || d.title || '|' || d.text || '|' || d.text_origin || '|' || d.published_at_basis || '|'
                       || s.name || '|' || d.language from document d join source s on s.id = d.source_id""").query(String.class).single())
            .isEqualTo("https://coindesk.com/markets/btc-slips|Bitcoin slips|Bitcoin fell 2% on Sunday.|FEED|PROVIDER|CoinDesk|en");
        mvc.perform(get("/api/research/documents").with(user("admin")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].title").value("Bitcoin slips"))
            .andExpect(jsonPath("$[0].source").value("CoinDesk"))
            .andExpect(jsonPath("$[0].sourceType").value("NEWS"))
            .andExpect(jsonPath("$[0].publishedAtBasis").value("PROVIDER"))
            .andExpect(jsonPath("$[0].url").value("https://www.coindesk.com/markets/btc-slips/?utm_source=rss"));
    }

    @Test
    void theSameArticleInTwoFeedsIsOneDocumentWithTwoSightingsAndNothingIsLost() {
        String shared = item("ETF news", "https://example.test/etf", "Sun, 29 Nov 2026 04:00:00 GMT", "<p>Text</p>");
        bodies.put(COINDESK, rss(shared + item("Only CoinDesk", "https://example.test/cd", null, "<p>A</p>")));
        bodies.put(BITMAG, rss(item("ETF news (syndicated)", "https://www.example.test/etf/?utm_medium=feed", null, "<p>Text</p>")));

        var report = service.poll(true);
        service.poll(true); // re-listing the same items adds nothing

        assertThat(report.items()).isEqualTo(3);
        assertThat(report.newDocuments()).isEqualTo(2);
        assertThat(count("select count(*) from document")).isEqualTo(2);
        // Every feed item is accounted for: 3 listings = 3 sightings.
        assertThat(count("select count(*) from document_sighting")).isEqualTo(3);
        assertThat(count("select count(*) from document_sighting x join document d on d.id = x.document_id where d.canonical_url = ?",
            "https://example.test/etf")).isEqualTo(2);
    }

    @Test
    void headlineOnlySourcesKeepNoTextAndFutureOrMissingDatesAreLabelledRetrieved() {
        db.sql("update source set terms_status = 'PERMITTED' where name = 'The Block'").update(); // policy under test, not terms
        bodies.put(THE_BLOCK, rss(item("Paywalled scoop", "https://www.theblock.co/post/1", "Sun, 29 Nov 2026 05:00:00 GMT", "<p>Teaser</p>")));
        bodies.put(SEC, rss(item("Future", "https://www.sec.gov/n/1", "Tue, 01 Dec 2026 00:00:00 GMT", "x")
            + item("Undated", "https://www.sec.gov/n/2", null, "y")));

        service.poll(true);

        assertThat(db.sql("select coalesce(text, 'null') || '/' || coalesce(excerpt, 'null') || '/' || text_origin from document where title = 'Paywalled scoop'")
            .query(String.class).single()).isEqualTo("null/null/NONE");
        assertThat(count("select count(*) from document where title in ('Future', 'Undated') and published_at is null "
            + "and published_at_basis = 'RETRIEVED'")).isEqualTo(2);
    }

    @Test
    void aFailingFeedOrBadItemNeverStopsTheOthersAndFailuresBackOff() throws Exception {
        bodies.put(COINDESK, "<html>not a feed</html>");
        bodies.put(BITMAG, rss("<item><title>No link</title></item>" + item("Fine", "https://decrypt.co/1", null, "ok")));

        var report = service.poll(true);

        assertThat(report.failed()).isEqualTo(1);
        assertThat(report.rejected()).isEqualTo(1);
        assertThat(report.newDocuments()).isEqualTo(1);
        assertThat(db.sql("select consecutive_failures || '/' || (last_error like '%Not an RSS or Atom feed%') from feed where url = ?")
            .param(COINDESK).query(String.class).single()).isEqualTo("1/true");
        assertThat(db.sql("select last_error from feed where url = ?").param(BITMAG).query(String.class).single())
            .startsWith("1 item(s) rejected");
        assertThat(db.sql("select status || '/' || items_ok || '/' || items_rejected from job_run").query(String.class).single())
            .isEqualTo("SUCCEEDED/1/1");

        // Not due again for 2 × 30 minutes; the healthy feeds are due after 30.
        clearInvocations(fetcher);
        now = now.plus(Duration.ofMinutes(31));
        service.poll(false);
        verify(fetcher, never()).fetch(eq(COINDESK), any(), any(), any());
        verify(fetcher).fetch(eq(BITMAG), any(), any(), any());

        mvc.perform(get("/api/research/status").with(user("admin")))
            .andExpect(jsonPath("$.documents").value(1))
            .andExpect(jsonPath("$.feedsFailing").value(1));
    }

    @Test
    void conditionalGetSendsTheStoredEtagAndNotModifiedStoresNothing() {
        bodies.put(COINDESK, rss(item("A", "https://example.test/a", null, "a")));
        service.poll(true);
        when(fetcher.fetch(eq(COINDESK), eq("\"etag-1\""), any(), any())).thenReturn(new FeedFetcher.Result(true, null, "\"etag-1\"", null));

        var report = service.poll(true);

        assertThat(report.feeds().stream().filter(f -> f.url().equals(COINDESK)).findFirst().orElseThrow().outcome()).isEqualTo("NOT_MODIFIED");
        assertThat(count("select count(*) from document")).isEqualTo(1);
    }

    @Test
    void disabledFeedsAreNeverPolledAndFeedsCanBeAddedAndChanged() throws Exception {
        mvc.perform(post("/api/research/feeds").with(user("admin")).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"source\":\"CoinDesk\",\"kind\":\"RSS\",\"url\":\"javascript:alert(1)\"}"))
            .andExpect(status().isBadRequest());
        mvc.perform(post("/api/research/feeds").with(user("admin")).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"source\":\"Nope\",\"kind\":\"RSS\",\"url\":\"https://added.example.test/feed\"}"))
            .andExpect(status().isBadRequest());
        mvc.perform(post("/api/research/feeds").with(user("admin")).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"source\":\"CoinDesk\",\"kind\":\"RSS\",\"url\":\"https://added.example.test/feed\",\"pollMinutes\":60}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.pollMinutes").value(60));
        long id = db.sql("select id from feed where url = 'https://added.example.test/feed'").query(Long.class).single();
        mvc.perform(patch("/api/research/feeds/" + id).with(user("admin")).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\":false}"))
            .andExpect(jsonPath("$.enabled").value(false));

        service.poll(true);

        verify(fetcher, never()).fetch(eq("https://added.example.test/feed"), any(), any(), any());
        mvc.perform(get("/api/research/sources").with(user("admin")))
            .andExpect(jsonPath("$[?(@.source.name == 'CryptoSlate')].source.termsUrl").value("https://cryptoslate.com/feeds/"))
            .andExpect(jsonPath("$[?(@.source.name == 'The Block')].source.contentPolicy").value("HEADLINE_ONLY"))
            .andExpect(jsonPath("$[?(@.source.name == 'CoinPaprika')]").isEmpty());
    }

    @Test
    void htmlIsFlattenedToReadableText() {
        assertThat(ResearchService.plain("<p>A&amp;B</p><p>C&nbsp;D</p>")).isEqualTo("A&B C D");
        assertThat(ResearchService.abbreviate("one two three four", 10)).isEqualTo("one two…");
    }

    // ------------------------------------------------------------------ audit: terms, identification, isolation, auth

    @Test
    void prohibitedSourcesAreNeverFetchedEvenWhenForcedAndEnabled() {
        var report = service.poll(true); // every feed enabled in reset()

        verify(fetcher, never()).fetch(eq(DECRYPT), any(), any(), any());
        verify(fetcher, never()).fetch(eq(THE_BLOCK), any(), any(), any());
        verify(fetcher, never()).fetch(eq("https://cointelegraph.com/rss"), any(), any(), any());
        verify(fetcher, never()).fetch(eq("https://blog.ethereum.org/feed.xml"), any(), any(), any());
        assertThat(report.skippedForTerms()).isEqualTo(4);
        assertThat(report.feeds()).filteredOn(f -> f.url().equals(DECRYPT)).singleElement()
            .satisfies(f -> assertThat(f.outcome()).isEqualTo("SKIPPED_TERMS"));
        // Skipping for terms is not a feed failure and leaves the feed untouched.
        assertThat(count("select count(*) from feed where last_polled_at is not null and url = ?", DECRYPT)).isZero();
    }

    @Test
    void theDeclaredContactIsSentOnlyToSourcesThatRequireIt() {
        service.poll(true);

        verify(fetcher).fetch(eq(SEC), any(), any(), eq("Test Runner runner@example.invalid"));
        verify(fetcher).fetch(eq(COINDESK), any(), any(), isNull());
        verify(fetcher).fetch(eq(CRYPTOSLATE), any(), any(), isNull());
    }

    @Test
    void aDatabaseErrorOnOneItemOrFeedNeverStopsTheOthers() {
        bodies.put(COINDESK, rss(item("Breaks", "https://example.test/breaks", null, "x") + item("Fine", "https://example.test/fine", null, "y")));
        bodies.put(BITMAG, rss(item("Feed breaks", "https://example.test/feed-breaks", null, "z")));
        bodies.put(CRYPTOSLATE, rss(item("Other feed", "https://example.test/other", null, "w")));
        doThrow(new org.springframework.dao.DataIntegrityViolationException("boom")).when(store)
            .saveWithSighting(argThat(d -> d != null && d.title().equals("Breaks")), any(), any());
        doThrow(new org.springframework.dao.QueryTimeoutException("db down")).when(store)
            .feedSucceeded(eq(feedId(BITMAG)), any(), any(), any(), any());

        var report = service.poll(true);

        assertThat(db.sql("select string_agg(title, ',' order by title) from document").query(String.class).single())
            .isEqualTo("Feed breaks,Fine,Other feed");
        assertThat(report.feeds()).filteredOn(f -> f.url().equals(COINDESK)).singleElement()
            .satisfies(f -> assertThat(f.rejections()).singleElement().asString().contains("boom"));
        assertThat(report.feeds()).filteredOn(f -> f.url().equals(BITMAG)).singleElement()
            .satisfies(f -> assertThat(f.outcome()).isEqualTo("FAILED"));
        assertThat(db.sql("select status from job_run").query(String.class).single()).isEqualTo("SUCCEEDED");
    }

    private long feedId(String url) {
        return db.sql("select id from feed where url = ?").param(url).query(Long.class).single();
    }

    @Test
    void sightingsRecordTheUrlEachFeedListed() {
        bodies.put(COINDESK, rss(item("Shared", "https://example.test/a?utm_source=x", null, "t")));
        bodies.put(BITMAG, rss(item("Shared", "https://www.example.test/a/", null, "t")));

        service.poll(true);

        assertThat(db.sql("select string_agg(listed_url, ' ' order by listed_url) from document_sighting").query(String.class).single())
            .isEqualTo("https://example.test/a?utm_source=x https://www.example.test/a/");
    }

    @Test
    void cryptoSlateFootersAreRemovedAtIngestion() {
        bodies.put(CRYPTOSLATE, rss(item("Tether burned", "https://cryptoslate.com/tether-burned/", null,
            "<p>DefiLlama counted fewer USDT.</p><p>Read the full story on CryptoSlate</p><p>Understand the crypto stories that matter "
                + "and what to watch next. Get The Catalyst in your inbox</p>")));

        service.poll(true);

        assertThat(db.sql("select text || '|' || excerpt from document").query(String.class).single())
            .isEqualTo("DefiLlama counted fewer USDT.|DefiLlama counted fewer USDT.");
    }

    @Test
    void researchEndpointsRequireSignInAndCsrf() throws Exception {
        mvc.perform(get("/api/research/documents")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/research/sources")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/research/status")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/research/poll").with(csrf())).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/research/poll").with(user("admin"))).andExpect(status().isForbidden());
        mvc.perform(post("/api/research/feeds").with(user("admin")).contentType(MediaType.APPLICATION_JSON)
            .content("{\"source\":\"CoinDesk\",\"kind\":\"RSS\",\"url\":\"https://added.example.test/x\"}")).andExpect(status().isForbidden());
        mvc.perform(patch("/api/research/feeds/1").with(user("admin")).contentType(MediaType.APPLICATION_JSON)
            .content("{\"enabled\":true}")).andExpect(status().isForbidden());
        verify(fetcher, never()).fetch(anyString(), any(), any(), any());
    }

    @Test
    void feedIntervalsOutsideTheAllowedRangeAreBadRequests() throws Exception {
        mvc.perform(patch("/api/research/feeds/" + feedId(COINDESK)).with(user("admin")).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"pollMinutes\":1}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("pollMinutes must be between 5 and 10080"));
    }

    // ------------------------------------------------------------------ retention: quarantine and bypass paths

    @Test
    void theSchedulerNeverFetchesProhibitedFeedsEvenWhenEnabledAndDue() {
        service.tick(); // reset() enabled every feed and cleared last_polled_at, so all are due

        verify(fetcher, never()).fetch(eq(DECRYPT), any(), any(), any());
        verify(fetcher, never()).fetch(eq(THE_BLOCK), any(), any(), any());
        verify(fetcher, never()).fetch(eq("https://cointelegraph.com/rss"), any(), any(), any());
        verify(fetcher, never()).fetch(eq("https://blog.ethereum.org/feed.xml"), any(), any(), any());
        verify(fetcher).fetch(eq(CRYPTOSLATE), any(), any(), any());
    }

    @Test
    void aProhibitedPublishersFeedFiledUnderAnotherSourceIsRefused() throws Exception {
        mvc.perform(post("/api/research/feeds").with(user("admin")).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"source\":\"CryptoSlate\",\"kind\":\"RSS\",\"url\":\"https://www.decrypt.co/feed/alt\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("That host belongs to a source whose terms prohibit automated collection"));
        mvc.perform(post("/api/research/feeds").with(user("admin")).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"source\":\"Decrypt\",\"kind\":\"RSS\",\"url\":\"https://added.example.test/decrypt-mirror\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("Decrypt's terms prohibit automated collection"));

        // Even if such a row reaches the database some other way, the poller refuses it by host.
        db.sql("insert into feed (source_id, kind, url) select id, 'RSS', 'https://decrypt.co/feed/alt' from source where name = 'CryptoSlate'").update();
        try {
            var report = service.poll(true);
            verify(fetcher, never()).fetch(eq("https://decrypt.co/feed/alt"), any(), any(), any());
            assertThat(report.feeds()).filteredOn(f -> f.url().equals("https://decrypt.co/feed/alt")).singleElement()
                .satisfies(f -> assertThat(f.outcome()).isEqualTo("SKIPPED_TERMS"));
        } finally {
            db.sql("delete from feed where url = 'https://decrypt.co/feed/alt'").update();
        }
    }

    @Test
    void contentFromProhibitedSourcesIsQuarantinedFromEveryRead() throws Exception {
        bodies.put(THE_BLOCK, rss(item("Collected before the terms check", "https://www.theblock.co/post/9", null, "x")));
        bodies.put(CRYPTOSLATE, rss(item("Allowed story", "https://cryptoslate.com/allowed", null, "y")));
        db.sql("update source set terms_status = 'PERMITTED' where name = 'The Block'").update();
        service.poll(true);
        db.sql("update source set terms_status = 'PROHIBITED' where name = 'The Block'").update();

        mvc.perform(get("/api/research/documents").with(user("admin")))
            .andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].title").value("Allowed story"));
        mvc.perform(get("/api/research/documents").param("q", "Collected").with(user("admin")))
            .andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/api/research/status").with(user("admin")))
            .andExpect(jsonPath("$.documents").value(1))
            .andExpect(jsonPath("$.quarantined").value(1));
        assertThat(count("select count(*) from research_document")).isEqualTo(1);
        assertThat(count("select count(*) from document")).isEqualTo(2); // stored, not deleted
    }

    @Test
    void externalPollingDisabledIsPersistedAsFeedHealthAndBacksOffWithoutHammering() {
        when(fetcher.fetch(eq(COINDESK), any(), any(), any())).thenThrow(new FeedFetchException(FeedFetchException.EXTERNAL_DISABLED, "not armed"));

        var report = service.poll(true);

        assertThat(report.feeds().stream().filter(f -> f.url().equals(COINDESK)).findFirst().orElseThrow().rejections()).containsExactly("external-polling-disabled");
        assertThat(db.sql("select consecutive_failures || '/' || last_error from feed where url = ?").param(COINDESK).query(String.class).single())
            .isEqualTo("1/external-polling-disabled");
        clearInvocations(fetcher);
        now = now.plus(Duration.ofMinutes(31)); // doubled interval (60 min) not reached
        service.poll(false);
        verify(fetcher, never()).fetch(eq(COINDESK), any(), any(), any());
    }

    @Test
    void aFailingFetchOfAUrlWithCredentialsQueryAndFragmentLogsNoneOfThem() {
        String url = "https://user:pw@feed-redact.example.test/path?apikey=SECRET#frag";
        db.sql("update feed set url = ? where url = ?").params(url, COINDESK).update();
        FeedFetcher real = new FeedFetcher(com.zenith.research.FeedHostPolicy.none(), Duration.ZERO, 1000, Duration.ofSeconds(1), Duration.ofSeconds(1),
            Duration.ofSeconds(2), false); // validation rejects the credentials before any lookup or connection
        when(fetcher.fetch(eq(url), any(), any(), any())).thenAnswer(inv -> real.fetch(inv.getArgument(0), null, null, null));
        Logger logger = (Logger) LoggerFactory.getLogger(ResearchService.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            var report = service.poll(true);
            assertThat(report.failed()).isEqualTo(1);
        } finally {
            logger.detachAppender(logs);
            db.sql("update feed set url = ? where url = ?").params(COINDESK, url).update(); // the seeded feed survives for other tests
        }
        assertThat(logs.list).anySatisfy(e -> assertThat(e.getFormattedMessage()).contains("feed-redact.example.test/path"));
        assertThat(logs.list).allSatisfy(e -> assertThat(e.getFormattedMessage() + e.getThrowableProxy()).doesNotContain("user", "pw", "SECRET", "frag", "apikey"));
        assertThat(db.sql("select last_error from feed where url = ?").param(COINDESK).query(String.class).single()).isEqualTo("blocked-address");
    }
}
