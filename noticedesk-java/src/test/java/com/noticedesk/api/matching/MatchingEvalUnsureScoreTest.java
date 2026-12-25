package com.noticedesk.api.matching;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import com.noticedesk.api.agent.IssueMatchingAgent.UnsureCandidate;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Offline: how the eval runner scores an "unsure" answer (prompt v4). Fake matcher answers, invented card ids, no model,
 * no database. An unsure issue is never correct and never a confident wrong card; it is split by whether the expected card
 * is among its candidates.
 */
class MatchingEvalUnsureScoreTest {

    private static final ObjectMapper OM = new ObjectMapper();

    private static JsonNode key(String json) throws Exception {
        return OM.readTree(json);
    }

    static MatchedIssue confident(int no, String status, String primary, String... alternates) {
        return new MatchedIssue(no, status, "demand", primary == null ? List.of() : List.of(primary), List.of(alternates), "w",
                List.of(), Map.of(), List.of(), List.of());
    }

    static MatchedIssue unsure(int no, String... candidates) {
        List<UnsureCandidate> cands = new ArrayList<>();
        for (String c : candidates) cands.add(new UnsureCandidate(c, "might fit", null));
        return new MatchedIssue(no, "unsure", "demand", List.of(), List.of(), "siblings fit", List.of(), Map.of(), List.of(),
                List.of(), List.of(), null, cands, List.of("Was the credit reversed before the notice?"));
    }

    private static final String ONE_FULL = """
            {"expected_issues": 1, "issues": [{"issue_no": 1, "status": "full", "card_ids": ["TST-101"]}]}
            """;

    @Test
    void unsureWithTheExpectedCardAmongCandidates_isItsOwnOutcome_neverCorrectNorWrong() throws Exception {
        var score = MatchingEvalRunnerTest.scoreCards("syn_u1", key(ONE_FULL), List.of(unsure(1, "TST-102", "TST-101")), false);
        assertEquals(1, score.expected());
        assertEquals(0, score.correct());
        assertEquals(0, score.wrongCard(), "an unsure answer is never a confident wrong pick");
        assertEquals(1, score.unsureExpectedAmongCandidates());
        assertEquals(0, score.unsureExpectedNotAmongCandidates());
        assertEquals(1, score.unsure());
        assertEquals(0, score.missed());
        assertEquals(0, score.rightCardInAlternates());
        assertFalse(score.allCorrect());
        assertEquals("full [TST-101] [" + MatchingEvalRunnerTest.KIND_UNSURE_AMONG_CANDIDATES + "]", score.wrong().get(0).expected());
        assertEquals("demand:unsure[] cand[TST-102, TST-101]", score.wrong().get(0).got());
    }

    @Test
    void unsureWithoutTheExpectedCard_isSeparate_andNotAConfidentWrongPick() throws Exception {
        var score = MatchingEvalRunnerTest.scoreCards("syn_u2", key(ONE_FULL), List.of(unsure(1, "TST-102", "TST-103")), false);
        assertEquals(0, score.correct());
        assertEquals(0, score.wrongCard());
        assertEquals(0, score.unsureExpectedAmongCandidates());
        assertEquals(1, score.unsureExpectedNotAmongCandidates());
        assertEquals(0, score.missed());
        assertTrue(score.wrong().get(0).expected().endsWith("[" + MatchingEvalRunnerTest.KIND_UNSURE_NOT_AMONG_CANDIDATES + "]"));
    }

    @Test
    void anExpectedNoCardIssue_answeredUnsure_isUnsureNotAmongCandidates() throws Exception {
        JsonNode none = key("""
                {"expected_issues": 1, "issues": [{"issue_no": 1, "status": "none", "card_ids": []}]}
                """);
        var score = MatchingEvalRunnerTest.scoreCards("syn_u3", none, List.of(unsure(1, "TST-102", "TST-103")), false);
        assertEquals(0, score.correct());
        assertEquals(1, score.unsureExpectedNotAmongCandidates());
        assertEquals(0, score.wrongCard());
    }

    @Test
    void theUnsureIssueGoesToTheExpectedIssueWhoseCardItNames_notToAnEarlierOne() throws Exception {
        // expected A then B; the one unsure answer names B: B is "unsure among candidates", A is missed
        JsonNode two = key("""
                {"expected_issues": 2, "issues": [
                  {"issue_no": 1, "status": "full", "card_ids": ["TST-201"]},
                  {"issue_no": 2, "status": "full", "card_ids": ["TST-202"]}]}
                """);
        var score = MatchingEvalRunnerTest.scoreCards("syn_u4", two, List.of(unsure(1, "TST-202", "TST-203")), false);
        assertEquals(1, score.unsureExpectedAmongCandidates());
        assertEquals(0, score.unsureExpectedNotAmongCandidates());
        assertEquals(1, score.missed());
        assertEquals(0, score.wrongCard());
        // the details stay in the answer key's order
        assertTrue(score.wrong().get(0).expected().startsWith("full [TST-201] [missed]"), score.wrong().get(0).expected());
        assertTrue(score.wrong().get(1).expected().startsWith("full [TST-202] [unsure"), score.wrong().get(1).expected());
    }

