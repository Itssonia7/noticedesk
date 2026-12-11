package com.noticedesk.api.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.AssumedFact;
import com.noticedesk.api.agent.CitationVerificationAgent;
import com.noticedesk.api.service.citations.DraftCitationReport;
import com.noticedesk.api.service.citations.LibraryCitation;
import com.noticedesk.api.service.citations.LibraryCitationService;
import com.noticedesk.api.service.citations.ReferenceClass;
import com.noticedesk.api.service.citations.ReferenceClassifier;
import com.noticedesk.api.service.citations.TemplateCitationExtractor;
import com.noticedesk.api.agent.CitationVerificationAgent.CitationVerificationResult;
import com.noticedesk.api.agent.CitationVerificationAgent.VerifiedCitation;
import com.noticedesk.api.agent.DraftingAgent.DraftSection;
import com.noticedesk.api.agent.DraftingAgent.DraftingInput;
import com.noticedesk.api.agent.DraftingAgent.GeneratedDraft;
import com.noticedesk.api.agent.HighStakesDraftingAgent;
import com.noticedesk.api.agent.HighStakesDraftingAgent.HighStakesResult;
import com.noticedesk.api.agent.IssueMatchingAgent;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchingResult;
import com.noticedesk.api.agent.NewIssueDraftingAgent;
import com.noticedesk.api.agent.NewIssueDraftingAgent.AiIssueSectionRecord;
import com.noticedesk.api.agent.NewIssueDraftingAgent.NewIssueDraftingResult;
import com.noticedesk.api.agent.PartialDraftingAgent;
import com.noticedesk.api.agent.PartialDraftingAgent.PartialDraftingResult;
import com.noticedesk.api.agent.PartialDraftingAgent.PartialSectionAddition;
import com.noticedesk.api.agent.PartialDraftingAgent.RawAiCitation;
import com.noticedesk.api.agent.TemplateVariableAgent;
import com.noticedesk.api.agent.TemplateVariableAgent.IssueVariableRequest;
import com.noticedesk.api.agent.TemplateVariableAgent.TemplateVariablesResult;
import com.noticedesk.api.agent.TemplateVariableAgent.VariableSpec;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.model.matching.DraftCheckResult;
import com.noticedesk.api.model.matching.IssueCard;
import com.noticedesk.api.model.matching.ReplyTemplate;
import com.noticedesk.api.service.llm.ApiUsageLogService;
import com.noticedesk.api.service.llm.NoticeCallBudget;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedNoticeInfo;
import com.noticedesk.api.service.matching.CatalogueService;
import com.noticedesk.api.service.matching.CodeDefectMerger;
import com.noticedesk.api.service.matching.DefectChecker;
import com.noticedesk.api.service.matching.DemandTotals;
import com.noticedesk.api.service.matching.TemplateVariableKinds;
import com.noticedesk.api.service.matching.DefectChecker.CodeDefect;
import com.noticedesk.api.service.matching.DraftCheckService;
import com.noticedesk.api.service.matching.DraftTextCleanup;
import com.noticedesk.api.service.matching.GstStateCodes;
import com.noticedesk.api.service.matching.IssueFlags;
import com.noticedesk.api.service.matching.NoticeHeaderFacts;
import com.noticedesk.api.service.matching.NoticeHeaderReader;
import com.noticedesk.api.service.matching.PrayerStripper;
import com.noticedesk.api.service.matching.ReadyDraftValidity;
import com.noticedesk.api.service.matching.NoticeObjections;
import com.noticedesk.api.service.matching.ObjectionCoverage;
import com.noticedesk.api.service.matching.UnsureIssues;
import com.noticedesk.api.service.matching.ReplyAssemblyService;
import com.noticedesk.api.service.matching.ReplyAssemblyService.AiFragment;
import com.noticedesk.api.service.matching.ReplyAssemblyService.AiIssueContent;
import com.noticedesk.api.service.matching.ReplyAssemblyService.AssembledReplyResult;
import com.noticedesk.api.service.matching.ReplyAssemblyService.AssembledSection;
import com.noticedesk.api.service.matching.ReplyAssemblyService.HighStakesContent;
import com.noticedesk.api.service.matching.CardShortlister;
import com.noticedesk.api.service.learned.LearnedEntry;
import com.noticedesk.api.service.learned.LearnedLibrary;
import com.noticedesk.api.service.matching.StageResolver;
import com.noticedesk.api.service.matching.StageResolver.ResponseStage;
import com.noticedesk.api.service.matching.TemplateFillService;
import com.noticedesk.api.service.matching.TemplateFillService.FilledTemplateResult;
import com.noticedesk.api.util.HtmlSanitizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import com.noticedesk.api.service.llm.DraftRunContext;
import java.util.*;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Architecture v7 drafting pipeline.
 * <ol>
 *   <li>Stage 1: issue matching against the cached card catalogue (status full | partial | none).</li>
 *   <li>Stage 1b: one TemplateVariableAgent call per notice for the card-specific template variables the
 *       matcher does not extract (merged into the issue facts before the fill).</li>
 *   <li>Stage 2: code-only template fill for full matches.</li>
 *   <li>Stage 3: AI writers for partial (PartialDraftingAgent) and unmatched (NewIssueDraftingAgent) issues,
 *       high-stakes mode (HighStakesDraftingAgent writes 01/03 and the AI parts of 04/05/06), then
 *       IndianKanoon verification of every AI citation.</li>
 *   <li>15-section assembly, deterministic code checks (draft_flags) and the Section 13 partner note.</li>
 * </ol>
 */
@Service
@Slf4j
public class V7DraftingPipelineService {

    private final IssueMatchingAgent issueMatchingAgent;
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final TemplateFillService templateFillService;
    private final ReplyAssemblyService replyAssemblyService;
    private final DraftCheckService draftCheckService;
    private final PartialDraftingAgent partialDraftingAgent;
    private final NewIssueDraftingAgent newIssueDraftingAgent;
    private final HighStakesDraftingAgent highStakesDraftingAgent;
    private final CitationVerificationAgent citationVerificationAgent;
    private final TemplateVariableAgent templateVariableAgent;
    private final AppProperties properties;
    private final ApiUsageLogService apiUsageLogService;

    /** Draft flag (info): the template variable step made no call (no issue had a template with an unknown variable). */
    public static final String FLAG_VARIABLE_AGENT_SKIPPED = "info:variable_agent_skipped";
    /** Draft flag (warn): the template variable step was refused by the per-notice budget; placeholders stay [[MISSING]]. */
    public static final String FLAG_VARIABLE_AGENT_NOT_CALLED = "warn:variable_agent_not_called";
    /** Draft flag (warn): the template variable step failed or returned unusable output twice; placeholders stay [[MISSING]]. */
    public static final String FLAG_VARIABLE_AGENT_FAILED = "warn:variable_agent_failed";
    /** Draft flag (warn): a value read for a template variable was not of the variable's kind and was not used. */
    public static final String FLAG_VARIABLE_REJECTED = "warn:template_variable_rejected";

    /** Why a production draft run stops when the matcher found nothing to answer. */
    public static final String NO_ISSUES_FOUND = "issue matching found no issue to answer in the notice";

    /** Client-facing placeholder for an AI issue the writer could not (or was not allowed to) write. */
    public static final String AI_FAILED_PLACEHOLDER = "[[PARTNER: AI draft failed — write manually]]";
    public static final String AI_SKIPPED_COST_CAP_PLACEHOLDER = "[[PARTNER: AI draft skipped — cost cap]]";
    /** Section 04 line for an unmatched issue with no substantive ground (new-issue writer not called). */
    public static final String NO_SUBSTANTIVE_GROUND_PLACEHOLDER =
            "[[PARTNER: no catalogue card and no substantive demand identified for this ground; review the document]]";
    /** Draft flag (info) raised when the new-issue writer was skipped for an issue without a substantive ground. */
    public static final String FLAG_NEW_ISSUE_WRITER_SKIPPED = "info:new_issue_writer_skipped";
    /** Draft flag (info): citations beyond {@code matching.citations.max-per-issue} were held back from IndianKanoon. */
    public static final String FLAG_CITATION_LIMIT = "info:citation_limit_applied";
    /**
     * Words in an unmatched issue's label / why that mark an administrative document rather than a ground
     * (a corrigendum, an intimation of hearing date, an acknowledgement, a reminder, no ground / demand).
     */
    static final List<String> ADMINISTRATIVE_ISSUE_WORDS =
            List.of("corrigendum", "hearing date", "acknowledg", "reminder", "no ground", "no demand");

    /** Draft flag (info): a primary card of the wrong response stage was swapped for its single sibling of the right stage. */
    public static final String FLAG_STAGE_CORRECTED = "info:stage_corrected";
    /** Draft flag (warn): a primary card's response stage differs from the input document's and no single sibling exists. */
    public static final String FLAG_STAGE_MISMATCH = "warn:stage_mismatch";

    /** Draft flag (info): the matching prompt carried a shortlist of the catalogue; details size, level, counts per source. */
    public static final String FLAG_SHORTLIST = "info:shortlist";
    /** Draft flag (warn): the shortlist's AI title pass failed or was refused; the shortlist used labels only. */
    public static final String FLAG_SHORTLIST_AI_SKIPPED = "warn:shortlist_ai_skipped";
    /** Draft flag (warn): the title pass answer was not readable JSON; its card ids were found in the text. */
    public static final String FLAG_SHORTLIST_AI_PARSE_FALLBACK = "warn:shortlist_ai_parse_fallback";

    /** Draft flag (info): the taxpayer's GSTIN was chosen by code from the document text over the matcher's / intake value. */
    public static final String FLAG_GSTIN_CORRECTED = "info:gstin_corrected";
    /** The client record has no legal name; the one named next to the taxpayer GSTIN in the notice is used. */
    public static final String FLAG_CLIENT_NAME_FROM_NOTICE = "info:client_name_from_notice";

    /** Card read access for the post-matching stage correction; null (tests) skips the correction. */
    private CatalogueService catalogueService;

    @Autowired(required = false)
    public void setCatalogueService(CatalogueService catalogueService) {
        this.catalogueService = catalogueService;
    }

    /** The assembly service (tests register in-memory stage templates on it). */
    public ReplyAssemblyService replyAssemblyService() {
        return replyAssemblyService;
    }

    /** The learned library: every new-issue writer output for an issue with no card is saved there; null skips it. */
    private LearnedLibrary learnedLibrary;

    /** Stored one-time results of the template citations; null = every template case citation "not yet verified". */
    private LibraryCitationService libraryCitationService;

    @Autowired(required = false)
    public void setLibraryCitationService(LibraryCitationService libraryCitationService) {
        this.libraryCitationService = libraryCitationService;
    }

    @Autowired(required = false)
    public void setLearnedLibrary(LearnedLibrary learnedLibrary) {
        this.learnedLibrary = learnedLibrary;
    }

    /** ai_issue_sections output keys of a section also saved as a learned entry (mirrored in the entry_id / source_run columns). */
    public static final String OUTPUT_LEARNED_ENTRY_ID = "learned_entry_id";
    public static final String OUTPUT_LEARNED_SOURCE_RUN = "learned_source_run";

    @Autowired
    public V7DraftingPipelineService(
            IssueMatchingAgent issueMatchingAgent,
            NamedParameterJdbcTemplate jdbc,
            ObjectMapper objectMapper,
            TemplateFillService templateFillService,
            ReplyAssemblyService replyAssemblyService,
            DraftCheckService draftCheckService,
            PartialDraftingAgent partialDraftingAgent,
            NewIssueDraftingAgent newIssueDraftingAgent,
            HighStakesDraftingAgent highStakesDraftingAgent,
            CitationVerificationAgent citationVerificationAgent,
            TemplateVariableAgent templateVariableAgent,
            AppProperties properties,
            ApiUsageLogService apiUsageLogService) {
        this.issueMatchingAgent = issueMatchingAgent;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.templateFillService = templateFillService;
        this.replyAssemblyService = replyAssemblyService;
        this.draftCheckService = draftCheckService;
        this.partialDraftingAgent = partialDraftingAgent;
        this.newIssueDraftingAgent = newIssueDraftingAgent;
        this.highStakesDraftingAgent = highStakesDraftingAgent;
        this.citationVerificationAgent = citationVerificationAgent;
        this.templateVariableAgent = templateVariableAgent;
        this.properties = properties;
        this.apiUsageLogService = apiUsageLogService;
    }

    /** Without the template variable step (callers wired before it existed). */
    public V7DraftingPipelineService(
            IssueMatchingAgent issueMatchingAgent,
            NamedParameterJdbcTemplate jdbc,
            ObjectMapper objectMapper,
            TemplateFillService templateFillService,
            ReplyAssemblyService replyAssemblyService,
            DraftCheckService draftCheckService,
            PartialDraftingAgent partialDraftingAgent,
            NewIssueDraftingAgent newIssueDraftingAgent,
            HighStakesDraftingAgent highStakesDraftingAgent,
            CitationVerificationAgent citationVerificationAgent,
            AppProperties properties,
            ApiUsageLogService apiUsageLogService) {
        this(issueMatchingAgent, jdbc, objectMapper, templateFillService, replyAssemblyService, draftCheckService,
                partialDraftingAgent, newIssueDraftingAgent, highStakesDraftingAgent, citationVerificationAgent, null,
                properties, apiUsageLogService);
    }

    /** No per-notice call/cost limits (tests). */
    public V7DraftingPipelineService(
            IssueMatchingAgent issueMatchingAgent,
            NamedParameterJdbcTemplate jdbc,
            ObjectMapper objectMapper,
            TemplateFillService templateFillService,
            ReplyAssemblyService replyAssemblyService,
            DraftCheckService draftCheckService,
            PartialDraftingAgent partialDraftingAgent,
            NewIssueDraftingAgent newIssueDraftingAgent,
            HighStakesDraftingAgent highStakesDraftingAgent,
            CitationVerificationAgent citationVerificationAgent) {
        this(issueMatchingAgent, jdbc, objectMapper, templateFillService, replyAssemblyService, draftCheckService,
                partialDraftingAgent, newIssueDraftingAgent, highStakesDraftingAgent, citationVerificationAgent, null, null, null);
    }

    /** No per-notice call/cost limits, with the template variable step (tests). */
    public V7DraftingPipelineService(
            IssueMatchingAgent issueMatchingAgent,
            NamedParameterJdbcTemplate jdbc,
            ObjectMapper objectMapper,
            TemplateFillService templateFillService,
            ReplyAssemblyService replyAssemblyService,
            DraftCheckService draftCheckService,
            PartialDraftingAgent partialDraftingAgent,
            NewIssueDraftingAgent newIssueDraftingAgent,
            HighStakesDraftingAgent highStakesDraftingAgent,
            CitationVerificationAgent citationVerificationAgent,
            TemplateVariableAgent templateVariableAgent) {
        this(issueMatchingAgent, jdbc, objectMapper, templateFillService, replyAssemblyService, draftCheckService,
                partialDraftingAgent, newIssueDraftingAgent, highStakesDraftingAgent, citationVerificationAgent,
                templateVariableAgent, null, null);
    }

    /** Stage 1 + 2 only (no AI writers): partial / unmatched issues keep their [[PENDING_AI]] markers. */
    public V7DraftingPipelineService(
            IssueMatchingAgent issueMatchingAgent,
            NamedParameterJdbcTemplate jdbc,
            ObjectMapper objectMapper,
            TemplateFillService templateFillService,
            ReplyAssemblyService replyAssemblyService,
            DraftCheckService draftCheckService) {
        this(issueMatchingAgent, jdbc, objectMapper, templateFillService, replyAssemblyService, draftCheckService, null, null, null, null);
    }

    /** Stage 3 output of one issue before citation clean-up. */
    private record IssueAiOutput(MatchedIssue issue, String writer, List<AiFragment> fragments, List<RawAiCitation> citations,
                                 List<String> documents, String summaryLine, String strengthNote,
                                 String model, String promptVersion, boolean placeholder, List<AssumedFact> assumedFacts) {
        IssueAiOutput {
            assumedFacts = assumedFacts != null ? List.copyOf(assumedFacts) : List.of();
        }

        IssueAiOutput(MatchedIssue issue, String writer, List<AiFragment> fragments, List<RawAiCitation> citations,
                      List<String> documents, String summaryLine, String strengthNote, String model, String promptVersion,
                      List<AssumedFact> assumedFacts) {
            this(issue, writer, fragments, citations, documents, summaryLine, strengthNote, model, promptVersion, false, assumedFacts);
        }

        /** The issue is left to the partner: a [[PARTNER]] placeholder in sections 04 and 06, no model output. */
        static IssueAiOutput partnerPlaceholder(MatchedIssue issue) {
            return partnerPlaceholder(issue, AI_FAILED_PLACEHOLDER, "none (AI draft failed)");
        }

        /** As {@link #partnerPlaceholder(MatchedIssue)} when the per-notice budget refused the writer call. */
        static IssueAiOutput costCapPlaceholder(MatchedIssue issue) {
            return partnerPlaceholder(issue, AI_SKIPPED_COST_CAP_PLACEHOLDER, "none (AI draft skipped, cost cap)");
        }

        private static IssueAiOutput partnerPlaceholder(MatchedIssue issue, String marker, String writer) {
            String p = "<p>" + marker + "</p>";
            return new IssueAiOutput(issue, writer, List.of(new AiFragment(4, null, p), new AiFragment(6, null, p)),
                    List.of(), List.of(), marker, null, null, null, true, List.of());
        }

        /** A code-found defect with no catalogue card: its [[PARTNER]] note in Section 04 (rendered in 07), no writer call. */
        static IssueAiOutput codeDefectPlaceholder(MatchedIssue issue, String marker) {
            return new IssueAiOutput(issue, "none (defect found by code check, no catalogue card)",
                    List.of(new AiFragment(4, null, "<p>" + marker + "</p>")), List.of(), List.of(), marker, null, null, null, true, List.of());
        }

        /** An unmatched issue without a substantive ground: one [[PARTNER]] line in Section 04, no writer call. */
        static IssueAiOutput noSubstantiveGround(MatchedIssue issue) {
            String p = "<p>" + NO_SUBSTANTIVE_GROUND_PLACEHOLDER + "</p>";
            return new IssueAiOutput(issue, "none (new-issue writer skipped: no substantive ground)",
                    List.of(new AiFragment(4, null, p)), List.of(), List.of(), NO_SUBSTANTIVE_GROUND_PLACEHOLDER,
                    null, null, null, true, List.of());
        }
    }

