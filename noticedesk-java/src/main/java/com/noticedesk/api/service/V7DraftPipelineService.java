package com.noticedesk.api.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.CitationVerificationAgent.VerifiedCitation;
import com.noticedesk.api.agent.DraftingAgent.DraftSection;
import com.noticedesk.api.agent.DraftingAgent.DraftingInput;
import com.noticedesk.api.agent.DraftingAgent.GeneratedDraft;
import com.noticedesk.api.agent.IndianKanoonClient;
import com.noticedesk.api.agent.NewIssueDraftingAgent.AiIssueSectionRecord;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.model.matching.DraftCheckResult;
import com.noticedesk.api.service.learned.LearnedLibrary;
import com.noticedesk.api.service.llm.ApiUsageLogService;
import com.noticedesk.api.service.llm.CostCapExceededException;
import com.noticedesk.api.service.llm.DraftRunContext;
import com.noticedesk.api.service.llm.DraftRunGuard;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.service.llm.LlmFatalException;
import com.noticedesk.api.service.llm.NoticeCallBudget;
import com.noticedesk.api.service.matching.CatalogueService;
import com.noticedesk.api.service.matching.GstStateCodes;
import com.noticedesk.api.service.privacy.AnonymisationMap;
import com.noticedesk.api.service.privacy.KnownIdentifiers;
import com.noticedesk.api.service.privacy.NoticeAnonymiser;
import com.noticedesk.api.service.privacy.PromptPrivacyGuard;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * One v7 draft run, as the website's draft button runs it (and the live test runners reuse it):
 * <ol>
 *   <li>the WHOLE notice text (no excerpt cut) goes through {@link NoticeAnonymiser} and a second pass with the
 *       client's identifiers from the firm's records ({@link KnownIdentifiers}); the pipeline input carries
 *       placeholders only;</li>
 *   <li>the pipeline ({@link V7PipelineWiring}) runs inside a {@link DraftRunContext}: a strict per-draft budget
 *       ({@link DraftRunGuard}, default INR 25) checked before every call, a stop after failed calls in a row, and a
 *       {@link PromptPrivacyGuard} on every outgoing prompt;</li>
 *   <li>the result is checked: a refused call, an AI writer that failed, no issue found or checks that did not run
 *       end the run as {@link DraftRunFailedException} with a reason a partner can read; nothing half-written is
 *       returned as complete;</li>
 *   <li>after the last model call the real values are put back into every text of the result (sections, partner
 *       note, citations, check details, AI section records), on the server.</li>
 * </ol>
 */
@Service
@Slf4j
public class V7DraftPipelineService {

    /** Draft flag (warn): the anonymiser's self-check still saw value-shaped tokens (shapes only, never a value). */
    public static final String CHECK_ANONYMISER_RESIDUAL = "FLAG_ANONYMISER_RESIDUAL";
    public static final String FLAG_ANONYMISER_RESIDUAL = "warn:anonymiser_residual";
    /** The provider that may see a text with a residual (the paid, no-training API); any other is refused. */
    public static final String TRUSTED_PROVIDER = "anthropic";

    /** Placeholders the pipeline leaves when a writer failed or was refused: such a draft is not complete. */
    static final List<String> INCOMPLETE_MARKERS = List.of(
            V7DraftingPipelineService.AI_FAILED_PLACEHOLDER,
            V7DraftingPipelineService.AI_SKIPPED_COST_CAP_PLACEHOLDER,
            "[[PENDING_AI]]");

    private final AppProperties properties;
    private final ApiUsageLogService usage;
    private final V7DraftingPipelineService pipeline;

    @Autowired
    public V7DraftPipelineService(AppProperties properties, NamedParameterJdbcTemplate jdbc, ObjectMapper om,
                                  LlmFactory llmFactory, ApiUsageLogService usage, CatalogueService catalogue,
                                  @Autowired(required = false) LearnedLibrary learnedLibrary,
                                  @Autowired(required = false) IndianKanoonClient ikClient) {
        this(properties, usage, V7PipelineWiring.build(new V7PipelineWiring.Parts(properties, jdbc, om, llmFactory, usage,
                catalogue, learnedLibrary, ikClient)));
    }

