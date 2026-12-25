package com.noticedesk.api.matching;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.noticedesk.api.agent.IssueMatchingAgent;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchingResult;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.service.llm.ApiUsageLogService.UsageCall;
import com.noticedesk.api.testsupport.LiveRunGuard;
import com.noticedesk.api.testsupport.RunCostLedger;
import com.noticedesk.api.testsupport.TestAppProperties;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Offline: the eval runner's side-by-side run of one notice set under two matching prompts ({@code MATCHING_EVAL_PROMPTS}).
 * The matcher is a fake whose answer depends on the prompt set at call time, and whose "calls" are recorded in the cost
 * ledger with an invented price; no model, no network, no database. Invented notices and card ids.
 */
class MatchingEvalPromptComparisonTest {

    private static final ObjectMapper OM = new ObjectMapper();

    // ------------------------------------------------------------------ prompts and estimate

    @Test
    void promptNames_areNormalised_andAnUnknownOrRepeatedNameIsRefused() {
        assertEquals(List.of("issue_matching_v3", "issue_matching_v4"), MatchingEvalComparison.parsePrompts("v3, issue_matching_v4", null));
        assertEquals(List.of("issue_matching_v4"), MatchingEvalComparison.parsePrompts(null, "issue_matching_v4"));
        assertEquals(List.of("issue_matching_v3"), MatchingEvalComparison.parsePrompts(" ", "v3"));
        assertEquals(List.of("issue_matching_v4"), MatchingEvalComparison.parsePrompts(null, null));
        var unknown = assertThrows(IllegalArgumentException.class, () -> MatchingEvalComparison.parsePrompts("issue_matching_v9", null));
        assertTrue(unknown.getMessage().startsWith("REFUSED: unknown matching prompt 'issue_matching_v9'"), unknown.getMessage());
        var twice = assertThrows(IllegalArgumentException.class, () -> MatchingEvalComparison.parsePrompts("v4,issue_matching_v4", null));
        assertTrue(twice.getMessage().contains("listed twice"), twice.getMessage());
    }

    @Test
    void theEstimate_countsEveryNoticeUnderEveryPrompt_andIsBoundedByTheRunCap() {
        var e = MatchingEvalComparison.estimate(5, 2, true, new BigDecimal("50"), new BigDecimal("30"));
        assertEquals(10, e.runs());
        assertEquals(20, e.minCalls(), "matching + title pass per run");
        assertEquals(40, e.maxCalls(), "each with its retry");
        assertEquals(0, new BigDecimal("50").compareTo(e.worstCaseInr()));
        var small = MatchingEvalComparison.estimate(1, 2, false, new BigDecimal("500"), new BigDecimal("30"));
        assertEquals(2, small.minCalls());
        assertEquals(4, small.maxCalls());
        assertEquals(0, new BigDecimal("60").compareTo(small.worstCaseInr()), "two runs times the notice cap is below the run cap");
        assertEquals("Estimated calls before the first call: 1 notice(s) x 2 prompt(s) = 2 matching run(s); billed calls at least 2, "
                + "at most 4 (with retries) | spend at most INR 60 (run cap INR 500 across all prompts, notice cap INR 30)",
                small.line(new BigDecimal("500"), new BigDecimal("30")));
    }

    // ------------------------------------------------------------------ rows from summaries

    private static ObjectNode notice(String id, int expected, int correct, int wrong, int among, int notAmong, int uncovered, String cost, long tokens) {
        ObjectNode n = OM.createObjectNode();
        n.put("notice_id", id);
        n.put("issues_expected", expected);
        n.put("issues_correct_primary", correct);
        n.put("issues_wrong", wrong);
        n.put("issues_unsure_expected_among_candidates", among);
        n.put("issues_unsure_expected_not_among_candidates", notAmong);
        n.put("objections_by_code", expected);
        n.put("objections_uncovered", uncovered);
        n.put("cost_inr", Double.parseDouble(cost));
        n.put("billed_tokens", tokens);
        return n;
    }

    private static ObjectNode set(String cost, ObjectNode... notices) {
        ObjectNode s = OM.createObjectNode();
        s.put("total_cost_inr", Double.parseDouble(cost));
        var arr = s.putArray("notices");
        for (ObjectNode n : notices) arr.add(n);
        return s;
    }