    /**
     * True when an unmatched issue (status none, no card) carries no substantive ground for the new-issue writer:
     * its facts have neither an amount nor a legal section, or its label / why names an administrative document
     * ({@link #ADMINISTRATIVE_ISSUE_WORDS}: a corrigendum, an intimation of hearing date, an acknowledgement,
     * a reminder, "no ground" / "no demand").
     */
    static boolean lacksSubstantiveGround(MatchedIssue issue) {
        if (!"none".equalsIgnoreCase(issue.status()) || issue.primaryCardId() != null) return false;
        Map<String, Object> facts = issue.facts() != null ? issue.facts() : Map.of();
        boolean noAmount = isBlankFact(facts.get("amount"));
        boolean noSection = isBlankFact(facts.get("legal_section"));
        if (noAmount && noSection) return true;
        StringBuilder text = new StringBuilder();
        if (issue.why() != null) text.append(issue.why()).append(' ');
        for (String key : List.of("label", "ground", "title", "allegation", "issue")) {
            Object v = facts.get(key);
            if (v != null) text.append(v).append(' ');
        }
        String lower = text.toString().toLowerCase(Locale.ROOT);
        return ADMINISTRATIVE_ISSUE_WORDS.stream().anyMatch(lower::contains);
    }

    private static boolean isBlankFact(Object v) {
        if (v == null) return true;
        String s = v.toString().trim();
        return s.isEmpty() || "null".equalsIgnoreCase(s);
    }

    public DraftingPipelineResult runPipeline(DraftingInput input) {
        return runPipeline(input, null, null);
    }

    public DraftingPipelineResult runPipeline(DraftingInput input, UUID tenantIdArg, UUID noticeIdArg) {
        return runPipeline(input, tenantIdArg, noticeIdArg, null, false);
    }

    /**
     * As {@link #runPipeline(DraftingInput, UUID, UUID)} with the caller's {@code budget} (the production draft run
     * passes a strict per-draft budget, {@link com.noticedesk.api.service.llm.DraftRunGuard#budget}; null = the
     * per-notice budget from configuration). With {@code failOnNoIssues} a matching result with no issue stops the
     * run ({@link MatchingFailedException}) instead of assembling a reply with nothing to answer.
     */
    public DraftingPipelineResult runPipeline(DraftingInput input, UUID tenantIdArg, UUID noticeIdArg,
                                              NoticeCallBudget callerBudget, boolean failOnNoIssues) {
        log.info("V7DraftingPipelineService starting Stage 1 issue matching execution");

        UUID tenantId = tenantIdArg != null ? tenantIdArg : UUID.randomUUID();
        UUID noticeId = noticeIdArg;
        if (noticeId == null && input != null && input.notice() != null && input.notice().get("notice_id") != null) {
            try {
                noticeId = UUID.fromString(input.notice().get("notice_id").toString());
            } catch (IllegalArgumentException ignored) {
                // bench / test notices use non-UUID ids
            }
        }
        if (noticeId == null) noticeId = UUID.randomUUID();

        String fullOcrText = input != null && input.noticeOcrExcerpt() != null ? input.noticeOcrExcerpt() : "";
        Set<String> stageFlags = new LinkedHashSet<>();
        List<String> headerNotes = new ArrayList<>();
        Map<String, Map<String, Object>> headerFlagDetails = new LinkedHashMap<>();

        // ---- Stage 0: the header facts read by code from the whole notice text (the one reading the website's draft run
        // and the laptop runner share), the stored upload parse only as a fallback; the text wins on section and stage
        NoticeHeaderReader.Resolved header = NoticeHeaderReader.resolve(fullOcrText, storedHeader(input));
        input = withTextHeader(input, header);
        recordHeader(header, noticeId, headerNotes, stageFlags, headerFlagDetails);

        String noticeSectionRaw = header.section().value();
        Object triageType = header.documentType();
        // stage from the notice's own provision (Section 171 / 74 / 74A / 73) before the triage label
        String noticeType = header.stage();
        if (triageType != null && !noticeType.equalsIgnoreCase(triageType.toString())) {
            log.info("Stage {} chosen from notice section '{}' (triage document_type was {})", noticeType, noticeSectionRaw, triageType);
        }

        NoticeCallBudget budget = callerBudget != null ? callerBudget : NoticeCallBudget.fromProperties(properties, apiUsageLogService);
        // the matching agent checks each attempt against the budget and records what it spends
        MatchingResult matchingResult = issueMatchingAgent.matchNoticeWithOcrText(fullOcrText, noticeType, tenantId, noticeId, budget);
        String matchingFailure = matchingFailure(matchingResult);
        if (matchingFailure != null) {
            // no scaffold draft from a fallback issue: the notice fails here, before any writer call
            log.error("v7 pipeline stopped for notice {}: {}", noticeId, matchingFailure);
            throw new MatchingFailedException(matchingFailure,
                    matchingResult != null && matchingResult.flags() != null && matchingResult.flags().contains(IssueMatchingAgent.FLAG_COST_CAP));
        }
        List<String> notes = new ArrayList<>(headerNotes);
        Map<String, Map<String, Object>> stageFlagDetails = new LinkedHashMap<>(headerFlagDetails);
        // the notice block: the facts the notice text states replace the matcher's (a model reading of the same text)
        matchingResult = withTextHeader(matchingResult, header);

        // the shortlist the matcher saw: flag and partner note (an unmatched ground goes to the writer path as it is)
        recordShortlist(matchingResult, notes, stageFlags, stageFlagDetails);
        recordCardsNotShown(matchingResult, notes);
        // Guardrail 4: the shortlist as shown, what the title pass and matching call cost, the rank of each chosen card;
        // building it never fails the draft (a warning instead)
        List<DraftCheckResult> matchingLogWarnings = new ArrayList<>();
        Map<String, Object> matchingLog = buildMatchingLogSafely(matchingResult, noticeId, notes, matchingLogWarnings);

        // ---- Stage 1a-: header facts by code (taxpayer GSTIN, state, financial year, authority kind)
        HeaderFacts headerFacts = applyHeaderFacts(matchingResult, input, fullOcrText, noticeId, notes, stageFlags, stageFlagDetails);
        matchingResult = headerFacts.matching();
        input = headerFacts.input();

        List<MatchedIssue> issues = matchingResult != null && matchingResult.issues() != null ? matchingResult.issues() : List.of();
        log.info("Stage 1 Issue Matching complete: matched {} issues {} (catalogue_hash={})", issues.size(),
                issues.stream().map(i -> i.status() + i.cardIds()).toList(), matchingResult.catalogueHash());

        // ---- Stage 1a0: procedural defects tested by code (limitation, premature s.74, DIN, signature, DRC-01A reply
        // time), merged into the matched issues; the matcher's defect_checks stay as a second opinion
        MatchingResult withCodeDefects = applyCodeDefects(matchingResult, triageType != null ? triageType.toString() : null,
                noticeType, fullOcrText, noticeId, notes);
        if (withCodeDefects != matchingResult) {
            matchingResult = withCodeDefects;
            issues = matchingResult.issues();
        }
        if (failOnNoIssues && issues.isEmpty()) {
            log.error("v7 pipeline stopped for notice {}: issue matching and the code defect checks found no issue", noticeId);
            throw new MatchingFailedException(NO_ISSUES_FOUND);
        }

        // ---- Stage 1a: response-stage correction of the primary cards by code, before any template is selected
        List<MatchedIssue> stageCorrected = applyStageCorrection(issues, triageType != null ? triageType.toString() : null,
                fullOcrText, noticeId, notes, stageFlags, stageFlagDetails);
        if (stageCorrected != issues) {
            issues = stageCorrected;
            matchingResult = matchingResult.withIssues(issues);
        }

        // ---- Stage 1a+ (phase A4): an unsure issue (two or three shown cards fit, the deciding fact is not in the notice)
        // is never written; its candidates pass the same ready-draft validity test, and fewer than two usable candidates
        // reduce it (one: partial on that card, written by the partial writer; none: none)
        List<MatchedIssue> unsureGated = applyUnsureGate(issues, noticeSectionRaw, noticeType,
                StageResolver.resolve(triageType != null ? triageType.toString() : null, fullOcrText), fullOcrText, noticeId, notes);
        if (unsureGated != issues) {
            issues = unsureGated;
            matchingResult = matchingResult.withIssues(issues);
        }

        // ---- Stage 1a+: ready-draft validity (period / section / stage) by code, before any template is read; a ready
        // draft outside its validity is not used: the issue becomes 'none' and takes the no-ready-draft path
        ValidityGate validity = applyValidityGate(issues, noticeSectionRaw, noticeType,
                StageResolver.resolve(triageType != null ? triageType.toString() : null, fullOcrText), fullOcrText, noticeId, notes);
        if (validity.issues() != issues) {
            issues = validity.issues();
            matchingResult = matchingResult.withIssues(issues);
        }

        // ---- Stage 1a++: the notice's own objections counted by code, each to be covered by an issue the matcher returned;
        // an objection none covers gets a marked gap and a blocking finding, never a writer call
        ObjectionsOutcome objections = countObjections(issues, fullOcrText, noticeId, notes);

        // ---- Stage 1b: card-specific template variables the matcher does not extract (one call per notice)
        List<MatchedIssue> withVariables = extractTemplateVariables(issues, matchingResult, input, fullOcrText, noticeId, budget,
                notes, stageFlags);
        if (withVariables != issues) {
            issues = withVariables;
            matchingResult = matchingResult.withIssues(issues);
        }
        // issue_matches rows are stored with the draft (V7DraftRunner), restored and with the writer of each issue

        // the unsure issues: one partner note line and one entry for the blocking check each (no fill, no writer, no cost)
        List<Map<String, Object>> unsureEntries = unsureEntries(issues, notes);

        // ---- Stage 2: code template fill (never for an unsure issue: no card has been chosen)
        List<FilledTemplateResult> filledTemplates = new ArrayList<>();
        for (MatchedIssue issue : issues) {
            filledTemplates.add(issue.isUnsure() ? notFilled(issue)
                    : templateFillService.fillTemplateForIssue(issue, matchingResult.notice(), input));
        }

        // ---- Stage 3: AI writers
        Double totalDemand = matchingResult != null && matchingResult.notice() != null ? matchingResult.notice().totalDemandAmount() : null;
        boolean highStakes = highStakesDraftingAgent != null
                && highStakesDraftingAgent.isHighStakesActive(noticeSectionRaw, noticeType, totalDemand);

        if (highStakes) {
            notes.add("High-stakes mode active (Section 74/74A, appeal stage or demand threshold): sections 01/03 narrative and AI parts of 04/05/06 written by the high-stakes model.");
        }

        List<IssueAiOutput> aiOutputs = new ArrayList<>();
        Map<Integer, String> writers = new LinkedHashMap<>();
        for (int i = 0; i < issues.size(); i++) {
            MatchedIssue issue = issues.get(i);
            FilledTemplateResult ft = filledTemplates.get(i);
            writers.put(issue.issueNo(), writerOf(issue, ft));
            if (issue.isUnsure()) {
                // awaiting a CA's choice between the candidates: a marked gap, no writer call
                writers.put(issue.issueNo(), IssueMatchRecord.WRITER_PARTNER);
                continue;
            }
            // a full match filled from a template (any version chosen by period overlap) never reaches a writer
            if (!ReplyAssemblyService.needsAiWriter(issue, ft)) continue;
            Object codeDefectNote = issue.facts() != null ? issue.facts().get(CodeDefectMerger.FACT_PARTNER_NOTE) : null;
            if (codeDefectNote != null && issue.primaryCardId() == null) {
                // a defect found by code with no catalogue card for its regime: the partner drafts it, no writer call
                notes.add("Issue #" + issue.issueNo() + ": defect found by code check has no catalogue card for this regime;"
                        + " AI writer not called, partner to draft.");
                aiOutputs.add(IssueAiOutput.codeDefectPlaceholder(issue, codeDefectNote.toString()));
                writers.put(issue.issueNo(), IssueMatchRecord.WRITER_PARTNER);
                continue;
            }
            if (newIssueDraftingAgent != null && lacksSubstantiveGround(issue)) {
                // a corrigendum / hearing intimation / acknowledgement / reminder, or no amount and no provision:
                // nothing for the new-issue writer to argue; the partner reviews the document
                log.info("Issue #{}: new-issue writer skipped (no catalogue card and no substantive ground)", issue.issueNo());
                notes.add("Issue #" + issue.issueNo() + ": new-issue writer not called (no catalogue card and no substantive demand"
                        + " or provision in the ground); the partner reviews the document.");
                stageFlags.add(FLAG_NEW_ISSUE_WRITER_SKIPPED);
                aiOutputs.add(IssueAiOutput.noSubstantiveGround(issue));
                writers.put(issue.issueNo(), IssueMatchRecord.WRITER_PARTNER);
                continue;
            }
            IssueAiOutput out = runIssueWriter(issue, ft, matchingResult, fullOcrText, noticeType, noticeId, highStakes, notes,
                    budget, stageFlags, input != null ? input.partnerInstructions() : null);
            if (out != null) aiOutputs.add(out);
        }

        HighStakesResult hsResult = null;
        if (highStakes) {
            String refusal = budget.refusalReason(NoticeCallBudget.HIGH_STAKES);
            if (refusal != null) {
                notes.add("High-stakes sections 01/03 not written (" + refusal + "); they contain the code-built facts only.");
            } else {
                int refusalsBefore = budget.budgetRefusals();
                hsResult = highStakesDraftingAgent.generateHighStakesDraft(matchingResult, input, noticeType, noticeId, budget);
                if (hsResult == null && budget.budgetRefusals() > refusalsBefore) {
                    notes.add("High-stakes sections 01/03 not written (" + budget.lastRefusal() + "); they contain the code-built facts only.");
                } else if (hsResult == null) {
                    notes.add("High-stakes writer returned no usable output; sections 01/03 contain the code-built facts only.");
                }
            }
        }

        // ---- Stage 3: citation check. Every reference is classified first (ReferenceClassifier, no model call). Only
        //      CASE LAW written by the AI writers is searched on IndianKanoon (each case once, at most
        //      matching.citations.max-per-issue cases per issue; the rest NOT_CHECKED, never sent). Advance rulings and
        //      official references (statutes, notifications, circulars ...) are never searched. Template citations are
        //      never searched during a draft: their stored library result is used (LibraryCitationService).
        List<RawAiCitation> rawCitations = new ArrayList<>();
        aiOutputs.forEach(o -> rawCitations.addAll(o.citations()));
        if (hsResult != null && hsResult.citations() != null) rawCitations.addAll(hsResult.citations());
        List<DraftCitationReport.AiReference> aiNonCase = new ArrayList<>();
        for (IssueAiOutput o : aiOutputs) {
            for (RawAiCitation c : o.citations()) addNonCase(aiNonCase, c, "AI-written, issue #" + o.issue().issueNo());
        }
        if (hsResult != null && hsResult.citations() != null) {
            for (RawAiCitation c : hsResult.citations()) addNonCase(aiNonCase, c, "AI-written, high-stakes sections");
        }
        CitationSplit split = applyCitationLimit(aiOutputs, hsResult != null ? hsResult.citations() : null, citationsMaxPerIssue(), notes);
        if (!split.beyondLimit().isEmpty()) stageFlags.add(FLAG_CITATION_LIMIT);
        List<RawAiCitation> allCitations = CitationVerificationAgent.dedupeCitations(split.toCheck());
        if (allCitations.size() < rawCitations.size()) {
            log.info("AI citations: {} listed, {} case(s) sent to the check after classification, duplicates and the per-issue limit"
                    + " ({} held back, {} not case law)", rawCitations.size(), allCitations.size(), split.beyondLimit().size(), aiNonCase.size());
        }

        // template citations: the library's stored result, no search
        List<LibraryCitation> templateRecords = new ArrayList<>();
        for (FilledTemplateResult ft : filledTemplates) {
            for (TemplateCitationExtractor.TemplateCitation tc : TemplateCitationExtractor.fromFilled(ft)) {
                templateRecords.add(libraryCitationService != null ? libraryCitationService.lookup(tc)
                        : LibraryCitation.fresh(tc.templateId(), tc.templateVersion(), Objects.toString(tc.cardId(), ""), tc.reference(),
                        java.time.OffsetDateTime.now()));
            }
        }
        DraftCitationReport citationReport = DraftCitationReport.of(templateRecords, aiNonCase);

        // IndianKanoon calls are priced from configuration and count against the same per-notice cap
        java.math.BigDecimal spentBefore = budget.spentInr();
        CitationVerificationResult citationResult = verifyCitations(allCitations, noticeId, budget);
        java.math.BigDecimal ikCost = budget.spentInr().subtract(spentBefore).max(java.math.BigDecimal.ZERO);
        List<VerifiedCitation> verified = new ArrayList<>(citationResult.citations());
        verified.addAll(split.beyondLimit());
        allCitations = new ArrayList<>(allCitations);
        for (VerifiedCitation held : split.beyondLimit()) {
            allCitations.add(new RawAiCitation(held.caseName(), held.court(), held.year(), held.quotedText(), held.rawText()));
        }

        Set<String> notFoundIds = new HashSet<>();
        for (VerifiedCitation vc : verified) {
            if (CitationVerificationAgent.NOT_FOUND.equals(vc.status())) notFoundIds.add(CitationVerificationAgent.citationIdentity(vc.caseName()));
        }
        Set<String> removedNames = new LinkedHashSet<>();   // every spelling the writers used for a NOT_FOUND case
        for (RawAiCitation rc : rawCitations) {
            if (notFoundIds.contains(CitationVerificationAgent.citationIdentity(rc.caseName()))
                    && ReferenceClassifier.classify(rc.caseName()).caseLaw()) {
                removedNames.add(rc.caseName());
            }
        }
        for (VerifiedCitation vc : verified) {
            notes.add("Citation " + HtmlSanitizer.sanitize(vc.caseName()) + " (" + Objects.toString(vc.court(), "court not given")
                    + ", " + Objects.toString(vc.year(), "year not given") + "): " + vc.status()
                    + (vc.details() != null ? " - " + HtmlSanitizer.sanitize(vc.details()) : "")
                    + (CitationVerificationAgent.NOT_FOUND.equals(vc.status()) ? " - citation removed from the text, argument kept" : ""));
        }
        for (LibraryCitation lc : citationReport.templateRecords()) {
            if (lc.referenceClass() != ReferenceClass.CASE_LAW && lc.referenceClass() != ReferenceClass.ADVANCE_RULING) continue;
            notes.add("Template citation " + HtmlSanitizer.sanitize(ReferenceClassifier.withoutVerifyMarker(lc.citationText()).trim())
                    + " (" + lc.referenceClass().label() + ", library card " + HtmlSanitizer.sanitize(lc.cardId()) + ", template "
                    + HtmlSanitizer.sanitize(lc.templateId()) + " v" + lc.templateVersion() + "): library status " + lc.status()
                    + (lc.checkDetail() != null ? " - " + HtmlSanitizer.sanitize(lc.checkDetail()) : "") + "; not searched for this draft");
        }
        for (String line : citationReport.partnerNoteLines(citationResult.citations(), intOf(citationResult.summary().get("ik_calls")), ikCost)) {
            notes.add(HtmlSanitizer.sanitize(line));
        }
        if (citationResult.flags().contains("MISSING_INDIANKANOON_API_TOKEN")) {
            notes.add("INDIANKANOON_API_TOKEN is not set: AI citations were NOT checked.");
        }
        if (citationResult.flags().contains(CitationVerificationAgent.FLAG_IK_COST_CAP)) {
            notes.add("Per-notice cost cap reached before every citation was checked: remaining citations are NOT_CHECKED.");
        }
        Map<String, Object> citationSummary = new LinkedHashMap<>(citationResult.summary());
        citationSummary.putIfAbsent("ik_calls", 0);
        citationSummary.put("ik_cost_inr", ikCost.setScale(2, java.math.RoundingMode.HALF_UP));
        citationSummary.put("by_class", citationReport.countsByClass(allCitations.size()));
        citationSummary.put("template_by_library_status", citationReport.templateStatusCounts());

        // facts the writers assumed ([[CONFIRM: ...]] in the text): one partner note line per fact
        Map<Integer, List<AssumedFact>> assumedFacts = new LinkedHashMap<>();
        for (IssueAiOutput o : aiOutputs) {
            if (o.assumedFacts().isEmpty()) continue;
            assumedFacts.put(o.issue().issueNo(), o.assumedFacts());
            for (AssumedFact f : o.assumedFacts()) {
                notes.add("Issue #" + o.issue().issueNo() + " fact to confirm with the client: " + HtmlSanitizer.sanitize(f.fact())
                        + (f.sentence() != null && !f.sentence().isBlank() ? " (supports: " + HtmlSanitizer.sanitize(f.sentence()) + ")" : ""));
            }
        }

        Map<Integer, AiIssueContent> aiContent = new LinkedHashMap<>();
        List<AiIssueSectionRecord> aiRecords = new ArrayList<>();
        for (IssueAiOutput o : aiOutputs) {
            List<AiFragment> cleaned = new ArrayList<>();
            int prayerParas = 0;
            for (AiFragment f : o.fragments()) {
                String html = f.html();
                for (String name : removedNames) html = CitationVerificationAgent.removeCitationText(html, name);
                if (f.section() == 4 || f.section() == 6) {
                    // Section 12 is the only prayer: drop one the writer appended
                    PrayerStripper.Stripped st = PrayerStripper.stripTrailingPrayer(html);
                    prayerParas += st.removed();
                    html = st.html();
                }
                html = HtmlSanitizer.sanitize(html);
                if (!html.isBlank()) cleaned.add(new AiFragment(f.section(), f.afterBlock(), html));
            }
            if (prayerParas > 0) {
                stageFlags.add("info:ai_prayer_stripped");
                notes.add("Issue #" + o.issue().issueNo() + ": " + prayerParas
                        + " prayer paragraph(s) written by the AI removed; Section 12 is the reply's only prayer.");
            }
            aiContent.put(o.issue().issueNo(), new AiIssueContent(o.issue().issueNo(), o.writer(), cleaned, o.documents(),
                    o.summaryLine() != null ? HtmlSanitizer.sanitize(stripCitations(o.summaryLine(), removedNames)) : null));
            if (o.placeholder()) continue;
            Map<String, Object> outputJson = aiOutputJson(o, cleaned, verified);
            // an issue whose card's ready draft was refused for validity has a card: it is not a new ground to learn
            if (learnedLibrary != null && LearnedLibrary.qualifies(o.issue(), o.writer(), false)
                    && readyDraftRefusal(o.issue().flags()) == null) {
                outputJson = recordLearned(o, outputJson, input, triageType != null ? triageType.toString() : null, noticeType,
                        fullOcrText, noticeId, matchingResult, notes);
            }
            aiRecords.add(new AiIssueSectionRecord(o.issue().issueNo(),
                    o.model() != null ? o.model() : "unknown",
                    o.promptVersion() != null ? o.promptVersion() : "unknown",
                    outputJson, "pending_review"));
            if (o.strengthNote() != null && !o.strengthNote().isBlank()) {
                notes.add("Issue #" + o.issue().issueNo() + " strength note: " + HtmlSanitizer.sanitize(o.strengthNote()));
            }
        }

        HighStakesContent hsContent = null;
        if (hsResult != null) {
            hsContent = new HighStakesContent(
                    HtmlSanitizer.sanitize(stripCitations(hsResult.section01Html(), removedNames)),
                    HtmlSanitizer.sanitize(stripCitations(hsResult.section03Html(), removedNames)));
        }

        // ---- Assembly + code checks
        // the provision the draft names: the matcher's reading before the notice record's; when it differs, the stage
        // template follows it (a Section 50 letter or Section 75 order triaged scn_73 takes no Section 73 template)
        // a section the notice text states in its heading wins over the matcher's reading of the main issue
        String draftSection = header.sectionStrong() ? noticeSectionRaw
                : ReplyAssemblyService.resolveNoticeSection(matchingResult, noticeSectionRaw);
        // phase A3: the stage template (prayer / filing checklist) follows the header's resolved stage (NoticeHeaderReader);
        // a stage with no template keeps the blocking FLAG_STAGE_TEMPLATE_MISSING finding of the assembly
        String draftStage = noticeType;
        if (draftSection != null && !ReplyAssemblyService.sameProvision(draftSection, noticeSectionRaw)) {
            log.info("Draft section {} read by the matcher (notice header '{}'): the stage template stays the header's {}",
                    draftSection, noticeSectionRaw, noticeType);
        }
        AssembledReplyResult assemblyResult = replyAssemblyService.assembleReply(
                matchingResult, filledTemplates, input, draftStage, aiContent, hsContent, notes, objections.gaps());

        List<DraftCheckResult> checkResults = new ArrayList<>(
                draftCheckService.runAllChecks(matchingResult, assemblyResult, draftSection, draftStage, fullOcrText));
        if (!allCitations.isEmpty()) {
            checkResults.addAll(draftCheckService.citationChecks(verified));
        }
        if (!aiOutputs.isEmpty()) {
            checkResults.add(draftCheckService.assumedFactsCheck(assumedFacts, assemblyResult.sections()));
        }
        Set<String> flags = new LinkedHashSet<>(stageFlags);
        Map<String, Map<String, Object>> flagDetails = new LinkedHashMap<>(stageFlagDetails);
        for (FilledTemplateResult ft : filledTemplates) {
            if (ft == null) continue;
            if (ft.flags() != null) flags.addAll(ft.flags());
            // the card id and the two date windows behind a template selection flag (first issue wins)
            ft.flagDetails().forEach((f, d) -> flagDetails.putIfAbsent(f, d));
        }
        if (assemblyResult.flags() != null) flags.addAll(assemblyResult.flags());
        for (DraftCheckResult cr : draftCheckService.flagChecks(flags)) {
            Object flag = cr.details() != null ? cr.details().get("flag") : null;
            Map<String, Object> extra = flag != null ? flagDetails.get(flag.toString()) : null;
            if (extra == null || extra.isEmpty()) {
                checkResults.add(cr);
            } else {
                Map<String, Object> merged = new LinkedHashMap<>(cr.details());
                merged.putAll(extra);
                checkResults.add(new DraftCheckResult(cr.checkName(), cr.severity(), cr.passed(), merged));
            }
        }

        // issue-level flags (stage correction, code defect checks) as "<FLAG>#<issue no>" on the draft's flag list
        checkResults.addAll(IssueFlags.checkResults(issues));

        List<DraftSection> draftSections = new ArrayList<>();
        String checkHtml = renderCheckResults(checkResults, assemblyResult,
                assemblyResult.sections().stream().map(AssembledSection::bodyHtml).toList(), assumedFacts);
        for (AssembledSection s : assemblyResult.sections()) {
            String bodyHtml = s.bodyHtml();
            if (s.num() == 13) {
                bodyHtml = bodyHtml.replace("<!-- CHECK_RESULTS_PLACEHOLDER -->", checkHtml);
            } else if (bodyHtml != null) {
                // "[VERIFY]" is a note to the partner: kept in Section 13 and the findings, never in client-facing text
                bodyHtml = ReferenceClassifier.withoutVerifyMarker(bodyHtml);
            }
            draftSections.add(new DraftSection(s.num(), s.title(), bodyHtml));
        }

        // independent checks added after Section 13 was rendered (the partner sees them as draft findings): the demand
        // lines read from the notice text by code, and the template / official references (stored results, no search)
        // the notice's objections counted by code that no issue covers: one blocking finding each; their demand lines are
        // reported with them, not again by the demand-lines check
        DraftCheckResult objectionCheck = draftCheckService.objectionCoverageCheck(assemblyResult.sections(), objections.uncovered());
        if (!objections.uncovered().isEmpty()) checkResults.add(objectionCheck);
        // phase A4: one blocking finding per unsure issue until a CA has written its reply (or an admin overrides)
        if (!unsureEntries.isEmpty()) checkResults.add(draftCheckService.unsureResolvedCheck(assemblyResult.sections(), unsureEntries));
        checkResults.addAll(objections.warnings());
        checkResults.addAll(matchingLogWarnings);
        checkResults.add(draftCheckService.demandCoverageCheck(assemblyResult.sections(), fullOcrText,
                DraftCheckService.lineKeysOf(objectionCheck)));
        // the ready drafts used whose validity (period / section / stage) is not recorded: one grouped warning
        DraftCheckResult validityRecorded = validityRecordedCheck(validity.notRecorded());
        if (!validityRecorded.passed()) checkResults.add(validityRecorded);
        if (citationReport.hasTemplateCaseLaw()) {
            checkResults.add(citationReport.templateCheck());
        }
        checkResults.add(citationReport.pendingCheck());
        checkResults.add(citationReport.officialCheck());
        List<VerifiedCitation> allVerified = new ArrayList<>(verified);
        Set<String> aiIds = new HashSet<>();
        for (VerifiedCitation vc : verified) aiIds.add(CitationVerificationAgent.citationIdentity(vc.caseName()));
        for (VerifiedCitation vc : citationReport.templateCitationRecords()) {
            if (!aiIds.contains(CitationVerificationAgent.citationIdentity(vc.caseName()))) allVerified.add(vc);
        }

        Set<String> models = new LinkedHashSet<>();
        aiRecords.forEach(r -> models.add(r.model()));
        if (hsResult != null && hsResult.model() != null) models.add(hsResult.model());

        GeneratedDraft generatedDraft = new GeneratedDraft(
                draftSections,
                "v7 assembled draft; see Section 13",
                "Firm Standard Disclaimers Apply",
                aiOutputs.isEmpty() && hsResult == null ? "v7-assembled" : "v7-assembled+stage3",
                models.isEmpty() ? "none" : String.join(",", models),
                "formal",
                matchingResult != null ? matchingResult.outputTokens() : 0,
                draftSections.size()
        );

        log.info("v7 assembly complete: {} sections, {} AI issues, {} AI citations, {} code checks",
                draftSections.size(), aiOutputs.size(), verified.size(), checkResults.size());

        return new DraftingPipelineResult(
                generatedDraft,
                allVerified,
                citationSummary,
                0, 0, aiOutputs.size() + (hsResult != null ? 1 : 0),
                matchingResult != null ? matchingResult.inputTokens() : 0,
                matchingResult != null ? matchingResult.outputTokens() : 0,
                "end_turn",
                assemblyResult.paragraphSourceMap(),
                checkResults,
                aiRecords,
                withUnsure(withObjections(checkContext(draftSection, draftStage, matchingResult, citationReport.contextEntries()), objections),
                        unsureEntries),
                withUncovered(issueMatchRecords(issues, writers), objections),
                matchingLog
        );
    }

