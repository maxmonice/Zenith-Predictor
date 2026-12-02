package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zenith.llm.LlmClient;
import com.zenith.research.extraction.ExtractionPrompt.DocumentInput;
import com.zenith.research.extraction.ExtractionValidator.Candidate;
import com.zenith.research.extraction.ExtractionValidator.Rejection;
import com.zenith.research.extraction.ExtractionValidator.Result;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The S3 relevance gate as wired into the validator: REGULATOR documents only; NONE rejects claims (explicitly, without
 * counting toward the retry threshold); BORDERLINE keeps and labels; CRYPTO is untouched; every other source type is never
 * gated; relevance never looks at how much text there is.
 */
class RegulatorRelevanceGateTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final String NONE_TITLE = "Regulator Proposes Changes to a Market Reporting System";
    static final String NONE_TEXT = "The agency today published a draft to change how a reporting system is run and paid for. "
        + "The agency is proposing to withdraw Rule 42 of Regulation XQ.";
    static final String EV1 = "The agency is proposing to withdraw Rule 42 of Regulation XQ.";
    static final String EV2 = "The agency today published a draft to change how a reporting system is run and paid for.";

    static String answer(String... evidences) throws Exception {
        ObjectNode a = JSON.createObjectNode();
        ArrayNode claims = a.putArray("claims");
        for (String ev : evidences) {
            ObjectNode c = claims.addObject();
            c.put("text", ev.replaceAll("\\.$", "")).put("type", "ANNOUNCEMENT").put("category", "REGULATORY").putArray("coins");
            c.putNull("attributed_to").putNull("time_reference");
            c.put("evidence", ev).put("model_confidence", "HIGH");
        }
        a.putArray("sentiment");
        a.putArray("ambiguous_coins");
        return JSON.writeValueAsString(a);
    }

    static Result run(String sourceType, String title, String text, List<Candidate> candidates, String answer) throws Exception {
        return new ExtractionValidator(title, text, candidates, sourceType).validate(JSON.readTree(answer));
    }

    static long counted(Result r) {
        return r.rejections().stream().filter(ExtractionService::countsAsRejection).count();
    }

    static List<String> kinds(Result r) {
        return r.rejections().stream().map(Rejection::kind).toList();
    }

    // ---------------------------------------------------------------- the three tiers on a regulator document

    @Test
    void aRegulatorDocumentWithNoCryptoSignalHasEveryClaimRejectedWithAnExplicitReason() throws Exception {
        Result r = run("REGULATOR", NONE_TITLE, NONE_TEXT, List.of(), answer(EV1, EV2));

        assertThat(r.schemaValid()).isTrue();
        assertThat(r.items()).isEqualTo(2);
        assertThat(r.claims()).isEmpty();
        assertThat(r.rejections().stream().filter(x -> x.kind().equals("claim_relevance")).map(Rejection::reason))
            .containsExactly(DocumentRelevance.NONE_REASON, DocumentRelevance.NONE_REASON);
        assertThat(DocumentRelevance.NONE_REASON).isEqualTo("document has no crypto-relevance signal");
        assertThat(r.rejections().stream().filter(x -> x.kind().equals("claim_relevance")).map(Rejection::index)).containsExactly(0, 1);
        assertThat(r.rejections().stream().filter(x -> x.kind().equals("relevance_note")).map(Rejection::reason))
            .containsExactly("document relevance NONE: no crypto signal");
        assertThat(counted(r)).as("relevance outcomes never count toward the rejected share").isZero();
    }

    @Test
    void aCryptoRegulatorDocumentIsUntouched() throws Exception {
        String title = "SEC Charges Firm Over Crypto Asset Trading Platform";
        Result r = run("REGULATOR", title, "The Commission today charged a firm. It said the platform was fake.", List.of(),
            answer("The Commission today charged a firm.", "It said the platform was fake."));
        assertThat(r.claims()).hasSize(2);
        assertThat(r.rejections()).isEmpty(); // no note for CRYPTO
    }

    @Test
    void aBorderlineRegulatorDocumentIsKeptAndLabelled() throws Exception {
        Result r = run("REGULATOR", "SEC Committee to Host Meeting",
            "The meeting will discuss the trading of tokenized securities, bankruptcy and accounting oversight on Dec. 3.", List.of(),
            answer("The meeting will discuss the trading of tokenized securities, bankruptcy and accounting oversight on Dec. 3."));
        assertThat(r.claims()).hasSize(1); // not discarded
        assertThat(kinds(r)).containsExactly("relevance_note");
        assertThat(r.rejections().get(0).reason()).isEqualTo("document relevance BORDERLINE: weak term(s) [tokenized]");
        assertThat(counted(r)).isZero();
    }

    // ---------------------------------------------------------------- scope: nothing but REGULATOR is gated

    @Test
    void everyOtherSourceTypeKeepsExactlyTheEligibilityItHad() throws Exception {
        // syn-29: crypto coverage of an unlisted coin, no candidate, no lexicon term. Not a regulator: must be untouched.
        String title = "Exchange lists a new memecoin";
        String text = "A fictional exchange listed the WIDGET memecoin on Monday. It said trading would start with a 10% daily price limit.";
        String ans = answer("A fictional exchange listed the WIDGET memecoin on Monday.", "It said trading would start with a 10% daily price limit.");
        for (String type : new String[]{"NEWS", "OFFICIAL", "SOCIAL", "UNKNOWN", "", null}) {
            Result r = run(type, title, text, List.of(), ans);
            assertThat(r.claims()).as("source type " + type).hasSize(2);
            assertThat(r.rejections()).as("source type " + type).isEmpty();
        }
        // The same text as a REGULATOR document would be NONE: the gate is what differs, not the document.
        assertThat(run("REGULATOR", title, text, List.of(), ans).claims()).isEmpty();
        // The three-argument constructor (no source type) never gates.
        Result r = new ExtractionValidator(title, text, List.of()).validate(JSON.readTree(ans));
        assertThat(r.claims()).hasSize(2);
        assertThat(r.rejections()).isEmpty();
    }

    @Test
    void aProjectFeedDocumentLikeDoc9IsNeverGatedAndAnOfficialLinkKeepsARegulatorDocumentCrypto() throws Exception {
        String title = "v4.5.0-alpha.3: Bump version to 4.5.0-alpha.3 (#16402)";
        String text = "Co-authored-by: github-actions[bot] <41898282+github-actions[bot]@users.noreply.github.com>";
        // OFFICIAL source: not in scope, whatever the text says.
        Result official = run("OFFICIAL", title, text, List.of(new Candidate(1, "SOL", "Solana", true, null)), answer("v4.5.0-alpha.3: Bump version to 4.5.0-alpha.3 (#16402)"));
        assertThat(official.rejections().stream().map(Rejection::kind)).doesNotContain("relevance_note", "claim_relevance");
        // Even if such a document were a REGULATOR one, the official-feed link (a LINKED candidate with no span) makes it CRYPTO.
        Result asRegulator = run("REGULATOR", title, text, List.of(new Candidate(1, "SOL", "Solana", true, null)), answer("v4.5.0-alpha.3: Bump version to 4.5.0-alpha.3 (#16402)"));
        assertThat(asRegulator.claims()).hasSize(1);
        assertThat(kinds(asRegulator)).doesNotContain("relevance_note");
        assertThat(DocumentRelevance.assess(title, text, DocumentRelevance.links(List.of(new Candidate(1, "SOL", "Solana", true, null)), title), false).tier())
            .isEqualTo(DocumentRelevance.Tier.CRYPTO);
    }

    // ---------------------------------------------------------------- relevance is not extractability

    @Test
    void aRelevantDocumentWithAlmostNoContentIsNeverNone() throws Exception {
        // Crypto by its title, empty text: relevant, simply nothing more to extract.
        Result noText = run("REGULATOR", "SEC charges eight entities over fake crypto asset trading platforms", "", List.of(),
            answer("SEC charges eight entities over fake crypto asset trading platforms"));
        assertThat(noText.claims()).hasSize(1);
        assertThat(kinds(noText)).doesNotContain("relevance_note");
        Result tiny = run("REGULATOR", "Meeting notice", "Virtual meeting on tokenized securities.", List.of(), answer("Virtual meeting on tokenized securities."));
        assertThat(tiny.claims()).hasSize(1);
        assertThat(kinds(tiny)).containsExactly("relevance_note"); // BORDERLINE, not NONE
        // The tier never reads the text length: an equally short document with no signal is NONE for its lack of signal.
        Result none = run("REGULATOR", "Meeting notice", "Virtual meeting on audit rules.", List.of(), answer("Virtual meeting on audit rules."));
        assertThat(none.claims()).isEmpty();
        assertThat(DocumentRelevance.assess("Meeting notice", null, List.of(), false).tier()).isEqualTo(DocumentRelevance.Tier.NONE);
        assertThat(DocumentRelevance.assess("Meeting on crypto assets", null, List.of(), false).tier()).isEqualTo(DocumentRelevance.Tier.CRYPTO);
    }

    @Test
    void aValidatedConfirmOfAnAmbiguousCoinLiftsARegulatorDocumentToBorderline() throws Exception {
        String text = "The agency asked LINK to be reviewed and said the Chainlink network will be audited this quarter.";
        List<Candidate> cands = List.of(new Candidate(2, "LINK", "Chainlink", false, "LINK"));
        ObjectNode a = JSON.createObjectNode();
        a.putArray("claims").addObject().put("text", "The Chainlink network will be audited this quarter").put("type", "ANNOUNCEMENT").put("category", "REGULATORY")
            .putArray("coins").add("LINK");
        ((ObjectNode) a.get("claims").get(0)).putNull("attributed_to").putNull("time_reference");
        ((ObjectNode) a.get("claims").get(0)).put("evidence", "the Chainlink network will be audited this quarter.").put("model_confidence", "HIGH");
        a.putArray("sentiment");
        a.putArray("ambiguous_coins").addObject().put("coin", "LINK").put("decision", "CONFIRM")
            .put("evidence", "The agency asked LINK to be reviewed");
        Result confirmed = run("REGULATOR", "Agency review", text, cands, JSON.writeValueAsString(a));
        assertThat(confirmed.claims()).hasSize(1);
        assertThat(confirmed.rejections().stream().filter(x -> x.kind().equals("relevance_note")).map(Rejection::reason))
            .containsExactly("document relevance BORDERLINE: validated CONFIRM on an ambiguous coin");
        // Without the CONFIRM the same ambiguous-only document is NONE.
        ((ObjectNode) a).putArray("ambiguous_coins");
        ((ObjectNode) a.get("claims").get(0)).putArray("coins");
        assertThat(run("REGULATOR", "Agency review", text, cands, JSON.writeValueAsString(a)).claims()).isEmpty();
    }

    @Test
    void aLinkedCoinAlwaysLiftsADocumentOutOfNoneSoTheSentimentBranchIsDefensiveOnly() throws Exception {
        // A LINKED candidate is itself a signal (at least BORDERLINE), and sentiment needs a linked or confirmed coin: so a NONE
        // document cannot reach a valid sentiment row. The gate still rejects sentiment if it ever could; this pins the premise.
        for (boolean span : new boolean[]{true, false}) {
            var links = DocumentRelevance.links(List.of(new Candidate(3, "SOL", "Solana", true, span ? "Solana" : null)), "Agency review");
            assertThat(DocumentRelevance.assess("Agency review", "Plain text.", links, false).tier()).isNotEqualTo(DocumentRelevance.Tier.NONE);
        }
    }

    // ---------------------------------------------------------------- the extraction attempt and its retry threshold

    static LlmClient model(String content) {
        LlmClient.ModelInfo info = new LlmClient.ModelInfo("fake:4b", "sha256:abc", "Q4", "test");
        return new LlmClient() {
            @Override
            public ModelInfo model() {
                return info;
            }

            @Override
            public LlmResult complete(LlmRequest request) {
                return new LlmResult(content, info, 10, 10, 0L, 0L, 0L, 0L);
            }
        };
    }

    static ExtractionService.Attempt attempt(String sourceType, String answer) {
        Clock clock = Clock.fixed(Instant.parse("2026-12-02T00:00:00Z"), ZoneOffset.UTC);
        return ExtractionService.attempt(model(answer), JSON, ExtractionService.options(0, 7, 8192), clock,
            new DocumentInput("SEC", sourceType, null, NONE_TITLE, NONE_TEXT), List.of());
    }

    @Test
    void relevanceRejectionsNeverMakeAnAttemptUnusableSoNothingIsRetried() throws Exception {
        ExtractionService.Attempt a = attempt("REGULATOR", answer(EV1, EV2));

        assertThat(a.items).isEqualTo(2);
        assertThat(a.claims).isEmpty();
        assertThat(a.rejected).filteredOn(x -> x.kind().equals("claim_relevance")).hasSize(2)
            .allSatisfy(x -> assertThat(x.reason()).isEqualTo("chunk 0: " + DocumentRelevance.NONE_REASON));
        assertThat(a.rejected.stream().filter(ExtractionService::countsAsRejection)).isEmpty();
        assertThat(a.chunks.get(0).rejected()).isZero();
        assertThat(a.chunks.get(0).outcome()).isEqualTo("OK");
        assertThat(ExtractionService.usable(a)).as("status OK with zero accepted items: kept, not INVALID, not retried").isTrue();
        // The same answer for any other source type is accepted as before.
        assertThat(attempt("NEWS", answer(EV1, EV2)).claims).hasSize(2);
    }

    @Test
    void theOrdinaryRetryThresholdIsUnchangedForANoneDocument() throws Exception {
        // One claim passes validation (and is then rejected by relevance, uncounted); three are fabricated and counted: 3/4 > 50%.
        String bad = "The Commission fined a firm 99 million dollars.";
        ExtractionService.Attempt a = attempt("REGULATOR", answer(EV1, bad, "The agency banned all trading on Friday.", "Chairman resigned yesterday morning."));
        assertThat(a.items).isEqualTo(4);
        assertThat(a.rejected.stream().filter(ExtractionService::countsAsRejection)).hasSize(3);
        assertThat(ExtractionService.usable(a)).as("genuinely bad output is still INVALID and retried, relevance or not").isFalse();
    }

    @Test
    void theNoteAndTheRejectionsAreRecordedInTheRunWithTheirChunk() throws Exception {
        ExtractionService.Attempt a = attempt("REGULATOR", answer(EV1));
        assertThat(a.rejected.stream().map(x -> x.kind() + ":" + x.reason()).toList())
            .contains("relevance_note:chunk 0: document relevance NONE: no crypto signal",
                "claim_relevance:chunk 0: document has no crypto-relevance signal");
    }
}
