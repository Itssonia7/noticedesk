package com.noticedesk.api.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedNoticeInfo;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.model.matching.ReplyTemplate;
import com.noticedesk.api.service.llm.ApiUsageLogService;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.service.llm.LlmFatalException;
import com.noticedesk.api.service.llm.LlmProvider;
import com.noticedesk.api.service.llm.NoticeCallBudget;
import com.noticedesk.api.util.HtmlSanitizer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * v7 Stage 3 writer for PARTIAL matches: the catalogue card covers part of the issue; the model
 * writes the missing arguments and anchors them after template blocks that apply as-is.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PartialDraftingAgent {

    public static final String PROMPT_VERSION = "partial_drafting_v2";

    private final AppProperties properties;
    private final ObjectMapper objectMapper;
    private final ApiUsageLogService apiUsageLogService;
    private final LlmFactory llmFactory;

    public record PartialSectionAddition(
            int section,
            String afterBlock,
            String html
    ) {}

    public record RawAiCitation(
            String caseName,
            String court,
            Integer year,
            String quotedText,
            String citedFor
    ) {}

    public record PartialDraftingResult(
            List<PartialSectionAddition> sections,
            List<RawAiCitation> citations,
            List<String> documents,
            String summaryLine,
            String model,
            String promptVersion,
            List<AssumedFact> assumedFacts
    ) {
        public PartialDraftingResult {
            assumedFacts = assumedFacts != null ? List.copyOf(assumedFacts) : List.of();
        }

        public PartialDraftingResult(List<PartialSectionAddition> sections, List<RawAiCitation> citations) {
            this(sections, citations, List.of(), null, null, PROMPT_VERSION);
        }

        /** No assumed facts. */
        public PartialDraftingResult(List<PartialSectionAddition> sections, List<RawAiCitation> citations, List<String> documents,
                                     String summaryLine, String model, String promptVersion) {
            this(sections, citations, documents, summaryLine, model, promptVersion, List.of());
        }
    }

    public PartialDraftingResult generatePartialDrafting(
            MatchedIssue issue,
            MatchedNoticeInfo noticeInfo,
            ReplyTemplate template,
            String stageName,
            UUID noticeId
    ) {
        return generatePartialDrafting(issue, noticeInfo, template, stageName, noticeId, false);
    }

    public PartialDraftingResult generatePartialDrafting(
            MatchedIssue issue,
            MatchedNoticeInfo noticeInfo,
            ReplyTemplate template,
            String stageName,
            UUID noticeId,
            boolean highStakes
    ) {
        return generatePartialDrafting(issue, noticeInfo, template, stageName, noticeId, highStakes, null);
    }

    /**
     * @param highStakes when true the high-stakes model ({@code LLM_MODEL_HIGH_STAKES}) writes the additions
     * @param budget     per-notice call/cost limits (null = none)
     * @return the parsed additions, or {@code null} when the model call failed, returned unusable output
     *         twice, or the budget refused the call (the caller leaves the issue to the partner)
     */
    public PartialDraftingResult generatePartialDrafting(
            MatchedIssue issue,
            MatchedNoticeInfo noticeInfo,
            ReplyTemplate template,
            String stageName,
            UUID noticeId,
            boolean highStakes,
            NoticeCallBudget budget
    ) {
        return generatePartialDrafting(issue, noticeInfo, template, stageName, noticeId, highStakes, budget, null);
    }

    /**
     * As above, with the reviewing partner's instructions (already anonymised with the notice) appended to the
     * prompt, labelled as the partner's instructions; null or blank = none.
     */
    public PartialDraftingResult generatePartialDrafting(
            MatchedIssue issue,
            MatchedNoticeInfo noticeInfo,
            ReplyTemplate template,
            String stageName,
            UUID noticeId,
            boolean highStakes,
            NoticeCallBudget budget,
            String partnerInstructions
    ) {
        String agentKey = highStakes ? "high_stakes" : "partial_drafting";
        String label = (highStakes ? "HighStakesDraftingAgent (partial)" : "PartialDraftingAgent") + " issue #" + issue.issueNo();
        String model = properties.getLlm() != null
                ? properties.writerModel(agentKey, highStakes ? properties.getLlm().getModelHighStakes() : properties.getLlm().getModelPartialDrafting())
                : null;
        // the stub provider needs no model (canned answer, nothing billed)
        String provider = properties.getLlm().providerForAgent(agentKey);
        boolean stub = "stub".equalsIgnoreCase(provider);
        if (!stub && (model == null || model.isBlank())) {
            String env = highStakes ? "LLM_MODEL_HIGH_STAKES" : "LLM_MODEL_PARTIAL_DRAFTING";
            throw new IllegalStateException(env + " is not configured. Set environment variable " + env + ".");
        }
        if (stub || llmFactory == null) {
            log.info("{} running in stub mode", label);
            return stubResult(issue);
        }

        Map<String, Object> userPayload = new LinkedHashMap<>();
        userPayload.put("issue", issue);
        userPayload.put("notice", noticeInfo);
        userPayload.put("template_id", template != null ? template.templateId() : null);
        userPayload.put("template_blocks", template != null ? template.blocks() : List.of());
        userPayload.put("stage", stageName);

        String systemPrompt = loadPrompt();
        String userPrompt;
        try {
            userPrompt = objectMapper.writeValueAsString(userPayload);
        } catch (Exception e) {
            userPrompt = userPayload.toString();
        }
        userPrompt = WriterCall.withPartnerInstructions(userPrompt, partnerInstructions);

        try {
            LlmProvider llmProvider = llmFactory.getLlmForAgent(agentKey);
            PartialDraftingResult result = WriterCall.run(llmProvider, apiUsageLogService, properties, agentKey, label, model,
                    systemPrompt, null, userPrompt, noticeId, budget,
                    response -> parseOrThrow(response.content(), response.model() != null ? response.model() : model));
            if (result == null) {
                log.warn("{} produced no usable output", label);
            }
            return result;
        } catch (LlmFatalException e) {
            throw e;   // billing / auth error or live run aborted: never a silent fallback
        } catch (Exception e) {
            log.error("{} execution failed: {}", label, e.getMessage());
            return null;
        }
    }

    PartialDraftingResult parseAndSanitize(String json, String model) {
        try {
            return parseOrThrow(json, model);
        } catch (IllegalArgumentException e) {
            log.warn("Failed to parse partial-drafting writer JSON: {}", e.getMessage());
            return null;
        }
    }

    /** @throws IllegalArgumentException (short message, no content) when the output is not usable */
    PartialDraftingResult parseOrThrow(String json, String model) {
        Map<String, Object> map = AiOutputParser.readJsonObject(objectMapper, json);

        List<PartialSectionAddition> sections = new ArrayList<>();
        if (map.get("sections") instanceof List<?> secList) {
            for (Object item : secList) {
                if (item instanceof Map<?, ?> m) {
                    int sec;
                    try {
                        sec = m.get("section") != null ? Integer.parseInt(m.get("section").toString().trim()) : 4;
                    } catch (NumberFormatException e) {
                        throw new IllegalArgumentException("'section' must be the number 4, 5 or 6");
                    }
                    String after = AiOutputParser.str(m.get("after_block"));
                    String html = HtmlSanitizer.sanitize(m.get("html") != null ? m.get("html").toString() : "");
                    if (!html.isBlank()) {
                        sections.add(new PartialSectionAddition(sec, after, html));
                    }
                }
            }
        }
        if (sections.isEmpty()) {
            throw new IllegalArgumentException("'sections' is missing or has no non-empty html (keys present: "
                    + new TreeSet<>(map.keySet()) + ")");
        }

        return new PartialDraftingResult(
                sections,
                AiOutputParser.citations(map),
                AiOutputParser.stringList(map, "documents"),
                AiOutputParser.str(map.get("summary_line")),
                model,
                PROMPT_VERSION,
                AiOutputParser.assumedFacts(map));
    }

    private PartialDraftingResult stubResult(MatchedIssue issue) {
        String html = "<p>[STUB - no model call] Additional argument for Issue #" + issue.issueNo()
                + " to be written by the partial-drafting model.</p>";
        return new PartialDraftingResult(
                List.of(new PartialSectionAddition(4, null, html)),
                List.of(), List.of(), null, "stub", PROMPT_VERSION);
    }

    private String loadPrompt() {
        try {
            ClassPathResource res = new ClassPathResource("prompts/" + PROMPT_VERSION + ".md", PartialDraftingAgent.class.getClassLoader());
            try (InputStream is = res.getInputStream()) {
                return new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Prompt prompts/" + PROMPT_VERSION + ".md missing from classpath", e);
        }
    }
}
