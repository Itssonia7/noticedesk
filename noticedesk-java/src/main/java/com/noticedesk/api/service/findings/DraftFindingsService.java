package com.noticedesk.api.service.findings;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.CitationVerificationAgent;
import com.noticedesk.api.service.citations.DraftCitationReport;
import com.noticedesk.api.service.citations.ReferenceClassifier;
import com.noticedesk.api.agent.CitationVerificationAgent.VerifiedCitation;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedNoticeInfo;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchingResult;
import com.noticedesk.api.model.matching.DraftCheckResult;
import com.noticedesk.api.service.V7DraftingPipelineService;
import com.noticedesk.api.service.matching.DraftCheckService;
import com.noticedesk.api.service.matching.ReplyAssemblyService.AssembledReplyResult;
import com.noticedesk.api.service.matching.ReplyAssemblyService.AssembledSection;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * A draft's findings in the database (draft_flags rows with a finding_key, V34): stored when the draft is generated,
 * re-checked when its text is edited (deterministic checks only, no model call), overridden one at a time by a firm
 * admin with a reason, and read by the draft routes. Every statement names the tenant explicitly (row-level security
 * is the second line, not the only one).
 */
@Slf4j
@Service
public class DraftFindingsService {

    public static final String OPEN = "open";
    public static final String CLOSED = "closed";
    public static final String OVERRIDDEN = "overridden";
    /** Shortest override reason accepted (a reason, not a placeholder). */
    public static final int MIN_OVERRIDE_REASON = 10;


    private final NamedParameterJdbcTemplate jdbc;
    private final DraftCheckService checks;
    private final ObjectMapper om;

