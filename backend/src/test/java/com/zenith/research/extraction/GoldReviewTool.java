package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zenith.research.ResearchAnalysis;
import com.zenith.research.UrlCanonicalizer;
import com.zenith.research.extraction.ExtractionPrompt.DocumentInput;
import com.zenith.research.extraction.ExtractionValidator.Candidate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.*;

/**
 * Human review of the gold set (M3.3b gate 2). The JSON file is canonical; every command reads it, checks it against the
 * database (read-only), changes it, records the change in the item's history and writes it back (previous version kept
 * as {@code .bak}). Evidence is given as an exact quote and its UTF-16 offsets are computed here, never typed by hand.
 *
 * <p>Review states: PROPOSED (drafted, not reviewed), ACCEPTED, EDITED (accepted with a recorded correction), REJECTED
 * (ignored by the benchmark), UNCERTAIN (needs a decision; has a reason). Changing an ACCEPTED, EDITED or REJECTED item
 * requires {@code --reopen}; nothing is overwritten silently. Any change to a document reopens the document, and any
 * change after approval returns the set to DRAFT_AWAITING_REVIEW.
 */
final class GoldReviewTool {

    static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    static final Set<String> RESOLVED = Set.of("ACCEPTED", "EDITED", "REJECTED");
    static final Set<String> TONES = ExtractionValidator.TONES, MARKET = ExtractionValidator.MARKET,
        IMPLICATIONS = ExtractionValidator.IMPLICATIONS, DECISIONS = ExtractionValidator.DECISIONS;
    static final Set<String> FLAGS = Set.of("reopen", "propose");
    static final Set<String> RELEVANCE = Set.of("CRYPTO", "BORDERLINE", "NONE");
    static final java.util.regex.Pattern ALLEGATION = java.util.regex.Pattern.compile("(?i)\\balleg");

    final Path file;
    final Connection db;
    final Clock clock;
    final ObjectNode root;
    private final Map<Long, Optional<DocumentInput>> inputs = new HashMap<>();
    private final Map<Long, List<Candidate>> candidates = new HashMap<>();
    private final Map<Long, Boolean> eligible = new HashMap<>();

    GoldReviewTool(Path file, Connection db, Clock clock) throws IOException {
        this.file = file;
        this.db = db;
        this.clock = clock;
        this.root = (ObjectNode) JSON.readTree(file.toFile());
    }

    // ------------------------------------------------------------------ entry point

    /** Runs one command (or a file of commands with {@code apply}); writes the file only if every change succeeded. */
    String run(List<String> args) throws Exception {
        if (args.isEmpty()) return USAGE;
        String cmd = args.get(0);
        return switch (cmd) {
            case "validate" -> report(validate(), false);
            case "summary" -> summary(validate());
            case "render" -> render(Path.of(opt(args, "out", file.resolveSibling("review.md").toString())));
            case "template" -> template(file.resolveSibling("decisions.txt"));
            case "apply" -> {
                Path batch = Path.of(args.get(1));
                int n = 0;
                for (String line : Files.readAllLines(batch)) {
                    n++;
                    String l = line.strip();
                    if (l.isEmpty() || l.startsWith("#")) continue;
                    try {
                        change(tokenize(l));
                    } catch (RuntimeException e) {
                        throw new IllegalArgumentException(batch.getFileName() + " line " + n + ": " + e.getMessage() + " (nothing was saved)", e);
                    }
                }
                save();
                yield "Applied " + batch + ".\n" + summary(validate());
            }
            default -> {
                String done = change(args);
                save();
                yield done;
            }
        };
    }

    static final String USAGE = """
        gold validate | summary | render [--out file] | template | apply <file>
        gold upgrade                                   add item ids, passage fingerprints and history (idempotent)
        gold accept <item|doc> [--note ..]             doc: only when every item is resolved and the document has no errors
        gold accept-proposed <doc> [--note ..]          accept every PROPOSED item of a document (UNCERTAIN ones stay)
        gold reject <item> --note ..
        gold uncertain <item> --note ..
        gold propose <item> --note ..                  back to PROPOSED (e.g. an UNCERTAIN item recommended as labelled;
                                                       a REJECTED one needs --reopen); never accepts
        gold edit <item> [label options] [--note ..]   claim:     --evidence "quote" [--field TITLE|TEXT] [--occurrence N]
                                                                  --text --types --categories --coins --coins-optional --priority
                                                                  --attributed-to (who makes the claim; "none" clears)
                                                       sentiment: --tone --market --implication --optional true|false
                                                                  --tone-evidence --market-evidence ("none" clears) --implication-evidence
                                                       ambiguous: --decision --evidence
        gold add-claim <doc> --evidence .. --text .. --types .. --categories .. --priority .. [--coins ..] [--coins-optional ..]
        gold set-doc <doc> [--exhaustive true|false] [--relevance CRYPTO|BORDERLINE|NONE] [--note ..]
        gold note <item|doc> --note ..                 add a note to the history without changing anything else
        edit and add-claim take --propose: the correction is recorded but the item stays PROPOSED for review
        gold approve                                   only when every document is ACCEPTED and validation finds no errors
        Lists are comma-separated. Add --reopen to change an ACCEPTED, EDITED or REJECTED item.""";

    /** Applies one changing command to the in-memory file; returns a one-line description. */
    String change(List<String> args) throws SQLException {
        String cmd = args.get(0);
        String target = args.size() > 1 ? args.get(1) : "";
        Map<String, String> o = options(args);
        return switch (cmd) {
            case "upgrade" -> upgrade();
            case "accept" -> target.matches("\\d+") ? acceptDocument(target, o) : setState(target, "ACCEPTED", o, false);
            case "accept-proposed" -> acceptProposed(target, o);
            case "reject" -> setState(target, "REJECTED", o, true);
            case "uncertain" -> setState(target, "UNCERTAIN", o, true);
            case "propose" -> setState(target, "PROPOSED", o, true);
            case "edit" -> edit(target, o);
            case "add-claim" -> addClaim(target, o);
            case "set-doc" -> setDoc(target, o);
            case "note" -> note(target, o);
            case "approve" -> approve();
            default -> throw new IllegalArgumentException("unknown command " + cmd + "\n" + USAGE);
        };
    }

    // ------------------------------------------------------------------ changes

    String upgrade() throws SQLException {
        int changed = 0;
        for (JsonNode d : root.path("documents")) {
            long id = d.get("id").asLong();
            DocumentInput in = input(id).orElse(null);
            int s = 0, a = 0;
            for (JsonNode x : d.path("sentiment")) if (!x.has("id")) { ((ObjectNode) x).put("id", id + "-s" + ++s); changed++; } else s++;
            for (JsonNode x : d.path("ambiguous")) if (!x.has("id")) { ((ObjectNode) x).put("id", id + "-a" + ++a); changed++; } else a++;
            for (ObjectNode item : items(d)) {
                if (!item.has("history")) { item.putArray("history"); changed++; }
                if (!item.has("reviewNote")) item.putNull("reviewNote");
                if (in == null) continue;
                for (String f : SPAN_FIELDS) {
                    JsonNode sp = item.get(f);
                    if (sp != null && sp.isObject() && !sp.has("sha")) {
                        String p = passage(in, sp);
                        if (p != null) { ((ObjectNode) sp).put("sha", fingerprint(p)); changed++; }
                    }
                }
            }
            if (!d.has("history")) ((ObjectNode) d).putArray("history");
        }
        return "upgrade: " + changed + " additions (ids, passage fingerprints, history); no label was changed";
    }

