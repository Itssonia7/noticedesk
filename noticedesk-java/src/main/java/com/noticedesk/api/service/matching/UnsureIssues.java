package com.noticedesk.api.service.matching;

import com.noticedesk.api.agent.IssueMatchingAgent;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import com.noticedesk.api.agent.IssueMatchingAgent.UnsureCandidate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Wording and check entries for an issue the matcher answered {@code unsure} (phase A4): two or three shown cards fit
 * and the notice does not state the fact that decides between them. Such an issue is never written (no template fill,
 * no writer call): the reply carries a marked gap, the partner note lists the candidates and the deciding facts, and one
 * blocking finding per issue stays open until a CA has written the reply for it (or an admin overrides).
 */
public final class UnsureIssues {

    private UnsureIssues() {}

    /** Check name of the blocking finding, one per unsure issue ({@link DraftCheckService#unsureResolvedCheck}). */
    public static final String CHECK_UNSURE_RESOLVED = "CHECK_UNSURE_RESOLVED";
    /** Check context key: the unsure issues of the draft (re-checked when the text is edited). */
    public static final String CTX_UNSURE_ISSUES = "unsure_issues";

    /** Keys of an unsure entry (pipeline, check context, finding details). */
    public static final String U_ISSUE_NO = "issue_no";
    public static final String U_CANDIDATES = "candidates";
    public static final String U_DECIDING_FACTS = "deciding_facts";
    public static final String U_MARKER = "marker";

    /** What the marker and the note say when the matcher named no deciding fact. */
    static final String NO_DECIDING_FACT = "the system named no deciding fact; compare each candidate's decisive facts with the client's file";

    /** "NDK-088 and NDK-095" / "NDK-1, NDK-2 and NDK-3". */
    public static String joinIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) return "";
        if (ids.size() == 1) return ids.get(0);
        return String.join(", ", ids.subList(0, ids.size() - 1)) + " and " + ids.get(ids.size() - 1);
    }

    /** The deciding facts joined for one line ("Q1; Q2"), or {@link #NO_DECIDING_FACT}. */
    public static String decidingText(MatchedIssue issue) {
        List<String> facts = new ArrayList<>();
        for (String f : issue.decidingFacts()) {
            String t = f == null ? "" : f.replaceAll("\\s+", " ").trim();
            if (!t.isEmpty()) facts.add(t);
        }
        return facts.isEmpty() ? NO_DECIDING_FACT : String.join("; ", facts);
    }

    /**
     * The marked gap of an unsure issue in the existing [[MISSING]] convention: "[[MISSING: reply to Issue 3 — awaiting CA
     * choice between NDK-088 and NDK-095. To decide: Was the credit reversed before the notice was issued?]]". Square
     * brackets in the matcher's text are turned into round ones so the marker stays one marker; angle brackets are dropped
     * (no markup from the model reaches the reply).
     */
    public static String marker(MatchedIssue issue) {
        String text = "reply to Issue " + issue.issueNo() + " — awaiting CA choice between " + joinIds(issue.candidateIds())
                + ". To decide: " + decidingText(issue);
        return "[[MISSING: " + text.replace('[', '(').replace(']', ')').replaceAll("[<>]", " ") + "]]";
    }

    /** The Section 01 line of an unsure issue: the reply is awaited. */
    public static String summaryLine(MatchedIssue issue) {
        return "Reply awaited: a CA is to choose between " + joinIds(issue.candidateIds())
                + " (see the marked gap at para {{ref:ISSUE-" + issue.issueNo() + "}}).";
    }

    /** "NDK-088 (title): reason [ready draft not valid: why]" for the partner note and the finding. */
    public static String candidateText(UnsureCandidate c, Map<String, String> titles, boolean withReason) {
        StringBuilder sb = new StringBuilder(c.cardId());
        String title = titles != null ? titles.get(c.cardId()) : null;
        if (title != null && !title.isBlank()) sb.append(" (").append(title.trim()).append(")");
        if (withReason && !c.reason().isBlank()) sb.append(": ").append(c.reason());
        if (!c.usable()) sb.append(" [ready draft not valid: ").append(c.readyDraftNotValid()).append("]");
        return sb.toString();
    }

    /** The partner note's detail for an unsure issue: the candidates with their reasons and the deciding facts. */
    public static String partnerDetail(MatchedIssue issue, Map<String, String> titles) {
        List<String> parts = new ArrayList<>();
        for (UnsureCandidate c : issue.candidates()) parts.add(candidateText(c, titles, true));
        return "Candidates: " + String.join("; ", parts) + ". To decide: " + decidingText(issue) + ".";
    }

    /** "Matched: a. Partial: b. Unsure: c. No entry: d. Uncovered: e." over the matcher's issues and the uncovered objections. */
    public static String countsLine(List<MatchedIssue> issues, int uncovered) {
        int full = 0, partial = 0, unsure = 0, none = 0;
        for (MatchedIssue i : issues != null ? issues : List.<MatchedIssue>of()) {
            String s = i.status() == null ? "" : i.status().toLowerCase(Locale.ROOT);
            switch (s) {
                case IssueMatchingAgent.STATUS_FULL -> full++;
                case IssueMatchingAgent.STATUS_PARTIAL -> partial++;
                case IssueMatchingAgent.STATUS_UNSURE -> unsure++;
                default -> none++;
            }
        }
        return "Matched: " + full + ". Partial: " + partial + ". Unsure: " + unsure + ". No entry: " + none + ". Uncovered: " + uncovered + ".";
    }

    /**
     * The check / context entry of an unsure issue: issue number, candidates (id, title, reason, and why the ready draft is
     * not valid when so), deciding facts and the marker.
     */
    public static Map<String, Object> entry(MatchedIssue issue, Map<String, String> titles) {
        List<Map<String, Object>> cands = new ArrayList<>();
        for (UnsureCandidate c : issue.candidates()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("card_id", c.cardId());
            String title = titles != null ? titles.get(c.cardId()) : null;
            if (title != null && !title.isBlank()) m.put("title", title.trim());
            m.put("reason", c.reason());
            if (!c.usable()) m.put("ready_draft_not_valid", c.readyDraftNotValid());
            cands.add(m);
        }
        Map<String, Object> e = new LinkedHashMap<>();
        e.put(U_ISSUE_NO, issue.issueNo());
        e.put(U_CANDIDATES, cands);
        e.put(U_DECIDING_FACTS, issue.decidingFacts());
        e.put(U_MARKER, marker(issue));
        return e;
    }
}
