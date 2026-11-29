package com.zenith.research;

import com.zenith.research.ResearchStore.Feed;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Terms enforcement with the shipped defaults: unverified sources are not polled and no contact is declared. */
class ResearchTermsTest {

    private static Feed feed(String termsStatus) {
        return feed(termsStatus, "https://example.test/feed");
    }

    private static Feed feed(String termsStatus, String url) {
        return new Feed(1, 1, "S", "NEWS", "EXCERPT", termsStatus, "RSS", url, null, 30, true, null, null, null, null, 0, null);
    }

    private static ResearchService service(boolean allowUnverified, String contact) {
        return new ResearchService(null, mock(ResearchStore.class), null, Clock.systemUTC(), allowUnverified, contact);
    }

    @Test
    void defaultsPollOnlyPermittedSources() {
        ResearchService s = service(false, "");
        assertThat(s.termsBlock(feed("PERMITTED"), Set.of())).isNull();
        assertThat(s.termsBlock(feed("UNVERIFIED"), Set.of())).contains("ZENITH_RESEARCH_ALLOW_UNVERIFIED");
        assertThat(s.termsBlock(feed("CONDITIONAL"), Set.of())).contains("ZENITH_RESEARCH_CONTACT");
        assertThat(s.termsBlock(feed("PROHIBITED"), Set.of())).isEqualTo("terms prohibit automated collection");
    }

    @Test
    void optInsUnlockOnlyTheirOwnCategoryAndNeverProhibited() {
        ResearchService s = service(true, "Jane Doe jane@example.org");
        assertThat(s.termsBlock(feed("UNVERIFIED"), Set.of())).isNull();
        assertThat(s.termsBlock(feed("CONDITIONAL"), Set.of())).isNull();
        assertThat(s.termsBlock(feed("PROHIBITED"), Set.of())).isNotNull();
    }

    @Test
    void aProhibitedHostIsRefusedWhateverSourceItIsFiledUnder() {
        ResearchService s = service(true, null);
        Set<String> prohibited = Set.of("decrypt.co", "blog.ethereum.org");
        assertThat(s.termsBlock(feed("PERMITTED", "https://decrypt.co/feed"), prohibited)).contains("feed host");
        assertThat(s.termsBlock(feed("PERMITTED", "https://www.decrypt.co/feed"), prohibited)).contains("feed host");
        assertThat(s.termsBlock(feed("PERMITTED", "https://news.decrypt.co/rss"), prohibited)).contains("feed host");
        assertThat(s.termsBlock(feed("PERMITTED", "https://notdecrypt.co/feed"), prohibited)).isNull();
        assertThat(s.termsBlock(feed("PERMITTED", "https://ethereum.org/feed"), prohibited)).isNull(); // parent of a prohibited host
        assertThat(s.termsBlock(feed("PERMITTED", "not a url"), prohibited)).isNotNull();
    }

    @Test
    void theSecContactMustBeANameAndAnEmail() {
        assertThat(ResearchService.validContact("Jane Doe jane@example.org")).isEqualTo("Jane Doe jane@example.org");
        assertThat(ResearchService.validContact("  Zenith Personal admin@example.co.uk ")).isEqualTo("Zenith Personal admin@example.co.uk");
        assertThat(ResearchService.validContact("jane@example.org")).isNull();       // no name
        assertThat(ResearchService.validContact("Jane Doe")).isNull();               // no email
        assertThat(ResearchService.validContact("Jane jane@localhost")).isNull();    // no domain
        assertThat(ResearchService.validContact("Jane\r\nX-Evil: 1 a@b.org")).isNull(); // header injection
        assertThat(ResearchService.validContact("   ")).isNull();
        assertThat(ResearchService.validContact(null)).isNull();
        // An invalid contact counts as none: SEC stays off.
        assertThat(service(false, "jane@example.org").termsBlock(feed("CONDITIONAL"), Set.of())).contains("ZENITH_RESEARCH_CONTACT");
    }
}
