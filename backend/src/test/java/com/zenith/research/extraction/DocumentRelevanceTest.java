package com.zenith.research.extraction;

import com.zenith.research.extraction.DocumentRelevance.Link;
import com.zenith.research.extraction.DocumentRelevance.Result;
import com.zenith.research.extraction.DocumentRelevance.Tier;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.zenith.research.extraction.DocumentRelevance.Tier.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Adversarial synthetic cases for the S3 relevance experiment. The expectations are what the rule's documented
 * principles imply (title salience, source assertion, repetition; weak terms keep but never discard), not values tuned
 * to the gold set. Where the rule is known to be wrong the test says so.
 */
class DocumentRelevanceTest {

    static Result tier(String title, String text, Link... links) {
        return DocumentRelevance.assess(title, text, List.of(links), false);
    }

    static Tier of(String title, String text, Link... links) {
        return tier(title, text, links).tier();
    }

    static Link link(String status, String method, boolean inTitle) {
        return new Link("SOL", status, method, inTitle);
    }

    // ---------------------------------------------------------------- the user's adversarial cases

    @Test
    void aNonCryptoFinancialArticleMentioningBitcoinOnlyInPassingIsBorderlineNotCrypto() {
        String title = "Fed holds rates steady as inflation cools";
        String once = "Policymakers held rates. Households with savings in equities, bonds or assets such as Bitcoin felt little change. Housing costs eased.";
        assertThat(of(title, once)).isEqualTo(BORDERLINE); // kept and labelled, not trusted as CRYPTO, never discarded
        assertThat(tier(title, once).reasons()).containsExactly("one strong signal");
        // Known false positive, harmless: a second passing mention reaches the repetition threshold.
        assertThat(of(title, once + " Some Bitcoin holders also sold.")).isEqualTo(CRYPTO);
    }

    @Test
    void aCryptoRelatedSecAnnouncementWithNoSpecificCoinIsRecognisedByConceptTerms() {
        assertThat(of("SEC Charges Firm Over Crypto Asset Trading Platform", "The Commission today charged a firm.")).isEqualTo(CRYPTO);
        assertThat(of("SEC Proposal on Custody", "The proposal covers custody of crypto assets by advisers and of other digital assets by funds.")).isEqualTo(CRYPTO);
        // One concept term only, in the text: kept, labelled (the shape of gold doc 801, "tokenized securities").
        assertThat(of("SEC Committee to Host Meeting", "The meeting will discuss the trading of tokenized securities and bankruptcy.")).isEqualTo(BORDERLINE);
        // An equities-only notice stays NONE.
        assertThat(of("Regulator Proposes Changes to a Market Reporting System", "The agency proposed to withdraw Rule 42 of Regulation XQ.")).isEqualTo(NONE);
    }

    @Test
    void aCryptoSecurityIncidentIsRecognisedWhenItUsesCryptoVocabularyAndKnownToBeMissedWhenItDoesNot() {
        assertThat(of("Attackers drain $50 million from lending protocol",
            "Attackers drained $50 million through a flaw in a smart contract used by the lending protocol.")).isEqualTo(BORDERLINE);
        assertThat(of("Crypto exchange hacked for $50 million", "The exchange halted withdrawals.")).isEqualTo(CRYPTO);
        // KNOWN FALSE NEGATIVE: no crypto vocabulary and no coin link at all. No deterministic lexicon can know; exposure is
        // limited to documents without a coin candidate (REGULATOR sources), because every other source needs one to be eligible.
        assertThat(of("Hackers steal $50 million", "A hacker stole $50 million from users of an online platform on Tuesday.")).isEqualTo(NONE);
    }

    @Test
    void aCryptoArticleWithNoExtractableClaimsIsStillCryptoRelated() {
        Result r = tier("Bitcoin price today", "BTC 61,000");
        assertThat(r.tier()).isEqualTo(CRYPTO); // relevance
        assertThat(Extractability.sufficientContent("BTC 61,000")).isFalse(); // extractability, a separate question
        assertThat(Extractability.sufficientContent("The Commission today charged eight entities for defrauding investors of more than $37 million.")).isFalse();
        assertThat(Extractability.sufficientContent("The Commission today charged eight Colorado based entities, likely operated by individuals "
            + "located overseas, for defrauding investors out of more than $37 million after luring them to believe")).isTrue();
        // The shape of gold doc 9: official-feed link, a bot trailer as the whole text.
        Result doc9 = tier("v4.5.0-alpha.3: Bump version to 4.5.0-alpha.3 (#16402)", "Co-authored-by: github-actions[bot] <41898282+github-actions[bot]@users.noreply.github.com>",
            link("LINKED", "OFFICIAL_FEED", false));
        assertThat(doc9.tier()).isEqualTo(CRYPTO);
        assertThat(doc9.reasons()).containsExactly("official feed link");
        assertThat(Extractability.sufficientContent("Co-authored-by: github-actions[bot] <41898282+github-actions[bot]@users.noreply.github.com>")).isFalse();
    }