    /** Which writer produces the issue's section, as far as known before the writers run. */
    String writerOf(MatchedIssue issue, FilledTemplateResult ft) {
        if (!ReplyAssemblyService.needsAiWriter(issue, ft)) {
            return ft != null && ft.periodMissing() ? IssueMatchRecord.WRITER_PARTNER : IssueMatchRecord.WRITER_TEMPLATE;
        }
        return "partial".equalsIgnoreCase(issue.status()) && partialDraftingAgent != null
                ? IssueMatchRecord.WRITER_AI_PARTIAL : IssueMatchRecord.WRITER_AI_NEW_ISSUE;
    }

    /** The check context with the uncovered objections (re-checked when the text is edited). */
    static Map<String, Object> withObjections(Map<String, Object> ctx, ObjectionsOutcome o) {
        Map<String, Object> out = new LinkedHashMap<>(ctx != null ? ctx : Map.of());
        out.put(CTX_UNCOVERED_OBJECTIONS, o != null ? o.uncovered() : List.of());
        return out;
    }

    /** The check context with the unsure issues (re-checked when the text is edited). */
    static Map<String, Object> withUnsure(Map<String, Object> ctx, List<Map<String, Object>> unsure) {
        Map<String, Object> out = new LinkedHashMap<>(ctx != null ? ctx : Map.of());
        out.put(UnsureIssues.CTX_UNSURE_ISSUES, unsure != null ? unsure : List.of());
        return out;
    }

