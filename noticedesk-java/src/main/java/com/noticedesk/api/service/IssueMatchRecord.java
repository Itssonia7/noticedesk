package com.noticedesk.api.service;

import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * One issue of a draft run as stored in {@code issue_matches}: the issue number, its kind (demand / defect /
 * consequential), the notice paragraphs it answers, the match status (full / partial / none, or uncovered for an objection
 * the code found in the notice and no issue covers), the chosen card id(s),
 * the alternate card ids, the matcher's "why", the "not this if" checks, the facts to confirm with the client, the
 * issue flags, the issue facts and which writer produced its section ({@link #WRITER_TEMPLATE},
 * {@link #WRITER_AI_PARTIAL}, {@link #WRITER_AI_NEW_ISSUE} or {@link #WRITER_PARTNER}). An issue with status unsure (phase
 * A4) also carries its candidates (card id, the matcher's one-line reason, and why the card's ready draft is not valid for
 * the notice when so) and the deciding facts, and has no card id.
 *
 * <p>The pipeline builds these on the anonymised text; {@link #mapText} puts the real values back before storing, so
 * no anonymisation placeholder is stored.
 */
public record IssueMatchRecord(int issueNo, String kind, List<String> noticeParas, String status, List<String> cardIds,
                               List<String> alternateCardIds, String why, List<String> notThisIf,
                               List<String> factsToConfirm, List<String> flags, Map<String, Object> facts, String writer,
                               List<com.noticedesk.api.agent.IssueMatchingAgent.UnsureCandidate> candidates, List<String> decidingFacts) {

    /** Filled from the reply template by code (full match with a template). */
    public static final String WRITER_TEMPLATE = "template_code";
    /** A partial match: the template anchors plus text by the partial-drafting writer. */
    public static final String WRITER_AI_PARTIAL = "ai_partial";
    /** No card: the new-issue writer wrote the whole section. */
    public static final String WRITER_AI_NEW_ISSUE = "ai_new_issue";
    /** No writer was called (a defect found by code with no card, no substantive ground, the period missing). */
    public static final String WRITER_PARTNER = "partner";

    public IssueMatchRecord {
        noticeParas = nn(noticeParas);
        cardIds = nn(cardIds);
        alternateCardIds = nn(alternateCardIds);
        notThisIf = nn(notThisIf);
        factsToConfirm = nn(factsToConfirm);
        flags = nn(flags);
        facts = facts != null ? facts : Map.of();
        candidates = nn(candidates);
        decidingFacts = nn(decidingFacts);
    }

    /** A record without unsure candidates (every status but unsure). */
    public IssueMatchRecord(int issueNo, String kind, List<String> noticeParas, String status, List<String> cardIds,
                            List<String> alternateCardIds, String why, List<String> notThisIf, List<String> factsToConfirm,
                            List<String> flags, Map<String, Object> facts, String writer) {
        this(issueNo, kind, noticeParas, status, cardIds, alternateCardIds, why, notThisIf, factsToConfirm, flags, facts, writer,
                List.of(), List.of());
    }

    public static IssueMatchRecord of(MatchedIssue i, String writer) {
        return new IssueMatchRecord(i.issueNo(), i.kind(), i.noticeParas(), i.status(), i.cardIds(), i.alternateCardIds(),
                i.why(), i.notThisIfChecked(), i.clientFactsToConfirm(), i.flags(), i.facts(), writer, i.candidates(), i.decidingFacts());
    }

    /** The same record with {@code f} applied to every text it carries (the restorer after the last model call). */
    public IssueMatchRecord mapText(Function<String, String> f) {
        List<com.noticedesk.api.agent.IssueMatchingAgent.UnsureCandidate> cands = new ArrayList<>();
        for (var c : candidates) {
            cands.add(new com.noticedesk.api.agent.IssueMatchingAgent.UnsureCandidate(c.cardId() != null ? f.apply(c.cardId()) : null,
                    f.apply(c.reason()), c.readyDraftNotValid() != null ? f.apply(c.readyDraftNotValid()) : null));
        }
        return new IssueMatchRecord(issueNo, kind, map(noticeParas, f), status, map(cardIds, f), map(alternateCardIds, f),
                why != null ? f.apply(why) : null, map(notThisIf, f), map(factsToConfirm, f), map(flags, f), mapValue(facts, f), writer,
                cands, map(decidingFacts, f));
    }

    /** The candidates as stored ({@code candidates} JSONB): card_id, reason, and ready_draft_not_valid when the ready draft is refused. */
    public List<Map<String, Object>> candidatesForStorage() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (var c : candidates) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("card_id", c.cardId());
            m.put("reason", c.reason());
            if (!c.usable()) m.put("ready_draft_not_valid", c.readyDraftNotValid());
            out.add(m);
        }
        return out;
    }

    /** The card the matcher chose but was not shown (flag {@code card_not_shown}), or null. */
    public String rejectedCardId() {
        return com.noticedesk.api.agent.IssueMatchingAgent.rejectedCardId(flags);
    }

    /** The card whose ready draft was refused for validity (it stays recorded as the proposed entry), or null. */
    public String proposedCardId() {
        String[] r = com.noticedesk.api.service.V7DraftingPipelineService.readyDraftRefusal(flags);
        return r != null ? r[0] : null;
    }

    /** Why the issue has its status, in plain English, when a guardrail set it; null otherwise. */
    public String statusReason() {
        String reduced = flagDetail(com.noticedesk.api.agent.IssueMatchingAgent.FLAG_REDUCED_FROM_UNSURE);
        if (reduced != null) return "reduced from unsure: " + reduced;
        if (com.noticedesk.api.agent.IssueMatchingAgent.STATUS_UNSURE.equals(status)) {
            List<String> ids = new ArrayList<>();
            for (var c : candidates) ids.add(c.cardId());
            return "awaiting a CA's choice between " + com.noticedesk.api.service.matching.UnsureIssues.joinIds(ids)
                    + ": the notice does not state the fact that decides between them";
        }
        String[] r = com.noticedesk.api.service.V7DraftingPipelineService.readyDraftRefusal(flags);
        if (r != null) return "ready draft not valid for this notice: " + r[1];
        if (com.noticedesk.api.service.V7DraftingPipelineService.STATUS_UNCOVERED.equals(status)) {
            return "objection found in the notice by code and not identified by the system; a CA must add the reply";
        }
        String rejected = rejectedCardId();
        if (rejected != null) return "the system proposed entry " + rejected + ", which it was not shown; treated as no match";
        return null;
    }

    /** The text after "name: " of the first flag with that name, or null. */
    private String flagDetail(String name) {
        for (String f : flags) {
            if (f != null && f.startsWith(name + ":")) return f.substring(name.length() + 1).trim();
        }
        return null;
    }

    /** Every text of the record, for the placeholder check before storing. */
    public List<String> texts() {
        List<String> out = new ArrayList<>();
        out.addAll(noticeParas);
        out.addAll(cardIds);
        out.addAll(alternateCardIds);
        if (why != null) out.add(why);
        out.addAll(notThisIf);
        out.addAll(factsToConfirm);
        out.addAll(flags);
        collect(facts, out);
        for (var c : candidates) {
            out.add(c.reason());
            if (c.readyDraftNotValid() != null) out.add(c.readyDraftNotValid());
        }
        out.addAll(decidingFacts);
        return out;
    }

    private static void collect(Object v, List<String> out) {
        if (v instanceof String s) out.add(s);
        else if (v instanceof Map<?, ?> m) m.values().forEach(x -> collect(x, out));
        else if (v instanceof List<?> l) l.forEach(x -> collect(x, out));
    }

    private static List<String> map(List<String> l, Function<String, String> f) {
        List<String> out = new ArrayList<>();
        for (String s : l) out.add(s != null ? f.apply(s) : null);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapValue(Map<String, Object> m, Function<String, String> f) {
        return (Map<String, Object>) mapAny(m, f);
    }

    private static Object mapAny(Object v, Function<String, String> f) {
        if (v instanceof String s) return f.apply(s);
        if (v instanceof Map<?, ?> m) {
            Map<Object, Object> out = new LinkedHashMap<>();
            m.forEach((k, x) -> out.put(k, mapAny(x, f)));
            return out;
        }
        if (v instanceof List<?> l) {
            List<Object> out = new ArrayList<>();
            for (Object x : l) out.add(mapAny(x, f));
            return out;
        }
        return v;
    }

    private static <T> List<T> nn(List<T> l) {
        return l != null ? l : List.of();
    }
}