    @Test
    void aMixedNotice_everyOutcomeSeparately() throws Exception {
        // seven expected issues, one of each outcome plus a correct one; then one extra returned issue
        JsonNode seven = key("""
                {"expected_issues": 7, "issues": [
                  {"issue_no": 1, "status": "full", "card_ids": ["TST-301"]},
                  {"issue_no": 2, "status": "full", "card_ids": ["TST-302"]},
                  {"issue_no": 3, "status": "full", "card_ids": ["TST-303"]},
                  {"issue_no": 4, "status": "full", "card_ids": ["TST-304"]},
                  {"issue_no": 5, "status": "partial", "card_ids": ["TST-305"]},
                  {"issue_no": 6, "status": "full", "card_ids": ["TST-306"]},
                  {"issue_no": 7, "status": "full", "card_ids": ["TST-307"]}]}
                """);
        List<MatchedIssue> got = List.of(
                confident(1, "full", "TST-301"),                 // correct
                confident(2, "full", "TST-399"),                 // confident wrong card
                unsure(3, "TST-303", "TST-398"),                 // unsure, expected among candidates
                unsure(4, "TST-397", "TST-396"),                 // unsure, expected not among candidates
                confident(5, "partial", "TST-395", "TST-305"),   // right card only in alternates
                confident(6, "partial", "TST-306"));             // primary right, status wrong
        // issue 7: nothing left -> missed
        var score = MatchingEvalRunnerTest.scoreCards("syn_mix", seven, got, false);
        assertEquals(7, score.expected());
        assertEquals(1, score.correct());
        assertEquals(1, score.wrongCard());
        assertEquals(1, score.unsureExpectedAmongCandidates());
        assertEquals(1, score.unsureExpectedNotAmongCandidates());
        assertEquals(1, score.rightCardInAlternates());
        assertEquals(1, score.primaryRightStatusWrong());
        assertEquals(1, score.missed());
        assertEquals(0, score.extra());
        assertEquals(1 + 1 + 1 + 1 + 1 + 1 + 1, score.correct() + score.wrongCard() + score.unsure() + score.rightCardInAlternates()
                + score.primaryRightStatusWrong() + score.missed(), "every expected issue has exactly one outcome");

        assertEquals("  syn_mix outcomes: expected=7 correct=1 confident_wrong=1 unsure_expected_among_candidates=1 "
                + "unsure_expected_not_among_candidates=1 right_card_only_in_alternates=1 missed=1 extra=0 primary_right_status_wrong=1",
                MatchingEvalRunnerTest.headlineLine("syn_mix", score));

        // an extra unsure answer beyond the expected count is extra, as any other returned issue
        List<MatchedIssue> withExtra = new ArrayList<>(List.of(confident(1, "full", "TST-301")));
        withExtra.add(unsure(2, "TST-390", "TST-391"));
        var extra = MatchingEvalRunnerTest.scoreCards("syn_x", key(ONE_FULL.replace("TST-101", "TST-301")), withExtra, false);
        assertEquals(1, extra.correct());
        assertEquals(1, extra.extra());
        assertEquals(0, extra.unsure());
    }

    @Test
    void aConfidentAnswerIsPreferredForTheAlternatesOutcome_andUnsureNeverTakesIt() throws Exception {
        // an unsure answer that (against the contract) also carries alternates is still scored as unsure
        MatchedIssue odd = new MatchedIssue(1, "unsure", "demand", List.of(), List.of("TST-101"), "w", List.of(), Map.of(),
                List.of(), List.of(), List.of(), null, List.of(new UnsureCandidate("TST-108", "r", null),
                new UnsureCandidate("TST-109", "r", null)), List.of());
        var score = MatchingEvalRunnerTest.scoreCards("syn_odd", key(ONE_FULL), List.of(odd), false);
        assertEquals(0, score.rightCardInAlternates());
        assertEquals(1, score.unsureExpectedNotAmongCandidates());
    }

    @Test
    void theOldScoresAreUnchangedWithoutUnsure() throws Exception {
        var score = MatchingEvalRunnerTest.scoreCards("syn_old", key(ONE_FULL), List.of(confident(1, "full", "TST-999")), false);
        assertEquals(1, score.wrongCard());
        assertEquals(0, score.unsure());
        assertEquals("full [TST-101] [wrong]", score.wrong().get(0).expected());
    }
}
