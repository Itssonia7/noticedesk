package com.noticedesk.api.controller;

import com.noticedesk.api.agent.NoticeTriageAgent;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.exception.AppValidationException;
import com.noticedesk.api.exception.NotFoundException;
import com.noticedesk.api.service.AuditService;
import com.noticedesk.api.service.llm.PrivacyGuardedLlmProvider;
import com.noticedesk.api.service.privacy.KnownIdentifiers;
import com.noticedesk.api.workflow.V7DraftRunner;
import com.noticedesk.api.security.TenantContextHolder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@RestController
@RequestMapping("/v1")
@RequiredArgsConstructor
public class TriageController {

    private final NamedParameterJdbcTemplate jdbc;
    private final AuditService auditService;
    private final AppProperties properties;
    private final NoticeTriageAgent noticeTriageAgent;

    // ---- POST /v1/notices/{id}/triage ----

    @PostMapping("/notices/{id}/triage")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public Map<String, Object> runTriage(@PathVariable UUID id) {
        String tenantId = TenantContextHolder.getTenantId();
        String userId = TenantContextHolder.getUserId();

        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        // Load notice context
        var noticeRows = jdbc.queryForList(
                """
                SELECT n.notice_id, n.law, n.document_type, n.din_or_rfn, n.raw_extracted_json,
                       n.financial_year, n.assessment_year, COALESCE(n.issues::text, n.raw_extracted_json->>'issue') AS issue,
                       c.legal_name AS client_legal_name, c.pan AS client_pan,
                       r.identifier_value, r.registration_type
                FROM notices n
                JOIN clients c ON c.client_id = n.client_id
                JOIN client_registrations r ON r.registration_id = n.registration_id
                WHERE n.notice_id = :nid AND c.deleted_at IS NULL
                """,
                Map.of("nid", id));

        if (noticeRows.isEmpty()) {
            throw new NotFoundException("Notice not found: " + id);
        }

        Map<String, Object> noticeData = noticeRows.get(0);

        // Call triage agent synchronously
        Map<String, Object> triageInput = new HashMap<>(noticeData);
        triageInput.put("notice_id", id.toString());
        triageInput.put("tenant_id", tenantId);

        Map<String, Object> triageResult;
        try {
            triageResult = noticeTriageAgent.generateTriage(triageInput, knownIdentifiers(id));
        } catch (PrivacyGuardedLlmProvider.PromptPrivacyException e) {
            log.warn("triage_privacy_refused notice_id={}", id);
            throw new com.noticedesk.api.exception.AppException(
                    "Triage was stopped by the privacy check before any model call: " + e.getMessage()
                            + ". Nothing was sent or saved; you can still generate a draft.",
                    "triage_privacy_refused", 503);
        } catch (NoticeTriageAgent.TriageRestoreException e) {
            log.warn("triage_restore_failed notice_id={}", id);
            throw new com.noticedesk.api.exception.AppException(e.getMessage()
                    + " Retry the triage; you can still generate a draft.", "triage_restore_failed", 503);
        } catch (RuntimeException e) {
            // the triage provider is not configured or failed (e.g. no API key): the partner sees why, not a 500
            log.warn("triage_unavailable notice_id={} error={}", id, e.getClass().getSimpleName());
            throw new com.noticedesk.api.exception.AppException(
                    "Triage could not run: the triage model provider is not configured or did not answer ("
                            + e.getClass().getSimpleName() + "). Nothing was saved; you can still generate a draft.",
                    "triage_unavailable", 503);
        }

        // Upsert to notice_triage
        String summary = (String) triageResult.getOrDefault("summary", "");
        String risk = (String) triageResult.getOrDefault("risk_level", "medium");
        String status = "ready_to_gather";

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> checklist = (List<Map<String, Object>>) triageResult.getOrDefault("checklist", List.of());

        jdbc.update(
                """
                INSERT INTO notice_triage (notice_id, tenant_id, summary, status, prompt_version, generated_at)
                VALUES (:nid, CAST(:tid AS uuid), :summary, :status, :pv, NOW())
                ON CONFLICT (notice_id) DO UPDATE
                    SET summary = EXCLUDED.summary,
                        status = EXCLUDED.status,
                        prompt_version = EXCLUDED.prompt_version,
                        generated_at = NOW()
                """,
                Map.of(
                        "nid", id,
                        "tid", tenantId,
                        "summary", summary,
                        "status", status,
                        "pv", PROMPT_VERSION));

        // Replace pending checklist items (keep resolved items)
        jdbc.update(
                "DELETE FROM notice_document_requirements WHERE notice_id = :nid AND status = 'pending'",
                Map.of("nid", id));

        int position = 0;
        for (Map<String, Object> item : checklist) {
            String label = String.valueOf(item.getOrDefault("name", ""));
            String rationale = String.valueOf(item.getOrDefault("description", ""));
            boolean required = Boolean.TRUE.equals(item.get("required"));

            jdbc.update(
                    """
                    INSERT INTO notice_document_requirements
                        (notice_id, tenant_id, label, rationale, is_required, status, position)
                    VALUES (:nid, CAST(:tid AS uuid), :label, :rationale, :required, 'pending', :pos)
                    """,
                    Map.of("nid", id, "tid", tenantId, "label", label, "rationale", rationale, "required", required,
                            "pos", position++));
        }

        auditService.emit(tenantId, userId, "triage.generated", "notices", id.toString(),
                null, Map.of("risk_level", risk, "checklist_count", checklist.size()), 1);

        log.info("Triage generated: notice_id={} items={} tenant={}", id, checklist.size(), tenantId);

        // the website reads the same payload as GET /v1/notices/{id}/triage
        Map<String, Object> out = triagePayload(id);
        out.put("risk_level", risk);
        return out;
    }

