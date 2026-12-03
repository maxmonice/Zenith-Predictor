package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zenith.TestcontainersConfig;
import com.zenith.research.ResearchAnalysis;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The gold review workflow against a real database: offsets computed from quotes (UTF-16, title and text), recorded
 * corrections, no silent overwrite of reviewed items, all-or-nothing batches, validation and the approval gate.
 */
@SpringBootTest(properties = {"zenith.admin.username=admin", "zenith.admin.password=integration-test-password"})
@Testcontainers(disabledWithoutDocker = true)
@Import(TestcontainersConfig.class)
class GoldReviewToolTest {

    /** An astral emoji before the evidence: its UTF-16 offset differs from its code-point offset. */
    static final String TEXT = "🚀 Alpha shipped version two on Monday. Beta reported record volume. Alpha shipped version two on Monday.";
    static final String TITLE = "Bitcoin and TRX notes";
    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-29T10:00:00Z"), ZoneOffset.UTC);

    @Autowired JdbcClient db;
    @Autowired PostgreSQLContainer<?> postgres;
    @TempDir Path tmp;

    long doc;
    Path file;
    List<String[]> terms;

    @BeforeEach
    void setUp() throws Exception {
        terms = db.sql("select name, terms_status from source").query((rs, i) -> new String[]{rs.getString(1), rs.getString(2)}).list();
        db.sql("update document set active_run_id = null, last_attempt_run_id = null").update();
        db.sql("truncate eval_label, coin_confirmation, claim_coin, claim, document_sentiment, extraction_run, document_coin, "
            + "document_sighting, document, event restart identity").update();
        db.sql("update source set terms_status = 'PERMITTED' where name = 'CryptoSlate'").update();
        doc = db.sql("""
            insert into document (source_id, first_feed_id, url, canonical_url, canonical_url_hash, title, text, text_origin,
                published_at, published_at_basis, retrieved_at, content_hash, analysis_version)
            select s.id, f.id, 'https://example.test/review', 'https://example.test/review',
                   encode(sha256(convert_to('https://example.test/review', 'UTF8')), 'hex'), :title, :text, 'FEED', now(), 'PROVIDER', now(),
                   'x', :av
            from source s join feed f on f.source_id = s.id where s.name = 'CryptoSlate' limit 1 returning id""")
            .param("title", TITLE).param("text", TEXT).param("av", ResearchAnalysis.VERSION).query(Long.class).single();
        long btc = coin("BTC", "Bitcoin"), trx = coin("TRX", "TRON");
        db.sql("insert into document_coin (document_id, coin_id, status, method, in_title, field, span_start, evidence_span) "
            + "values (?, ?, 'LINKED', 'NAME', true, 'TITLE', 0, 'Bitcoin')").params(doc, btc).update();
        db.sql("insert into document_coin (document_id, coin_id, status, method, in_title, field, span_start, evidence_span) "
            + "values (?, ?, 'AMBIGUOUS', 'TICKER', true, 'TITLE', 12, 'TRX')").params(doc, trx).update();
        file = tmp.resolve("gold.json");
        Files.writeString(file, draft());
    }

    @AfterEach
    void restoreTerms() {
        terms.forEach(t -> db.sql("update source set terms_status = ? where name = ?").params(t[1], t[0]).update());
    }

    private long coin(String symbol, String name) {
        return db.sql("select id from coin where symbol = ? and name = ?").params(symbol, name).query(Long.class).optional()
            .orElseGet(() -> db.sql("insert into coin (symbol, name) values (?, ?) returning id").params(symbol, name).query(Long.class).single());
    }

