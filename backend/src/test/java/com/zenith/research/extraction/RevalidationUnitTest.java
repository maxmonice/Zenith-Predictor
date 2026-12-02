package com.zenith.research.extraction;

import com.zenith.research.extraction.ExtractionStore.RunRecord;
import com.zenith.research.extraction.ExtractionStore.StoredClaim;
import com.zenith.research.extraction.ExtractionValidator.Claim;
import com.zenith.research.extraction.ExtractionValidator.Evidence;
import com.zenith.research.extraction.ExtractionValidator.Strength;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Pure pieces of re-validation: the fingerprint, the claim identity both sides of a diff must agree on, run provenance defaults. */
class RevalidationUnitTest {

    @Test
    void theFingerprintNamesTheValidatorTheEvidenceRulesAndTheRelevanceRules() {
        assertThat(ExtractionValidator.fingerprint()).isEqualTo(ExtractionValidator.VERSION + "+" + ExtractionValidator.EVIDENCE_RULES + "+"
            + ExtractionValidator.RELEVANCE_RULES).matches("\\d+\\+[a-z0-9-]+\\+[a-z0-9-]+");
    }

    @Test
    void aStoredClaimAndAValidatorClaimOfTheSamePassageHaveTheSameKey() {
        // The diff matches a run's stored claims to freshly validated ones by this key: the two forms must never disagree.
        String text = "Alpha shipped version two.";
        Claim fresh = new Claim(text, "FACT", "DEVELOPMENT", null, null, new Evidence("TEXT", 12, 38, text, 0, false), Strength.SUPPORTED, "HIGH", Set.of());
        StoredClaim stored = new StoredClaim(text, "FACT", "TEXT", 12, 38);
        assertThat(stored.key()).isEqualTo(fresh.key());
        // Wording differences the validator already treats as the same claim (case, trailing punctuation, spacing) keep the key equal.
        assertThat(new StoredClaim("alpha  shipped version two", "FACT", "TEXT", 12, 38).key()).isEqualTo(fresh.key());
        assertThat(new StoredClaim(text, "FORECAST", "TEXT", 12, 38).key()).isNotEqualTo(fresh.key());
        assertThat(new StoredClaim(text, "FACT", "TEXT", 13, 38).key()).isNotEqualTo(fresh.key());
    }

    @Test
    void aRunBuiltTheOrdinaryWayIsAModelRunUnderTheCurrentPromptAndSchema() {
        RunRecord r = new RunRecord(1, 1, "OK", "m", "d", "q", "r", Map.of(), "in", 1, List.of(), null, null, null, null, null, null, List.of(), List.of(),
            List.of(), null, Instant.EPOCH, Instant.EPOCH, List.of(), List.of());
        assertThat(r.origin()).isEqualTo("MODEL");
        assertThat(r.derivedFromRunId()).isNull();
        assertThat(r.promptVersion()).isEqualTo(ExtractionPrompt.VERSION);
        assertThat(r.promptSha256()).isEqualTo(ExtractionPrompt.SHA256);
        assertThat(r.schemaVersion()).isEqualTo(ExtractionPrompt.SCHEMA_VERSION);
    }

    @Test
    void aProviderThatReportsNoTokenCountsDoesNotBreakAnAttempt() throws Exception {
        // LlmResult documents token counts and timings as optional. An attempt over answers without them (as a revalidation is) must work.
        var info = new com.zenith.llm.LlmClient.ModelInfo("m", "d", "q", "r");
        var llm = new com.zenith.llm.LlmClient() {
            @Override
            public ModelInfo model() {
                return info;
            }

            @Override
            public LlmResult complete(LlmRequest request) {
                return new LlmResult("{\"claims\":[],\"sentiment\":[],\"ambiguous_coins\":[]}", info, null, null, null, null, null, null);
            }
        };
        var a = ExtractionService.attempt(llm, new com.fasterxml.jackson.databind.ObjectMapper(), ExtractionService.options(0, 7, 8192),
            java.time.Clock.systemUTC(), new ExtractionPrompt.DocumentInput("s", "NEWS", null, "A title long enough", "Some text."), List.of());
        assertThat(a.error).isNull();
        assertThat(a.promptTokens).isNull();
        assertThat(a.totalMs).isNull();
        assertThat(ExtractionService.usable(a)).isTrue();
    }
}
