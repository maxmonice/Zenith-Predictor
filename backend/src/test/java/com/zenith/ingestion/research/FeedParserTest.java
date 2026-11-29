package com.zenith.ingestion.research;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Synthetic feeds shaped like the default sources (no publisher content is stored in the repository). */
class FeedParserTest {

    private static FeedParser.Feed parse(String xml) {
        return FeedParser.parse(xml.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void rssPrefersFullContentAndReadsDublinCoreAndCategories() {
        var feed = parse("""
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:content="http://purl.org/rss/1.0/modules/content/" xmlns:dc="http://purl.org/dc/elements/1.1/">
              <channel><title>T</title><link>https://example.test</link><language>en</language>
                <item>
                  <title><![CDATA[Bitcoin &amp; friends]]></title>
                  <link>https://example.test/a?utm_source=rss</link>
                  <guid isPermaLink="false">a-1</guid>
                  <pubDate>Sun, 29 Nov 2026 05:28:59 +0000</pubDate>
                  <dc:creator>Jane Doe</dc:creator>
                  <category>Markets</category><category>Bitcoin</category><category>Markets</category>
                  <description><![CDATA[<p>Short</p>]]></description>
                  <content:encoded><![CDATA[<p>Full <b>text</b></p>]]></content:encoded>
                </item>
                <item>
                  <title>Second</title><link>https://example.test/b</link>
                  <pubDate>Sat, 28 Nov 2026 10:00:00 GMT</pubDate>
                  <description>&lt;p&gt;Only a summary&lt;/p&gt;</description>
                  <content:encoded></content:encoded>
                </item>
              </channel>
            </rss>""");

        assertThat(feed.format()).isEqualTo(FeedParser.Format.RSS);
        assertThat(feed.language()).isEqualTo("en");
        assertThat(feed.items()).hasSize(2);
        var a = feed.items().getFirst();
        assertThat(a.title()).isEqualTo("Bitcoin &amp; friends"); // CDATA is literal; plain-text conversion is the caller's job
        assertThat(a.html()).isEqualTo("<p>Full <b>text</b></p>");
        assertThat(a.author()).isEqualTo("Jane Doe");
        assertThat(a.categories()).containsExactly("Markets", "Bitcoin");
        assertThat(a.guid()).isEqualTo("a-1");
        assertThat(a.publishedAt()).isEqualTo(Instant.parse("2026-11-29T05:28:59Z"));
        var b = feed.items().get(1);
        assertThat(b.html()).isEqualTo("<p>Only a summary</p>"); // empty content:encoded falls back to description
        assertThat(b.publishedAt()).isEqualTo(Instant.parse("2026-11-28T10:00:00Z"));
    }

    @Test
    void atomReadsAlternateLinkContentAuthorAndPublished() {
        var feed = parse("""
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom" xml:lang="en-US">
              <title>Releases</title>
              <entry>
                <id>tag:github.com,2008:Repository/1/v30.0</id>
                <updated>2026-11-20T12:00:00Z</updated>
                <published>2026-11-19T08:30:00+08:00</published>
                <link rel="enclosure" href="https://example.test/file.tar.gz"/>
                <link rel="alternate" type="text/html" href="https://github.com/x/y/releases/tag/v30.0"/>
                <title>v30.0</title>
                <content type="xhtml"><div xmlns="http://www.w3.org/1999/xhtml"><p>Release <b>notes</b></p></div></content>
                <author><name>builder</name></author>
                <category term="release"/>
              </entry>
              <entry><id>e2</id><updated>2026-11-21T00:00:00Z</updated><link href="https://example.test/e2"/>
                <title type="html">&lt;b&gt;Two&lt;/b&gt;</title><summary>Sum</summary></entry>
            </feed>""");

        assertThat(feed.format()).isEqualTo(FeedParser.Format.ATOM);
        assertThat(feed.language()).isEqualTo("en-US");
        var e = feed.items().getFirst();
        assertThat(e.link()).isEqualTo("https://github.com/x/y/releases/tag/v30.0");
        assertThat(e.html()).isEqualTo("Release notes");
        assertThat(e.author()).isEqualTo("builder");
        assertThat(e.categories()).containsExactly("release");
        assertThat(e.publishedAt()).isEqualTo(Instant.parse("2026-11-19T00:30:00Z"));
        var e2 = feed.items().get(1);
        assertThat(e2.publishedAt()).isEqualTo(Instant.parse("2026-11-21T00:00:00Z")); // updated when no published
        assertThat(e2.title()).isEqualTo("<b>Two</b>");
        assertThat(e2.html()).isEqualTo("Sum");
    }

    @Test
    void externalEntitiesAreNeverResolved(@TempDir Path dir) throws Exception {
        Path secret = dir.resolve("secret.txt");
        Files.writeString(secret, "TOP-SECRET");
        String xml = """
            <?xml version="1.0"?>
            <!DOCTYPE rss [<!ENTITY xxe SYSTEM "%s">]>
            <rss version="2.0"><channel><item><title>&xxe;</title><link>https://example.test/x</link></item></channel></rss>"""
            .formatted(secret.toUri());
        try {
            var feed = parse(xml);
            assertThat(feed.items()).allSatisfy(i -> assertThat(String.valueOf(i.title())).doesNotContain("TOP-SECRET"));
        } catch (IllegalArgumentException rejected) {
            assertThat(rejected).hasMessageContaining("Malformed feed XML");
        }
    }

    @Test
    void malformedOrNonFeedDocumentsAreRejected() {
        assertThatThrownBy(() -> parse("<rss><channel><item><title>x</item></rss>")).isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Malformed feed XML");
        assertThatThrownBy(() -> parse("<html><body>not a feed</body></html>")).isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Not an RSS or Atom feed");
    }

    @Test
    void datesInCommonFeedFormatsParseAndOthersAreNull() {
        assertThat(FeedParser.date("Sun, 29 Nov 2026 05:28:59 GMT")).isEqualTo(Instant.parse("2026-11-29T05:28:59Z"));
        assertThat(FeedParser.date("Sun, 29 Nov 2026 00:28:59 EST")).isEqualTo(Instant.parse("2026-11-29T05:28:59Z"));
        assertThat(FeedParser.date("Sun, 29 Nov 2026 05:28 +0000")).isEqualTo(Instant.parse("2026-11-29T05:28:00Z"));
        assertThat(FeedParser.date("2026-11-29T05:28:59.123+00:00")).isEqualTo(Instant.parse("2026-11-29T05:28:59.123Z"));
        // A wrong weekday (4 Dec 2025 was a Thursday) does not discard the date.
        assertThat(FeedParser.date("Fri, 04 Dec 2025 01:00:00 GMT")).isEqualTo(Instant.parse("2025-12-04T01:00:00Z"));
        assertThat(FeedParser.date("Friday, 04 Dec 2025 01:00:00 +0000")).isEqualTo(Instant.parse("2025-12-04T01:00:00Z"));
        assertThat(FeedParser.date("yesterday")).isNull();
        assertThat(FeedParser.date(null)).isNull();
    }
}
