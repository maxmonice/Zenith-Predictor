package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zenith.research.UrlCanonicalizer;
import com.zenith.research.extraction.ExtractionPrompt.DocumentInput;
import com.zenith.research.extraction.ExtractionValidator.Candidate;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * What the M3.3b benchmark compares model output against: the committed synthetic set (text included) or the local,
 * human-reviewed gold set (document ids and character offsets only; the text is read from the database, read-only).
 */
final class BenchmarkGold {

    static final ObjectMapper JSON = new ObjectMapper();

    /** A passage of the title or the text, in Java String (UTF-16) offsets. */
    record Span(String field, int start, int end) {
        int length() {
            return end - start;
        }
    }

    /** One expected claim; any listed type/category is correct; coins: required ⊆ predicted ⊆ required ∪ optional. */
    record ExpClaim(String id, Span span, Set<String> types, Set<String> categories, Set<String> coins, Set<String> coinsOptional,
                    boolean core) {}

    /** Expected sentiment for one coin; an optional row is neither required nor penalised. */
    record ExpSentiment(String coin, boolean optional, Set<String> tone, Set<String> market, Set<String> implication) {}

    record ExpDecision(String coin, String decision) {}

    /**
     * One benchmark document. {@code exhaustive}: every claim worth extracting is labelled, so an unmatched prediction is a
     * false positive; otherwise it is "unlabelled" and left out of precision. {@code relevance}: CRYPTO, BORDERLINE or NONE
     * (docs/M3.3B_BENCHMARK.md); it selects the per-segment metrics and never changes how a claim is matched.
     */
    record Case(String id, DocumentInput input, List<Candidate> candidates, boolean exhaustive, List<ExpClaim> claims,
                List<ExpSentiment> sentiment, List<ExpDecision> ambiguous, String relevance) {

        /** crypto_exhaustive, crypto_non_exhaustive, borderline or none. */
        String segment() {
            return switch (relevance) {
                case "NONE" -> "none";
                case "BORDERLINE" -> "borderline";
                default -> exhaustive ? "crypto_exhaustive" : "crypto_non_exhaustive";
            };
        }
    }

    record Dataset(String name, String version, String sha256, List<Case> cases, List<String> skipped) {}

    private BenchmarkGold() {}

    // ------------------------------------------------------------------ synthetic

