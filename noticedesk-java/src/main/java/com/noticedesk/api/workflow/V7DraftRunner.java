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
 * The run is synchronous: the website awaits this POST and does not poll a status (see apps/web/lib/api.ts).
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

    /** Same job map and result map as {@link WorkflowDispatcher#dispatchGenerateDraft}. */
    public Map<String, Object> run(Map<String, Object> job) {
        UUID tenantId = UUID.fromString((String) job.get("tenant_id"));
        UUID noticeId = UUID.fromString((String) job.get("notice_id"));
        UUID matterId = UUID.fromString((String) job.get("matter_id"));
        String userId = (String) job.get("user_id");

        // 1. the row exists before any model call, so whatever happens it ends in a clear state
        Map<String, Object> created = inTx(tenantId, () -> createGeneratingRow(tenantId, matterId, noticeId, userId, job));
        UUID draftId = (UUID) created.get("draft_id");
        int version = (int) created.get("version");
        log.info("v7_draft_started draft_id={} notice_id={} version={} tenant={}", draftId, noticeId, version, tenantId);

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
        return new V7DraftPipelineService.DraftRequest(tenantId, noticeId, draftId, text, knownIdentifiers(row),
                str(row.get("document_type")), null, str(row.get("issue_date")), str(row.get("financial_year")),
                (String) job.get("tone"));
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

        draftCheckService.persistDraftFlags(tenantId, noticeId, draftId, r.checkResults());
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
            findingsService.storeForNewDraft(tenantId, noticeId, draftId, r.checkResults(),
                    com.noticedesk.api.service.findings.DraftFindingsService.toSections(sections), r.checkContext());
        }
        jdbc.update("UPDATE notices SET lifecycle_status = 'in_progress' WHERE notice_id = :nid AND lifecycle_status = 'issued'",
                Map.of("nid", noticeId));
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
