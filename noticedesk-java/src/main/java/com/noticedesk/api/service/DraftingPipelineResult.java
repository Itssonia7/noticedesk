package com.noticedesk.api.service;

import com.noticedesk.api.agent.CitationVerificationAgent.VerifiedCitation;
import com.noticedesk.api.agent.DraftingAgent.GeneratedDraft;
import com.noticedesk.api.agent.NewIssueDraftingAgent.AiIssueSectionRecord;
import com.noticedesk.api.model.matching.DraftCheckResult;
import com.noticedesk.api.model.matching.SourceMapEntry;

import java.util.List;
import java.util.Map;

public record DraftingPipelineResult(
        GeneratedDraft draft,
        List<VerifiedCitation> citations,
        Map<String, Object> citationSummary,
        int ragHitCount,
        int diskCacheHitCount,
        int opusCallCount,
        int totalInputTokens,
        int totalOutputTokens,
        String stopReason,
        List<SourceMapEntry> paragraphSourceMap,
        List<DraftCheckResult> checkResults,
        List<AiIssueSectionRecord> aiIssueSections,
        Map<String, Object> checkContext,
        List<IssueMatchRecord> issueMatches,
        Map<String, Object> matchingLog
) {
    public DraftingPipelineResult {
        if (issueMatches == null) issueMatches = List.of();
    }

    /**
     * Without the matching log ({@code matchingLog}: the shortlist shown to the matcher with label scores and ranks, the
     * title pass and matching call usage and cost, and the rank of each issue's chosen card; empty or null when none).
     */
    public DraftingPipelineResult(
            GeneratedDraft draft,
            List<VerifiedCitation> citations,
            Map<String, Object> citationSummary,
            int ragHitCount,
            int diskCacheHitCount,
            int opusCallCount,
            int totalInputTokens,
            int totalOutputTokens,
            String stopReason,
            List<SourceMapEntry> paragraphSourceMap,
            List<DraftCheckResult> checkResults,
            List<AiIssueSectionRecord> aiIssueSections,
            Map<String, Object> checkContext,
            List<IssueMatchRecord> issueMatches
    ) {
        this(draft, citations, citationSummary, ragHitCount, diskCacheHitCount, opusCallCount, totalInputTokens,
                totalOutputTokens, stopReason, paragraphSourceMap, checkResults, aiIssueSections, checkContext, issueMatches, null);
    }

    /**
     * Without the per-issue match records ({@code issueMatches}: one row per issue for issue_matches, see
     * {@link IssueMatchRecord}; empty when the producer has none).
     */
    public DraftingPipelineResult(
            GeneratedDraft draft,
            List<VerifiedCitation> citations,
            Map<String, Object> citationSummary,
            int ragHitCount,
            int diskCacheHitCount,
            int opusCallCount,
            int totalInputTokens,
            int totalOutputTokens,
            String stopReason,
            List<SourceMapEntry> paragraphSourceMap,
            List<DraftCheckResult> checkResults,
            List<AiIssueSectionRecord> aiIssueSections,
            Map<String, Object> checkContext
    ) {
        this(draft, citations, citationSummary, ragHitCount, diskCacheHitCount, opusCallCount, totalInputTokens,
                totalOutputTokens, stopReason, paragraphSourceMap, checkResults, aiIssueSections, checkContext, List.of());
    }

    /**
     * Without a check context. {@code checkContext} is what the deterministic checks need to run again on edited text
     * (notice provision, stage template, the matched issues and notice block, as JSON-shaped maps); empty when unknown.
     */
    public DraftingPipelineResult(
            GeneratedDraft draft,
            List<VerifiedCitation> citations,
            Map<String, Object> citationSummary,
            int ragHitCount,
            int diskCacheHitCount,
            int opusCallCount,
            int totalInputTokens,
            int totalOutputTokens,
            String stopReason,
            List<SourceMapEntry> paragraphSourceMap,
            List<DraftCheckResult> checkResults,
            List<AiIssueSectionRecord> aiIssueSections
    ) {
        this(draft, citations, citationSummary, ragHitCount, diskCacheHitCount, opusCallCount, totalInputTokens,
                totalOutputTokens, stopReason, paragraphSourceMap, checkResults, aiIssueSections, Map.of());
    }

    public DraftingPipelineResult(
            GeneratedDraft draft,
            List<VerifiedCitation> citations,
            Map<String, Object> citationSummary,
            int ragHitCount,
            int diskCacheHitCount,
            int opusCallCount,
            int totalInputTokens,
            int totalOutputTokens,
            String stopReason,
            List<SourceMapEntry> paragraphSourceMap,
            List<DraftCheckResult> checkResults
    ) {
        this(draft, citations, citationSummary, ragHitCount, diskCacheHitCount, opusCallCount,
                totalInputTokens, totalOutputTokens, stopReason, paragraphSourceMap, checkResults, List.of());
    }

    public DraftingPipelineResult(
            GeneratedDraft draft,
            List<VerifiedCitation> citations,
            Map<String, Object> citationSummary,
            int ragHitCount,
            int diskCacheHitCount,
            int opusCallCount,
            int totalInputTokens,
            int totalOutputTokens,
            String stopReason
    ) {
        this(draft, citations, citationSummary, ragHitCount, diskCacheHitCount, opusCallCount,
                totalInputTokens, totalOutputTokens, stopReason, List.of(), List.of(), List.of());
    }
}