    /** A draft in the format the converter wrote: claim with offsets, sentiment and ambiguous rows without ids. */
    private String draft() {
        int a = TEXT.indexOf("Alpha"); // UTF-16 index (the emoji counts 2)
        String sha = new ExtractionPrompt.DocumentInput("CryptoSlate", "NEWS", null, TITLE, TEXT).sha256();
        return """
            {"version":"gold-test","status":"DRAFT_AWAITING_REVIEW","documents":[{"id":%d,"inputSha256":"%s","exhaustive":true,
             "selection":"test","review":"PROPOSED","reviewNotes":null,
             "claims":[{"id":"%d-c1","evidence":{"field":"TEXT","start":%d,"end":%d},"text":"Alpha shipped version two","types":["ANNOUNCEMENT"],
                        "categories":["DEVELOPMENT"],"coins":[],"coinsOptional":["BTC"],"priority":"CORE","review":"PROPOSED","note":null}],
             "sentiment":[{"coin":"BTC","optional":false,"tone":["POSITIVE"],"toneEvidence":{"field":"TEXT","start":%d,"end":%d},
                        "market":["NONE_REPORTED"],"marketEvidence":null,"implication":["POSITIVE"],
                        "implicationEvidence":{"field":"TEXT","start":%d,"end":%d},"review":"UNCERTAIN","note":"UNCERTAIN: is it about BTC?"}],
             "ambiguous":[{"coin":"TRX","decision":"CONFIRM","evidence":{"field":"TITLE","start":0,"end":21},"review":"PROPOSED","note":null}]}]}
            """.formatted(doc, sha, doc, a, a + 36, a, a + 36, a, a + 36);
    }

    private GoldReviewTool tool() throws Exception {
        Connection c = BenchmarkGold.readOnlyConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        return new GoldReviewTool(file, c, CLOCK);
    }

    private String run(String line) throws Exception {
        return tool().run(GoldReviewTool.tokenize(line));
    }

    private JsonNode gold() throws Exception {
        return GoldReviewTool.JSON.readTree(file.toFile());
    }

    private JsonNode item(String id) throws Exception {
        for (JsonNode d : gold().get("documents"))
            for (String f : List.of("claims", "sentiment", "ambiguous"))
                for (JsonNode x : d.path(f)) if (x.path("id").asText().equals(id)) return x;
        throw new AssertionError("no " + id);
    }

    @Test
    void upgradeAddsIdsFingerprintsAndHistoryWithoutChangingLabelsAndIsIdempotent() throws Exception {
        String before = gold().toString();
        run("upgrade");
        JsonNode s = item(doc + "-s1");
        assertThat(item(doc + "-a1").path("coin").asText()).isEqualTo("TRX");
        assertThat(s.get("toneEvidence").get("sha").asText())
            .isEqualTo(GoldReviewTool.fingerprint("Alpha shipped version two on Monday."));
        assertThat(s.get("history")).isEmpty();
        assertThat(s.get("tone").toString()).isEqualTo("[\"POSITIVE\"]");
        String once = gold().toString();
        run("upgrade");
        assertThat(gold().toString()).isEqualTo(once).isNotEqualTo(before);
    }

    @Test
    void editingEvidenceByQuoteComputesUtf16OffsetsAndRecordsTheCorrection() throws Exception {
        run("upgrade");
        assertThatThrownBy(() -> run("edit " + doc + "-c1 --evidence \"Alpha shipped version two on Monday.\""))
            .hasMessageContaining("occurs 2 times");
        assertThatThrownBy(() -> run("edit " + doc + "-c1 --evidence \"Gamma paused deposits.\"")).hasMessageContaining("not found exactly");

        run("edit " + doc + "-c1 --evidence \"Beta reported record volume.\" --types FACT --note \"wrong sentence\"");

        JsonNode c = item(doc + "-c1");
        int at = TEXT.indexOf("Beta");
        assertThat(at).isEqualTo(TEXT.codePointCount(0, TEXT.indexOf("Beta")) + 1); // the emoji is two UTF-16 units
        assertThat(c.get("evidence").get("start").asInt()).isEqualTo(at);
        assertThat(c.get("evidence").get("end").asInt()).isEqualTo(at + "Beta reported record volume.".length());
        assertThat(c.get("review").asText()).isEqualTo("EDITED");
        JsonNode h = c.get("history").get(0);
        assertThat(h.get("action").asText()).isEqualTo("EDIT");
        assertThat(h.get("note").asText()).isEqualTo("wrong sentence");
        assertThat(h.at("/changes/evidence/from/start").asInt()).isEqualTo(TEXT.indexOf("Alpha"));
        assertThat(h.at("/changes/types/from").toString()).isEqualTo("[\"ANNOUNCEMENT\"]");
        assertThat(h.toString()).doesNotContain("Beta reported"); // corrections store offsets, not article text

        run("edit " + doc + "-a1 --evidence \"TRX\" --field TITLE --reopen");
        assertThat(item(doc + "-a1").get("evidence").toString()).contains("\"field\":\"TITLE\",\"start\":12,\"end\":15");
        assertThat(run("validate")).contains("0 errors");
    }

