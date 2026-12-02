package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zenith.research.ResearchAnalysis;
import com.zenith.research.extraction.BenchmarkGold.Case;
import com.zenith.research.extraction.BenchmarkGold.Dataset;
import com.zenith.research.extraction.ExtractionValidator.Candidate;
import com.zenith.research.extraction.ExtractionValidator.Rejection;
import com.zenith.research.extraction.ExtractionValidator.Result;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.*;

import static com.zenith.research.extraction.ExtractionBenchmark.JSON;

/**
 * Probe of the scoped S3 gate on every document in the database (read-only connection, no model): each document gets a
 * synthetic one-claim answer whose evidence is its own title, and the PRODUCTION validator (with the document's source type
 * and its real candidate rows, as {@code ExtractionStore} would pass them) says whether that claim is accepted, kept with a
 * BORDERLINE label, or rejected for lack of crypto relevance. For comparison the same probe is run without a source type
 * (no gate): non-REGULATOR documents must come out identical. Also reports which documents are eligible today, using the
 * unchanged {@code ExtractionStore.ELIGIBLE} condition.
 *
 * <pre>./gradlew benchmark --args="relevance-scope [--out dir] [--gold file]"</pre>
 */
final class ScopedRelevanceCheck {

    private ScopedRelevanceCheck() {}

    static int main(Map<String, String> a) throws Exception {
        Path out = Files.createDirectories(Path.of(a.getOrDefault("out", "local-eval/s3-scoped")));
        Path goldFile = Path.of(a.getOrDefault("gold", "local-eval/gold/gold-v1.json"));
        ArrayNode docs = JSON.createArrayNode();
        try (Connection db = ExtractionBenchmark.connect()) {
            Dataset gold = BenchmarkGold.gold(goldFile, db);
            Map<String, String> goldRelevance = new HashMap<>();
            for (Case c : gold.cases()) goldRelevance.put(c.id(), c.relevance());
            Set<Long> eligible = new HashSet<>();
            String sql = "select d.id from research_document d join source s on s.id = d.source_id where "
                + ExtractionStore.ELIGIBLE.replace(":av", String.valueOf(ResearchAnalysis.VERSION));
            try (PreparedStatement p = db.prepareStatement(sql); ResultSet rs = p.executeQuery()) {
                while (rs.next()) eligible.add(rs.getLong(1));
            }
            try (PreparedStatement p = db.prepareStatement("select d.id, s.type, s.name, d.title, d.text from research_document d "
                + "join source s on s.id = d.source_id order by d.id"); ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    long id = rs.getLong(1);
                    String type = rs.getString(2), title = rs.getString(4), text = rs.getString(5);
                    List<Candidate> candidates = BenchmarkGold.candidates(db, id);
                    String ev = title.strip();
                    ObjectNode answer = JSON.createObjectNode();
                    ObjectNode claim = answer.putArray("claims").addObject();
                    claim.put("text", ev.replaceAll("[.!?]+$", "")).put("type", "ANNOUNCEMENT").put("category", "OTHER").putArray("coins");
                    claim.putNull("attributed_to").putNull("time_reference");
                    claim.put("evidence", ev).put("model_confidence", "HIGH");
                    answer.putArray("sentiment");
                    answer.putArray("ambiguous_coins");
                    JsonNode probe = answer;
                    Result gated = new ExtractionValidator(title, text, candidates, type).validate(probe);
                    Result ungated = new ExtractionValidator(title, text, candidates).validate(probe);

                    ObjectNode o = docs.addObject();
                    o.put("doc", id).put("sourceType", type).put("source", rs.getString(3)).put("title", title)
                        .put("textChars", text == null ? 0 : text.length()).put("candidateRows", candidates.size())
                        .put("eligibleToday", eligible.contains(id)).put("gold", goldRelevance.getOrDefault(String.valueOf(id), "(not in gold)"))
                        .put("gateApplies", DocumentRelevance.appliesTo(type));
                    String note = gated.rejections().stream().filter(r -> r.kind().equals(ExtractionValidator.KIND_RELEVANCE_NOTE)).map(Rejection::reason)
                        .findFirst().orElse(null);
                    o.put("tierNote", note);
                    o.put("probeClaimAccepted", !gated.claims().isEmpty());
                    o.put("probeRejectedForRelevance", gated.rejections().stream().anyMatch(r -> r.kind().equals(ExtractionValidator.KIND_CLAIM_RELEVANCE)));
                    o.put("probeCountedRejections", gated.rejections().stream().filter(ExtractionService::countsAsRejection).count());
                    o.put("identicalToUngated", gated.claims().equals(ungated.claims()) && gated.rejections().equals(ungated.rejections()));
                }
            }
        }
        JSON.writeValue(out.resolve("documents.json").toFile(), docs);
        System.out.println("Scoped relevance probe written to " + out.toAbsolutePath() + " (" + docs.size() + " documents)");
        return 0;
    }
}