    private String setState(String itemId, String state, Map<String, String> o, boolean needsNote) throws SQLException {
        ObjectNode item = item(itemId);
        String from = item.path("review").asText("PROPOSED");
        String note = o.get("note");
        if (needsNote && (note == null || note.isBlank())) throw new IllegalArgumentException(state + " needs --note with the reason");
        if (from.equals(state)) return itemId + " is already " + state;
        if (state.equals("ACCEPTED") && from.equals("EDITED")) return itemId + " is EDITED (already accepted with its correction)";
        guardReopen(itemId, from, o);
        item.put("review", state);
        if (note != null) item.put("reviewNote", note);
        history(item, switch (state) {
            case "ACCEPTED" -> "ACCEPT";
            case "REJECTED" -> "REJECT";
            case "PROPOSED" -> "PROPOSE";
            default -> "UNCERTAIN";
        }, from, state, null, note);
        touched(doc(itemId));
        return itemId + ": " + from + " -> " + state;
    }

    private String acceptProposed(String docId, Map<String, String> o) {
        ObjectNode d = doc(docId);
        int n = 0;
        for (ObjectNode item : items(d)) {
            if (!"PROPOSED".equals(item.path("review").asText())) continue;
            item.put("review", "ACCEPTED");
            history(item, "ACCEPT", "PROPOSED", "ACCEPTED", null, o.getOrDefault("note", "bulk accept-proposed"));
            n++;
        }
        if (n > 0) touched(d);
        return docId + ": " + n + " PROPOSED items accepted; UNCERTAIN, EDITED and REJECTED items unchanged";
    }

    private String acceptDocument(String docId, Map<String, String> o) throws SQLException {
        ObjectNode d = doc(docId);
        List<String> open = new ArrayList<>();
        for (ObjectNode item : items(d)) if (!RESOLVED.contains(item.path("review").asText())) open.add(item.get("id").asText() + " " + item.path("review").asText());
        if (!open.isEmpty()) throw new IllegalArgumentException("document " + docId + " has unresolved items: " + String.join(", ", open));
        List<String> errors = check(d).stream().filter(Issue::error).map(Issue::text).toList();
        if (!errors.isEmpty()) throw new IllegalArgumentException("document " + docId + " has errors: " + String.join("; ", errors));
        String from = d.path("review").asText();
        d.put("review", "ACCEPTED");
        if (o.containsKey("note")) d.put("reviewNotes", o.get("note"));
        history(d, "ACCEPT_DOCUMENT", from, "ACCEPTED", null, o.get("note"));
        return "document " + docId + ": " + from + " -> ACCEPTED";
    }

    private String edit(String itemId, Map<String, String> o) throws SQLException {
        ObjectNode item = item(itemId);
        ObjectNode d = doc(itemId);
        long docId = d.get("id").asLong();
        DocumentInput in = input(docId).orElseThrow(() -> new IllegalArgumentException("document " + docId + " is not readable"));
        String from = item.path("review").asText("PROPOSED");
        guardReopen(itemId, from, o);
        ObjectNode changes = JSON.createObjectNode();
        String kind = kind(itemId);
        Set<String> allowed = switch (kind) {
            case "c" -> Set.of("evidence", "field", "occurrence", "text", "types", "categories", "coins", "coins-optional", "priority",
                "attributed-to");
            case "s" -> Set.of("tone", "market", "implication", "optional", "tone-evidence", "market-evidence", "implication-evidence", "field", "occurrence");
            default -> Set.of("decision", "evidence", "field", "occurrence");
        };
        for (String k : o.keySet()) {
            if (!allowed.contains(k) && !Set.of("note", "reopen", "propose").contains(k)) throw new IllegalArgumentException("--" + k + " does not apply to " + itemId);
        }
        switch (kind) {
            case "c" -> {
                if (o.containsKey("evidence")) setSpan(item, "evidence", resolve(in, o.get("evidence"), o.get("field"), o.get("occurrence")), changes);
                if (o.containsKey("text")) setText(item, "text", o.get("text"), changes);
                if (o.containsKey("types")) setList(item, "types", list(o.get("types"), ExtractionValidator.TYPES), changes);
                if (o.containsKey("categories")) setList(item, "categories", list(o.get("categories"), ExtractionValidator.CATEGORIES), changes);
                if (o.containsKey("coins")) setList(item, "coins", list(o.get("coins"), null), changes);
                if (o.containsKey("coins-optional")) setList(item, "coinsOptional", list(o.get("coins-optional"), null), changes);
                if (o.containsKey("priority")) setText(item, "priority", oneOf(o.get("priority"), Set.of("CORE", "OPTIONAL")), changes);
                if (o.containsKey("attributed-to")) {
                    String who = o.get("attributed-to").strip();
                    JsonNode old = item.get("attributedTo");
                    String oldText = old == null || old.isNull() ? null : old.asText();
                    String newText = who.isEmpty() || who.equalsIgnoreCase("none") ? null : who;
                    if (!Objects.equals(oldText, newText)) {
                        ObjectNode ch = changes.putObject("attributedTo");
                        ch.put("from", oldText);
                        ch.put("to", newText);
                        if (newText == null) item.putNull("attributedTo"); else item.put("attributedTo", newText);
                    }
                }
            }
            case "s" -> {
                if (o.containsKey("tone")) setList(item, "tone", list(o.get("tone"), TONES), changes);
                if (o.containsKey("market")) setList(item, "market", list(o.get("market"), MARKET), changes);
                if (o.containsKey("implication")) setList(item, "implication", list(o.get("implication"), IMPLICATIONS), changes);
                if (o.containsKey("optional")) setText(item, "optional", oneOf(o.get("optional"), Set.of("true", "false")), changes);
                for (String[] f : new String[][]{{"tone-evidence", "toneEvidence"}, {"market-evidence", "marketEvidence"},
                    {"implication-evidence", "implicationEvidence"}}) {
                    if (!o.containsKey(f[0])) continue;
                    String q = o.get(f[0]);
                    setSpan(item, f[1], q.equalsIgnoreCase("none") ? null : resolve(in, q, o.get("field"), o.get("occurrence")), changes);
                }
            }
            default -> {
                if (o.containsKey("decision")) setText(item, "decision", oneOf(o.get("decision"), DECISIONS), changes);
                if (o.containsKey("evidence")) setSpan(item, "evidence", resolve(in, o.get("evidence"), o.get("field"), o.get("occurrence")), changes);
            }
        }
        if (changes.isEmpty()) throw new IllegalArgumentException("edit " + itemId + ": nothing to change");
        if (item.get("optional") != null && item.get("optional").isTextual()) item.put("optional", item.get("optional").asText().equals("true"));
        // --propose: a correction proposed for review (stays PROPOSED); otherwise the reviewer's accepted correction.
        String to = o.containsKey("propose") ? "PROPOSED" : "EDITED";
        item.put("review", to);
        if (o.containsKey("note") && to.equals("EDITED")) item.put("reviewNote", o.get("note"));
        history(item, to.equals("EDITED") ? "EDIT" : "PROPOSE_CORRECTION", from, to, changes, o.get("note"));
        touched(d);
        return itemId + ": " + from + " -> " + to + " (" + String.join(", ", iterable(changes.fieldNames())) + ")";
    }