    /** With a pipeline built elsewhere (the live runners, tests); it must come from {@link V7PipelineWiring}. */
    public V7DraftPipelineService(AppProperties properties, ApiUsageLogService usage, V7DraftingPipelineService pipeline) {
        this.properties = properties;
        this.usage = usage;
        this.pipeline = pipeline;
    }

    public V7DraftingPipelineService pipeline() {
        return pipeline;
    }

    // ------------------------------------------------------------------ request / result

    /**
     * One draft run. {@code noticeText} is the whole notice text (real values); {@code known} the client's identifiers
     * from the firm's records; {@code documentType} the triage label; {@code noticeSection} / {@code issueDate} /
     * {@code financialYear} are not identifying and are passed as they are.
     */
    public record DraftRequest(UUID tenantId, UUID noticeId, UUID draftId, String noticeText, KnownIdentifiers known,
                               String documentType, String noticeSection, String issueDate, String financialYear,
                               String tone, String partnerInstructions, Map<String, Object> storedNotice) {
        public DraftRequest {
            storedNotice = storedNotice != null ? storedNotice : Map.of();
        }

        /**
         * A request without further stored facts. {@code storedNotice} holds the rest of the stored upload parse (notice
         * number, reply due date, authority, ...) under the notice-map keys: a fallback only, the pipeline reads the
         * header from the notice text first.
         */
        public DraftRequest(UUID tenantId, UUID noticeId, UUID draftId, String noticeText, KnownIdentifiers known,
                            String documentType, String noticeSection, String issueDate, String financialYear, String tone,
                            String partnerInstructions) {
            this(tenantId, noticeId, draftId, noticeText, known, documentType, noticeSection, issueDate, financialYear, tone,
                    partnerInstructions, Map.of());
        }

        /** A request without partner instructions. */
        public DraftRequest(UUID tenantId, UUID noticeId, UUID draftId, String noticeText, KnownIdentifiers known,
                            String documentType, String noticeSection, String issueDate, String financialYear, String tone) {
            this(tenantId, noticeId, draftId, noticeText, known, documentType, noticeSection, issueDate, financialYear, tone, null);
        }
    }

    /**
     * The notice text and the partner's instructions anonymised in ONE pass (the firm's known identifiers and the
     * layout pass, one mapping), so a name the partner types gets the same placeholder the notice uses and the run's
     * privacy guard covers both. {@code instructions} is the anonymised instructions, or null when none were given.
     */
    public record PreparedRun(PreparedNotice notice, String instructions) {}

    /** Separates the partner's instructions from the notice text while both are anonymised in one pass. */
    static final String INSTRUCTIONS_MARKER = "\n\n[instructions from the reviewing partner follow]\n";

    public static PreparedRun prepareWithInstructions(String noticeText, String instructions, KnownIdentifiers known) {
        if (instructions == null || instructions.isBlank()) return new PreparedRun(prepare(noticeText, known), null);
        PreparedNotice both = prepare((noticeText != null ? noticeText : "") + INSTRUCTIONS_MARKER + instructions.strip(), known);
        String text = both.text();
        int at = text.lastIndexOf(INSTRUCTIONS_MARKER);
        String noticePart = at >= 0 ? text.substring(0, at) : text;
        String instructionPart = at >= 0 ? text.substring(at + INSTRUCTIONS_MARKER.length()) : null;
        return new PreparedRun(new PreparedNotice(noticePart, both.map(), both.residual(), both.privacy()), instructionPart);
    }

    /** The text every model call sees, the mapping back to the real values and the anonymiser's self-check. */
    public record PreparedNotice(String text, AnonymisationMap map, NoticeAnonymiser.Residual residual,
                                 PromptPrivacyGuard privacy) {
        public String restore(String s) {
            return NoticeAnonymiser.deAnonymise(s, map);
        }

        public int residualCount() {
            return residual != null ? residual.total() : 0;
        }

        /** Counts only, never a value. */
        public String privacyLine() {
            return "Privacy: anonymised " + map.summaryLine() + ", " + (residual != null ? residual.line() : "residual: 0");
        }
    }

