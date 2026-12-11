package com.noticedesk.api.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.model.matching.IssueCard;
import com.noticedesk.api.service.llm.ApiUsageLogService;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.service.llm.LlmFatalException;
import com.noticedesk.api.service.llm.LlmProvider;
import com.noticedesk.api.service.llm.LlmResponse;
import com.noticedesk.api.service.llm.NoticeCallBudget;
import com.noticedesk.api.service.matching.CardShortlister;
import com.noticedesk.api.service.matching.CatalogueService;
import com.noticedesk.api.service.matching.StageResolver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class IssueMatchingAgent {

    private final LlmFactory llmFactory;
    private final CatalogueService catalogueService;
    private final ApiUsageLogService apiUsageLogService;
    private final AppProperties properties;
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    /** AI title pass of the shortlist; null (tests, or not wired) shortlists by labels only. */
    private ShortlistTitleAgent shortlistTitleAgent;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setShortlistTitleAgent(ShortlistTitleAgent shortlistTitleAgent) {
        this.shortlistTitleAgent = shortlistTitleAgent;
    }

    public record MatchedNoticeInfo(
            String noticeNumber,
            String din,
            String issueDate,
            String replyDueDate,
            String financialYear,
            String taxPeriod,
            Double totalDemandAmount,
            String authority,
            String gstin
    ) {
        /** A notice block without the noticee's GSTIN (output before the {@code gstin} field). */
        public MatchedNoticeInfo(String noticeNumber, String din, String issueDate, String replyDueDate, String financialYear,
                                 String taxPeriod, Double totalDemandAmount, String authority) {
            this(noticeNumber, din, issueDate, replyDueDate, financialYear, taxPeriod, totalDemandAmount, authority, null);
        }

        /** The same block with the financial year, authority and GSTIN set by code after matching. */
        public MatchedNoticeInfo withHeaderFacts(String newFinancialYear, String newAuthority, String newGstin) {
            return new MatchedNoticeInfo(noticeNumber, din, issueDate, replyDueDate, newFinancialYear, taxPeriod,
                    totalDemandAmount, newAuthority, newGstin);
        }

        /** The same block with the total demand set by code (checked against the notice's demand clauses). */
        public MatchedNoticeInfo withTotalDemandAmount(Double newTotal) {
            return new MatchedNoticeInfo(noticeNumber, din, issueDate, replyDueDate, financialYear, taxPeriod,
                    newTotal, authority, gstin);
        }
    }

    /** Issue kind (v3): a ground of demand or action stated by the department. */
    public static final String KIND_DEMAND = "demand";
    /** Issue kind (v3): a procedural / jurisdictional / limitation / form defect visible in the document itself. */
    public static final String KIND_DEFECT = "defect";
    /**
     * Issue kind (v3.4): interest or penalty consequential to a demand ground of the same notice that has a dedicated
     * catalogue card of its own; {@code parentIssueNo} names the demand issue it rides on. Downstream (template fill,
     * assembly, writers) treats it exactly like a demand issue.
     */
    public static final String KIND_CONSEQUENTIAL = "consequential";

    /**
     * One matched issue. {@code cardIds} holds ONLY the primary card (one element, or empty for status
     * {@code none}), so template fill and every downstream consumer read it unchanged; the matcher's other
     * plausible cards are in {@code alternateCardIds} (at most two, never the primary). {@code kind} is
     * {@link #KIND_DEMAND} (default, every v1 / v2 issue), {@link #KIND_DEFECT} (v3 visible-defect ground) or
     * {@link #KIND_CONSEQUENTIAL} (v3.4 interest / penalty with its own card). {@code clientFactsToConfirm} (v3.2)
     * holds the primary card's CLIENT facts the notice does not evidence, in the card's words, for the partner to
     * confirm with the client; empty before v3.2 and for status none. {@code parentIssueNo} (v3.4) is the
     * {@code issue_no} of the demand issue a consequential issue rides on; null for every other issue and before v3.4.
     * {@code candidates} and {@code decidingFacts} (v4) are set only for status {@value #STATUS_UNSURE}: the 2 or 3 shown
     * cards that plausibly fit (most likely first, each with its one-line reason) and the questions whose answer from the
     * client's file settles the choice; such an issue has no primary card. Empty for every other status.
     */
    public record MatchedIssue(
            int issueNo,
            String status,
            String kind,
            List<String> cardIds,
            List<String> alternateCardIds,
            String why,
            List<String> notThisIfChecked,
            Map<String, Object> facts,
            List<String> noticeParas,
            List<String> flags,
            List<String> clientFactsToConfirm,
            Integer parentIssueNo,
            List<UnsureCandidate> candidates,
            List<String> decidingFacts
    ) {
        public MatchedIssue {
            if (alternateCardIds == null) alternateCardIds = List.of();
            if (clientFactsToConfirm == null) clientFactsToConfirm = List.of();
            if (candidates == null) candidates = List.of();
            if (decidingFacts == null) decidingFacts = List.of();
            kind = normalizeKind(kind);
        }

        /** An issue without unsure candidates (the v3.4 to v3.7 shape; every status but unsure). */
        public MatchedIssue(int issueNo, String status, String kind, List<String> cardIds, List<String> alternateCardIds, String why,
                            List<String> notThisIfChecked, Map<String, Object> facts, List<String> noticeParas, List<String> flags,
                            List<String> clientFactsToConfirm, Integer parentIssueNo) {
            this(issueNo, status, kind, cardIds, alternateCardIds, why, notThisIfChecked, facts, noticeParas, flags,
                    clientFactsToConfirm, parentIssueNo, List.of(), List.of());
        }

        /** An issue with client facts but no parent (the v3.2 / v3.3 shape). */
        public MatchedIssue(int issueNo, String status, String kind, List<String> cardIds, List<String> alternateCardIds, String why,
                            List<String> notThisIfChecked, Map<String, Object> facts, List<String> noticeParas, List<String> flags,
                            List<String> clientFactsToConfirm) {
            this(issueNo, status, kind, cardIds, alternateCardIds, why, notThisIfChecked, facts, noticeParas, flags, clientFactsToConfirm, null);
        }

        /** An issue with a kind and alternates but no client facts (the v3 / v3.1 shape). */
        public MatchedIssue(int issueNo, String status, String kind, List<String> cardIds, List<String> alternateCardIds, String why,
                            List<String> notThisIfChecked, Map<String, Object> facts, List<String> noticeParas, List<String> flags) {
            this(issueNo, status, kind, cardIds, alternateCardIds, why, notThisIfChecked, facts, noticeParas, flags, List.of());
        }

        /** An issue of kind {@code demand} with alternates (the v2 shape). */
        public MatchedIssue(int issueNo, String status, List<String> cardIds, List<String> alternateCardIds, String why,
                            List<String> notThisIfChecked, Map<String, Object> facts, List<String> noticeParas, List<String> flags) {
            this(issueNo, status, KIND_DEMAND, cardIds, alternateCardIds, why, notThisIfChecked, facts, noticeParas, flags);
        }

        /** An issue of kind {@code demand} without alternates (the v1 shape). */
        public MatchedIssue(int issueNo, String status, List<String> cardIds, String why, List<String> notThisIfChecked,
                            Map<String, Object> facts, List<String> noticeParas, List<String> flags) {
            this(issueNo, status, KIND_DEMAND, cardIds, List.of(), why, notThisIfChecked, facts, noticeParas, flags);
        }

        /** The primary card id, or null for an issue without one. */
        public String primaryCardId() {
            return cardIds == null || cardIds.isEmpty() ? null : cardIds.get(0);
        }

        /** True for a visible-defect ground (kind {@code defect}). */
        public boolean isDefect() {
            return KIND_DEFECT.equals(kind);
        }

        /** True for a consequential interest / penalty ground with its own card (kind {@code consequential}, v3.4). */
        public boolean isConsequential() {
            return KIND_CONSEQUENTIAL.equals(kind);
        }

        /** The same issue with another facts map (the template variable step merges extracted values in). */
        public MatchedIssue withFacts(Map<String, Object> newFacts) {
            return new MatchedIssue(issueNo, status, kind, cardIds, alternateCardIds, why, notThisIfChecked,
                    newFacts != null ? newFacts : Map.of(), noticeParas, flags, clientFactsToConfirm, parentIssueNo, candidates,
                    decidingFacts);
        }

        /** True for an issue the matcher could not decide between two or three shown cards (status unsure, v4). */
        public boolean isUnsure() {
            return STATUS_UNSURE.equalsIgnoreCase(status);
        }

        /** The same issue with other flags (everything else kept, unsure candidates included). */
        public MatchedIssue withFlags(List<String> newFlags) {
            return new MatchedIssue(issueNo, status, kind, cardIds, alternateCardIds, why, notThisIfChecked, facts, noticeParas,
                    newFlags != null ? List.copyOf(newFlags) : List.of(), clientFactsToConfirm, parentIssueNo, candidates, decidingFacts);
        }

        /** The same issue renumbered (the code defect merge), unsure candidates kept. */
        public MatchedIssue withNumbers(int newIssueNo, Integer newParentIssueNo) {
            return new MatchedIssue(newIssueNo, status, kind, cardIds, alternateCardIds, why, notThisIfChecked, facts, noticeParas,
                    flags, clientFactsToConfirm, newParentIssueNo, candidates, decidingFacts);
        }

        /** The same unsure issue with other candidates (the validity gate marks a candidate whose ready draft is not valid). */
        public MatchedIssue withCandidates(List<UnsureCandidate> newCandidates) {
            return new MatchedIssue(issueNo, status, kind, cardIds, alternateCardIds, why, notThisIfChecked, facts, noticeParas,
                    flags, clientFactsToConfirm, parentIssueNo, newCandidates, decidingFacts);
        }

        /** The candidate card ids of an unsure issue, in order. */
        public List<String> candidateIds() {
            List<String> out = new ArrayList<>();
            for (UnsureCandidate c : candidates) out.add(c.cardId());
            return out;
        }
    }

    /**
     * One candidate of an unsure issue (v4): a shown card that plausibly fits, the matcher's one-line reason, and, when
     * code found the card's ready draft outside its validity for the notice, why ({@code readyDraftNotValid}, else null).
     */
    public record UnsureCandidate(String cardId, String reason, String readyDraftNotValid) {
        public UnsureCandidate {
            reason = reason == null ? "" : reason.trim();
        }

        /** True when the candidate can be used: its ready draft (if it has one) is valid for the notice. */
        public boolean usable() {
            return readyDraftNotValid == null || readyDraftNotValid.isBlank();
        }

        public UnsureCandidate withReadyDraftNotValid(String why) {
            return new UnsureCandidate(cardId, reason, why);
        }
    }

    /** Match status: every DECISIVE fact of the chosen card is stated in the notice. */
    public static final String STATUS_FULL = "full";
    /** Match status: the chosen card fits part of the ground. */
    public static final String STATUS_PARTIAL = "partial";
    /** Match status: no card fits the ground. */
    public static final String STATUS_NONE = "none";
    /**
     * Match status (v4): two or three shown cards plausibly fit and the notice does not state the fact that decides between
     * them. No primary card; the candidates and the deciding facts are returned for a CA to choose. Never written.
     */
    public static final String STATUS_UNSURE = "unsure";
    /** The statuses the matcher may answer (prompt v4). */
    public static final Set<String> MATCHER_STATUSES = Set.of(STATUS_FULL, STATUS_PARTIAL, STATUS_NONE, STATUS_UNSURE);
    /** Most candidates kept for an unsure issue; any beyond are dropped. */
    static final int MAX_CANDIDATES = 3;
    /**
     * Issue flag ("unknown_status: &lt;raw&gt;"): the model answered a status that is none of {@link #MATCHER_STATUSES}; the
     * issue is read as unsure when it names at least two shown cards, else as none.
     */
    public static final String FLAG_UNKNOWN_STATUS = "unknown_status";
    /** Issue flag ("unsure_candidate_not_shown: NDK-xxx"): an unsure candidate the call did not show; it is dropped. */
    public static final String FLAG_CANDIDATE_NOT_SHOWN = "unsure_candidate_not_shown";
    /**
     * Issue flag ("reduced_from_unsure: &lt;why&gt;"): an unsure answer left with fewer than two usable candidates; one left
     * makes it partial on that card (written by the partial writer), none makes it none.
     */
    public static final String FLAG_REDUCED_FROM_UNSURE = "reduced_from_unsure";
    /** Issue flag (informational): an unsure answer that named no deciding fact. */
    public static final String FLAG_UNSURE_WITHOUT_DECIDING_FACTS = "unsure_without_deciding_facts";

    /**
     * {@code defect} for "defect" and {@code consequential} for "consequential" (any case, trimmed); everything else
     * (null, blank, "demand", unknown) is {@code demand}.
     */
    static String normalizeKind(String kind) {
        if (kind == null) return KIND_DEMAND;
        String k = kind.trim();
        if (KIND_DEFECT.equalsIgnoreCase(k)) return KIND_DEFECT;
        if (KIND_CONSEQUENTIAL.equalsIgnoreCase(k)) return KIND_CONSEQUENTIAL;
        return KIND_DEMAND;
    }

    /** One entry of the v3.4 {@code defect_checks} object: {@code result} is ok, defect or cannot test; {@code basis} cites the text. */
    public record DefectCheck(String result, String basis) {
        public DefectCheck {
            result = result == null ? "" : result.trim().toLowerCase(Locale.ROOT);
            basis = basis == null ? "" : basis.trim();
        }

        /** True when the model reported this check as a visible defect. */
        public boolean isDefect() {
            return DEFECT_CHECK_RESULT_DEFECT.equals(result);
        }
    }

    /** The {@code result} value of a {@link DefectCheck} that found a defect. */
    public static final String DEFECT_CHECK_RESULT_DEFECT = "defect";

    /** The ten mandatory {@code defect_checks} entries of prompt v3.4, in the prompt's order. */
    public static final List<String> DEFECT_CHECK_NAMES = List.of(
            "din_rfn", "signature", "limitation", "premature_74", "drc01a_missing",
            "hearing", "reply_time", "officer", "recovery_without_demand", "non_speaking");

    /** Paragraph stance (v3.5): a factual recital the taxpayer does not dispute (jurisdiction, dates, returns filed, notice received). */
    public static final String STANCE_ADMITTED = "admitted";
    /** Paragraph stance (v3.5): an allegation or proposed demand the taxpayer disputes. */
    public static final String STANCE_DENIED = "denied";
    /** Paragraph stance (v3.5): a correct factual statement that needs context (e.g. the payment was made under protest). */
    public static final String STANCE_EXPLAINED = "explained";
    /** Paragraph stance (v3.5): closing formalities (reply time, hearing offer, ex-parte warning). */
    public static final String STANCE_NOT_APPLICABLE = "not_applicable";
    /** The four {@code para_stance} values of prompt v3.5. */
    public static final Set<String> PARA_STANCES = Set.of(STANCE_ADMITTED, STANCE_DENIED, STANCE_EXPLAINED, STANCE_NOT_APPLICABLE);

    /**
     * The matcher's result. {@code defectChecks} (v3.4) is the model's {@code defect_checks} object in its own order,
     * empty before v3.4 and when the object is absent; it is reported, never stored. {@code paraStance} (v3.5) maps
     * each {@code para_map} key to one of {@link #PARA_STANCES}; empty before v3.5 and when the object is absent, in
     * which case the para-wise reply keeps its earlier wording. {@code shortlist} records the catalogue cards the
     * prompt carried and how code chose them; null when the whole catalogue was rendered without a shortlist (feature
     * off) and for results not made by the agent.
     */
    public record MatchingResult(
            MatchedNoticeInfo notice,
            List<MatchedIssue> issues,
            Map<String, List<Integer>> paraMap,
            List<String> missingOrDoubtful,
            List<String> flags,
            String catalogueHash,
            int inputTokens,
            int outputTokens,
            int cacheReadTokens,
            int cacheWriteTokens,
            Map<String, DefectCheck> defectChecks,
            Map<String, String> paraStance,
            CardShortlister.Shortlist shortlist,
            com.noticedesk.api.service.matching.MatchingTelemetry telemetry
    ) {
        public MatchingResult {
            if (defectChecks == null) defectChecks = Map.of();
            if (paraStance == null) paraStance = Map.of();
        }

        /** A result without the matching telemetry (results not made by the agent's call, tests). */
        public MatchingResult(MatchedNoticeInfo notice, List<MatchedIssue> issues, Map<String, List<Integer>> paraMap,
                              List<String> missingOrDoubtful, List<String> flags, String catalogueHash,
                              int inputTokens, int outputTokens, int cacheReadTokens, int cacheWriteTokens,
                              Map<String, DefectCheck> defectChecks, Map<String, String> paraStance, CardShortlister.Shortlist shortlist) {
            this(notice, issues, paraMap, missingOrDoubtful, flags, catalogueHash, inputTokens, outputTokens,
                    cacheReadTokens, cacheWriteTokens, defectChecks, paraStance, shortlist, null);
        }

        /** The same result with the matching step's measurements (Guardrail 4). */
        public MatchingResult withTelemetry(com.noticedesk.api.service.matching.MatchingTelemetry newTelemetry) {
            return new MatchingResult(notice, issues, paraMap, missingOrDoubtful, flags, catalogueHash, inputTokens,
                    outputTokens, cacheReadTokens, cacheWriteTokens, defectChecks, paraStance, shortlist, newTelemetry);
        }

        /** A result without a shortlist record (the v3.5 shape). */
        public MatchingResult(MatchedNoticeInfo notice, List<MatchedIssue> issues, Map<String, List<Integer>> paraMap,
                              List<String> missingOrDoubtful, List<String> flags, String catalogueHash,
                              int inputTokens, int outputTokens, int cacheReadTokens, int cacheWriteTokens,
                              Map<String, DefectCheck> defectChecks, Map<String, String> paraStance) {
            this(notice, issues, paraMap, missingOrDoubtful, flags, catalogueHash, inputTokens, outputTokens,
                    cacheReadTokens, cacheWriteTokens, defectChecks, paraStance, null);
        }

        /** A result without the v3.5 paragraph stances (the v3.4 shape). */
        public MatchingResult(MatchedNoticeInfo notice, List<MatchedIssue> issues, Map<String, List<Integer>> paraMap,
                              List<String> missingOrDoubtful, List<String> flags, String catalogueHash,
                              int inputTokens, int outputTokens, int cacheReadTokens, int cacheWriteTokens,
                              Map<String, DefectCheck> defectChecks) {
            this(notice, issues, paraMap, missingOrDoubtful, flags, catalogueHash, inputTokens, outputTokens,
                    cacheReadTokens, cacheWriteTokens, defectChecks, Map.of());
        }

        /** A result without the v3.4 defect checks (the v1 to v3.3 shape). */
        public MatchingResult(MatchedNoticeInfo notice, List<MatchedIssue> issues, Map<String, List<Integer>> paraMap,
                              List<String> missingOrDoubtful, List<String> flags, String catalogueHash,
                              int inputTokens, int outputTokens, int cacheReadTokens, int cacheWriteTokens) {
            this(notice, issues, paraMap, missingOrDoubtful, flags, catalogueHash, inputTokens, outputTokens,
                    cacheReadTokens, cacheWriteTokens, Map.of(), Map.of());
        }

        /** The same result with other issues (the template variable step merges extracted values into the facts). */
        public MatchingResult withIssues(List<MatchedIssue> newIssues) {
            return new MatchingResult(notice, newIssues, paraMap, missingOrDoubtful, flags, catalogueHash, inputTokens,
                    outputTokens, cacheReadTokens, cacheWriteTokens, defectChecks, paraStance, shortlist, telemetry);
        }

        /** The same result with another notice block (header facts set by code after matching). */
        public MatchingResult withNotice(MatchedNoticeInfo newNotice) {
            return new MatchingResult(newNotice, issues, paraMap, missingOrDoubtful, flags, catalogueHash, inputTokens,
                    outputTokens, cacheReadTokens, cacheWriteTokens, defectChecks, paraStance, shortlist, telemetry);
        }

        /** The same result with other issues and paragraph map (the code defect merge renumbers the issues). */
        public MatchingResult withIssues(List<MatchedIssue> newIssues, Map<String, List<Integer>> newParaMap) {
            return new MatchingResult(notice, newIssues, newParaMap, missingOrDoubtful, flags, catalogueHash, inputTokens,
                    outputTokens, cacheReadTokens, cacheWriteTokens, defectChecks, paraStance, shortlist, telemetry);
        }
    }

    /**
     * Loads the UNTRUNCATED full OCR text of the notice document directly from the database
     * (table documents_inbox.ocr_text linked via notice_id -> source_inbox_id, or documents.extracted_text).
     */
    public String loadFullOcrTextFromDb(UUID noticeId) {
        if (jdbc == null || noticeId == null) {
            return "";
        }
        String sql = """
                SELECT COALESCE(ib.ocr_text, doc.extracted_text, '') AS full_text
                FROM notices n
                LEFT JOIN documents_inbox ib ON ib.inbox_id = n.source_inbox_id
                LEFT JOIN documents doc ON doc.matter_id = n.matter_id
                WHERE n.notice_id = CAST(:nid AS UUID)
                LIMIT 1
                """;
        List<String> rows = jdbc.query(sql, Map.of("nid", noticeId.toString()), (rs, rowNum) -> rs.getString("full_text"));
        return rows.isEmpty() ? "" : rows.get(0);
    }

    /**
     * Runs issue matching using Anthropic Sonnet (or configured LLM_MODEL_MATCHING model).
     */
    public MatchingResult matchNotice(UUID noticeId, String noticeType, UUID tenantId) {
        String fullOcrText = loadFullOcrTextFromDb(noticeId);
        return matchNoticeWithOcrText(fullOcrText, noticeType, tenantId, noticeId);
    }

    public MatchingResult matchNoticeWithOcrText(String fullOcrText, String noticeType, UUID tenantId, UUID noticeId) {
        return matchNoticeWithOcrText(fullOcrText, noticeType, tenantId, noticeId, null);
    }

    /** Flag of a result whose call was refused by the notice's cost cap (no call was made for that attempt). */
    public static final String FLAG_COST_CAP = "matching_cost_cap";

    /**
     * Version of the live matching prompt (v3.7: the shortlist is chosen by label scoring plus an AI title pass, cards
     * carry no KEYWORDS line, and the siblings named by NOT THIS IF rules but not shown are listed by title only: such
     * a card may be an alternate or make the status partial / none, never be the primary of a full match; v3.6: the catalogue in the prompt is a code shortlist for the notice; a
     * ground no shown card fits is status none, never a forced fit; v3.5: a {@code para_stance} object gives every {@code para_map} paragraph
     * one of admitted / denied / explained / not_applicable, so the para-wise reply no longer denies factual
     * recitals; v3.4: a mandatory ten-item {@code defect_checks} object replaces the
     * free-form defect scan, one defect ground per "defect" result; consequential interest / penalty with a dedicated
     * card becomes its own {@code consequential} issue with {@code parent_issue_no}; v3.3: a card's stage is tested
     * against the RESPONSE the input document calls for, per an input-document to response-stage table, never
     * against the input document's own name;
     * v3.2: status decided on notice-visible DECISIVE facts only, the card's CLIENT facts returned as
     * {@code client_facts_to_confirm}, an untestable NOT THIS IF rule no longer lowers the status; v3.1: boundary
     * lines and {@code not_this_if_checked} written only for the chosen cards, {@code why} capped at 60 words of
     * prose, DIN/signature and proper-officer guards; v3 added visible-defect issues with {@code kind}, written
     * date-boundary checks and partial must cite the missing DECISIVE fact; v2 added one primary card + alternates
     * and grounds-first splitting).
     */
    public static final String PROMPT_VERSION = "issue_matching_v3_7";
    /** Prompt resource under {@code prompts/} ({@code issue_matching_v3.md} is edited in place for the v3.x versions). */
    public static final String PROMPT_FILE = "issue_matching_v3";
    /**
     * Version of the v4 prompt (the default, {@code matching.prompt}): the passages that forced a pick between sibling
     * cards are replaced by status {@value #STATUS_UNSURE} (2 or 3 candidates with a reason each and the deciding facts as
     * questions for a CA, no primary card) whenever the fact that decides between them is not in the notice; full needs
     * every DECISIVE fact of the chosen card stated in the notice; no card is preferred for being first, more general or
     * more specific. The user message also carries the objections the code counted in the notice.
     */
    public static final String PROMPT_VERSION_V4 = "issue_matching_v4_0";
    /** Prompt resource of v4 under {@code prompts/}. */
    public static final String PROMPT_FILE_V4 = "issue_matching_v4";

    /**
     * The prompt file in use: {@code matching.prompt} (env MATCHING_PROMPT) when it names v3 or v4, else v4 (the default).
     */
    public String promptFile() {
        String configured = properties != null && properties.getMatching() != null ? properties.getMatching().getPrompt() : null;
        String c = configured == null ? "" : configured.trim().toLowerCase(Locale.ROOT).replaceAll("\\.md$", "");
        if (c.equals(PROMPT_FILE) || c.equals("v3")) return PROMPT_FILE;
        if (!c.isEmpty() && !c.equals(PROMPT_FILE_V4) && !c.equals("v4")) {
            log.warn("matching.prompt '{}' is neither {} nor {}: {} is used", configured, PROMPT_FILE, PROMPT_FILE_V4, PROMPT_FILE_V4);
        }
        return PROMPT_FILE_V4;
    }

    /** The version of the prompt in use ({@link #PROMPT_VERSION} for v3, {@link #PROMPT_VERSION_V4} for v4). */
    public String promptVersion() {
        return PROMPT_FILE.equals(promptFile()) ? PROMPT_VERSION : PROMPT_VERSION_V4;
    }

    /** True when the v4 prompt is in use (unsure answers, the objections block in the user message). */
    boolean v4() {
        return PROMPT_FILE_V4.equals(promptFile());
    }

    /** The instruction line under the objections block of the user message (v4). */
    public static final String OBJECTIONS_INSTRUCTION = "Every listed objection must be accounted for by an issue (name its label or"
            + " paragraphs in that issue's notice_paras or why), including consequential demands such as interest, penalty and late"
            + " fee clauses, which may be grouped into one `consequential` issue per kind when the notice treats them together.";

    /**
     * The objections the code counted in the notice ({@link com.noticedesk.api.service.matching.NoticeObjections}) as a short
     * block for the user message: one line per objection with its label as written, its paragraphs, its heading and its
     * amounts by kind, then {@link #OBJECTIONS_INSTRUCTION}. Empty when the code counted nothing (the block is then omitted).
     */
    public static String objectionsBlock(com.noticedesk.api.service.matching.NoticeObjections.Reading reading) {
        if (reading == null || !reading.found()) return "";
        StringBuilder sb = new StringBuilder("OBJECTIONS COUNTED BY CODE IN THIS NOTICE (").append(reading.objections().size()).append("):\n");
        for (com.noticedesk.api.service.matching.NoticeObjections.Objection o : reading.objections()) {
            sb.append("- ").append(o.label());
            if (!o.paras().isEmpty()) sb.append(" | ").append(o.parasText());
            if (o.title() != null && !o.title().isBlank()) sb.append(" | \"").append(o.title().replaceAll("\\s+", " ").trim()).append('"');
            sb.append(" | ").append(o.amountsText()).append('\n');
        }
        return sb.append(OBJECTIONS_INSTRUCTION).toString();
    }

    /** Issue flag: the primary card id is not in the active catalogue (the issue is downgraded to {@code none}). */
    public static final String FLAG_UNKNOWN_CARD_ID = "unknown_card_id";
    /**
     * Issue flag ("card_not_shown: NDK-xxx"): the matcher chose a primary card that was not in the shortlist sent in that
     * call (or, with the shortlist off, not in the catalogue). The issue is downgraded to {@code none} and the rejected id
     * is kept after the colon (stored in issue_matches.rejected_card_id). No retry call is made.
     */
    public static final String FLAG_CARD_NOT_SHOWN = "card_not_shown";

    /**
     * The card ids the matching call showed the model: the shortlist's full cards and its titles-only siblings (the
     * prompt names those by title and allows them as alternates), or the whole catalogue when no shortlist narrower than
     * the catalogue was rendered (shortlist off, or level full).
     */
    static Set<String> shownCardIds(CardShortlister.Shortlist shortlist, Set<String> catalogueIds) {
        if (shortlist == null || shortlist.isFull()) return catalogueIds;
        Set<String> shown = new HashSet<>(shortlist.cardIds());
        shown.addAll(shortlist.titlesOnlyIds());
        return shown;
    }

    /** The card id a {@link #FLAG_CARD_NOT_SHOWN} issue flag names, or null when the flag list has none. */
    public static String rejectedCardId(List<String> flags) {
        for (String f : flags != null ? flags : List.<String>of()) {
            if (f != null && f.startsWith(FLAG_CARD_NOT_SHOWN + ":")) return f.substring(FLAG_CARD_NOT_SHOWN.length() + 1).trim();
        }
        return null;
    }

    /** Issue flag: status full / partial returned without a primary card (prompt self-check 3). */
    public static final String FLAG_HEDGED = "hedged";
    /** Issue flag (informational): a visible-defect ground (kind {@code defect}) that no catalogue card covers (status {@code none}). */
    public static final String FLAG_DEFECT_WITHOUT_CARD = "defect_without_card";
    /** Result flag: the model's {@code issues} count differs from its {@code grounds} count (prompt self-check 1). */
    public static final String FLAG_ISSUE_COUNT_MISMATCH = "issue_count_mismatch";
    /**
     * Issue flag (informational heuristic, v3.2): status partial and the {@code why} text contains the token
     * "CLIENT", so the model may have downgraded the match on a client-side fact, which the prompt forbids.
     * Never a failure; the status is kept.
     */
    public static final String FLAG_PARTIAL_ON_CLIENT_FACT = "partial_on_client_fact";
    /**
     * Result flag (v3.4): the {@code defect_checks} object is absent or has fewer than the ten mandatory entries
     * (prompt self-check 1a). Informational: the issues are kept.
     */
    public static final String FLAG_DEFECT_CHECKS_MISSING = "defect_checks_missing";
    /**
     * Result flag (v3.4): the number of defect grounds (issues of kind {@code defect}) differs from the number of
     * {@code defect_checks} entries whose result is "defect" (prompt self-check 1a). Tested only when the object
     * holds at least one entry. Informational: the issues are kept.
     */
    public static final String FLAG_DEFECT_COUNT_MISMATCH = "defect_count_mismatch";
    /**
     * Issue flag (v3.7): the primary of a full match was a card the prompt listed by title only; the status is lowered
     * to partial (a card the matcher has not read in full cannot be a full match).
     */
    public static final String FLAG_TITLES_ONLY_PRIMARY = "titles_only_primary";
    /** Most alternates kept per issue; any beyond are dropped. */
    static final int MAX_ALTERNATES = 2;

    /** {@code matching.shortlist.enabled} (env MATCHING_SHORTLIST, default true). */
    boolean shortlistEnabled() {
        return properties == null || properties.getMatching() == null || properties.getMatching().getShortlist() == null
                || properties.getMatching().getShortlist().isEnabled();
    }

    /** {@code matching.shortlist.ai-titles} (env MATCHING_SHORTLIST_AI, default true). */
    boolean shortlistAiEnabled() {
        return properties == null || properties.getMatching() == null || properties.getMatching().getShortlist() == null
                || properties.getMatching().getShortlist().isAiTitles();
    }

    /**
     * {@code matching.shortlist.ai-required} (env SHORTLIST_AI_REQUIRED, default true): a title pass that fails stops the
     * notice before matching ({@link ShortlistAiFailedException}) instead of matching by labels only.
     */
    boolean shortlistAiRequired() {
        return properties == null || properties.getMatching() == null || properties.getMatching().getShortlist() == null
                || properties.getMatching().getShortlist().isAiRequired();
    }

    /** {@code matching.shortlist.log-ids} (env MATCHING_SHORTLIST_LOG_IDS, default false): shortlisted card ids at INFO, else DEBUG. */
    boolean shortlistLogIds() {
        return properties != null && properties.getMatching() != null && properties.getMatching().getShortlist() != null
                && properties.getMatching().getShortlist().isLogIds();
    }

    /** {@code matching.shortlist.relative-cutoff} / {@code min-cards} and their {@code -with-ai} variants. */
    CardShortlister.Options shortlistOptions() {
        if (properties == null || properties.getMatching() == null || properties.getMatching().getShortlist() == null) {
            return CardShortlister.Options.DEFAULT;
        }
        AppProperties.Matching.Shortlist s = properties.getMatching().getShortlist();
        return new CardShortlister.Options(s.getRelativeCutoff(), s.getMinCards(), s.getRelativeCutoffWithAi(), s.getMinCardsWithAi(),
                s.getAbsenceTitlePatterns());
    }

    /**
     * The shortlist for a first matching call: the AI title pass (when on and available; it goes through the same
     * budget) and the label scoring, united by {@link CardShortlister#shortlist}. A failed or refused title pass stops
     * the notice before the matching call when {@link #shortlistAiRequired()} ({@link ShortlistAiFailedException},
     * flag {@code block:shortlist_ai_failed}); with the requirement off it leaves the labels alone (status
     * {@link CardShortlister#AI_SKIPPED}, flag {@code warn:shortlist_ai_skipped}). {@link LlmFatalException} is passed on.
     */
    CardShortlister.Shortlist buildShortlist(List<IssueCard> cards, String noticeType, String text, UUID noticeId,
                                             NoticeCallBudget budget) {
        Set<String> aiPicks = null;
        String aiStatus = CardShortlister.AI_OFF;
        boolean parseFallback = false;
        if (shortlistAiEnabled() && shortlistTitleAgent != null && shortlistTitleAgent.available()) {
            ShortlistTitleAgent.Outcome outcome = shortlistTitleAgent.pickCardsOutcome(cards, noticeType, text, noticeId, budget);
            if (!outcome.failed()) {
                aiPicks = outcome.picks().cardIds();
                aiStatus = CardShortlister.AI_USED;
                parseFallback = outcome.picks().parseFallback();
            } else if (shortlistAiRequired()) {
                // never fall through to a paid matching call on a labels-only shortlist by accident
                ShortlistAiFailedException stop = new ShortlistAiFailedException(outcome.failureReason());
                log.error("matching_stopped noticeId={} {} [{}]", noticeId, stop.consoleLine(), ShortlistAiFailedException.FLAG);
                throw stop;
            } else {
                aiStatus = CardShortlister.AI_SKIPPED;
            }
        }
        return CardShortlister.shortlist(cards, noticeType, StageResolver.resolve(noticeType, text), text, shortlistOptions(),
                aiPicks, aiStatus).withAiParseFallback(parseFallback);
    }

    /**
     * As {@link #matchNoticeWithOcrText(String, String, UUID, UUID)}, checking every attempt (retry included)
     * against {@code budget} before the call and recording each billed call in it. A refused attempt ends
     * matching with a {@link #FLAG_COST_CAP} fallback result. A null budget checks nothing.
     * When a shortlist narrower than the catalogue is rendered, the system prompt is the rules alone (cached across
     * notices) and the shortlisted cards (no KEYWORDS line, plus the titles-only block) go in the per-call user message
     * before the notice; when every card is rendered (shortlist off, level full) the catalogue stays in the cached
     * system prompt as before. The catalogue hash is always that of the FULL visible catalogue, so results stay
     * comparable.
     */
    public MatchingResult matchNoticeWithOcrText(String fullOcrText, String noticeType, UUID tenantId, UUID noticeId,
                                                 NoticeCallBudget budget) {
        // the calls of this notice's title pass and matching call, logged on this thread (Guardrail 4: matching is measured)
        ApiUsageLogService.Capture capture = null;
        try {
            capture = apiUsageLogService != null ? apiUsageLogService.startCapture() : null;
        } catch (RuntimeException e) {
            log.warn("matching usage capture not started: {}", e.getMessage());
        }
        Timings timings = new Timings();
        try {
            MatchingResult r = match(fullOcrText, noticeType, tenantId, noticeId, budget, timings);
            return withTelemetry(r, capture, timings);
        } finally {
            if (capture != null) capture.close();
        }
    }

    /** Durations and settings of this notice's calls, filled while matching (read for the telemetry). */
    static final class Timings {
        long titlePassMs;
        boolean titlePassRan;
        long matchingMs;
        int matchingAttempts;
        Integer matchingMaxTokens;
        List<IssueCard> cards = List.of();
        String text = "";
    }

    /**
     * The result with its {@link com.noticedesk.api.service.matching.MatchingTelemetry}: the shortlist's label scores and
     * cutoffs, and the title pass and matching call measured from the calls captured on this thread. Never fails the
     * matching: on any error the result is returned without telemetry (the pipeline then records a warning).
     */
    private MatchingResult withTelemetry(MatchingResult r, ApiUsageLogService.Capture capture, Timings t) {
        if (r == null) return null;
        try {
            List<ApiUsageLogService.UsageCall> calls = capture != null ? capture.calls() : List.of();
            com.noticedesk.api.service.matching.MatchingTelemetry.CallLog title = null;
            if (t.titlePassRan) {
                String key = ShortlistTitleAgent.AGENT_KEY;
                title = com.noticedesk.api.service.matching.MatchingTelemetry.CallLog.of(key, calls,
                        shortlistTitleAgent != null ? shortlistTitleAgent.model() : null, null, 0,
                        properties.maxTokensForAgent(key, false), properties.getLlm().effortForAgent(key), t.titlePassMs, apiUsageLogService);
            }
            String modelName = "stub".equalsIgnoreCase(properties.getLlm().providerForAgent("matching"))
                    ? com.noticedesk.api.service.llm.StubLlmProvider.MODEL : properties.getLlm().getModelMatching();
            com.noticedesk.api.service.matching.MatchingTelemetry.CallLog matching =
                    com.noticedesk.api.service.matching.MatchingTelemetry.CallLog.of("matching", calls, modelName,
                            new int[]{r.inputTokens(), r.outputTokens(), r.cacheReadTokens(), r.cacheWriteTokens()}, t.matchingAttempts,
                            t.matchingMaxTokens, properties.getLlm().effortForAgent("matching"), t.matchingMs, apiUsageLogService);
            Map<String, Double> scores = Map.of();
            if (r.shortlist() != null) {
                List<IssueCard> shown = new ArrayList<>(r.shortlist().cards());
                shown.addAll(r.shortlist().titlesOnly());
                scores = CardShortlister.scores(t.cards, shown, t.text);
            }
            Map<String, Object> cutoffs = new LinkedHashMap<>();
            cutoffs.put("prompt", promptVersion());
            cutoffs.put("shortlist_enabled", shortlistEnabled());
            cutoffs.put("ai_titles", shortlistAiEnabled());
            cutoffs.put("ai_required", shortlistAiRequired());
            CardShortlister.Options o = shortlistOptions();
            cutoffs.put("relative_cutoff", o.relativeCutoff());
            cutoffs.put("min_cards", o.minCards());
            cutoffs.put("relative_cutoff_with_ai", o.relativeCutoffWithAi());
            cutoffs.put("min_cards_with_ai", o.minCardsWithAi());
            cutoffs.put("min_cards_floor", CardShortlister.MIN_CARDS);
            if (properties.getMatching() != null && properties.getMatching().getShortlist() != null) {
                cutoffs.put("title_max_cards", properties.getMatching().getShortlist().getTitleMaxCards());
            }
            return r.withTelemetry(new com.noticedesk.api.service.matching.MatchingTelemetry(title, matching, scores, cutoffs));
        } catch (RuntimeException e) {
            log.warn("matching telemetry not built: {}", e.toString());
            return r;
        }
    }

    private MatchingResult match(String fullOcrText, String noticeType, UUID tenantId, UUID noticeId, NoticeCallBudget budget,
                                 Timings timings) {
        // approved learned-library entries are appended only with catalogue.include-learned=true
        List<IssueCard> cards = CatalogueService.withLearned(catalogueService.getActiveCards(), catalogueService.learnedCardsForMatching());
        String fullCatalogueText = catalogueService.renderCatalogueCompactText(cards);
        String catalogueHash = catalogueService.getCatalogueHash(fullCatalogueText);

        boolean shortlistOn = shortlistEnabled();
        CardShortlister.Shortlist shortlist = null;
        String compactCatalogueText = fullCatalogueText;
        Set<String> titlesOnlyIds = Set.of();
        if (shortlistOn) {
            String text = fullOcrText != null ? fullOcrText : "";
            long t0 = System.nanoTime();
            timings.titlePassRan = shortlistAiEnabled() && shortlistTitleAgent != null && shortlistTitleAgent.available();
            shortlist = buildShortlist(cards, noticeType, text, noticeId, budget);
            timings.titlePassMs = (System.nanoTime() - t0) / 1_000_000;
            timings.cards = cards;
            timings.text = text;
            if (!shortlist.isFull()) {
                compactCatalogueText = catalogueService.renderShortlistText(shortlist.cards(), shortlist.titlesOnly());
                titlesOnlyIds = new HashSet<>(shortlist.titlesOnlyIds());
            }
            log.info("matching_shortlist noticeId={} Shortlist: {} of {} catalogue cards, notice keys {}, rendered {} chars (full catalogue {} chars)",
                    noticeId, shortlist.describe(), shortlist.catalogueSize(), shortlist.noticeKeys(),
                    compactCatalogueText.length(), fullCatalogueText.length());
            if (shortlistLogIds()) {
                log.info("matching_shortlist_ids noticeId={} full={} titles_only={} defects={}", noticeId, shortlist.cardIds(),
                        shortlist.titlesOnlyIds(), shortlist.defectPicks());
            } else {
                log.debug("matching_shortlist_ids noticeId={} full={} titles_only={} defects={}", noticeId, shortlist.cardIds(),
                        shortlist.titlesOnlyIds(), shortlist.defectPicks());
            }
        }

        Set<String> validCardIds = new HashSet<>();
        for (IssueCard card : cards) {
            validCardIds.add(card.cardId());
        }
        // what this call showed the model: the shortlist (full cards and the titles-only siblings), else the catalogue
        Set<String> shownCardIds = shownCardIds(shortlist, validCardIds);

        LlmProvider llm = llmFactory.getLlmForAgent("matching");
        // the stub provider answers with a canned result under its own (zero-priced) model name
        String modelName = "stub".equalsIgnoreCase(properties.getLlm().providerForAgent("matching"))
                ? com.noticedesk.api.service.llm.StubLlmProvider.MODEL : properties.getLlm().getModelMatching();

        String promptFile = promptFile();
        String promptTemplate = loadPromptTemplate(promptFile);
        // v4: the objections the code counted go in the per-call user message (never the cached system prompt)
        String noticePart = noticePart(promptFile, noticeType, fullOcrText);
        String systemPrompt;
        String userPrompt;
        if (shortlist != null && !shortlist.isFull()) {
            // the rules are the cached prefix; the cards differ per notice, so they are sent fresh with the notice
            systemPrompt = promptTemplate;
            userPrompt = compactCatalogueText + "\n\n" + noticePart;
        } else {
            systemPrompt = promptTemplate + "\n\n" + compactCatalogueText;
            userPrompt = noticePart;
        }

        String effort = properties.getLlm().effortForAgent("matching");
        boolean raiseCap = false;
        int totalInTokens = 0;
        int totalOutTokens = 0;
        int totalCacheReadTokens = 0;
        int totalCacheWriteTokens = 0;

        LlmResponse response = null;
        JsonNode jsonNode = null;
        String validationError = null;

        long matchStart = System.nanoTime();
        try {
        for (int attempt = 1; attempt <= 2; attempt++) {
            String activeUserPrompt = userPrompt;
            if (attempt == 2 && validationError != null && !raiseCap) {
                activeUserPrompt += "\n\nCRITICAL FIX REQUIRED: Previous attempt failed validation with error: "
                        + validationError + ". Ensure you output STRICT JSON with all required fields.";
            }
            int maxTokens = properties.getLlm().maxTokensForAgent("matching", raiseCap);
            timings.matchingMaxTokens = maxTokens;
            jsonNode = null;

            // hard cap: worst case of exactly this call (prompt and max_tokens as sent) must fit the budget;
            // the system prompt is the cacheable prefix (the rules; plus the full catalogue when every card is shown),
            // the user prompt the per-call part (the notice; plus the shortlisted cards when a shortlist is shown)
            NoticeCallBudget.Prompt shape = NoticeCallBudget.Prompt.of(modelName, systemPrompt, activeUserPrompt);
            String refusal = budget != null ? budget.refusalReason("matching", shape, maxTokens) : null;
            if (refusal != null) {
                log.error("matching_not_called attempt={} noticeId={}: {}", attempt, noticeId, refusal);
                return createFallbackResult(FLAG_COST_CAP, refusal, catalogueHash, totalInTokens, totalOutTokens,
                        totalCacheReadTokens, totalCacheWriteTokens);
            }

            timings.matchingAttempts = attempt;
            try {
                response = llm.generateWithEffort(systemPrompt, activeUserPrompt, modelName, maxTokens, effort, true);
            } catch (LlmFatalException e) {
                if (budget != null) budget.recordCall("matching", null, modelName);
                throw e;   // billing / auth error or live run aborted: no retry, no fallback result
            } catch (Exception e) {
                if (budget != null) budget.recordCall("matching", null, modelName);
                log.warn("matching_attempt_failed attempt={} error={}", attempt, e.getMessage());
                validationError = e.getMessage();
                outcome(attempt, false, e.getClass().getSimpleName());
                continue;
            }

            if (response == null) {
                validationError = "Model call returned no response";
                outcome(attempt, false, "no_response");
                continue;
            }

            // usage is billed whether or not the output is usable
            totalInTokens += response.inputTokensOrZero();
            totalOutTokens += response.outputTokensOrZero();
            totalCacheReadTokens += response.cacheReadTokensOrZero();
            totalCacheWriteTokens += response.cacheWriteTokensOrZero();
            if (budget != null) {
                budget.recordCall("matching", response, modelName, shape);
            } else if (apiUsageLogService != null && apiUsageLogService.promptCache() != null) {
                // no budget: still remember the prefix's measured token count and that it is cached now
                int cacheTokens = response.cacheWriteTokensOrZero() + response.cacheReadTokensOrZero();
                if (cacheTokens > 0) apiUsageLogService.promptCache().recordUse(modelName, shape.prefixHash(), cacheTokens);
            }
            apiUsageLogService.logCall(response, modelName, "matching", attempt, tenantId, noticeId);

            if (response.refused()) {
                log.warn("matching_refused stop_reason={} attempt={}", response.stopReason(), attempt);
                validationError = "Model declined the request (stop_reason=refusal)";
                outcome(attempt, false, LlmResponse.FAILURE_REFUSAL);
                break;   // the same prompt will be refused again
            }
            if (response.truncated()) {
                log.warn("matching_attempt_truncated stop_reason=max_tokens attempt={} max_tokens={}", attempt, maxTokens);
                validationError = "Output was truncated due to max_tokens limit.";
                raiseCap = true;
                outcome(attempt, false, LlmResponse.FAILURE_MAX_TOKENS);
                continue;
            }
            if (response.failed()) {
                log.warn("matching_attempt_unusable failure={} stop_reason={} attempt={}",
                        response.failureReason(), response.stopReason(), attempt);
                validationError = "Model returned no usable text output (" + response.failureReason() + ")";
                outcome(attempt, false, response.failureReason());
                continue;
            }

            try {
                // fences / prose around the object are dropped; stray quotes inside strings are escaped
                jsonNode = AiOutputParser.readJsonTree(objectMapper, response.content());
            } catch (IllegalArgumentException e) {
                log.warn("matching_attempt_failed attempt={} error={}", attempt, e.getMessage());
                validationError = e.getMessage();
                outcome(attempt, false, "invalid_json");
                continue;
            }
            if (jsonNode.has("notice") && jsonNode.has("issues")) {
                validationError = null;
                outcome(attempt, true, null);
                break;
            }
            validationError = "JSON missing required 'notice' or 'issues' keys";
            outcome(attempt, false, "invalid_output");
        }
        } finally {
            timings.matchingMs = (System.nanoTime() - matchStart) / 1_000_000;
        }

        if (jsonNode == null || validationError != null) {
            log.error("matching_failed_all_attempts noticeId={} error={}", noticeId, validationError);
            return createFallbackResult("matching_failed", validationError, catalogueHash, totalInTokens, totalOutTokens, totalCacheReadTokens, totalCacheWriteTokens);
        }

        // Parse and validate issue cards against catalogue
        try {
            MatchedNoticeInfo noticeInfo = parseNoticeInfo(jsonNode.path("notice"));
            List<MatchedIssue> issues = new ArrayList<>();

            List<String> resultFlags = new ArrayList<>();
            JsonNode issuesArray = jsonNode.path("issues");
            if (issuesArray.isArray()) {
                for (JsonNode issueNode : issuesArray) {
                    int issueNo = issueNode.path("issue_no").asInt(issues.size() + 1);
                    String status = issueNode.path("status").asText("none");
                    String kind = normalizeKind(issueNode.path("kind").asText(null));   // v1 / v2 output: demand
                    String why = issueNode.path("why").asText("");

                    CardChoice choice = readCardChoice(issueNode);

                    List<String> notThisIf = new ArrayList<>();
                    JsonNode notNode = issueNode.path("not_this_if_checked");
                    if (notNode.isArray()) {
                        for (JsonNode n : notNode) {
                            notThisIf.add(n.asText());
                        }
                    }

                    List<String> noticeParas = new ArrayList<>();
                    JsonNode parasNode = issueNode.path("notice_paras");
                    if (parasNode.isArray()) {
                        for (JsonNode p : parasNode) {
                            noticeParas.add(p.asText());
                        }
                    }

                    Map<String, Object> facts = objectMapper.convertValue(issueNode.path("facts"), new TypeReference<Map<String, Object>>() {});
                    if (facts == null) facts = Map.of();

                    List<String> clientFacts = readClientFactsToConfirm(issueNode);
                    Integer parentIssueNo = readParentIssueNo(issueNode);

                    List<String> issueFlags = new ArrayList<>();

                    // v4: the status set (full / partial / none / unsure); an unknown status is unsure when it names at least
                    // two shown cards, else none, with a flag (never a failure)
                    List<UnsureCandidate> candidates = List.of();
                    List<String> decidingFacts = List.of();
                    String normalized = status == null ? STATUS_NONE : status.trim().toLowerCase(Locale.ROOT);
                    if (normalized.isEmpty()) normalized = STATUS_NONE;
                    if (!MATCHER_STATUSES.contains(normalized)) {
                        long named = readCandidates(issueNode, choice).stream().map(UnsureCandidate::cardId)
                                .filter(shownCardIds::contains).distinct().count();
                        log.warn("Issue #{}: unknown status '{}' read as {}", issueNo, status, named >= 2 ? STATUS_UNSURE : STATUS_NONE);
                        issueFlags.add(FLAG_UNKNOWN_STATUS + ": " + status.trim());
                        normalized = named >= 2 ? STATUS_UNSURE : STATUS_NONE;
                        if (STATUS_NONE.equals(normalized) && choice.primary() != null) {
                            // no card for status none: the named card is kept as an alternate
                            List<String> alts = new ArrayList<>(List.of(choice.primary()));
                            alts.addAll(choice.alternates());
                            choice = new CardChoice(null, alts);
                        }
                    }
                    status = normalized;
                    if (STATUS_UNSURE.equals(status)) {
                        List<UnsureCandidate> named = readCandidates(issueNode, choice);
                        List<UnsureCandidate> shown = new ArrayList<>();
                        List<String> notShown = new ArrayList<>();
                        for (UnsureCandidate c : named) {
                            if (!shownCardIds.contains(c.cardId())) {
                                if (!notShown.contains(c.cardId())) {
                                    notShown.add(c.cardId());
                                    issueFlags.add(FLAG_CANDIDATE_NOT_SHOWN + ": " + c.cardId());
                                }
                                continue;
                            }
                            if (shown.stream().anyMatch(x -> x.cardId().equals(c.cardId())) || shown.size() >= MAX_CANDIDATES) continue;
                            shown.add(c);
                        }
                        decidingFacts = readDecidingFacts(issueNode);
                        if (shown.size() >= 2) {
                            candidates = List.copyOf(shown);
                            choice = new CardChoice(null, List.of());
                            if (decidingFacts.isEmpty()) issueFlags.add(FLAG_UNSURE_WITHOUT_DECIDING_FACTS);
                        } else {
                            String why0 = !notShown.isEmpty() ? String.join(", ", notShown) + (notShown.size() == 1 ? " was" : " were")
                                    + " not shown to the matcher" : "the matcher named " + (named.isEmpty() ? "no candidate" : "one candidate only");
                            if (shown.size() == 1) {
                                String only = shown.get(0).cardId();
                                status = STATUS_PARTIAL;
                                choice = new CardChoice(only, List.of());
                                issueFlags.add(FLAG_REDUCED_FROM_UNSURE + ": " + why0 + "; partial on " + only);
                            } else {
                                status = STATUS_NONE;
                                choice = new CardChoice(null, List.of());
                                issueFlags.add(FLAG_REDUCED_FROM_UNSURE + ": " + why0 + "; no usable candidate");
                            }
                            decidingFacts = List.of();
                            log.warn("Issue #{}: unsure reduced to {} ({})", issueNo, status, why0);
                        }
                    }

                    // A primary card the call did not show -> the issue becomes "none" + flag card_not_shown (with the
                    // rejected id); one not in the catalogue at all also keeps the flag unknown_card_id (as before)
                    List<String> primary = new ArrayList<>();
                    if (choice.primary() != null) {
                        if (shownCardIds.contains(choice.primary())) {
                            primary.add(choice.primary());
                        } else {
                            log.warn("Issue #{}: card_id '{}' returned by the matcher was not shown to it{}; downgrading issue to 'none'.",
                                    issueNo, choice.primary(), validCardIds.contains(choice.primary()) ? "" : " (not in the catalogue)");
                            status = "none";
                            if (!validCardIds.contains(choice.primary())) issueFlags.add(FLAG_UNKNOWN_CARD_ID);
                            issueFlags.add(FLAG_CARD_NOT_SHOWN + ": " + choice.primary());
                        }
                    }

                    // v3.7: a card listed by title only was never read in full, so it cannot carry a full match
                    if ("full".equalsIgnoreCase(status) && !primary.isEmpty() && titlesOnlyIds.contains(primary.get(0))) {
                        log.warn("Issue #{}: full match on titles-only card {}; lowered to partial", issueNo, primary.get(0));
                        status = "partial";
                        issueFlags.add(FLAG_TITLES_ONLY_PRIMARY);
                    }

                    // Unknown alternates are dropped silently (logged); the primary never repeats as an alternate
                    List<String> alternates = new ArrayList<>();
                    for (String alt : choice.alternates()) {
                        if (alternates.size() >= MAX_ALTERNATES) break;
                        if (!shownCardIds.contains(alt)) {
                            log.info("Issue #{}: alternate card_id '{}' dropped (not shown to the matcher in this call{})", issueNo, alt,
                                    validCardIds.contains(alt) ? "" : "; not in the catalogue");
                        } else if (!alt.equals(choice.primary()) && !alternates.contains(alt)) {
                            alternates.add(alt);
                        }
                    }

                    // Prompt self-check 3: a full / partial match must name a primary card
                    if (("full".equalsIgnoreCase(status) || "partial".equalsIgnoreCase(status)) && primary.isEmpty()) {
                        log.warn("Issue #{}: status '{}' without a primary card_id (hedged)", issueNo, status);
                        issueFlags.add(FLAG_HEDGED);
                    }

                    // Informational: a visible defect the catalogue has no card for (status none, after the unknown-card downgrade)
                    if (KIND_DEFECT.equals(kind) && "none".equalsIgnoreCase(status)) {
                        issueFlags.add(FLAG_DEFECT_WITHOUT_CARD);
                    }

                    // Informational heuristic (v3.2): a partial whose reason mentions a CLIENT fact
                    if (isPartialOnClientFact(status, why)) {
                        log.info("Issue #{}: partial match whose why mentions a CLIENT fact (informational)", issueNo);
                        issueFlags.add(FLAG_PARTIAL_ON_CLIENT_FACT);
                    }

                    issues.add(new MatchedIssue(issueNo, status, kind, primary, alternates, why, notThisIf, facts, noticeParas, issueFlags,
                            clientFacts, parentIssueNo, candidates, decidingFacts));
                }
            }

            // Prompt self-check 1: one issue per ground (only when the model returned the v2 grounds list)
            JsonNode groundsNode = jsonNode.path("grounds");
            if (groundsNode.isArray() && groundsNode.size() != issues.size()) {
                log.warn("matching_issue_count_mismatch grounds={} issues={} noticeId={}", groundsNode.size(), issues.size(), noticeId);
                resultFlags.add(FLAG_ISSUE_COUNT_MISMATCH);
            }

            // Prompt self-check 1a (v3.4): the ten-item defect checklist, one defect ground per "defect" result
            Map<String, DefectCheck> defectChecks = readDefectChecks(jsonNode);
            if (defectChecks.size() < DEFECT_CHECK_NAMES.size()) {
                log.warn("matching_defect_checks_missing entries={} noticeId={}", defectChecks.size(), noticeId);
                resultFlags.add(FLAG_DEFECT_CHECKS_MISSING);
            }
            if (!defectChecks.isEmpty()) {
                int defectResults = defectResultCount(defectChecks);
                int defectGrounds = 0;
                for (MatchedIssue i : issues) if (i.isDefect()) defectGrounds++;
                if (defectResults != defectGrounds) {
                    log.warn("matching_defect_count_mismatch defect_results={} defect_grounds={} noticeId={}", defectResults, defectGrounds, noticeId);
                    resultFlags.add(FLAG_DEFECT_COUNT_MISMATCH);
                }
            }

            Map<String, List<Integer>> paraMap = objectMapper.convertValue(jsonNode.path("para_map"), new TypeReference<Map<String, List<Integer>>>() {});
            if (paraMap == null) paraMap = Map.of();
            Map<String, String> paraStance = readParaStance(jsonNode);

            List<String> missingOrDoubtful = new ArrayList<>();
            JsonNode missingNode = jsonNode.path("missing_or_doubtful");
            if (missingNode.isArray()) {
                for (JsonNode m : missingNode) {
                    missingOrDoubtful.add(m.asText());
                }
            }

            return new MatchingResult(noticeInfo, issues, paraMap, missingOrDoubtful, List.copyOf(resultFlags), catalogueHash,
                    totalInTokens, totalOutTokens, totalCacheReadTokens, totalCacheWriteTokens, defectChecks, paraStance, shortlist);

        } catch (Exception e) {
            log.error("matching_parse_failed error={}", e.getMessage(), e);
            return createFallbackResult("matching_parse_failed", e.getMessage(), catalogueHash, totalInTokens, totalOutTokens, totalCacheReadTokens, totalCacheWriteTokens);
        }
    }

    /** The model's card choice for one issue before validation: primary (nullable) and alternates as returned. */
    record CardChoice(String primary, List<String> alternates) {}

    /**
     * Reads the card choice in either output shape: v2 {@code "card_id": "X", "alternates": [...]}, or
     * v1 {@code "card_ids": ["X", ...]} where the first id is the primary and the rest are alternates.
     * A blank or non-text {@code card_id} counts as null (no primary).
     */
    static CardChoice readCardChoice(JsonNode issueNode) {
        List<String> alternates = new ArrayList<>();
        if (issueNode.has("card_id") || issueNode.has("alternates")) {
            String primary = cleanId(issueNode.path("card_id"));
            JsonNode altNode = issueNode.path("alternates");
            if (altNode.isArray()) {
                for (JsonNode a : altNode) {
                    String id = cleanId(a);
                    if (id != null) alternates.add(id);
                }
            }
            return new CardChoice(primary, alternates);
        }
        JsonNode cardsNode = issueNode.path("card_ids");
        List<String> ids = new ArrayList<>();
        if (cardsNode.isArray()) {
            for (JsonNode c : cardsNode) {
                String id = cleanId(c);
                if (id != null) ids.add(id);
            }
        } else {
            String id = cleanId(cardsNode);
            if (id != null) ids.add(id);
        }
        String primary = ids.isEmpty() ? null : ids.get(0);
        if (ids.size() > 1) alternates.addAll(ids.subList(1, ids.size()));
        return new CardChoice(primary, alternates);
    }

    /**
     * The candidates of an unsure (or unknown-status) issue as the model named them, in order, duplicates kept for the
     * caller: the v4 {@code candidates} array (objects with {@code card_id} / {@code id} and {@code why} / {@code reason},
     * or bare ids), else the {@code card_id} followed by the {@code alternates} (no reasons).
     */
    static List<UnsureCandidate> readCandidates(JsonNode issueNode, CardChoice choice) {
        List<UnsureCandidate> out = new ArrayList<>();
        JsonNode node = issueNode.path("candidates");
        if (node.isArray()) {
            for (JsonNode c : node) {
                if (c == null) continue;
                if (c.isTextual()) {
                    String id = cleanId(c);
                    if (id != null) out.add(new UnsureCandidate(id, "", null));
                } else if (c.isObject()) {
                    String id = cleanId(c.has("card_id") ? c.path("card_id") : c.path("id"));
                    String reason = c.has("why") ? c.path("why").asText("") : c.path("reason").asText("");
                    if (id != null) out.add(new UnsureCandidate(id, reason, null));
                }
            }
        }
        if (!out.isEmpty()) return out;
        if (choice != null) {
            if (choice.primary() != null) out.add(new UnsureCandidate(choice.primary(), "", null));
            for (String a : choice.alternates()) out.add(new UnsureCandidate(a, "", null));
        }
        return out;
    }

    /** The v4 {@code deciding_facts} of an unsure issue: non-blank text entries, trimmed, in order (a single text is one). */
    static List<String> readDecidingFacts(JsonNode issueNode) {
        JsonNode node = issueNode.path("deciding_facts");
        List<String> out = new ArrayList<>();
        if (node.isTextual() && !node.asText().isBlank()) out.add(node.asText().trim());
        if (node.isArray()) {
            for (JsonNode f : node) {
                if (f != null && f.isTextual() && !f.asText().isBlank()) out.add(f.asText().trim());
            }
        }
        return List.copyOf(out);
    }

    /**
     * The v3.2 {@code client_facts_to_confirm} list of one issue: its non-blank text entries, trimmed, in order.
     * Empty when the key is absent (v1 to v3.1 output), null, not an array, or holds no usable text.
     */
    static List<String> readClientFactsToConfirm(JsonNode issueNode) {
        JsonNode node = issueNode.path("client_facts_to_confirm");
        if (!node.isArray()) return List.of();
        List<String> out = new ArrayList<>();
        for (JsonNode f : node) {
            if (f == null || !f.isTextual()) continue;
            String s = f.asText().trim();
            if (!s.isEmpty()) out.add(s);
        }
        return List.copyOf(out);
    }

    /**
     * The v3.4 {@code parent_issue_no} of one issue: its integral value, or null when the key is absent (output before
     * v3.4, or a demand / defect issue), null, or not a whole number.
     */
    static Integer readParentIssueNo(JsonNode issueNode) {
        JsonNode node = issueNode.path("parent_issue_no");
        if (node.isIntegralNumber()) return node.asInt();
        if (node.isTextual()) {
            try {
                return Integer.valueOf(node.asText().trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    /**
     * The v3.4 {@code defect_checks} object of the output: one {@link DefectCheck} per entry, in the model's order,
     * keys trimmed. An entry whose value is an object reads {@code result} and {@code basis}; a bare text value is
     * read as the result with no basis. Empty when the key is absent (output before v3.4), null or not an object.
     */
    static Map<String, DefectCheck> readDefectChecks(JsonNode root) {
        JsonNode node = root.path("defect_checks");
        if (!node.isObject()) return Map.of();
        Map<String, DefectCheck> out = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> e = fields.next();
            String name = e.getKey() == null ? "" : e.getKey().trim();
            if (name.isEmpty()) continue;
            JsonNode v = e.getValue();
            if (v != null && v.isObject()) {
                out.put(name, new DefectCheck(v.path("result").asText(""), v.path("basis").asText("")));
            } else if (v != null && v.isTextual()) {
                out.put(name, new DefectCheck(v.asText(), ""));
            }
        }
        return Collections.unmodifiableMap(out);
    }

    /**
     * The v3.5 {@code para_stance} object of the output: paragraph key (trimmed) to one of {@link #PARA_STANCES}, in
     * the model's order. A value is normalised (case, spaces and hyphens to underscores; "n/a" and "not applicable"
     * read as {@code not_applicable}); an entry whose value is not one of the four is dropped. Empty when the key is
     * absent (output before v3.5), null or not an object.
     */
    static Map<String, String> readParaStance(JsonNode root) {
        JsonNode node = root.path("para_stance");
        if (!node.isObject()) return Map.of();
        Map<String, String> out = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> e = fields.next();
            String para = e.getKey() == null ? "" : e.getKey().trim();
            String stance = normalizeStance(e.getValue() != null && e.getValue().isTextual() ? e.getValue().asText() : null);
            if (para.isEmpty() || stance == null) continue;
            out.put(para, stance);
        }
        return Collections.unmodifiableMap(out);
    }

    /** One of {@link #PARA_STANCES} for the model's text, or null when it is none of them. */
    static String normalizeStance(String raw) {
        if (raw == null) return null;
        String s = raw.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s\\-]+", "_");
        if (s.equals("n/a") || s.equals("na") || s.equals("not_applicable") || s.equals("noted")) return STANCE_NOT_APPLICABLE;
        return PARA_STANCES.contains(s) ? s : null;
    }

    /** Entries of a {@code defect_checks} map whose result is "defect". */
    public static int defectResultCount(Map<String, DefectCheck> defectChecks) {
        if (defectChecks == null) return 0;
        int n = 0;
        for (DefectCheck c : defectChecks.values()) if (c != null && c.isDefect()) n++;
        return n;
    }

    /** {@link #FLAG_PARTIAL_ON_CLIENT_FACT} heuristic: status partial and the why text contains the token "CLIENT" (upper case). */
    static boolean isPartialOnClientFact(String status, String why) {
        return "partial".equalsIgnoreCase(status) && why != null && why.contains("CLIENT");
    }

    private static String cleanId(JsonNode n) {
        if (n == null || !n.isTextual()) return null;
        String s = n.asText().trim();
        return s.isEmpty() ? null : s;
    }

    private MatchingResult createFallbackResult(String flag, String errorDetail, String hash, int in, int out, int cRead, int cWrite) {
        MatchedNoticeInfo noticeInfo = new MatchedNoticeInfo(null, null, null, null, null, null, null, null);
        String whyMsg = errorDetail != null ? "Matching failed: " + errorDetail : "Matching failed or returned invalid output.";
        MatchedIssue fallbackIssue = new MatchedIssue(1, "none", List.of(), whyMsg,
                List.of(), Map.of(), List.of(), List.of(flag));
        List<String> missing = errorDetail != null ? List.of(flag, errorDetail) : List.of(flag);
        return new MatchingResult(noticeInfo, List.of(fallbackIssue), Map.of(), missing,
                List.of(flag), hash, in, out, cRead, cWrite);
    }

    private MatchedNoticeInfo parseNoticeInfo(JsonNode n) {
        if (n == null || n.isMissingNode()) {
            return new MatchedNoticeInfo(null, null, null, null, null, null, null, null);
        }
        Double demand = n.hasNonNull("total_demand_amount") ? n.path("total_demand_amount").asDouble() : null;
        return new MatchedNoticeInfo(
                n.path("notice_number").asText(null),
                n.path("din").asText(null),
                n.path("issue_date").asText(null),
                n.path("reply_due_date").asText(null),
                n.path("financial_year").asText(null),
                n.path("tax_period").asText(null),
                demand,
                n.path("authority").asText(null),
                n.path("gstin").asText(null)
        );
    }

    private void outcome(int attempt, boolean usable, String reason) {
        if (apiUsageLogService != null) apiUsageLogService.reportOutcome("matching", attempt, usable, reason);
    }

    private static String loadPromptTemplate(String file) {
        try {
            ClassPathResource resource = new ClassPathResource("prompts/" + file + ".md", IssueMatchingAgent.class.getClassLoader());
            try (InputStream is = resource.getInputStream()) {
                return new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            log.error("Failed to load " + file + ".md prompt resource", e);
            return "Compare notice OCR text against issue cards and return JSON.";
        }
    }

    /**
     * The notice part of the user message: with the v4 prompt the objections block first (when the code counted any), then
     * the triage type and the full notice text.
     */
    static String noticePart(String promptFile, String noticeType, String fullOcrText) {
        String objections = PROMPT_FILE_V4.equals(promptFile)
                ? objectionsBlock(com.noticedesk.api.service.matching.NoticeObjections.read(fullOcrText)) : "";
        return (objections.isEmpty() ? "" : objections + "\n\n")
                + "NOTICE TYPE FROM TRIAGE: " + noticeType + "\n\nFULL NOTICE OCR TEXT:\n" + fullOcrText;
    }

    /**
     * The system prompt and user message a matching call would send for this notice (rules, shortlist text and notice as
     * given), with no call made: for the offline comparison of the v3 and v4 prompts. {@code shortlistText} null renders the
     * catalogue-in-system-prompt shape.
     */
    public static String[] renderPrompts(String promptFile, String shortlistText, String noticeType, String fullOcrText) {
        String rules = loadPromptTemplate(promptFile);
        String noticePart = noticePart(promptFile, noticeType, fullOcrText);
        return shortlistText != null ? new String[]{rules, shortlistText + "\n\n" + noticePart}
                : new String[]{rules, noticePart};
    }
}