    private String addClaim(String docId, Map<String, String> o) throws SQLException {
        ObjectNode d = doc(docId);
        DocumentInput in = input(d.get("id").asLong()).orElseThrow(() -> new IllegalArgumentException("document " + docId + " is not readable"));
        for (String k : List.of("evidence", "text", "types", "categories", "priority")) {
            if (!o.containsKey(k)) throw new IllegalArgumentException("add-claim needs --" + k);
        }
        int n = 0;
        for (JsonNode c : d.path("claims")) n = Math.max(n, Integer.parseInt(c.get("id").asText().replaceAll(".*-c", "")));
        ObjectNode c = ((ArrayNode) d.get("claims")).addObject();
        String id = docId + "-c" + (n + 1);
        c.put("id", id);
        c.set("evidence", resolve(in, o.get("evidence"), o.get("field"), o.get("occurrence")));
        c.put("text", o.get("text"));
        c.set("types", JSON.valueToTree(list(o.get("types"), ExtractionValidator.TYPES)));
        c.set("categories", JSON.valueToTree(list(o.get("categories"), ExtractionValidator.CATEGORIES)));
        c.set("coins", JSON.valueToTree(list(o.getOrDefault("coins", ""), null)));
        c.set("coinsOptional", JSON.valueToTree(list(o.getOrDefault("coins-optional", ""), null)));
        c.put("priority", oneOf(o.get("priority"), Set.of("CORE", "OPTIONAL")));
        String to = o.containsKey("propose") ? "PROPOSED" : "EDITED";
        c.put("review", to);
        c.putNull("note");
        if (to.equals("EDITED")) c.put("reviewNote", o.get("note"));
        else c.putNull("reviewNote");
        c.putArray("history");
        history(c, to.equals("EDITED") ? "ADD" : "PROPOSE_ADD", null, to, null, o.getOrDefault("note", "added by reviewer"));
        touched(d);
        return id + ": added (" + to + ")";
    }

    private String setDoc(String docId, Map<String, String> o) {
        ObjectNode d = doc(docId);
        if (!o.containsKey("exhaustive") && !o.containsKey("relevance")) throw new IllegalArgumentException("set-doc needs --exhaustive or --relevance");
        ObjectNode ch = JSON.createObjectNode();
        if (o.containsKey("exhaustive")) {
            boolean v = Boolean.parseBoolean(oneOf(o.get("exhaustive"), Set.of("true", "false")));
            boolean old = d.path("exhaustive").asBoolean();
            if (v != old) {
                d.put("exhaustive", v);
                ch.putObject("exhaustive").put("from", old).put("to", v);
            }
        }
        if (o.containsKey("relevance")) {
            String v = oneOf(o.get("relevance"), RELEVANCE);
            String old = d.path("relevance").asText("CRYPTO");
            if (!v.equals(old)) {
                d.put("relevance", v);
                ch.putObject("relevance").put("from", old).put("to", v);
            }
        }
        if (ch.isEmpty()) return "document " + docId + ": nothing to change";
        history(d, "SET_DOCUMENT", null, null, ch, o.get("note"));
        touched(d);
        return "document " + docId + ": " + ch;
    }

    private String note(String target, Map<String, String> o) {
        String note = o.get("note");
        if (note == null || note.isBlank()) throw new IllegalArgumentException("note needs --note");
        ObjectNode node = target.matches("\\d+") ? doc(target) : item(target);
        history(node, "NOTE", null, null, null, note);
        return target + ": note added";
    }

    private String approve() throws SQLException {
        Validation v = validate();
        List<String> blockers = new ArrayList<>();
        if (v.errors() > 0) blockers.add(v.errors() + " validation errors");
        if (!v.unresolved().isEmpty()) blockers.add(v.unresolved().size() + " unresolved items");
        long notAccepted = stream(root.path("documents")).filter(d -> !"ACCEPTED".equals(d.path("review").asText())).count();
        if (notAccepted > 0) blockers.add(notAccepted + " documents not ACCEPTED");
        if (!blockers.isEmpty()) throw new IllegalArgumentException("cannot approve: " + String.join(", ", blockers));
        root.put("status", "APPROVED");
        root.put("approvedAt", clock.instant().toString());
        return "gold set APPROVED";
    }

    private void guardReopen(String itemId, String from, Map<String, String> o) {
        if (Set.of("ACCEPTED", "EDITED", "REJECTED").contains(from) && !o.containsKey("reopen")) {
            throw new IllegalArgumentException(itemId + " is " + from + "; add --reopen to change it");
        }
    }

    /** A changed document needs re-acceptance, and a changed set needs re-approval. */
    private void touched(ObjectNode d) {
        if ("ACCEPTED".equals(d.path("review").asText())) {
            d.put("review", "PROPOSED");
            history(d, "REOPEN_DOCUMENT", "ACCEPTED", "PROPOSED", null, "an item changed");
        }
        if ("APPROVED".equals(root.path("status").asText())) {
            root.put("status", "DRAFT_AWAITING_REVIEW");
            root.remove("approvedAt");
        }
    }

    private void history(ObjectNode node, String action, String from, String to, ObjectNode changes, String note) {
        ArrayNode h = node.has("history") ? (ArrayNode) node.get("history") : node.putArray("history");
        ObjectNode e = h.addObject().put("at", clock.instant().toString()).put("action", action);
        if (from != null || to != null) e.put("from", from).put("to", to);
        if (changes != null) e.set("changes", changes);
        if (note != null) e.put("note", note);
    }

    private void setSpan(ObjectNode item, String field, ObjectNode span, ObjectNode changes) {
        JsonNode old = item.get(field);
        if (Objects.equals(old == null || old.isNull() ? null : strip(old), span == null ? null : strip(span))) return;
        ObjectNode c = changes.putObject(field);
        c.set("from", old == null ? null : old.deepCopy());
        c.set("to", span);
        item.set(field, span);
    }

    private static JsonNode strip(JsonNode span) {
        ObjectNode s = (ObjectNode) span.deepCopy();
        s.remove("sha");
        return s;
    }

    private void setList(ObjectNode item, String field, List<String> values, ObjectNode changes) {
        JsonNode v = JSON.valueToTree(values);
        if (v.equals(item.get(field))) return;
        ObjectNode c = changes.putObject(field);
        c.set("from", item.get(field));
        c.set("to", v);
        item.set(field, v);
    }

    private void setText(ObjectNode item, String field, String value, ObjectNode changes) {
        JsonNode old = item.get(field);
        if (old != null && old.asText().equals(value)) return;
        ObjectNode c = changes.putObject(field);
        c.set("from", old);
        c.put("to", value);
        item.put(field, value);
    }

    /** The span of an exact quote; refuses a quote that is absent or appears more than once without --field/--occurrence. */
    ObjectNode resolve(DocumentInput in, String quote, String field, String occurrence) {
        if (quote == null || quote.isBlank()) throw new IllegalArgumentException("empty evidence quote");
        List<String[]> hits = new ArrayList<>(); // {field, start}
        for (String f : List.of("TITLE", "TEXT")) {
            if (field != null && !field.equalsIgnoreCase(f)) continue;
            String src = f.equals("TITLE") ? in.title() : in.text();
            if (src == null) continue;
            for (int i = src.indexOf(quote); i >= 0; i = src.indexOf(quote, i + 1)) hits.add(new String[]{f, String.valueOf(i)});
        }
        if (hits.isEmpty()) throw new IllegalArgumentException("quote not found exactly in the " + (field == null ? "title or text" : field)
            + ": \"" + abbreviate(quote) + "\" (copy it character for character, including curly quotes and apostrophes)");
        int pick = 0;
        if (hits.size() > 1) {
            if (occurrence == null) throw new IllegalArgumentException("quote occurs " + hits.size() + " times; add --occurrence 1.." + hits.size()
                + (field == null ? " or --field" : ""));
            pick = Integer.parseInt(occurrence) - 1;
            if (pick < 0 || pick >= hits.size()) throw new IllegalArgumentException("--occurrence must be 1.." + hits.size());
        }
        int start = Integer.parseInt(hits.get(pick)[1]);
        ObjectNode s = JSON.createObjectNode().put("field", hits.get(pick)[0]).put("start", start).put("end", start + quote.length());
        s.put("sha", fingerprint(quote));
        return s;
    }