    @Test
    void reviewedItemsChangeOnlyWithReopenAndEveryStateChangeNeedsItsReason() throws Exception {
        run("upgrade");
        run("accept " + doc + "-c1");
        assertThatThrownBy(() -> run("edit " + doc + "-c1 --types FACT")).hasMessageContaining("add --reopen");
        assertThatThrownBy(() -> run("reject " + doc + "-c1 --reopen")).hasMessageContaining("needs --note");
        assertThatThrownBy(() -> run("uncertain " + doc + "-a1")).hasMessageContaining("needs --note");
        run("edit " + doc + "-c1 --types FACT --reopen --note \"it is reported, not announced\"");
        assertThat(item(doc + "-c1").get("review").asText()).isEqualTo("EDITED");
        assertThat(item(doc + "-c1").get("history")).hasSize(2);
        assertThat(run("accept " + doc + "-c1")).contains("already accepted with its correction");
    }

    @Test
    void documentAcceptanceAndApprovalWaitForEveryItemAndUncertainItemsAreNeverBulkAccepted() throws Exception {
        run("upgrade");
        assertThatThrownBy(() -> run("approve")).hasMessageContaining("cannot approve");
        run("accept-proposed " + doc);
        assertThat(item(doc + "-s1").get("review").asText()).isEqualTo("UNCERTAIN");
        assertThatThrownBy(() -> run("accept " + doc)).hasMessageContaining("unresolved items").hasMessageContaining(doc + "-s1 UNCERTAIN");
        assertThat(run("validate")).contains(doc + "-s1 UNCERTAIN: UNCERTAIN: is it about BTC?");

        run("accept " + doc + "-s1 --note \"yes, the title names Bitcoin\"");
        run("accept " + doc);
        run("approve");
        assertThat(gold().get("status").asText()).isEqualTo("APPROVED");

        run("edit " + doc + "-c1 --priority OPTIONAL --reopen --note \"minor\"");
        assertThat(gold().get("status").asText()).isEqualTo("DRAFT_AWAITING_REVIEW");
        assertThat(gold().at("/documents/0/review").asText()).isEqualTo("PROPOSED");
    }

    @Test
    void aBatchIsAllOrNothing() throws Exception {
        run("upgrade");
        String before = Files.readString(file);
        Path batch = tmp.resolve("decisions.txt");
        Files.writeString(batch, "# comment\naccept " + doc + "-c1\nedit " + doc + "-c1 --types NOT_A_TYPE\n");
        assertThatThrownBy(() -> tool().run(List.of("apply", batch.toString()))).hasMessageContaining("line 3").hasMessageContaining("nothing was saved");
        assertThat(Files.readString(file)).isEqualTo(before);

        Files.writeString(batch, "accept " + doc + "-c1\nreject " + doc + "-a1 --note \"title only\"\n");
        tool().run(List.of("apply", batch.toString()));
        assertThat(item(doc + "-c1").get("review").asText()).isEqualTo("ACCEPTED");
        assertThat(item(doc + "-a1").get("review").asText()).isEqualTo("REJECTED");
        assertThat(Files.exists(file.resolveSibling("gold.json.bak"))).isTrue();
    }

