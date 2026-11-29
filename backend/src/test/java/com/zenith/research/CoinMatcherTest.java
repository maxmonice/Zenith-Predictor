package com.zenith.research;

import com.zenith.research.CoinMatcher.Alias;
import com.zenith.research.CoinMatcher.Coin;
import com.zenith.research.CoinMatcher.Link;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** Precision-first matching: ordinary words, abbreviations and contained names must never link a coin. */
class CoinMatcherTest {

    static final List<Coin> MEMBERS = List.of(
        new Coin(1, "BTC", "Bitcoin", List.of()), new Coin(2, "ETH", "Ethereum", List.of()), new Coin(3, "BCH", "Bitcoin Cash", List.of()),
        new Coin(4, "LINK", "Chainlink", List.of("0x514910771af9ca656af840dff83e8264ecf986ca")), new Coin(5, "NEAR", "Near Protocol", List.of()),
        new Coin(6, "DOGE", "Dogecoin", List.of()), new Coin(7, "ADA", "Cardano", List.of()), new Coin(8, "AVAX", "Avalanche", List.of()),
        new Coin(9, "SOL", "Solana", List.of()), new Coin(10, "UNI", "Uniswap", List.of()), new Coin(11, "XRP", "XRP", List.of()));

    // The ambiguity rows as seeded by V12 for these members.
    static final List<Alias> CURATED = List.of(
        new Alias("LINK", "Chainlink", "LINK", "TICKER", true), new Alias("NEAR", "Near Protocol", "NEAR", "TICKER", true),
        new Alias("DOGE", "Dogecoin", "DOGE", "TICKER", true), new Alias("ADA", "Cardano", "ADA", "TICKER", true),
        new Alias("UNI", "Uniswap", "UNI", "TICKER", true), new Alias("AVAX", "Avalanche", "Avalanche", "NAME", true),
        new Alias("ETH", "Ethereum", "Ether", "NAME", true), new Alias("NEAR", "Near Protocol", "NEAR Protocol", "PROJECT", false),
        new Alias("AVAX", "Avalanche", "Ava Labs", "PROJECT", false), new Alias("UNI", "Uniswap", "Uniswap Labs", "PROJECT", false),
        new Alias(null, null, "Ethereum Classic", "BLOCK", false), new Alias(null, null, "Department of Government Efficiency", "BLOCK", false),
        new Alias(null, null, "Bitcoin Magazine", "BLOCK", false),
        new Alias("GONE", "Not A Member", "Gone", "PROJECT", false)); // curated rows for non-members are ignored

    static final CoinMatcher M = new CoinMatcher(MEMBERS, CURATED);

    static Map<Long, String> statuses(String title, String text) {
        return M.match(title, text, null).stream().collect(Collectors.toMap(Link::coinId, l -> l.status() + "/" + l.method()));
    }

    @Test
    void namesCashtagsContractsAndUnambiguousTickersLink() {
        assertThat(statuses("Bitcoin tops $60,000", null)).containsExactly(Map.entry(1L, "LINKED/NAME"));
        assertThat(statuses("ETH and XRP lead gains", "bitcoin lags")).containsOnly(
            Map.entry(2L, "LINKED/TICKER"), Map.entry(11L, "LINKED/NAME"), Map.entry(1L, "LINKED/NAME"));
        assertThat(statuses("Traders pile into $sol", null)).containsExactly(Map.entry(9L, "LINKED/CASHTAG"));
        assertThat(statuses("Oracle token moves", "Contract 0x514910771AF9Ca656af840dff83E8264EcF986CA saw inflows"))
            .containsExactly(Map.entry(4L, "LINKED/CONTRACT"));
        assertThat(statuses("NEAR Protocol upgrade ships", null)).containsExactly(Map.entry(5L, "LINKED/ALIAS"));
    }

    @Test
    void ordinaryWordsAndOtherMeaningsNeverLink() {
        assertThat(statuses("Click the LINK below", "Prices stay NEAR highs; UNI students protest; ADA compliance rules")).containsOnly(
            Map.entry(4L, "AMBIGUOUS/TICKER"), Map.entry(5L, "AMBIGUOUS/TICKER"), Map.entry(10L, "AMBIGUOUS/TICKER"),
            Map.entry(7L, "AMBIGUOUS/TICKER"));
        assertThat(statuses("link to the article", "in the near term")).isEmpty(); // tickers only count in capitals
        assertThat(statuses("DOGE cuts agency budgets", null)).containsExactly(Map.entry(6L, "AMBIGUOUS/TICKER"));
        assertThat(statuses("Department of Government Efficiency report", null)).isEmpty();
        assertThat(statuses("Avalanche warning issued for the Alps", null)).containsExactly(Map.entry(8L, "AMBIGUOUS/NAME"));
        assertThat(statuses("Ether prices", null)).containsExactly(Map.entry(2L, "AMBIGUOUS/NAME"));
    }

    @Test
    void aStrongMatchForTheSameCoinResolvesItsAmbiguousMentions() {
        assertThat(statuses("Chainlink rallies as LINK breaks out", null)).containsExactly(Map.entry(4L, "LINKED/NAME"));
        assertThat(statuses("Dogecoin jumps; DOGE holders cheer", null)).containsExactly(Map.entry(6L, "LINKED/NAME"));
        assertThat(statuses("Ava Labs says Avalanche fees fell", null)).containsExactly(Map.entry(8L, "LINKED/ALIAS"));
    }

    @Test
    void longerNamesAndBlockedPhrasesWinOverContainedNames() {
        assertThat(statuses("Bitcoin Cash forks again", null)).containsExactly(Map.entry(3L, "LINKED/NAME"));
        assertThat(statuses("Ethereum Classic hit by attack", null)).isEmpty();
        assertThat(statuses("Bitcoin Magazine interview", null)).isEmpty();
        assertThat(statuses("Bitcoin and Bitcoin Cash diverge", null)).containsOnly(Map.entry(1L, "LINKED/NAME"), Map.entry(3L, "LINKED/NAME"));
        assertThat(statuses("Bitcoiners rally", "BTCUSD and XRPL")).isEmpty(); // part of a longer word
    }

    @Test
    void evidenceRecordsWhereTheMatchWasPreferringTheTitle() {
        Link l = M.match("Solana outage", "Earlier, Solana validators restarted.", null).getFirst();
        assertThat(l).extracting(Link::field, Link::spanStart, Link::evidenceSpan, Link::inTitle).containsExactly("TITLE", 0, "Solana", true);
        Link body = M.match("Outage", "Earlier, Solana validators restarted.", null).getFirst();
        assertThat(body).extracting(Link::field, Link::spanStart, Link::evidenceSpan, Link::inTitle).containsExactly("TEXT", 9, "Solana", false);
    }

    @Test
    void anOfficialFeedLinksItsOwnCoin() {
        List<Link> links = M.match("v30.0 released", "Release notes", 1L);
        assertThat(links).singleElement().extracting(Link::status, Link::method, Link::field).containsExactly("LINKED", "OFFICIAL_FEED", null);
    }

    @Test
    void marketWrapsAreMarkedLowRelevance() {
        String wrap = "Bitcoin, Ethereum, Bitcoin Cash, Chainlink, Near Protocol, Dogecoin, Cardano, Solana, Uniswap and XRP moved.";
        List<Link> links = M.match("Markets wrap", wrap, null);
        assertThat(links).hasSize(10).allMatch(Link::lowRelevance);
        assertThat(M.match("Bitcoin and Solana", null, null)).noneMatch(Link::lowRelevance);
    }
}
