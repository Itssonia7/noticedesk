package com.noticedesk.api.workflow;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.service.llm.LlmProvider;
import com.noticedesk.api.service.llm.LlmResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Dispatches long-running agent workflows (drafting, OCR-parse-route).
 *
 * <p>In development (inline mode), everything runs synchronously in the
 * current thread. Production will route through Temporal for retries,
 * replay, and visibility.
 *
 * <p><strong>TODO (Sprint N):</strong> implement Temporal dispatcher;
 * extract draft-generation logic into a proper DraftingAgent class.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WorkflowDispatcher {

    private final LlmFactory llmFactory;
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final AppProperties properties;

    /** The v7 draft run (the default); absent only where the dispatcher is built by hand for the one-shot tests. */
    @Autowired(required = false)
    private V7DraftRunner v7DraftRunner;
    @Autowired(required = false)
    private TransactionTemplate transactionTemplate;

    public void setV7DraftRunner(V7DraftRunner runner) {
        this.v7DraftRunner = runner;
    }

    /**
     * Generates a reply draft for the given notice: the v7 pipeline ({@link V7DraftRunner}: anonymised full text,
     * per-draft cost cap, failed state on any stage failure). Only with {@code noticedesk.drafting.legacy-one-shot=true}
     * (env {@code DRAFTING_LEGACY_ONE_SHOT}, default false) the old one-shot draft runs instead. A failed v7 run never
     * falls back to the one-shot path.
     */
    public Map<String, Object> dispatchGenerateDraft(Map<String, Object> job) {
        if (properties.getDrafting().isLegacyOneShot()) {
            log.warn("dispatch_generate_draft notice_id={}: legacy one-shot path (drafting.legacy-one-shot=true)", job.get("notice_id"));
            return inTenantTx((String) job.get("tenant_id"), () -> dispatchOneShotDraft(job));
        }
        if (v7DraftRunner == null) {
            throw new IllegalStateException("the v7 draft runner is not configured; the one-shot path runs only with "
                    + "drafting.legacy-one-shot=true");
        }
        return v7DraftRunner.run(job);
    }

    private <T> T inTenantTx(String tenantId, java.util.function.Supplier<T> work) {
        java.util.function.Supplier<T> withTenant = () -> {
            if (tenantId != null) {
                jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)", Map.of("tid", tenantId), String.class);
            }
            return work.get();
        };
        return transactionTemplate != null ? transactionTemplate.execute(s -> withTenant.get()) : withTenant.get();
    }

    /**
     * The old one-shot draft (kept behind {@code drafting.legacy-one-shot}): one model call on the notice excerpt.
     *
     * @param job map with {@code notice_id}, {@code matter_id},
     *            {@code tenant_id}, {@code user_id}
     * @return map with {@code draftId}, {@code version},
     *         {@code citationSummary}, {@code sectionsKept}
     */
    Map<String, Object> dispatchOneShotDraft(Map<String, Object> job) {
        String tenantId  = (String) job.get("tenant_id");
        String matterId  = (String) job.get("matter_id");
        String noticeId  = (String) job.get("notice_id");
        String userId    = (String) job.get("user_id");

        log.info("dispatch_generate_draft notice_id={} matter_id={} tenant={}", noticeId, matterId, tenantId);

        // ---- 1. Load matter context ----------------------------------------
        var rows = jdbc.queryForList(
                """
                SELECT n.notice_id, n.document_type, n.law, n.financial_year, n.assessment_year,
                       n.authority, n.due_date, n.demand_amount,
                       c.legal_name AS client_legal_name, c.pan AS client_pan,
                       r.registration_type, r.identifier_value, r.state_name,
                       LEFT(COALESCE(ib.ocr_text, ''), :ocrChars) AS notice_ocr_excerpt
                FROM notices n
                JOIN matters m   ON m.matter_id  = n.matter_id
                JOIN clients c   ON c.client_id  = m.client_id
                JOIN client_registrations r ON r.registration_id = m.registration_id
                LEFT JOIN documents_inbox ib ON ib.inbox_id = n.source_inbox_id
                WHERE n.notice_id = :nid
                LIMIT 1
                """,
                Map.of("nid", UUID.fromString(noticeId),
                       "ocrChars", properties.getDrafting().getOcrExcerptChars()));

        if (rows.isEmpty()) {
            throw new IllegalArgumentException("Notice not found: " + noticeId);
        }
        Map<String, Object> ctx = rows.get(0);

        // ---- 2. Call drafting LLM ------------------------------------------
        String systemPrompt = loadSystemPrompt();
        String userPrompt   = buildUserPrompt(ctx, job);

        LlmProvider llm = llmFactory.getLlmForAgent("drafting");
        LlmResponse resp = llm.generateText(
                systemPrompt, userPrompt,
                properties.getDrafting().getMaxOutputTokens(), 0.0);

        // ---- 3. Parse sections ---------------------------------------------
        List<Map<String, Object>> sections;
        String internalNote;
        try {
            String text = resp.content().strip();
            if (text.startsWith("```")) {
                int firstNl = text.indexOf('\n');
                if (firstNl != -1) text = text.substring(firstNl + 1);
                if (text.endsWith("```")) text = text.substring(0, text.length() - 3);
                text = text.strip();
            }
            Map<String, Object> parsed = objectMapper.readValue(text,
                    new TypeReference<Map<String, Object>>() {});
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rawSections =
                    (List<Map<String, Object>>) parsed.getOrDefault("sections", List.of());
            sections    = rawSections;
            internalNote = (String) parsed.getOrDefault("internal_partner_note", "");
        } catch (Exception e) {
            log.warn("draft_parse_failed notice_id={} error={} — storing raw response", noticeId, e.getMessage());
            sections     = List.of(Map.of("num", 1, "title", "Draft", "body_html", resp.content()));
            internalNote = "";
        }

        // ---- 4. Persist draft ----------------------------------------------
        int version = nextVersion(UUID.fromString(matterId));
        String sectionsJson;
        try {
            sectionsJson = objectMapper.writeValueAsString(sections);
        } catch (Exception e) {
            sectionsJson = "[]";
        }

        Map<String, Object> params = new HashMap<>();
        params.put("tid",     tenantId);
        params.put("mid",     UUID.fromString(matterId));
        params.put("version", version);
        params.put("sections", sectionsJson);
        params.put("note",    internalNote);
        params.put("model",   resp.model() != null ? resp.model() : "stub");
        params.put("userId",  userId != null ? UUID.fromString(userId) : null);
        params.put("tone",    job.get("tone"));
        params.put("noticeId", UUID.fromString(noticeId));
        params.put("formatProfile", job.getOrDefault("format_profile", "full_submission"));
        UUID draftId = jdbc.queryForObject(
                """
                INSERT INTO drafts
                    (tenant_id, matter_id, version, status, content, sections,
                     internal_partner_note, model_used, generated_by_user_id,
                     tone, notice_id, format_profile, generated_at)
                VALUES
                    (CAST(:tid AS uuid), :mid, :version, 'draft', CAST(:sections AS jsonb), CAST(:sections AS jsonb),
                     :note, :model, :userId,
                     :tone, :noticeId, :formatProfile, NOW())
                RETURNING draft_id
                """,
                params,
                UUID.class);

        log.info("draft_persisted draft_id={} version={} sections={}", draftId, version, sections.size());

        return Map.of(
                "draftId",         draftId.toString(),
                "version",         version,
                "citationSummary", Map.of(),
                "sectionsKept",    sections.size());
    }

    // -----------------------------------------------------------------------

    private int nextVersion(UUID matterId) {
        Integer max = jdbc.queryForObject(
                "SELECT COALESCE(MAX(version), 0) FROM drafts WHERE matter_id = :mid",
                Map.of("mid", matterId), Integer.class);
        return (max != null ? max : 0) + 1;
    }

    private String loadSystemPrompt() {
        try {
            ClassPathResource res = new ClassPathResource("prompts/drafting_v1.md");
            if (res.exists()) {
                String md = res.getContentAsString(StandardCharsets.UTF_8);
                return extractFenced(md.split("## System prompt", 2)[1]);
            }
        } catch (Exception e) {
            log.warn("drafting_prompt_load_failed: {}", e.getMessage());
        }
        return "You are a drafting agent. Produce a JSON reply draft with sections array.";
    }

    /**
     * The matter context, then the REGIME GUIDANCE block (from the notice's law and type), the REPLY FORMAT
     * block (from the partner's format choice) and the partner's tone and instructions, under the same
     * headings as the Python drafting prompt v4.
     */
    static String buildUserPrompt(Map<String, Object> ctx, Map<String, Object> job) {
        String law = ctx.get("law") != null ? ctx.get("law").toString() : null;
        String documentType = ctx.get("document_type") != null ? ctx.get("document_type").toString() : null;
        Object instructions = job.get("partner_instructions");
        Object tone = job.get("tone");
        return "Matter context:\n" + ctx
                + "\n\nREGIME GUIDANCE (authorities + hearing provision for THIS notice's law)\n\n"
                + RegimeGuidance.renderRegimeGuidance(law, documentType)
                + "\n\nREPLY FORMAT\n\n"
                + RegimeGuidance.renderFormatProfile((String) job.get("format_profile"))
                + "\n\nPARTNER INSTRUCTIONS\n\n"
                + "Tone: " + (tone != null ? tone : "formal") + "\n"
                + "Free-text instructions: "
                + (instructions != null && !instructions.toString().isBlank() ? instructions : "(none)")
                + "\n\nGenerate the reply now.";
    }

    private static String extractFenced(String s) {
        int start = s.indexOf("```");
        if (start == -1) return s;
        int nl = s.indexOf('\n', start);
        if (nl == -1) return s;
        int end = s.indexOf("```", nl + 1);
        if (end == -1) return s;
        return s.substring(nl + 1, end).strip();
    }
}