    /** An empty fill result for an issue no template is filled for (an unsure issue: no card has been chosen). */
    static FilledTemplateResult notFilled(MatchedIssue issue) {
        return new FilledTemplateResult("NONE", 0, null, null, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), false);
    }

    /** The titles of the cards by id (empty without catalogue access). */
    Map<String, String> cardTitlesById() {
        Map<String, String> out = new HashMap<>();
        if (catalogueService == null) return out;
        try {
            catalogueService.cardsById().forEach((id, c) -> {
                if (c != null && c.title() != null) out.put(id, c.title());
            });
        } catch (RuntimeException e) {
            log.debug("card titles not read: {}", e.getMessage());
        }
        return out;
    }

    /**
     * Phase A4: one partner note line and one entry for {@link DraftCheckService#unsureResolvedCheck} per unsure issue (the
     * candidates by id and title with their reasons, the deciding facts, the marker of the gap).
     */
    List<Map<String, Object>> unsureEntries(List<MatchedIssue> issues, List<String> notes) {
        List<Map<String, Object>> out = new ArrayList<>();
        Map<String, String> titles = null;
        for (MatchedIssue i : issues != null ? issues : List.<MatchedIssue>of()) {
            if (!i.isUnsure()) continue;
            if (titles == null) titles = cardTitlesById();
            out.add(UnsureIssues.entry(i, titles));
            List<String> named = new ArrayList<>();
            for (IssueMatchingAgent.UnsureCandidate c : i.candidates()) named.add(UnsureIssues.candidateText(c, titles, false));
            notes.add(HtmlSanitizer.sanitize("Issue #" + i.issueNo() + ": UNSURE between " + UnsureIssues.joinIds(named)
                    + ": the notice does not state the fact that decides between them, so no reply was drafted and no AI cost was"
                    + " spent. To decide: " + UnsureIssues.decidingText(i) + ". A CA chooses the entry (POST /v1/drafts/{id}/issues/"
                    + i.issueNo() + "/choose) or writes the reply at the marked gap in Section 04."));
        }
        return out;
    }

    /** Result of {@link #readyDraftNotValid}: null when the card's ready draft (if any) may be used for the period. */
    private String readyDraftNotValid(String cardId, Object period, Map<String, IssueCard> cards, ReadyDraftValidity.NoticeContext notice) {
        if (cardId == null || period == null || period.toString().isBlank()) return null;
        List<ReplyTemplate> versions = templateFillService.templateVersions(cardId);
        if (versions.isEmpty()) return null;   // no ready draft at all: nothing to refuse
        ReadyDraftValidity.Verdict v = ReadyDraftValidity.check(cards.get(cardId), versions, period.toString(), notice);
        return v.valid() ? null : v.reason();
    }

    /**
     * Phase A4. Every candidate of an unsure issue passes the ready-draft validity test of {@link #applyValidityGate}: a
     * candidate whose ready draft is not valid for the notice stays listed, marked with the reason. When fewer than two
     * usable candidates are left: one makes the issue {@code partial} on that card (flag {@code reduced_from_unsure}, then
     * written by the partial writer as any partial match); none makes it {@code none} (flag {@code reduced_from_unsure},
     * and {@code ready_draft_not_valid} naming the first candidate, so the row keeps it as the proposed entry). Returns the
     * same list instance when nothing changed.
     */
    List<MatchedIssue> applyUnsureGate(List<MatchedIssue> issues, String noticeSection, String headerStage, ResponseStage responseStage,
                                       String text, UUID noticeId, List<String> notes) {
        if (issues == null || issues.stream().noneMatch(MatchedIssue::isUnsure)) return issues;
        Map<String, IssueCard> cards = catalogueService != null ? catalogueService.cardsById() : Map.of();
        ReadyDraftValidity.NoticeContext notice = ReadyDraftValidity.NoticeContext.of(noticeSection, headerStage, responseStage, text);
        List<MatchedIssue> out = new ArrayList<>(issues.size());
        boolean changed = false;
        for (MatchedIssue issue : issues) {
            if (!issue.isUnsure()) {
                out.add(issue);
                continue;
            }
            Object period = issue.facts() != null ? issue.facts().get("period") : null;
            List<IssueMatchingAgent.UnsureCandidate> marked = new ArrayList<>();
            List<String> refusals = new ArrayList<>();
            for (IssueMatchingAgent.UnsureCandidate c : issue.candidates()) {
                String why = readyDraftNotValid(c.cardId(), period, cards, notice);
                if (why != null) {
                    marked.add(c.withReadyDraftNotValid(why));
                    refusals.add(c.cardId() + " (" + why + ")");
                    log.info("Notice {} issue #{}: unsure candidate {} has a ready draft not valid for the notice ({})", noticeId,
                            issue.issueNo(), c.cardId(), why);
                } else {
                    marked.add(c);
                }
            }
            List<IssueMatchingAgent.UnsureCandidate> usable = marked.stream().filter(IssueMatchingAgent.UnsureCandidate::usable).toList();
            if (usable.size() >= 2) {
                out.add(refusals.isEmpty() ? issue : issue.withCandidates(marked));
                changed |= !refusals.isEmpty();
                continue;
            }
            changed = true;
            String because = "ready draft not valid for " + String.join(", ", refusals);
            List<String> flags = new ArrayList<>(issue.flags() != null ? issue.flags() : List.of());
            if (usable.size() == 1) {
                String card = usable.get(0).cardId();
                flags.add(IssueMatchingAgent.FLAG_REDUCED_FROM_UNSURE + ": " + because + "; partial on " + card);
                out.add(new MatchedIssue(issue.issueNo(), IssueMatchingAgent.STATUS_PARTIAL, issue.kind(), List.of(card), List.of(),
                        issue.why(), issue.notThisIfChecked(), issue.facts(), issue.noticeParas(), List.copyOf(flags),
                        issue.clientFactsToConfirm(), issue.parentIssueNo()));
                notes.add(HtmlSanitizer.sanitize("Issue #" + issue.issueNo() + ": the system was unsure between "
                        + UnsureIssues.joinIds(issue.candidateIds()) + "; " + because + ", so it is treated as a partial match on "
                        + card + " and written by the partial writer."));
            } else {
                String first = marked.get(0).cardId();
                flags.add(IssueMatchingAgent.FLAG_REDUCED_FROM_UNSURE + ": " + because + "; no usable candidate");
                flags.add(FLAG_READY_DRAFT_NOT_VALID + ": " + first + ": " + marked.get(0).readyDraftNotValid());
                out.add(new MatchedIssue(issue.issueNo(), IssueMatchingAgent.STATUS_NONE, issue.kind(), List.of(), List.of(),
                        issue.why(), issue.notThisIfChecked(), issue.facts(), issue.noticeParas(), List.copyOf(flags),
                        issue.clientFactsToConfirm(), issue.parentIssueNo()));
                notes.add(HtmlSanitizer.sanitize("Issue #" + issue.issueNo() + ": the system was unsure between "
                        + UnsureIssues.joinIds(issue.candidateIds()) + "; " + because + ", so no candidate can be used: the issue is"
                        + " treated as having no ready draft and written by the new-issue path."));
            }
        }
        return changed ? out : issues;
    }

    /** The issue records followed by one {@value #STATUS_UNCOVERED} record per objection no issue covers. */
    static List<IssueMatchRecord> withUncovered(List<IssueMatchRecord> records, ObjectionsOutcome o) {
        if (o == null || o.records().isEmpty()) return records;
        List<IssueMatchRecord> out = new ArrayList<>(records);
        out.addAll(o.records());
        return out;
    }

    /** One issue_matches record per issue (anonymised; the draft run restores them before storing). */
    static List<IssueMatchRecord> issueMatchRecords(List<MatchedIssue> issues, Map<Integer, String> writers) {
        List<IssueMatchRecord> out = new ArrayList<>();
        for (MatchedIssue i : issues != null ? issues : List.<MatchedIssue>of()) {
            out.add(IssueMatchRecord.of(i, writers.get(i.issueNo())));
        }
        return out;
    }

    /** Check context keys (see {@link DraftingPipelineResult#checkContext}). */
    public static final String CTX_NOTICE_SECTION = "notice_section";
    public static final String CTX_STAGE = "stage";
    public static final String CTX_NOTICE = "notice";
    public static final String CTX_ISSUES = "issues";
    public static final String CTX_PARA_MAP = "para_map";
    public static final String CTX_TEMPLATE_CITATIONS = "template_citations";

    /**
     * What the deterministic checks need to run again on the edited draft without the pipeline: the provision and stage
     * template the checks used, the notice block and the matched issues (as JSON-shaped maps), and the template citation
     * names. Stored with the draft (drafts.check_context).
     */
    @SuppressWarnings("unchecked")
    Map<String, Object> checkContext(String draftSection, String draftStage, MatchingResult mr, List<Map<String, Object>> templateCitations) {
        ObjectMapper om = objectMapper != null ? objectMapper : new ObjectMapper();
        Map<String, Object> ctx = new LinkedHashMap<>();
        try {
            ctx.put(CTX_NOTICE_SECTION, draftSection);
            ctx.put(CTX_STAGE, draftStage);
            if (mr != null) {
                ctx.put(CTX_NOTICE, mr.notice() != null ? om.convertValue(mr.notice(), Map.class) : null);
                ctx.put(CTX_ISSUES, mr.issues() != null ? om.convertValue(mr.issues(), List.class) : List.of());
                ctx.put(CTX_PARA_MAP, mr.paraMap() != null ? om.convertValue(mr.paraMap(), Map.class) : Map.of());
            }
            // one map per template citation: text, class, stored library status, card, template, version (re-check reads it)
            ctx.put(CTX_TEMPLATE_CITATIONS, templateCitations != null ? templateCitations : List.of());
        } catch (IllegalArgumentException e) {
            log.warn("check context could not be built: {}", e.getMessage());
        }
        return ctx;
    }

    /**
     * Stage 1b. For every issue whose card has a template, the template's declared variables that the pipeline
     * cannot fill (not a client.* / notice.* value it already has, not one of the matcher's own facts) are asked of
     * the {@link TemplateVariableAgent} in ONE call for the notice; the values come back merged into the issue facts
     * under the key {@link TemplateFillService#factKeyForVariable} so the fill resolves the placeholders. No call is
     * made (flag {@link #FLAG_VARIABLE_AGENT_SKIPPED}) when no issue has a template or no variable is unknown; a
     * refused or failed call leaves every placeholder a [[MISSING: ...]] marker. Returns the same list instance when
     * nothing changed.
     */
    List<MatchedIssue> extractTemplateVariables(List<MatchedIssue> issues, MatchingResult mr, DraftingInput input, String fullOcrText,
                                                UUID noticeId, NoticeCallBudget budget, List<String> notes, Set<String> flags) {
        if (templateVariableAgent == null || issues == null || issues.isEmpty()) return issues;

        List<IssueVariableRequest> requests = new ArrayList<>();
        for (MatchedIssue issue : issues) {
            String cardId = issue.primaryCardId();
            if (cardId == null) continue;
            Object period = issue.facts() != null ? issue.facts().get("period") : null;
            // without a period the fill stops at [[MISSING: period]] before any template (rule 5): nothing to ask for
            if (period == null || period.toString().isBlank()) continue;
            ReplyTemplate template = templateFillService.selectTemplateForCardAndPeriod(cardId, period.toString());
            if (template == null) continue;
            Map<String, Object> context = templateFillService.buildContextMap(issue, mr != null ? mr.notice() : null, input);
            List<String> unknown = TemplateFillService.unknownVariables(template, context);
            if (unknown.isEmpty()) continue;
            List<VariableSpec> specs = new ArrayList<>();
            for (String name : unknown) specs.add(new VariableSpec(name, TemplateVariableAgent.hintFor(name)));
            requests.add(new IssueVariableRequest(issue.issueNo(), cardId, null, specs));
        }
        if (requests.isEmpty()) {
            log.info("Template variable step skipped for notice {}: no template with an unknown variable", noticeId);
            flags.add(FLAG_VARIABLE_AGENT_SKIPPED);
            return issues;
        }

        String refusal = budget != null ? budget.refusalReason(TemplateVariableAgent.AGENT_KEY) : null;
        if (refusal != null) {
            notes.add("Template variables not extracted (" + refusal + "); card-specific placeholders stay [[MISSING]].");
            flags.add(FLAG_VARIABLE_AGENT_NOT_CALLED);
            return issues;
        }
        int refusalsBefore = budget != null ? budget.budgetRefusals() : 0;
        TemplateVariablesResult result = templateVariableAgent.extractVariables(fullOcrText, requests, noticeId, budget);
        if (result == null) {
            if (budget != null && budget.budgetRefusals() > refusalsBefore) {
                notes.add("Template variables not extracted (" + budget.lastRefusal() + "); card-specific placeholders stay [[MISSING]].");
                flags.add(FLAG_VARIABLE_AGENT_NOT_CALLED);
            } else {
                notes.add("Template variable step returned no usable output; card-specific placeholders stay [[MISSING]].");
                flags.add(FLAG_VARIABLE_AGENT_FAILED);
            }
            return issues;
        }

        Map<Integer, IssueVariableRequest> requestByIssue = new HashMap<>();
        for (IssueVariableRequest r : requests) requestByIssue.put(r.issueNo(), r);
        List<MatchedIssue> merged = new ArrayList<>(issues.size());
        boolean changed = false;
        for (MatchedIssue issue : issues) {
            IssueVariableRequest request = requestByIssue.get(issue.issueNo());
            Map<String, String> values = result.valuesFor(issue.issueNo());
            if (request == null || values.isEmpty()) {
                merged.add(issue);
                continue;
            }
            // only the variables asked for this issue, in the order asked (a name the model added is ignored)
            Map<String, Object> facts = new LinkedHashMap<>(issue.facts() != null ? issue.facts() : Map.of());
            List<String> filled = new ArrayList<>();
            for (String name : request.variableNames()) {
                String value = values.get(name);
                if (value == null || value.isBlank()) continue;
                if (isOtherPartyGstinForClient(name, value, input)) {
                    // a supplier / recipient GSTIN never fills a client field
                    notes.add("Issue #" + issue.issueNo() + ": template variable " + name + " not filled: the value is not the"
                            + " taxpayer's GSTIN.");
                    continue;
                }
                if (!TemplateVariableKinds.fits(name, value)) {
                    // e.g. "17800" for issue.late_fee_status: treated as not found ([[MISSING]], an item to fill)
                    notes.add("Issue #" + issue.issueNo() + ": " + TemplateVariableKinds.rejectionNote(name)
                            + " (the document value is not of that kind; left as [[MISSING]]).");
                    flags.add(FLAG_VARIABLE_REJECTED);
                    continue;
                }
                facts.put(TemplateFillService.factKeyForVariable(name), value);
                filled.add(name + "=" + HtmlSanitizer.sanitize(value));
            }
            if (filled.isEmpty()) {
                merged.add(issue);
                continue;
            }
            notes.add("Issue #" + issue.issueNo() + ": template variables read from the document: " + String.join(", ", filled) + ".");
            merged.add(issue.withFacts(Collections.unmodifiableMap(facts)));
            changed = true;
        }
        if (!result.notFound().isEmpty()) {
            notes.add("Template variables the document does not state (left as [[MISSING]]): "
                    + HtmlSanitizer.sanitize(String.join(", ", result.notFound())) + ".");
        }
        log.info("Template variable step for notice {}: {} issue(s) asked, {} value(s) returned, {} not found",
                noticeId, requests.size(), result.valueCount(), result.notFound().size());
        return changed ? merged : issues;
    }

    /** Names of a template variable that holds the taxpayer's own GSTIN ("client.gstin", "taxpayer_gstin", "gstin"). */
    private static final Pattern CLIENT_GSTIN_VARIABLE = Pattern.compile("(?i)^(?:(?:client|taxpayer|noticee|registration)[._].*)?gstin$");

    /** True when a client GSTIN variable got a GSTIN that is not the taxpayer's (the input's registration identifier). */
    static boolean isOtherPartyGstinForClient(String variable, String value, DraftingInput input) {
        if (variable == null || !CLIENT_GSTIN_VARIABLE.matcher(variable.trim()).matches()) return false;
        String v = NoticeHeaderFacts.normalise(value);
        if (v == null) return false;
        String own = input != null ? NoticeHeaderFacts.normalise(input.registrationIdentifier()) : null;
        return !v.equals(own);
    }

    /**
     * The shortlist the matcher saw: flag {@link #FLAG_SHORTLIST} with its details and one partner note line; a title
     * pass that could not be used adds {@link #FLAG_SHORTLIST_AI_SKIPPED}, one whose ids were found in unreadable JSON
     * {@link #FLAG_SHORTLIST_AI_PARSE_FALLBACK}. No second matching call is made: an issue with status none goes to
     * the writer path.
     */
    void recordShortlist(MatchingResult mr, List<String> notes, Set<String> flags, Map<String, Map<String, Object>> flagDetails) {
        CardShortlister.Shortlist first = mr != null ? mr.shortlist() : null;
        if (first == null) return;
        flags.add(FLAG_SHORTLIST);
        flagDetails.put(FLAG_SHORTLIST, first.details());
        notes.add("Catalogue shortlist: " + first.size() + " of " + first.catalogueSize() + " cards shown to the matcher ("
                + first.describe().substring(first.describe().indexOf('(') + 1));
        if (first.aiSkipped()) {
            flags.add(FLAG_SHORTLIST_AI_SKIPPED);
            notes.add("The shortlist's AI title pass gave no usable answer; the shortlist was chosen by labels only.");
        }
        if (first.aiParseFallback()) {
            flags.add(FLAG_SHORTLIST_AI_PARSE_FALLBACK);
            notes.add("The shortlist's AI title pass answer was not clean JSON; the card ids found in it were used.");
        }
    }

    /**
     * One partner note line per issue whose chosen card was not in the list the matcher was shown in that call
     * ({@link IssueMatchingAgent#FLAG_CARD_NOT_SHOWN}): the issue was treated as no match. The issue flag itself becomes a
     * warning finding ({@code CARD_NOT_SHOWN#n}).
     */
    public static void recordCardsNotShown(MatchingResult mr, List<String> notes) {
        if (mr == null || mr.issues() == null) return;
        for (MatchedIssue i : mr.issues()) {
            String id = IssueMatchingAgent.rejectedCardId(i.flags());
            if (id == null) continue;
            notes.add("Issue #" + i.issueNo() + ": the system proposed entry " + HtmlSanitizer.sanitize(id)
                    + ", which it was not shown; treated as no match (written without a ready draft).");
        }
    }

    /** Notice-map key: true when the section came from a heading of the notice text (it then wins over the matcher). */
    public static final String NOTICE_SECTION_STRONG = "section_strong";
    /** Notice-map key: where each header fact came from ({@link NoticeHeaderReader#SOURCE_TEXT} / upload parse). */
    public static final String NOTICE_HEADER_SOURCES = "header_sources";

    /** The stored upload parse as the caller passed it in the notice map (the website: the notices row). */
    static NoticeHeaderReader.Stored storedHeader(DraftingInput input) {
        Map<String, Object> n = input != null && input.notice() != null ? input.notice() : Map.of();
        return new NoticeHeaderReader.Stored(str(n.get("document_type")), str(n.get("section")), str(n.get("notice_number")),
                str(n.get("issue_date")), input != null && input.financialYear() != null ? input.financialYear() : str(n.get("financial_year")),
                str(n.get("tax_period")), str(n.get("authority")), str(n.get("reply_due_date")));
    }

    private static String str(Object o) {
        return o == null || o.toString().isBlank() ? null : o.toString().trim();
    }

    /** The drafting input with the resolved header in its notice map and the resolved financial year. */
    static DraftingInput withTextHeader(DraftingInput i, NoticeHeaderReader.Resolved h) {
        if (i == null) return null;
        Map<String, Object> notice = new LinkedHashMap<>(i.notice() != null ? i.notice() : Map.of());
        Map<String, Object> sources = new LinkedHashMap<>();
        putFact(notice, sources, "section", h.section());
        notice.put(NOTICE_SECTION_STRONG, h.sectionStrong());
        if (h.documentType() != null) notice.put("document_type", h.documentType());
        putFact(notice, sources, "notice_number", h.noticeNumber());
        putFact(notice, sources, "issue_date", h.issueDate());
        putFact(notice, sources, "tax_period", h.taxPeriod());
        putFact(notice, sources, "financial_year", h.financialYear());
        putFact(notice, sources, "authority", h.authority());
        putFact(notice, sources, "reply_due_date", h.replyDueDate());
        notice.put("stage", h.stage());
        notice.put(NOTICE_HEADER_SOURCES, sources);
        String fy = h.financialYear().value() != null ? h.financialYear().value() : i.financialYear();
        return new DraftingInput(i.matterId(), i.tone(), i.partnerInstructions(), i.clientLegalName(), i.clientPan(),
                i.clientEntityType(), i.registrationType(), i.registrationIdentifier(), i.registrationStateName(), i.law(), fy,
                i.assessmentYear(), notice, i.rawExtractedJson(), i.noticeOcrExcerpt(), i.priorMatters(), i.siblingNotices(),
                i.documents(), i.crossRegistrationContext(), i.supportingDocuments(), i.pendingRequirements(), i.ragContext(),
                i.confidenceAssessment());
    }

    private static void putFact(Map<String, Object> notice, Map<String, Object> sources, String key, NoticeHeaderReader.Fact f) {
        if (f.value() == null) return;
        notice.put(key, f.value());
        sources.put(key, f.source());
    }

    /**
     * The matcher's notice block with the facts the notice text states (notice number, issue date, reply due date,
     * financial year, tax period, authority) put over it; a fact the text does not give keeps the matcher's value, else
     * the stored upload parse's. Same instance when nothing changed.
     */
    static MatchingResult withTextHeader(MatchingResult mr, NoticeHeaderReader.Resolved h) {
        if (mr == null) return null;
        MatchedNoticeInfo n = mr.notice() != null ? mr.notice() : new MatchedNoticeInfo(null, null, null, null, null, null, null, null);
        MatchedNoticeInfo out = new MatchedNoticeInfo(
                pick(h.noticeNumber(), n.noticeNumber()), n.din(), pick(h.issueDate(), n.issueDate()),
                pick(h.replyDueDate(), n.replyDueDate()), pick(h.financialYear(), n.financialYear()),
                pick(h.taxPeriod(), n.taxPeriod()), n.totalDemandAmount(), pick(h.authority(), n.authority()), n.gstin());
        return out.equals(mr.notice()) ? mr : mr.withNotice(out);
    }

    /** The text's fact, else the matcher's value, else the stored parse's. */
    private static String pick(NoticeHeaderReader.Fact f, String matcher) {
        if (f.fromText()) return f.value();
        if (matcher != null && !matcher.isBlank()) return matcher;
        return f.value();
    }

    /** Partner note lines for the header and, when the text and the upload reading disagree, the warn flag. */
    static void recordHeader(NoticeHeaderReader.Resolved h, UUID noticeId, List<String> notes, Set<String> flags,
                             Map<String, Map<String, Object>> flagDetails) {
        notes.add("Notice header read by code from the notice text (upload reading only where the text gives nothing): "
                + "section " + factLine(h.section()) + ", stage " + h.stage() + ", notice no. " + factLine(h.noticeNumber())
                + ", dated " + factLine(h.issueDate()) + ", tax period " + factLine(h.taxPeriod()) + ", financial year "
                + factLine(h.financialYear()) + ", authority " + factLine(h.authority()) + ", reply due "
                + factLine(h.replyDueDate()) + ".");
        if (!h.disagreements().isEmpty()) {
            log.warn("Notice {}: the upload reading and the notice text disagree: {}", noticeId, h.disagreements());
            flags.add(NoticeHeaderReader.FLAG_DISAGREES);
            flagDetails.put(NoticeHeaderReader.FLAG_DISAGREES, h.details());
            for (String d : h.disagreements()) notes.add("Header: " + HtmlSanitizer.sanitize(d));
        }
    }

    private static String factLine(NoticeHeaderReader.Fact f) {
        if (f.value() == null) return "not found";
        return HtmlSanitizer.sanitize(f.value()) + (f.fromText() ? "" : " (upload reading)");
    }

    /** The matching result and drafting input after {@link #applyHeaderFacts} (same instances when nothing changed). */
    record HeaderFacts(MatchingResult matching, DraftingInput input) {}

    /**
     * Header facts set by code after matching, from the document text:
     * <ul>
     *   <li>GSTIN: the taxpayer's GSTIN is chosen by {@link NoticeHeaderFacts#taxpayerGstin} (next to the party
     *       designation in the head, else the first GSTIN of the text). The matcher's value is kept only when it is that
     *       choice; the intake value ({@code registrationIdentifier}) is replaced when it differs from a GSTIN read next to
     *       the party designation (it is kept against a mere first-GSTIN choice). Every other GSTIN of the text is another
     *       party's and never fills a client field. An override is logged and flagged {@link #FLAG_GSTIN_CORRECTED};</li>
     *   <li>legal name: when the client record has none, the name the notice gives next to the taxpayer GSTIN
     *       ({@link NoticeHeaderFacts#taxpayerLegalName}; never a supplier's), flagged {@link #FLAG_CLIENT_NAME_FROM_NOTICE};</li>
     *   <li>state: from the chosen GSTIN's state code (the recorded name only when the code gives none);</li>
     *   <li>financial year: when the matcher gives none, derived from its tax period (else the issues' periods), April
     *       to March; it fills the notice block and, when the intake has none, the reply header;</li>
     *   <li>authority: "State Tax" / "Central Tax" from the heading when the matcher gives no authority.</li>
     * </ul>
     */
    HeaderFacts applyHeaderFacts(MatchingResult mr, DraftingInput input, String documentText, UUID noticeId, List<String> notes,
                                 Set<String> flags, Map<String, Map<String, Object>> flagDetails) {
        if (mr == null) return new HeaderFacts(mr, input);
        String text = documentText != null ? documentText : "";
        MatchedNoticeInfo n = mr.notice() != null ? mr.notice() : new MatchedNoticeInfo(null, null, null, null, null, null, null, null);

        // GSTIN
        NoticeHeaderFacts.TaxpayerGstin tg = NoticeHeaderFacts.taxpayerGstin(text);
        String matcherGstin = n.gstin();
        String intakeGstin = input != null && input.registrationIdentifier() != null && !input.registrationIdentifier().isBlank()
                ? input.registrationIdentifier().trim() : null;
        String gstin = intakeGstin;
        Map<String, Object> gstinDetail = new LinkedHashMap<>();
        if (tg.overrides(matcherGstin)) {
            log.info("Notice {}: matcher GSTIN {} overridden by {} (taxpayer GSTIN read by code, source {})", noticeId, matcherGstin,
                    tg.gstin() != null ? tg.gstin() : "none", tg.source());
            gstinDetail.put("matcher", matcherGstin);
        }
        if (tg.gstin() != null) {
            if (intakeGstin == null) {
                gstin = tg.gstin();
            } else if (!tg.gstin().equalsIgnoreCase(intakeGstin)) {
                if (tg.fromParty()) {
                    log.info("Notice {}: intake GSTIN {} replaced by {} (named next to the party designation)", noticeId, intakeGstin, tg.gstin());
                    gstinDetail.put("intake", intakeGstin);
                    gstin = tg.gstin();
                } else {
                    notes.add("GSTIN: the intake GSTIN " + intakeGstin + " is kept; the document names no GSTIN next to the party"
                            + " and its first GSTIN is " + tg.gstin() + ": partner to check.");
                }
            }
        }
        if (!gstinDetail.isEmpty()) {
            gstinDetail.put("chosen", gstin != null ? gstin : "none");
            gstinDetail.put("source", tg.source());
            flags.add(FLAG_GSTIN_CORRECTED);
            flagDetails.put(FLAG_GSTIN_CORRECTED, gstinDetail);
            notes.add("Taxpayer GSTIN chosen by code: " + (gstin != null ? gstin : "none in the document") + " ("
                    + (tg.fromParty() ? "named next to the party" : tg.gstin() != null ? "first GSTIN of the document" : "no GSTIN in the text")
                    + "); replaced " + (gstinDetail.containsKey("matcher") ? "the matcher's " + gstinDetail.get("matcher") : "")
                    + (gstinDetail.containsKey("matcher") && gstinDetail.containsKey("intake") ? " and " : "")
                    + (gstinDetail.containsKey("intake") ? "the intake " + gstinDetail.get("intake") : "") + ".");
        }
        if (!tg.otherParties().isEmpty()) {
            notes.add("Other-party GSTINs in the document (suppliers / recipients; never used for client fields): "
                    + tg.otherParties().size() + ".");
        }

        // legal name: the client record's, else the name the notice gives next to the taxpayer GSTIN
        String clientName = input != null && input.clientLegalName() != null && !input.clientLegalName().isBlank()
                ? input.clientLegalName() : null;
        if (clientName == null && input != null) {
            clientName = NoticeHeaderFacts.taxpayerLegalName(text, gstin);
            if (clientName != null) {
                log.info("Notice {}: client legal name read from the notice next to the taxpayer GSTIN", noticeId);
                flags.add(FLAG_CLIENT_NAME_FROM_NOTICE);
                notes.add("Client legal name taken from the notice (named next to the taxpayer GSTIN): "
                        + HtmlSanitizer.sanitize(clientName) + "; the client record has none: partner to confirm.");
            }
        }

        // state from the taxpayer GSTIN
        String recordedState = input != null ? input.registrationStateName() : null;
        String state = NoticeHeaderFacts.stateForGstin(gstin).orElse(GstStateCodes.isPlaceholderName(recordedState) ? null : recordedState.trim());

        // financial year from the tax period
        String fy = n.financialYear() != null && !n.financialYear().isBlank() ? n.financialYear() : null;
        if (fy == null) {
            List<String> periods = new ArrayList<>();
            if (n.taxPeriod() != null && !n.taxPeriod().isBlank()) periods.add(n.taxPeriod());
            if (periods.isEmpty() || NoticeHeaderFacts.financialYearLabel(periods) == null) {
                periods.clear();
                for (MatchedIssue i : mr.issues() != null ? mr.issues() : List.<MatchedIssue>of()) {
                    Object period = i.facts() != null ? i.facts().get("period") : null;
                    if (period != null && !period.toString().isBlank()) periods.add(period.toString());
                }
            }
            fy = NoticeHeaderFacts.financialYearLabel(periods);
            if (fy != null) {
                log.info("Notice {}: financial year {} derived from the tax period {}", noticeId, fy, periods);
                notes.add("Financial year " + fy + " derived by code from the tax period (" + HtmlSanitizer.sanitize(String.join("; ", periods)) + ").");
            }
        }

        // authority kind from the heading
        String authority = n.authority();
        String kind = NoticeHeaderFacts.authorityKind(text);
        if ((authority == null || authority.isBlank()) && kind != null) authority = kind + " authorities";

        // total demand: the notice's own demand clauses, else the issue amounts, over the matcher's figure
        Double total = verifyTotalDemand(n.totalDemandAmount(), mr.issues(), text, noticeId, notes, flags, flagDetails);

        MatchingResult outMr = mr;
        if (!Objects.equals(fy, n.financialYear()) || !Objects.equals(authority, n.authority()) || !Objects.equals(gstin, n.gstin())) {
            n = n.withHeaderFacts(fy, authority, gstin);
            outMr = mr.withNotice(n);
        }
        if (!Objects.equals(total, n.totalDemandAmount())) {
            outMr = outMr.withNotice(n.withTotalDemandAmount(total));
        }
        DraftingInput outInput = input;
        if (input != null) {
            String inputFy = input.financialYear() != null && !input.financialYear().isBlank() ? input.financialYear() : fy;
            String name = clientName != null ? clientName : input.clientLegalName();
            if (!Objects.equals(gstin, input.registrationIdentifier()) || !Objects.equals(state, input.registrationStateName())
                    || !Objects.equals(inputFy, input.financialYear()) || !Objects.equals(name, input.clientLegalName())) {
                outInput = withHeader(input, name, gstin, state, inputFy);
            }
        }
        return new HeaderFacts(outMr, outInput);
    }

    /** Warn flag: the matcher's total demand was replaced by the total of the notice's demand clauses / issue amounts. */
    public static final String FLAG_TOTAL_DEMAND_CORRECTED = "warn:total_demand_corrected";

    /** Warn flag: the notice's stated total and the sum of its demand lines differ, or the notice states no total. */
    public static final String FLAG_TOTAL_DEMAND_RECONCILIATION = "warn:total_demand_reconciliation";

    /**
     * The total demand the draft states, reconciled by code from the notice text ({@link DemandTotals#reconcile}): the
     * total the notice itself states, else the sum of the demand lines read from it (printed with a [[CONFIRM]] marker
     * by the assembly). Both figures go to the partner note; when they differ, or the notice states no total, a warning
     * ({@link #FLAG_TOTAL_DEMAND_RECONCILIATION}) carries both amounts. The matcher's figure (a model output) is used
     * only when the text yields neither, and then only when the issue amounts confirm it; a matcher figure that differs
     * from the chosen one is noted and flagged {@link #FLAG_TOTAL_DEMAND_CORRECTED}. The upload parse's total is never
     * used.
     */
    static Double verifyTotalDemand(Double stated, List<MatchedIssue> issues, String text, UUID noticeId, List<String> notes,
                                    Set<String> flags, Map<String, Map<String, Object>> flagDetails) {
        DemandTotals.Reconciliation rec = DemandTotals.reconcile(text);
        java.math.BigDecimal issueSum = DemandTotals.sumOfIssueAmounts(issues, text);
        java.math.BigDecimal chosen = rec.printed();
        String source;
        if (chosen != null) {
            source = rec.statedFound() ? "the total the notice states" : "the sum of the notice's demand lines";
            notes.add(HtmlSanitizer.sanitize(rec.noteLine()));
            if (rec.needsWarning()) {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("flag", FLAG_TOTAL_DEMAND_RECONCILIATION);
                d.put("stated_total", rec.statedFound() ? TemplateFillService.formatIndianCurrency(rec.stated().amount()) : null);
                d.put("stated_text", rec.statedFound() ? rec.stated().text() : null);
                d.put("demand_lines_total", TemplateFillService.formatIndianCurrency(rec.linesSum() != null ? rec.linesSum() : chosen));
                d.put("breakdown", rec.breakdown());
                d.put("printed", TemplateFillService.formatIndianCurrency(chosen));
                d.put("message", rec.warning());
                flags.add(FLAG_TOTAL_DEMAND_RECONCILIATION);
                flagDetails.put(FLAG_TOTAL_DEMAND_RECONCILIATION, d);
                log.warn("Notice {}: total demand reconciliation: {}", noticeId, rec.warning());
            }
        } else if (issueSum != null && (stated == null || DemandTotals.differ(DemandTotals.of(stated), issueSum))) {
            chosen = issueSum;
            source = "the sum of the issue amounts";
        } else if (stated != null) {
            return stated;
        } else {
            return null;
        }
        if (stated == null) {
            notes.add("Total demand " + TemplateFillService.formatIndianCurrency(chosen) + " set by code from " + source + ".");
            return chosen.doubleValue();
        }
        if (DemandTotals.differ(DemandTotals.of(stated), chosen)) {
            log.warn("Notice {}: matcher total demand {} replaced by {} from {}", noticeId, stated, chosen, source);
            flags.add(FLAG_TOTAL_DEMAND_CORRECTED);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("matcher", TemplateFillService.formatIndianCurrency(DemandTotals.of(stated)));
            d.put("chosen", TemplateFillService.formatIndianCurrency(chosen));
            d.put("source", source);
            if (issueSum != null) d.put("issue_sum", TemplateFillService.formatIndianCurrency(issueSum));
            flagDetails.put(FLAG_TOTAL_DEMAND_CORRECTED, d);
            notes.add("Total demand corrected by code: the matcher gave " + d.get("matcher") + "; " + source + " total "
                    + d.get("chosen") + ". Partner to confirm.");
        }
        return chosen.doubleValue();
    }

    /** The drafting input with the legal name, taxpayer GSTIN, state and financial year set by {@link #applyHeaderFacts}. */
    private static DraftingInput withHeader(DraftingInput i, String name, String gstin, String state, String fy) {
        return new DraftingInput(i.matterId(), i.tone(), i.partnerInstructions(), name, i.clientPan(),
                i.clientEntityType(), i.registrationType(), gstin, state, i.law(), fy, i.assessmentYear(), i.notice(),
                i.rawExtractedJson(), i.noticeOcrExcerpt(), i.priorMatters(), i.siblingNotices(), i.documents(),
                i.crossRegistrationContext(), i.supportingDocuments(), i.pendingRequirements(), i.ragContext(),
                i.confidenceAssessment());
    }

    /** Minimum days between a DRC-01A and its reply date (drafting.defects.drc01a-min-days, DEFECT_DRC01A_MIN_DAYS). */
    private int drc01aMinDays() {
        return properties != null && properties.getDrafting() != null && properties.getDrafting().getDefects() != null
                ? properties.getDrafting().getDefects().getDrc01aMinDays() : DefectChecker.DEFAULT_DRC01A_MIN_DAYS;
    }

    /**
     * Stage 1a0. Runs the {@link DefectChecker} on the input document (the matcher's notice block first, the text by
     * regex where a field is null) and merges each result into the matched issues ({@link CodeDefectMerger}): a defect
     * the matcher also raised is confirmed, one it missed is added (on the response stage's card, or status none with a
     * [[PARTNER]] note when no card covers the regime), and a matcher defect the code finds ok is kept with a warning.
     * One partner note lists every check; one per added / confirmed / disputed issue. Returns the same instance when
     * nothing changed.
     */
    MatchingResult applyCodeDefects(MatchingResult mr, String documentType, String stage, String documentText, UUID noticeId,
                                    List<String> notes) {
        if (mr == null) return mr;
        MatchedNoticeInfo n = mr.notice();
        String text = documentText != null ? documentText : "";
        ResponseStage responseStage = StageResolver.resolve(documentType, text);
        List<CodeDefect> defects = new DefectChecker(drc01aMinDays()).check(new DefectChecker.Input(text,
                n != null ? n.issueDate() : null, n != null ? n.financialYear() : null, n != null ? n.noticeNumber() : null,
                n != null ? n.din() : null, documentType, stage, responseStage));
        notes.add("Code defect checks: " + String.join("; ", defects.stream()
                .map(d -> d.check() + "=" + d.result() + " (" + HtmlSanitizer.sanitize(d.basis()) + ")").toList()) + ".");
        log.info("Notice {} code defect checks: {}", noticeId, defects.stream().map(d -> d.check() + "=" + d.result()).toList());

        Map<String, IssueCard> cards = catalogueService != null ? catalogueService.cardsById() : Map.of();
        Predicate<String> cardExists = cards.isEmpty() ? id -> true : cards::containsKey;
        String period = n != null && n.financialYear() != null && !n.financialYear().isBlank() ? n.financialYear()
                : n != null && n.taxPeriod() != null && !n.taxPeriod().isBlank() ? n.taxPeriod() : null;
        if (period == null) {
            Integer fy = DefectChecker.financialYearStart(null, text);
            if (fy != null) period = "FY " + DefectChecker.fyLabel(fy);
        }
        CodeDefectMerger.Merged merged = CodeDefectMerger.merge(mr.issues(), mr.paraMap(), defects,
                responseStage == ResponseStage.APPEAL, cardExists, period);
        for (CodeDefectMerger.Outcome o : merged.outcomes()) {
            String basis = HtmlSanitizer.sanitize(o.basis());
            switch (o.action()) {
                case "added" -> notes.add("Issue #" + o.issueNo() + ": defect added by code check " + o.check() + " (" + basis + "); "
                        + (o.cardId() != null ? "card " + o.cardId() + "." : "no catalogue card for this regime, partner to draft."));
                case "confirmed" -> notes.add("Issue #" + o.issueNo() + ": defect confirmed by code check " + o.check() + " (" + basis + ").");
                default -> notes.add("Issue #" + o.issueNo() + ": code check " + o.check() + " finds no defect (" + basis
                        + "); the matcher's defect issue is kept for the partner to decide.");
            }
            log.info("Notice {} issue #{}: code check {} {}", noticeId, o.issueNo(), o.check(), o.action());
        }
        return merged.changed(mr.issues()) ? mr.withIssues(merged.issues(), merged.paraMap()) : mr;
    }

    /**
     * Stage 1a. The response stage the input document calls for ({@link StageResolver}) is tested against every
     * primary card; a card of the wrong stage class is swapped for its single sibling of the right class
     * ({@link #correctResponseStage}). Flags {@link #FLAG_STAGE_CORRECTED} / {@link #FLAG_STAGE_MISMATCH} with the
     * corrections as detail, one partner note and one log line per issue. Returns the same list instance when nothing
     * changed (no catalogue access, a stage the resolver cannot place, a revocation stage, or every card right).
     */
    List<MatchedIssue> applyStageCorrection(List<MatchedIssue> issues, String documentType, String documentText, UUID noticeId,
                                            List<String> notes, Set<String> flags, Map<String, Map<String, Object>> flagDetails) {
        if (catalogueService == null || issues == null || issues.isEmpty()) return issues;
        ResponseStage stage = StageResolver.resolve(documentType, documentText);
        if (stage == null || stage == ResponseStage.REVOCATION) return issues;
        Map<String, IssueCard> cards = catalogueService.cardsById();
        if (cards.isEmpty()) return issues;

        StageCorrection sc = correctResponseStage(issues, stage, cards);
        for (StageCorrection.Swap s : sc.swaps()) {
            log.info("Notice {} issue #{}: stage corrected {} -> {} (input calls for {})", noticeId, s.issueNo(), s.from(), s.to(), stage.label());
            notes.add("Issue #" + s.issueNo() + ": stage corrected from " + s.from() + " to " + s.to()
                    + " (the input document calls for " + stage.label() + "; " + s.from() + " kept as an alternate).");
        }
        for (StageCorrection.Mismatch m : sc.mismatches()) {
            log.info("Notice {} issue #{}: stage mismatch on {} ({} vs {}), {} candidate sibling(s), card kept",
                    noticeId, m.issueNo(), m.cardId(), m.inputStage(), m.cardStage(), m.candidates().size());
            notes.add("Issue #" + m.issueNo() + ": card " + m.cardId() + " is " + m.cardStage() + "-stage but the input document calls for "
                    + m.inputStage() + (m.candidates().isEmpty() ? "; no sibling card of that stage"
                    : "; more than one candidate sibling " + m.candidates()) + ", card kept: partner to check.");
        }
        if (!sc.swaps().isEmpty()) {
            flags.add(FLAG_STAGE_CORRECTED);
            flagDetails.put(FLAG_STAGE_CORRECTED, Map.of("corrections",
                    sc.swaps().stream().map(s -> s.from() + " -> " + s.to()).toList()));
        }
        if (!sc.mismatches().isEmpty()) {
            flags.add(FLAG_STAGE_MISMATCH);
            flagDetails.put(FLAG_STAGE_MISMATCH, Map.of("mismatches",
                    sc.mismatches().stream().map(m -> m.cardId() + ": " + m.inputStage() + " vs " + m.cardStage()).toList()));
        }
        return sc.issues();
    }

    /** Check name of the warning raised when the matching log could not be built or stored (the draft is complete). */
    public static final String CHECK_MATCHING_LOG = "CHECK_MATCHING_LOG";

    /** {@link #buildMatchingLog}, a failure turned into a warning check and a log line (it never fails the draft). */
    Map<String, Object> buildMatchingLogSafely(MatchingResult mr, UUID noticeId, List<String> notes, List<DraftCheckResult> warnings) {
        try {
            if (mr == null || mr.telemetry() == null) throw new IllegalStateException("the matching step returned no measurements");
            List<String> lines = new ArrayList<>();
            Map<String, Object> log = buildMatchingLog(mr, lines);
            notes.addAll(lines);
            return log;
        } catch (RuntimeException e) {
            log.warn("Notice {}: matching log not built ({}); the draft continues", noticeId, e.toString());
            warnings.add(matchingLogWarning("not built: " + e.getMessage()));
            return null;
        }
    }

    /** The warning check for a matching log that could not be built or stored. */
    public static DraftCheckResult matchingLogWarning(String reason) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("flag", "warn:matching_log");
        d.put("reason", reason != null ? reason : "not recorded");
        return new DraftCheckResult(CHECK_MATCHING_LOG, "warn", false, d);
    }

    /**
     * Guardrail 4 (phase A3). The matching log of the run (ids, numbers and settings only; no prompt text, no notice text):
     * <ul>
     *   <li>{@code shortlist}: what the matcher was shown (the shortlist, or "catalogue" when the shortlist was off or at
     *       level full) with, per card, its rank by label score (1 = highest; ties keep the shortlist order), the score,
     *       whether it was shown in full or by title only, and whether the title pass kept it (named it as the labels
     *       did), added it (named it, the labels did not) or did not name it; and the cutoff settings in force;</li>
     *   <li>{@code calls}: the title pass and the matching call ({@link MatchingTelemetry.CallLog#toMap()});</li>
     *   <li>{@code issues}: per issue as the matcher returned it, the rank and score of its chosen card and of each
     *       alternate, and whether the chosen card was the top-scored one (its score is the highest on the list, and above
     *       zero);</li>
     *   <li>{@code summary}: the cost split and "chosen entry was the top-scored one for X of Y matched issues".</li>
     * </ul>
     * {@code noteLines} receives the two partner note lines.
     */
    public static Map<String, Object> buildMatchingLog(MatchingResult mr, List<String> noteLines) {
        com.noticedesk.api.service.matching.MatchingTelemetry t = mr.telemetry();
        CardShortlister.Shortlist sl = mr.shortlist();
        Map<String, Object> shortlist = new LinkedHashMap<>();
        Map<String, Integer> rank = new LinkedHashMap<>();
        Map<String, Double> score = t.labelScores();
        double top = 0;
        if (sl != null && !sl.isFull()) {
            List<IssueCard> shown = new ArrayList<>(sl.cards());
            shown.addAll(sl.titlesOnly());
            List<IssueCard> byScore = new ArrayList<>(shown);
            byScore.sort((a, b) -> Double.compare(score.getOrDefault(b.cardId(), 0.0), score.getOrDefault(a.cardId(), 0.0)));
            for (IssueCard c : byScore) rank.putIfAbsent(c.cardId(), rank.size() + 1);
            for (double v : score.values()) top = Math.max(top, v);
            Set<String> titlesOnly = new HashSet<>(sl.titlesOnlyIds());
            List<Map<String, Object>> cards = new ArrayList<>();
            for (IssueCard c : shown) {
                String id = c.cardId();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("card_id", id);
                m.put("rank", rank.get(id));
                m.put("label_score", round(score.getOrDefault(id, 0.0)));
                m.put("shown", titlesOnly.contains(id) ? "title_only" : "full");
                boolean label = sl.labelPicks().contains(id);
                boolean ai = sl.aiPicks().contains(id);
                m.put("label_pick", label);
                m.put("title_pass", !CardShortlister.AI_USED.equals(sl.aiStatus()) ? "title pass " + sl.aiStatus()
                        : ai && label ? "kept" : ai ? "added" : "not named");
                if (!label && !ai) {
                    m.put("added_as", titlesOnly.contains(id) ? "sibling named by a shown card" : sl.defectPicks().contains(id)
                            ? "code defect check card" : sl.absencePicks().contains(id) ? "absence card"
                            : CardShortlister.LEVEL_STAGE.equals(sl.level()) ? "stage pool (floor)" : "sibling of a title-pass card");
                }
                cards.add(m);
            }
            shortlist.put("shown", "shortlist");
            shortlist.put("level", sl.level());
            shortlist.put("size", sl.size());
            shortlist.put("titles_only", sl.titlesOnly().size());
            shortlist.put("catalogue_size", sl.catalogueSize());
            shortlist.put("ai_status", sl.aiStatus());
            shortlist.put("cards", cards);
        } else {
            shortlist.put("shown", "catalogue");
            shortlist.put("level", sl != null ? sl.level() : "off");
            shortlist.put("catalogue_size", sl != null ? sl.catalogueSize() : null);
            shortlist.put("note", "the whole catalogue was shown; cards are not ranked");
        }
        shortlist.put("cutoffs", t.cutoffs());

        Map<String, Object> calls = new LinkedHashMap<>();
        calls.put("title_pass", t.titlePass() != null ? t.titlePass().toMap() : null);
        calls.put("matching", t.matching() != null ? t.matching().toMap() : null);

        List<Map<String, Object>> issues = new ArrayList<>();
        int matched = 0;
        int topChosen = 0;
        int unsure = 0;
        for (MatchedIssue i : mr.issues() != null ? mr.issues() : List.<MatchedIssue>of()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("issue_no", i.issueNo());
            m.put("status", i.status());
            String chosen = i.primaryCardId();
            m.put("chosen", chosen != null ? cardRank(chosen, rank, score) : null);
            List<Map<String, Object>> alts = new ArrayList<>();
            for (String a : i.alternateCardIds()) alts.add(cardRank(a, rank, score));
            m.put("alternates", alts);
            String rejected = IssueMatchingAgent.rejectedCardId(i.flags());
            if (rejected != null) m.put("rejected_card_id", rejected);
            if (i.isUnsure()) {
                // phase A4: the rank and score of each candidate the matcher could not decide between
                List<Map<String, Object>> cands = new ArrayList<>();
                for (String c : i.candidateIds()) cands.add(cardRank(c, rank, score));
                m.put("candidates", cands);
                unsure++;
            }
            Boolean isTop = null;
            if (chosen != null && !rank.isEmpty()) {
                matched++;
                isTop = top > 0 && score.getOrDefault(chosen, 0.0) >= top - 1e-9;
                if (isTop) topChosen++;
            }
            m.put("chosen_top_scored", isTop);
            issues.add(m);
        }

        java.math.BigDecimal[] cost = sumCosts(t.titlePass(), t.matching());
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("cost_total_inr", cost != null ? cost[3] : null);
        summary.put("cost_input_inr", cost != null ? cost[0] : null);
        summary.put("cost_output_inr", cost != null ? cost[1] : null);
        summary.put("cost_cache_inr", cost != null ? cost[2] : null);
        summary.put("matched_issues", rank.isEmpty() ? null : matched);
        summary.put("chosen_top_scored", rank.isEmpty() ? null : topChosen);
        summary.put("unsure_issues", unsure);
        summary.put("reasoning_tokens", com.noticedesk.api.service.matching.MatchingTelemetry.REASONING_NOTE);

        noteLines.add("Matching cost: " + (cost != null ? "Rs " + cost[3].toPlainString() + " (input Rs " + cost[0].toPlainString()
                + ", output Rs " + cost[1].toPlainString() + ", cache Rs " + cost[2].toPlainString() + ")" : "not computable")
                + "; title pass " + (t.titlePass() != null ? t.titlePass().costLine() : "not run") + "; matching call "
                + (t.matching() != null ? t.matching().costLine() : "not recorded") + ". Reasoning tokens are not reported separately"
                + " (included in the output tokens).");
        noteLines.add(rank.isEmpty() ? "Chosen entry was the top-scored one: not measured (the whole catalogue was shown, no ranks)."
                : "Chosen entry was the top-scored one for " + topChosen + " of " + matched + " matched issues.");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("shortlist", shortlist);
        out.put("calls", calls);
        out.put("issues", issues);
        out.put("summary", summary);
        return out;
    }

    private static Map<String, Object> cardRank(String id, Map<String, Integer> rank, Map<String, Double> score) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("card_id", id);
        m.put("rank", rank.get(id));
        m.put("label_score", score.containsKey(id) ? round(score.get(id)) : null);
        return m;
    }

    private static double round(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    /** [input, output, cache, total] INR over the calls, or null when one of them could not be priced. */
    private static java.math.BigDecimal[] sumCosts(com.noticedesk.api.service.matching.MatchingTelemetry.CallLog... logs) {
        java.math.BigDecimal[] out = {java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO};
        for (com.noticedesk.api.service.matching.MatchingTelemetry.CallLog l : logs) {
            if (l == null) continue;
            if (l.costTotalInr() == null) return null;
            out[0] = out[0].add(l.costInputInr());
            out[1] = out[1].add(l.costOutputInr());
            out[2] = out[2].add(l.costCacheInr());
            out[3] = out[3].add(l.costTotalInr());
        }
        return out;
    }

    /** Check context key: the objections of the notice no issue covered (re-checked when the text is edited). */
    public static final String CTX_UNCOVERED_OBJECTIONS = "uncovered_objections";
    /** issue_matches status of an objection the code found in the notice and no matched issue covers. */
    public static final String STATUS_UNCOVERED = "uncovered";

    /**
     * Result of {@link #countObjections}: the reading and coverage, the gaps for the assembly, the uncovered objections as
     * check entries, their issue_matches records, and the warnings (issues mapping to no objection; nothing counted).
     */
    public record ObjectionsOutcome(ObjectionCoverage.Result coverage, List<ReplyAssemblyService.ObjectionGap> gaps,
                                    List<Map<String, Object>> uncovered, List<IssueMatchRecord> records, List<DraftCheckResult> warnings) {}

    /** "[[MISSING: reply to Objection 7 (penalty, Rs 25,000) — not identified by the system; a CA must add it]]". */
    static String gapMarker(NoticeObjections.Objection o) {
        return "[[MISSING: reply to " + o.label() + " (" + o.amountsText() + ") — not identified by the system; a CA must add it]]";
    }

    /**
     * Guardrail 1 (phase A3). The notice's objections are counted by code from its text ({@link NoticeObjections}) and
     * each must be covered by an issue the matcher returned ({@link ObjectionCoverage}). An objection no issue covers:
     * the next free issue number, a marked gap in Section 04 (never a writer call, no cost), a partner note line, an
     * issue_matches record with status {@value #STATUS_UNCOVERED} (kind demand, writer partner), and an entry for the
     * blocking check {@link DraftCheckService#objectionCoverageCheck}. Matcher issues that map to no objection give one
     * grouped warning; a notice whose objections cannot be counted gives one warning. The partner note gets the count.
     */
    ObjectionsOutcome countObjections(List<MatchedIssue> issues, String text, UUID noticeId, List<String> notes) {
        NoticeObjections.Reading reading = NoticeObjections.read(text);
        ObjectionCoverage.Result cov = ObjectionCoverage.check(reading, issues, text);
        List<DemandTotals.DemandLine> lines = DemandTotals.demandLines(text);
        int next = 1;
        for (MatchedIssue i : issues != null ? issues : List.<MatchedIssue>of()) next = Math.max(next, i.issueNo() + 1);

        List<ReplyAssemblyService.ObjectionGap> gaps = new ArrayList<>();
        List<Map<String, Object>> uncovered = new ArrayList<>();
        List<IssueMatchRecord> records = new ArrayList<>();
        int issueCount = issues != null ? issues.size() : 0;
        notes.add("Objections in the notice by code: " + cov.count() + ". Issues identified: " + issueCount + ". Uncovered: "
                + cov.uncovered().size() + "." + (reading.found() ? " (read from the notice's " + layoutWords(reading.layout()) + ")" : ""));
        notes.add(UnsureIssues.countsLine(issues, cov.uncovered().size()));
        for (NoticeObjections.Objection o : cov.uncovered()) {
            int no = next++;
            String marker = gapMarker(o);
            List<DemandTotals.DemandLine> linked = ObjectionCoverage.linkedDemandLines(o, lines);
            gaps.add(new ReplyAssemblyService.ObjectionGap(no, HtmlSanitizer.sanitize(o.label()), HtmlSanitizer.sanitize(o.title()),
                    o.amountsText(), o.parasText(), HtmlSanitizer.sanitize(marker)));

            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put(DraftCheckService.OBJ_KEY, o.key());
            entry.put(DraftCheckService.OBJ_LABEL, o.label());
            entry.put(DraftCheckService.OBJ_TITLE, o.title());
            entry.put(DraftCheckService.OBJ_PARAS, o.paras());
            entry.put("paras_text", o.parasText());
            entry.put("amounts_text", o.amountsText());
            entry.put(DraftCheckService.OBJ_AMOUNTS, o.amounts().stream().map(v -> v.stripTrailingZeros().toPlainString()).toList());
            entry.put("issue_no", no);
            entry.put(DraftCheckService.OBJ_MARKER, HtmlSanitizer.sanitize(marker));
            entry.put(DraftCheckService.OBJ_LINE_KEYS, linked.stream().map(DemandTotals.DemandLine::key).toList());
            entry.put("demand_lines", linked.stream().map(l -> l.kind().label().toLowerCase(Locale.ROOT) + " "
                    + TemplateFillService.formatIndianCurrency(l.amount()) + (l.section() != null ? " under Section " + l.section() : "")).toList());
            uncovered.add(entry);

            Map<String, Object> facts = new LinkedHashMap<>();
            facts.put("label", o.label());
            facts.put("title", o.title());
            o.byKind().forEach((k, v) -> facts.put("amount_" + k.name().toLowerCase(Locale.ROOT), v.stripTrailingZeros().toPlainString()));
            if (o.byKind().size() == 1) facts.put("amount", o.byKind().values().iterator().next().stripTrailingZeros().toPlainString());
            facts.put("source", o.source());
            records.add(new IssueMatchRecord(no, IssueMatchingAgent.KIND_DEMAND, o.paras(), STATUS_UNCOVERED, List.of(), List.of(),
                    "not identified by the system: " + o.label() + " of the notice is not covered by any issue the matcher returned",
                    List.of(), List.of(), List.of(), facts, IssueMatchRecord.WRITER_PARTNER));

            notes.add("Issue #" + no + ": UNCOVERED objection of the notice: " + HtmlSanitizer.sanitize(o.label())
                    + (o.title() != null && !o.title().isBlank() ? " (\"" + HtmlSanitizer.sanitize(o.title()) + "\")" : "")
                    + (o.paras().isEmpty() ? "" : ", " + o.parasText()) + ", " + o.amountsText()
                    + ": not identified by the system, so no reply was drafted and no AI cost was spent; a CA must add the reply at the"
                    + " marked gap in Section 04.");
            log.warn("Notice {}: objection {} not covered by any matched issue (issue #{} gap)", noticeId, o.key(), no);
        }

        List<DraftCheckResult> warnings = new ArrayList<>();
        if (!reading.found()) {
            notes.add("The notice's objections could not be counted by code for this layout; the issue list is the system's reading only.");
            warnings.add(new DraftCheckResult(DraftCheckService.CHECK_OBJECTIONS_COUNTED, "warn", false,
                    Map.of("message", "the notice's objections could not be counted by code for this layout; the issue list is the"
                            + " system's reading only")));
        } else if (!cov.issuesWithoutObjection().isEmpty()) {
            List<Map<String, Object>> list = new ArrayList<>();
            for (MatchedIssue i : cov.issuesWithoutObjection()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("issue_no", i.issueNo());
                m.put("notice_paras", i.noticeParas() != null ? i.noticeParas() : List.of());
                Object amount = i.facts() != null ? i.facts().get("amount") : null;
                if (amount != null) m.put("amount", amount.toString());
                list.add(m);
            }
            notes.add("Issues that map to no objection the code found in the notice: " + cov.issuesWithoutObjection().stream()
                    .map(i -> "#" + i.issueNo()).toList() + " (the system may have split an objection or found one the layout"
                    + " reader missed: partner to check).");
            warnings.add(new DraftCheckResult(DraftCheckService.CHECK_ISSUES_WITHOUT_OBJECTION, "warn", false, Map.of("issues", list)));
        }
        return new ObjectionsOutcome(cov, gaps, uncovered, records, warnings);
    }

    private static String layoutWords(String layout) {
        return switch (layout) {
            case NoticeObjections.SOURCE_HEADING -> "numbered headings";
            case NoticeObjections.SOURCE_DEMAND_CLAUSE -> "demand clauses";
            case NoticeObjections.SOURCE_DEMAND_TABLE -> "demand table";
            default -> layout;
        };
    }

    /** Issue flag ("ready_draft_not_valid: NDK-xxx: period: ..."): the card's ready draft is outside its validity for this notice. */
    public static final String FLAG_READY_DRAFT_NOT_VALID = "ready_draft_not_valid";
    /** Check name of the grouped warning listing the ready drafts used whose validity is not recorded. */
    public static final String CHECK_READY_DRAFT_VALIDITY_RECORDED = "CHECK_READY_DRAFT_VALIDITY_RECORDED";

    /** One ready draft used with a validity part not recorded (for the grouped warning). */
    public record ValidityNotRecorded(int issueNo, String cardId, String templateId, int templateVersion, List<String> parts) {}

    /** Result of {@link #applyValidityGate}: the issues (same instance when unchanged), refusals and missing-data entries. */
    public record ValidityGate(List<MatchedIssue> issues, Map<Integer, String> refused, List<ValidityNotRecorded> notRecorded) {}

    /**
     * Guardrail 3 (phase A3). For every full / partial issue whose card has a ready draft (a template), the three parts
     * of validity are tested by code ({@link ReadyDraftValidity}): period (every month of the issue's period inside one
     * template version and the card's period window), section (Section 73 / 74 / 74A of a show cause notice, where the
     * card's stages restrict it) and stage (the header's resolved stage against the card's stages). A ready draft that
     * fails any part is NOT used: the issue becomes {@code none} with no card, keeps the card as the proposed entry in
     * the flag {@code ready_draft_not_valid: <card>: <reason>} (which also reaches the new-issue writer as part of the
     * issue it is given), and gets a partner note line; the flag becomes a warning finding. A part with no recorded data
     * passes and is listed for the grouped warning {@link #CHECK_READY_DRAFT_VALIDITY_RECORDED}.
     */
    ValidityGate applyValidityGate(List<MatchedIssue> issues, String noticeSection, String headerStage, ResponseStage responseStage,
                                   String text, UUID noticeId, List<String> notes) {
        if (issues == null || issues.isEmpty()) return new ValidityGate(issues, Map.of(), List.of());
        Map<String, IssueCard> cards = catalogueService != null ? catalogueService.cardsById() : Map.of();
        ReadyDraftValidity.NoticeContext notice = ReadyDraftValidity.NoticeContext.of(noticeSection, headerStage, responseStage, text);
        List<MatchedIssue> out = new ArrayList<>(issues.size());
        Map<Integer, String> refused = new LinkedHashMap<>();
        List<ValidityNotRecorded> missing = new ArrayList<>();
        boolean changed = false;
        for (MatchedIssue issue : issues) {
            String cardId = issue.primaryCardId();
            Object period = issue.facts() != null ? issue.facts().get("period") : null;
            boolean matched = "full".equalsIgnoreCase(issue.status()) || "partial".equalsIgnoreCase(issue.status());
            // no period: the fill stops at [[MISSING: period]] before any template (unchanged)
            if (!matched || cardId == null || period == null || period.toString().isBlank()) {
                out.add(issue);
                continue;
            }
            List<ReplyTemplate> versions = templateFillService.templateVersions(cardId);
            if (versions.isEmpty()) {
                out.add(issue);   // no ready draft at all: the existing no-template path
                continue;
            }
            ReadyDraftValidity.Verdict v = ReadyDraftValidity.check(cards.get(cardId), versions, period.toString(), notice);
            if (v.valid()) {
                List<String> parts = new ArrayList<>(v.notRecorded());
                // without catalogue access (narrow tests) the card's stages are unknown, not unrecorded
                if (catalogueService == null) parts.removeAll(List.of(ReadyDraftValidity.PART_SECTION, ReadyDraftValidity.PART_STAGE));
                if (!parts.isEmpty()) {
                    missing.add(new ValidityNotRecorded(issue.issueNo(), cardId, v.template().templateId(), v.template().version(), parts));
                }
                out.add(issue);
                continue;
            }
            String reason = v.reason();
            log.info("Notice {} issue #{}: ready draft of {} not used ({})", noticeId, issue.issueNo(), cardId, reason);
            notes.add("Issue #" + issue.issueNo() + ": ready draft not valid for this notice (entry " + HtmlSanitizer.sanitize(cardId)
                    + "): " + HtmlSanitizer.sanitize(reason) + ". The ready draft was not used; the issue is treated as having no"
                    + " ready draft and written by the new-issue path.");
            List<String> flags = new ArrayList<>(issue.flags() != null ? issue.flags() : List.of());
            flags.add(FLAG_READY_DRAFT_NOT_VALID + ": " + cardId + ": " + reason);
            out.add(new MatchedIssue(issue.issueNo(), "none", issue.kind(), List.of(), issue.alternateCardIds(), issue.why(),
                    issue.notThisIfChecked(), issue.facts(), issue.noticeParas(), List.copyOf(flags), issue.clientFactsToConfirm(),
                    issue.parentIssueNo()));
            refused.put(issue.issueNo(), cardId);
            changed = true;
        }
        return new ValidityGate(changed ? out : issues, refused, missing);
    }

    /** The card a {@link #FLAG_READY_DRAFT_NOT_VALID} flag names and its reason ([card, reason]), or null. */
    public static String[] readyDraftRefusal(List<String> flags) {
        for (String f : flags != null ? flags : List.<String>of()) {
            if (f == null || !f.startsWith(FLAG_READY_DRAFT_NOT_VALID + ":")) continue;
            String rest = f.substring(FLAG_READY_DRAFT_NOT_VALID.length() + 1).trim();
            int colon = rest.indexOf(':');
            return colon > 0 ? new String[]{rest.substring(0, colon).trim(), rest.substring(colon + 1).trim()} : new String[]{rest, ""};
        }
        return null;
    }

    /**
     * The grouped warning (one per draft, never blocking): the ready drafts used in this reply whose validity is not
     * recorded for a part (period / section / stage), so the library owner can fill it in. Passes when there is none.
     */
    static DraftCheckResult validityRecordedCheck(List<ValidityNotRecorded> entries) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (ValidityNotRecorded e : entries != null ? entries : List.<ValidityNotRecorded>of()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("issue_no", e.issueNo());
            m.put("card_id", e.cardId());
            m.put("template_id", e.templateId());
            m.put("template_version", e.templateVersion());
            m.put("not_recorded", e.parts());
            list.add(m);
        }
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("entries", list);
        return new DraftCheckResult(CHECK_READY_DRAFT_VALIDITY_RECORDED, "warn", list.isEmpty(), d);
    }

    /** Result of {@link #correctResponseStage}: the issues (same instance when unchanged), the swaps and the mismatches left. */
    record StageCorrection(List<MatchedIssue> issues, List<Swap> swaps, List<Mismatch> mismatches) {
        record Swap(int issueNo, String from, String to) {}

        record Mismatch(int issueNo, String cardId, String inputStage, String cardStage, List<String> candidates) {}
    }

    /** Stage class of a card for the correction: "appeal" or "reply" (everything that is not appeal-stage). */
    static String stageClass(IssueCard card) {
        return isAppealStageCard(card) ? "appeal" : "reply";
    }

    /** True for an appeal-stage card: its STAGES contain order_appeal, or its title starts with "Appeal" / "APL-01". */
    static boolean isAppealStageCard(IssueCard card) {
        if (card == null) return false;
        if (card.stages() != null) {
            for (String s : card.stages()) {
                if (s != null && "order_appeal".equalsIgnoreCase(s.trim())) return true;
            }
        }
        String title = card.title() != null ? card.title().trim().toLowerCase(Locale.ROOT) : "";
        return title.startsWith("appeal") || title.matches("^apl[\\s_-]*0?1\\b.*");
    }

    /**
     * For each issue whose primary card's stage class (appeal / reply) differs from the one {@code stage} calls for
     * (appeal for {@link ResponseStage#APPEAL}; reply for reply, objection and representation), the candidate
     * siblings are the catalogue cards named in the primary card's NOT THIS IF rules and the matcher's alternates
     * that are of the right class. Exactly one candidate: it becomes the primary, the old primary the first
     * alternate, the status is kept and the issue gets the flag {@code "stage_corrected: <old> -> <new>"}. Several:
     * the candidates already the primary card of another issue of the notice are dropped, and exactly one left is
     * swapped in the same way; when several are still left, the one candidate whose own NOT THIS IF rules name the
     * current primary (a mutual sibling) is swapped in, if exactly one is. None, or still several: the card is kept and the issue gets {@code "stage_mismatch: <input stage> vs <card stage>"}.
     */
    static StageCorrection correctResponseStage(List<MatchedIssue> issues, ResponseStage stage, Map<String, IssueCard> cards) {
        List<StageCorrection.Swap> swaps = new ArrayList<>();
        List<StageCorrection.Mismatch> mismatches = new ArrayList<>();
        if (issues == null || stage == null || stage == ResponseStage.REVOCATION || cards == null || cards.isEmpty()) {
            return new StageCorrection(issues, swaps, mismatches);
        }
        boolean wantAppeal = stage == ResponseStage.APPEAL;
        String wantedClass = wantAppeal ? "appeal" : "reply";
        List<MatchedIssue> out = new ArrayList<>(issues.size());
        boolean changed = false;
        for (int idx = 0; idx < issues.size(); idx++) {
            MatchedIssue issue = issues.get(idx);
            String primary = issue.primaryCardId();
            IssueCard card = primary != null ? cards.get(primary) : null;
            if (card == null || isAppealStageCard(card) == wantAppeal) {
                out.add(issue);
                continue;
            }
            Set<String> candidates = new LinkedHashSet<>();
            for (String rule : card.notThisIf() != null ? card.notThisIf() : List.<String>of()) {
                if (rule == null) continue;
                for (String id : cards.keySet()) {
                    if (!id.equals(primary) && namesCard(rule, id)) candidates.add(id);
                }
            }
            for (String alt : issue.alternateCardIds()) {
                if (alt != null && !alt.equals(primary) && cards.containsKey(alt)) candidates.add(alt);
            }
            candidates.removeIf(id -> isAppealStageCard(cards.get(id)) != wantAppeal);
            if (candidates.size() > 1) {
                // tie-break: a sibling that is already the primary card of another issue of this notice answers that issue
                Set<String> primariesElsewhere = new HashSet<>();
                for (int j = 0; j < issues.size(); j++) {
                    if (j == idx) continue;
                    String p = (j < out.size() ? out.get(j) : issues.get(j)).primaryCardId();
                    if (p != null) primariesElsewhere.add(p);
                }
                List<String> free = candidates.stream().filter(id -> !primariesElsewhere.contains(id)).toList();
                if (free.size() == 1) candidates = new LinkedHashSet<>(free);
            }
            if (candidates.size() > 1) {
                // tie-break: a mutual sibling, whose own NOT THIS IF rules name the current primary card
                List<String> mutual = candidates.stream().filter(id -> namesInNotThisIf(cards.get(id), primary)).toList();
                if (mutual.size() == 1) candidates = new LinkedHashSet<>(mutual);
            }

            List<String> issueFlags = new ArrayList<>(issue.flags() != null ? issue.flags() : List.of());
            if (candidates.size() == 1) {
                String sibling = candidates.iterator().next();
                List<String> alternates = new ArrayList<>();
                alternates.add(primary);
                for (String alt : issue.alternateCardIds()) {
                    if (alternates.size() >= 2) break;   // the matcher keeps at most two alternates
                    if (alt != null && !alt.equals(sibling) && !alternates.contains(alt)) alternates.add(alt);
                }
                issueFlags.add(StageResolver.ISSUE_FLAG_STAGE_CORRECTED + ": " + primary + " -> " + sibling);
                out.add(new MatchedIssue(issue.issueNo(), issue.status(), issue.kind(), List.of(sibling), List.copyOf(alternates),
                        issue.why(), issue.notThisIfChecked(), issue.facts(), issue.noticeParas(), List.copyOf(issueFlags),
                        issue.clientFactsToConfirm(), issue.parentIssueNo()));
                swaps.add(new StageCorrection.Swap(issue.issueNo(), primary, sibling));
            } else {
                String cardClass = stageClass(card);
                issueFlags.add(StageResolver.ISSUE_FLAG_STAGE_MISMATCH + ": " + stage.label() + " vs " + cardClass);
                out.add(new MatchedIssue(issue.issueNo(), issue.status(), issue.kind(), issue.cardIds(), issue.alternateCardIds(),
                        issue.why(), issue.notThisIfChecked(), issue.facts(), issue.noticeParas(), List.copyOf(issueFlags),
                        issue.clientFactsToConfirm(), issue.parentIssueNo()));
                mismatches.add(new StageCorrection.Mismatch(issue.issueNo(), primary, stage.label(), cardClass, List.copyOf(candidates)));
            }
            changed = true;
        }
        return new StageCorrection(changed ? out : issues, swaps, mismatches);
    }

    /** True when one of the card's NOT THIS IF rules names {@code cardId}. */
    private static boolean namesInNotThisIf(IssueCard card, String cardId) {
        if (card == null || card.notThisIf() == null || cardId == null) return false;
        for (String rule : card.notThisIf()) {
            if (rule != null && namesCard(rule, cardId)) return true;
        }
        return false;
    }

    /** True when {@code text} names the card id as a whole token (NDK-22 is not named by "NDK-224"). */
    private static boolean namesCard(String text, String cardId) {
        return Pattern.compile("(?<![A-Za-z0-9])" + Pattern.quote(cardId) + "(?![A-Za-z0-9])").matcher(text).find();
    }

    /** Why Stage 1 gave no usable result (matcher fallback flags), or null when it did. */
    public static String matchingFailure(MatchingResult mr) {
        if (mr == null) return "issue matching returned no result";
        List<String> flags = mr.flags() != null ? mr.flags() : List.of();
        for (String f : List.of(IssueMatchingAgent.FLAG_COST_CAP, "matching_failed", "matching_parse_failed")) {
            if (flags.contains(f)) {
                List<String> missing = mr.missingOrDoubtful() != null ? mr.missingOrDoubtful() : List.of();
                String detail = missing.size() > 1 ? missing.get(1) : null;
                return "issue matching failed (" + f + ")" + (detail != null ? ": " + detail : "");
            }
        }
        return null;
    }

    /**
     * Runs the Stage 3 writer for one issue. When the writer fails (twice) or the per-notice budget refuses
     * the call, the issue gets the [[PARTNER]] placeholder and a block flag; no further call is made for it.
     * Returns null only when no writer is configured (the [[PENDING_AI]] marker stays).
     */
    private IssueAiOutput runIssueWriter(MatchedIssue issue, FilledTemplateResult ft, MatchingResult mr, String fullOcrText,
                                         String stage, UUID noticeId, boolean highStakes, List<String> notes,
                                         NoticeCallBudget budget, Set<String> flags, String partnerInstructions) {
        boolean partial = "partial".equalsIgnoreCase(issue.status());
        boolean usePartial = partial && partialDraftingAgent != null;
        if (!usePartial && newIssueDraftingAgent == null) {
            return null;
        }
        String agentKey = highStakes ? NoticeCallBudget.HIGH_STAKES : usePartial ? "partial_drafting" : "new_issue";
        String refusal = budget.refusalReason(agentKey);
        if (refusal != null) {
            notes.add("Issue #" + issue.issueNo() + ": not sent to the AI writer (" + refusal + "); left to the partner.");
            flags.add("block:ai_budget_exhausted");
            return NoticeCallBudget.isCallCountRefusal(refusal) ? IssueAiOutput.partnerPlaceholder(issue) : IssueAiOutput.costCapPlaceholder(issue);
        }
        int refusalsBefore = budget.budgetRefusals();
        List<String> writerNotes = new ArrayList<>();
        IssueAiOutput out = callIssueWriter(issue, ft, mr, fullOcrText, stage, noticeId, highStakes, writerNotes, budget, usePartial,
                partnerInstructions);
        if (out == null && budget.budgetRefusals() > refusalsBefore) {
            // the writer's own pre-call check refused the (first or retry) call: worst case over the cap
            String why = budget.lastRefusal();
            notes.add("Issue #" + issue.issueNo() + ": AI writer call not made (" + why + "); left to the partner.");
            flags.add("block:ai_budget_exhausted");
            return NoticeCallBudget.isCallCountRefusal(why) ? IssueAiOutput.partnerPlaceholder(issue) : IssueAiOutput.costCapPlaceholder(issue);
        }
        notes.addAll(writerNotes);
        if (out == null) {
            flags.add("block:ai_draft_failed");
            return IssueAiOutput.partnerPlaceholder(issue);
        }
        return out;
    }

    private IssueAiOutput callIssueWriter(MatchedIssue issue, FilledTemplateResult ft, MatchingResult mr, String fullOcrText,
                                          String stage, UUID noticeId, boolean highStakes, List<String> notes,
                                          NoticeCallBudget budget, boolean usePartial, String partnerInstructions) {
        boolean withInstructions = partnerInstructions != null && !partnerInstructions.isBlank();
        if (usePartial) {
            ReplyTemplate template = null;
            if (ft != null && ft.cardId() != null && !"NONE".equals(ft.templateId()) && !"MISSING_PERIOD".equals(ft.templateId())) {
                Object period = issue.facts() != null ? issue.facts().get("period") : null;
                template = templateFillService.selectTemplateForCardAndPeriod(ft.cardId(), period != null ? period.toString() : null);
            }
            PartialDraftingResult r = withInstructions
                    ? partialDraftingAgent.generatePartialDrafting(issue, mr.notice(), template, stage, noticeId, highStakes, budget,
                            partnerInstructions)
                    : partialDraftingAgent.generatePartialDrafting(issue, mr.notice(), template, stage, noticeId, highStakes, budget);
            if (r == null || r.sections() == null || r.sections().isEmpty()) {
                notes.add("Issue #" + issue.issueNo() + ": " + (highStakes ? "high-stakes" : "partial-drafting")
                        + " writer returned no usable output; left to the partner (write manually).");
                return null;
            }
            List<AiFragment> frags = new ArrayList<>();
            for (PartialSectionAddition a : r.sections()) {
                if (a.section() == 4 || a.section() == 5 || a.section() == 6) {
                    frags.add(new AiFragment(a.section(), a.afterBlock(), HtmlSanitizer.sanitize(a.html())));
                } else {
                    notes.add("Issue #" + issue.issueNo() + ": AI text for section " + a.section() + " ignored (writers may only add to 04/05/06).");
                }
            }
            // the partner note's "Written by" names the model tier that wrote the issue
            return new IssueAiOutput(issue, highStakes ? "high_stakes" : "partial", frags, nn(r.citations()), nn(r.documents()), r.summaryLine(), null,
                    r.model(), r.promptVersion(), r.assumedFacts());
        }

        if (!"none".equalsIgnoreCase(issue.status())) {
            notes.add("Issue #" + issue.issueNo() + " (" + issue.status() + "): no usable template, written by the new-issue writer.");
        }
        NewIssueDraftingResult r = withInstructions
                ? newIssueDraftingAgent.generateNewIssueDraft(issue, mr.notice(), fullOcrText, stage, noticeId, highStakes, budget,
                        partnerInstructions)
                : newIssueDraftingAgent.generateNewIssueDraft(issue, mr.notice(), fullOcrText, stage, noticeId, highStakes, budget);
        if (r == null) {
            notes.add("Issue #" + issue.issueNo() + ": " + (highStakes ? "high-stakes" : "new-issue")
                    + " writer returned no usable output; left to the partner (write manually).");
            return null;
        }
        List<AiFragment> frags = new ArrayList<>();
        if (r.section04Html() != null && !r.section04Html().isBlank()) frags.add(new AiFragment(4, null, HtmlSanitizer.sanitize(r.section04Html())));
        if (r.section05Html() != null && !r.section05Html().isBlank()) frags.add(new AiFragment(5, null, HtmlSanitizer.sanitize(r.section05Html())));
        if (r.section06Html() != null && !r.section06Html().isBlank()) frags.add(new AiFragment(6, null, HtmlSanitizer.sanitize(r.section06Html())));
        return new IssueAiOutput(issue, highStakes ? "high_stakes" : "new_issue", frags, nn(r.citations()), nn(r.documents()), r.summaryLine(),
                r.strengthNote(), r.model(), r.promptVersion(), r.assumedFacts());
    }

    /** Detail text of a citation beyond {@code matching.citations.max-per-issue} (never sent to IndianKanoon). */
    public static final String BEYOND_CITATION_LIMIT = "beyond per-issue citation limit";

    /** {@code matching.citations.max-per-issue} (env CITATIONS_MAX_PER_ISSUE); 0 = no limit. */
    int citationsMaxPerIssue() {
        if (properties == null || properties.getMatching() == null || properties.getMatching().getCitations() == null) {
            return AppProperties.Matching.Citations.DEFAULT_MAX_PER_ISSUE;
        }
        return Math.max(0, properties.getMatching().getCitations().getMaxPerIssue());
    }

    /** The citations the IndianKanoon check receives and the ones held back by the per-issue limit. */
    record CitationSplit(List<RawAiCitation> toCheck, List<VerifiedCitation> beyondLimit) {}

    /**
     * Applies the per-issue citation limit to CASE LAW only ({@link ReferenceClassifier}): for every issue the first
     * {@code limit} distinct cases are checked (statutes, notifications, circulars, advance rulings ... are never sent
     * and never count); a case cited beyond the limit by every issue
     * that cites it is kept in the text, marked NOT_CHECKED with details {@link #BEYOND_CITATION_LIMIT}, and never
     * sent to IndianKanoon. A case within the limit for one issue is checked once for all. High-stakes citations
     * ({@code extra}) are always checked.
     */
    static CitationSplit applyCitationLimit(List<IssueAiOutput> outputs, List<RawAiCitation> extra, int limit, List<String> notes) {
        Set<String> within = new LinkedHashSet<>();
        Map<String, RawAiCitation> beyond = new LinkedHashMap<>();
        for (IssueAiOutput o : outputs) {
            int cases = 0;
            List<String> held = new ArrayList<>();
            for (RawAiCitation c : CitationVerificationAgent.dedupeCitations(o.citations())) {
                // only case law is searched or counted; advance rulings and official references are listed, never sent
                if (!ReferenceClassifier.classify(c.caseName()).caseLaw()) continue;
                String id = CitationVerificationAgent.citationIdentity(c.caseName());
                if (limit <= 0 || cases < limit) {
                    cases++;
                    within.add(id);
                } else {
                    beyond.putIfAbsent(id, c);
                    held.add(c.caseName());
                }
            }
            if (!held.isEmpty() && notes != null) {
                notes.add("Issue #" + o.issue().issueNo() + ": " + held.size() + " citation(s) beyond the per-issue limit of " + limit
                        + " not sent to IndianKanoon (kept in the text, NOT_CHECKED): " + String.join("; ", held));
            }
        }
        List<RawAiCitation> extraCases = new ArrayList<>();
        for (RawAiCitation c : extra != null ? extra : List.<RawAiCitation>of()) {
            if (c != null && c.caseName() != null && ReferenceClassifier.classify(c.caseName()).caseLaw()) {
                within.add(CitationVerificationAgent.citationIdentity(c.caseName()));
                extraCases.add(c);
            }
        }
        List<RawAiCitation> toCheck = new ArrayList<>();
        List<VerifiedCitation> heldBack = new ArrayList<>();
        for (IssueAiOutput o : outputs) {
            for (RawAiCitation c : o.citations()) {
                if (c.caseName() != null && ReferenceClassifier.classify(c.caseName()).caseLaw()
                        && within.contains(CitationVerificationAgent.citationIdentity(c.caseName()))) {
                    toCheck.add(c);
                }
            }
        }
        toCheck.addAll(extraCases);
        for (RawAiCitation c : beyond.values()) {
            if (within.contains(CitationVerificationAgent.citationIdentity(c.caseName()))) continue;   // checked for another issue
            heldBack.add(new VerifiedCitation(c.caseName(), c.caseName(), c.citedFor(), CitationVerificationAgent.NOT_CHECKED,
                    null, null, 0.0, "flagged", BEYOND_CITATION_LIMIT, c.court(), c.year(), c.quotedText()));
        }
        return new CitationSplit(toCheck, heldBack);
    }

    private CitationVerificationResult verifyCitations(List<RawAiCitation> citations, UUID noticeId, NoticeCallBudget budget) {
        if (citations.isEmpty()) {
            return new CitationVerificationResult(Map.of("total", 0), List.of(), null, List.of());
        }
        if (citationVerificationAgent == null) {
            List<VerifiedCitation> notChecked = new ArrayList<>();
            for (RawAiCitation r : citations) {
                notChecked.add(new VerifiedCitation(r.caseName(), r.caseName(), r.citedFor(), CitationVerificationAgent.NOT_CHECKED,
                        null, null, 0.0, "flagged", "Citation checker not configured", r.court(), r.year(), r.quotedText()));
            }
            return new CitationVerificationResult(Map.of("total", notChecked.size(), "not_checked", notChecked.size()),
                    notChecked, null, List.of());
        }
        return citationVerificationAgent.verifyAiCitations(citations, noticeId, budget);
    }

    /** Adds an AI reference that is not case law (advance ruling / official reference) to {@code out}. */
    private static void addNonCase(List<DraftCitationReport.AiReference> out, RawAiCitation c, String source) {
        if (c == null || c.caseName() == null || c.caseName().isBlank()) return;
        ReferenceClassifier.Reference ref = ReferenceClassifier.classify(c.caseName());
        if (!ref.caseLaw()) out.add(new DraftCitationReport.AiReference(ref, source));
    }

    private static int intOf(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }

    private static String stripCitations(String html, Set<String> removedNames) {
        if (html == null) return null;
        String out = html;
        for (String name : removedNames) out = CitationVerificationAgent.removeCitationText(out, name);
        return out;
    }

    /**
     * Saves a new-issue writer output (issue with no card) to the learned library as a provisional entry and returns
     * the ai_issue_sections output with the entry's fields added (entry id, run, ground, section, amount, period,
     * stage, document type). Unchanged when nothing was saved (PRIVATE_SEED_DIR unset) or the save failed: the
     * library never affects the draft.
     */
    private Map<String, Object> recordLearned(IssueAiOutput o, Map<String, Object> outputJson, DraftingInput input, String documentType,
                                              String noticeType, String fullOcrText, UUID noticeId, MatchingResult mr,
                                              List<String> notes) {
        try {
            ResponseStage rs = StageResolver.resolve(documentType, fullOcrText);
            Object rawId = input != null && input.notice() != null ? input.notice().get("notice_id") : null;
            Map<String, Object> noticeFacts = new LinkedHashMap<>();
            if (input != null && input.clientLegalName() != null) noticeFacts.put("client_name", input.clientLegalName());
            if (input != null && input.registrationIdentifier() != null) noticeFacts.put("gstin", input.registrationIdentifier());
            if (mr != null && mr.notice() != null && mr.notice().noticeNumber() != null) noticeFacts.put("notice_number", mr.notice().noticeNumber());
            LearnedLibrary.RunContext run = new LearnedLibrary.RunContext(
                    rawId != null ? rawId.toString() : String.valueOf(noticeId),
                    documentType != null && !documentType.isBlank() ? documentType : "unknown",
                    rs != null ? rs.label() : noticeType, noticeType, noticeFacts);
            String provider = properties != null && properties.getLlm() != null ? properties.getLlm().providerForAgent(o.writer()) : null;
            String writer = (provider != null ? provider : "unknown") + ":" + (o.model() != null ? o.model() : "unknown");
            Optional<LearnedEntry> saved = learnedLibrary.record(run, o.issue(), outputJson, writer, o.promptVersion());
            if (saved.isEmpty()) return outputJson;
            LearnedEntry e = saved.get();
            Map<String, Object> out = new LinkedHashMap<>(outputJson);
            out.put(OUTPUT_LEARNED_ENTRY_ID, e.entryId());
            out.put(OUTPUT_LEARNED_SOURCE_RUN, e.sourceRun());
            out.put("learned_status", e.status());
            out.put("ground", e.ground());
            out.put("legal_section", e.legalSection());
            out.put("amount", e.amount());
            out.put("period", e.period());
            out.put("stage", e.stage());
            out.put("document_type", e.documentType());
            notes.add("Issue #" + o.issue().issueNo() + ": saved to the learned library as " + e.entryId()
                    + " (provisional; not shown to the matcher until approved).");
            return out;
        } catch (RuntimeException ex) {
            log.warn("learned library: issue #{} not saved ({})", o.issue().issueNo(), ex.getClass().getSimpleName());
            return outputJson;
        }
    }

    private static Map<String, Object> aiOutputJson(IssueAiOutput o, List<AiFragment> cleaned, List<VerifiedCitation> verified) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("writer", o.writer());
        List<Map<String, Object>> secs = new ArrayList<>();
        for (AiFragment f : cleaned) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("section", f.section());
            s.put("after_block", f.afterBlock());
            s.put("html", f.html());
            secs.add(s);
        }
        m.put("sections", secs);
        List<Map<String, Object>> cits = new ArrayList<>();
        for (RawAiCitation c : o.citations()) {
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("case", c.caseName());
            cm.put("court", c.court());
            cm.put("year", c.year());
            cm.put("quoted_text", c.quotedText());
            cm.put("cited_for", c.citedFor());
            verified.stream().filter(v -> Objects.equals(v.caseName(), c.caseName())).findFirst()
                    .ifPresent(v -> cm.put("check_status", v.status()));
            cits.add(cm);
        }
        m.put("citations", cits);
        m.put("documents", o.documents());
        m.put("summary_line", o.summaryLine());
        m.put("strength_note", o.strengthNote());
        List<Map<String, Object>> facts = new ArrayList<>();
        for (AssumedFact f : o.assumedFacts()) {
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("fact", f.fact());
            fm.put("sentence", f.sentence());
            facts.add(fm);
        }
        m.put("assumed_facts", facts);
        return m;
    }

    private static final Pattern MISSING_MARKER = Pattern.compile("\\[\\[MISSING: ([^\\]]+)\\]\\]");

    private static String renderCheckResults(List<DraftCheckResult> checkResults, AssembledReplyResult assemblyResult,
                                             List<String> sectionsHtml, Map<Integer, List<AssumedFact>> assumedFacts) {
        StringBuilder sb = new StringBuilder();
        sb.append("<p><strong>Code Quality Check Results & Flags:</strong></p><table>");
        sb.append("<tr><th>Check Name</th><th>Status</th><th>Severity</th><th>Details</th></tr>");
        for (DraftCheckResult cr : checkResults) {
            sb.append("<tr><td>").append(cr.checkName())
              .append("</td><td>").append(cr.passed() ? "PASS" : "FAIL")
              .append("</td><td>").append(cr.severity())
              .append("</td><td>").append(cr.details() != null ? HtmlSanitizer.sanitize(new TreeMap<>(cr.details()).toString()) : "")
              .append("</td></tr>");
        }
        sb.append("</table>");
        // every [[MISSING: x]] in the draft (code-built and AI-written), plus code markers such as stage templates;
        // de-duplicated by normalised key so "Date of Service" / "date_of_service_of_notice" are listed once,
        // in the wording of the first occurrence
        List<String> missing = new ArrayList<>();
        Matcher mm = MISSING_MARKER.matcher(String.join("\n", sectionsHtml));
        while (mm.find()) missing.add(mm.group(1));
        missing.addAll(assemblyResult.missingMarkers());
        appendMarkerList(sb, "Missing Data Markers", DraftTextCleanup.dedupeMarkers(missing), "block");
        // the facts the writers assumed: every [[CONFIRM: fact]] in the draft plus the writers' assumed_facts lists
        List<String> confirm = new ArrayList<>();
        for (String html : sectionsHtml) confirm.addAll(DraftTextCleanup.confirmMarkers(html));
        List<String> toConfirm = new ArrayList<>(DraftTextCleanup.dedupeMarkers(confirm));
        Set<String> seen = new HashSet<>();
        for (String c : toConfirm) seen.add(DraftTextCleanup.normaliseMarkerKey(c));
        if (assumedFacts != null) {
            for (Map.Entry<Integer, List<AssumedFact>> e : assumedFacts.entrySet()) {
                for (AssumedFact f : e.getValue()) {
                    if (f.fact() == null || !seen.add(DraftTextCleanup.normaliseMarkerKey(f.fact()))) continue;
                    toConfirm.add("Issue #" + e.getKey() + ": " + HtmlSanitizer.sanitize(f.fact()));
                }
            }
        }
        appendMarkerList(sb, "Facts to confirm with the client", toConfirm, "warn");
        appendMarkerList(sb, "Pending AI Markers", assemblyResult.pendingAiMarkers(), "block");
        return sb.toString();
    }

    private static void appendMarkerList(StringBuilder sb, String label, List<String> markers, String severity) {
        if (markers == null || markers.isEmpty()) {
            sb.append("<p><strong>").append(label).append(":</strong> None</p>");
            return;
        }
        sb.append("<p><strong>").append(label).append(":</strong></p><ul>");
        for (String m : markers) sb.append("<li>").append(m).append(" (severity: ").append(severity).append(")</li>");
        sb.append("</ul>");
    }

    /** Runs the issue_matches inserts in a transaction with the tenant set; absent in narrow unit tests. */
    private org.springframework.transaction.support.TransactionTemplate tx;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setTransactionTemplate(org.springframework.transaction.support.TransactionTemplate tx) {
        this.tx = tx;
    }

    /**
     * Stores the matcher's result per issue ({@link IssueMatchStore}) in one short transaction with
     * {@code app.current_tenant} set inside it (issue_matches is row-level secured). The draft id of the run in progress
     * is stored too. Returns null when stored, else the reason; a failure never stops the draft. The website's draft run
     * stores the restored records with the draft instead ({@code V7DraftRunner}); this method is for callers without one.
     */
    String persistIssueMatches(UUID tenantId, UUID noticeId, List<MatchedIssue> issues) {
        if (jdbc == null || tenantId == null || noticeId == null || issues == null || issues.isEmpty()) return null;
        DraftRunContext run = DraftRunContext.current();
        UUID draftId = run != null ? run.draftId() : null;
        List<IssueMatchRecord> records = issueMatchRecords(issues, Map.of());
        java.util.function.Supplier<String> work = () -> {
            jdbc.queryForObject("SELECT set_config('app.current_tenant', :tid, true)",
                    Map.of("tid", tenantId.toString()), String.class);
            return IssueMatchStore.saveInSavepoint(jdbc, objectMapper, tenantId, noticeId, draftId, records);
        };
        try {
            return tx != null ? tx.execute(status -> work.get()) : work.get();
        } catch (Exception e) {
            log.error("Failed to persist issue_matches for notice {} (the draft continues): {}", noticeId, e.getMessage());
            return e.getMessage();
        }
    }

    /** The transaction template the issue_matches writes use (null in narrow unit tests). */
    public org.springframework.transaction.support.TransactionTemplate transactionTemplate() {
        return tx;
    }

    /**
     * Saves the Stage 3 AI output rows. Called by DraftingWorkflow after the draft row insert, inside the
     * same transaction (same pattern as draft_flags). Errors propagate so the transaction rolls back.
     */
    public void persistAiIssueSections(UUID tenantId, UUID noticeId, UUID draftId, List<AiIssueSectionRecord> records) {
        if (jdbc == null || records == null || records.isEmpty()) return;
        String sql = """
                INSERT INTO ai_issue_sections (tenant_id, notice_id, draft_id, issue_no, model, prompt_version, output, status,
                                               entry_id, source_run)
                VALUES (:tenantId, :noticeId, :draftId, :issueNo, :model, :pv, CAST(:output AS JSONB), :status, :entryId, :sourceRun)
                """;
        for (AiIssueSectionRecord r : records) {
            try {
                jdbc.update(sql, new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("noticeId", noticeId)
                        .addValue("draftId", draftId)
                        .addValue("issueNo", r.issueNo())
                        .addValue("model", r.model())
                        .addValue("pv", r.promptVersion())
                        .addValue("output", objectMapper.writeValueAsString(r.outputJson()))
                        .addValue("status", r.status())
                        .addValue("entryId", outputText(r.outputJson(), OUTPUT_LEARNED_ENTRY_ID))
                        .addValue("sourceRun", outputText(r.outputJson(), OUTPUT_LEARNED_SOURCE_RUN)));
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("Failed to serialise ai_issue_sections output for issue #" + r.issueNo(), e);
            }
        }
    }

    private static String outputText(Map<String, Object> output, String key) {
        Object v = output != null ? output.get(key) : null;
        return v != null ? v.toString() : null;
    }

    private static <T> List<T> nn(List<T> l) {
        return l != null ? l : List.of();
    }
}
