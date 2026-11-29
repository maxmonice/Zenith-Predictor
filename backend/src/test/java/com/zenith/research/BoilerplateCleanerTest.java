package com.zenith.research;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Footer shapes as observed in the live CryptoSlate and Bitcoin Magazine feeds on 2026-11-29 (wording paraphrased). */
class BoilerplateCleanerTest {

    static final String CS_FOOTER = " Read the full story on CryptoSlate Understand the crypto stories that matter and what to watch next. "
        + "Get The Catalyst in your inbox";

    @Test
    void cryptoSlateFooterIsCut() {
        assertThat(BoilerplateCleaner.clean("CryptoSlate", "T", "Tether burned 4 billion USDT." + CS_FOOTER))
            .isEqualTo("Tether burned 4 billion USDT.");
    }

    @Test
    void cryptoSlateRuleAppliesOnlyToCryptoSlate() {
        String quote = "An editor said: Read the full story on CryptoSlate tomorrow.";
        assertThat(BoilerplateCleaner.clean("CoinDesk", "T", quote)).isEqualTo(quote);
    }

    @Test
    void wordPressFooterIsCutOnlyWhenItNamesThisDocumentsTitle() {
        String title = "Bitcoin Price Trades Near $61,300 as Futures Rally";
        String body = "Bitcoin held its range on Friday.";
        assertThat(BoilerplateCleaner.clean("Bitcoin Magazine", title,
            body + " This post " + title + " first appeared on Bitcoin Magazine and is written by Jane Doe.")).isEqualTo(body);
        assertThat(BoilerplateCleaner.clean("Some Blog", "Title", body + " The post Title appeared first on Some Blog.")).isEqualTo(body);
    }

    @Test
    void articleTextAboutAPostIsNeverCut() {
        String text = "The post office first appeared on Main Street in 1901, and this post covers its history in detail.";
        assertThat(BoilerplateCleaner.clean("Bitcoin Magazine", "History of the post office", text)).isEqualTo(text);
        // A footer for a different title is not this document's footer.
        String other = "Body. This post Another Story first appeared on Bitcoin Magazine and is written by Jane Doe.";
        assertThat(BoilerplateCleaner.clean("Bitcoin Magazine", "This Story", other)).isEqualTo(other);
        // Footer-like text followed by more sentences is not a trailing footer.
        String mid = "This post T first appeared on Site. Then more reporting followed. And more.";
        assertThat(BoilerplateCleaner.clean("Site", "T", mid)).isEqualTo(mid);
    }

    @Test
    void footerOnlyTextBecomesNull() {
        assertThat(BoilerplateCleaner.clean("CryptoSlate", "T", CS_FOOTER.strip())).isNull();
        assertThat(BoilerplateCleaner.clean("CryptoSlate", "T", null)).isNull();
    }
}
