package com.noticedesk.api.matching;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.noticedesk.api.agent.IssueMatchingAgent;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The matching eval runner's comparison of one notice set run under one or more matching prompts
 * ({@code MATCHING_EVAL_PROMPTS}): one row per notice and prompt, then one total row per set and prompt, as a Markdown
 * table (for a person; every row is one line of {@code |}-separated cells, so a script can split it) and as JSON rows in
 * the results file. Built only from the per-set summaries {@link MatchingEvalRunnerTest#evaluateSet} returns: notice ids
 * and numbers, never notice text or the model's reasons. Also the prompt list and the call estimate printed before the
 * first call.
 */
final class MatchingEvalComparison {

    private MatchingEvalComparison() {}

    static final String STATUS_OK = "ok";
    static final String STATUS_ERROR = "error";
    static final String STATUS_NOT_RUN = "not_run";
    static final String TOTAL = "TOTAL";

    /** One line of the comparison: a notice under one prompt, or (noticeId {@link #TOTAL}) a set under one prompt. */
    record Row(String set, String noticeId, String prompt, String status, int expected, int correct, int confidentWrong,
               int unsureAmong, int unsureNotAmong, int altOnly, int missed, int extra, int objectionsByCode,
               int objectionsUncovered, BigDecimal costInr, long tokens) {}

    static final List<String> COLUMNS = List.of("set", "notice", "prompt", "status", "expected", "correct", "confident_wrong",
            "unsure_expected_among_candidates", "unsure_expected_not_among_candidates", "right_card_only_in_alternates", "missed",
            "extra", "objections_by_code", "objections_uncovered", "cost_inr", "tokens");

    // ------------------------------------------------------------------ prompts

    /**
     * The prompt names of a run: {@code MATCHING_EVAL_PROMPTS} (comma-separated), else the one prompt in use
     * ({@code fallback}, from {@code MATCHING_PROMPT} / application.yml). Each name is normalised to its file name
     * ({@code v3} → {@code issue_matching_v3}). Refused (IllegalArgumentException, before any call) for a name the matcher
     * does not know, since the matcher itself would fall back to v4 with only a warning, and for a name given twice.
     */
    static List<String> parsePrompts(String csv, String fallback) {
        List<String> raw = new ArrayList<>();
        if (csv != null && !csv.isBlank()) {
            for (String p : csv.split(",")) if (!p.isBlank()) raw.add(p.trim());
        }
        if (raw.isEmpty()) raw.add(fallback == null || fallback.isBlank() ? IssueMatchingAgent.PROMPT_FILE_V4 : fallback.trim());
        Set<String> out = new LinkedHashSet<>();
        for (String p : raw) {
            String n = normalise(p);
            if (n == null) {
                throw new IllegalArgumentException("REFUSED: unknown matching prompt '" + p + "' in MATCHING_EVAL_PROMPTS (known: "
                        + IssueMatchingAgent.PROMPT_FILE + ", " + IssueMatchingAgent.PROMPT_FILE_V4 + ")");
            }
            if (!out.add(n)) throw new IllegalArgumentException("REFUSED: matching prompt '" + n + "' is listed twice in MATCHING_EVAL_PROMPTS");
        }
        return List.copyOf(out);
    }

    private static String normalise(String p) {
        String c = p.trim().toLowerCase(Locale.ROOT);
        if (c.equals(IssueMatchingAgent.PROMPT_FILE) || c.equals("v3")) return IssueMatchingAgent.PROMPT_FILE;
        if (c.equals(IssueMatchingAgent.PROMPT_FILE_V4) || c.equals("v4")) return IssueMatchingAgent.PROMPT_FILE_V4;
        return null;
    }

    // ------------------------------------------------------------------ estimate

    /**
     * The calls a run may make. Per notice and prompt: the matching call, and one more when its first answer is unusable
     * (the matcher's retry); with the AI title pass on, its call and its one retry. {@code worstCaseInr} is the most the run
     * may spend: the run cap, or fewer runs times the notice cap when that is smaller.
     */
    record Estimate(int notices, int prompts, int runs, int minCalls, int maxCalls, BigDecimal worstCaseInr) {
        String line(BigDecimal runCap, BigDecimal noticeCap) {
            return "Estimated calls before the first call: " + notices + " notice(s) x " + prompts + " prompt(s) = " + runs
                    + " matching run(s); billed calls at least " + minCalls + ", at most " + maxCalls
                    + " (with retries) | spend at most INR " + worstCaseInr.toPlainString() + " (run cap INR " + runCap.toPlainString()
                    + " across all prompts, notice cap INR " + noticeCap.toPlainString() + ")";
        }
    }

    static Estimate estimate(int notices, int prompts, boolean titlePass, BigDecimal runCap, BigDecimal noticeCap) {
        int runs = notices * prompts;
        int min = runs * (1 + (titlePass ? 1 : 0));
        int max = runs * (2 + (titlePass ? 2 : 0));
        BigDecimal byNotice = noticeCap.multiply(BigDecimal.valueOf(runs));
        return new Estimate(notices, prompts, runs, min, max, runs == 0 ? BigDecimal.ZERO : runCap.min(byNotice));
    }

    // ------------------------------------------------------------------ rows

    /**
     * The comparison rows from {@code summaries}: prompt name → set name → the set's summary. Notices are listed in the
     * order they first appear (any prompt), each followed by one row per prompt in the run's order; a notice a prompt did
     * not reach (cost cap, abort) is {@link #STATUS_NOT_RUN}. Then one {@link #TOTAL} row per set and prompt: the sums of
     * that prompt's notice rows, and the set's whole cost (failed calls included).
     */
    static List<Row> rows(Map<String, Map<String, ObjectNode>> summaries) {
        List<String> prompts = new ArrayList<>(summaries.keySet());
        Map<String, Map<String, Set<String>>> order = new LinkedHashMap<>(); // set -> notice ids in order (as keys)
        Map<String, JsonNode> byKey = new LinkedHashMap<>();
        for (String prompt : prompts) {
            for (Map.Entry<String, ObjectNode> e : summaries.get(prompt).entrySet()) {
                if (e.getValue() == null) continue;
                String set = e.getKey();
                Map<String, Set<String>> setOrder = order.computeIfAbsent(set, k -> new LinkedHashMap<>());
                for (JsonNode n : e.getValue().path("notices")) {
                    String id = n.path("notice_id").asText();
                    setOrder.computeIfAbsent(id, k -> new LinkedHashSet<>());
                    byKey.put(set + "\u0000" + id + "\u0000" + prompt, n);
                }
            }
        }
        List<Row> rows = new ArrayList<>();
        for (Map.Entry<String, Map<String, Set<String>>> s : order.entrySet()) {
            String set = s.getKey();
            for (String id : s.getValue().keySet()) {
                for (String prompt : prompts) {
                    JsonNode n = byKey.get(set + "\u0000" + id + "\u0000" + prompt);
                    rows.add(n == null ? notRun(set, id, prompt) : noticeRow(set, prompt, n));
                }
            }
            for (String prompt : prompts) {
                ObjectNode summary = summaries.get(prompt).get(set);
                rows.add(totalRow(set, prompt, summary, rows));
            }
        }
        return rows;
    }

    private static Row notRun(String set, String id, String prompt) {
        return new Row(set, id, prompt, STATUS_NOT_RUN, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, BigDecimal.ZERO, 0);
    }

    private static Row noticeRow(String set, String prompt, JsonNode n) {
        boolean error = n.path("error").asBoolean(false);
        return new Row(set, n.path("notice_id").asText(), prompt, error ? STATUS_ERROR : STATUS_OK,
                n.path("issues_expected").asInt(), n.path("issues_correct_primary").asInt(), n.path("issues_wrong").asInt(),
                n.path("issues_unsure_expected_among_candidates").asInt(), n.path("issues_unsure_expected_not_among_candidates").asInt(),
                n.path("issues_right_card_in_alternates").asInt(), n.path("issues_missed").asInt(), n.path("issues_extra").asInt(),
                n.path("objections_by_code").asInt(), n.path("objections_uncovered").asInt(),
                decimal(n.path("cost_inr")), n.path("billed_tokens").asLong());
    }

    private static Row totalRow(String set, String prompt, ObjectNode summary, List<Row> rows) {
        int expected = 0, correct = 0, wrong = 0, among = 0, notAmong = 0, alt = 0, missed = 0, extra = 0, byCode = 0, uncovered = 0;
        long tokens = 0;
        BigDecimal cost = BigDecimal.ZERO;
        for (Row r : rows) {
            if (!r.set().equals(set) || !r.prompt().equals(prompt) || TOTAL.equals(r.noticeId())) continue;
            expected += r.expected();
            correct += r.correct();
            wrong += r.confidentWrong();
            among += r.unsureAmong();
            notAmong += r.unsureNotAmong();
            alt += r.altOnly();
            missed += r.missed();
            extra += r.extra();
            byCode += r.objectionsByCode();
            uncovered += r.objectionsUncovered();
            tokens += r.tokens();
            cost = cost.add(r.costInr());
        }
        if (summary != null && summary.has("total_cost_inr")) cost = decimal(summary.path("total_cost_inr"));
        return new Row(set, TOTAL, prompt, summary == null ? STATUS_NOT_RUN : STATUS_OK, expected, correct, wrong, among, notAmong,
                alt, missed, extra, byCode, uncovered, cost, tokens);
    }

    private static BigDecimal decimal(JsonNode n) {
        return n == null || n.isMissingNode() || n.isNull() ? BigDecimal.ZERO : new BigDecimal(n.asText("0"));
    }

    // ------------------------------------------------------------------ output

    /** The rows as a Markdown table: a header line, the separator line, one line per row. */
    static String markdown(List<Row> rows) {
        StringBuilder sb = new StringBuilder();
        sb.append("| ").append(String.join(" | ", COLUMNS)).append(" |\n");
        sb.append("|").append("---|".repeat(COLUMNS.size())).append('\n');
        for (Row r : rows) {
            List<String> cells = List.of(r.set(), r.noticeId(), r.prompt(), r.status(), num(r.expected()), num(r.correct()),
                    num(r.confidentWrong()), num(r.unsureAmong()), num(r.unsureNotAmong()), num(r.altOnly()), num(r.missed()),
                    num(r.extra()), num(r.objectionsByCode()), num(r.objectionsUncovered()),
                    r.costInr().setScale(4, RoundingMode.HALF_UP).toPlainString(), Long.toString(r.tokens()));
            sb.append("| ").append(String.join(" | ", cells)).append(" |\n");
        }
        return sb.toString();
    }

    private static String num(int n) {
        return Integer.toString(n);
    }

    /** The rows as JSON objects with the {@link #COLUMNS} names as keys (numbers as numbers). */
    static ArrayNode json(List<Row> rows, ObjectMapper om) {
        ArrayNode out = om.createArrayNode();
        for (Row r : rows) {
            ObjectNode o = out.addObject();
            o.put("set", r.set());
            o.put("notice", r.noticeId());
            o.put("prompt", r.prompt());
            o.put("status", r.status());
            o.put("expected", r.expected());
            o.put("correct", r.correct());
            o.put("confident_wrong", r.confidentWrong());
            o.put("unsure_expected_among_candidates", r.unsureAmong());
            o.put("unsure_expected_not_among_candidates", r.unsureNotAmong());
            o.put("right_card_only_in_alternates", r.altOnly());
            o.put("missed", r.missed());
            o.put("extra", r.extra());
            o.put("objections_by_code", r.objectionsByCode());
            o.put("objections_uncovered", r.objectionsUncovered());
            o.put("cost_inr", r.costInr().setScale(4, RoundingMode.HALF_UP));
            o.put("tokens", r.tokens());
        }
        return out;
    }
}
