package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zenith.research.extraction.DocumentRelevance.Result;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.*;

import static com.zenith.research.extraction.ExtractionBenchmark.JSON;

/**
 * Read-only export for human review: every REGULATOR document that the shipped relevance rule tiers NONE and that is not in
 * the gold set, with its full stored text, publisher, dates and the exact signals r1 considered. Changes nothing.
 *
 * <pre>./gradlew benchmark --args="relevance-review [--out file]"</pre>
 */
final class ReviewPackageExport {

    private ReviewPackageExport() {}

    static int main(Map<String, String> a) throws Exception {
        Path out = Path.of(a.getOrDefault("out", "local-eval/s3-review/regulator-none-unlabelled.json"));
        Files.createDirectories(out.getParent());
        Set<String> goldIds = new HashSet<>();
        for (var d : JSON.readTree(Path.of("local-eval/gold/gold-v1.json").toFile()).path("documents")) goldIds.add(d.get("id").asText());
        ArrayNode docs = JSON.createArrayNode();
        try (Connection db = ExtractionBenchmark.connect();
             PreparedStatement p = db.prepareStatement("select d.id, s.name, s.type, d.url, d.title, d.text, d.published_at, d.retrieved_at "
                 + "from research_document d join source s on s.id = d.source_id where s.type = 'REGULATOR' order by d.id");
             ResultSet rs = p.executeQuery()) {
            while (rs.next()) {
                long id = rs.getLong(1);
                if (goldIds.contains(String.valueOf(id))) continue;
                String title = rs.getString(5), text = rs.getString(6);
                var candidates = BenchmarkGold.candidates(db, id);
                Result r = DocumentRelevance.assess(title, text, DocumentRelevance.links(candidates, title), false);
                if (r.tier() != DocumentRelevance.Tier.NONE) continue;
                ObjectNode o = docs.addObject();
                o.put("doc", id).put("publisher", rs.getString(2)).put("sourceType", rs.getString(3)).put("url", rs.getString(4)).put("title", title)
                    .put("text", text).put("publishedAt", String.valueOf(rs.getObject(7))).put("retrievedAt", String.valueOf(rs.getObject(8)))
                    .put("textChars", text == null ? 0 : text.length()).put("candidateRows", candidates.size());
                o.put("tier", r.tier().name()).put("strongOccurrences", r.strongOccurrences());
                o.set("reasons", JSON.valueToTree(r.reasons()));
                o.set("strongTermsFound", JSON.valueToTree(r.strongTerms()));
                o.set("weakTermsFound", JSON.valueToTree(r.weakTerms()));
                o.put("linkedCoinRows", candidates.stream().filter(ExtractionValidator.Candidate::linked).count());
            }
        }
        JSON.writeValue(out.toFile(), docs);
        System.out.println("Review export written to " + out.toAbsolutePath() + " (" + docs.size() + " documents)");
        return 0;
    }
}
