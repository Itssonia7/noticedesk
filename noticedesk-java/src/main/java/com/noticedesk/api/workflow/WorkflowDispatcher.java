package com.noticedesk.api.workflow;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.exception.AppException;
import com.noticedesk.api.service.V7DraftPipelineService;
import com.noticedesk.api.service.llm.DraftRunContext;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.service.llm.PrivacyGuardedLlmProvider;
import com.noticedesk.api.service.privacy.KnownIdentifiers;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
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

    /** Runs v7 draft generations in the background ({@link #startGenerateDraft}); absent in hand-built tests. */
    @Autowired(required = false)
    private DraftRunExecutor draftRunExecutor;

    public void setDraftRunExecutor(DraftRunExecutor executor) {
        this.draftRunExecutor = executor;
    }

    /**
     * The website's draft button: the v7 run is started in the background ({@link V7DraftRunner#start}) and the result
     * map says {@code status = generating}; the legacy one-shot path (behind its flag) still runs to the end here and
     * says {@code status = draft}.
     */
    public Map<String, Object> startGenerateDraft(Map<String, Object> job) {
        if (properties.getDrafting().isLegacyOneShot() || v7DraftRunner == null || draftRunExecutor == null) {
            Map<String, Object> out = new HashMap<>(dispatchGenerateDraft(job));
            out.putIfAbsent("status", V7DraftRunner.STATUS_COMPLETE);
            return out;
        }
        return v7DraftRunner.start(job, draftRunExecutor);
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
        // the matter context and the partner's instructions are anonymised as a v7 draft run anonymises the notice;
        // the call runs in a privacy scope, so the provider refuses a prompt still holding a client identifier
        String systemPrompt = loadSystemPrompt();
        MaskedPrompt masked = maskedUserPrompt(ctx, job, knownIdentifiers(UUID.fromString(noticeId)));
        log.info("dispatch_generate_draft notice_id={} {}", noticeId, masked.notice().privacyLine());

        LlmResponse resp;
        try (DraftRunContext ignored = DraftRunContext.openPrivacyScope(uuidOrNull(tenantId), masked.notice().privacy())) {
            LlmProvider llm = llmFactory.getLlmForAgent("drafting");
            resp = llm.generateText(
                    systemPrompt, masked.userPrompt(),
                    properties.getDrafting().getMaxOutputTokens(), 0.0);
        } catch (PrivacyGuardedLlmProvider.PromptPrivacyException e) {
            log.warn("draft_privacy_refused notice_id={}", noticeId);
            throw new AppException("The draft was stopped by the privacy check before any model call: " + e.getMessage()
                    + ". Nothing was sent or saved.", "draft_privacy_refused", 503);
        }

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

        // ---- 3b. Put the real values back; nothing with a placeholder is stored
        sections = restoreSections(sections, masked.notice());
        internalNote = masked.notice().restore(internalNote);
        if (carriesPlaceholder(sections, internalNote, masked.notice())) {
            throw new AppException("The real client details could not be put back into the draft; the draft was not saved. "
                    + "Retry the draft.", "draft_restore_failed", 503);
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
            ClassPathResource res = new ClassPathResource("prompts/drafting_v1.md", WorkflowDispatcher.class.getClassLoader());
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
        return buildUserPrompt(String.valueOf(ctx), job.get("partner_instructions"), ctx, job);
    }

    /**
     * As {@link #buildUserPrompt(Map, Map)} with the matter context already rendered ({@code contextText}) and the
     * partner's instructions given apart, so both can be sent anonymised; the rest of the prompt is unchanged.
     */
    static String buildUserPrompt(String contextText, Object instructions, Map<String, Object> ctx, Map<String, Object> job) {
        String law = ctx.get("law") != null ? ctx.get("law").toString() : null;
        String documentType = ctx.get("document_type") != null ? ctx.get("document_type").toString() : null;
        Object tone = job.get("tone");
        return "Matter context:\n" + contextText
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

    /** The user prompt as sent (matter context and partner instructions anonymised) and the mapping back. */
    record MaskedPrompt(String userPrompt, V7DraftPipelineService.PreparedNotice notice) {}

    /** Separates the partner's instructions from the matter context while both are anonymised in one pass. */
    static final String INSTRUCTIONS_MARKER = "\n\n[partner instructions follow]\n";

    static MaskedPrompt maskedUserPrompt(Map<String, Object> ctx, Map<String, Object> job, KnownIdentifiers known) {
        Object instructions = job.get("partner_instructions");
        String instr = instructions != null ? instructions.toString() : "";
        V7DraftPipelineService.PreparedNotice n = V7DraftPipelineService.prepare(String.valueOf(ctx) + INSTRUCTIONS_MARKER + instr, known);
        String text = n.text();
        int at = text.lastIndexOf(INSTRUCTIONS_MARKER);
        String context = at >= 0 ? text.substring(0, at) : text;
        String maskedInstr = at >= 0 ? text.substring(at + INSTRUCTIONS_MARKER.length()) : "";
        Object sentInstr = instructions == null ? null : maskedInstr;
        return new MaskedPrompt(buildUserPrompt(context, sentInstr, ctx, job), n);
    }

    /** The client's identifiers from the firm's records (see {@link V7DraftRunner#knownIdentifiers}). */
    KnownIdentifiers knownIdentifiers(UUID noticeId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                """
                SELECT c.legal_name, c.trade_name, c.pan, c.email, c.phone, r.identifier_value
                FROM clients c
                JOIN matters m ON m.client_id = c.client_id
                JOIN notices n ON n.matter_id = m.matter_id
                JOIN client_registrations r ON r.registration_id = m.registration_id
                WHERE n.notice_id = :nid
                LIMIT 1
                """, Map.of("nid", noticeId));
        return rows == null || rows.isEmpty() ? new KnownIdentifiers() : V7DraftRunner.knownIdentifiers(rows.get(0));
    }

    /** Each section with its title and body restored to the real values. */
    static List<Map<String, Object>> restoreSections(List<Map<String, Object>> sections, V7DraftPipelineService.PreparedNotice n) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> s : sections) {
            Map<String, Object> m = new LinkedHashMap<>(s);
            for (Map.Entry<String, Object> e : m.entrySet()) {
                if (e.getValue() instanceof String t) e.setValue(n.restore(t));
            }
            out.add(m);
        }
        return out;
    }

    static boolean carriesPlaceholder(List<Map<String, Object>> sections, String note, V7DraftPipelineService.PreparedNotice n) {
        if (V7DraftPipelineService.carriesPlaceholder(note, n.map())) return true;
        for (Map<String, Object> s : sections) {
            for (Object v : s.values()) {
                if (v instanceof String t && V7DraftPipelineService.carriesPlaceholder(t, n.map())) return true;
            }
        }
        return false;
    }

    private static UUID uuidOrNull(String s) {
        try {
            return s != null ? UUID.fromString(s) : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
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
