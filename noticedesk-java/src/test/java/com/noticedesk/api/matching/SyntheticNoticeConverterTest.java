package com.noticedesk.api.matching;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Offline: the local PDF + answer key to notice JSON converter. Invented notice text, invented card ids, a PDF made in
 * the test; files only under a temporary folder outside any git tree. No model call.
 */
class SyntheticNoticeConverterTest {

    private static final ObjectMapper OM = new ObjectMapper();

    static final String KEY_MD = """
            # Answer key: invented three-issue notice

            notice_id: syn_multi_03
            document_type: scn_73
            expected_objections: 3
            para_count: 5

            | Issue | Status | Expected card | Acceptable alternative | Notice paras | Note |
            |---|---|---|---|---|---|
            | 1 | full | TST-101 | TST-111 | 2 | the main ground |
            | 2 | partial | `TST-102` | — | 3 | part fits |
            | 3 | none | — | | 4 | no card in the catalogue for this ground |
            """;

    @Test
    void theMarkdownKey_becomesTheRunnersAnswerKey() {
        var key = SyntheticNoticeConverter.parseMarkdownKey(KEY_MD, OM);
        assertEquals("syn_multi_03", key.noticeId());
        assertEquals("scn_73", key.documentType());
        JsonNode k = key.answerKey();
        assertEquals(3, k.path("expected_issues").asInt());
        assertEquals(3, k.path("expected_objections").asInt());
        assertEquals(5, k.path("para_count").asInt());
        assertEquals(3, k.path("issues").size());
        JsonNode i1 = k.path("issues").get(0);
        assertEquals(1, i1.path("issue_no").asInt());
        assertEquals("full", i1.path("status").asText());
        assertEquals("[\"TST-101\",\"TST-111\"]", i1.path("card_ids").toString(), "expected card first, the acceptable alternative after");
        assertEquals("[\"2\"]", i1.path("notice_paras").toString());
        assertEquals("[\"TST-102\"]", k.path("issues").get(1).path("card_ids").toString());
        JsonNode i3 = k.path("issues").get(2);
        assertEquals("none", i3.path("status").asText());
        assertEquals(0, i3.path("card_ids").size(), "an issue with no card");
    }

    @Test
    void theAcceptableAlternative_scoresAsCorrect_andTheNoCardIssueNeedsStatusNone() {
        var key = SyntheticNoticeConverter.parseMarkdownKey(KEY_MD, OM).answerKey();
        List<MatchedIssue> got = List.of(
                new MatchedIssue(1, "full", "demand", List.of("TST-111"), List.of(), "w", List.of(), Map.of(), List.of("2"), List.of()),
                new MatchedIssue(2, "partial", "demand", List.of("TST-102"), List.of(), "w", List.of(), Map.of(), List.of("3"), List.of()),
                new MatchedIssue(3, "none", "demand", List.of(), List.of(), "w", List.of(), Map.of(), List.of("4"), List.of()));
        var score = MatchingEvalRunnerTest.scoreCards("syn_multi_03", key, got, true);
        assertEquals(3, score.correct());
        assertTrue(score.allCorrect());
    }

    @Test
    void aKeyThatCannotBeRead_isRefusedWithTheLine() {
        var bad = assertThrows(IllegalArgumentException.class, () -> SyntheticNoticeConverter.parseMarkdownKey("""
                | Issue | Status | Card |
                |---|---|---|
                | 1 | maybe | TST-101 |
                """, OM));
        assertEquals("answer key line 3: status 'maybe' is not full, partial or none", bad.getMessage());
        var noneWithCard = assertThrows(IllegalArgumentException.class, () -> SyntheticNoticeConverter.parseMarkdownKey("""
                | Issue | Status | Card |
                |---|---|---|
                | 1 | none | TST-101 |
                """, OM));
        assertTrue(noneWithCard.getMessage().endsWith("status none takes no card"), noneWithCard.getMessage());
        var fullWithout = assertThrows(IllegalArgumentException.class, () -> SyntheticNoticeConverter.parseMarkdownKey("""
                | Issue | Status | Card |
                |---|---|---|
                | 1 | full | - |
                """, OM));
        assertTrue(fullWithout.getMessage().endsWith("status full needs the expected card"), fullWithout.getMessage());
        assertThrows(IllegalArgumentException.class, () -> SyntheticNoticeConverter.parseMarkdownKey("no table here", OM));
        var noCardColumn = assertThrows(IllegalArgumentException.class, () -> SyntheticNoticeConverter.parseMarkdownKey("""
                | Issue | Status |
                |---|---|
                | 1 | full |
                """, OM));
        assertTrue(noCardColumn.getMessage().contains("needs a Status and a Card column"), noCardColumn.getMessage());
    }