    // ------------------------------------------------------------------ validation

    record Issue(long doc, String item, boolean error, String text) {}

    record Validation(List<Issue> issues, List<String> unresolved, Map<String, Integer> states) {
        long errors() {
            return issues.stream().filter(Issue::error).count();
        }
    }

    Validation validate() throws SQLException {
        List<Issue> issues = new ArrayList<>();
        List<String> unresolved = new ArrayList<>();
        Map<String, Integer> states = new TreeMap<>();
        Set<Long> seen = new HashSet<>();
        for (JsonNode d : root.path("documents")) {
            if (!seen.add(d.get("id").asLong())) issues.add(new Issue(d.get("id").asLong(), null, true, "document listed twice"));
            issues.addAll(check((ObjectNode) d));
            for (ObjectNode item : items(d)) {
                String st = item.path("review").asText("PROPOSED");
                states.merge(kindName(item.get("id").asText()) + " " + st, 1, Integer::sum);
                if (!RESOLVED.contains(st)) unresolved.add(item.get("id").asText() + " " + st
                    + (st.equals("UNCERTAIN") ? ": " + firstNonNull(item.path("reviewNote").asText(null), item.path("note").asText(null)) : ""));
            }
            states.merge("document " + d.path("review").asText(), 1, Integer::sum);
        }
        return new Validation(issues, unresolved, states);
    }

    /** Every check for one document. Errors block document acceptance and approval; warnings are for the reviewer. */
    List<Issue> check(ObjectNode d) throws SQLException {
        long id = d.get("id").asLong();
        List<Issue> out = new ArrayList<>();
        Optional<DocumentInput> maybe = input(id);
        if (maybe.isEmpty()) {
            out.add(new Issue(id, null, true, "not readable (missing, or its source is quarantined)"));
            return out;
        }
        DocumentInput in = maybe.get();
        if (!eligible(id)) out.add(new Issue(id, null, true, "no longer eligible for extraction"));
        if (!in.sha256().equals(d.path("inputSha256").asText())) out.add(new Issue(id, null, true, "title/text changed since annotation (hash differs)"));
        if (!d.has("exhaustive") || !d.get("exhaustive").isBoolean()) out.add(new Issue(id, null, true, "exhaustive is not set"));

        List<Candidate> cands = candidates(id);
        Map<String, Candidate> bySymbol = new HashMap<>();
        cands.forEach(c -> bySymbol.put(c.symbol(), c));
        Map<String, String> ambiguousDecision = new HashMap<>();
        for (JsonNode a : d.path("ambiguous")) if (!"REJECTED".equals(a.path("review").asText())) ambiguousDecision.put(a.path("coin").asText(), a.path("decision").asText());
        java.util.function.Predicate<String> usableCoin = s -> bySymbol.containsKey(s)
            && (bySymbol.get(s).linked() || "CONFIRM".equals(ambiguousDecision.get(s)));

        Set<String> claimKeys = new HashSet<>();
        Map<String, List<String>> bySpan = new HashMap<>();
        for (JsonNode c : d.path("claims")) {
            String cid = c.path("id").asText();
            if ("REJECTED".equals(c.path("review").asText())) continue;
            span(out, id, cid, in, c.get("evidence"), "evidence", true);
            labels(out, id, cid, c.get("types"), ExtractionValidator.TYPES, "types");
            labels(out, id, cid, c.get("categories"), ExtractionValidator.CATEGORIES, "categories");
            if (!Set.of("CORE", "OPTIONAL").contains(c.path("priority").asText())) out.add(new Issue(id, cid, true, "priority must be CORE or OPTIONAL"));
            if (c.path("text").asText("").isBlank()) out.add(new Issue(id, cid, true, "claim text is empty"));
            String who = c.hasNonNull("attributedTo") ? c.get("attributedTo").asText() : null;
            if (who != null && !(in.title() + "\n" + in.text()).toLowerCase(Locale.ROOT).contains(who.toLowerCase(Locale.ROOT))) {
                out.add(new Issue(id, cid, true, "attributedTo '" + who + "' does not appear in the document"));
            }
            // Interim allegation convention: an authority's allegation is ANNOUNCEMENT (never FACT) and names the authority.
            if (ALLEGATION.matcher(c.path("text").asText("")).find()) {
                if (strings(c.get("types")).contains("FACT")) out.add(new Issue(id, cid, true, "an allegation must not be typed FACT"));
                if (who == null) out.add(new Issue(id, cid, false, "an allegation should have attributedTo naming the authority"));
            }
            Set<String> req = strings(c.get("coins")), opt = strings(c.get("coinsOptional"));
            for (String s : union(req, opt)) {
                if (!usableCoin.test(s)) out.add(new Issue(id, cid, true, "coin " + s + " is not a linked (or confirmed ambiguous) candidate of this document"));
            }
            Set<String> both = new TreeSet<>(req);
            both.retainAll(opt);
            if (!both.isEmpty()) out.add(new Issue(id, cid, true, "coin listed as both required and optional: " + both));
            for (String s : union(req, opt)) {
                if ("REJECT".equals(ambiguousDecision.get(s))) out.add(new Issue(id, cid, true, "coin " + s + " is used although its ambiguous decision is REJECT"));
            }
            JsonNode ev = c.get("evidence");
            if (ev != null && ev.isObject()) {
                String key = ev.path("field").asText() + ":" + ev.path("start").asInt() + "-" + ev.path("end").asInt();
                String labelKey = key + "|" + strings(c.get("types")) + "|" + strings(c.get("categories"));
                if (!claimKeys.add(labelKey)) out.add(new Issue(id, cid, true, "duplicate of another claim (same passage and labels)"));
                bySpan.computeIfAbsent(key, k -> new ArrayList<>()).add(cid);
            }
        }
        bySpan.values().stream().filter(l -> l.size() > 1).forEach(l -> out.add(new Issue(id, String.join(",", l), false,
            "several claims on the same passage (fine only if they are distinct facts)")));
        long core = stream(d.path("claims")).filter(c -> !"REJECTED".equals(c.path("review").asText()) && "CORE".equals(c.path("priority").asText())).count();
        String relevance = d.path("relevance").asText("CRYPTO");
        if (!RELEVANCE.contains(relevance)) out.add(new Issue(id, null, true, "relevance must be CRYPTO, BORDERLINE or NONE"));
        if (relevance.equals("NONE")) {
            for (ObjectNode item : items(d)) {
                if (!"REJECTED".equals(item.path("review").asText())) out.add(new Issue(id, item.path("id").asText(), true,
                    "document needs no crypto extraction (relevance NONE) but this item is not REJECTED"));
            }
            if (!d.path("exhaustive").asBoolean(false)) out.add(new Issue(id, null, true, "relevance NONE must be exhaustive (expects nothing)"));
        }
        if (relevance.equals("BORDERLINE") && core > 0) out.add(new Issue(id, null, true, "relevance BORDERLINE must have no CORE claim"));
        if (relevance.equals("BORDERLINE")) {
            for (JsonNode s : d.path("sentiment")) {
                if (!"REJECTED".equals(s.path("review").asText()) && !s.path("optional").asBoolean()) {
                    out.add(new Issue(id, s.path("id").asText(), true, "relevance BORDERLINE must have no required sentiment"));
                }
            }
        }
        if (!d.path("exhaustive").asBoolean(true) && core == 0 && relevance.equals("CRYPTO")) out.add(new Issue(id, null, false, "not exhaustive but has no CORE claim: recall cannot be measured"));

        Set<String> sentCoins = new HashSet<>();
        for (JsonNode s : d.path("sentiment")) {
            String sid = s.path("id").asText(s.path("coin").asText());
            if ("REJECTED".equals(s.path("review").asText())) continue;
            String coin = s.path("coin").asText();
            if (!sentCoins.add(coin)) out.add(new Issue(id, sid, true, "second sentiment row for " + coin));
            if (!usableCoin.test(coin)) out.add(new Issue(id, sid, true, "coin " + coin + " is not a linked (or confirmed ambiguous) candidate"));
            boolean optional = s.path("optional").asBoolean(false);
            labels(out, id, sid, s.get("tone"), TONES, "tone");
            labels(out, id, sid, s.get("market"), MARKET, "market");
            labels(out, id, sid, s.get("implication"), IMPLICATIONS, "implication");
            dimension(out, id, sid + " tone", in, s.get("toneEvidence"), optional);
            dimension(out, id, sid + " implication", in, s.get("implicationEvidence"), optional);
            Set<String> market = strings(s.get("market"));
            JsonNode mev = s.get("marketEvidence");
            boolean hasMev = mev != null && !mev.isNull();
            if (hasMev) span(out, id, sid + " market", in, mev, "market evidence", true);
            if (market.equals(Set.of("NONE_REPORTED")) && hasMev) out.add(new Issue(id, sid, true, "market is NONE_REPORTED but has evidence"));
            if (!market.contains("NONE_REPORTED") && !hasMev) out.add(new Issue(id, sid, true, "market " + market + " has no evidence passage"));
            if (market.contains("NONE_REPORTED") && market.size() > 1 && !hasMev) out.add(new Issue(id, sid, false,
                "market also accepts " + market + " but no passage supports a reported sentiment"));
        }
        Set<String> ambCoins = new HashSet<>();
        for (JsonNode a : d.path("ambiguous")) {
            String aid = a.path("id").asText(a.path("coin").asText());
            if ("REJECTED".equals(a.path("review").asText())) continue;
            String coin = a.path("coin").asText();
            if (!ambCoins.add(coin)) out.add(new Issue(id, aid, true, "second decision for " + coin));
            Candidate c = bySymbol.get(coin);
            if (c == null || c.linked()) out.add(new Issue(id, aid, true, coin + " is not an AMBIGUOUS candidate of this document"));
            if (!DECISIONS.contains(a.path("decision").asText())) out.add(new Issue(id, aid, true, "decision must be CONFIRM, REJECT or UNSURE"));
            String p = span(out, id, aid, in, a.get("evidence"), "evidence", true);
            if (p != null && c != null && c.ambiguousSpan() != null && "CONFIRM".equals(a.path("decision").asText()) && !p.contains(c.ambiguousSpan())) {
                out.add(new Issue(id, aid, true, "CONFIRM evidence does not contain the ambiguous word \"" + c.ambiguousSpan() + "\""));
            }
        }
        for (Candidate c : cands) {
            if (!c.linked() && !ambCoins.contains(c.symbol())) out.add(new Issue(id, null, false, "ambiguous candidate " + c.symbol() + " has no decision"));
        }
        return out;
    }