    @Test
    void validationFindsBrokenSpansForeignCoinsContradictionsAndDuplicates() throws Exception {
        run("upgrade");
        ObjectNode root = (ObjectNode) gold();
        ObjectNode d = (ObjectNode) root.get("documents").get(0);
        ObjectNode c1 = (ObjectNode) d.get("claims").get(0);
        ((ObjectNode) c1.get("evidence")).put("end", 9999);
        ((com.fasterxml.jackson.databind.node.ArrayNode) c1.get("coins")).add("SOL");
        ObjectNode dup = d.withArray("claims").addObject();
        dup.setAll(c1.deepCopy());
        dup.put("id", doc + "-c2");
        ObjectNode s = (ObjectNode) d.get("sentiment").get(0);
        s.set("marketEvidence", s.get("toneEvidence").deepCopy());
        ObjectNode a = (ObjectNode) d.get("ambiguous").get(0);
        a.set("evidence", s.get("toneEvidence").deepCopy()); // CONFIRM without the word "TRX"
        ((ObjectNode) s.get("toneEvidence")).put("sha", "0000000000000000");
        GoldReviewTool.JSON.writeValue(file.toFile(), root);

        String v = run("validate");

        assertThat(v).contains("evidence offsets out of range").contains("coin SOL is not a linked")
            .contains("duplicate of another claim").contains("market is NONE_REPORTED but has evidence")
            .contains("CONFIRM evidence does not contain the ambiguous word \"TRX\"")
            .contains("no longer points at the annotated passage");
        db.sql("update document set text = text || ' Edited.' where id = ?").param(doc).update();
        assertThat(run("validate")).contains("title/text changed since annotation");
    }

    @Test
    void theReviewFileShowsTextOffsetsEvidencePerDimensionAndUncertaintyReasons() throws Exception {
        run("upgrade");
        Path out = tmp.resolve("review.md");
        String status = tool().run(List.of("render", "--out", out.toString()));
        String md = Files.readString(out);
        int a = TEXT.indexOf("Alpha");
        assertThat(md).contains("> " + TEXT).contains("**Title:** " + TITLE).contains("Exhaustive: **yes**")
            .contains("#### " + doc + "-c1 · CORE · review **PROPOSED**")
            .contains("Evidence [TEXT " + a + "–" + (a + 36) + "]: \"Alpha shipped version two on Monday.\"")
            .contains("Coins: required none; optional BTC")
            .contains("- Tone: **POSITIVE**, evidence [TEXT " + a + "–" + (a + 36) + "]")
            .contains("- Market sentiment reported: **NONE_REPORTED**, evidence (none): —")
            .contains("**Uncertain because:** UNCERTAIN: is it about BTC?")
            .contains("#### " + doc + "-a1 · TRX · **CONFIRM**");
        assertThat(status).contains("Unresolved (PROPOSED or UNCERTAIN): 3");
    }

