package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import com.zenith.research.extraction.ExtractionPrompt.DocumentInput;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

/**
 * Renders the gold set for human review (local-eval/gold/review.md, git-ignored): each document's text from the database
 * with every label and the exact passage its offsets point at, and checks that the offsets and input hashes still fit.
 */
final class BenchmarkReview {

    private BenchmarkReview() {}

    /** Writes the review file and returns a status summary (counts by review state, problems found). */
    static String write(Path goldFile, Connection db, Path out) throws IOException, SQLException {
        JsonNode root = BenchmarkGold.JSON.readTree(goldFile.toFile());
        Map<String, Integer> states = new TreeMap<>();
        List<String> problems = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        sb.append("# Gold set review: ").append(root.path("version").asText()).append(" (status ").append(root.path("status").asText())
            .append(")\n\n").append(INSTRUCTIONS);
        int n = 0;
        for (JsonNode d : root.path("documents")) {
            long id = d.get("id").asLong();
            Optional<DocumentInput> in = BenchmarkGold.input(db, id);
            sb.append("\n---\n\n## ").append(++n).append(". Document ").append(id);
            if (in.isEmpty()) {
                problems.add(id + ": not readable (missing or quarantined)");
                sb.append(" (NOT READABLE)\n");
                continue;
            }
            DocumentInput doc = in.get();
            if (!doc.sha256().equals(d.path("inputSha256").asText())) problems.add(id + ": input hash differs from the annotated version");
            count(states, "document " + d.path("review").asText());
            sb.append(" | ").append(doc.source()).append(" (").append(doc.sourceType()).append(") | ").append(doc.publishedAt()).append("\n\n");
            sb.append("- Selected for: ").append(d.path("selection").asText()).append('\n');
            sb.append("- Exhaustive (every claim worth extracting is labelled): ").append(d.path("exhaustive").asBoolean() ? "yes" : "no")
                .append("\n- Document review: **").append(d.path("review").asText()).append("**")
                .append(d.hasNonNull("reviewNotes") ? " (" + d.get("reviewNotes").asText() + ")" : "").append("\n");
            var candidates = BenchmarkGold.candidates(db, id);
            sb.append("- Candidate coins: ").append(candidates.isEmpty() ? "none" : candidates.stream()
                .map(c -> c.symbol() + (c.linked() ? "" : " (AMBIGUOUS: \"" + c.ambiguousSpan() + "\")")).reduce((a, b) -> a + ", " + b).orElse(""))
                .append("\n\n**Title:** ").append(doc.title()).append("\n\n<details><summary>Full text (")
                .append(doc.text() == null ? 0 : doc.text().length()).append(" characters)</summary>\n\n").append(doc.text()).append("\n\n</details>\n");

            sb.append("\n### Claims\n\n| # | Priority | Review | Evidence (from offsets) | Claim | Type | Category | Coins | Note |\n|---|---|---|---|---|---|---|---|---|\n");
            for (JsonNode c : d.path("claims")) {
                count(states, "claim " + c.path("review").asText());
                String ev = passage(doc, c.get("evidence"), id + " " + c.get("id").asText(), problems);
                sb.append("| ").append(c.get("id").asText()).append(" | ").append(c.get("priority").asText()).append(" | ")
                    .append(c.path("review").asText()).append(" | ").append(cell(ev)).append(" | ").append(cell(c.path("text").asText()))
                    .append(" | ").append(list(c.get("types"))).append(" | ").append(list(c.get("categories"))).append(" | ")
                    .append(list(c.get("coins"))).append(c.path("coinsOptional").size() > 0 ? " (optional: " + list(c.get("coinsOptional")) + ")" : "")
                    .append(" | ").append(cell(c.path("note").asText(""))).append(" |\n");
            }
            if (d.path("claims").isEmpty()) sb.append("| - | - | - | (no claims expected) | | | | | |\n");

            sb.append("\n### Sentiment\n\n");
            if (d.path("sentiment").isEmpty()) sb.append("None expected (no candidate coin the document is clearly about).\n");
            for (JsonNode s : d.path("sentiment")) {
                count(states, "sentiment " + s.path("review").asText());
                sb.append("- **").append(s.get("coin").asText()).append("**").append(s.path("optional").asBoolean() ? " (optional)" : "")
                    .append(", review ").append(s.path("review").asText()).append(s.hasNonNull("note") ? ". " + s.get("note").asText() : "").append('\n');
                for (String[] dim : new String[][]{{"tone", "toneEvidence"}, {"market", "marketEvidence"}, {"implication", "implicationEvidence"}}) {
                    sb.append("  - ").append(dim[0]).append(": ").append(list(s.get(dim[0]))).append(", evidence: ")
                        .append(s.get(dim[1]).isNull() ? "(none)" : "\"" + passage(doc, s.get(dim[1]), id + " " + s.get("coin").asText() + " " + dim[0], problems) + "\"")
                        .append('\n');
                }
            }
            if (d.path("ambiguous").size() > 0) {
                sb.append("\n### Ambiguous coins\n\n");
                for (JsonNode a : d.path("ambiguous")) {
                    count(states, "ambiguous " + a.path("review").asText());
                    sb.append("- ").append(a.get("coin").asText()).append(": **").append(a.get("decision").asText()).append("**, review ")
                        .append(a.path("review").asText()).append(", evidence: \"").append(passage(doc, a.get("evidence"), id + " ambiguous", problems))
                        .append("\"\n");
                }
            }
        }
        Files.createDirectories(out.toAbsolutePath().getParent());
        Files.writeString(out, sb.toString());
        return "Review file: " + out.toAbsolutePath() + "\nDocuments: " + n + "\nBy review state: " + states + "\nProblems: "
            + (problems.isEmpty() ? "none" : String.join("; ", problems));
    }

