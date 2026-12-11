package com.noticedesk.api.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.CitationVerificationAgent.VerifiedCitation;
import com.noticedesk.api.agent.DraftingAgent.DraftSection;
import com.noticedesk.api.exception.AppException;
import com.noticedesk.api.exception.NotFoundException;
import com.noticedesk.api.service.AuditService;
import com.noticedesk.api.service.DraftingPipelineResult;
import com.noticedesk.api.service.V7DraftPipelineService;
import com.noticedesk.api.service.V7DraftPipelineService.DraftOutcome;
import com.noticedesk.api.service.V7DraftPipelineService.DraftRunFailedException;
import com.noticedesk.api.service.matching.DraftCheckService;
import com.noticedesk.api.service.privacy.AnonymisationMap;
import com.noticedesk.api.service.privacy.KnownIdentifiers;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The website's draft button on the v7 pipeline (POST /v1/notices/{id}/draft through {@link WorkflowDispatcher}).
 * <ol>
 *   <li>a draft row is created as {@code generating} in its own short transaction (so a failure can always be
 *       recorded on it);</li>
 *   <li>the notice's WHOLE text and the client's identifiers are read, and {@link V7DraftPipelineService} runs
 *       outside any database transaction (the model calls take minutes);</li>
 *   <li>success: one transaction stores the restored sections, partner note, citations, check flags, AI section
 *       records and the run's cost, and sets the row to {@code draft};</li>
 *   <li>failure (any stage, the cost cap, the privacy check): the row is set to {@code failed} with the reason and
 *       the cost so far, nothing half-written is stored, and the request ends with HTTP 422 whose
 *       {@code error.message} is the reason (the website shows it). There is no fallback to the one-shot path.</li>
 * </ol>
 * The website starts a run with {@link #start}: the row is created (at most one {@code generating} row per notice,
 * enforced by a unique index, V36, so a second click is a 409 and never a second paid run), the run continues on the
 * {@link DraftRunExecutor} and the POST answers 202 at once; the website polls {@code GET /v1/drafts/{id}/status}.
 * {@link #run} is the same run done synchronously (tests, tools). A run left {@code generating} by a server restart
 * is set to {@code failed} at startup ({@link #failOrphanedRuns}).
 */
@Slf4j
@Service
public class V7DraftRunner {

    public static final String STATUS_GENERATING = "generating";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_COMPLETE = "draft";
    public static final String MODEL_LABEL = "v7";

    private final NamedParameterJdbcTemplate jdbc;
    private final V7DraftPipelineService service;
    private final DraftCheckService draftCheckService;
    private final AuditService auditService;
    private final ObjectMapper om;
    private final TransactionTemplate tx;

    /** Stores the draft's findings (blocking / warning) and its check context; absent only in narrow unit tests. */
    private com.noticedesk.api.service.findings.DraftFindingsService findingsService;

    @Autowired(required = false)
    public void setFindingsService(com.noticedesk.api.service.findings.DraftFindingsService findingsService) {
        this.findingsService = findingsService;
    }

    @Autowired
    public V7DraftRunner(NamedParameterJdbcTemplate jdbc, V7DraftPipelineService service, DraftCheckService draftCheckService,
                         AuditService auditService, ObjectMapper om, @Autowired(required = false) TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.service = service;
        this.draftCheckService = draftCheckService;
        this.auditService = auditService;
        this.om = om != null ? om : new ObjectMapper();
        this.tx = tx;
    }

    /** Same job map and result map as {@link WorkflowDispatcher#dispatchGenerateDraft}; the whole run on this thread. */
    public Map<String, Object> run(Map<String, Object> job) {
        UUID tenantId = UUID.fromString((String) job.get("tenant_id"));
        UUID noticeId = UUID.fromString((String) job.get("notice_id"));
        String userId = (String) job.get("user_id");

        // 1. the row exists before any model call, so whatever happens it ends in a clear state
        Map<String, Object> created = createRowOrConflict(tenantId, noticeId, job);
        UUID draftId = (UUID) created.get("draft_id");
        int version = (int) created.get("version");
        log.info("v7_draft_started draft_id={} notice_id={} version={} tenant={}", draftId, noticeId, version, tenantId);
        String problem = preflightProblem(job);
        if (problem != null) throw fail(tenantId, userId, noticeId, draftId, version, problem, BigDecimal.ZERO);
        return execute(job, draftId, version);
    }

    /**
     * Starts the run and returns at once: the {@code generating} row is created (409 when the notice already has a
     * run in progress), the pre-flight checks run (a problem fails the row at zero cost and answers 422), and the
     * model work continues on {@code executor} as the caller. Returns {@code draftId}, {@code version} and
     * {@code status = generating}.
     */
    public Map<String, Object> start(Map<String, Object> job, DraftRunExecutor executor) {
        UUID tenantId = UUID.fromString((String) job.get("tenant_id"));
        UUID noticeId = UUID.fromString((String) job.get("notice_id"));
        String userId = (String) job.get("user_id");

        Map<String, Object> created = createRowOrConflict(tenantId, noticeId, job);
        UUID draftId = (UUID) created.get("draft_id");
        int version = (int) created.get("version");
        log.info("v7_draft_started draft_id={} notice_id={} version={} tenant={} (background)", draftId, noticeId, version, tenantId);
        String problem = preflightProblem(job);
        if (problem != null) throw fail(tenantId, userId, noticeId, draftId, version, problem, BigDecimal.ZERO);

        com.noticedesk.api.security.AuthClaims caller = com.noticedesk.api.security.TenantContextHolder.get();
        com.noticedesk.api.security.AuthClaims claims = caller != null && tenantId.toString().equals(caller.tenantId())
                ? caller : new com.noticedesk.api.security.AuthClaims(userId, tenantId.toString(), null);
        try {
            executor.submit(claims, () -> {
                try {
                    execute(job, draftId, version);
                } catch (AppException e) {
                    // already recorded on the row (failed, with the reason the website shows)
                    log.info("v7_draft_background_failed draft_id={} reason={}", draftId, e.getMessage());
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            throw fail(tenantId, userId, noticeId, draftId, version,
                    "Too many drafts are being generated at the moment; no model call was made. Try again in a few minutes.",
                    BigDecimal.ZERO);
        }
        Map<String, Object> out = new HashMap<>();
        out.put("draftId", draftId.toString());
        out.put("version", version);
        out.put("status", STATUS_GENERATING);
        return out;
    }

    /**
     * Checks made before any model call (models configured and priced, OCR not the stub, the catalogue loaded); the
     * first problem found as the partner-facing reason, or null. Empty here; see the checks registered with
     * {@link #addPreflightCheck}.
     */
    String preflightProblem(Map<String, Object> job) {
        for (java.util.function.Function<Map<String, Object>, String> check : preflightChecks) {
            String problem = check.apply(job);
            if (problem != null && !problem.isBlank()) return problem;
        }
        return null;
    }

    private final List<java.util.function.Function<Map<String, Object>, String>> preflightChecks = new ArrayList<>();

    /** Adds a pre-flight check (returns the problem, or null when fine). */
    public void addPreflightCheck(java.util.function.Function<Map<String, Object>, String> check) {
        if (check != null) preflightChecks.add(check);
    }

    /** The generating row, or a 409 when the notice already has a run in progress (unique index, V36). */
    private Map<String, Object> createRowOrConflict(UUID tenantId, UUID noticeId, Map<String, Object> job) {
        UUID matterId = UUID.fromString((String) job.get("matter_id"));
        String userId = (String) job.get("user_id");
        try {
            return inTx(tenantId, () -> createGeneratingRow(tenantId, matterId, noticeId, userId, job));
        } catch (org.springframework.dao.DuplicateKeyException e) {
            List<UUID> running = inTx(tenantId, () -> jdbc.queryForList(
                    "SELECT draft_id FROM drafts WHERE notice_id = :nid AND status = 'generating' AND tenant_id = CAST(:tid AS uuid)",
                    Map.of("nid", noticeId, "tid", tenantId.toString()), UUID.class));
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("notice_id", noticeId.toString());
            if (!running.isEmpty()) details.put("draft_id", running.get(0).toString());
            details.put("status", STATUS_GENERATING);
            throw new AppException("A draft is already being generated for this notice. Wait for it to finish; no second "
                    + "run was started.", "draft_in_progress", 409, details);
        }
    }

    /** The model work and the stored result of a run whose row exists; throws the 422 of {@link #fail} on failure. */
    Map<String, Object> execute(Map<String, Object> job, UUID draftId, int version) {
        UUID tenantId = UUID.fromString((String) job.get("tenant_id"));
        UUID noticeId = UUID.fromString((String) job.get("notice_id"));
        String userId = (String) job.get("user_id");

        DraftOutcome outcome;
        try {
            // 2. the whole notice text and the client's identifiers (read in a short transaction, RLS tenant set)
            V7DraftPipelineService.DraftRequest request = inTx(tenantId, () -> loadRequest(tenantId, noticeId, draftId, job));
            outcome = service.run(request);
            // 3. the stored draft must hold real values only
            String leftover = placeholderLeft(outcome);
            if (leftover != null) {
                throw new DraftRunFailedException(leftover, outcome.spentInr(), null);
            }
        } catch (DraftRunFailedException e) {
            throw fail(tenantId, userId, noticeId, draftId, version, e.getMessage(), e.spentInr());
        } catch (RuntimeException e) {
            log.error("v7_draft_error draft_id={}", draftId, e);
            throw fail(tenantId, userId, noticeId, draftId, version, "The draft could not be generated ("
                    + e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "") + ").", null);
        }

        try {
            inTx(tenantId, () -> {
                storeComplete(tenantId, noticeId, draftId, outcome);
                return null;
            });
        } catch (RuntimeException e) {
            log.error("v7_draft_store_failed draft_id={}", draftId, e);
            throw fail(tenantId, userId, noticeId, draftId, version, "The draft was generated but could not be saved ("
                    + e.getClass().getSimpleName() + "). Retry the draft.", outcome.spentInr());
        }

        DraftingPipelineResult r = outcome.restored();
        log.info("v7_draft_complete draft_id={} version={} sections={} cost_inr={}", draftId, version,
                r.draft().sections().size(), outcome.spentInr());
        if (auditService != null) {
            try {
                inTx(tenantId, () -> {
                    auditService.emit(tenantId.toString(), userId, "draft.generated", "drafts", draftId.toString(), null,
                            Map.of("notice_id", noticeId.toString(), "version", version), 1);
                    return null;
                });
            } catch (RuntimeException e) {
                log.warn("v7_draft_audit_failed draft_id={}: {}", draftId, e.getMessage());
            }
        }
        Map<String, Object> out = new HashMap<>();
        out.put("draftId", draftId.toString());
        out.put("version", version);
        out.put("citationSummary", r.citationSummary() != null ? r.citationSummary() : Map.of());
        out.put("sectionsKept", r.draft().sections().size());
        return out;
    }

    // ------------------------------------------------------------------ steps

    private Map<String, Object> createGeneratingRow(UUID tenantId, UUID matterId, UUID noticeId, String userId, Map<String, Object> job) {
        Integer max = jdbc.queryForObject(
                "SELECT COALESCE(MAX(version), 0) FROM drafts WHERE matter_id = :mid",
                Map.of("mid", matterId), Integer.class);
        int version = (max != null ? max : 0) + 1;
        Map<String, Object> p = new HashMap<>();
        p.put("tid", tenantId.toString());
        p.put("mid", matterId);
        p.put("version", version);
        p.put("model", MODEL_LABEL);
        p.put("userId", userId != null ? UUID.fromString(userId) : null);
        p.put("tone", job.get("tone"));
        p.put("noticeId", noticeId);
        p.put("formatProfile", job.getOrDefault("format_profile", "full_submission"));
        UUID draftId = jdbc.queryForObject(
                """
                INSERT INTO drafts
                    (tenant_id, matter_id, version, status, content, sections, model_used, prompt_version,
                     generated_by_user_id, tone, notice_id, format_profile, generated_at)
                VALUES
                    (CAST(:tid AS uuid), :mid, :version, 'generating', CAST('[]' AS jsonb), CAST('[]' AS jsonb), :model, :model,
                     :userId, :tone, :noticeId, :formatProfile, NOW())
                RETURNING draft_id
                """, p, UUID.class);
        Map<String, Object> out = new HashMap<>();
        out.put("draft_id", draftId);
        out.put("version", version);
        return out;
    }

    /** The notice row, the client's identifiers and the whole notice text (no excerpt cut). */
    V7DraftPipelineService.DraftRequest loadRequest(UUID tenantId, UUID noticeId, UUID draftId, Map<String, Object> job) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                """
                SELECT n.notice_id, n.matter_id, n.document_type, n.issue_date, n.financial_year,
                       n.notice_number, n.due_date, n.authority,
                       COALESCE(n.raw_extracted_json->>'section', n.raw_extracted_json->>'notice_section') AS stored_section,
                       c.legal_name, c.trade_name, c.pan, c.email, c.phone,
                       r.identifier_value, r.registration_type,
                       ib.ocr_text AS inbox_text
                FROM notices n
                JOIN matters m ON m.matter_id = n.matter_id
                JOIN clients c ON c.client_id = m.client_id
                JOIN client_registrations r ON r.registration_id = m.registration_id
                LEFT JOIN documents_inbox ib ON ib.inbox_id = n.source_inbox_id
                WHERE n.notice_id = :nid AND n.tenant_id = CAST(:tid AS uuid)
                LIMIT 1
                """, Map.of("nid", noticeId, "tid", tenantId.toString()));
        if (rows.isEmpty()) throw new NotFoundException("Notice not found: " + noticeId);
        Map<String, Object> row = rows.get(0);
        String text = str(row.get("inbox_text"));
        if (text == null || text.isBlank()) {
            // a notice added through the matter's documents: the newest extracted text of that matter
            List<String> docs = jdbc.queryForList(
                    """
                    SELECT extracted_text FROM documents
                    WHERE matter_id = :mid AND extracted_text IS NOT NULL AND deleted_at IS NULL
                    ORDER BY uploaded_at DESC LIMIT 1
                    """, Map.of("mid", row.get("matter_id")), String.class);
            text = docs.isEmpty() ? null : docs.get(0);
        }
        Object instructions = job.get("partner_instructions");
        // the upload parse's facts are a fallback only: the pipeline reads the header (section, stage, number, dates,
        // period, FY, authority) from the whole notice text first (NoticeHeaderReader). Its total demand is not passed.
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put("notice_number", str(row.get("notice_number")));
        stored.put("reply_due_date", str(row.get("due_date")));
        stored.put("authority", str(row.get("authority")));
        return new V7DraftPipelineService.DraftRequest(tenantId, noticeId, draftId, text, knownIdentifiers(row),
                str(row.get("document_type")), str(row.get("stored_section")), str(row.get("issue_date")),
                str(row.get("financial_year")), (String) job.get("tone"),
                instructions != null && !instructions.toString().isBlank() ? instructions.toString() : null, stored);
    }

    /** The client's identifiers from the firm's records: anonymised wherever they appear, never sent to a model. */
    public static KnownIdentifiers knownIdentifiers(Map<String, Object> row) {
        KnownIdentifiers k = new KnownIdentifiers()
                .add(AnonymisationMap.KIND_TAXPAYER_NAME, multiWord(str(row.get("legal_name"))))
                .add(AnonymisationMap.KIND_TAXPAYER_NAME, multiWord(str(row.get("trade_name"))))
                .add(AnonymisationMap.KIND_PAN, str(row.get("pan")))
                .add(AnonymisationMap.KIND_EMAIL, str(row.get("email")))
                .add(AnonymisationMap.KIND_PHONE, str(row.get("phone")));
        String id = str(row.get("identifier_value"));
        if (id != null) {
            k.add(id.strip().length() == 15 ? AnonymisationMap.KIND_GSTIN : AnonymisationMap.KIND_REFERENCE, id);
        }
        return k;
    }

    /** Why the restored result still carries a placeholder (it must not be stored), or null. */
    static String placeholderLeft(DraftOutcome outcome) {
        AnonymisationMap map = outcome.notice().map();
        DraftingPipelineResult r = outcome.restored();
        for (DraftSection s : r.draft().sections()) {
            if (V7DraftPipelineService.carriesPlaceholder(s.title(), map) || V7DraftPipelineService.carriesPlaceholder(s.bodyHtml(), map)) {
                return "The real client details could not be put back into section " + s.num() + "; the draft was not saved.";
            }
        }
        if (V7DraftPipelineService.carriesPlaceholder(r.draft().internalPartnerNote(), map)) {
            return "The real client details could not be put back into the partner note; the draft was not saved.";
        }
        return null;
    }

    private void storeComplete(UUID tenantId, UUID noticeId, UUID draftId, DraftOutcome outcome) {
        DraftingPipelineResult r = outcome.restored();
        List<Map<String, Object>> sections = new ArrayList<>();
        for (DraftSection s : r.draft().sections()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("num", s.num());
            m.put("title", s.title());
            m.put("body_html", s.bodyHtml());
            sections.add(m);
        }
        Map<String, Object> p = new HashMap<>();
        p.put("did", draftId);
        p.put("tid", tenantId.toString());
        p.put("sections", json(sections));
        p.put("csum", json(r.citationSummary() != null ? r.citationSummary() : Map.of()));
        p.put("pmap", json(r.paragraphSourceMap() != null ? r.paragraphSourceMap() : List.of()));
        p.put("note", r.draft().internalPartnerNote());
        p.put("model", r.draft().model() != null ? MODEL_LABEL + ":" + r.draft().model() : MODEL_LABEL);
        p.put("pv", r.draft().promptVersion());
        p.put("cost", outcome.spentInr());
        int updated = jdbc.update(
                """
                UPDATE drafts
                SET status = 'draft', sections = CAST(:sections AS jsonb), content = CAST(:sections AS jsonb),
                    citation_summary = CAST(:csum AS jsonb), paragraph_to_source_map = CAST(:pmap AS jsonb),
                    internal_partner_note = :note, model_used = :model, prompt_version = :pv, cost_inr = :cost,
                    failure_reason = NULL, generated_at = NOW()
                WHERE draft_id = :did AND tenant_id = CAST(:tid AS uuid) AND status = 'generating'
                """, p);
        if (updated != 1) throw new IllegalStateException("draft row " + draftId + " is no longer generating");

        // one issue_matches row per issue, restored text only; a failure never fails the draft but is a warning finding
        List<com.noticedesk.api.model.matching.DraftCheckResult> checks = new ArrayList<>(
                r.checkResults() != null ? r.checkResults() : List.of());
        com.noticedesk.api.model.matching.DraftCheckResult notSaved = storeIssueMatches(tenantId, noticeId, draftId, outcome);
        if (notSaved != null) checks.add(notSaved);
        // the matching log (Guardrail 4), restored values only; a failure is a warning, never a failed draft
        com.noticedesk.api.model.matching.DraftCheckResult logNotSaved = storeMatchingLog(tenantId, noticeId, draftId, outcome);
        if (logNotSaved != null) checks.add(logNotSaved);
        draftCheckService.persistDraftFlags(tenantId, noticeId, draftId, checks);
        service.pipeline().persistAiIssueSections(tenantId, noticeId, draftId, r.aiIssueSections());
        for (VerifiedCitation vc : r.citations()) {
            Map<String, Object> cp = new HashMap<>();
            cp.put("tid", tenantId.toString());
            cp.put("did", draftId);
            cp.put("case", vc.caseName());
            cp.put("cs", vc.citationString());
            cp.put("prop", vc.rawText());
            cp.put("status", vc.status());
            cp.put("url", vc.sourceUrl());
            cp.put("ptext", vc.verifiedParagraphText());
            cp.put("conf", vc.propositionMatchConfidence());
            cp.put("act", vc.actionTaken());
            jdbc.update(
                    """
                    INSERT INTO citations (tenant_id, draft_id, case_name, citation_string, proposition_for_which_cited,
                                           status, source_url, verification_tier, verified_paragraph_text,
                                           proposition_match_confidence, verified_at, action_taken)
                    VALUES (CAST(:tid AS uuid), :did, :case, :cs, :prop, :status, :url, 1, :ptext, :conf, NOW(), :act)
                    """, cp);
        }
        if (findingsService != null) {
            // the checks' findings, plus leftover anonymisation tokens checked on the restored text, and the context the
            // checks need to run again when the text is edited
            findingsService.storeForNewDraft(tenantId, noticeId, draftId, checks,
                    com.noticedesk.api.service.findings.DraftFindingsService.toSections(sections), r.checkContext());
        }
        jdbc.update("UPDATE notices SET lifecycle_status = 'in_progress' WHERE notice_id = :nid AND lifecycle_status = 'issued'",
                Map.of("nid", noticeId));
    }

    /** Check name of the warning raised when the run's issue matches could not be stored. */
    public static final String CHECK_ISSUE_MATCHES_NOT_SAVED = "FLAG_ISSUE_MATCHES_NOT_SAVED";

    /**
     * Stores the run's issue matches (restored) inside a savepoint of the store transaction. Null when stored (or there
     * are none), else the warning check row for the draft's findings; the draft is stored either way.
     */
    com.noticedesk.api.model.matching.DraftCheckResult storeIssueMatches(UUID tenantId, UUID noticeId, UUID draftId,
                                                                          DraftOutcome outcome) {
        List<com.noticedesk.api.service.IssueMatchRecord> records = outcome.restored().issueMatches();
        if (records == null || records.isEmpty()) return null;
        String reason = null;
        AnonymisationMap map = outcome.notice() != null ? outcome.notice().map() : null;
        for (com.noticedesk.api.service.IssueMatchRecord m : records) {
            for (String t : m.texts()) {
                if (V7DraftPipelineService.carriesPlaceholder(t, map)) {
                    reason = "issue #" + m.issueNo() + " still carries an anonymisation placeholder after the real details were"
                            + " put back, and placeholders are never stored";
                    break;
                }
            }
            if (reason != null) break;
        }
        if (reason == null) {
            reason = com.noticedesk.api.service.IssueMatchStore.saveInSavepoint(jdbc, om, tenantId, noticeId, draftId, records);
        }
        if (reason == null) return null;
        log.warn("v7_draft_issue_matches_not_saved draft_id={} reason={}", draftId, reason);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("flag", "warn:issue_matches_not_saved");
        d.put("issues", records.size());
        d.put("reason", reason);
        return new com.noticedesk.api.model.matching.DraftCheckResult(CHECK_ISSUE_MATCHES_NOT_SAVED, "warn", false, d);
    }

    /**
     * Stores the run's matching log (restored) inside a savepoint of the store transaction. Null when stored, or when the
     * pipeline built none (it has already raised its warning); else the warning check row. Never throws.
     */
    com.noticedesk.api.model.matching.DraftCheckResult storeMatchingLog(UUID tenantId, UUID noticeId, UUID draftId, DraftOutcome outcome) {
        Map<String, Object> logMap = outcome.restored().matchingLog();
        if (logMap == null || logMap.isEmpty()) return null;
        String reason;
        try {
            AnonymisationMap map = outcome.notice() != null ? outcome.notice().map() : null;
            String json = om.writeValueAsString(logMap);
            reason = V7DraftPipelineService.carriesPlaceholder(json, map)
                    ? "the log still carries an anonymisation placeholder after the real details were put back, and placeholders are never stored"
                    : com.noticedesk.api.service.MatchingLogStore.saveInSavepoint(jdbc, om, tenantId, noticeId, draftId, logMap);
        } catch (Exception e) {
            reason = e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "");
        }
        if (reason == null) return null;
        log.warn("v7_draft_matching_log_not_saved draft_id={} reason={}", draftId, reason);
        return com.noticedesk.api.service.V7DraftingPipelineService.matchingLogWarning("not saved: " + reason);
    }

    /** Marks the row failed with the reason (in its own transaction) and returns the 422 the website shows. */
    private AppException fail(UUID tenantId, String userId, UUID noticeId, UUID draftId, int version, String reason,
                              BigDecimal spentInr) {
        String why = reason != null && !reason.isBlank() ? reason : "The draft could not be generated.";
        log.warn("v7_draft_failed draft_id={} notice_id={} reason={}", draftId, noticeId, why);
        try {
            inTx(tenantId, () -> {
                Map<String, Object> p = new HashMap<>();
                p.put("did", draftId);
                p.put("tid", tenantId.toString());
                p.put("reason", why);
                p.put("cost", spentInr);
                jdbc.update(
                        """
                        UPDATE drafts SET status = 'failed', failure_reason = :reason, cost_inr = :cost,
                               sections = CAST('[]' AS jsonb), content = CAST('[]' AS jsonb)
                        WHERE draft_id = :did AND tenant_id = CAST(:tid AS uuid)
                        """, p);
                if (auditService != null) {
                    auditService.emit(tenantId.toString(), userId, "draft.failed", "drafts", draftId.toString(), null,
                            Map.of("notice_id", noticeId.toString(), "version", version), 1);
                }
                return null;
            });
        } catch (RuntimeException e) {
            log.error("v7_draft_fail_mark_failed draft_id={}", draftId, e);
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("draft_id", draftId.toString());
        details.put("version", version);
        details.put("status", STATUS_FAILED);
        details.put("failure_reason", why);
        return new AppException(why, "draft_failed", 422, details);
    }

    /** The reason stored on a run the server stopped in the middle of (restart or crash). */
    public static final String ORPHANED_REASON = "The server restarted while this draft was being generated, so the run "
            + "stopped part-way. Nothing was saved from it; the model calls made before the restart may have been billed. "
            + "Generate the draft again.";

    /**
     * Marks every {@code generating} row failed with {@link #ORPHANED_REASON}: called once at startup, when no run can
     * be in progress (one server instance). Per tenant, because drafts is row-level secured.
     */
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void failOrphanedRunsAtStartup() {
        try {
            int n = failOrphanedRuns();
            if (n > 0) log.warn("v7_draft_startup: {} draft run(s) left generating by the previous server marked failed", n);
        } catch (RuntimeException e) {
            log.warn("v7_draft_startup: could not check for orphaned draft runs: {}", e.getMessage());
        }
    }

    public int failOrphanedRuns() {
        int total = 0;
        for (UUID tenantId : jdbc.queryForList("SELECT tenant_id FROM tenants", Map.of(), UUID.class)) {
            Integer n = inTx(tenantId, () -> jdbc.update("""
                    UPDATE drafts SET status = 'failed', failure_reason = :reason
                    WHERE status = 'generating' AND tenant_id = CAST(:tid AS uuid)
                    """, Map.of("reason", ORPHANED_REASON, "tid", tenantId.toString())));
            if (n != null && n > 0) {
                log.warn("v7_draft_orphans_failed tenant={} rows={}", tenantId, n);
                total += n;
            }
        }
        return total;
    }

    // ------------------------------------------------------------------ helpers

    private <T> T inTx(UUID tenantId, Supplier<T> work) {
        Supplier<T> withTenant = () -> {
            jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)", Map.of("tid", tenantId.toString()), String.class);
            return work.get();
        };
        return tx != null ? tx.execute(status -> withTenant.get()) : withTenant.get();
    }

    private String json(Object o) {
        try {
            return om.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException("could not serialise draft data", e);
        }
    }

    /**
     * A name of one word (a trade name such as a single common word) is left to the anonymiser's layout pass: as a known
     * value it would be replaced in ordinary text and refuse prompts that use the word in its plain sense.
     */
    private static String multiWord(String name) {
        return name != null && name.strip().contains(" ") ? name : null;
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }
}
