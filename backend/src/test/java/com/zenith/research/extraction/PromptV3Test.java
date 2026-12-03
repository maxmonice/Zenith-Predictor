package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Prompt v3 (docs/M3.3B_PROMPT_V3_PLAN.md) exists for evaluation only: production keeps v2, v3 is a distinct,
 * reproducible version whose schema forbids blank evidence, and the benchmark records which version it ran.
 */
class PromptV3Test {

    @Test
    void productionStillUsesPromptV2() {
        assertThat(ExtractionPrompt.CURRENT).isSameAs(ExtractionPrompt.V2);
        assertThat(ExtractionPrompt.VERSION).isEqualTo("extraction-v2");
        assertThat(ExtractionPrompt.SCHEMA_VERSION).isEqualTo("2");
        assertThat(ExtractionPrompt.SHA256).isEqualTo(ExtractionPrompt.V2.sha256());
    }

    @Test
    void v3IsADistinctLfOnlyVersionFoundByName() {
        var v3 = ExtractionPrompt.spec("v3");
        assertThat(v3).isSameAs(ExtractionPrompt.V3);
        assertThat(ExtractionPrompt.spec("extraction-v2")).isSameAs(ExtractionPrompt.V2);
        assertThat(v3.version()).isEqualTo("extraction-v3");
        assertThat(v3.schemaVersion()).isEqualTo("3");
        assertThat(v3.sha256()).isNotEqualTo(ExtractionPrompt.V2.sha256()).hasSize(64);
        assertThat(v3.system()).doesNotContain("\r").contains("Evidence is never empty")
            .contains("a reported vulnerability or a security fix is RISK or DEVELOPMENT")
            .contains("Skip a coin only when it appears solely as a network");
        assertThatThrownBy(() -> ExtractionPrompt.spec("v9")).hasMessageContaining("unknown prompt version");
    }

    @Test
    void v3bIsV3PlusOneExampleWithTheSameSchema() {
        var v3b = ExtractionPrompt.spec("v3b");
        assertThat(v3b).isSameAs(ExtractionPrompt.V3B);
        assertThat(v3b.schema()).isEqualTo(ExtractionPrompt.V3.schema());
        assertThat(v3b.schemaVersion()).isEqualTo("3");
        assertThat(v3b.system()).startsWith(ExtractionPrompt.V3.system()).doesNotContain("\r");
        String added = v3b.system().substring(ExtractionPrompt.V3.system().length());
        assertThat(added).startsWith("\nEXAMPLE (invented;").contains("NOR gets no sentiment row");
        assertThat(added.split("\nEXAMPLE", -1)).hasSize(2); // exactly one example
        assertThat(v3b.sha256()).isNotEqualTo(ExtractionPrompt.V3.sha256());
        assertThat(ExtractionPrompt.CURRENT).isSameAs(ExtractionPrompt.V2);
    }

    @Test
    void schemaV3RequiresNonBlankEvidenceAndOtherwiseMatchesV2() throws Exception {
        ObjectMapper json = new ObjectMapper();
        JsonNode v3 = json.readTree(ExtractionPrompt.V3.schema()), v2 = json.readTree(ExtractionPrompt.V2.schema());
        for (String path : List.of("/properties/claims/items/properties/evidence", "/properties/sentiment/items/properties/tone_evidence",
            "/properties/sentiment/items/properties/implication_evidence", "/properties/ambiguous_coins/items/properties/evidence")) {
            assertThat(v3.at(path + "/minLength").asInt()).as(path).isEqualTo(ExtractionValidator.MIN_EVIDENCE_CHARS);
            ((com.fasterxml.jackson.databind.node.ObjectNode) v3.at(path)).remove("minLength");
        }
        assertThat(v3.at("/properties/sentiment/items/properties/market_evidence/minLength").isMissingNode()).isTrue(); // may be null
        assertThat(v3).isEqualTo(v2); // nothing else changed
    }

    @Test
    void theBenchmarkRecordsThePromptVersionItRan(@TempDir Path tmp) throws Exception {
        var ds = BenchmarkGold.synthetic();
        ds = new BenchmarkGold.Dataset(ds.name(), ds.version(), ds.sha256(), ds.cases().subList(0, 2), ds.skipped());
        var seen = new java.util.ArrayList<String>();
        var scripted = new ExtractionBenchmarkTest.Scripted(ExtractionBenchmarkTest::perfect);
        var model = new com.zenith.llm.LlmClient() {
            public ModelInfo model() { return scripted.model(); }
            public LlmResult complete(LlmRequest request) {
                seen.add(request.system());
                return scripted.complete(request);
            }
        };
        Path run = ExtractionBenchmark.run(ds, model, 1, ExtractionBenchmarkTest.CLOCK, tmp, "x", ExtractionPrompt.V3);
        JsonNode m = ExtractionBenchmark.JSON.readTree(run.resolve("manifest.json").toFile());
        assertThat(m.get("promptVersion").asText()).isEqualTo("extraction-v3");
        assertThat(m.get("promptSha256").asText()).isEqualTo(ExtractionPrompt.V3.sha256());
        assertThat(m.get("schemaVersion").asText()).isEqualTo("3");
        assertThat(seen).isNotEmpty().allMatch(s -> s.equals(ExtractionPrompt.V3.system()));
    }

    @Test
    void aSplitSelectsExactlyItsPartAndRefusesUnknownIds(@TempDir Path tmp) throws Exception {
        var ds = BenchmarkGold.synthetic();
        Path split = tmp.resolve("split.json");
        Files.writeString(split, "{\"dev\":[\"syn-01\",\"syn-02\"],\"test\":[\"syn-03\"],\"bad\":[\"nope\"]}");
        var dev = BenchmarkGold.subset(ds, split, "dev");
        assertThat(dev.name()).isEqualTo("synthetic-dev");
        assertThat(dev.cases()).extracting(BenchmarkGold.Case::id).containsExactly("syn-01", "syn-02");
        assertThatThrownBy(() -> BenchmarkGold.subset(ds, split, "bad")).hasMessageContaining("1 documents, 0 are in the dataset");
        assertThatThrownBy(() -> BenchmarkGold.subset(ds, split, "other")).hasMessageContaining("no part other");
    }
}
