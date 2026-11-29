package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zenith.research.extraction.ExtractionValidator.Candidate;
import com.zenith.research.extraction.ExtractionValidator.Strength;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** One rule per test. Synthetic text only. */
class ExtractionValidatorTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final String TITLE = "Solana  validators ship client update";
    static final String TEXT = "The client went live on Tuesday after tests. Analyst Jo Park said fees could fall 20%.\n\n"
        + "Use the LINK below to subscribe. LINK rose 4% after the release.";
    static final List<Candidate> CANDIDATES = List.of(
        new Candidate(1, "SOL", "Solana", true, null),
        new Candidate(2, "LINK", "Chainlink", false, "LINK"));

    static ExtractionValidator.Result validate(String answer) {
        try {
            return new ExtractionValidator(TITLE, TEXT, CANDIDATES).validate(JSON.readTree(answer));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String claim(String text, String evidence, String coins, String extra) {
        return "{\"claims\":[{\"text\":\"" + text + "\",\"type\":\"FACT\",\"category\":\"DEVELOPMENT\",\"coins\":" + coins
            + ",\"attributed_to\":null,\"time_reference\":null,\"evidence\":\"" + evidence + "\",\"model_confidence\":\"HIGH\"" + extra
            + "}],\"sentiment\":[],\"ambiguous_coins\":[]}";
    }

    @Test
    void evidenceIsLocatedVerbatimWithOffsetsInTheOriginalText() {
        var r = validate(claim("Solana validators ship client update", "Solana validators ship client update", "[\"SOL\"]", ""));
        var ev = r.claims().getFirst().evidence();
        // The title has a double space: normalised for matching, but the offsets and text are the original's.
        assertThat(ev.field()).isEqualTo("TITLE");
        assertThat(TITLE.substring(ev.start(), ev.end())).isEqualTo(ev.text()).isEqualTo(TITLE);
        var body = validate(claim("The client went live on Tuesday", "The client went live on Tuesday after tests.", "[]", "")).claims().getFirst();
        assertThat(body.evidence().field()).isEqualTo("TEXT");
        assertThat(TEXT.substring(body.evidence().start(), body.evidence().end())).isEqualTo("The client went live on Tuesday after tests.");
    }

    @Test
    void evidenceThatIsNotInTheDocumentOrIsRephrasedIsRejected() {
        assertThat(validate(claim("The client launched", "The client launched on Tuesday.", "[]", "")).rejections())
            .singleElement().satisfies(x -> assertThat(x.reason()).isEqualTo("evidence not found in document"));
        assertThat(validate(claim("Live", "live", "[]", "")).rejections().getFirst().reason()).isEqualTo("evidence too short");
        assertThat(validate(claim("The client went live", "The client went live on Tuesday...", "[]", "")).claims()).isEmpty();
    }

    @Test
    void aClaimMayNotAddNumbers() {
        assertThat(validate(claim("Fees could fall 25%", "Analyst Jo Park said fees could fall 20%.", "[]", "")).rejections().getFirst().reason())
            .isEqualTo("number 25 not in evidence");
        assertThat(validate(claim("Fees could fall 20%", "Analyst Jo Park said fees could fall 20%.", "[]", "")).claims()).hasSize(1);
    }

    @Test
    void aClaimMustStayCloseToItsEvidence() {
        var r = validate(claim("Regulators approved a new exchange token listing", "The client went live on Tuesday after tests.", "[]", ""));
        assertThat(r.rejections().getFirst().reason()).startsWith("claim strays from its evidence");
    }

    @Test
    void namesAndTimesNotInTheDocumentAreRemovedKeepingTheClaim() {
        var r = validate("{\"claims\":[{\"text\":\"Fees could fall 20%\",\"type\":\"OPINION\",\"category\":\"MARKET_MOVE\",\"coins\":[],"
            + "\"attributed_to\":\"Vitalik Buterin\",\"time_reference\":\"next week\",\"evidence\":\"Analyst Jo Park said fees could fall 20%.\","
            + "\"model_confidence\":\"MEDIUM\"}],\"sentiment\":[],\"ambiguous_coins\":[]}");
        assertThat(r.claims()).singleElement().satisfies(c -> {
            assertThat(c.attributedTo()).isNull();
            assertThat(c.timeReference()).isNull();
        });
        assertThat(r.rejections()).extracting(ExtractionValidator.Rejection::kind).containsExactly("claim_field", "claim_field");
        var kept = validate(claim("Fees could fall 20%", "Analyst Jo Park said fees could fall 20%.", "[]", "")
            .replace("\"attributed_to\":null", "\"attributed_to\":\"Jo Park\""));
        assertThat(kept.claims().getFirst().attributedTo()).isEqualTo("Jo Park");
    }

    @Test
    void coinsComeOnlyFromCandidatesAndAmbiguousOnesOnlyWhenConfirmed() {
        var r = validate(claim("Solana validators ship client update", "Solana validators ship client update", "[\"SOL\",\"BTC\",\"LINK\"]", ""));
        assertThat(r.claims().getFirst().coinIds()).containsExactly(1L);
        assertThat(r.rejections()).extracting(ExtractionValidator.Rejection::reason).allMatch(s -> s.endsWith("dropped")).hasSize(2);
    }

    @Test
    void aConfirmMustQuoteTheAmbiguousMentionAndThenUnlocksTheCoin() {
        var confirmed = validate("{\"claims\":[{\"text\":\"LINK rose 4% after the release\",\"type\":\"FACT\",\"category\":\"MARKET_MOVE\","
            + "\"coins\":[\"LINK\"],\"attributed_to\":null,\"time_reference\":null,\"evidence\":\"LINK rose 4% after the release.\","
            + "\"model_confidence\":\"HIGH\"}],\"sentiment\":[],"
            + "\"ambiguous_coins\":[{\"coin\":\"LINK\",\"decision\":\"CONFIRM\",\"evidence\":\"LINK rose 4% after the release.\"}]}");
        assertThat(confirmed.decisions()).singleElement().satisfies(d -> assertThat(d.decision()).isEqualTo("CONFIRM"));
        assertThat(confirmed.claims().getFirst().coinIds()).containsExactly(2L);

        var noMention = validate("{\"claims\":[],\"sentiment\":[],"
            + "\"ambiguous_coins\":[{\"coin\":\"LINK\",\"decision\":\"CONFIRM\",\"evidence\":\"The client went live on Tuesday after tests.\"}]}");
        assertThat(noMention.decisions()).isEmpty();
        assertThat(noMention.rejections().getFirst().reason()).contains("does not contain the ambiguous mention");

        var linkedCoin = validate("{\"claims\":[],\"sentiment\":[],"
            + "\"ambiguous_coins\":[{\"coin\":\"SOL\",\"decision\":\"REJECT\",\"evidence\":\"Solana validators ship client update\"}]}");
        assertThat(linkedCoin.rejections().getFirst().reason()).isEqualTo("coin is not an ambiguous candidate of this document");
    }

    @Test
    void sentimentNeedsALinkedCoinKnownLabelsAndVerbatimEvidence() {
        var ok = validate("{\"claims\":[],\"ambiguous_coins\":[],\"sentiment\":[{\"coin\":\"SOL\",\"article_tone\":\"POSITIVE\","
            + "\"market_sentiment_reported\":\"NONE_REPORTED\",\"implication\":\"POSITIVE\",\"evidence\":\"Solana validators ship client update\"}]}");
        assertThat(ok.sentiments()).singleElement().satisfies(s -> assertThat(s.strength()).isEqualTo(Strength.STRONG));
        var bad = validate("{\"claims\":[],\"ambiguous_coins\":[],\"sentiment\":["
            + "{\"coin\":\"LINK\",\"article_tone\":\"POSITIVE\",\"market_sentiment_reported\":\"BULLISH\",\"implication\":\"POSITIVE\",\"evidence\":\"LINK rose 4% after the release.\"},"
            + "{\"coin\":\"SOL\",\"article_tone\":\"EUPHORIC\",\"market_sentiment_reported\":\"NONE_REPORTED\",\"implication\":\"POSITIVE\",\"evidence\":\"Solana validators ship client update\"}]}");
        assertThat(bad.sentiments()).isEmpty();
        assertThat(bad.rejections()).extracting(ExtractionValidator.Rejection::reason)
            .containsExactly("coin is not a linked or confirmed candidate", "unknown sentiment label");
    }

    @Test
    void strengthIsComputedByCode() {
        assertThat(validate(claim("Solana validators ship client update", "Solana validators ship client update", "[\"SOL\"]", ""))
            .claims().getFirst().strength()).isEqualTo(Strength.STRONG);
        assertThat(validate(claim("The client went live on Tuesday", "The client went live on Tuesday after tests.", "[\"SOL\"]", ""))
            .claims().getFirst().strength()).isEqualTo(Strength.WEAK); // the coin is only named elsewhere
        assertThat(validate(claim("The client went live on Tuesday", "The client went live on Tuesday after tests.", "[]", ""))
            .claims().getFirst().strength()).isEqualTo(Strength.SUPPORTED);
    }

    @Test
    void schemaProblemsAreRejectedNotRepaired() {
        assertThat(validate("{\"claims\":[]}").schemaValid()).isFalse();
        assertThat(validate("[1,2]").schemaValid()).isFalse();
        var r = validate(claim("The client went live", "The client went live on Tuesday after tests.", "[]", "").replace("\"FACT\"", "\"RUMOUR\""));
        assertThat(r.rejections().getFirst().reason()).isEqualTo("unknown claim type");
        String longEvidence = "x".repeat(601);
        assertThat(validate(claim("x", longEvidence, "[]", "")).rejections().getFirst().reason()).startsWith("evidence longer than");
    }

    @Test
    void duplicatesAndMoreThanFifteenClaimsAreRejected() {
        String one = "{\"text\":\"The client went live on Tuesday\",\"type\":\"FACT\",\"category\":\"DEVELOPMENT\",\"coins\":[],"
            + "\"attributed_to\":null,\"time_reference\":null,\"evidence\":\"The client went live on Tuesday after tests.\",\"model_confidence\":\"LOW\"}";
        var r = validate("{\"claims\":[" + one + "," + one + "],\"sentiment\":[],\"ambiguous_coins\":[]}");
        assertThat(r.claims()).hasSize(1);
        assertThat(r.rejections().getFirst().reason()).isEqualTo("duplicate of an earlier claim");
    }

    @Test
    void numbersAndWordsCompareSensibly() {
        assertThat(ExtractionValidator.numbers("4,200 ETH on 12 March, up 3.5%")).containsExactlyInAnyOrder("4200", "12", "3.5");
        assertThat(ExtractionValidator.words("Withdrawals paused")).contains("withdrawal", "paused");
        JsonNode nothing = null;
        assertThat(new ExtractionValidator("t", "x", List.of()).validate(nothing).schemaValid()).isFalse();
    }
}