    private void dimension(List<Issue> out, long id, String where, DocumentInput in, JsonNode span, boolean optional) {
        if (span == null || span.isNull()) {
            out.add(new Issue(id, where, !optional, "no evidence passage" + (optional ? " (optional row)" : "")));
            return;
        }
        span(out, id, where, in, span, "evidence", true);
    }

    /** Checks a span and returns its passage (null when unusable). */
    private String span(List<Issue> out, long id, String where, DocumentInput in, JsonNode span, String what, boolean required) {
        if (span == null || span.isNull()) {
            if (required) out.add(new Issue(id, where, true, what + " is missing"));
            return null;
        }
        String p = passage(in, span);
        if (p == null) {
            out.add(new Issue(id, where, true, what + " offsets out of range"));
            return null;
        }
        if (span.has("sha") && !fingerprint(p).equals(span.get("sha").asText())) {
            out.add(new Issue(id, where, true, what + " no longer points at the annotated passage (fingerprint differs)"));
        }
        String src = "TITLE".equals(span.path("field").asText()) ? in.title() : in.text();
        int s = span.get("start").asInt(), e = span.get("end").asInt();
        boolean cutStart = s > 0 && Character.isLetterOrDigit(src.charAt(s - 1)) && Character.isLetterOrDigit(src.charAt(s));
        boolean cutEnd = e < src.length() && Character.isLetterOrDigit(src.charAt(e - 1)) && Character.isLetterOrDigit(src.charAt(e));
        if (cutStart || cutEnd) out.add(new Issue(id, where, false, what + " starts or ends inside a word"));
        if (Character.isLowSurrogate(src.charAt(s)) || (e < src.length() && Character.isLowSurrogate(src.charAt(e)))) {
            out.add(new Issue(id, where, true, what + " splits a UTF-16 surrogate pair"));
        }
        return p;
    }

    private static void labels(List<Issue> out, long id, String where, JsonNode values, Set<String> allowed, String what) {
        Set<String> v = strings(values);
        if (v.isEmpty()) out.add(new Issue(id, where, true, what + " is empty"));
        for (String x : v) if (!allowed.contains(x)) out.add(new Issue(id, where, true, what + " has unknown value " + x));
        if (values != null && values.size() != v.size()) out.add(new Issue(id, where, true, what + " lists a value twice"));
    }

    // ------------------------------------------------------------------ reports

    static String report(Validation v, boolean brief) {
        StringBuilder sb = new StringBuilder();
        long errors = v.errors(), warnings = v.issues().size() - errors;
        sb.append("Validation: ").append(errors).append(" errors, ").append(warnings).append(" warnings\n");
        for (Issue i : v.issues()) {
            sb.append(i.error() ? "  ERROR " : "  warn  ").append(i.doc()).append(i.item() == null ? "" : " " + i.item()).append(": ").append(i.text()).append('\n');
        }
        if (!brief) {
            sb.append("Unresolved items: ").append(v.unresolved().size()).append('\n');
            v.unresolved().stream().filter(u -> u.contains("UNCERTAIN")).forEach(u -> sb.append("  ").append(u).append('\n'));
        }
        return sb.toString();
    }