    @Test
    void cardsAndStatuses_areReadLeniently() {
        assertEquals(List.of("TST-101", "TST-102"), SyntheticNoticeConverter.cardList("tst-101 / TST-102"));
        assertEquals(List.of("TST-101", "TST-102"), SyntheticNoticeConverter.cardList("TST-101 or TST-102, TST-101"));
        assertEquals(List.of(), SyntheticNoticeConverter.cardList("—"));
        assertEquals(List.of(), SyntheticNoticeConverter.cardList("None"));
        assertEquals("none", SyntheticNoticeConverter.normaliseStatus("No card"));
        assertEquals("full", SyntheticNoticeConverter.normaliseStatus(" Full "));
        assertNull(SyntheticNoticeConverter.normaliseStatus("unsure"));
        assertEquals("scn_74", SyntheticNoticeConverter.guessDocumentType("SHOW CAUSE NOTICE UNDER SECTION 74(1) OF THE ACT"));
        assertEquals("scn_73", SyntheticNoticeConverter.guessDocumentType("SHOW CAUSE NOTICE UNDER SECTION 73 OF THE ACT"));
        assertEquals("scn_73", SyntheticNoticeConverter.guessDocumentType("NOTICE UNDER SECTION 74A"));
    }

    // ------------------------------------------------------------------ the folder run

    static byte[] pdf(List<String> lines) throws Exception {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.setFont(font, 10);
                float y = 800;
                for (String line : lines) {
                    cs.beginText();
                    cs.newLineAtOffset(40, y);
                    cs.showText(line);
                    cs.endText();
                    y -= 14;
                }
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Test
    void aFolderRun_writesTheNoticeJson_theRunnerCanScoreAndCount(@TempDir Path seed) throws Exception {
        Path in = Files.createDirectories(seed.resolve("synthetic"));
        Files.write(in.resolve("syn_multi_03.pdf"), pdf(MatchingEvalObjectionsTest.THREE_OBJECTIONS.lines().toList()));
        Files.writeString(in.resolve("syn_multi_03.md"), KEY_MD, StandardCharsets.UTF_8);
        Files.write(in.resolve("syn_nokey.pdf"), pdf(List.of("A PDF without an answer key, long enough to count as a text page.")));

        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(buf, true, StandardCharsets.UTF_8);
        assertEquals(1, SyntheticNoticeConverter.convertAll(seed.toFile(), true, false, out));
        String log = buf.toString(StandardCharsets.UTF_8);
        assertTrue(log.contains("syn_multi_03: syn_multi_03.json written | document_type=scn_73 | issues=3"), log);
        assertTrue(log.contains("syn_nokey: skipped (no syn_nokey.md or syn_nokey.answer.json)"), log);
        assertFalse(log.contains("Excess input tax credit"), "no notice text printed");

        File written = seed.resolve("notices/syn_multi_03.json").toFile();
        JsonNode notice = OM.readTree(written);
        assertEquals("syn_multi_03", notice.path("notice_id").asText());
        assertEquals("scn_73", notice.path("document_type").asText());
        assertEquals(3, notice.path("answer_key").path("issues").size());
        String text = notice.path("full_ocr_text").asText();
        assertTrue(text.contains("Objection 3"), text);
        // the runner's code-side count reads the converted text
        var figures = MatchingEvalRunnerTest.objectionFigures(text, List.of(), notice.path("answer_key"));
        assertEquals(3, figures.byCode());
        assertTrue(figures.countMatchesKey());

        // a second run keeps the file unless overwriting is asked for
        buf.reset();
        assertEquals(0, SyntheticNoticeConverter.convertAll(seed.toFile(), true, false, out));
        assertTrue(buf.toString(StandardCharsets.UTF_8).contains("syn_multi_03: skipped (syn_multi_03.json exists"));
        assertEquals(1, SyntheticNoticeConverter.convertAll(seed.toFile(), false, true, out));
    }

    @Test
    void aJsonAnswerKey_isTakenAsIs_andValidated(@TempDir Path seed) throws Exception {
        Path in = Files.createDirectories(seed.resolve("synthetic"));
        Files.write(in.resolve("syn_json_01.pdf"), pdf(MatchingEvalObjectionsTest.THREE_OBJECTIONS.lines().toList()));
        Files.writeString(in.resolve("syn_json_01.answer.json"), """
                {"document_type": "scn_74", "answer_key": {"expected_issues": 1,
                  "issues": [{"issue_no": 1, "status": "full", "card_ids": ["TST-101", "TST-111"]}]}}
                """);
        assertEquals(1, SyntheticNoticeConverter.convertAll(seed.toFile(), false, false, new PrintStream(new ByteArrayOutputStream())));
        JsonNode notice = OM.readTree(seed.resolve("notices/syn_json_01.json").toFile());
        assertEquals("syn_json_01", notice.path("notice_id").asText(), "file name when the key names no notice id");
        assertEquals("scn_74", notice.path("document_type").asText());

        Files.writeString(in.resolve("syn_json_01.answer.json"), """
                {"issues": [{"issue_no": 1, "status": "none", "card_ids": ["TST-101"]}]}
                """);
        assertThrows(IllegalArgumentException.class,
                () -> SyntheticNoticeConverter.convertAll(seed.toFile(), false, true, new PrintStream(new ByteArrayOutputStream())));
    }

    @Test
    void aSeedFolderInsideAGitTree_isRefused(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve(".git"));
        Path seed = Files.createDirectories(root.resolve("private"));
        var e = assertThrows(IllegalStateException.class,
                () -> SyntheticNoticeConverter.convertAll(seed.toFile(), true, false, new PrintStream(new ByteArrayOutputStream())));
        assertTrue(e.getMessage().startsWith("REFUSED: PRIVATE_SEED_DIR is inside a git working tree"), e.getMessage());
    }
}