    @Test
    void rows_perNoticeThenTotals_withNotRunForANoticeAPromptDidNotReach() {
        Map<String, Map<String, ObjectNode>> summaries = new LinkedHashMap<>();
        summaries.put("issue_matching_v3", Map.of("private", set("7.5",
                notice("syn_a", 3, 2, 1, 0, 0, 1, "3.5", 1000), notice("syn_b", 1, 1, 0, 0, 0, 0, "4", 2000))));
        summaries.put("issue_matching_v4", Map.of("private", set("2.25",
                notice("syn_a", 3, 2, 0, 1, 0, 0, "2.25", 1500))));

        List<MatchingEvalComparison.Row> rows = MatchingEvalComparison.rows(summaries);
        assertEquals(6, rows.size(), "two notices x two prompts, then two totals");
        assertEquals("syn_a", rows.get(0).noticeId());
        assertEquals("issue_matching_v3", rows.get(0).prompt());
        assertEquals("issue_matching_v4", rows.get(1).prompt());
        assertEquals(1, rows.get(1).unsureAmong());
        assertEquals(MatchingEvalComparison.STATUS_NOT_RUN, rows.get(3).status());
        assertEquals("syn_b", rows.get(3).noticeId());

        var totalV3 = rows.get(4);
        assertEquals(MatchingEvalComparison.TOTAL, totalV3.noticeId());
        assertEquals(4, totalV3.expected());
        assertEquals(3, totalV3.correct());
        assertEquals(1, totalV3.confidentWrong());
        assertEquals(1, totalV3.objectionsUncovered());
        assertEquals(3000, totalV3.tokens());
        assertEquals(0, new BigDecimal("7.5").compareTo(totalV3.costInr()));
        var totalV4 = rows.get(5);
        assertEquals(1, totalV4.unsureAmong());
        assertEquals(0, totalV4.confidentWrong());

        String md = MatchingEvalComparison.markdown(rows);
        String[] lines = md.split("\n");
        assertEquals(2 + 6, lines.length);
        assertEquals("| set | notice | prompt | status | expected | correct | confident_wrong | unsure_expected_among_candidates | "
                + "unsure_expected_not_among_candidates | right_card_only_in_alternates | missed | extra | objections_by_code | "
                + "objections_uncovered | cost_inr | tokens |", lines[0]);
        assertEquals("| private | syn_a | issue_matching_v4 | ok | 3 | 2 | 0 | 1 | 0 | 0 | 0 | 0 | 3 | 0 | 2.2500 | 1500 |", lines[3]);
        assertEquals("| private | TOTAL | issue_matching_v3 | ok | 4 | 3 | 1 | 0 | 0 | 0 | 0 | 0 | 4 | 1 | 7.5000 | 3000 |", lines[6]);
        // a script can split every row into the same number of cells as the header
        for (int i = 2; i < lines.length; i++) {
            assertEquals(MatchingEvalComparison.COLUMNS.size(), lines[i].substring(2, lines[i].length() - 2).split(" \\| ").length, lines[i]);
        }

        JsonNode json = MatchingEvalComparison.json(rows, OM);
        assertEquals(6, json.size());
        assertEquals("not_run", json.get(3).path("status").asText());
        assertEquals(1, json.get(1).path("unsure_expected_among_candidates").asInt());
        assertEquals(7.5, json.get(4).path("cost_inr").asDouble(), 1e-9);
    }

    // ------------------------------------------------------------------ the run, end to end with a fake matcher

    private static Resource noticeJson(String id) {
        String json = """
                {"notice_id": "%s", "document_type": "scn_73",
                 "full_ocr_text": %s,
                 "answer_key": {"expected_issues": 2, "expected_objections": 3, "issues": [
                   {"issue_no": 1, "status": "full", "card_ids": ["TST-101"]},
                   {"issue_no": 2, "status": "full", "card_ids": ["TST-102", "TST-112"]}]}}
                """.formatted(id, quoted(MatchingEvalObjectionsTest.THREE_OBJECTIONS));
        return new ByteArrayResource(json.getBytes(StandardCharsets.UTF_8));
    }