    String summary(Validation v) {
        int docs = 0, core = 0, optional = 0, rejectedClaims = 0, sentRows = 0, sentOptional = 0;
        int toneEv = 0, implEv = 0, marketNone = 0, marketReported = 0, marketEv = 0;
        Map<String, Integer> decisions = new TreeMap<>();
        Map<String, Integer> relevance = new TreeMap<>();
        Map<String, Integer> exhaustive = new TreeMap<>();
        for (JsonNode d : root.path("documents")) {
            docs++;
            relevance.merge(d.path("relevance").asText("CRYPTO"), 1, Integer::sum);
            exhaustive.merge(d.path("exhaustive").asBoolean() ? "yes" : "no", 1, Integer::sum);
            for (JsonNode c : d.path("claims")) {
                if ("REJECTED".equals(c.path("review").asText())) { rejectedClaims++; continue; }
                if ("CORE".equals(c.path("priority").asText())) core++; else optional++;
            }
            for (JsonNode s : d.path("sentiment")) {
                if ("REJECTED".equals(s.path("review").asText())) continue;
                sentRows++;
                if (s.path("optional").asBoolean()) sentOptional++;
                if (s.hasNonNull("toneEvidence")) toneEv++;
                if (s.hasNonNull("implicationEvidence")) implEv++;
                if (s.hasNonNull("marketEvidence")) marketEv++;
                if (strings(s.get("market")).equals(Set.of("NONE_REPORTED"))) marketNone++; else marketReported++;
            }
            for (JsonNode a : d.path("ambiguous")) decisions.merge(a.path("coin").asText() + " " + a.path("decision").asText(), 1, Integer::sum);
        }
        Map<String, Integer> byState = new TreeMap<>();
        v.states().forEach((k, n) -> { if (!k.startsWith("document")) byState.merge(k.substring(k.indexOf(' ') + 1), n, Integer::sum); });
        StringBuilder sb = new StringBuilder("Gold set " + root.path("version").asText() + ", status " + root.path("status").asText() + "\n");
        sb.append("Documents: ").append(docs).append(" (by review: ").append(filter(v.states(), "document ")).append(")\n");
        sb.append("Relevance: ").append(relevance).append("; exhaustive: ").append(exhaustive).append('\n');
        sb.append("Claims: ").append(core).append(" CORE, ").append(optional).append(" OPTIONAL (").append(rejectedClaims).append(" rejected, not counted)\n");
        sb.append("Sentiment rows (not rejected): ").append(sentRows).append(" (").append(sentRows - sentOptional).append(" required, ").append(sentOptional)
            .append(" optional); tone evidence ").append(toneEv).append(", implication evidence ").append(implEv).append(", market: ")
            .append(marketNone).append(" NONE_REPORTED only, ").append(marketReported).append(" with a reported sentiment, ").append(marketEv)
            .append(" with market evidence\n");
        sb.append("Ambiguous decisions: ").append(decisions.isEmpty() ? "none" : decisions).append('\n');
        sb.append("Items by review state: ").append(byState).append("; claims ").append(filter(v.states(), "claim ")).append("; sentiment ")
            .append(filter(v.states(), "sentiment ")).append("; ambiguous ").append(filter(v.states(), "ambiguous ")).append('\n');
        sb.append("Unresolved (PROPOSED or UNCERTAIN): ").append(v.unresolved().size()).append('\n');
        sb.append(report(v, false));
        return sb.toString();
    }

    private static Map<String, Integer> filter(Map<String, Integer> m, String prefix) {
        Map<String, Integer> out = new TreeMap<>();
        m.forEach((k, n) -> { if (k.startsWith(prefix)) out.put(k.substring(prefix.length()), n); });
        return out;
    }

    /** Writes a decisions file listing every item as a commented ACCEPT line; never overwrites an existing one. */
    String template(Path out) throws IOException {
        if (Files.exists(out)) return out + " already exists; not overwritten";
        StringBuilder sb = new StringBuilder("""
            # Gold review decisions. Uncomment and edit lines, then: ./gradlew benchmark --args="gold apply ../local-eval/gold/decisions.txt"
            # (paths are relative to the repository root, so: --args="gold apply local-eval/gold/decisions.txt")
            # One command per line, as on the command line without the leading "gold". Quotes: "..." with \\" inside.
            # Examples:
            #   accept 22-c1
            #   reject 22-c8 --note "not about a candidate coin"
            #   uncertain 24-s1 --note "is the article about BTC?"
            #   edit 22-c4 --categories ADOPTION --types ANNOUNCEMENT --note "SPB announced it"
            #   edit 26-s1 --market-evidence none --market NONE_REPORTED --note "options positioning is not sentiment"
            #   add-claim 22 --evidence "The bank received its digital depository" --text "..." --types FACT --categories REGULATORY --priority OPTIONAL
            #   accept-proposed 22
            #   accept 22                 (the document, once every item is resolved)
            # Nothing is saved unless every line succeeds.
            """);
        for (JsonNode d : root.path("documents")) {
            sb.append("\n# ---- document ").append(d.get("id").asText()).append(" (exhaustive ").append(d.path("exhaustive").asBoolean()).append(")\n");
            for (ObjectNode item : items(d)) {
                sb.append("# accept ").append(item.get("id").asText()).append("    # ").append(item.path("review").asText())
                    .append(" ").append(abbreviate(item.path("text").asText(item.path("coin").asText(""))).replace('\n', ' ')).append('\n');
            }
            sb.append("# accept ").append(d.get("id").asText()).append('\n');
        }
        Files.writeString(out, sb.toString());
        return "Wrote " + out;
    }

    // ------------------------------------------------------------------ review file