    public DraftFindingsService(NamedParameterJdbcTemplate jdbc, DraftCheckService checks, ObjectMapper om) {
        this.jdbc = jdbc;
        this.checks = checks;
        this.om = (om != null ? om.copy() : new ObjectMapper()).configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    // ------------------------------------------------------------------ generation

    /**
     * Stores the findings of a freshly generated draft: the pipeline's failed checks plus the checks that only make
     * sense on the restored text (leftover anonymisation tokens), and the check context for later re-checks.
     */
    public List<DraftFinding> storeForNewDraft(UUID tenantId, UUID noticeId, UUID draftId, List<DraftCheckResult> pipelineChecks,
                                               List<AssembledSection> restoredSections, Map<String, Object> checkContext) {
        List<DraftCheckResult> all = new ArrayList<>(pipelineChecks != null ? pipelineChecks : List.of());
        all.add(checks.anonymisationTokenCheck(restoredSections));
        List<DraftFinding> findings = DraftFindings.fromChecks(all);
        for (DraftFinding f : findings) insert(tenantId, noticeId, draftId, f, OPEN, null);
        markChecked(tenantId, draftId, checkContext);
        return findings;
    }

    // ------------------------------------------------------------------ re-check

    /**
     * The findings the deterministic checks give for {@code sections} now (only checks in
     * {@link DraftFindings#RECHECKED_ON_EDIT}): the 15-section, issue, figure, placeholder, marker and proceeding checks
     * of {@link DraftCheckService#runAllChecks} with the stored check context, the demand-line and anonymisation checks,
     * and the draft's unverified citations that are still in the client-facing text.
     */
    public List<DraftFinding> recheck(List<AssembledSection> sections, Map<String, Object> ctx, String noticeText,
                                      List<VerifiedCitation> draftCitations) {
        Map<String, Object> c = ctx != null ? ctx : Map.of();
        List<MatchedIssue> issues = c.get(V7DraftingPipelineService.CTX_ISSUES) != null
                ? om.convertValue(c.get(V7DraftingPipelineService.CTX_ISSUES), new TypeReference<List<MatchedIssue>>() {})
                : List.of();
        MatchedNoticeInfo notice = c.get(V7DraftingPipelineService.CTX_NOTICE) != null
                ? om.convertValue(c.get(V7DraftingPipelineService.CTX_NOTICE), MatchedNoticeInfo.class) : null;
        Map<String, List<Integer>> paraMap = c.get(V7DraftingPipelineService.CTX_PARA_MAP) != null
                ? om.convertValue(c.get(V7DraftingPipelineService.CTX_PARA_MAP), new TypeReference<Map<String, List<Integer>>>() {})
                : Map.of();
        MatchingResult mr = new MatchingResult(notice, issues, paraMap, List.of(), List.of(), null, 0, 0, 0, 0);
        AssembledReplyResult ar = new AssembledReplyResult(sections, List.of(), List.of(), List.of(), List.of());
        List<DraftCheckResult> results = new ArrayList<>(checks.runAllChecks(mr, ar,
                (String) c.get(V7DraftingPipelineService.CTX_NOTICE_SECTION), (String) c.get(V7DraftingPipelineService.CTX_STAGE),
                noticeText));
        // the notice's objections no issue covered at generation: still open while the gap marker stays or no reply names them;
        // the demand lines of an objection still open are reported with it, not again
        List<Map<String, Object>> uncovered = c.get(V7DraftingPipelineService.CTX_UNCOVERED_OBJECTIONS) != null
                ? om.convertValue(c.get(V7DraftingPipelineService.CTX_UNCOVERED_OBJECTIONS), new TypeReference<List<Map<String, Object>>>() {})
                : List.of();
        DraftCheckResult objections = checks.objectionCoverageCheck(sections, uncovered);
        results.add(objections);
        // the unsure issues of generation (phase A4): still open while the gap marker stays or no reply is written under them
        List<Map<String, Object>> unsure = c.get(com.noticedesk.api.service.matching.UnsureIssues.CTX_UNSURE_ISSUES) != null
                ? om.convertValue(c.get(com.noticedesk.api.service.matching.UnsureIssues.CTX_UNSURE_ISSUES),
                new TypeReference<List<Map<String, Object>>>() {})
                : List.of();
        results.add(checks.unsureResolvedCheck(sections, unsure));
        results.add(checks.demandCoverageCheck(sections, noticeText, DraftCheckService.lineKeysOf(objections)));
        results.add(checks.anonymisationTokenCheck(sections));

        // citations: one not verified stays a finding while it is still in the client-facing text
        String clientFacing = clientFacingHtml(sections);
        // template citations: a map per citation since phase A2 (text, class, stored library status, card, template); a
        // plain name in a draft made before it (only case law of those is still checked: statutes, notifications,
        // circulars and catalogue ids are never searched and never block)
        Set<String> templateNames = new HashSet<>();
        Set<String> oldTemplateCases = new HashSet<>();
        List<Map<String, Object>> libraryEntries = new ArrayList<>();
        Object tn = c.get(V7DraftingPipelineService.CTX_TEMPLATE_CITATIONS);
        if (tn instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof Map<?, ?> m) {
                    Map<String, Object> e = new java.util.LinkedHashMap<>();
                    m.forEach((k, v) -> e.put(String.valueOf(k), v));
                    libraryEntries.add(e);
                    if (e.get("text") != null) templateNames.add(e.get("text").toString());
                } else if (o != null) {
                    templateNames.add(o.toString());
                    if (ReferenceClassifier.classify(o.toString()).caseLaw()) oldTemplateCases.add(o.toString());
                }
            }
        }
        List<VerifiedCitation> ai = new ArrayList<>();
        List<VerifiedCitation> template = new ArrayList<>();
        for (VerifiedCitation vc : draftCitations != null ? draftCitations : List.<VerifiedCitation>of()) {
            if (vc == null || vc.caseName() == null) continue;
            boolean isTemplate = templateNames.contains(vc.caseName());
            if (isTemplate && !oldTemplateCases.contains(vc.caseName())) continue;   // a library entry is re-checked below
            boolean present = !CitationVerificationAgent.removeCitationText(clientFacing, vc.caseName()).equals(clientFacing);
            if (!present) continue;
            if (isTemplate) template.add(vc);
            else if (!CitationVerificationAgent.NOT_FOUND.equals(vc.status())
                    && ReferenceClassifier.classify(vc.caseName()).caseLaw()) {
                ai.add(vc);
            }
        }
        results.addAll(checks.citationChecks(ai).stream().filter(r -> "CHECK_AI_CITATIONS_VERIFIED".equals(r.checkName())).toList());
        if (libraryEntries.isEmpty()) {
            results.add(checks.templateCitationCheck(template));
        } else {
            results.add(DraftCitationReport.templateCheckFromContext(libraryEntries,
                    text -> !CitationVerificationAgent.removeCitationText(clientFacing, text).equals(clientFacing)));
        }
        List<DraftFinding> out = new ArrayList<>();
        for (DraftFinding f : DraftFindings.fromChecks(results)) {
            if (DraftFindings.RECHECKED_ON_EDIT.contains(f.check())) out.add(f);
        }
        return out;
    }

    /**
     * Findings of an edited version: the previous version's findings re-checked on the new text. A re-checked finding
     * that no longer applies is closed; one that still applies stays open, or stays overridden (the admin's who / when /
     * why carried over); a new problem the edit introduced is a new open finding; a finding of a check that cannot be
     * re-run on text (a template version, a stage flag) is carried over as it was.
     */
    public List<Map<String, Object>> carryForEdit(UUID tenantId, UUID noticeId, UUID oldDraftId, UUID newDraftId, int newVersion,
                                                  List<AssembledSection> newSections) {
        ensureChecked(tenantId, oldDraftId);
        Map<String, Object> ctx = checkContext(tenantId, oldDraftId);
        if (noticeId == null) {
            markChecked(tenantId, newDraftId, ctx);   // not linked to a notice: findings are checked live (openBlocking)
            return List.of();
        }
        List<DraftFinding> now = recheck(newSections, ctx, noticeText(tenantId, noticeId), citations(tenantId, newDraftId));
        Map<String, DraftFinding> nowByKey = new LinkedHashMap<>();
        for (DraftFinding f : now) nowByKey.put(f.key(), f);

        for (Map<String, Object> prev : rows(tenantId, oldDraftId)) {
            String key = (String) prev.get("finding_key");
            String check = (String) prev.get("check_name");
            String status = (String) prev.get("status");
            DraftFinding again = nowByKey.remove(key);
            DraftFinding asStored = fromRow(prev);
            if (!DraftFindings.RECHECKED_ON_EDIT.contains(check)) {
                copy(tenantId, noticeId, newDraftId, asStored, prev, status);
            } else if (again != null) {
                // still a problem: same status (an override stays with its reason), the current message
                copy(tenantId, noticeId, newDraftId, again, prev, CLOSED.equals(status) ? OPEN : status);
            } else if (CLOSED.equals(status)) {
                copy(tenantId, noticeId, newDraftId, asStored, prev, CLOSED);
            } else {
                insert(tenantId, noticeId, newDraftId, asStored, CLOSED, "no longer found after the edit in version " + newVersion);
            }
        }
        for (DraftFinding f : nowByKey.values()) insert(tenantId, noticeId, newDraftId, f, OPEN, null);
        markChecked(tenantId, newDraftId, ctx);
        return findings(tenantId, newDraftId);
    }

    /**
     * Computes and stores the findings of a draft that has none yet (a draft made before findings existed, or a row
     * written outside the pipeline): the deterministic re-check of its current text. No-op when already checked.
     */
    public void ensureChecked(UUID tenantId, UUID draftId) {
        Map<String, Object> d = draftRow(tenantId, draftId);
        if (d == null || d.get("findings_checked_at") != null) return;
        UUID noticeId = (UUID) d.get("notice_id");
        List<AssembledSection> sections = sections(d.get("sections_json"));
        List<DraftFinding> now = recheck(sections, checkContext(tenantId, draftId), noticeText(tenantId, noticeId),
                citations(tenantId, draftId));
        if (noticeId != null) {
            for (DraftFinding f : now) insert(tenantId, noticeId, draftId, f, OPEN, null);
        }
        markChecked(tenantId, draftId, null);
        log.info("findings computed for an earlier draft draft_id={} findings={}", draftId, now.size());
    }

    // ------------------------------------------------------------------ override

    /** Outcome of an override attempt the caller turns into an HTTP answer. */
    public enum OverrideResult { DONE, NOT_FOUND, NOT_OPEN }

    /** Overrides ONE open finding of the draft: who, when and why are stored. The caller checks the role and the reason. */
    public OverrideResult override(UUID tenantId, UUID draftId, UUID findingId, String userId, String reason) {
        if (userId == null || reason == null || reason.trim().length() < MIN_OVERRIDE_REASON) {
            throw new IllegalArgumentException("an override needs the admin and a written reason");
        }
        return storeOverride(tenantId, draftId, findingId, userId, reason.trim());
    }

    protected OverrideResult storeOverride(UUID tenantId, UUID draftId, UUID findingId, String userId, String reason) {
        List<Map<String, Object>> r = jdbc.queryForList(
                """
                SELECT status FROM draft_flags
                WHERE flag_id = :fid AND draft_id = :did AND tenant_id = CAST(:tid AS uuid) AND finding_key IS NOT NULL
                """, Map.of("fid", findingId, "did", draftId, "tid", tenantId.toString()));
        if (r.isEmpty()) return OverrideResult.NOT_FOUND;
        if (!OPEN.equals(r.get(0).get("status"))) return OverrideResult.NOT_OPEN;
        jdbc.update(
                """
                UPDATE draft_flags
                SET status = 'overridden', overridden_by = CAST(:uid AS uuid), overridden_at = NOW(), override_reason = :reason
                WHERE flag_id = :fid AND draft_id = :did AND tenant_id = CAST(:tid AS uuid) AND status = 'open'
                """, Map.of("fid", findingId, "did", draftId, "tid", tenantId.toString(), "uid", userId, "reason", reason));
        return OverrideResult.DONE;
    }

    // ------------------------------------------------------------------ read

    /** The draft's findings as the API returns them: blocking first, then open before overridden before closed. */
    public List<Map<String, Object>> findings(UUID tenantId, UUID draftId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows(tenantId, draftId)) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("finding_id", String.valueOf(r.get("flag_id")));
            f.put("key", r.get("finding_key"));
            f.put("check", r.get("check_name"));
            f.put("severity", r.get("severity"));
            f.put("status", r.get("status"));
            f.put("message", r.get("message"));
            f.put("section_num", r.get("section_num"));
            f.put("location", r.get("location"));
            f.put("created_at", iso(r.get("created_at")));
            f.put("closed_at", iso(r.get("closed_at")));
            f.put("closed_reason", r.get("closed_reason"));
            if (r.get("overridden_at") != null) {
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("by_user_id", r.get("overridden_by") != null ? r.get("overridden_by").toString() : null);
                o.put("by_name", r.get("overridden_by_name"));
                o.put("at", iso(r.get("overridden_at")));
                o.put("reason", r.get("override_reason"));
                f.put("override", o);
            } else {
                f.put("override", null);
            }
            out.add(f);
        }
        return out;
    }

    /** Open blocking findings of the draft (what stops export, approval and marking final). */
    public List<Map<String, Object>> openBlocking(UUID tenantId, UUID draftId) {
        ensureChecked(tenantId, draftId);
        Map<String, Object> d = draftRow(tenantId, draftId);
        if (d != null && d.get("notice_id") == null) {
            // a draft not linked to a notice cannot store findings (draft_flags.notice_id is NOT NULL): checked live
            List<Map<String, Object>> live = new ArrayList<>();
            for (DraftFinding f : recheck(sections(d.get("sections_json")), Map.of(), null, citations(tenantId, draftId))) {
                if (!f.blocking()) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("finding_id", null);
                m.put("key", f.key());
                m.put("check", f.check());
                m.put("severity", f.severity());
                m.put("status", OPEN);
                m.put("message", f.message());
                m.put("section_num", f.sectionNum());
                m.put("location", f.location());
                live.add(m);
            }
            return live;
        }
        return findings(tenantId, draftId).stream()
                .filter(f -> FindingSeverity.BLOCKING.equals(f.get("severity")) && OPEN.equals(f.get("status")))
                .toList();
    }

    protected List<Map<String, Object>> rows(UUID tenantId, UUID draftId) {
        return jdbc.queryForList(
                """
                SELECT f.flag_id, f.finding_key, f.check_name, f.severity, f.status, f.message, f.section_num, f.location,
                       f.details::text AS details_json, f.created_at, f.closed_at, f.closed_reason,
                       f.overridden_by, f.overridden_at, f.override_reason, u.name AS overridden_by_name
                FROM draft_flags f
                LEFT JOIN users u ON u.user_id = f.overridden_by
                WHERE f.draft_id = :did AND f.tenant_id = CAST(:tid AS uuid) AND f.finding_key IS NOT NULL
                ORDER BY CASE f.severity WHEN 'blocking' THEN 0 ELSE 1 END,
                         CASE f.status WHEN 'open' THEN 0 WHEN 'overridden' THEN 1 ELSE 2 END,
                         f.section_num NULLS LAST, f.finding_key
                """, Map.of("did", draftId, "tid", tenantId.toString()));
    }

    // ------------------------------------------------------------------ helpers

    /** The draft's notice_id, sections (as JSON text) and findings_checked_at; null when the firm has no such draft. */
    protected Map<String, Object> draftRow(UUID tenantId, UUID draftId) {
        List<Map<String, Object>> d = jdbc.queryForList(
                """
                SELECT notice_id, sections::text AS sections_json, findings_checked_at
                FROM drafts WHERE draft_id = :did AND tenant_id = CAST(:tid AS uuid)
                """, Map.of("did", draftId, "tid", tenantId.toString()));
        return d.isEmpty() ? null : d.get(0);
    }

    protected void insert(UUID tenantId, UUID noticeId, UUID draftId, DraftFinding f, String status, String closedReason) {
        Map<String, Object> p = baseParams(tenantId, noticeId, draftId, f);
        p.put("status", status);
        p.put("closedReason", closedReason);
        jdbc.update(
                """
                INSERT INTO draft_flags (tenant_id, notice_id, draft_id, check_name, severity, passed, details, finding_key,
                                         message, section_num, location, status, closed_at, closed_reason)
                VALUES (CAST(:tid AS uuid), :nid, :did, :check, :severity, FALSE, CAST(:details AS jsonb), :key,
                        :message, :section, :location, :status,
                        CASE WHEN :status = 'closed' THEN NOW() END, :closedReason)
                """, p);
    }

    /** Copies a previous version's finding (status, closing and override fields) onto the new version. */
    protected void copy(UUID tenantId, UUID noticeId, UUID draftId, DraftFinding f, Map<String, Object> prev, String status) {
        Map<String, Object> p = baseParams(tenantId, noticeId, draftId, f);
        boolean overridden = OVERRIDDEN.equals(status);
        p.put("status", status);
        p.put("closedAt", CLOSED.equals(status) ? prev.get("closed_at") : null);
        p.put("closedReason", CLOSED.equals(status) ? prev.get("closed_reason") : null);
        p.put("by", overridden ? prev.get("overridden_by") : null);
        p.put("at", overridden ? prev.get("overridden_at") : null);
        p.put("reason", overridden ? prev.get("override_reason") : null);
        jdbc.update(
                """
                INSERT INTO draft_flags (tenant_id, notice_id, draft_id, check_name, severity, passed, details, finding_key,
                                         message, section_num, location, status, closed_at, closed_reason,
                                         overridden_by, overridden_at, override_reason)
                VALUES (CAST(:tid AS uuid), :nid, :did, :check, :severity, FALSE, CAST(:details AS jsonb), :key,
                        :message, :section, :location, :status, CAST(:closedAt AS timestamptz), :closedReason,
                        CAST(:by AS uuid), CAST(:at AS timestamptz), :reason)
                """, p);
    }

    private Map<String, Object> baseParams(UUID tenantId, UUID noticeId, UUID draftId, DraftFinding f) {
        Map<String, Object> p = new HashMap<>();
        p.put("tid", tenantId.toString());
        p.put("nid", noticeId);
        p.put("did", draftId);
        p.put("check", f.check());
        p.put("severity", f.severity());
        p.put("details", json(f.details()));
        p.put("key", f.key());
        p.put("message", f.message());
        p.put("section", f.sectionNum());
        p.put("location", f.location());
        return p;
    }

    @SuppressWarnings("unchecked")
    private DraftFinding fromRow(Map<String, Object> r) {
        Map<String, Object> details;
        try {
            details = r.get("details_json") != null ? om.readValue(r.get("details_json").toString(), Map.class) : Map.of();
        } catch (Exception e) {
            details = Map.of();
        }
        Integer section = r.get("section_num") instanceof Number n ? n.intValue() : null;
        return new DraftFinding((String) r.get("finding_key"), (String) r.get("check_name"), (String) r.get("severity"),
                (String) r.get("message"), section, (String) r.get("location"), details);
    }

    protected void markChecked(UUID tenantId, UUID draftId, Map<String, Object> ctx) {
        Map<String, Object> p = new HashMap<>();
        p.put("did", draftId);
        p.put("tid", tenantId.toString());
        p.put("ctx", ctx != null ? json(ctx) : null);
        jdbc.update(
                """
                UPDATE drafts SET findings_checked_at = NOW(),
                       check_context = COALESCE(CAST(:ctx AS jsonb), check_context)
                WHERE draft_id = :did AND tenant_id = CAST(:tid AS uuid)
                """, p);
    }

    @SuppressWarnings("unchecked")
    protected Map<String, Object> checkContext(UUID tenantId, UUID draftId) {
        List<String> r = jdbc.queryForList(
                "SELECT check_context::text FROM drafts WHERE draft_id = :did AND tenant_id = CAST(:tid AS uuid)",
                Map.of("did", draftId, "tid", tenantId.toString()), String.class);
        if (r.isEmpty() || r.get(0) == null) return Map.of();
        try {
            return om.readValue(r.get(0), Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }

    /** The draft's stored citations (the edit copies them to the new version). */
    protected List<VerifiedCitation> citations(UUID tenantId, UUID draftId) {
        List<VerifiedCitation> out = new ArrayList<>();
        for (Map<String, Object> c : jdbc.queryForList(
                "SELECT case_name, status FROM citations WHERE draft_id = :did AND tenant_id = CAST(:tid AS uuid)",
                Map.of("did", draftId, "tid", tenantId.toString()))) {
            out.add(new VerifiedCitation((String) c.get("case_name"), null, null, (String) c.get("status"), null, null, null,
                    null, null, null, null, null));
        }
        return out;
    }

    /** The notice's whole text, as the draft run reads it: the inbox OCR text, else the matter's newest extracted text. */
    public String noticeText(UUID tenantId, UUID noticeId) {
        if (noticeId == null) return null;
        List<String> inbox = jdbc.queryForList(
                """
                SELECT ib.ocr_text FROM notices n JOIN documents_inbox ib ON ib.inbox_id = n.source_inbox_id
                WHERE n.notice_id = :nid AND n.tenant_id = CAST(:tid AS uuid)
                """, Map.of("nid", noticeId, "tid", tenantId.toString()), String.class);
        if (!inbox.isEmpty() && inbox.get(0) != null && !inbox.get(0).isBlank()) return inbox.get(0);
        List<String> docs = jdbc.queryForList(
                """
                SELECT d.extracted_text FROM documents d JOIN notices n ON n.matter_id = d.matter_id
                WHERE n.notice_id = :nid AND d.tenant_id = CAST(:tid AS uuid)
                  AND d.extracted_text IS NOT NULL AND d.deleted_at IS NULL
                ORDER BY d.uploaded_at DESC LIMIT 1
                """, Map.of("nid", noticeId, "tid", tenantId.toString()), String.class);
        return docs.isEmpty() ? null : docs.get(0);
    }

    /** Stored sections JSON (list of {num, title, body_html}) as assembled sections. */
    @SuppressWarnings("unchecked")
    public List<AssembledSection> sections(Object sectionsJson) {
        List<AssembledSection> out = new ArrayList<>();
        if (sectionsJson == null) return out;
        try {
            List<Map<String, Object>> list = om.readValue(sectionsJson.toString(), List.class);
            for (Map<String, Object> s : list) out.add(section(s));
        } catch (Exception e) {
            log.warn("draft sections could not be read: {}", e.getMessage());
        }
        return out;
    }

    public static List<AssembledSection> toSections(List<Map<String, Object>> list) {
        List<AssembledSection> out = new ArrayList<>();
        for (Map<String, Object> s : list != null ? list : List.<Map<String, Object>>of()) out.add(section(s));
        return out;
    }

    private static AssembledSection section(Map<String, Object> s) {
        Object n = s.get("num");
        int num = n instanceof Number x ? x.intValue() : n != null ? Integer.parseInt(n.toString().trim()) : 0;
        return new AssembledSection(num, s.get("title") != null ? s.get("title").toString() : "",
                s.get("body_html") != null ? s.get("body_html").toString() : "");
    }

    private static String clientFacingHtml(List<AssembledSection> sections) {
        StringBuilder sb = new StringBuilder();
        for (AssembledSection s : sections) if (s.num() != 13 && s.bodyHtml() != null) sb.append(s.bodyHtml()).append('\n');
        return sb.toString();
    }

    private String json(Object o) {
        try {
            return om.writeValueAsString(o != null ? o : Map.of());
        } catch (Exception e) {
            return "{}";
        }
    }

    private static String iso(Object v) {
        if (v == null) return null;
        if (v instanceof java.sql.Timestamp ts) return ts.toInstant().toString();
        if (v instanceof java.time.OffsetDateTime o) return o.toInstant().toString();
        return v.toString();
    }
}
