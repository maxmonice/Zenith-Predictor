package com.zenith.research.extraction;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zenith.research.extraction.ExtractionValidator.ChunkRef;
import com.zenith.research.extraction.ExtractionValidator.Evidence;
import com.zenith.research.extraction.ExtractionValidator.Result;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S1 (evidence rules "s1-1"): the narrow repairs accept formatting differences only, never paraphrase, placeholders,
 * fabricated text or passages joined from different places; exact matches are unchanged; offsets always refer to the
 * original document and the stored passage is always the document's own text.
 */
class EvidenceRepairTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final String TITLE = "Alpha Chain ships version 2.0";
    static final String TEXT = "Alpha Chain ships version 2.0 after a long testing period. The team said fees will fall 20% – an estimate, "
        + "not a promise. Validators earn 5% yearly… and may stake more.\nThe line was wrapped\nacross two lines in the source. "
        + "Total supply stays at 10² units. Partners include Beta Labs and Gamma Fund. The audit found no issue. "
        + "Later, the team said: \"we will expand to Asia\" this year. Chain upgrade planned; Q3 launch. "
        + "Layer–2 rollups cut fees by half. Wallets​ now support‍ staking today. The price rose sharply. "
        + "Team 👩‍💻 ships the wallet update today. Separator ........................ end";
    static final ExtractionValidator V = new ExtractionValidator(TITLE, TEXT, List.of());

    /** Found: the evidence is the document's own text at exactly the reported offsets. */
    static Evidence found(String evidence) {
        Evidence e = V.locate(evidence);
        assertThat(e).as(evidence).isNotNull();
        String source = e.field().equals("TITLE") ? TITLE : TEXT;
        assertThat(source.substring(e.start(), e.end())).isEqualTo(e.text());
        return e;
    }

    // ---------------------------------------------------------------- exact matches keep their meaning

    @Test
    void everyPassageThatWasFoundExactlyIsStillFoundExactlyAtTheSameOffsets() {
        for (String sentence : TEXT.split("(?<=\\.) ")) {
            String s = sentence.strip();
            if (s.length() < ExtractionValidator.MIN_EVIDENCE_CHARS) continue;
            Evidence e = V.locate(s);
            if (e == null || !e.exact()) continue; // not exact under the old rule either (the typography ones)
            assertThat(e.text()).isEqualTo(TEXT.substring(e.start(), e.end()));
            assertThat(TEXT.indexOf(e.text())).isEqualTo(e.start());
        }
        Evidence audit = found("The audit found no issue.");
        assertThat(audit.exact()).isTrue();
        assertThat(audit.match()).isEqualTo("EXACT");
        assertThat(audit.start()).isEqualTo(TEXT.indexOf("The audit found no issue."));
        // Whitespace collapse and curly quotes were already tolerated: line wrapping is an exact (v2) match.
        Evidence wrapped = found("The line was wrapped across two lines in the source.");
        assertThat(wrapped.exact()).isTrue();
        assertThat(wrapped.text()).contains("\n");
        // The document's own quotes are part of an exact match.
        Evidence quoted = found("\"we will expand to Asia\"");
        assertThat(quoted.exact()).isTrue();
        assertThat(found("“we will expand to Asia”").exact()).isTrue(); // curly quotes: the v2 tolerance
        // A repair is never tried when the exact search succeeds, and a title hit stays a title hit.
        assertThat(found("Alpha Chain ships version 2.0").field()).isEqualTo("TITLE");
    }

    // ---------------------------------------------------------------- the supported repairs

    @Test
    void dashVariantsMatchEachOtherAndTheOffsetsPointAtTheOriginalCharacter() {
        Evidence e = found("Layer-2 rollups cut fees by half.");
        assertThat(e.match()).isEqualTo("NORMALIZED:U");
        assertThat(e.text()).isEqualTo("Layer–2 rollups cut fees by half.").doesNotContain("Layer-2");
        assertThat(found("Layer—2 rollups cut fees by half.").match()).isEqualTo("NORMALIZED:U"); // em dash in the evidence
        assertThat(found("The team said fees will fall 20% - an estimate, not a promise.").text()).contains("–");
    }

    @Test
    void theEllipsisCharacterAndThreeDotsMatchWithTheWholeCharacterInsideTheSpan() {
        Evidence e = found("Validators earn 5% yearly... and may stake more.");
        assertThat(e.match()).isEqualTo("NORMALIZED:U");
        assertThat(e.text()).isEqualTo("Validators earn 5% yearly… and may stake more.");
        assertThat(found("Validators earn 5% yearly… and may stake more.").exact()).isTrue();
        // An expansion is one source character: a match may not begin or end in the middle of it.
        assertThat(V.locate("Validators earn 5% yearly.. and may stake more.")).isNull();
        assertThat(V.locate(".. and may stake more.")).isNull();
        // "yearly." ends inside the expansion; with P the model's added full stop goes and the real prefix matches.
        Evidence prefix = found("Validators earn 5% yearly.");
        assertThat(prefix.match()).isEqualTo("NORMALIZED:U+P");
        assertThat(prefix.text()).isEqualTo("Validators earn 5% yearly");
    }

    @Test
    void invisibleFormattingCharactersAndUnicodeSpacesAreIgnoredOnBothSides() {
        Evidence e = found("Wallets now support staking today.");
        assertThat(e.match()).isEqualTo("NORMALIZED:U");
        assertThat(e.text()).contains("​").contains("‍"); // the source text, invisible characters included
        assertThat(found("Wallets​ now‍ support staking today.").text()).isEqualTo(e.text());
        Evidence nbsp = found("The price rose sharply.");
        assertThat(nbsp.exact()).as("NBSP is plain whitespace to the v2 rule").isTrue();
        assertThat(found("The price rose sharply.").match()).isEqualTo("NORMALIZED:U"); // narrow NBSP and thin space
    }

    @Test
    void anEmojiSequenceWithAJoinerMatchesWithoutOneAndTheSpanCoversTheWholeSequence() {
        Evidence e = found("Team 👩💻 ships the wallet update today.");
        assertThat(e.match()).isEqualTo("NORMALIZED:U");
        assertThat(e.text()).isEqualTo("Team 👩‍💻 ships the wallet update today.");
        assertThat(TEXT.codePointAt(e.start() + 5)).isEqualTo(0x1F469);
    }

    @Test
    void oneWrappingPairOfQuotationMarksIsRemovedAndTheStoredPassageHasNone() {
        Evidence e = found("\"The audit found no issue.\"");
        assertThat(e.match()).isEqualTo("NORMALIZED:U+Q");
        assertThat(e.text()).isEqualTo("The audit found no issue.");
        assertThat(found("‘The audit found no issue.’").match()).isEqualTo("NORMALIZED:U+Q");
        assertThat(found("  “The audit found no issue.”  ").match()).isEqualTo("NORMALIZED:U+Q");
        assertThat(V.locate("\"The audit found no issue.'")).isNull(); // a pair, not two quote-like characters
        assertThat(V.locate("\"\"The audit found no issue.\"\"")).isNull(); // once only
        assertThat(V.locate("The audit found no issue.\"")).isNull(); // an unmatched quote is not wrapping
    }

    @Test
    void oneTrailingPunctuationMarkAddedByTheModelIsRemoved() {
        Evidence e = found("Chain upgrade planned.");
        assertThat(e.match()).isEqualTo("NORMALIZED:U+P");
        assertThat(e.text()).isEqualTo("Chain upgrade planned");
        assertThat(found("Chain upgrade planned,").match()).isEqualTo("NORMALIZED:U+P");
        assertThat(V.locate("Chain upgrade planned!")).isNull();
        assertThat(V.locate("Chain upgrade planned?")).isNull();
        assertThat(V.locate("Chain upgrade planned..")).isNull(); // never turn ".." into one character
        assertThat(V.locate("Chain upgrade planned:.")).isNull(); // one mark only: "planned:" is not in the document
        assertThat(found("Chain upgrade planned;.").text()).isEqualTo("Chain upgrade planned;"); // the real ";" stays
    }

    @Test
    void onlyTheFirstLettersCaseMayDiffer() {
        Evidence e = found("the audit found no issue.");
        assertThat(e.match()).isEqualTo("NORMALIZED:U+C");
        assertThat(e.text()).isEqualTo("The audit found no issue.");
        assertThat(V.locate("The Audit found no issue.")).isNull(); // a capital in the middle
        assertThat(V.locate("THE AUDIT FOUND NO ISSUE.")).isNull();
        assertThat(V.locate("the audit Found no issue.")).isNull();
        assertThat(V.locate("123 audit found no issue.")).isNull(); // no letter to flip
    }

    @Test
    void repairsCombineInTheFixedOrderAndEachOnlyOnce() {
        assertThat(found("\"the audit found no issue.\"").match()).isEqualTo("NORMALIZED:U+Q+C");
        assertThat(found("the team said fees will fall 20%.").match()).isEqualTo("NORMALIZED:U+P+C");
        assertThat(found("“the team said fees will fall 20%.”").match()).isEqualTo("NORMALIZED:U+Q+P+C");
        assertThat(found("\"Chain upgrade planned.\"").match()).isEqualTo("NORMALIZED:U+Q+P");
        // Fewest repairs first: the exact stage wins when it can.
        assertThat(found("The audit found no issue.").match()).isEqualTo("EXACT");
    }

    @Test
    void aTitleCanBeRepairedAndStaysATitleMatchAtItsOwnOffsets() {
        Evidence e = found("alpha Chain ships version 2.0.");
        assertThat(e.field()).isEqualTo("TITLE");
        assertThat(e.match()).isEqualTo("NORMALIZED:U+P+C");
        assertThat(e.start()).isZero();
        assertThat(e.end()).isEqualTo(TITLE.length());
    }

    // ---------------------------------------------------------------- what must still be rejected

    @Test
    void numbersAreNeverNormalised() {
        assertThat(V.locate("Total supply stays at 102 units.")).isNull(); // NFKC would turn 10² into 102
        assertThat(V.locate("Total supply stays at 10^2 units.")).isNull();
        assertThat(found("Total supply stays at 10² units.").exact()).isTrue();
        assertThat(V.locate("Validators earn 6% yearly... and may stake more.")).isNull();
    }

    @Test
    void paraphrasesPlaceholdersAndFabricatedEvidenceStayRejected() {
        for (String bad : List.of(
            "The team expects fees to drop by one fifth.", // paraphrase of a real passage
            "Fees will fall by 20% according to the team.", // reordered words
            "The audit discovered no problems.", // synonyms
            "The team promised a token burn next month.", // fabricated, plausible
            "N/A", "none", "[evidence]", "<quote from the article>", "See the text above for evidence.", "...", "…", "\"\"",
            "...... ......", "",
            // The document has a run of dots; only the repair stage could match these, and it needs 4 letters or digits.
            "…".repeat(8), "……………… end")) {
            assertThat(V.locate(bad)).as(bad).isNull();
        }
        assertThat(V.locate(null)).isNull();
    }

    @Test
    void aRepairedEvidenceMustStillBeAtLeastEightCharactersAndHoldFourLettersOrDigits() {
        assertThat(V.locate("\"Short.\"")).isNull();
        assertThat(V.locate("“end.”")).isNull();
        assertThat(V.locate("x".repeat(601))).isNull();
        assertThat(V.locate((TEXT.substring(0, 300) + " ").repeat(2))).isNull(); // over 600 characters: rejected before any repair
    }

    @Test
    void passagesJoinedFromDifferentPlacesAreNotAccepted() {
        assertThat(V.locate("Alpha Chain ships version 2.0 ... Partners include Beta Labs and Gamma Fund.")).isNull();
        assertThat(V.locate("Alpha Chain ships version 2.0 … Partners include Beta Labs and Gamma Fund.")).isNull();
        assertThat(V.locate("The audit found no issue. Partners include Beta Labs and Gamma Fund.")).isNull(); // reordered neighbours
        assertThat(V.locate("Partners include Beta Labs. The audit found no issue.")).isNull(); // skipped a sentence
        assertThat(V.locate("\"Partners include Beta Labs.\" \"The audit found no issue.\"")).isNull();
        assertThat(V.locate("Partners include Beta Labs and Gamma Fund. [...] Chain upgrade planned.")).isNull();
        // A real ellipsis in the document is one passage, and matches itself.
        assertThat(found("Validators earn 5% yearly… and may stake more.").exact()).isTrue();
    }

    @Test
    void aRepairNeverLooksOutsideTheChunkTheModelSaw() throws Exception {
        String first = "The audit found no issue in the first part of the report. ";
        String second = "Chain upgrade planned for the second part of the report; Q3 launch. ";
        ExtractionValidator v = new ExtractionValidator("T", first + second, List.of());
        ChunkRef chunk0 = new ChunkRef(0, 0, first.length());
        String claim = answer("Chain upgrade planned for the second part", "Chain upgrade planned for the second part of the report.");
        Result inFirst = v.validate(JSON.readTree(claim), chunk0);
        assertThat(inFirst.claims()).isEmpty();
        assertThat(inFirst.rejections().get(0).reason()).contains("evidence not found");
        Result inSecond = v.validate(JSON.readTree(claim), new ChunkRef(1, first.length(), first.length() + second.length()));
        assertThat(inSecond.claims()).hasSize(1);
        Evidence ev = inSecond.claims().get(0).evidence();
        assertThat(ev.match()).isEqualTo("NORMALIZED:U+P");
        assertThat(ev.start()).isEqualTo(first.length()); // offsets are into the whole document, not the chunk
        assertThat((first + second).substring(ev.start(), ev.end())).isEqualTo(ev.text());
    }

    // ---------------------------------------------------------------- repairs do not weaken the claim checks

    @Test
    void aRepairedEvidenceStillHasToSupportTheClaimsNumbersAndWords() throws Exception {
        // Evidence repairs (trailing full stop), claim text with a number the evidence lacks: rejected by the number check.
        Result number = V.validate(JSON.readTree(answer("Fees will fall 30%", "The team said fees will fall 20%.")));
        assertThat(number.claims()).isEmpty();
        assertThat(number.rejections().get(0).reason()).isEqualTo("number 30 not in evidence");
        // Evidence repairs (first letter), claim text strays from it: rejected by the overlap check.
        Result strays = V.validate(JSON.readTree(answer("Regulators approved a spot exchange traded product", "the audit found no issue.")));
        assertThat(strays.claims()).isEmpty();
        assertThat(strays.rejections().get(0).reason()).contains("strays from its evidence");
        // A faithful claim with repaired evidence is kept; it stores the source passage, flagged as repaired.
        Result ok = V.validate(JSON.readTree(answer("The audit found no issue", "\"the audit found no issue.\"")));
        assertThat(ok.claims()).hasSize(1);
        Evidence ev = ok.claims().get(0).evidence();
        assertThat(ev.text()).isEqualTo("The audit found no issue.");
        assertThat(ev.match()).isEqualTo("NORMALIZED:U+Q+C");
        assertThat(ev.exact()).isFalse();
    }

    @Test
    void anExactAndARepairedCopyOfTheSamePassageAreTheSameClaim() throws Exception {
        ObjectNode a = (ObjectNode) JSON.readTree(answer("The audit found no issue", "The audit found no issue."));
        a.withArray("claims").add(JSON.readTree(answer("The audit found no issue", "\"The audit found no issue.\"")).get("claims").get(0));
        Result r = V.validate(a);
        assertThat(r.claims()).hasSize(1);
        assertThat(r.claims().get(0).evidence().exact()).isTrue(); // the first one, in order
        assertThat(r.rejections()).extracting(ExtractionValidator.Rejection::reason).containsExactly("duplicate of an earlier claim");
    }

    @Test
    void everyRepairedMatchReturnsTheDocumentsOwnTextAtTheReportedOffsets() {
        List<String> evidences = List.of("Layer-2 rollups cut fees by half.", "Validators earn 5% yearly... and may stake more.",
            "Wallets now support staking today.", "\"The audit found no issue.\"", "Chain upgrade planned.", "the audit found no issue.",
            "alpha Chain ships version 2.0.", "Team 👩💻 ships the wallet update today.", "The price rose sharply.",
            "the team said fees will fall 20%.");
        for (String s : evidences) {
            Evidence e = found(s);
            assertThat(e.chunkIndex()).isZero();
            assertThat(e.start()).isGreaterThanOrEqualTo(0);
            assertThat(e.end()).isLessThanOrEqualTo(e.field().equals("TITLE") ? TITLE.length() : TEXT.length());
        }
    }

    static String answer(String claimText, String evidence) throws Exception {
        ObjectNode a = JSON.createObjectNode();
        ObjectNode c = a.putArray("claims").addObject();
        c.put("text", claimText).put("type", "FACT").put("category", "DEVELOPMENT").putArray("coins");
        c.putNull("attributed_to").putNull("time_reference");
        c.put("evidence", evidence).put("model_confidence", "HIGH");
        a.putArray("sentiment");
        a.putArray("ambiguous_coins");
        return JSON.writeValueAsString(a);
    }
}
