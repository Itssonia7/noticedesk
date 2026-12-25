package com.noticedesk.api.matching;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import com.noticedesk.api.service.matching.NoticeObjections;
import com.noticedesk.api.service.matching.ObjectionCoverage;
import com.noticedesk.api.testsupport.SyntheticS73Notice;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Offline: the eval runner's objection figures, computed with the pipeline's own code-side count and coverage
 * ({@link NoticeObjections} / {@link ObjectionCoverage}). Invented notice text and fake matcher answers; no model.
 */
class MatchingEvalObjectionsTest {

    private static final ObjectMapper OM = new ObjectMapper();

    /** An invented three-objection notice (no real party, no identifiers). */
    static final String THREE_OBJECTIONS = """
            SHOW CAUSE NOTICE UNDER SECTION 73
            1. The records of the noticee for the period 2021-22 were examined.
            2. Objection 1: Excess input tax credit availed. The noticee availed credit of Rs. 1,00,000 in excess of the
               credit reflected in the auto-generated statement.
            3. Objection 2: Short payment of tax on outward supplies. Tax of Rs. 50,000 was not paid on supplies shown in
               the outward return.
            4. Objection 3: Late fee for delayed returns. Late fee of Rs. 5,000 is payable for the returns filed late.
            5. Now therefore the noticee is called upon to show cause why the amounts above should not be demanded.
            """;

    static MatchedIssue issue(int no, String status, String card, String... paras) {
        return new MatchedIssue(no, status, "demand", card == null ? List.of() : List.of(card), List.of(), "w", List.of(), Map.of(),
                List.of(paras), List.of());
    }

    @Test
    void theCodeCountsTheObjections_andTheDroppedOneIsUncovered() throws Exception {
        JsonNode key = OM.readTree("{\"expected_issues\": 3, \"expected_objections\": 3, \"issues\": []}");
        var figures = MatchingEvalRunnerTest.objectionFigures(THREE_OBJECTIONS,
                List.of(issue(1, "full", "TST-101", "2"), issue(2, "partial", "TST-102", "3")), key);
        assertEquals(3, figures.byCode());
        assertEquals(NoticeObjections.SOURCE_HEADING, figures.layout());
        assertEquals(2, figures.covered());
        assertEquals(1, figures.uncovered());
        assertEquals(1, figures.uncoveredLabels().size());
        assertTrue(figures.uncoveredLabels().get(0).contains("3"), figures.uncoveredLabels().toString());
        assertEquals(3, figures.expected());
        assertEquals("expected_objections", figures.expectedField());
        assertTrue(figures.countMatchesKey());
        String line = MatchingEvalRunnerTest.objectionsLine("syn_o1", figures);
        assertTrue(line.startsWith("  syn_o1 objections: by_code=3 (layout heading) covered=2 uncovered=1 ["), line);
        assertTrue(line.endsWith("| key expected_objections=3: match"), line);
        assertFalse(line.contains("Late fee for delayed"), "no title or notice text in the line: " + line);
    }

    @Test
    void anUnsureIssueCoversItsObjectionByParagraph_likeAnyOtherIssue() {
        MatchedIssue unsure = new MatchedIssue(3, "unsure", "demand", List.of(), List.of(), "w", List.of(), Map.of(), List.of("4"),
                List.of(), List.of(), null, List.of(new com.noticedesk.api.agent.IssueMatchingAgent.UnsureCandidate("TST-103", "r", null),
                new com.noticedesk.api.agent.IssueMatchingAgent.UnsureCandidate("TST-104", "r", null)), List.of());
        var figures = MatchingEvalRunnerTest.objectionFigures(THREE_OBJECTIONS,
                List.of(issue(1, "full", "TST-101", "2"), issue(2, "full", "TST-102", "3"), unsure), null);
        assertEquals(3, figures.covered());
        assertEquals(0, figures.uncovered());
        assertNull(figures.expected());
        assertNull(figures.countMatchesKey());
        assertTrue(MatchingEvalRunnerTest.objectionsLine("n", figures).endsWith("| key gives no count"));
    }

    @Test
    void withoutExpectedObjections_theKeysIssueCountIsUsed_andADifferenceIsShown() throws Exception {
        JsonNode key = OM.readTree("{\"expected_issues\": 4, \"issues\": []}");
        var figures = MatchingEvalRunnerTest.objectionFigures(THREE_OBJECTIONS, List.of(), key);
        assertEquals(0, figures.covered());
        assertEquals(3, figures.uncovered());
        assertEquals("expected_issues", figures.expectedField());
        assertFalse(figures.countMatchesKey());
        assertTrue(MatchingEvalRunnerTest.objectionsLine("n", figures).endsWith("| key expected_issues=4: DIFFERS"));
    }

    @Test
    void sameFiguresAsThePipelinesCheck_onTheA3SyntheticNotice() {
        // the A3 fixture: the seven matcher issues never cite paragraph 8 (Objection 7, penalty)
        String text = SyntheticS73Notice.text();
        List<MatchedIssue> issues = SyntheticS73Notice.issues();
        var figures = MatchingEvalRunnerTest.objectionFigures(text, issues, null);
        ObjectionCoverage.Result direct = ObjectionCoverage.check(NoticeObjections.read(text), issues, text);
        assertEquals(direct.count(), figures.byCode());
        assertEquals(direct.uncovered().size(), figures.uncovered());
        assertEquals(7, figures.byCode());
        assertEquals(1, figures.uncovered());
        assertTrue(figures.uncoveredLabels().get(0).contains("7"), figures.uncoveredLabels().toString());
    }

    @Test
    void aNoticeTheCodeCannotCount_givesZeroes() {
        var figures = MatchingEvalRunnerTest.objectionFigures("A letter with no numbered objections at all.", List.of(), null);
        assertEquals(0, figures.byCode());
        assertEquals(0, figures.uncovered());
        assertEquals(NoticeObjections.LAYOUT_NONE, figures.layout());
    }
}