    /**
     * A finished run: {@code anonymised} is the result as the pipeline produced it (placeholders), {@code restored} the
     * same result with the real values back; {@code spentInr} what the run spent against its cap.
     */
    public record DraftOutcome(PreparedNotice notice, DraftingPipelineResult anonymised, DraftingPipelineResult restored,
                               BigDecimal spentInr) {}

    /** The run stopped: {@code reason} is shown to the partner (no notice text beyond what the partner already has). */
    public static class DraftRunFailedException extends RuntimeException {
        private final BigDecimal spentInr;

        public DraftRunFailedException(String reason, BigDecimal spentInr, Throwable cause) {
            super(reason, cause);
            this.spentInr = spentInr;
        }

        public BigDecimal spentInr() {
            return spentInr;
        }
    }

    // ------------------------------------------------------------------ steps

    /** Step 1: anonymise the whole text (layout pass + the firm's known identifiers) and build the prompt guard. */
    public static PreparedNotice prepare(String noticeText, KnownIdentifiers known) {
        KnownIdentifiers k = known != null ? known : new KnownIdentifiers();
        NoticeAnonymiser.Result r = k.anonymise(noticeText != null ? noticeText : "");
        return new PreparedNotice(r.text(), r.map(), r.residual(), PromptPrivacyGuard.of(r.map(), k));
    }

    /** The warn flag of a text whose anonymised form still carries value-shaped tokens; null when clean. */
    public static DraftCheckResult residualFlag(PreparedNotice n) {
        if (n == null || n.residualCount() == 0) return null;
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("flag", FLAG_ANONYMISER_RESIDUAL);
        details.put("residual", n.residual().total());
        details.put("shapes", n.residual().countsByShape());
        return new DraftCheckResult(CHECK_ANONYMISER_RESIDUAL, "warn", false, details);
    }

    /** Providers configured for the v7 agents that are not {@link #TRUSTED_PROVIDER}. */
    List<String> untrustedProviders() {
        List<String> out = new ArrayList<>();
        AppProperties.Llm llm = properties != null ? properties.getLlm() : null;
        if (llm == null) return out;
        for (String agent : List.of("matching", "partial_drafting", "new_issue", "high_stakes", AppProperties.Llm.SHORTLIST)) {
            String p = llm.providerForAgent(agent);
            if (p != null && !p.isBlank() && !TRUSTED_PROVIDER.equalsIgnoreCase(p.trim()) && !"stub".equalsIgnoreCase(p.trim())
                    && !out.contains(p.trim().toLowerCase(Locale.ROOT))) {
                out.add(p.trim().toLowerCase(Locale.ROOT));
            }
        }
        return out;
    }

    /** The pipeline input: every identifying field is the placeholder the anonymised text uses, or absent. */
    static DraftingInput input(DraftRequest r, PreparedNotice n) {
        return input(r, n, null);
    }

    /** As {@link #input(DraftRequest, PreparedNotice)} with the partner's ANONYMISED instructions for the writers. */
    static DraftingInput input(DraftRequest r, PreparedNotice n, String anonymisedInstructions) {
        String clientName = placeholderOfKind(n.map(), AnonymisationMap.KIND_TAXPAYER_NAME, r.known(), null);
        String gstin = placeholderOfKind(n.map(), AnonymisationMap.KIND_GSTIN, r.known(), 15);
        String state = gstin != null ? GstStateCodes.nameForGstin(gstin).orElse(null) : null;
        Map<String, Object> notice = new LinkedHashMap<>();
        notice.put("notice_id", r.noticeId() != null ? r.noticeId().toString() : null);
        notice.put("tenant_id", r.tenantId());
        r.storedNotice().forEach((k, v) -> { if (v != null && !v.toString().isBlank()) notice.put(k, v); });
        if (r.documentType() != null) notice.put("document_type", r.documentType());
        if (r.issueDate() != null) notice.put("issue_date", r.issueDate());
        if (r.noticeSection() != null) notice.put("section", r.noticeSection());
        return new DraftingInput(r.noticeId(), r.tone() != null ? r.tone() : "formal", anonymisedInstructions, clientName, null, null, "Regular",
                gstin, state, "CGST Act", r.financialYear(), null, notice, Map.of(), n.text(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), null, null);
    }

