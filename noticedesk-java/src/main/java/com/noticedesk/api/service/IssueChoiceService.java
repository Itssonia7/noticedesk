package com.noticedesk.api.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.exception.AppException;
import com.noticedesk.api.exception.AppValidationException;
import com.noticedesk.api.exception.NotFoundException;
import com.noticedesk.api.model.matching.IssueCard;
import com.noticedesk.api.model.matching.ReplyTemplate;
import com.noticedesk.api.service.findings.DraftFindingsService;
import com.noticedesk.api.service.matching.CatalogueService;
import com.noticedesk.api.service.matching.NoticeHeaderReader;
import com.noticedesk.api.service.matching.ReadyDraftValidity;
import com.noticedesk.api.service.matching.StageResolver;
import com.noticedesk.api.service.matching.TemplateFillService;
import com.noticedesk.api.service.matching.UnsureIssues;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Phase A4: a CA resolves an issue the matcher answered "unsure" (two or three shown cards fit, the notice does not state
 * the deciding fact). The choice is a card ({@code chosen}) or a new issue with no card ({@code chosen_new}), recorded on
 * the issue_matches row with who, when and the note. Only a card among the issue's candidates or the shortlist shown for
 * that draft is accepted, and never one whose ready draft is not valid for the notice. Nothing is regenerated and no
 * model is called: the answer says what a regeneration of the issue would need. The draft's blocking finding for the
 * issue stays open until the reply text for it exists (an edit), or an admin overrides it.
 *
 * <p>Every statement names the tenant; the caller runs inside a transaction with {@code app.current_tenant} set, so a
 * draft of another firm is not found (404).
 */
@Slf4j
@Service
public class IssueChoiceService {

    /** issue_matches status after a CA chose a card for an unsure issue. */
    public static final String STATUS_CHOSEN = "chosen";
    /** issue_matches status after a CA chose to treat an unsure issue as a new issue (no card). */
    public static final String STATUS_CHOSEN_NEW = "chosen_new";
    /** Statuses a choice may be made (or remade) on. */
    static final Set<String> CHOOSABLE = Set.of("unsure", STATUS_CHOSEN, STATUS_CHOSEN_NEW);

    public static final String DRAFT_SQL = """
            SELECT d.notice_id FROM drafts d WHERE d.draft_id = :did AND d.tenant_id = CAST(:tid AS uuid)
            """;

    public static final String ISSUE_SQL = """
            SELECT im.match_id, im.issue_no, im.status, im.notice_paras::text AS notice_paras, im.facts::text AS facts,
                   im.candidates::text AS candidates, im.deciding_facts::text AS deciding_facts
            FROM issue_matches im
            WHERE im.draft_id = :did AND im.tenant_id = CAST(:tid AS uuid) AND im.issue_no = :issueNo
            ORDER BY im.created_at DESC
            LIMIT 1
            """;

    public static final String CHOOSE_SQL = """
            UPDATE issue_matches SET status = :status, chosen_card_id = :cardId, chosen_by = CAST(:by AS UUID), chosen_at = NOW(),
                   chosen_note = :note
            WHERE match_id = CAST(:mid AS UUID) AND tenant_id = CAST(:tid AS uuid)
            RETURNING chosen_at
            """;

    /** The caller as a user of the firm (chosen_by references users); no row when the id names no user of the firm. */
    public static final String USER_SQL = """
            SELECT u.user_id FROM users u WHERE u.user_id = CAST(:by AS UUID) AND u.tenant_id = CAST(:tid AS uuid)
            """;

    /** The request: a card id, or {@code newIssue} true; a note either way (optional). */
    public record Choice(String cardId, Boolean newIssue, String note) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper om;
    private TemplateFillService templateFillService;
    private CatalogueService catalogueService;
    private DraftFindingsService findingsService;

    public IssueChoiceService(NamedParameterJdbcTemplate jdbc, ObjectMapper om) {
        this.jdbc = jdbc;
        this.om = om != null ? om : new ObjectMapper();
    }

    @Autowired(required = false)
    public void setTemplateFillService(TemplateFillService templateFillService) {
        this.templateFillService = templateFillService;
    }

    @Autowired(required = false)
    public void setCatalogueService(CatalogueService catalogueService) {
        this.catalogueService = catalogueService;
    }

    @Autowired(required = false)
    public void setFindingsService(DraftFindingsService findingsService) {
        this.findingsService = findingsService;
    }

