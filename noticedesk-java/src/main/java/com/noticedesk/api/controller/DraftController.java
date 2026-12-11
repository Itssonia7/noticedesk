package com.noticedesk.api.controller;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.exception.AppException;
import com.noticedesk.api.exception.AppValidationException;
import com.noticedesk.api.exception.NotFoundException;
import com.noticedesk.api.service.AuditService;
import com.noticedesk.api.service.DocxExportService;
import com.noticedesk.api.service.layout.ReplyLayoutBuilder;
import com.noticedesk.api.security.TenantContextHolder;
import com.noticedesk.api.workflow.WorkflowDispatcher;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@RestController
@RequestMapping("/v1")
@RequiredArgsConstructor
public class DraftController {

    private final NamedParameterJdbcTemplate jdbc;
    private final AuditService auditService;
    private final AppProperties properties;
    private final WorkflowDispatcher workflowDispatcher;
    private final DocxExportService docxExportService;
    private final com.noticedesk.api.service.findings.DraftFindingsService findingsService;

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Short transactions around the notice lookup; the v7 run itself runs outside any transaction (minutes long). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.transaction.support.TransactionTemplate transactionTemplate;

    /** Draft rows of a run in progress or a run that stopped; not a version of the reply (see V7DraftRunner). */
    static final List<String> RUN_STATES = List.of("generating", "failed");

    /** Reply formats the partner can choose (same values as the drafts.format_profile CHECK, V30). */
    public static final List<String> FORMAT_PROFILES = List.of("full_submission", "tabular_reconciliation", "adjournment");
    public static final String DEFAULT_FORMAT_PROFILE = "full_submission";
    /** Tones the partner can choose (same values as the drafts.tone CHECK, V15). */
    public static final List<String> TONES = List.of("formal", "assertive", "conciliatory");
    public static final String DEFAULT_TONE = "formal";
    /** Longest partner instruction accepted (as the Python route). */
    static final int MAX_PARTNER_INSTRUCTIONS = 4000;

    // ---- POST /v1/notices/{id}/draft ----

    /**
     * Starts a draft (v7 pipeline by default, see {@link WorkflowDispatcher#startGenerateDraft}) and answers at once:
     * HTTP 202 with {@code draft_id} and {@code status = generating}; the run continues in the background and the
     * website polls {@code GET /v1/drafts/{id}/status} until {@code draft} or {@code failed} (the reason is stored on
     * the row). A notice with a run already in progress answers 409 ({@code draft_in_progress}); a pre-flight problem
     * (models not configured, OCR is the stub, no active issue cards) fails the row at zero cost and answers 422 with
     * the reason. The legacy one-shot path (behind its flag) still answers 201 with the finished draft.
     */
    @PostMapping("/notices/{id}/draft")
    public ResponseEntity<Map<String, Object>> generateDraft(
            @PathVariable UUID id,
            @RequestBody(required = false) GenerateDraftRequest request) {
        String tenantId = TenantContextHolder.getTenantId();
        String userId = TenantContextHolder.getUserId();

        // Validate the choices before anything else; an unknown value is a 400, not a silent default.
        String formatProfile = choice(request != null ? request.formatProfile() : null,
                FORMAT_PROFILES, DEFAULT_FORMAT_PROFILE, "format_profile");
        String tone = choice(request != null ? request.tone() : null, TONES, DEFAULT_TONE, "tone");
        if (request != null && request.partnerInstructions() != null
                && request.partnerInstructions().length() > MAX_PARTNER_INSTRUCTIONS) {
            throw badRequest("partner_instructions is longer than " + MAX_PARTNER_INSTRUCTIONS + " characters");
        }

        // Find matter_id from notice
        var noticeRows = inTenantTx(tenantId, () -> jdbc.queryForList(
                "SELECT notice_id, matter_id FROM notices WHERE notice_id = :nid AND tenant_id = CAST(:tid AS uuid)",
                Map.of("nid", id, "tid", tenantId)));
        if (noticeRows.isEmpty()) {
            throw new NotFoundException("Notice not found: " + id);
        }

        UUID matterId = (UUID) noticeRows.get(0).get("matter_id");

        // Build job payload
        Map<String, Object> job = new HashMap<>();
        job.put("notice_id", id.toString());
        job.put("matter_id", matterId.toString());
        job.put("tenant_id", tenantId);
        job.put("user_id", userId);
        job.put("tone", tone);
        job.put("format_profile", formatProfile);
        job.put("partner_instructions", request != null && request.partnerInstructions() != null
                ? request.partnerInstructions() : "");
        job.put("include_cross_registration", request != null && Boolean.TRUE.equals(request.includeCrossRegistration()));

        Map<String, Object> result = workflowDispatcher.startGenerateDraft(job);

        UUID draftId = UUID.fromString((String) result.get("draftId"));
        int version = (int) result.getOrDefault("version", 1);
        String status = String.valueOf(result.getOrDefault("status", "draft"));
        boolean running = "generating".equals(status);

        if (!running) {
            // the legacy one-shot path finished here; the v7 run emits draft.generated when it completes
            inTenantTx(tenantId, () -> {
                auditService.emit(tenantId, userId, "draft.generated", "drafts", draftId.toString(),
                        null, Map.of("notice_id", id.toString(), "version", version), 1);
                return null;
            });
        }
        log.info("Draft {}: draft_id={} notice_id={} version={} tenant={}", running ? "started" : "generated", draftId, id,
                version, tenantId);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("draft_id", draftId);
        out.put("notice_id", id);
        out.put("matter_id", matterId);
        out.put("version", version);
        out.put("status", status);
        out.put("format_profile", formatProfile);
        out.put("citation_summary", result.getOrDefault("citationSummary", Map.of()));
        out.put("sections_kept", result.getOrDefault("sectionsKept", 0));
        return ResponseEntity.status(running ? HttpStatus.ACCEPTED : HttpStatus.CREATED).body(out);
    }