    String render(Path out) throws Exception {
        Validation v = validate();
        Map<Long, List<Issue>> byDoc = new HashMap<>();
        v.issues().forEach(i -> byDoc.computeIfAbsent(i.doc(), k -> new ArrayList<>()).add(i));
        StringBuilder sb = new StringBuilder("# Gold set review: " + root.path("version").asText() + " (status " + root.path("status").asText() + ")\n\n");
        sb.append(INSTRUCTIONS).append("\n## Summary\n\n```\n").append(summary(v)).append("```\n");
        int n = 0;
        for (JsonNode d : root.path("documents")) {
            long id = d.get("id").asLong();
            sb.append("\n---\n\n## ").append(++n).append(". Document ").append(id);
            Optional<DocumentInput> maybe = input(id);
            if (maybe.isEmpty()) {
                sb.append(" (NOT READABLE)\n");
                continue;
            }
            DocumentInput in = maybe.get();
            sb.append(" | ").append(in.source()).append(" (").append(in.sourceType()).append(") | ").append(in.publishedAt()).append("\n\n");
            sb.append("- Document review: **").append(d.path("review").asText()).append("**")
                .append(d.hasNonNull("reviewNotes") ? " (" + d.get("reviewNotes").asText() + ")" : "").append('\n');
            String rel = d.path("relevance").asText("CRYPTO");
            sb.append("- Crypto relevance: **").append(rel).append("** (").append(switch (rel) {
                case "NONE" -> "no crypto-related extraction expected; any extracted claim is a false positive";
                case "BORDERLINE" -> "nothing required; borderline items are optional";
                default -> "crypto research document";
            }).append(")\n");
            sb.append("- Exhaustive: **").append(d.path("exhaustive").asBoolean() ? "yes" : "no").append("** (")
                .append(d.path("exhaustive").asBoolean() ? "unlabelled extra claims count as false positives" : "unlabelled extra claims are reported, not penalised")
                .append(")\n- Selected for: ").append(d.path("selection").asText()).append('\n');
            sb.append("- Candidate coins: ").append(candidates(id).isEmpty() ? "none" : String.join(", ", candidates(id).stream()
                .map(c -> c.symbol() + (c.linked() ? " (linked)" : " (AMBIGUOUS, word \"" + c.ambiguousSpan() + "\")")).toList())).append('\n');
            sb.append("- Checks: eligible ").append(eligible(id) ? "yes" : "**NO**").append(", hash ")
                .append(in.sha256().equals(d.path("inputSha256").asText()) ? "matches" : "**DIFFERS**").append('\n');
            List<Issue> docIssues = byDoc.getOrDefault(id, List.of());
            if (!docIssues.isEmpty()) {
                sb.append("- Issues:\n");
                docIssues.forEach(i -> sb.append("  - ").append(i.error() ? "**ERROR** " : "warning ").append(i.item() == null ? "" : i.item() + ": ")
                    .append(i.text()).append('\n'));
            }
            sb.append("\n**Title:** ").append(in.title()).append("\n\n**Text** (").append(in.text() == null ? 0 : in.text().length())
                .append(" characters):\n\n> ").append(in.text() == null ? "" : in.text().replace("\n", "\n> ")).append('\n');

            sb.append("\n### Claims\n");
            if (d.path("claims").isEmpty()) sb.append("\nNo claims expected.\n");
            for (JsonNode c : d.path("claims")) {
                sb.append("\n#### ").append(c.get("id").asText()).append(" · ").append(c.path("priority").asText()).append(" · ")
                    .append(state(c)).append("\n\n");
                sb.append("- Evidence ").append(where(c.get("evidence"))).append(": \"").append(quote(in, c.get("evidence"))).append("\"\n");
                sb.append("- Claim: ").append(c.path("text").asText()).append('\n');
                sb.append("- Type: ").append(prefer(c.get("types"))).append(" · Category: ").append(prefer(c.get("categories"))).append('\n');
                sb.append("- Coins: required ").append(join(c.get("coins"))).append("; optional ").append(join(c.get("coinsOptional"))).append('\n');
                if (c.hasNonNull("attributedTo")) sb.append("- Attributed to: ").append(c.get("attributedTo").asText()).append('\n');
                notes(sb, c);
            }
            sb.append("\n### Sentiment\n");
            if (d.path("sentiment").isEmpty()) sb.append("\nNone expected (no candidate coin the document is clearly about).\n");
            for (JsonNode s : d.path("sentiment")) {
                sb.append("\n#### ").append(s.path("id").asText()).append(" · ").append(s.path("coin").asText()).append(" · ")
                    .append(s.path("optional").asBoolean() ? "optional row" : "required row").append(" · ").append(state(s)).append("\n\n");
                sb.append("- Tone: ").append(prefer(s.get("tone"))).append(", evidence ").append(where(s.get("toneEvidence"))).append(": ")
                    .append(evidenceText(in, s.get("toneEvidence"))).append('\n');
                sb.append("- Market sentiment reported: ").append(prefer(s.get("market"))).append(", evidence ").append(where(s.get("marketEvidence")))
                    .append(": ").append(evidenceText(in, s.get("marketEvidence"))).append('\n');
                sb.append("- Factual implication: ").append(prefer(s.get("implication"))).append(", evidence ").append(where(s.get("implicationEvidence")))
                    .append(": ").append(evidenceText(in, s.get("implicationEvidence"))).append('\n');
                notes(sb, s);
            }
            if (d.path("ambiguous").size() > 0) {
                sb.append("\n### Ambiguous coins\n");
                for (JsonNode a : d.path("ambiguous")) {
                    sb.append("\n#### ").append(a.path("id").asText()).append(" · ").append(a.path("coin").asText()).append(" · **")
                        .append(a.path("decision").asText()).append("** · ").append(state(a)).append("\n\n");
                    sb.append("- Evidence ").append(where(a.get("evidence"))).append(": ").append(evidenceText(in, a.get("evidence"))).append('\n');
                    notes(sb, a);
                }
            }
        }
        Files.createDirectories(out.toAbsolutePath().getParent());
        Files.writeString(out, sb.toString());
        return "Review file: " + out.toAbsolutePath() + "\n" + summary(v);
    }

    static final String INSTRUCTIONS = """
        Local file generated from `gold-v1.json` and the database. It contains article text: do not commit or share it.
        Regenerate it at any time; edit the JSON only through the commands below.

        **What to check, per document.** Read the title and text, then each item:
        - Claim: the evidence passage (cut from the document by its offsets) supports the claim and is one sentence or clause.
          Any listed type/category counts as correct; the first one (bold) is preferred. CORE claims count towards recall;
          OPTIONAL ones are valid if found but not required.
        - Coins: required coins must be on the extracted claim; optional ones may be.
        - Exhaustive = yes: every claim worth extracting is labelled, so anything else the model extracts is a false positive.
        - Sentiment: one row per coin the document is clearly about, three separate judgements, each with its own passage.
          Market sentiment is only what the document reports traders or the market feel.
        - Ambiguous coins: does the ambiguous word in this document mean that coin? CONFIRM evidence must contain the word.
        - UNCERTAIN items show why; each must become ACCEPTED, EDITED or REJECTED.

        **Commands** (run from `backend/`; paths are relative to the repository root):
        ```
        ./gradlew benchmark --args="gold template"                              # local-eval/gold/decisions.txt, one line per item
        ./gradlew benchmark --args="gold apply local-eval/gold/decisions.txt"   # apply a batch (all or nothing)
        ./gradlew benchmark --args="gold accept 22-c1"
        ./gradlew benchmark --args="gold reject 22-c8 --note 'reason'"
        ./gradlew benchmark --args="gold uncertain 24-s1 --note 'reason'"
        ./gradlew benchmark --args="gold edit 22-c4 --types ANNOUNCEMENT --categories ADOPTION,CATALYST --note 'reason'"
        ./gradlew benchmark --args="gold edit 22-c1 --evidence 'exact quote from the document'"   # offsets recomputed
        ./gradlew benchmark --args="gold accept-proposed 22"                    # every PROPOSED item of document 22
        ./gradlew benchmark --args="gold accept 22"                             # the document, once all items are resolved
        ./gradlew benchmark --args="gold validate"     # also: gold summary, gold render (rewrites this file)
        ./gradlew benchmark --args="gold approve"      # the whole set, once all 40 documents are accepted with no errors
        ```
        Quotes containing curly quotes or apostrophes are easiest in `decisions.txt`. Every change is recorded in the
        item's history; ACCEPTED/EDITED/REJECTED items change only with `--reopen`.
        """;

    private static String state(JsonNode item) {
        return "review **" + item.path("review").asText() + "**";
    }

    private static void notes(StringBuilder sb, JsonNode item) {
        if (item.hasNonNull("note")) sb.append("- Annotator note: ").append(item.get("note").asText()).append('\n');
        if (item.hasNonNull("reviewNote")) sb.append("- Reviewer note: ").append(item.get("reviewNote").asText()).append('\n');
        if ("UNCERTAIN".equals(item.path("review").asText())) {
            sb.append("- **Uncertain because:** ").append(firstNonNull(item.path("reviewNote").asText(null), item.path("note").asText(null), "(no reason recorded)")).append('\n');
        }
        for (JsonNode h : item.path("history")) {
            sb.append("- History: ").append(h.path("at").asText()).append(' ').append(h.path("action").asText());
            if (h.has("from")) sb.append(' ').append(h.path("from").asText()).append(" -> ").append(h.path("to").asText());
            if (h.has("changes")) sb.append(' ').append(h.get("changes"));
            if (h.hasNonNull("note")) sb.append(" (").append(h.get("note").asText()).append(')');
            sb.append('\n');
        }
    }

    private static String where(JsonNode span) {
        if (span == null || span.isNull()) return "(none)";
        return "[" + span.path("field").asText() + " " + span.path("start").asInt() + "–" + span.path("end").asInt() + "]";
    }