    @Test
    void proposedCorrectionsNotesAndRelevanceAreRecordedButNeverResolveAnything() throws Exception {
        run("upgrade");
        run("edit " + doc + "-c1 --types FACT --propose --note \"policy: reported, not announced\"");
        JsonNode c = item(doc + "-c1");
        assertThat(c.get("review").asText()).isEqualTo("PROPOSED");
        assertThat(c.get("reviewNote").isNull()).isTrue(); // the reviewer's field stays theirs
        assertThat(c.at("/history/0/action").asText()).isEqualTo("PROPOSE_CORRECTION");
        assertThat(c.at("/history/0/changes/types/from").toString()).isEqualTo("[\"ANNOUNCEMENT\"]");

        run("add-claim " + doc + " --evidence \"Beta reported record volume.\" --text \"Beta had record volume\" --types FACT "
            + "--categories MARKET_MOVE --priority OPTIONAL --propose --note \"split\"");
        assertThat(item(doc + "-c2").get("review").asText()).isEqualTo("PROPOSED");
        assertThat(item(doc + "-c2").at("/history/0/action").asText()).isEqualTo("PROPOSE_ADD");

        run("note " + doc + "-c2 --note \"source figure kept as stated\"");
        assertThat(item(doc + "-c2").at("/history/1/action").asText()).isEqualTo("NOTE");

        run("set-doc " + doc + " --relevance NONE --note \"no crypto content\"");
        assertThat(run("validate")).contains("relevance NONE").contains("is not REJECTED");
        for (String id : List.of("-c1", "-c2", "-s1", "-a1")) run("reject " + doc + id + " --note \"no crypto content\"");
        assertThat(run("validate")).contains("0 errors");
        assertThat(gold().at("/documents/0/history/0/changes/relevance/to").asText()).isEqualTo("NONE");
        assertThat(item(doc + "-c1").get("types").toString()).isEqualTo("[\"FACT\"]"); // rejected items keep their labels

        run("set-doc " + doc + " --relevance BORDERLINE");
        run("edit " + doc + "-c2 --priority CORE --reopen --propose");
        assertThat(run("validate")).contains("relevance BORDERLINE must have no CORE claim");
    }

    @Test
    void allegationsAreNeverFactsAndNameWhoMakesThem() throws Exception {
        run("upgrade");
        run("edit " + doc + "-c1 --text \"Alpha allegedly shipped version two\" --propose");
        assertThat(run("validate")).contains("an allegation should have attributedTo naming the authority").contains("0 errors");
        run("edit " + doc + "-c1 --types FACT --propose");
        assertThat(run("validate")).contains("an allegation must not be typed FACT");
        run("edit " + doc + "-c1 --types ANNOUNCEMENT --attributed-to Gamma --propose");
        assertThat(run("validate")).contains("attributedTo 'Gamma' does not appear in the document");
        run("edit " + doc + "-c1 --attributed-to Alpha --propose --note \"Alpha states it\"");
        assertThat(run("validate")).contains("0 errors").doesNotContain("allegation");
        JsonNode c = item(doc + "-c1");
        assertThat(c.get("attributedTo").asText()).isEqualTo("Alpha");
        assertThat(c.get("review").asText()).isEqualTo("PROPOSED");
        assertThat(c.at("/history/3/changes/attributedTo/from").asText()).isEqualTo("Gamma");
    }

    @Test
    void proposeReturnsAnItemToReviewWithoutAcceptingItAndReopensRejectionsOnlyOnRequest() throws Exception {
        run("upgrade");
        assertThatThrownBy(() -> run("propose " + doc + "-s1")).hasMessageContaining("needs --note");
        run("propose " + doc + "-s1 --note \"evidence supports the row\"");
        JsonNode s = item(doc + "-s1");
        assertThat(s.get("review").asText()).isEqualTo("PROPOSED");
        assertThat(s.at("/history/0/action").asText()).isEqualTo("PROPOSE");
        assertThat(s.at("/history/0/from").asText()).isEqualTo("UNCERTAIN");

        run("reject " + doc + "-a1 --note \"title only\"");
        assertThatThrownBy(() -> run("propose " + doc + "-a1 --note \"reverse\"")).hasMessageContaining("add --reopen");
        run("propose " + doc + "-a1 --reopen --note \"reverse: the title is document evidence\"");
        assertThat(item(doc + "-a1").get("history")).hasSize(2);
        assertThat(item(doc + "-a1").get("review").asText()).isEqualTo("PROPOSED");
    }

    @Test
    void tokenizerHandlesQuotesAndEscapes() {
        assertThat(GoldReviewTool.tokenize("edit 1-c1 --evidence \"He said \\\"hi\\\" — ok\" --note \"\""))
            .containsExactly("edit", "1-c1", "--evidence", "He said \"hi\" — ok", "--note", "");
        assertThatThrownBy(() -> GoldReviewTool.tokenize("edit \"open")).hasMessageContaining("unclosed quote");
    }
}