    @Test
    void conceptTermsWithoutAnyCoinNameCarryADocument() {
        String text = "The firm will offer digital assets custody and tokenization services on its blockchain, and is weighing a virtual currency product.";
        Result r = tier("Bank expands services", text);
        assertThat(r.tier()).isEqualTo(CRYPTO);
        assertThat(r.strongTerms()).containsExactly("digital assets", "virtual currency");
        // Only the ambiguous-sense terms (blockchain, custody, tokenization): kept and labelled, never CRYPTO on their own.
        assertThat(of("Bank expands services", "The firm will offer custody and tokenization services on its blockchain.")).isEqualTo(BORDERLINE);
    }

    @Test
    void metaphoricalUseOfTokenWalletOrBlockchainCanKeepADocumentButNeverMakesItCrypto() {
        Result r = tier("Retailer reports quarterly results", "The loyalty token scheme lifted wallet share, and the board calls its approval process a blockchain of sign-offs.");
        assertThat(r.tier()).isEqualTo(BORDERLINE);
        assertThat(r.reasons().get(0)).startsWith("weak term(s)");
        // Weak terms never discard: a harmless false positive (today's behaviour), not a loss.
        assertThat(of("Cryptography library update", "The release fixes a cryptographic bug in the signature code.")).isEqualTo(NONE);
        assertThat(of("Whether to expect rain", "Whether the ether of the evening stays calm.").name()).isEqualTo("BORDERLINE"); // 'ether' is weak; 'whether' is not a match
    }

    // ---------------------------------------------------------------- links, boundaries, ordering

    @Test
    void coinLinksCountByMethodAndAmbiguousCandidatesAreNotASignal() {
        assertThat(of("Weekly report", "Nothing about crypto assets here.", link("LINKED", "NAME", true))).isEqualTo(CRYPTO);
        assertThat(of("Weekly report", "Plain text.", link("LINKED", "NAME", false))).isEqualTo(BORDERLINE); // one signal
        assertThat(of("Weekly report", "Plain text.", new Link("SOL", "LINKED", "NAME", false), new Link("ETH", "LINKED", "TICKER", false))).isEqualTo(CRYPTO); // two coins
        assertThat(of("Weekly report", "Plain text.", link("AMBIGUOUS", "TICKER", false))).isEqualTo(NONE);
        assertThat(DocumentRelevance.assess("Weekly report", "Plain text.", List.of(link("AMBIGUOUS", "TICKER", false)), true).tier()).isEqualTo(BORDERLINE);
        assertThat(of("Weekly report", "Plain text.", link("LINKED", "OFFICIAL_FEED", false))).isEqualTo(CRYPTO);
    }

    @Test
    void wordBoundariesCaseAndPluralsBehave() {
        for (String s : List.of("BITCOIN", "Cryptocurrency", "crypto-asset", "NFTs", "DeFi", "Bitcoins", "stablecoin", "on-chain", "Ethereum's")) {
            assertThat(DocumentRelevance.STRONG.matcher(s).find()).as(s).isTrue();
        }
        for (String s : List.of("cryptography", "cryptographic", "cryptanalysis", "bitcoinlike", "ethereums2", "nftsx", "undefined")) {
            assertThat(DocumentRelevance.STRONG.matcher(s).find()).as(s).isFalse();
        }
        assertThat(DocumentRelevance.WEAK.matcher("whether").find()).isFalse();
        assertThat(DocumentRelevance.WEAK.matcher("Tokenised assets").find()).isTrue();
    }

    @Test
    void addingASignalNeverLowersTheTier() {
        List<String> texts = List.of("Plain text about rates.", "Plain text about a token.", "Plain text about Bitcoin.", "Plain text about Bitcoin and crypto assets.");
        Tier previous = NONE;
        for (String t : texts) {
            Tier now = of("Report", t);
            assertThat(now.ordinal()).isLessThanOrEqualTo(previous.ordinal()); // enum order is CRYPTO, BORDERLINE, NONE
            previous = now;
            if (!t.equals(texts.get(0))) assertThat(now).isNotEqualTo(NONE);
        }
    }

    @Test
    void emptyAndNullInputAreNone() {
        assertThat(DocumentRelevance.assess(null, null, List.of(), false).tier()).isEqualTo(NONE);
        assertThat(of("", "")).isEqualTo(NONE);
    }
}