    static Dataset synthetic() {
        byte[] bytes;
        try (InputStream in = BenchmarkGold.class.getResourceAsStream("/eval/synthetic-v2.json")) {
            bytes = Objects.requireNonNull(in).readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        List<Case> cases = new ArrayList<>();
        for (SyntheticDataset.Doc d : SyntheticDataset.load()) {
            ExtractionValidator v = new ExtractionValidator(d.title(), d.text(), d.candidates());
            Set<String> linked = new TreeSet<>();
            d.candidates().stream().filter(Candidate::linked).forEach(c -> linked.add(c.symbol()));
            List<ExpClaim> claims = new ArrayList<>();
            int n = 0;
            for (JsonNode c : d.expected().path("claims")) {
                var ev = Objects.requireNonNull(v.locate(c.get("evidence").asText()), d.id() + ": evidence not in text");
                Set<String> coins = new TreeSet<>();
                if (c.has("coins")) c.get("coins").forEach(x -> coins.add(x.asText()));
                else coins.addAll(linked);
                claims.add(new ExpClaim(d.id() + "-c" + ++n, new Span(ev.field(), ev.start(), ev.end()), Set.of(c.get("type").asText()),
                    Set.of(c.get("category").asText()), coins, Set.of(), true));
            }
            List<ExpSentiment> sentiment = new ArrayList<>();
            for (JsonNode s : d.expected().path("sentiment")) {
                sentiment.add(new ExpSentiment(s.get("coin").asText(), false, Set.of(s.get("article_tone").asText()),
                    Set.of(s.get("market_sentiment_reported").asText()), Set.of(s.get("implication").asText())));
            }
            List<ExpDecision> ambiguous = new ArrayList<>();
            for (JsonNode a : d.expected().path("ambiguous")) ambiguous.add(new ExpDecision(a.get("coin").asText(), a.get("decision").asText()));
            cases.add(new Case(d.id(), new DocumentInput("Synthetic", "NEWS", null, d.title(), d.text()), d.candidates(), true, claims,
                sentiment, ambiguous, "CRYPTO"));
        }
        return new Dataset("synthetic", "synthetic-v2", UrlCanonicalizer.sha256(new String(bytes, java.nio.charset.StandardCharsets.UTF_8)),
            cases, List.of());
    }

    /**
     * The cases of one part of a split file ({"dev": [ids], "test": [ids]}); the dataset name records the part so runs on
     * different parts are never confused.
     */
    static Dataset subset(Dataset ds, Path splitFile, String part) throws IOException {
        JsonNode split = JSON.readTree(splitFile.toFile());
        if (!split.has(part)) throw new IllegalArgumentException("split " + splitFile + " has no part " + part);
        Set<String> ids = new HashSet<>();
        split.get(part).forEach(x -> ids.add(x.asText()));
        List<Case> cases = ds.cases().stream().filter(c -> ids.contains(c.id())).toList();
        if (cases.size() != ids.size()) throw new IllegalStateException("split " + part + " names " + ids.size() + " documents, "
            + cases.size() + " are in the dataset");
        return new Dataset(ds.name() + "-" + part, ds.version(), ds.sha256(), cases, ds.skipped());
    }

    // ------------------------------------------------------------------ gold

    /**
     * A connection whose transactions are read-only by default (session setting plus JDBC read-only), so an accidental
     * write from the benchmark fails. Not a security boundary: SQL that explicitly asks for a read-write transaction
     * could still write, and the harness issues none.
     */
    static Connection readOnlyConnection(String url, String user, String password) throws SQLException {
        Connection c = DriverManager.getConnection(url, user, password);
        try (Statement s = c.createStatement()) {
            s.execute("set session characteristics as transaction read only");
        }
        c.setReadOnly(true);
        return c;
    }

    /**
     * The approved gold set, its documents read through {@code research_document} (quarantined sources are invisible).
     * Refuses a set that is not approved, and any accepted document that still has an UNCERTAIN item.
     */
    static Dataset gold(Path file, Connection db) throws IOException, SQLException {
        String raw = Files.readString(file);
        JsonNode root = JSON.readTree(raw);
        if (!"APPROVED".equals(root.path("status").asText())) {
            throw new IllegalStateException("gold set " + file + " has status " + root.path("status").asText()
                + "; it must be reviewed and set to APPROVED before a gold benchmark runs");
        }
        List<Case> cases = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (JsonNode d : root.path("documents")) {
            long id = d.get("id").asLong();
            if (!"ACCEPTED".equals(d.path("review").asText())) {
                skipped.add(id + ": document review is " + d.path("review").asText());
                continue;
            }
            Optional<DocumentInput> input = input(db, id);
            if (input.isEmpty()) {
                skipped.add(id + ": not readable (missing, or its source is quarantined)");
                continue;
            }
            if (!input.get().sha256().equals(d.path("inputSha256").asText())) {
                skipped.add(id + ": the document changed since it was annotated (input hash differs)");
                continue;
            }
            List<ExpClaim> claims = new ArrayList<>();
            for (JsonNode c : d.path("claims")) {
                if (!included(c, id)) continue;
                JsonNode e = c.get("evidence");
                claims.add(new ExpClaim(c.get("id").asText(), new Span(e.get("field").asText(), e.get("start").asInt(), e.get("end").asInt()),
                    set(c.get("types")), set(c.get("categories")), set(c.get("coins")), set(c.path("coinsOptional")),
                    "CORE".equals(c.get("priority").asText())));
            }
            List<ExpSentiment> sentiment = new ArrayList<>();
            for (JsonNode s : d.path("sentiment")) {
                if (!included(s, id)) continue;
                sentiment.add(new ExpSentiment(s.get("coin").asText(), s.path("optional").asBoolean(false), set(s.get("tone")),
                    set(s.get("market")), set(s.get("implication"))));
            }
            List<ExpDecision> ambiguous = new ArrayList<>();
            for (JsonNode a : d.path("ambiguous")) if (included(a, id)) ambiguous.add(new ExpDecision(a.get("coin").asText(), a.get("decision").asText()));
            cases.add(new Case(String.valueOf(id), input.get(), candidates(db, id), d.path("exhaustive").asBoolean(), claims, sentiment, ambiguous,
                d.path("relevance").asText("CRYPTO")));
        }
        return new Dataset("gold", root.path("version").asText(), UrlCanonicalizer.sha256(raw), cases, skipped);
    }

    /** In an accepted document every item must be resolved: ACCEPTED or EDITED items count, REJECTED ones are ignored. */
    private static boolean included(JsonNode item, long doc) {
        String review = item.path("review").asText("PROPOSED");
        if (!GoldReviewTool.RESOLVED.contains(review)) {
            throw new IllegalStateException("document " + doc + " is accepted but item " + item.path("id").asText() + " is still " + review);
        }
        return !review.equals("REJECTED");
    }

    private static Set<String> set(JsonNode array) {
        Set<String> out = new TreeSet<>();
        if (array != null) array.forEach(x -> out.add(x.asText()));
        return out;
    }

    /** As {@link ExtractionStore#input}, over plain JDBC. */
    static Optional<DocumentInput> input(Connection db, long id) throws SQLException {
        try (PreparedStatement p = db.prepareStatement("""
            select s.name, s.type, d.published_at, d.title, d.text from research_document d join source s on s.id = d.source_id
            where d.id = ?""")) {
            p.setLong(1, id);
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                OffsetDateTime at = rs.getObject(3, OffsetDateTime.class);
                return Optional.of(new DocumentInput(rs.getString(1), rs.getString(2), at == null ? null : at.toInstant(), rs.getString(4),
                    rs.getString(5)));
            }
        }
    }

    /** As {@link ExtractionStore#candidates}, over plain JDBC. */
    static List<Candidate> candidates(Connection db, long id) throws SQLException {
        List<Candidate> out = new ArrayList<>();
        try (PreparedStatement p = db.prepareStatement("""
            select c.coin_id, k.symbol, k.name, c.status = 'LINKED', c.evidence_span
            from document_coin c join coin k on k.id = c.coin_id where c.document_id = ? order by k.symbol""")) {
            p.setLong(1, id);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) out.add(new Candidate(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBoolean(4), rs.getString(5)));
            }
        }
        return out;
    }
}