    /**
     * Records the choice for issue {@code issueNo} of the draft and returns the row as chosen with what a regeneration
     * would need. 404: draft or issue not found for this firm. 409: the issue is not unsure (nothing to choose). 422: the
     * body names neither or both of a card and a new issue; the card was neither a candidate nor shown for this draft; the
     * card's ready draft is not valid for the notice (with the reason).
     */
    public Map<String, Object> choose(UUID tenantId, UUID draftId, int issueNo, String userId, Choice choice) {
        List<Map<String, Object>> drafts = jdbc.queryForList(DRAFT_SQL, Map.of("did", draftId, "tid", tenantId.toString()));
        if (drafts.isEmpty()) throw new NotFoundException("draft not found");
        Object noticeIdRaw = drafts.get(0).get("notice_id");
        UUID noticeId = noticeIdRaw instanceof UUID u ? u : noticeIdRaw != null ? UUID.fromString(noticeIdRaw.toString()) : null;
        List<Map<String, Object>> rows = jdbc.queryForList(ISSUE_SQL, Map.of("did", draftId, "tid", tenantId.toString(), "issueNo", issueNo));
        if (rows.isEmpty()) throw new NotFoundException("issue " + issueNo + " not found on this draft");
        Map<String, Object> row = rows.get(0);
        String status = String.valueOf(row.get("status"));
        if (!CHOOSABLE.contains(status)) {
            throw new AppException("issue " + issueNo + " has status '" + status + "': only an issue the system was unsure about awaits"
                    + " a choice", "issue_not_unsure", 409);
        }

        String cardId = choice != null && choice.cardId() != null && !choice.cardId().isBlank() ? choice.cardId().trim() : null;
        boolean newIssue = choice != null && Boolean.TRUE.equals(choice.newIssue());
        if ((cardId == null) == !newIssue) {
            throw new AppValidationException("give either \"card_id\" (a candidate or an entry shown for this draft) or \"new_issue\": true");
        }
        String note = choice.note() != null ? choice.note().trim() : "";

        List<Map<String, Object>> candidates = jsonMaps(row.get("candidates"));
        Map<String, Object> facts = jsonMap(row.get("facts"));
        Object period = facts.get("period");
        ReplyTemplate readyDraft = null;
        if (cardId != null) {
            Map<String, Object> candidate = null;
            for (Map<String, Object> c : candidates) if (cardId.equals(c.get("card_id"))) candidate = c;
            if (candidate == null && !shownForDraft(tenantId, draftId).contains(cardId)) {
                throw new AppValidationException("entry " + cardId + " was not among the candidates of issue " + issueNo
                        + " or the entries shown for this draft", Map.of("card_id", cardId, "candidates", idsOf(candidates)));
            }
            String notValid = candidate != null && candidate.get("ready_draft_not_valid") != null
                    ? candidate.get("ready_draft_not_valid").toString()
                    : readyDraftNotValid(cardId, period, findingsService != null ? findingsService.noticeText(tenantId, noticeId) : null);
            if (notValid != null) {
                throw new AppValidationException("the ready draft of entry " + cardId + " is not valid for this notice: " + notValid,
                        Map.of("card_id", cardId, "reason", notValid));
            }
            if (templateFillService != null && period != null && !period.toString().isBlank()) {
                readyDraft = templateFillService.selectTemplateForCardAndPeriod(cardId, period.toString());
            }
        }

        String newStatus = newIssue ? STATUS_CHOSEN_NEW : STATUS_CHOSEN;
        Map<String, Object> p = new HashMap<>();
        p.put("status", newStatus);
        p.put("cardId", cardId);
        p.put("by", firmUser(tenantId, userId));
        p.put("note", note.isEmpty() ? null : note);
        p.put("mid", String.valueOf(row.get("match_id")));
        p.put("tid", tenantId.toString());
        List<Object> at = jdbc.queryForList(CHOOSE_SQL, p, Object.class);
        if (at.isEmpty()) throw new NotFoundException("issue " + issueNo + " not found on this draft");
        log.info("Issue choice recorded: draft={} issue={} status={} card={} tenant={}", draftId, issueNo, newStatus, cardId, tenantId);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("draft_id", draftId.toString());
        out.put("issue_no", issueNo);
        out.put("status", newStatus);
        out.put("chosen_card_id", cardId);
        out.put("new_issue", newIssue);
        out.put("chosen_by", userId);
        out.put("chosen_at", at.get(0) != null ? at.get(0).toString() : null);
        out.put("note", note.isEmpty() ? null : note);
        out.put("candidates", candidates);
        out.put("deciding_facts", jsonValues(row.get("deciding_facts")));
        out.put("regeneration", regeneration(draftId, issueNo, cardId, readyDraft, period, row, facts, note));
        return out;
    }