    // ---- GET /v1/drafts/{id}/status ----

    /**
     * The state of a draft run, for the website's polling: {@code status} ('generating', 'draft', 'failed', ...),
     * {@code failure_reason} of a stopped run and {@code cost_inr} spent so far (set when the run ends).
     */
    @GetMapping("/drafts/{id}/status")
    @Transactional(readOnly = true)
    public Map<String, Object> getDraftStatus(@PathVariable UUID id) {
        String tenantId = TenantContextHolder.getTenantId();
        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)", Map.of("tid", tenantId), String.class);
        var rows = jdbc.queryForList(
                """
                SELECT draft_id, matter_id, notice_id, version, status, failure_reason, cost_inr, generated_at
                FROM drafts WHERE draft_id = :did AND tenant_id = CAST(:tid AS uuid)
                """, Map.of("did", id, "tid", tenantId));
        if (rows.isEmpty()) throw new NotFoundException("draft not found");
        Map<String, Object> r = rows.get(0);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("draft_id", String.valueOf(r.get("draft_id")));
        out.put("matter_id", String.valueOf(r.get("matter_id")));
        out.put("notice_id", r.get("notice_id") != null ? r.get("notice_id").toString() : null);
        out.put("version", r.get("version"));
        out.put("status", r.get("status"));
        out.put("failure_reason", r.get("failure_reason"));
        out.put("cost_inr", r.get("cost_inr") instanceof Number n ? n.doubleValue() : null);
        out.put("generated_at", isoTimestamp(r.get("generated_at")));
        return out;
    }

    // ---- GET /v1/matters/{id}/drafts ----

    @GetMapping("/matters/{id}/drafts")
    @Transactional(readOnly = true)
    public Map<String, Object> listDrafts(@PathVariable UUID id) {
        return listDrafts(id, false);
    }

    /**
     * The matter's draft versions, newest first. Rows of a run in progress ('generating') or a run that stopped
     * ('failed') are not versions of the reply and are left out unless {@code include_failed=true} (the website opens
     * the newest version, which must be a complete draft).
     */
    @GetMapping(value = "/matters/{id}/drafts", params = "include_failed")
    @Transactional(readOnly = true)
    public Map<String, Object> listDrafts(@PathVariable UUID id,
                                          @RequestParam(name = "include_failed", defaultValue = "false") boolean includeFailed) {
        String tenantId = TenantContextHolder.getTenantId();

        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        // another firm's (or an unknown) matter is a 404, not an empty list
        if (jdbc.queryForList("SELECT matter_id FROM matters WHERE matter_id = :mid AND tenant_id = CAST(:tid AS uuid)",
                Map.of("mid", id, "tid", tenantId)).isEmpty()) {
            throw new NotFoundException("Matter not found: " + id);
        }

        List<Map<String, Object>> rows = jdbc.queryForList(
                """
                SELECT d.draft_id, d.version, d.status, d.tone, d.format_profile, d.notice_id,
                       d.model_used, d.prompt_version, d.failure_reason,
                       d.citation_summary::text AS citation_summary_json, d.generated_at,
                       u.name AS generated_by_name
                FROM drafts d
                LEFT JOIN users u ON u.user_id = d.generated_by_user_id
                WHERE d.matter_id = :mid AND d.tenant_id = CAST(:tid AS uuid)
                  AND (:includeFailed OR d.status NOT IN ('generating', 'failed'))
                ORDER BY d.version DESC
                """,
                Map.of("mid", id, "tid", tenantId, "includeFailed", includeFailed));

        List<Map<String, Object>> drafts = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("draft_id", String.valueOf(r.get("draft_id")));
            d.put("version", r.get("version"));
            d.put("status", r.get("status"));
            d.put("tone", r.get("tone"));
            d.put("format_profile", r.get("format_profile"));
            d.put("notice_id", r.get("notice_id") != null ? r.get("notice_id").toString() : null);
            d.put("model_used", r.get("model_used"));
            d.put("prompt_version", r.get("prompt_version"));
            d.put("citation_summary", readJson(r.get("citation_summary_json"), null));
            d.put("generated_at", isoTimestamp(r.get("generated_at")));
            d.put("generated_by_name", r.get("generated_by_name"));
            if (r.get("failure_reason") != null) d.put("failure_reason", r.get("failure_reason"));
            drafts.add(d);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("drafts", drafts);
        out.put("total", drafts.size());
        return out;
    }

    // ---- GET /v1/drafts/{id} ----

    @GetMapping("/drafts/{id}")
    @Transactional
    public Map<String, Object> getDraft(@PathVariable UUID id) {
        String tenantId = TenantContextHolder.getTenantId();

        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        var draftRows = jdbc.queryForList(
                """
                SELECT d.draft_id, d.matter_id, d.version, d.status, d.tone, d.format_profile, d.notice_id,
                       d.model_used, d.prompt_version, d.sections::text AS sections_json,
                       d.citation_summary::text AS citation_summary_json,
                       d.paragraph_to_source_map::text AS paragraph_to_source_map_json,
                       d.internal_partner_note, d.edits_log::text AS edits_log_json, d.generated_at,
                       d.failure_reason, d.cost_inr,
                       u.name AS generated_by_name
                FROM drafts d
                LEFT JOIN users u ON u.user_id = d.generated_by_user_id
                WHERE d.draft_id = :did AND d.tenant_id = CAST(:tid AS uuid)
                """,
                Map.of("did", id, "tid", tenantId));

        if (draftRows.isEmpty()) {
            throw new NotFoundException("draft not found");
        }
        Map<String, Object> row = draftRows.get(0);

        List<Map<String, Object>> citationRows = jdbc.queryForList(
                """
                SELECT citation_id, case_name, citation_string,
                       paragraph_referenced, proposition_for_which_cited,
                       status, source_url, verification_tier,
                       verified_paragraph_text, proposition_match_confidence,
                       verified_at, action_taken
                FROM citations
                WHERE draft_id = :did AND tenant_id = CAST(:tid AS uuid)
                ORDER BY status, case_name
                """,
                Map.of("did", id, "tid", tenantId));

        List<Map<String, Object>> citations = new ArrayList<>();
        for (Map<String, Object> c : citationRows) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("citation_id", String.valueOf(c.get("citation_id")));
            out.put("case_name", c.get("case_name"));
            out.put("citation_string", c.get("citation_string"));
            out.put("paragraph_referenced", c.get("paragraph_referenced"));
            out.put("proposition_for_which_cited", c.get("proposition_for_which_cited"));
            out.put("status", c.get("status"));
            out.put("source_url", c.get("source_url"));
            out.put("verification_tier", c.get("verification_tier"));
            out.put("verified_paragraph_text", c.get("verified_paragraph_text"));
            out.put("proposition_match_confidence",
                    c.get("proposition_match_confidence") instanceof Number n ? n.doubleValue() : null);
            out.put("verified_at", isoTimestamp(c.get("verified_at")));
            out.put("action_taken", c.get("action_taken"));
            citations.add(out);
        }

        Map<String, Object> draft = new LinkedHashMap<>();
        draft.put("draft_id", String.valueOf(row.get("draft_id")));
        draft.put("matter_id", String.valueOf(row.get("matter_id")));
        draft.put("version", row.get("version"));
        draft.put("status", row.get("status"));
        draft.put("tone", row.get("tone"));
        draft.put("format_profile", row.get("format_profile"));
        draft.put("notice_id", row.get("notice_id") != null ? row.get("notice_id").toString() : null);
        draft.put("model_used", row.get("model_used"));
        draft.put("prompt_version", row.get("prompt_version"));
        draft.put("sections", readJson(row.get("sections_json"), List.of()));
        draft.put("citation_summary", readJson(row.get("citation_summary_json"), Map.of()));
        draft.put("paragraph_to_source_map", readJson(row.get("paragraph_to_source_map_json"), List.of()));
        draft.put("internal_partner_note", row.get("internal_partner_note"));
        draft.put("edits_log", readJson(row.get("edits_log_json"), List.of()));
        draft.put("generated_at", isoTimestamp(row.get("generated_at")));
        draft.put("generated_by_name", row.get("generated_by_name"));
        draft.put("citations", citations);
        // a stopped run: the reason the partner sees; the run's spend (also on a complete v7 draft)
        draft.put("failure_reason", row.get("failure_reason"));
        draft.put("cost_inr", row.get("cost_inr") instanceof Number n ? n.doubleValue() : null);
        putFindings(draft, UUID.fromString(tenantId), id, row.get("status"));
        return draft;
    }

    /**
     * The draft's findings (blocking first), the open blocking ones, and whether the draft may be exported / approved.
     * A run in progress or a stopped run has no findings.
     */
    private void putFindings(Map<String, Object> draft, UUID tenantId, UUID draftId, Object status) {
        // whether the caller may override a finding (firm admins only; the override route checks again)
        com.noticedesk.api.security.AuthClaims caller = TenantContextHolder.get();
        draft.put("can_override", caller != null && caller.isAdmin());
        if (status != null && RUN_STATES.contains(status.toString())) {
            draft.put("findings", List.of());
            draft.put("open_blocking_count", 0);
            draft.put("blocked", false);
            return;
        }
        List<Map<String, Object>> openBlocking = findingsService.openBlocking(tenantId, draftId);
        draft.put("findings", findingsService.findings(tenantId, draftId).isEmpty() && !openBlocking.isEmpty()
                ? openBlocking : findingsService.findings(tenantId, draftId));
        draft.put("open_blocking_count", openBlocking.size());
        draft.put("blocked", !openBlocking.isEmpty());
        draft.put("blocked_reason", openBlocking.isEmpty() ? null : blockedMessage(openBlocking.size()));
    }

    static String blockedMessage(int n) {
        return n + " blocking finding" + (n == 1 ? " is" : "s are") + " open: the draft cannot be exported, approved or marked"
                + " final until " + (n == 1 ? "it is" : "they are") + " fixed in the text or overridden by a firm admin with a reason.";
    }

    /** 409 with the open blocking findings when the draft has any (export, approval, marking final). */
    private void refuseWhileBlocked(UUID tenantId, UUID draftId, String action) {
        List<Map<String, Object>> openBlocking = findingsService.openBlocking(tenantId, draftId);
        if (openBlocking.isEmpty()) return;
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("draft_id", draftId.toString());
        details.put("action", action);
        details.put("open_blocking_count", openBlocking.size());
        details.put("findings", openBlocking);
        throw new AppException("This draft cannot be " + action + ": " + blockedMessage(openBlocking.size()), "draft_blocked", 409, details);
    }

    // ---- GET /v1/drafts/{id}/findings ----

    @GetMapping("/drafts/{id}/findings")
    @Transactional
    public Map<String, Object> getFindings(@PathVariable UUID id) {
        String tenantId = TenantContextHolder.getTenantId();
        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)", Map.of("tid", tenantId), String.class);
        var rows = jdbc.queryForList("SELECT status FROM drafts WHERE draft_id = :did AND tenant_id = CAST(:tid AS uuid)",
                Map.of("did", id, "tid", tenantId));
        if (rows.isEmpty()) throw new NotFoundException("draft not found");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("draft_id", id.toString());
        putFindings(out, UUID.fromString(tenantId), id, rows.get(0).get("status"));
        return out;
    }

    // ---- GET /v1/drafts/{id}/issues ----

    /**
     * The draft's issues as the run matched and wrote them (issue_matches, one row per issue, restored real values):
     * issue number, kind, notice paragraphs, match status, chosen and alternate card ids, why, the "not this if" checks,
     * the facts to confirm with the client, flags, facts and the writer of the section; for an issue the system was unsure
     * about (phase A4), its candidates (card id, reason, and why the ready draft is not valid when so), the deciding facts
     * and, once a CA has chosen, the chosen card, who, when and the note. 404 for a draft of another firm (row-level
     * security and the tenant filter both apply).
     */
    @GetMapping("/drafts/{id}/issues")
    @Transactional
    public Map<String, Object> getIssues(@PathVariable UUID id) {
        String tenantId = TenantContextHolder.getTenantId();
        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)", Map.of("tid", tenantId), String.class);
        var rows = jdbc.queryForList("SELECT notice_id FROM drafts WHERE draft_id = :did AND tenant_id = CAST(:tid AS uuid)",
                Map.of("did", id, "tid", tenantId));
        if (rows.isEmpty()) throw new NotFoundException("draft not found");
        List<Map<String, Object>> issues = new java.util.ArrayList<>();
        for (Map<String, Object> r : com.noticedesk.api.service.IssueMatchStore.forDraft(jdbc, UUID.fromString(tenantId), id)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("issue_no", r.get("issue_no"));
            m.put("kind", r.get("kind"));
            m.put("status", r.get("status"));
            m.put("notice_paras", jsonValue(r.get("notice_paras")));
            m.put("card_ids", jsonValue(r.get("card_ids")));
            m.put("alternate_card_ids", jsonValue(r.get("alternate_card_ids")));
            m.put("why", r.get("why"));
            m.put("not_this_if", jsonValue(r.get("not_this_if")));
            m.put("facts_to_confirm", jsonValue(r.get("facts_to_confirm")));
            m.put("flags", jsonValue(r.get("flags")));
            m.put("facts", jsonValue(r.get("facts")));
            m.put("writer", r.get("writer"));
            m.put("rejected_card_id", r.get("rejected_card_id"));
            m.put("proposed_card_id", r.get("proposed_card_id"));
            m.put("status_reason", r.get("status_reason"));
            // phase A4: an unsure issue's candidates and deciding facts, and the CA's choice once made
            m.put("candidates", jsonValue(r.get("candidates")));
            m.put("deciding_facts", jsonValue(r.get("deciding_facts")));
            m.put("chosen_card_id", r.get("chosen_card_id"));
            m.put("chosen_by", r.get("chosen_by") != null ? r.get("chosen_by").toString() : null);
            m.put("chosen_at", r.get("chosen_at") != null ? r.get("chosen_at").toString() : null);
            m.put("chosen_note", r.get("chosen_note"));
            issues.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("draft_id", id.toString());
        out.put("notice_id", rows.get(0).get("notice_id") != null ? rows.get(0).get("notice_id").toString() : null);
        out.put("issues", issues);
        return out;
    }

    // ---- GET /v1/drafts/{id}/matching-log ----

    /**
     * The draft run's matching log (matching_logs, V42): the shortlist as shown to the matcher with label scores and ranks,
     * the cutoff settings, the title pass and matching call usage and cost, and the rank of each issue's chosen card. Firm
     * admins only (403 for a member); 404 for a draft of another firm, and when the run recorded no log.
     */
    @GetMapping("/drafts/{id}/matching-log")
    @Transactional
    public Map<String, Object> getMatchingLog(@PathVariable UUID id) {
        com.noticedesk.api.security.AuthClaims caller = TenantContextHolder.get();
        String tenantId = TenantContextHolder.getTenantId();
        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)", Map.of("tid", tenantId), String.class);
        var rows = jdbc.queryForList("SELECT notice_id FROM drafts WHERE draft_id = :did AND tenant_id = CAST(:tid AS uuid)",
                Map.of("did", id, "tid", tenantId));
        if (rows.isEmpty()) throw new NotFoundException("draft not found");
        if (caller == null || !caller.isAdmin()) {
            throw new com.noticedesk.api.exception.ForbiddenException("only a firm admin can read the matching log");
        }
        Map<String, Object> r = com.noticedesk.api.service.MatchingLogStore.forDraft(jdbc, UUID.fromString(tenantId), id);
        if (r == null) throw new NotFoundException("no matching log was recorded for this draft");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("draft_id", id.toString());
        out.put("notice_id", r.get("notice_id") != null ? r.get("notice_id").toString() : null);
        out.put("shortlist", jsonValue(r.get("shortlist")));
        out.put("calls", jsonValue(r.get("calls")));
        out.put("issues", jsonValue(r.get("issues")));
        out.put("summary", jsonValue(r.get("summary")));
        out.put("cost_inr", r.get("cost_inr"));
        out.put("created_at", r.get("created_at") != null ? r.get("created_at").toString() : null);
        return out;
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper ISSUE_JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    /** A JSONB column read as text, parsed; the raw text when it is not JSON. */
    static Object jsonValue(Object text) {
        if (text == null) return null;
        try {
            return ISSUE_JSON.readValue(text.toString(), Object.class);
        } catch (Exception e) {
            return text.toString();
        }
    }

    // ---- POST /v1/drafts/{id}/findings/{findingId}/override ----

    /**
     * A firm admin accepts ONE open finding with a written reason (who, when and why are stored and shown). Members get
     * 403; a missing or short reason is 422; a finding that is not open (closed, already overridden) is 409. There is no
     * route that overrides several findings at once.
     */
    @PostMapping("/drafts/{id}/findings/{findingId}/override")
    @Transactional
    public Map<String, Object> overrideFinding(@PathVariable UUID id, @PathVariable UUID findingId,
                                               @RequestBody(required = false) OverrideRequest request) {
        com.noticedesk.api.security.AuthClaims caller = TenantContextHolder.get();
        String tenantId = TenantContextHolder.getTenantId();
        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)", Map.of("tid", tenantId), String.class);
        var rows = jdbc.queryForList("SELECT status FROM drafts WHERE draft_id = :did AND tenant_id = CAST(:tid AS uuid)",
                Map.of("did", id, "tid", tenantId));
        if (rows.isEmpty()) throw new NotFoundException("draft not found");
        if (caller == null || !caller.isAdmin()) {
            throw new com.noticedesk.api.exception.ForbiddenException("only a firm admin can override a draft finding");
        }
        String reason = request != null && request.reason() != null ? request.reason().trim() : "";
        if (reason.length() < com.noticedesk.api.service.findings.DraftFindingsService.MIN_OVERRIDE_REASON) {
            throw new AppValidationException("a written reason of at least "
                    + com.noticedesk.api.service.findings.DraftFindingsService.MIN_OVERRIDE_REASON + " characters is required");
        }
        var result = findingsService.override(UUID.fromString(tenantId), id, findingId, caller.userId(), reason);
        switch (result) {
            case NOT_FOUND -> throw new NotFoundException("finding not found");
            case NOT_OPEN -> throw new AppException("this finding is not open (already closed or overridden)", "finding_not_open", 409);
            default -> { }
        }
        auditService.emit(tenantId, caller.userId(), "draft.finding_overridden", "drafts", id.toString(), null,
                Map.of("finding_id", findingId.toString(), "reason", reason), 2);
        log.info("Draft finding overridden: draft_id={} finding_id={} by={} tenant={}", id, findingId, caller.userId(), tenantId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("draft_id", id.toString());
        putFindings(out, UUID.fromString(tenantId), id, rows.get(0).get("status"));
        return out;
    }

    // ---- POST /v1/drafts/{id}/status and /approve ----

    /** Draft statuses that mean the reply is approved to leave the firm: blocked while a blocking finding is open. */
    static final List<String> APPROVED_STATUSES = List.of("client_review", "final", "filed");
    static final List<String> SETTABLE_STATUSES = List.of("draft", "partner_review", "client_review", "final", "filed");

    /** Approves the draft (status {@code final}). 409 while a blocking finding is open. */
    @PostMapping("/drafts/{id}/approve")
    @Transactional
    public Map<String, Object> approveDraft(@PathVariable UUID id) {
        return setStatus(id, new StatusRequest("final"));
    }

    /**
     * Moves the draft to a status. {@code client_review}, {@code final} and {@code filed} approve the reply and are
     * refused with 409 (and the findings) while a blocking finding is open; {@code draft} and {@code partner_review} are
     * always allowed. The change is recorded in approvals_log.
     */
    @PostMapping("/drafts/{id}/status")
    @Transactional
    public Map<String, Object> setStatus(@PathVariable UUID id, @RequestBody StatusRequest request) {
        String tenantId = TenantContextHolder.getTenantId();
        String userId = TenantContextHolder.getUserId();
        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)", Map.of("tid", tenantId), String.class);
        String target = request != null && request.status() != null ? request.status().trim() : "";
        if (!SETTABLE_STATUSES.contains(target)) {
            throw badRequest("status must be one of " + String.join(", ", SETTABLE_STATUSES));
        }
        var rows = jdbc.queryForList(
                "SELECT status, approvals_log::text AS approvals_json FROM drafts WHERE draft_id = :did AND tenant_id = CAST(:tid AS uuid)",
                Map.of("did", id, "tid", tenantId));
        if (rows.isEmpty()) throw new NotFoundException("draft not found");
        refuseRunState(rows.get(0).get("status"));
        if (APPROVED_STATUSES.contains(target)) {
            refuseWhileBlocked(UUID.fromString(tenantId), id, "final".equals(target) ? "marked final" : "approved");
        }
        @SuppressWarnings("unchecked")
        List<Object> log = new ArrayList<>((List<Object>) readJson(rows.get(0).get("approvals_json"), List.of()));
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("at", OffsetDateTime.now(ZoneOffset.UTC).toString());
        entry.put("user_id", userId);
        entry.put("from", rows.get(0).get("status"));
        entry.put("to", target);
        log.add(entry);
        jdbc.update(
                """
                UPDATE drafts SET status = :status, approvals_log = CAST(:log AS jsonb)
                WHERE draft_id = :did AND tenant_id = CAST(:tid AS uuid)
                """, Map.of("status", target, "log", toJsonString(log), "did", id, "tid", tenantId));
        auditService.emit(tenantId, userId, "draft.status_changed", "drafts", id.toString(),
                Map.of("status", String.valueOf(rows.get(0).get("status"))), Map.of("status", target), 2);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("draft_id", id.toString());
        out.put("status", target);
        return out;
    }

    // ---- PATCH /v1/drafts/{id}/section ----

    /**
     * Inline edit of one section's body_html. Creates a new draft version (the history stays
     * traceable); every other section, the citations, the source map and the internal note are
     * carried over. Nothing changes when the text and note are the same.
     */
    @PatchMapping("/drafts/{id}/section")
    @Transactional
    public Map<String, Object> editSection(
            @PathVariable UUID id,
            @RequestBody EditSectionRequest request) {

        String tenantId = TenantContextHolder.getTenantId();
        String userId = TenantContextHolder.getUserId();

        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        if (request.sectionNum() == null) {
            throw new AppValidationException("section_num is required");
        }
        if (request.bodyHtml() == null) {
            throw new AppValidationException("body_html is required");
        }

        var draftRows = jdbc.queryForList(
                """
                SELECT matter_id, sections::text AS sections_json,
                       citation_summary::text AS citation_summary_json,
                       paragraph_to_source_map::text AS paragraph_to_source_map_json,
                       internal_partner_note, tone, model_used, prompt_version,
                       edits_log::text AS edits_log_json, notice_id, format_profile, status
                FROM drafts WHERE draft_id = :did AND tenant_id = CAST(:tid AS uuid)
                """,
                Map.of("did", id, "tid", tenantId));

        if (draftRows.isEmpty()) {
            throw new NotFoundException("draft not found");
        }
        refuseRunState(draftRows.get(0).get("status"));

        Map<String, Object> existing = draftRows.get(0);
        UUID matterId = (UUID) existing.get("matter_id");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> sections = (List<Map<String, Object>>) readJson(existing.get("sections_json"), List.of());

        Map<String, Object> target = null;
        for (Map<String, Object> section : sections) {
            if (sectionNum(section) == request.sectionNum()) {
                target = section;
                break;
            }
        }
        if (target == null) {
            throw new AppValidationException("section " + request.sectionNum() + " not in this draft");
        }

        String beforeBody = target.get("body_html") != null ? target.get("body_html").toString() : "";
        String currentNote = (String) existing.get("internal_partner_note");
        if (beforeBody.equals(request.bodyHtml())
                && (request.internalPartnerNote() == null || request.internalPartnerNote().equals(currentNote))) {
            Map<String, Object> unchanged = new LinkedHashMap<>();
            unchanged.put("draft_id", id.toString());
            unchanged.put("changed", false);
            return unchanged;
        }

        List<Map<String, Object>> updatedSections = new ArrayList<>();
        for (Map<String, Object> section : sections) {
            Map<String, Object> copy = new LinkedHashMap<>(section);
            if (sectionNum(section) == request.sectionNum()) {
                copy.put("body_html", request.bodyHtml());
            }
            updatedSections.add(copy);
        }
        String newNote = request.internalPartnerNote() != null ? request.internalPartnerNote() : currentNote;

        Integer nextVersion = jdbc.queryForObject(
                "SELECT COALESCE(MAX(version), 0) + 1 FROM drafts WHERE matter_id = :mid AND tenant_id = CAST(:tid AS uuid)",
                Map.of("mid", matterId, "tid", tenantId),
                Integer.class);

        @SuppressWarnings("unchecked")
        List<Object> editsLog = new ArrayList<>((List<Object>) readJson(existing.get("edits_log_json"), List.of()));
        Map<String, Object> edit = new LinkedHashMap<>();
        edit.put("at", OffsetDateTime.now(ZoneOffset.UTC).toString());
        edit.put("user_id", userId);
        edit.put("section_num", request.sectionNum());
        edit.put("before_length", beforeBody.length());
        edit.put("after_length", request.bodyHtml().length());
        edit.put("type", "section_edit");
        editsLog.add(edit);

        Map<String, Object> params = new HashMap<>();
        params.put("mid", matterId);
        params.put("tid", tenantId);
        params.put("version", nextVersion);
        params.put("model", existing.get("model_used"));
        params.put("pv", existing.get("prompt_version"));
        params.put("tone", existing.get("tone"));
        params.put("sections", toJsonString(updatedSections));
        params.put("csum", toJsonString(readJson(existing.get("citation_summary_json"), Map.of())));
        params.put("pmap", toJsonString(readJson(existing.get("paragraph_to_source_map_json"), List.of())));
        params.put("note", newNote);
        params.put("edits", toJsonString(editsLog));
        params.put("uid", userId);
        // The edited version answers the same notice in the same format.
        params.put("notice_id", existing.get("notice_id"));
        params.put("format_profile", existing.get("format_profile"));
        UUID newDraftId = jdbc.queryForObject(
                """
                INSERT INTO drafts (tenant_id, matter_id, version, status, model_used, prompt_version, tone,
                                    sections, citation_summary, paragraph_to_source_map, internal_partner_note,
                                    edits_log, content, generated_at, generated_by_user_id, notice_id, format_profile)
                VALUES (CAST(:tid AS uuid), :mid, :version, 'draft', :model, :pv, :tone,
                        CAST(:sections AS jsonb), CAST(:csum AS jsonb), CAST(:pmap AS jsonb), :note,
                        CAST(:edits AS jsonb), CAST(:sections AS jsonb), NOW(), CAST(:uid AS uuid),
                        :notice_id, :format_profile)
                RETURNING draft_id
                """,
                params,
                UUID.class);

        // Copy the citation rows so the new version keeps them.
        jdbc.update(
                """
                INSERT INTO citations (tenant_id, draft_id, case_name, citation_string,
                                       paragraph_referenced, proposition_for_which_cited, status,
                                       source_url, verification_tier, verified_paragraph_text,
                                       proposition_match_confidence, verified_at, action_taken)
                SELECT tenant_id, :new_did, case_name, citation_string,
                       paragraph_referenced, proposition_for_which_cited, status,
                       source_url, verification_tier, verified_paragraph_text,
                       proposition_match_confidence, verified_at, action_taken
                FROM citations WHERE draft_id = :old_did AND tenant_id = CAST(:tid AS uuid)
                """,
                Map.of("new_did", newDraftId, "old_did", id, "tid", tenantId));

        // the deterministic checks run again on the edited text: findings that no longer apply close, overrides stay
        List<Map<String, Object>> findings = findingsService.carryForEdit(UUID.fromString(tenantId),
                (UUID) existing.get("notice_id"), id, newDraftId, nextVersion,
                com.noticedesk.api.service.findings.DraftFindingsService.toSections(updatedSections));

        auditService.emit(tenantId, userId, "draft.section_edited", "drafts", newDraftId.toString(),
                Map.of("source_draft_id", id.toString(), "section_num", request.sectionNum(),
                        "before_length", beforeBody.length()),
                Map.of("new_draft_id", newDraftId.toString(), "version", nextVersion,
                        "after_length", request.bodyHtml().length()), 1);

        log.info("Draft section edited: old_draft_id={} new_draft_id={} section={} tenant={}",
                id, newDraftId, request.sectionNum(), tenantId);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("draft_id", newDraftId.toString());
        out.put("version", nextVersion);
        out.put("source_draft_id", id.toString());
        out.put("changed", true);
        long openBlocking = findings.stream()
                .filter(f -> "blocking".equals(f.get("severity")) && "open".equals(f.get("status"))).count();
        out.put("open_blocking_count", openBlocking);
        out.put("findings", findings);
        return out;
    }

    private static int sectionNum(Map<String, Object> section) {
        Object n = section.get("num");
        if (n instanceof Number num) return num.intValue();
        try {
            return n != null ? Integer.parseInt(n.toString().strip()) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // ---- GET /v1/drafts/{id}/export ----

    @GetMapping("/drafts/{id}/export")
    @Transactional
    public ResponseEntity<byte[]> exportDraft(
            @PathVariable UUID id,
            @RequestParam(defaultValue = "reply") String mode) throws Exception {
        String tenantId = TenantContextHolder.getTenantId();

        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        // Load draft + matter + notice + client + registration + tenant info
        var draftRows = jdbc.queryForList(
                """
                SELECT d.draft_id, d.matter_id, d.version, d.sections::text AS sections_json,
                       d.internal_partner_note, d.status
                FROM drafts d WHERE d.draft_id = :did AND d.tenant_id = CAST(:tid AS uuid)
                """,
                Map.of("did", id, "tid", tenantId));

        if (draftRows.isEmpty()) {
            throw new NotFoundException("Draft not found: " + id);
        }

        Map<String, Object> draft = draftRows.get(0);
        refuseRunState(draft.get("status"));
        // a draft with an open blocking finding does not leave the system as a Word file (server-side, whatever the UI does)
        refuseWhileBlocked(UUID.fromString(tenantId), id, "exported");
        UUID matterId = (UUID) draft.get("matter_id");

        var matterRows = jdbc.queryForList(
                """
                SELECT m.matter_id, m.client_id, m.registration_id,
                       n.notice_id, n.law, n.document_type, n.din_or_rfn, n.due_date,
                       n.financial_year, n.assessment_year, n.authority,
                       c.legal_name AS client_legal_name, c.pan AS client_pan,
                       r.identifier_value AS registration_identifier,
                       r.registration_type, r.state_name AS registration_state_name
                FROM matters m
                JOIN notices n ON n.matter_id = m.matter_id
                JOIN clients c ON c.client_id = m.client_id
                JOIN client_registrations r ON r.registration_id = m.registration_id
                WHERE m.matter_id = :mid
                LIMIT 1
                """,
                Map.of("mid", matterId));

        if (matterRows.isEmpty()) {
            throw new NotFoundException("Matter context not found for draft: " + id);
        }

        Map<String, Object> context = new HashMap<>(matterRows.get(0));
        context.put("draft_version", draft.get("version"));
        context.put("tenant_id", tenantId);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> sections = (List<Map<String, Object>>) readJson(draft.get("sections_json"), List.of());
        String internalNote = draft.get("internal_partner_note") != null ? (String) draft.get("internal_partner_note") : "";

        String fyOrAy = context.get("financial_year") != null
                ? "FY " + context.get("financial_year")
                : (context.get("assessment_year") != null ? "AY " + context.get("assessment_year") : "—");
        DocxExportService.CoverSheetData cover = new DocxExportService.CoverSheetData(
                properties.getEnvironment(),
                (String) context.get("client_legal_name"),
                (String) context.get("client_pan"),
                (String) context.get("registration_type"),
                (String) context.get("registration_identifier"),
                (String) context.get("document_type"),
                fyOrAy,
                (String) context.get("authority"),
                context.get("due_date") != null ? context.get("due_date").toString() : null
        );
        String exportMode = List.of("filing", "client", "internal").contains(mode) ? mode : "reply";
        byte[] docxBytes;
        if ("client".equals(exportMode)) {
            docxBytes = docxExportService.renderDraftDocx(exportMode, cover, sections, internalNote);
        } else {
            // the partner-approved filing layout: the reply, then (except for "filing") the internal review sheet
            List<ReplyLayoutBuilder.Section> layoutSections = new ArrayList<>();
            for (Map<String, Object> sec : sections) {
                int num = sec.get("num") instanceof Number n ? n.intValue() : 0;
                layoutSections.add(new ReplyLayoutBuilder.Section(num, String.valueOf(sec.getOrDefault("title", "")),
                        String.valueOf(sec.getOrDefault("body_html", ""))));
            }
            docxBytes = docxExportService.renderReplyDocx(ReplyLayoutBuilder.build(layoutSections), !"filing".equals(exportMode));
        }

        String filename = String.format("draft_%s_v%s.docx", id, draft.get("version"));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document"));
        headers.setContentDisposition(ContentDisposition.attachment().filename(filename).build());

        log.info("Draft exported: draft_id={} tenant={}", id, tenantId);

        return new ResponseEntity<>(docxBytes, headers, HttpStatus.OK);
    }

    // ---- Helpers ----

    /** A 409 for a draft row that is not a complete draft (a run in progress or a run that stopped). */
    static void refuseRunState(Object status) {
        if (status != null && RUN_STATES.contains(status.toString())) {
            throw new AppException("this draft is " + status + ", not a complete draft; generate the draft again",
                    "draft_not_complete", 409);
        }
    }

    private <T> T inTenantTx(String tenantId, java.util.function.Supplier<T> work) {
        java.util.function.Supplier<T> withTenant = () -> {
            jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)", Map.of("tid", tenantId), String.class);
            return work.get();
        };
        return transactionTemplate != null ? transactionTemplate.execute(s -> withTenant.get()) : withTenant.get();
    }

    private String toJsonString(Object obj) {
        try {
            return JSON.writeValueAsString(obj);
        } catch (Exception e) {
            return "[]";
        }
    }

    /** The value when it is one of {@code allowed}, the default when absent or blank; otherwise a 400. */
    static String choice(String value, List<String> allowed, String defaultValue, String field) {
        if (value == null || value.isBlank()) return defaultValue;
        if (!allowed.contains(value)) {
            throw badRequest(field + " must be one of " + String.join(", ", allowed) + " (got: " + value + ")");
        }
        return value;
    }

    private static AppException badRequest(String message) {
        return new AppException(message, "validation_error", 400);
    }

    /** A JSONB column selected as text, parsed; the fallback when it is NULL or unreadable. */
    static Object readJson(Object text, Object fallback) {
        if (text == null) return fallback;
        try {
            Object value = JSON.readValue(text.toString(), Object.class);
            return value != null ? value : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }

    static String isoTimestamp(Object value) {
        if (value == null) return null;
        if (value instanceof java.sql.Timestamp ts) return ts.toInstant().toString();
        return value.toString();
    }

    // ---- Request records ----

    /** Body of the override route: the admin's written reason (mandatory). */
    public record OverrideRequest(String reason) {}

    /** Body of the status route. */
    public record StatusRequest(String status) {}

    /** The website sends snake_case (section_num, body_html, internal_partner_note); camelCase is still accepted. */
    public record EditSectionRequest(
            @JsonProperty("section_num") @JsonAlias("sectionNum") Integer sectionNum,
            @JsonProperty("body_html") @JsonAlias("bodyHtml") String bodyHtml,
            @JsonProperty("internal_partner_note") @JsonAlias("internalPartnerNote") String internalPartnerNote) {}

    /**
     * The website sends snake_case (partner_instructions, include_cross_registration, format_profile);
     * camelCase is still accepted.
     */
    public record GenerateDraftRequest(
            String tone,
            @JsonProperty("partner_instructions") @JsonAlias("partnerInstructions") String partnerInstructions,
            @JsonProperty("include_cross_registration") @JsonAlias("includeCrossRegistration") Boolean includeCrossRegistration,
            @JsonProperty("format_profile") @JsonAlias("formatProfile") String formatProfile) {}
}