    private static String evidenceText(DocumentInput in, JsonNode span) {
        return span == null || span.isNull() ? "—" : "\"" + quote(in, span) + "\"";
    }

    private static String quote(DocumentInput in, JsonNode span) {
        String p = passage(in, span);
        return p == null ? "(OFFSETS OUT OF RANGE)" : p;
    }

    private static String prefer(JsonNode values) {
        List<String> v = new ArrayList<>();
        if (values != null) values.forEach(x -> v.add(x.asText()));
        if (v.isEmpty()) return "(none)";
        return "**" + v.get(0) + "**" + (v.size() > 1 ? " (also accepted: " + String.join(", ", v.subList(1, v.size())) + ")" : "");
    }

    private static String join(JsonNode values) {
        Set<String> v = strings(values);
        return v.isEmpty() ? "none" : String.join(", ", v);
    }

    // ------------------------------------------------------------------ plumbing

    static final List<String> SPAN_FIELDS = List.of("evidence", "toneEvidence", "marketEvidence", "implicationEvidence");

    static String passage(DocumentInput in, JsonNode span) {
        if (span == null || span.isNull()) return null;
        String src = "TITLE".equals(span.path("field").asText()) ? in.title() : in.text();
        int s = span.path("start").asInt(-1), e = span.path("end").asInt(-1);
        if (src == null || s < 0 || e > src.length() || s >= e) return null;
        return src.substring(s, e);
    }

    static String fingerprint(String passage) {
        return UrlCanonicalizer.sha256(passage).substring(0, 16);
    }

    private ObjectNode doc(String itemOrDoc) {
        String docId = itemOrDoc.replaceAll("-.*", "");
        for (JsonNode d : root.path("documents")) if (d.get("id").asText().equals(docId)) return (ObjectNode) d;
        throw new IllegalArgumentException("no document " + docId + " in the gold set");
    }

    private ObjectNode item(String itemId) {
        if (!itemId.matches("\\d+-[csa]\\d+")) throw new IllegalArgumentException("item ids look like 22-c1 (claim), 22-s1 (sentiment), 22-a1 (ambiguous)");
        for (ObjectNode i : items(doc(itemId))) if (i.path("id").asText().equals(itemId)) return i;
        throw new IllegalArgumentException("no item " + itemId + (itemId.contains("-s") || itemId.contains("-a") ? " (run gold upgrade first?)" : ""));
    }

    private static List<ObjectNode> items(JsonNode d) {
        List<ObjectNode> out = new ArrayList<>();
        for (String f : List.of("claims", "sentiment", "ambiguous")) d.path(f).forEach(x -> out.add((ObjectNode) x));
        return out;
    }

    private static String kind(String itemId) {
        return itemId.replaceAll("^\\d+-([csa])\\d+$", "$1");
    }

    private static String kindName(String itemId) {
        return switch (kind(itemId)) {
            case "c" -> "claim";
            case "s" -> "sentiment";
            case "a" -> "ambiguous";
            default -> "item";
        };
    }

    Optional<DocumentInput> input(long id) throws SQLException {
        if (!inputs.containsKey(id)) inputs.put(id, BenchmarkGold.input(db, id));
        return inputs.get(id);
    }

    List<Candidate> candidates(long id) throws SQLException {
        if (!candidates.containsKey(id)) candidates.put(id, BenchmarkGold.candidates(db, id));
        return candidates.get(id);
    }

    /** The production eligibility rule ({@link ExtractionStore#ELIGIBLE}), evaluated read-only. */
    boolean eligible(long id) throws SQLException {
        if (!eligible.containsKey(id)) {
            try (PreparedStatement p = db.prepareStatement("select " + ExtractionStore.ELIGIBLE.replace(":av", "?")
                + " from research_document d join source s on s.id = d.source_id where d.id = ?")) {
                p.setInt(1, ResearchAnalysis.VERSION);
                p.setLong(2, id);
                try (ResultSet rs = p.executeQuery()) {
                    eligible.put(id, rs.next() && rs.getBoolean(1));
                }
            }
        }
        return eligible.get(id);
    }

    private void save() throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        JSON.writeValue(tmp.toFile(), root);
        if (Files.exists(file)) Files.copy(file, file.resolveSibling(file.getFileName() + ".bak"), StandardCopyOption.REPLACE_EXISTING);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
    }

    static List<String> tokenize(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false, any = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (inQuotes) {
                if (ch == '\\' && i + 1 < line.length() && (line.charAt(i + 1) == '"' || line.charAt(i + 1) == '\\')) cur.append(line.charAt(++i));
                else if (ch == '"') inQuotes = false;
                else cur.append(ch);
            } else if (ch == '"') {
                inQuotes = any = true;
            } else if (Character.isWhitespace(ch)) {
                if (any || cur.length() > 0) out.add(cur.toString());
                cur.setLength(0);
                any = false;
            } else {
                cur.append(ch);
                any = true;
            }
        }
        if (inQuotes) throw new IllegalArgumentException("unclosed quote");
        if (any || cur.length() > 0) out.add(cur.toString());
        return out;
    }

    /** {@code --key value} pairs after the command and target; {@code --reopen} takes no value. */
    static Map<String, String> options(List<String> args) {
        Map<String, String> o = new LinkedHashMap<>();
        for (int i = 2; i < args.size(); i++) {
            String a = args.get(i);
            if (!a.startsWith("--")) throw new IllegalArgumentException("unexpected argument " + a);
            String k = a.substring(2);
            if (FLAGS.contains(k)) o.put(k, "true");
            else if (i + 1 < args.size()) o.put(k, args.get(++i));
            else throw new IllegalArgumentException("--" + k + " needs a value");
        }
        return o;
    }

    private static String opt(List<String> args, String key, String fallback) {
        int i = args.indexOf("--" + key);
        return i >= 0 && i + 1 < args.size() ? args.get(i + 1) : fallback;
    }

    private static List<String> list(String csv, Set<String> allowed) {
        List<String> out = new ArrayList<>();
        for (String s : csv.split(",")) {
            String v = s.strip().toUpperCase(Locale.ROOT);
            if (v.isEmpty()) continue;
            if (allowed != null && !allowed.contains(v)) throw new IllegalArgumentException("unknown value " + v + " (allowed: " + new TreeSet<>(allowed) + ")");
            if (!out.contains(v)) out.add(v);
        }
        return out;
    }

    private static String oneOf(String v, Set<String> allowed) {
        String u = v.strip();
        String match = allowed.stream().filter(a -> a.equalsIgnoreCase(u)).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("unknown value " + v + " (allowed: " + new TreeSet<>(allowed) + ")"));
        return match;
    }

    static Set<String> strings(JsonNode a) {
        Set<String> out = new TreeSet<>();
        if (a != null) a.forEach(x -> out.add(x.asText()));
        return out;
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        Set<String> u = new TreeSet<>(a);
        u.addAll(b);
        return u;
    }

    private static java.util.stream.Stream<JsonNode> stream(JsonNode array) {
        List<JsonNode> l = new ArrayList<>();
        array.forEach(l::add);
        return l.stream();
    }

    private static <T> Iterable<T> iterable(Iterator<T> it) {
        return () -> it;
    }

    @SafeVarargs
    private static <T> T firstNonNull(T... values) {
        for (T v : values) if (v != null) return v;
        return null;
    }

    private static String abbreviate(String s) {
        return s.length() > 80 ? s.substring(0, 80) + "…" : s;
    }
}