    /** What a regeneration of the issue would need (the route is not built yet; nothing is regenerated here). */
    private Map<String, Object> regeneration(UUID draftId, int issueNo, String cardId, ReplyTemplate readyDraft, Object period,
                                             Map<String, Object> row, Map<String, Object> facts, String note) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("available", false);
        r.put("route", "POST /v1/drafts/" + draftId + "/regenerate-issue/" + issueNo + " (not built yet)");
        String writer;
        if (cardId == null) {
            writer = IssueMatchRecord.WRITER_AI_NEW_ISSUE;
        } else if (readyDraft != null) {
            writer = IssueMatchRecord.WRITER_TEMPLATE;
            r.put("ready_draft", Map.of("template_id", readyDraft.templateId(), "version", readyDraft.version()));
        } else {
            writer = IssueMatchRecord.WRITER_AI_PARTIAL;
        }
        r.put("writer", writer);
        r.put("card_id", cardId);
        r.put("period", period);
        r.put("notice_paras", jsonValues(row.get("notice_paras")));
        r.put("facts", facts);
        r.put("deciding_facts", jsonValues(row.get("deciding_facts")));
        r.put("ca_note", note.isEmpty() ? null : note);
        r.put("finding", UnsureIssues.CHECK_UNSURE_RESOLVED + "#issue-" + issueNo + " stays open until the reply text for this"
                + " issue exists in the draft (an edit), or an admin overrides it");
        return r;
    }

    /**
     * The card ids the matcher was shown for this draft, from its matching log: the shortlist's cards, or every catalogue
     * card when the whole catalogue was shown. Empty when no log was recorded.
     */
    Set<String> shownForDraft(UUID tenantId, UUID draftId) {
        Map<String, Object> log = MatchingLogStore.forDraft(jdbc, tenantId, draftId);
        if (log == null) return Set.of();
        Map<String, Object> shortlist = jsonMap(log.get("shortlist"));
        if ("catalogue".equals(shortlist.get("shown"))) {
            return catalogueService != null ? catalogueService.cardsById().keySet() : Set.of();
        }
        Set<String> out = new LinkedHashSet<>();
        if (shortlist.get("cards") instanceof List<?> cards) {
            for (Object c : cards) {
                if (c instanceof Map<?, ?> m && m.get("card_id") != null) out.add(m.get("card_id").toString());
            }
        }
        return out;
    }

    /**
     * Why the card's ready draft is not valid for the notice (the test of the draft run's validity gate: period, section,
     * stage), or null when it is valid or the card has no ready draft / the period or notice text is unknown.
     */
    String readyDraftNotValid(String cardId, Object period, String noticeText) {
        if (templateFillService == null || period == null || period.toString().isBlank()) return null;
        List<ReplyTemplate> versions = templateFillService.templateVersions(cardId);
        if (versions.isEmpty()) return null;
        String text = noticeText != null ? noticeText : "";
        NoticeHeaderReader.Resolved h = NoticeHeaderReader.resolve(text, null);
        ReadyDraftValidity.NoticeContext notice = ReadyDraftValidity.NoticeContext.of(h.section().value(), h.stage(),
                StageResolver.resolve(h.documentType(), text), text);
        Map<String, IssueCard> cards = catalogueService != null ? catalogueService.cardsById() : Map.of();
        ReadyDraftValidity.Verdict v = ReadyDraftValidity.check(cards.get(cardId), versions, period.toString(), notice);
        return v.valid() ? null : v.reason();
    }

    /** The caller's user id when it names a user of the firm, else null (stored without a chooser; the audit log has the id). */
    private String firmUser(UUID tenantId, String userId) {
        if (userId == null) return null;
        String id;
        try {
            id = UUID.fromString(userId.trim()).toString();
        } catch (IllegalArgumentException e) {
            return null;
        }
        List<Map<String, Object>> found = jdbc.queryForList(USER_SQL, Map.of("by", id, "tid", tenantId.toString()));
        return found.isEmpty() ? null : id;
    }

    private static List<String> idsOf(List<Map<String, Object>> candidates) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> c : candidates) out.add(String.valueOf(c.get("card_id")));
        return out;
    }

    /** A JSONB list column read as text: its object entries (candidates). */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> jsonMaps(Object text) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : jsonValues(text)) if (o instanceof Map<?, ?> m) out.add((Map<String, Object>) m);
        return out;
    }

    /** A JSONB list column read as text: its entries as given (paragraph keys, deciding facts). */
    private List<Object> jsonValues(Object text) {
        if (text == null) return List.of();
        try {
            Object v = om.readValue(text.toString(), Object.class);
            if (v instanceof List<?> l) return new ArrayList<>(l);
        } catch (Exception e) {
            log.debug("issue_matches JSON not read: {}", e.getMessage());
        }
        return List.of();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> jsonMap(Object text) {
        if (text == null) return Map.of();
        if (text instanceof Map<?, ?> m) return (Map<String, Object>) m;
        try {
            Object v = om.readValue(text.toString(), Object.class);
            if (v instanceof Map<?, ?> m) return (Map<String, Object>) m;
        } catch (Exception e) {
            log.debug("JSON not read: {}", e.getMessage());
        }
        return Map.of();
    }
}