    // ---- GET /v1/notices/{id}/triage ----

    @GetMapping("/notices/{id}/triage")
    @Transactional
    public Map<String, Object> getTriage(@PathVariable UUID id) {
        String tenantId = TenantContextHolder.getTenantId();

        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        // another firm's (or an unknown) notice is a 404, not "not started"
        if (jdbc.queryForList("SELECT notice_id FROM notices WHERE notice_id = :nid AND tenant_id = CAST(:tid AS uuid)",
                Map.of("nid", id, "tid", tenantId)).isEmpty()) {
            throw new NotFoundException("Notice not found: " + id);
        }

        return triagePayload(id);
    }

    /**
     * The client's identifiers from the firm's records (legal / trade name, PAN, e-mail, phone, the registration
     * identifier): masked wherever they appear in what triage sends, and never allowed in an outgoing prompt.
     */
    KnownIdentifiers knownIdentifiers(UUID noticeId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                """
                SELECT c.legal_name, c.trade_name, c.pan, c.email, c.phone, r.identifier_value
                FROM clients c
                JOIN notices n ON n.client_id = c.client_id
                LEFT JOIN client_registrations r ON r.registration_id = n.registration_id
                WHERE n.notice_id = :nid
                """,
                Map.of("nid", noticeId));
        return rows.isEmpty() ? new KnownIdentifiers() : V7DraftRunner.knownIdentifiers(rows.get(0));
    }

    /** Version label stored with a triage row (notice_triage.prompt_version is NOT NULL). */
    static final String PROMPT_VERSION = "notice_triage_v1";

    /** The website's TriagePayload: the triage row and its checklist ("not_started" when there is no row). */
    Map<String, Object> triagePayload(UUID id) {
        var triageRows = jdbc.queryForList(
                """
                SELECT notice_id, summary, status, prompt_version, model, provider_name, generated_at
                FROM notice_triage WHERE notice_id = :nid
                """,
                Map.of("nid", id));

        Map<String, Object> triage = new java.util.LinkedHashMap<>();
        triage.put("notice_id", id.toString());
        if (triageRows.isEmpty()) {
            triage.put("status", "not_started");
            triage.put("summary", null);
            triage.put("generated_at", null);
            triage.put("prompt_version", null);
            triage.put("model", null);
            triage.put("provider_name", null);
            triage.put("checklist", List.of());
            return triage;
        }
        Map<String, Object> row = triageRows.get(0);
        triage.put("status", row.get("status"));
        triage.put("summary", row.get("summary"));
        triage.put("generated_at", row.get("generated_at") != null ? row.get("generated_at").toString() : null);
        triage.put("prompt_version", row.get("prompt_version"));
        triage.put("model", row.get("model"));
        triage.put("provider_name", row.get("provider_name"));

        List<Map<String, Object>> checklist = new java.util.ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                """
                SELECT r.requirement_id, r.label, r.rationale, r.doc_type, r.is_required, r.status, r.position,
                       r.marked_na_reason, r.document_id, d.filename AS document_filename
                FROM notice_document_requirements r
                LEFT JOIN documents d ON d.document_id = r.document_id
                WHERE r.notice_id = :nid
                ORDER BY r.position ASC, r.label ASC
                """,
                Map.of("nid", id))) {
            Map<String, Object> item = new java.util.LinkedHashMap<>();
            item.put("requirement_id", String.valueOf(r.get("requirement_id")));
            item.put("label", r.get("label"));
            item.put("rationale", r.get("rationale"));
            item.put("doc_type", r.get("doc_type"));
            item.put("is_required", r.get("is_required"));
            item.put("status", r.get("status"));
            item.put("position", r.get("position"));
            item.put("marked_na_reason", r.get("marked_na_reason"));
            item.put("document_id", r.get("document_id") != null ? r.get("document_id").toString() : null);
            item.put("document_filename", r.get("document_filename"));
            checklist.add(item);
        }
        triage.put("checklist", checklist);
        return triage;
    }

    // ---- POST /v1/notices/{id}/checklist/{rid}/attach ----

    @PostMapping("/notices/{id}/checklist/{rid}/attach")
    @Transactional
    public Map<String, Object> attachDocument(
            @PathVariable UUID id,
            @PathVariable UUID rid,
            @RequestBody AttachDocumentRequest request) {

        String tenantId = TenantContextHolder.getTenantId();

        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        // Validate requirement exists for this notice
        var reqRows = jdbc.queryForList(
                "SELECT requirement_id FROM notice_document_requirements WHERE requirement_id = :rid AND notice_id = :nid",
                Map.of("rid", rid, "nid", id));
        if (reqRows.isEmpty()) {
            throw new NotFoundException("Requirement not found: " + rid);
        }

        if (request == null || request.documentId() == null) {
            throw new com.noticedesk.api.exception.AppValidationException("document_id is required");
        }
        // Validate document exists
        var docRows = jdbc.queryForList(
                "SELECT document_id FROM documents WHERE document_id = :did",
                Map.of("did", request.documentId()));
        if (docRows.isEmpty()) {
            throw new NotFoundException("Document not found: " + request.documentId());
        }

        jdbc.update(
                "UPDATE notice_document_requirements SET status = 'uploaded', document_id = :did, updated_at = NOW() WHERE requirement_id = :rid",
                Map.of("rid", rid, "did", request.documentId()));

        refreshTriageStatus(id, tenantId);

        log.info("Document attached to checklist: notice_id={} req_id={} doc_id={}", id, rid, request.documentId());

        return triagePayload(id);
    }

    // ---- POST /v1/notices/{id}/checklist/{rid}/mark-na ----

    @PostMapping("/notices/{id}/checklist/{rid}/mark-na")
    @Transactional
    public Map<String, Object> markNotApplicable(
            @PathVariable UUID id,
            @PathVariable UUID rid,
            @RequestBody(required = false) MarkNaRequest request) {

        String tenantId = TenantContextHolder.getTenantId();

        jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                Map.of("tid", tenantId), String.class);

        var reqRows = jdbc.queryForList(
                "SELECT requirement_id FROM notice_document_requirements WHERE requirement_id = :rid AND notice_id = :nid",
                Map.of("rid", rid, "nid", id));
        if (reqRows.isEmpty()) {
            throw new NotFoundException("Requirement not found: " + rid);
        }

        String reason = (request != null && request.reason() != null) ? request.reason() : "";

        jdbc.update(
                "UPDATE notice_document_requirements SET status = 'not_applicable', marked_na_reason = :reason, updated_at = NOW() WHERE requirement_id = :rid",
                Map.of("rid", rid, "reason", reason));

        refreshTriageStatus(id, tenantId);

        log.info("Checklist item marked N/A: notice_id={} req_id={}", id, rid);

        return triagePayload(id);
    }

    // ---- Helper: refresh triage status ----

    private void refreshTriageStatus(UUID noticeId, String tenantId) {
        Integer pendingRequired = jdbc.queryForObject(
                """
                SELECT COUNT(*)::int FROM notice_document_requirements
                WHERE notice_id = :nid AND is_required = true AND status = 'pending'
                """,
                Map.of("nid", noticeId),
                Integer.class);

        String newStatus = (pendingRequired != null && pendingRequired == 0) ? "ready_to_draft" : "ready_to_gather";

        jdbc.update(
                "UPDATE notice_triage SET status = :status WHERE notice_id = :nid",
                Map.of("nid", noticeId, "status", newStatus));

        log.info("Triage status refreshed: notice_id={} status={}", noticeId, newStatus);
    }

    // ---- Request records ----

    /** The website sends {@code document_id}; {@code documentId} is still accepted. */
    public record AttachDocumentRequest(
            @com.fasterxml.jackson.annotation.JsonProperty("document_id")
            @com.fasterxml.jackson.annotation.JsonAlias("documentId") UUID documentId) {}

    public record MarkNaRequest(String reason) {}
}
