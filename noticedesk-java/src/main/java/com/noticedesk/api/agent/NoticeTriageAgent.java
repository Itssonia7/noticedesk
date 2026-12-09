package com.noticedesk.api.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.service.V7DraftPipelineService;
import com.noticedesk.api.service.llm.DraftRunContext;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.service.llm.LlmProvider;
import com.noticedesk.api.service.llm.LlmResponse;
import com.noticedesk.api.service.privacy.AnonymisationMap;
import com.noticedesk.api.service.privacy.KnownIdentifiers;
import com.noticedesk.api.service.privacy.NoticeAnonymiser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Triage agent: reads a parsed notice and produces a partner-facing summary
 * plus a document checklist of evidence to gather before drafting.
 *
 * <p>Calls the primary LLM (falls back to the stub in dev/test).
 * The stub returns a pre-canned triage response so the whole triage
 * pipeline exercises every downstream code path without an LLM key.
 *
 * <p><strong>TODO (Sprint N):</strong> load the full triage prompt template
 * from {@code prompts/notice_triage_v1.md}, render with notice context, and
 * validate the response schema strictly.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NoticeTriageAgent {

    private final LlmFactory llmFactory;
    private final ObjectMapper objectMapper;

    /**
     * Triage could not be stored: a placeholder of the anonymisation was left in the result after the real values
     * were put back. The message names no value.
     */
    public static class TriageRestoreException extends RuntimeException {
        public TriageRestoreException(String message) {
            super(message);
        }
    }

    /**
     * Run triage for a notice; the client identifiers masked are those of {@code noticeData} itself (legal name, PAN,
     * registration identifier). Prefer {@link #generateTriage(Map, KnownIdentifiers)} with the firm's full record.
     */
    public Map<String, Object> generateTriage(Map<String, Object> noticeData) {
        return generateTriage(noticeData, new KnownIdentifiers());
    }

    /**
     * Run triage for a notice. What is sent is anonymised exactly as a draft run anonymises the notice
     * ({@link V7DraftPipelineService#prepare}: the layout pass of {@link NoticeAnonymiser}, then every value of
     * {@code known} and of the notice row's own client fields); the call runs in a privacy scope, so the provider
     * refuses it if a real identifier is still in the prompt
     * ({@link com.noticedesk.api.service.llm.PrivacyGuardedLlmProvider.PromptPrivacyException}, nothing sent). The
     * result has the real values back in every text.
     *
     * @param noticeData flat map from the notice/matter/client JOIN (as loaded
     *                   by {@code TriageController})
     * @param known      the client's identifiers from the firm's records (trade name, e-mail, ...)
     * @return map with {@code summary} (String), {@code risk_level} (String),
     *         {@code checklist} (List&lt;Map&gt;) — each item has
     *         {@code name}, {@code description}, {@code required}
     * @throws TriageRestoreException when a placeholder is left in the result after restoring
     */
    public Map<String, Object> generateTriage(Map<String, Object> noticeData, KnownIdentifiers known) {
        log.info("triage_agent notice_id={}", noticeData.get("notice_id"));

        String systemPrompt = loadSystemPrompt();
        String userPrompt   = buildUserPrompt(noticeData);

        V7DraftPipelineService.PreparedNotice masked = V7DraftPipelineService.prepare(userPrompt, withRowIdentifiers(known, noticeData));
        log.info("triage_agent notice_id={} {}", noticeData.get("notice_id"), masked.privacyLine());

        LlmResponse resp;
        try (DraftRunContext ignored = DraftRunContext.openPrivacyScope(uuid(noticeData.get("tenant_id")), masked.privacy())) {
            // Force the triage step to ALWAYS use Gemini, ignoring the primary provider config.
            LlmProvider llm = llmFactory.getGeminiProviderForAgent("triage");
            resp = llm.generateText(systemPrompt, masked.text(), 4000, 0.2);
        }

        return restore(parseAndRemap(resp.content(), noticeData), masked);
    }

    /** {@code known} plus the client fields of the notice row (legal name, PAN, registration identifier). */
    static KnownIdentifiers withRowIdentifiers(KnownIdentifiers known, Map<String, Object> noticeData) {
        KnownIdentifiers k = new KnownIdentifiers();
        if (known != null) known.values().forEach(v -> k.add(v.kind(), v.value()));
        k.add(AnonymisationMap.KIND_TAXPAYER_NAME, str(noticeData.get("client_legal_name")));
        k.add(AnonymisationMap.KIND_PAN, str(noticeData.get("client_pan")));
        String id = str(noticeData.get("identifier_value"));
        if (id != null) k.add(id.strip().length() == 15 ? AnonymisationMap.KIND_GSTIN : AnonymisationMap.KIND_REFERENCE, id);
        return k;
    }

    /** The triage result with every placeholder replaced by its real value; refused when one is left. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> restore(Map<String, Object> result, V7DraftPipelineService.PreparedNotice masked) {
        Map<String, Object> out = new HashMap<>(result);
        String summary = masked.restore((String) result.get("summary"));
        out.put("summary", summary);
        List<Map<String, Object>> checklist = new ArrayList<>();
        for (Map<String, Object> item : (List<Map<String, Object>>) result.getOrDefault("checklist", List.of())) {
            Map<String, Object> m = new HashMap<>(item);
            for (String f : List.of("name", "description")) {
                if (m.get(f) instanceof String t) m.put(f, masked.restore(t));
            }
            if (V7DraftPipelineService.carriesPlaceholder(String.valueOf(m.get("name")), masked.map())
                    || V7DraftPipelineService.carriesPlaceholder(String.valueOf(m.get("description")), masked.map())) {
                throw new TriageRestoreException("The real client details could not be put back into a checklist item; "
                        + "the triage was not saved.");
            }
            checklist.add(m);
        }
        if (V7DraftPipelineService.carriesPlaceholder(summary, masked.map())) {
            throw new TriageRestoreException("The real client details could not be put back into the triage summary; "
                    + "the triage was not saved.");
        }
        out.put("checklist", checklist);
        return out;
    }

    private static String str(Object o) {
        if (o == null) return null;
        String s = o.toString().strip();
        return s.isEmpty() ? null : s;
    }

    private static UUID uuid(Object o) {
        try {
            return o != null ? UUID.fromString(o.toString()) : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // -----------------------------------------------------------------------

    private Map<String, Object> parseAndRemap(String content, Map<String, Object> noticeData) {
        try {
            String text = content.strip();
            if (text.startsWith("```")) {
                int firstNl = text.indexOf('\n');
                if (firstNl != -1) text = text.substring(firstNl + 1);
                if (text.endsWith("```")) text = text.substring(0, text.length() - 3);
                text = text.strip();
            }
            Map<String, Object> parsed = objectMapper.readValue(text,
                    new TypeReference<Map<String, Object>>() {});

            // Remap checklist items from LLM format → controller format
            // LLM:        {label, rationale, doc_type, is_required}
            // Controller: {name,  description,          required}
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rawChecklist =
                    (List<Map<String, Object>>) parsed.getOrDefault("checklist", List.of());

            List<Map<String, Object>> checklist = new ArrayList<>();
            for (Map<String, Object> item : rawChecklist) {
                Map<String, Object> mapped = new HashMap<>();
                mapped.put("name",        item.getOrDefault("label",      item.getOrDefault("name", "")));
                mapped.put("description", item.getOrDefault("rationale",  item.getOrDefault("description", "")));
                mapped.put("required",    item.getOrDefault("is_required", item.getOrDefault("required", false)));
                checklist.add(mapped);
            }

            String summary   = (String) parsed.getOrDefault("summary", "Triage analysis complete.");
            String riskLevel = (String) parsed.getOrDefault("risk_level", "medium");

            return Map.of("summary", summary, "risk_level", riskLevel, "checklist", checklist);

        } catch (Exception e) {
            log.warn("triage_parse_failed notice_id={} error={} — returning stub result",
                    noticeData.get("notice_id"), e.getMessage());
            return fallbackResult(noticeData);
        }
    }

    private static Map<String, Object> fallbackResult(Map<String, Object> noticeData) {
        String docType = String.valueOf(noticeData.getOrDefault("document_type", "notice"));
        return Map.of(
                "summary",    "Received a " + docType + ". Please review and respond.",
                "risk_level", "medium",
                "checklist",  List.of(
                        Map.of("name", "Copy of Notice", "description",
                               "The original notice is required for filing a reply.",
                               "required", true)));
    }

    private String loadSystemPrompt() {
        try {
            ClassPathResource res = new ClassPathResource("prompts/notice_triage_v1.md", NoticeTriageAgent.class.getClassLoader());
            if (res.exists()) {
                String md = res.getContentAsString(StandardCharsets.UTF_8);
                String[] parts = md.split("## System prompt", 2);
                if (parts.length > 1) {
                    return extractFenced(parts[1]);
                }
            }
        } catch (Exception e) {
            log.warn("triage_prompt_load_failed: {}", e.getMessage());
        }
        return "You are the NoticeDesk triage agent. Analyse the tax notice and return strict JSON with summary, risk_level, and checklist.";
    }

    private String buildUserPrompt(Map<String, Object> noticeData) {
        // Minimal user prompt — the full template rendering is a TODO for the next sprint.
        return "Notice context:\n" + noticeData;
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