    /**
     * The placeholder the mapping holds for the client's own value of {@code kind} (the known identifier), else the
     * first placeholder of that kind; null when the text carried none. {@code length} filters by placeholder length.
     */
    private static String placeholderOfKind(AnonymisationMap map, String kind, KnownIdentifiers known, Integer length) {
        if (known != null) {
            for (KnownIdentifiers.Known k : known.values()) {
                if (!kind.equals(k.kind())) continue;
                for (AnonymisationMap.Entry e : map.entries()) {
                    if (e.value().replaceAll("\\s+", " ").equalsIgnoreCase(k.value().replaceAll("\\s+", " "))) return e.placeholder();
                }
            }
        }
        for (AnonymisationMap.Entry e : map.entries()) {
            if (kind.equals(e.kind()) && (length == null || e.placeholder().length() == length)) return e.placeholder();
        }
        return null;
    }

    // ------------------------------------------------------------------ the run

    /**
     * Runs the draft: anonymise, pipeline under the per-draft guard, completeness checks, restore.
     *
     * @throws DraftRunFailedException with the reason when any stage fails or the cost cap would be passed
     */
    public DraftOutcome run(DraftRequest r) {
        if (r.noticeText() == null || r.noticeText().isBlank()) {
            throw new DraftRunFailedException("The notice has no text to draft from: run text extraction (OCR) on the notice first.",
                    BigDecimal.ZERO, null);
        }
        PreparedRun prepared = prepareWithInstructions(r.noticeText(), r.partnerInstructions(), r.known());
        PreparedNotice n = prepared.notice();
        log.info("draft_run notice_id={} draft_id={} text_chars={} partner_instructions_chars={} {}", r.noticeId(), r.draftId(),
                r.noticeText().length(), prepared.instructions() != null ? prepared.instructions().length() : 0, n.privacyLine());
        if (n.residualCount() > 0) {
            List<String> untrusted = untrustedProviders();
            if (!untrusted.isEmpty()) {
                throw new DraftRunFailedException("Privacy check stopped the draft before any model call: the anonymised notice "
                        + "still shows " + n.residual().line() + " and the configured provider(s) " + untrusted
                        + " may not see it. No model call was made.", BigDecimal.ZERO, null);
            }
        }
        DraftRunGuard guard = DraftRunGuard.fromProperties(properties);
        NoticeCallBudget budget = guard.budget(properties, usage);
        DraftingPipelineResult result;
        try (DraftRunContext ignored = DraftRunContext.open(r.tenantId(), r.draftId(), guard, n.privacy())) {
            result = pipeline.runPipeline(input(r, n, prepared.instructions()), r.tenantId(), r.noticeId(), budget, true);
        } catch (CostCapExceededException e) {
            throw failed("Stopped at the per-draft cost cap of INR " + guard.maxCostInr().toPlainString()
                    + " before the next call (" + e.getMessage() + "). Spent so far: INR "
                    + budget.spentInr().setScale(2, java.math.RoundingMode.HALF_UP).toPlainString() + " of the INR "
                    + guard.maxCostInr().toPlainString() + " cap. No draft was saved; raise "
                    + "DRAFTING_MAX_COST_INR_PER_DRAFT or retry.", budget, n, e);
        } catch (MatchingFailedException e) {
            throw failed("Issue matching did not produce a usable result: " + e.getMessage() + ".", budget, n, e);
        } catch (LlmFatalException e) {
            throw failed("A model call failed and the draft run was stopped: " + e.getMessage() + ".", budget, n, e);
        } catch (RuntimeException e) {
            log.error("draft_run_failed notice_id={} draft_id={}", r.noticeId(), r.draftId(), e);
            throw failed("The draft pipeline failed (" + e.getClass().getSimpleName()
                    + (e.getMessage() != null ? ": " + e.getMessage() : "") + ").", budget, n, e);
        }

        String incomplete = incompleteReason(result, budget);
        if (incomplete != null) throw failed(incomplete, budget, n, null);

        DraftCheckResult residual = residualFlag(n);
        if (residual != null) result = withExtraChecks(result, List.of(residual));
        DraftingPipelineResult restored = restore(result, n::restore);
        if (stubRun()) restored = labelledAsStub(restored);
        return new DraftOutcome(n, result, restored, budget.spentInr());
    }

