package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zenith.research.extraction.ExtractionValidator.Candidate;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** The committed synthetic evaluation set (src/test/resources/eval/synthetic-v2.json). Invented text only. */
public final class SyntheticDataset {

    static final ObjectMapper JSON = new ObjectMapper();

    public record Doc(String id, List<String> tags, String title, String text, List<Candidate> candidates, JsonNode expected) {

        /** The answer a perfect model would give: the expected labels, each claim restating its evidence verbatim. */
        public ObjectNode perfectAnswer() {
            ObjectNode out = JSON.createObjectNode();
            ArrayNode claims = out.putArray("claims");
            for (JsonNode c : expected.path("claims")) {
                ObjectNode n = claims.addObject();
                n.put("text", c.get("evidence").asText());
                n.put("type", c.get("type").asText());
                n.put("category", c.get("category").asText());
                ArrayNode coins = n.putArray("coins");
                if (c.has("coins")) c.get("coins").forEach(coins::add);
                else candidates.stream().filter(Candidate::linked).forEach(k -> coins.add(k.symbol()));
                n.put("attributed_to", c.path("attributed_to").isMissingNode() ? null : c.get("attributed_to").asText());
                n.put("time_reference", c.path("time_reference").isMissingNode() ? null : c.get("time_reference").asText());
                n.put("evidence", c.get("evidence").asText());
                n.put("model_confidence", "HIGH");
            }
            out.set("sentiment", expected.path("sentiment").deepCopy());
            out.set("ambiguous_coins", expected.path("ambiguous").deepCopy());
            return out;
        }
    }

    public static List<Doc> load() {
        try (InputStream in = SyntheticDataset.class.getResourceAsStream("/eval/synthetic-v2.json")) {
            JsonNode root = JSON.readTree(in);
            List<Doc> docs = new ArrayList<>();
            long nextCoinId = 1;
            for (JsonNode d : root.get("documents")) {
                List<Candidate> candidates = new ArrayList<>();
                for (JsonNode c : d.get("coins")) {
                    candidates.add(new Candidate(nextCoinId++, c.get("symbol").asText(), c.get("name").asText(), c.get("linked").asBoolean(),
                        c.path("ambiguousSpan").isMissingNode() ? null : c.get("ambiguousSpan").asText()));
                }
                List<String> tags = new ArrayList<>();
                d.get("tags").forEach(t -> tags.add(t.asText()));
                docs.add(new Doc(d.get("id").asText(), tags, d.get("title").asText(), text(d), candidates, d.get("expected")));
            }
            return docs;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String text(JsonNode d) {
        if (!d.has("long")) return d.get("text").asText();
        JsonNode l = d.get("long");
        return l.get("head").asText() + l.get("filler").asText().repeat(l.get("repeat").asInt()) + l.get("tail").asText();
    }
}