    private static String quoted(String s) {
        try {
            return OM.writeValueAsString(s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static MatchedIssue confident(int no, String card, String para) {
        return new MatchedIssue(no, "full", "demand", List.of(card), List.of(), "w", List.of(), Map.of(), List.of(para), List.of());
    }

    private static MatchedIssue unsure(int no, String para, String... cands) {
        List<IssueMatchingAgent.UnsureCandidate> c = new ArrayList<>();
        for (String id : cands) c.add(new IssueMatchingAgent.UnsureCandidate(id, "r", null));
        return new MatchedIssue(no, "unsure", "demand", List.of(), List.of(), "w", List.of(), Map.of(), List.of(para), List.of(),
                List.of(), null, c, List.of("Which?"));
    }

    /** The result of a fake two-prompt run: the run JSON, everything printed, the ledger and the prompt at each call. */
    record FakeRun(ObjectNode run, String out, RunCostLedger ledger, List<String> promptAtCall, AppProperties props) {}

    /** Runs the two invented notices under v3 then v4 with a fake matcher (4 INR a call) and the given run cap. */
    static FakeRun fakeRun(String runCapInr) throws Exception {
        AppProperties props = TestAppProperties.fromApplicationYml();
        props.getMatching().setPrompt("issue_matching_v4");
        props.getMatching().getShortlist().setAiTitles(false);

        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream capture = new PrintStream(buf, true, StandardCharsets.UTF_8);
        RunCostLedger ledger = new RunCostLedger(capture);
        List<String> promptAtCall = new ArrayList<>();

        IssueMatchingAgent agent = Mockito.mock(IssueMatchingAgent.class);
        Mockito.when(agent.matchNoticeWithOcrText(Mockito.anyString(), Mockito.anyString(), Mockito.any(), Mockito.any(), Mockito.any()))
                .thenAnswer(inv -> {
                    String prompt = props.getMatching().getPrompt();
                    promptAtCall.add(prompt);
                    // each fake call: 4 INR, 1,000 + 200 + 300 + 500 tokens
                    ledger.record(new UsageCall("matching", 1, "fake", "fake-model", "end_turn", null, 1000, 200, 300, 500,
                            BigDecimal.ONE, new BigDecimal("4")));
                    List<MatchedIssue> issues = "issue_matching_v3".equals(prompt)
                            // v3: issue 1 right, issue 2 a confident wrong sibling; objection 3 dropped
                            ? List.of(confident(1, "TST-101", "2"), confident(2, "TST-199", "3"))
                            // v4: issue 1 right, issue 2 unsure between the right card and a sibling; all three covered
                            : List.of(confident(1, "TST-101", "2"), unsure(2, "3", "TST-199", "TST-102"), confident(3, "TST-103", "4"));
                    return new MatchingResult(null, issues, Map.of(), List.of(), List.of(), "hash", 1000, 500, 200, 300, Map.of());
                });

        LiveRunGuard guard = new LiveRunGuard(Map.of("LIVE_MAX_RUN_COST_INR", runCapInr, "LIVE_MAX_NOTICE_COST_INR", "5")::get);
        List<Resource> notices = List.of(noticeJson("syn_cmp_1"), noticeJson("syn_cmp_2"));

        PrintStream original = System.out;
        PrintStream originalErr = System.err;
        ObjectNode run;
        try {
            System.setOut(capture);
            System.setErr(capture);
            run = new MatchingEvalRunnerTest().runPrompts(List.of("issue_matching_v3", "issue_matching_v4"), props, false, List.of(),
                    notices, agent, ledger, guard);
        } finally {
            System.setOut(original);
            System.setErr(originalErr);
        }
        return new FakeRun(run, buf.toString(StandardCharsets.UTF_8), ledger, promptAtCall, props);
    }

    @Test
    void twoPrompts_oneTable_theRunCapCoversBothPrompts_andTheEstimateComesBeforeTheFirstCall() throws Exception {
        // run cap INR 10: v3 runs both notices (8), v4 runs the first (12 >= 10), its second is not run
        FakeRun fake = fakeRun("10");
        ObjectNode run = fake.run();
        String out = fake.out();
        RunCostLedger ledger = fake.ledger();
        List<String> promptAtCall = fake.promptAtCall();
        AppProperties props = fake.props();

        assertEquals(List.of("issue_matching_v3", "issue_matching_v3", "issue_matching_v4"), promptAtCall);
        assertEquals("issue_matching_v4", props.getMatching().getPrompt(), "the configured prompt is restored after the run");
        assertEquals(3, ledger.size(), "the run cap stopped the run across prompts");
        assertEquals(12.0, run.path("run_cost_inr").asDouble(), 1e-9);

        int estimateAt = out.indexOf("Estimated calls before the first call: 2 notice(s) x 2 prompt(s) = 4 matching run(s); "
                + "billed calls at least 4, at most 8");
        assertTrue(estimateAt >= 0, out);
        assertTrue(estimateAt < out.indexOf("[call]"), "the estimate is printed before the first call");
        assertTrue(out.contains("SAFETY CAP REACHED"), out);

        // per-notice lines
        assertTrue(out.contains("  syn_cmp_1 outcomes: expected=2 correct=1 confident_wrong=1 unsure_expected_among_candidates=0"), out);
        assertTrue(out.contains("  syn_cmp_1 outcomes: expected=2 correct=1 confident_wrong=0 unsure_expected_among_candidates=1"), out);
        assertTrue(out.contains("  syn_cmp_1 objections: by_code=3 (layout heading) covered=2 uncovered=1"), out);
        assertTrue(out.contains("  syn_cmp_1 objections: by_code=3 (layout heading) covered=3 uncovered=0 | key expected_objections=3: match"), out);

        // the comparison table, printed and in the JSON
        assertTrue(out.contains("| private | syn_cmp_1 | issue_matching_v3 | ok | 2 | 1 | 1 | 0 | 0 | 0 | 0 | 0 | 3 | 1 | 4.0000 | 2000 |"), out);
        assertTrue(out.contains("| private | syn_cmp_1 | issue_matching_v4 | ok | 2 | 1 | 0 | 1 | 0 | 0 | 0 | 1 | 3 | 0 | 4.0000 | 2000 |"), out);
        assertTrue(out.contains("| private | syn_cmp_2 | issue_matching_v4 | not_run |"), out);
        assertTrue(out.contains("| private | TOTAL | issue_matching_v3 | ok | 4 | 2 | 2 | 0 | 0 | 0 | 0 | 0 | 6 | 2 | 8.0000 | 4000 |"), out);
        assertTrue(out.contains("| private | TOTAL | issue_matching_v4 | ok | 2 | 1 | 0 | 1 | 0 | 0 | 0 | 1 | 3 | 0 | 4.0000 | 2000 |"), out);

        JsonNode v3 = run.path("prompts").path("issue_matching_v3").path("private");
        assertEquals(2, v3.path("issues_wrong").asInt());
        assertEquals(2, v3.path("objections_uncovered").asInt());
        assertEquals("issue_matching_v3", v3.path("prompt").asText());
        JsonNode v4 = run.path("prompts").path("issue_matching_v4").path("private");
        assertEquals(1, v4.path("issues_unsure_expected_among_candidates").asInt());
        assertEquals(0, v4.path("issues_unsure_expected_not_among_candidates").asInt());
        assertEquals(1, v4.path("objection_counts_matching_key").asInt());
        JsonNode n1 = v4.path("notices").get(0);
        assertEquals(2000, n1.path("billed_tokens").asLong());
        assertEquals(1, n1.path("billed_calls").asInt());
        assertTrue(n1.path("objections_count_matches_key").asBoolean());
        assertEquals(6, run.path("comparison").size(), "2 notices x 2 prompts, then 2 totals");
        assertEquals(8, run.path("estimate").path("max_calls").asInt());

        // the report JSON keeps the old top-level set (first prompt) and adds the prompts and the comparison
        ObjectNode report = new MatchingEvalRunnerTest().reportJson("ts", "fake-model", "private",
                List.of("issue_matching_v3", "issue_matching_v4"), run);
        assertEquals(2, report.path("private").path("issues_wrong").asInt());
        assertTrue(report.path("comparison").isArray());
        assertEquals("issue_matching_v4", report.path("prompt_names").get(1).asText());
        String file = MatchingEvalRunnerTest.comparisonMarkdownFile("ts", "fake-model", List.of("issue_matching_v3", "issue_matching_v4"), run);
        assertTrue(file.startsWith("# Matching evaluation ts\n\nModel: fake-model. Prompts: issue_matching_v3, issue_matching_v4. Run cost: INR 12.0000.\n\n| set |"), file);
        assertFalse(file.contains("Excess input tax credit"), "no notice text in the comparison file");
    }

    /** Per-notice keys of the results JSON that this tool adds (documented in docs/matching-score-tool.md). */
    static final List<String> NOTICE_KEYS = List.of("issues_expected", "issues_correct_primary", "issues_wrong",
            "issues_unsure_expected_among_candidates", "issues_unsure_expected_not_among_candidates", "issues_right_card_in_alternates",
            "issues_missed", "issues_extra", "issues_primary_right_status_wrong", "objections_by_code", "objections_layout",
            "objections_covered", "objections_uncovered", "objections_uncovered_labels", "objections_expected",
            "objections_expected_field", "objections_count_matches_key", "cost_inr", "billed_calls", "billed_tokens");
    /** Per-set keys of the results JSON that this tool adds. */
    static final List<String> SET_KEYS = List.of("prompt", "issues_unsure_expected_among_candidates",
            "issues_unsure_expected_not_among_candidates", "objections_by_code", "objections_covered", "objections_uncovered",
            "notices_with_uncovered_objection", "objection_counts_compared", "objection_counts_matching_key", "total_cost_inr");

    @Test
    void theReportFile_carriesTheOutcomesObjectionsAndComparison_inParseableForm(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        FakeRun fake = fakeRun("100");
        List<String> prompts = List.of("issue_matching_v3", "issue_matching_v4");
        ObjectNode report = new MatchingEvalRunnerTest().reportJson("20261225_120000", "fake-model", "private", prompts, fake.run());
        java.io.File json = dir.resolve("eval_matching_20261225_120000.json").toFile();
        OM.writerWithDefaultPrettyPrinter().writeValue(json, report);
        JsonNode back = OM.readTree(json);

        for (String top : List.of("timestamp", "model", "sets", "prompt_names", "private", "prompts", "comparison", "estimate", "run_cost_inr")) {
            assertTrue(back.has(top), "top-level key " + top);
        }
        for (String prompt : prompts) {
            JsonNode set = back.path("prompts").path(prompt).path("private");
            for (String k : SET_KEYS) assertTrue(set.has(k), prompt + " set key " + k);
            assertEquals(2, set.path("notices").size());
            for (JsonNode n : set.path("notices")) for (String k : NOTICE_KEYS) assertTrue(n.has(k), prompt + " notice key " + k);
        }
        assertEquals(6, back.path("comparison").size());
        for (JsonNode row : back.path("comparison")) {
            for (String c : MatchingEvalComparison.COLUMNS) assertTrue(row.has(c), "comparison column " + c);
        }
        JsonNode totalV4 = back.path("comparison").get(5);
        assertEquals("TOTAL", totalV4.path("notice").asText());
        assertEquals(2, totalV4.path("unsure_expected_among_candidates").asInt());
        assertEquals(0, totalV4.path("objections_uncovered").asInt());
        assertEquals(16.0, back.path("run_cost_inr").asDouble(), 1e-9);

        // the Markdown file: heading, then a table whose every row splits into the header's number of cells
        String md = MatchingEvalRunnerTest.comparisonMarkdownFile("20261225_120000", "fake-model", prompts, fake.run());
        List<String> tableLines = md.lines().filter(l -> l.startsWith("| ")).toList();
        assertEquals(1 + 6, tableLines.size());
        for (String line : tableLines) {
            assertEquals(MatchingEvalComparison.COLUMNS.size(), line.substring(2, line.length() - 2).split(" \\| ").length, line);
        }
        assertFalse(md.contains("Excess input tax credit") || back.toString().contains("Excess input tax credit"),
                "no notice text in the report files");
    }
}