    /** The first line of the partner note of a draft made on the stub provider (rehearsal output, not a reply). */
    public static final String STUB_NOTE = "STUB OUTPUT - NOT A REAL DRAFT. Made with the stub AI provider "
            + "(LLM_PROVIDER_PRIMARY=stub): canned answers, no model call, nothing billed. For rehearsing the website only; "
            + "never send it.";

    /** True when every model the run could use is the stub provider (the free rehearsal). */
    boolean stubRun() {
        return properties != null && !com.noticedesk.api.service.ocr.OcrFactory.realLlmConfigured(properties);
    }

    static DraftingPipelineResult labelledAsStub(DraftingPipelineResult r) {
        if (r == null || r.draft() == null) return r;
        GeneratedDraft d = r.draft();
        String note = d.internalPartnerNote() != null && !d.internalPartnerNote().isBlank()
                ? STUB_NOTE + "\n\n" + d.internalPartnerNote() : STUB_NOTE;
        GeneratedDraft labelled = new GeneratedDraft(d.sections(), note, d.clientSummary(), d.promptVersion(), d.model(),
                d.providerName(), d.inputTokens(), d.outputTokens());
        return new DraftingPipelineResult(labelled, r.citations(), r.citationSummary(), r.ragHitCount(), r.diskCacheHitCount(),
                r.opusCallCount(), r.totalInputTokens(), r.totalOutputTokens(), r.stopReason(), r.paragraphSourceMap(),
                r.checkResults(), r.aiIssueSections(), r.checkContext(), r.issueMatches(), r.matchingLog());
    }

    private static DraftRunFailedException failed(String reason, NoticeCallBudget budget, PreparedNotice n, Throwable cause) {
        // the reason is for the partner: real values back in, never a placeholder
        return new DraftRunFailedException(n.restore(reason), budget.spentInr(), cause);
    }

    /** Why a pipeline result is not a complete draft, or null when it is. */
    static String incompleteReason(DraftingPipelineResult result, NoticeCallBudget budget) {
        if (budget != null && budget.budgetRefusals() > 0) {
            return "Stopped at the per-draft cost cap: " + budget.lastRefusal() + ". No draft was saved.";
        }
        if (result == null || result.draft() == null || result.draft().sections() == null || result.draft().sections().isEmpty()) {
            return "The pipeline produced no draft sections.";
        }
        if (result.checkResults() == null || result.checkResults().isEmpty()) {
            return "The automatic draft checks did not run, so the draft cannot be shown as complete.";
        }
        for (DraftSection s : result.draft().sections()) {
            String body = s.bodyHtml() != null ? s.bodyHtml() : "";
            for (String marker : INCOMPLETE_MARKERS) {
                if (body.contains(marker)) {
                    return "An AI writer did not produce its part of the reply (section " + s.num()
                            + " still carries " + marker + "). No draft was saved; retry the draft.";
                }
            }
        }
        return null;
    }

    static DraftingPipelineResult withExtraChecks(DraftingPipelineResult r, List<DraftCheckResult> extra) {
        List<DraftCheckResult> checks = new ArrayList<>(r.checkResults() != null ? r.checkResults() : List.of());
        checks.addAll(extra);
        return new DraftingPipelineResult(r.draft(), r.citations(), r.citationSummary(), r.ragHitCount(), r.diskCacheHitCount(),
                r.opusCallCount(), r.totalInputTokens(), r.totalOutputTokens(), r.stopReason(), r.paragraphSourceMap(), checks,
                r.aiIssueSections(), r.checkContext(), r.issueMatches(), r.matchingLog());
    }

    // ------------------------------------------------------------------ restore