    static final String INSTRUCTIONS = """
        Local file, generated from the database by `./gradlew benchmark --args="review-gold"`. It contains article text: do not
        commit or share it. The gold file itself (`local-eval/gold/gold-v1.json`) stores only ids, offsets and labels.

        **How to review.** For each document, read the text, then check each label:
        1. Evidence: the quoted passage (cut from the document by the stored offsets) supports the claim, and is one sentence
           or clause.
        2. Claim, type and category: any listed value is accepted as correct, the first is the preferred one. CORE claims
           must be found (they count towards recall); OPTIONAL ones are valid if found but are not required.
        3. Coins: the listed coins are required on the claim; the optional ones may be present or not.
        4. Exhaustive = yes means every claim worth extracting is labelled, so anything else the model extracts counts as a
           false positive. Exhaustive = no means unlabelled extra claims are reported, not penalised.
        5. Sentiment: one row per coin the document is clearly about; any listed value counts as correct. Optional rows are
           neither required nor penalised. Market sentiment is only what the document reports traders/the market feel.
        6. Ambiguous coins: whether the ambiguous ticker in this document refers to that coin.

        **How to record the decision** (in `gold-v1.json`): set an item's `review` to `ACCEPTED`, `EDITED` (after changing
        it) or `REJECTED` (ignored by the benchmark); every `UNCERTAIN` item must become one of these. Setting a document's
        `review` to `ACCEPTED` accepts its remaining `PROPOSED` items. Put comments in `reviewNotes`. When every document is
        reviewed, set the top-level `status` to `APPROVED`; until then the gold benchmark refuses to run. Or send the
        corrections in chat and they will be applied and the offsets recomputed.

        Labels were drafted from the source text only (no model output was used) and are **not final**.
        """;

    private static String passage(DocumentInput doc, JsonNode span, String where, List<String> problems) {
        if (span == null || span.isNull()) return "";
        String src = "TITLE".equals(span.get("field").asText()) ? doc.title() : doc.text();
        int s = span.get("start").asInt(), e = span.get("end").asInt();
        if (src == null || s < 0 || e > src.length() || s >= e) {
            problems.add(where + ": offsets out of range");
            return "(OFFSETS OUT OF RANGE)";
        }
        return src.substring(s, e);
    }

    private static void count(Map<String, Integer> m, String key) {
        m.merge(key, 1, Integer::sum);
    }

    private static String list(JsonNode a) {
        List<String> out = new ArrayList<>();
        if (a != null) a.forEach(x -> out.add(x.asText()));
        return out.isEmpty() ? "none" : String.join(", ", out);
    }

    private static String cell(String s) {
        return s.replace("|", "\\|").replace("\n", " ");
    }
}
