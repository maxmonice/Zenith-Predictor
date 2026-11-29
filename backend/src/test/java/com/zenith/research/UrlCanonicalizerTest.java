package com.zenith.research;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UrlCanonicalizerTest {

    @Test
    void variantsOfOneArticleShareOneCanonicalUrl() {
        String expected = "https://coindesk.com/markets/2026/11/29/btc-falls";
        for (String v : new String[]{
            "https://www.coindesk.com/markets/2026/11/29/btc-falls/",
            "http://WWW.CoinDesk.com/markets/2026/11/29/btc-falls?utm_source=rss&utm_medium=feed",
            "https://coindesk.com:443/markets/2026/11/29/btc-falls#comments",
            "https://coindesk.com/markets/2026/11/29/btc-falls?fbclid=abc&mc_cid=x"}) {
            assertThat(UrlCanonicalizer.canonical(v, null)).as(v).isEqualTo(expected);
        }
    }

    @Test
    void rulesThatCouldMergeDistinctPagesAreNotApplied() {
        // An /amp path segment can be a real page (a tag, a category), not an AMP copy.
        assertThat(UrlCanonicalizer.canonical("https://example.test/tags/amp", null)).isEqualTo("https://example.test/tags/amp");
        assertThat(UrlCanonicalizer.canonical("https://example.test/tags", null)).isEqualTo("https://example.test/tags");
        // ref selects a git ref on GitHub; amp can be a real parameter.
        assertThat(UrlCanonicalizer.canonical("https://github.com/x/y/blob/main/README.md?ref=v1", null))
            .isNotEqualTo(UrlCanonicalizer.canonical("https://github.com/x/y/blob/main/README.md?ref=v2", null));
        assertThat(UrlCanonicalizer.canonical("https://example.test/a?amp=1", null)).isEqualTo("https://example.test/a?amp=1");
        // Route fragments in single-page sites address different articles.
        assertThat(UrlCanonicalizer.canonical("https://spa.example.test/#/news/1", null))
            .isEqualTo("https://spa.example.test/#/news/1")
            .isNotEqualTo(UrlCanonicalizer.canonical("https://spa.example.test/#/news/2", null));
        assertThat(UrlCanonicalizer.canonical("https://spa.example.test/#!/post/9", null)).isEqualTo("https://spa.example.test/#!/post/9");
        // Case in the path is significant.
        assertThat(UrlCanonicalizer.canonical("https://example.test/Post-A", null))
            .isNotEqualTo(UrlCanonicalizer.canonical("https://example.test/post-a", null));
    }

    @Test
    void linksToABareSiteRootAreRejectedRatherThanMergingEveryItem() {
        assertThatThrownBy(() -> UrlCanonicalizer.canonical("https://www.example.test/", null)).isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("site root");
        assertThatThrownBy(() -> UrlCanonicalizer.canonical("https://example.test/?utm_source=rss#top", null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(UrlCanonicalizer.canonical("https://example.test/?p=123", null)).isEqualTo("https://example.test/?p=123");
    }

    @Test
    void meaningfulParametersAreKeptAndSorted() {
        assertThat(UrlCanonicalizer.canonical("https://example.test/news?p=2&id=7&utm_campaign=x", null))
            .isEqualTo("https://example.test/news?id=7&p=2");
        assertThat(UrlCanonicalizer.canonical("https://example.test:8443/a", null)).isEqualTo("https://example.test:8443/a");
    }

    @Test
    void relativeLinksResolveAgainstTheFeed() {
        assertThat(UrlCanonicalizer.canonical("/blog/post-1", "https://blog.example.test/feed.xml"))
            .isEqualTo("https://blog.example.test/blog/post-1");
    }

    @Test
    void nonHttpOrMalformedUrlsAreRejected() {
        assertThatThrownBy(() -> UrlCanonicalizer.canonical("javascript:alert(1)", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> UrlCanonicalizer.canonical("file:///etc/passwd", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> UrlCanonicalizer.canonical("http://exa mple.test/a b", null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void hashIsStableHex() {
        assertThat(UrlCanonicalizer.sha256("https://example.test/a")).hasSize(64).matches("[0-9a-f]+")
            .isEqualTo(UrlCanonicalizer.sha256("https://example.test/a"));
    }
}