    /** The result with {@code restorer} applied to every text it carries (after the last model call). */
    public static DraftingPipelineResult restore(DraftingPipelineResult r, Function<String, String> restorer) {
        if (r == null) return null;
        GeneratedDraft d = r.draft();
        GeneratedDraft draft = null;
        if (d != null) {
            List<DraftSection> sections = new ArrayList<>();
            if (d.sections() != null) {
                for (DraftSection s : d.sections()) {
                    sections.add(new DraftSection(s.num(), apply(restorer, s.title()), apply(restorer, s.bodyHtml())));
                }
            }
            draft = new GeneratedDraft(sections, apply(restorer, d.internalPartnerNote()), apply(restorer, d.clientSummary()),
                    d.promptVersion(), d.model(), d.providerName(), d.inputTokens(), d.outputTokens());
        }
        List<VerifiedCitation> citations = new ArrayList<>();
        if (r.citations() != null) {
            for (VerifiedCitation c : r.citations()) citations.add(restoreCitation(c, restorer));
        }
        List<DraftCheckResult> checks = new ArrayList<>();
        if (r.checkResults() != null) {
            for (DraftCheckResult c : r.checkResults()) {
                @SuppressWarnings("unchecked")
                Map<String, Object> details = (Map<String, Object>) restoreValue(c.details(), restorer);
                checks.add(new DraftCheckResult(c.checkName(), c.severity(), c.passed(), details));
            }
        }
        List<AiIssueSectionRecord> ai = new ArrayList<>();
        if (r.aiIssueSections() != null) {
            for (AiIssueSectionRecord a : r.aiIssueSections()) {
                @SuppressWarnings("unchecked")
                Map<String, Object> out = (Map<String, Object>) restoreValue(a.outputJson(), restorer);
                ai.add(new AiIssueSectionRecord(a.issueNo(), a.model(), a.promptVersion(), out, a.status()));
            }
        }
        return new DraftingPipelineResult(draft, citations, r.citationSummary(), r.ragHitCount(), r.diskCacheHitCount(),
                r.opusCallCount(), r.totalInputTokens(), r.totalOutputTokens(), r.stopReason(), r.paragraphSourceMap(), checks, ai,
                restoreContext(r.checkContext(), restorer), restoreMatches(r.issueMatches(), restorer),
                r.matchingLog() != null ? restoreContext(r.matchingLog(), restorer) : null);
    }

    private static List<IssueMatchRecord> restoreMatches(List<IssueMatchRecord> l, Function<String, String> f) {
        List<IssueMatchRecord> out = new ArrayList<>();
        for (IssueMatchRecord m : l != null ? l : List.<IssueMatchRecord>of()) out.add(m.mapText(f));
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> restoreContext(Map<String, Object> ctx, Function<String, String> f) {
        if (ctx == null || ctx.isEmpty()) return Map.of();
        return (Map<String, Object>) restoreValue(ctx, f);
    }

    private static VerifiedCitation restoreCitation(VerifiedCitation c, Function<String, String> f) {
        return new VerifiedCitation(apply(f, c.caseName()), apply(f, c.citationString()), apply(f, c.rawText()), c.status(),
                c.sourceUrl(), apply(f, c.verifiedParagraphText()), c.propositionMatchConfidence(), c.actionTaken(),
                apply(f, c.details()), c.court(), c.year(), apply(f, c.quotedText()));
    }

    private static Object restoreValue(Object v, Function<String, String> f) {
        if (v instanceof String s) return f.apply(s);
        if (v instanceof Map<?, ?> m) {
            Map<Object, Object> out = new LinkedHashMap<>();
            m.forEach((k, val) -> out.put(k, restoreValue(val, f)));
            return out;
        }
        if (v instanceof List<?> l) {
            List<Object> out = new ArrayList<>();
            for (Object o : l) out.add(restoreValue(o, f));
            return out;
        }
        if (v instanceof Set<?> set) {
            List<Object> out = new ArrayList<>();
            for (Object o : set) out.add(restoreValue(o, f));
            return new java.util.LinkedHashSet<>(out);
        }
        return v;
    }

    private static String apply(Function<String, String> f, String s) {
        return s == null ? null : f.apply(s);
    }

    /** True when {@code text} still carries a placeholder of {@code map} (a check used by tests and the store). */
    public static boolean carriesPlaceholder(String text, AnonymisationMap map) {
        if (text == null || map == null) return false;
        for (AnonymisationMap.Entry e : map.entries()) {
            if (text.toLowerCase(Locale.ROOT).contains(e.placeholder().toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }
}
