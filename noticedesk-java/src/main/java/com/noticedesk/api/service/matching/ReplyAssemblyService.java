package com.noticedesk.api.service.matching;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.DraftingAgent;
import com.noticedesk.api.agent.IssueMatchingAgent;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedNoticeInfo;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchingResult;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.model.matching.SourceMapEntry;
import com.noticedesk.api.model.matching.StageTemplate;
import com.noticedesk.api.service.matching.TemplateFillService.FilledBlock;
import com.noticedesk.api.service.matching.TemplateFillService.FilledTemplateResult;
import com.noticedesk.api.util.HtmlSanitizer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import com.noticedesk.api.service.layout.LayoutMeta;
import com.noticedesk.api.service.layout.NoticeLetterHead;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v7 Stage 2/3: assembles the 15-section reply from filled templates (code) and, for partial / unmatched
 * issues, the sanitised AI output. Internal information (card IDs, match status, template IDs, errors,
 * strength notes) is written to Section 13 only.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ReplyAssemblyService {

    /** "Para 3: ...", "Para 3(c): ...", "Paragraph 3.1 - ..." inside an &lt;li&gt;; group 2 = sub-para label. */
    private static final Pattern PARA_LI = Pattern.compile(
            "<li>\\s*(?:<(?:strong|b)>)?\\s*Para(?:graph)?\\s*(\\d+)((?:\\s*\\(\\s*[a-z0-9]{1,5}\\s*\\)|\\.\\d+)*)"
            + "\\s*[:.]?\\s*(?:</(?:strong|b)>)?\\s*[:.\\-–—]?\\s*(.*?)</li>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    /** para_map keys that name a paragraph category (values = notice paragraph numbers). */
    private static final Set<String> PARA_CATEGORIES = Set.of("record", "issue", "demand", "directions");
    /** Other para_map keys are notice paragraph numbers ("3", "3.1", "Para 3"; values = issue numbers). */
    private static final Pattern PARA_KEY = Pattern.compile("(?i)^\\s*(?:para(?:graph)?\\.?\\s*)?(\\d{1,3})\\b");
    private static final Pattern STAGE_PLACEHOLDER = Pattern.compile("\\{\\{\\s*([a-z_.]+)\\s*\\}\\}");
    /**
     * Wraps AI text and gathered document lists in the sections the proceeding-consistency check reads
     * (01, 14), so it judges only the code-built notice description and the stage template (DraftCheckService).
     */
    public static final String FREE_TEXT_START = "<!-- free-text -->";
    public static final String FREE_TEXT_END = "<!-- /free-text -->";
    /** Word budget for the high-stakes narrative in Section 01; the rest moves to Section 03. */
    static final int EXEC_SUMMARY_MAX_WORDS = 150;
    /** An issue bullet in Section 01 longer than this keeps only its first sentence. */
    static final int SUMMARY_BULLET_MAX_WORDS = 40;
    /** Section 05 reply to a notice paragraph that reproduces statutory text ({@link NoticeParagraphs#statutoryParagraphs}). */
    public static final String STATUTORY_PARA_REPLY =
            "Noted. The statutory provisions are reproduced; the noticee's submissions on their application are in Sections 4 and 6.";

    private final JdbcTemplate jdbcTemplate;
    private final AppProperties properties;
    private final ObjectMapper objectMapper;

    // In-memory stage templates for testing or fallback
    private final Map<String, StageTemplate> inMemoryStageTemplates = new HashMap<>();

    public void registerInMemoryStageTemplate(StageTemplate stageTemplate) {
        inMemoryStageTemplates.put(stageTemplate.stage().toLowerCase(), stageTemplate);
    }

    public record AssembledSection(
            int num,
            String title,
            String bodyHtml
    ) {}

    public record AssembledReplyResult(
            List<AssembledSection> sections,
            List<SourceMapEntry> paragraphSourceMap,
            List<String> flags,
            List<String> missingMarkers,
            List<String> pendingAiMarkers
    ) {}

    /** One piece of sanitised AI HTML for section 4, 5 or 6, optionally anchored after a template block. */
    public record AiFragment(int section, String afterBlock, String html) {}

    /** Stage 3 output for one issue. {@code writer} is "partial", "new_issue" or "high_stakes" (internal only). */
    public record AiIssueContent(
            int issueNo,
            String writer,
            List<AiFragment> fragments,
            List<String> documents,
            String summaryLine
    ) {}

    /**
     * An objection the notice states (counted by code, {@link NoticeObjections}) that no matched issue covers. It is given
     * its own issue number after the matcher's, a heading in Section 04 holding only {@code marker} (a [[MISSING]] gap a CA
     * must fill), a line in Sections 01 and 13 and the filing layout; no template and no writer is ever used for it.
     */
    public record ObjectionGap(int issueNo, String label, String title, String amountsText, String parasText, String marker) {}

    /** High-stakes narrative for sections 01 and 03 (printed after the code-built fact paragraphs). */
    public record HighStakesContent(String section01Html, String section03Html) {}

    private enum IssueMode { TEMPLATE, MISSING_PERIOD, AI, UNSURE }

    /** Stage 2 only (no AI content): partial / unmatched issues get [[PENDING_AI]] markers. */
    public AssembledReplyResult assembleReply(
            MatchingResult matchingResult,
            List<FilledTemplateResult> filledTemplates,
            DraftingAgent.DraftingInput input,
            String stageName
    ) {
        return assembleReply(matchingResult, filledTemplates, input, stageName, Map.of(), null, List.of());
    }

    /**
     * True when an issue cannot be written from its template by code and needs a Stage 3 writer:
     * partial / unmatched issues, and "full" matches whose card has no usable template for the period.
     */
    public static boolean needsAiWriter(MatchedIssue issue, FilledTemplateResult ft) {
        return modeFor(issue, ft) == IssueMode.AI;
    }

    private static IssueMode modeFor(MatchedIssue issue, FilledTemplateResult ft) {
        // phase A4: awaiting a CA's choice between the candidates: a marked gap only, never a template or a writer
        if (issue.isUnsure()) return IssueMode.UNSURE;
        if ("full".equalsIgnoreCase(issue.status())) {
            if (ft != null && ft.periodMissing()) return IssueMode.MISSING_PERIOD;
            if (ft != null && ft.blocks() != null && !ft.blocks().isEmpty()) return IssueMode.TEMPLATE;
        }
        return IssueMode.AI;
    }

    public AssembledReplyResult assembleReply(
            MatchingResult matchingResult,
            List<FilledTemplateResult> filledTemplates,
            DraftingAgent.DraftingInput input,
            String stageName,
            Map<Integer, AiIssueContent> aiContent,
            HighStakesContent highStakes,
            List<String> internalNotes
    ) {
        return assembleReply(matchingResult, filledTemplates, input, stageName, aiContent, highStakes, internalNotes, List.of());
    }

    /** As above, with the objections of the notice no matched issue covers ({@link ObjectionGap}). */
    public AssembledReplyResult assembleReply(
            MatchingResult matchingResult,
            List<FilledTemplateResult> filledTemplates,
            DraftingAgent.DraftingInput input,
            String stageName,
            Map<Integer, AiIssueContent> aiContent,
            HighStakesContent highStakes,
            List<String> internalNotes,
            List<ObjectionGap> objectionGaps
    ) {
        List<ObjectionGap> gaps = objectionGaps != null ? objectionGaps : List.of();
        List<AssembledSection> rawSections = new ArrayList<>();
        List<SourceMapEntry> finalSourceMap = new ArrayList<>();
        List<String> assemblyFlags = new ArrayList<>();
        List<String> missingMarkers = new ArrayList<>();
        List<String> pendingAiMarkers = new ArrayList<>();
        List<String> notes = new ArrayList<>(internalNotes != null ? internalNotes : List.of());
        Map<Integer, AiIssueContent> ai = aiContent != null ? aiContent : Map.of();

        MatchedNoticeInfo noticeInfo = matchingResult != null ? matchingResult.notice() : null;
        List<MatchedIssue> matchedIssues = matchingResult != null && matchingResult.issues() != null ? matchingResult.issues() : List.of();

        String detectedStage = stageName != null && !stageName.isBlank() ? stageName.toLowerCase().trim() : StageDetector.UNKNOWN;
        // the matcher's provision before the notice record's; an order / letter / intimation is never called an SCN
        String noticeSec = noticeSection(matchingResult, input);
        // the detector key (DRC-01, audit, scn_73 ...) -> the template stage; a missing SCN-family template falls back
        // to the neutral generic_scn skeleton with a warn flag, any other stage keeps the placeholder + block
        StageTemplateAliases.Resolution stageRes = StageTemplateAliases.resolve(detectedStage,
                noticeSec.startsWith("[[MISSING") ? null : noticeSec);
        String normalizedStage = stageRes.templateStage();
        String stageTemplateLabel = stageRes.describe();
        StageTemplate stageTpl = loadStageTemplate(normalizedStage);
        if (stageTpl == null && stageRes.fallbackStage() != null) {
            StageTemplate fallback = loadStageTemplate(stageRes.fallbackStage());
            if (fallback != null) {
                stageTpl = fallback;
                stageTemplateLabel = stageRes.fallbackStage() + " (fallback: no " + normalizedStage + " template"
                        + (stageRes.aliased() ? ", detected " + stageRes.detectorKey() : "") + ")";
                addOnce(assemblyFlags, StageTemplateAliases.FLAG_FALLBACK);
                notes.add("Stage template: no '" + normalizedStage + "' template exists; the generic show cause reply skeleton ('"
                        + stageRes.fallbackStage() + "') was used for the prayer, the filing checklist and the cross-examination"
                        + " request. Review Sections 08, 12 and 15 for the proceeding's own wording.");
                log.warn("stage_template_fallback detected={} template_stage={} used={}", stageRes.detectorKey(), normalizedStage,
                        stageRes.fallbackStage());
            }
        } else if (stageRes.aliased()) {
            log.info("stage_template_alias detected={} template_stage={}", stageRes.detectorKey(), normalizedStage);
        }

        Map<Integer, FilledTemplateResult> templateMap = new HashMap<>();
        if (filledTemplates != null) {
            for (int i = 0; i < filledTemplates.size(); i++) {
                int issueNo = (i < matchedIssues.size()) ? matchedIssues.get(i).issueNo() : (i + 1);
                templateMap.put(issueNo, filledTemplates.get(i));
            }
        }

        StageResolver.DocumentKind docKind = documentKind(input);
        String docLabel = isNonScn(docKind) ? docKind.label() : "Notice";
        if (noticeSec.startsWith("[[MISSING")) {
            addOnce(missingMarkers, "notice_section");
        }
        String noticeRef = noticeInfo != null && noticeInfo.noticeNumber() != null ? noticeInfo.noticeNumber() : "[[MISSING: notice_number]]";
        String noticeDate = noticeInfo != null && noticeInfo.issueDate() != null ? formatDateStr(noticeInfo.issueDate()) : "[[MISSING: issue_date]]";
        String gstin = input != null && input.registrationIdentifier() != null ? input.registrationIdentifier() : "[[MISSING: client_gstin]]";
        String clientName = formatClientName(clientLegalName(input));
        // the registration / intake FY, else the notice block's (the matcher's, or derived by code from the tax period)
        String fy = input != null && input.financialYear() != null && !input.financialYear().isBlank() ? input.financialYear()
                : noticeInfo != null && noticeInfo.financialYear() != null && !noticeInfo.financialYear().isBlank()
                ? noticeInfo.financialYear() : null;
        String fyPhrase = fy != null ? NoticeHeaderFacts.financialYearPhrase(fy) : "Financial Year [[MISSING: financial_year]]";
        // the total the notice states (the officer's figure); else the pipeline's figure (the sum of the demand lines read
        // from the notice) marked to confirm
        DemandTotals.Reconciliation demandRec = DemandTotals.reconcile(input != null ? input.noticeOcrExcerpt() : null);
        String totalDemand = demandRec.statedFound()
                ? TemplateFillService.formatIndianCurrency(demandRec.stated().amount())
                : demandRec.linesSum() != null
                ? TemplateFillService.formatIndianCurrency(demandRec.linesSum()) + " " + DemandTotals.CONFIRM_COMPUTED_TOTAL
                : noticeInfo != null && noticeInfo.totalDemandAmount() != null
                ? TemplateFillService.formatIndianCurrency(BigDecimal.valueOf(noticeInfo.totalDemandAmount()))
                : "[[MISSING: total_demand]]";
        // a refund notice proposes to reject a refund: the amount is the sum of its grounds, never a "demand"
        boolean refundNotice = NoticeHeaderFacts.isRefundDocument(documentType(input), input != null ? input.noticeOcrExcerpt() : null);
        String refundRejected = refundNotice ? refundProposedToBeRejected(matchedIssues, noticeInfo) : null;

        // Anchored template blocks per AI issue (partial matches render only the blocks the writer anchored to)
        Map<Integer, Set<String>> anchoredBlocks = new HashMap<>();
        for (MatchedIssue issue : matchedIssues) {
            AiIssueContent c = ai.get(issue.issueNo());
            Set<String> anchors = new HashSet<>();
            if (c != null && c.fragments() != null) {
                for (AiFragment f : c.fragments()) {
                    if (f.afterBlock() != null) anchors.add(f.afterBlock());
                }
            }
            anchoredBlocks.put(issue.issueNo(), anchors);
        }

        // ---------------------------------------------------------------- Section 04 (built first: its para numbers are referenced by 01/05)
        // demand issues, each followed by the consequential issues riding on it; defect issues go to Section 07
        List<MatchedIssue> substantiveIssues = substantiveIssuesInOrder(matchedIssues);
        List<MatchedIssue> defectIssues = matchedIssues.stream().filter(MatchedIssue::isDefect).toList();
        StringBuilder sec04 = new StringBuilder();
        Map<String, String> blockIdToRefTag = new HashMap<>();
        Map<Integer, String> issueNoToRefTag = new HashMap<>();
        int[] globalParaNo = {1};
        int[] sec04Sub = {1};

        for (MatchedIssue issue : substantiveIssues) {
            sec04.append("<h3>").append(issueHeading(issue, matchedIssues)).append(" Grounds of Defence</h3>");
            FilledTemplateResult ft = templateMap.get(issue.issueNo());
            issueNoToRefTag.put(issue.issueNo(), "4." + sec04Sub[0]);
            if (issue.isUnsure()) {
                appendUnsureGap(sec04, 4, issue, sec04Sub, missingMarkers);
                continue;
            }
            appendIssueBody(sec04, 4, issue, ft, ai.get(issue.issueNo()), anchoredBlocks.get(issue.issueNo()),
                    sec04Sub, globalParaNo, blockIdToRefTag, finalSourceMap, pendingAiMarkers, missingMarkers, assemblyFlags, notes);
        }

        // an objection of the notice no issue covers: its heading and the marked gap only (no template, no writer)
        for (ObjectionGap g : gaps) {
            sec04.append("<h3>Issue #").append(g.issueNo()).append(" Grounds of Defence</h3>");
            issueNoToRefTag.put(g.issueNo(), "4." + sec04Sub[0]);
            sec04.append("<p>4.").append(sec04Sub[0]++).append(" ").append(g.marker()).append("</p>");
            String inner = g.marker().replaceAll("^\\[\\[MISSING:\\s*", "").replaceAll("\\]\\]$", "");
            addOnce(missingMarkers, inner);
        }

        // ---------------------------------------------------------------- Section 01
        StringBuilder sec01 = new StringBuilder();
        sec01.append("<p><strong>Executive Summary:</strong> Reply to ").append(docLabel).append(" Ref ").append(noticeRef)
             .append(" dated ").append(noticeDate)
             .append(" issued under ").append(noticeSec)
             .append(" for GSTIN ").append(gstin)
             .append(refundNotice ? ". Refund proposed to be rejected: " + refundRejected : ". Total Demand Amount: " + totalDemand)
             .append(".</p>");
        String sec01Overflow = "";
        if (highStakes != null && highStakes.section01Html() != null && !highStakes.section01Html().isBlank()) {
            DraftTextCleanup.WordSplit split = DraftTextCleanup.limitWords(highStakes.section01Html(), EXEC_SUMMARY_MAX_WORDS);
            sec01.append(freeText(split.kept()));
            sec01Overflow = split.overflow();
            if (!sec01Overflow.isBlank()) {
                notes.add("High-stakes executive summary was longer than " + EXEC_SUMMARY_MAX_WORDS + " words ("
                        + DraftTextCleanup.wordCount(highStakes.section01Html()) + "); the rest was moved to the end of Section 03.");
            }
        }
        sec01.append("<ul>");
        for (MatchedIssue issue : matchedIssues) {
            FilledTemplateResult ft = templateMap.get(issue.issueNo());
            AiIssueContent c = ai.get(issue.issueNo());
            sec01.append("<li><strong>Issue #").append(issue.issueNo()).append("</strong>");
            String factsLabel = issueFactsLabel(issue);
            if (!factsLabel.isEmpty()) sec01.append(" (").append(factsLabel).append(")");
            sec01.append(": ");
            switch (modeFor(issue, ft)) {
                case TEMPLATE -> sec01.append(nonBlank(ft.summaryLine(), "Grounds of defence are set out at para {{ref:ISSUE-" + issue.issueNo() + "}}."));
                case MISSING_PERIOD -> {
                    sec01.append("[[MISSING: period]]");
                    addOnce(missingMarkers, "period");
                }
                case UNSURE -> sec01.append(UnsureIssues.summaryLine(issue));
                case AI -> {
                    if (c == null || c.fragments() == null || c.fragments().isEmpty()) {
                        sec01.append(pendingMarker(issue.issueNo()));
                        addOnce(pendingAiMarkers, "PENDING_AI: Issue " + issue.issueNo());
                        addOnce(assemblyFlags, "pending_ai_writer");
                    } else if (c.summaryLine() != null && !c.summaryLine().isBlank()) {
                        sec01.append(freeText(oneLineSummary(c.summaryLine())));
                    } else {
                        sec01.append("Grounds of defence are set out at para {{ref:ISSUE-").append(issue.issueNo()).append("}}.");
                    }
                }
            }
            sec01.append("</li>");
        }
        for (ObjectionGap g : gaps) {
            sec01.append("<li><strong>Issue #").append(g.issueNo()).append("</strong> (").append(g.label()).append("): ")
                 .append("not yet answered; see the marked gap at para {{ref:ISSUE-").append(g.issueNo()).append("}}.</li>");
        }
        sec01.append("</ul>");
        rawSections.add(new AssembledSection(1, "01 Executive Summary", sec01.toString()));

        // ---------------------------------------------------------------- Section 02
        StringBuilder sec02 = new StringBuilder();
        sec02.append("<p>The taxpayer ").append(clientName)
             .append(" has received ").append(docLabel.toLowerCase(Locale.ROOT)).append(" reference ").append(noticeRef)
             .append(" dated ").append(noticeDate);
        if (noticeInfo != null && noticeInfo.authority() != null && !noticeInfo.authority().isBlank()) {
            sec02.append(", issued by the ").append(noticeInfo.authority()).append(",");
        }
        sec02.append(isNonScn(docKind) ? " issued under " : " under ").append(noticeSec).append(" of the ").append(lawName(input))
             .append(", for ").append(fyPhrase).append(".</p>");
        int issueCount = matchedIssues.size() + gaps.size();
        sec02.append("<p>The notice raises ").append(issueCount).append(issueCount == 1 ? " issue" : " issues")
             .append(", each answered in Section 04")
             .append(defectIssues.isEmpty() ? "" : " (procedural objections in Section 07)")
             .append(" and paragraph-wise in Section 05.</p>");
        rawSections.add(new AssembledSection(2, "02 Notice Understanding", sec02.toString()));

        // ---------------------------------------------------------------- Section 03
        StringBuilder sec03 = new StringBuilder();
        String state = registrationState(input);
        if (state == null) {
            state = "[[MISSING: state]]";
            addOnce(missingMarkers, "state");
            addOnce(assemblyFlags, "warn:missing_state");
        }
        sec03.append("<p>").append(clientName).append(" (GSTIN: ").append(gstin)
             .append(") is registered under the GST law in the State of ").append(state).append(".</p>");
        sec03.append("<p>Notice reference ").append(noticeRef).append(" dated ").append(noticeDate)
             .append(" pertains to ").append(fyPhrase).append(".</p>");
        String taxPeriod = taxPeriod(noticeInfo, input, matchedIssues);
        String receiptDate = dateOfReceipt(input, matchedIssues);
        sec03.append("<p>The notice covers the tax period ").append(orMissing(taxPeriod, "tax_period", missingMarkers, assemblyFlags))
             .append(" and was received by the taxpayer on ").append(orMissing(receiptDate, "date_of_receipt", missingMarkers, assemblyFlags))
             .append(".</p>");
        if (highStakes != null && highStakes.section03Html() != null && !highStakes.section03Html().isBlank()) {
            sec03.append(highStakes.section03Html());
        }
        if (!sec01Overflow.isBlank()) {
            sec03.append(sec01Overflow);   // executive-summary narrative beyond the Section 01 word budget
        }
        rawSections.add(new AssembledSection(3, "03 Factual Background", sec03.toString()));

        rawSections.add(new AssembledSection(4, "04 Issue-wise Response", sec04.toString()));

        // ---------------------------------------------------------------- Section 05
        List<LayoutMeta.ParaMeta> paraMetas = new ArrayList<>();
        rawSections.add(new AssembledSection(5, "05 Para-wise Reply",
                buildParaWiseReply(matchingResult, input, matchedIssues, ai, missingMarkers, assemblyFlags, notes, paraMetas)));

        // ---------------------------------------------------------------- Section 06
        StringBuilder sec06 = new StringBuilder();
        int[] sec06Sub = {1};
        for (MatchedIssue issue : substantiveIssues) {
            if (issue.isUnsure()) continue;   // nothing is written until a CA has chosen the entry
            sec06.append("<h3>Legal Submissions for Issue #").append(issue.issueNo()).append("</h3>");
            appendIssueBody(sec06, 6, issue, templateMap.get(issue.issueNo()), ai.get(issue.issueNo()), anchoredBlocks.get(issue.issueNo()),
                    sec06Sub, globalParaNo, blockIdToRefTag, finalSourceMap, pendingAiMarkers, missingMarkers, assemblyFlags, notes);
        }
        rawSections.add(new AssembledSection(6, "06 Legal Submissions", sec06.toString()));

        // ---------------------------------------------------------------- Section 07
        // a defect issue (kind "defect") renders its template blocks and AI text (sections 04 and 06 of the
        // template / writer output) here as 7.1, 7.2 ...; without one the partner placeholder stays
        StringBuilder sec07 = new StringBuilder();
        if (defectIssues.isEmpty()) {
            sec07.append("<p>[[PARTNER: add procedural objections after checklist review]]</p>");
        } else {
            int[] sec07Sub = {1};
            for (MatchedIssue issue : defectIssues) {
                sec07.append("<h3>Issue #").append(issue.issueNo()).append(" Procedural Objection</h3>");
                issueNoToRefTag.put(issue.issueNo(), "7." + sec07Sub[0]);
                if (issue.isUnsure()) {
                    appendUnsureGap(sec07, 7, issue, sec07Sub, missingMarkers);
                    continue;
                }
                appendIssueBody(sec07, 7, issue, templateMap.get(issue.issueNo()), ai.get(issue.issueNo()), anchoredBlocks.get(issue.issueNo()),
                        sec07Sub, globalParaNo, blockIdToRefTag, finalSourceMap, pendingAiMarkers, missingMarkers, assemblyFlags, notes);
            }
        }
        rawSections.add(new AssembledSection(7, "07 Procedural Objections", sec07.toString()));

        // ---------------------------------------------------------------- Section 08
        boolean reliesOnThirdParty = input != null && input.notice() != null && Boolean.TRUE.equals(input.notice().get("relies_on_third_party_material"));
        String sec08;
        if (reliesOnThirdParty) {
            String sec08Tpl = (stageTpl != null && stageTpl.sections() != null) ? stageTpl.sections().get("08") : null;
            sec08 = (sec08Tpl != null && !sec08Tpl.isBlank()) ? sec08Tpl
                    : "<p>Request for cross-examination of third-party witnesses and inspection of underlying statements relied upon by the department.</p>";
        } else {
            sec08 = "<p>Not applicable.</p>";
        }
        rawSections.add(new AssembledSection(8, "08 Cross-Examination Request", sec08));

        // ---------------------------------------------------------------- Section 09
        rawSections.add(new AssembledSection(9, "09 Related Context from Other Registrations", "<p>Not applicable.</p>"));

        // ---------------------------------------------------------------- Documents (10 / 11 / 14)
        List<String> documents = collectDocuments(matchedIssues, templateMap, ai, anchoredBlocks);

        StringBuilder sec10 = new StringBuilder();
        if (documents.isEmpty()) {
            sec10.append("<p>[[PARTNER: list the documents to be enclosed]]</p>");
        } else {
            sec10.append("<p>The following documents are enclosed in support of the reply:</p><ol>");
            for (String d : documents) sec10.append("<li>").append(d).append("</li>");
            sec10.append("</ol>");
        }
        rawSections.add(new AssembledSection(10, "10 Documents Enclosed", sec10.toString()));

        StringBuilder sec11 = new StringBuilder();
        if (documents.isEmpty()) {
            sec11.append("<p>[[PARTNER: prepare the annexure index once documents are listed]]</p>");
        } else {
            sec11.append("<p><strong>Annexure Index:</strong></p><table><tr><th>Annexure</th><th>Document Description</th></tr>");
            for (int i = 0; i < documents.size(); i++) {
                sec11.append("<tr><td>Annexure A-").append(i + 1).append("</td><td>").append(documents.get(i)).append("</td></tr>");
            }
            sec11.append("</table>");
        }
        rawSections.add(new AssembledSection(11, "11 Annexure Index", sec11.toString()));

        // ---------------------------------------------------------------- Section 12
        Map<String, String> stageVars = new HashMap<>();
        stageVars.put("notice.section", noticeSec);
        stageVars.put("notice.type", formatFullNoticeType(noticeSec, docKind));
        stageVars.put("notice.reference", noticeRef);
        stageVars.put("notice.notice_number", noticeRef);
        stageVars.put("notice.issue_date", noticeDate);
        stageVars.put("client.legal_name", clientName);
        stageVars.put("notice.tax_period", taxPeriod);
        stageVars.put("notice.date_of_receipt", receiptDate);
        if (refundNotice) {
            // the prayer's refund amount: the issue amount when one ground carries it, else the amount the notice names
            String refundAmount = prayerRefundAmount(matchedIssues, input != null ? input.noticeOcrExcerpt() : null);
            if (refundAmount != null) {
                stageVars.put("issue.amount_tax", refundAmount);
                stageVars.put("notice.refund_amount", refundAmount);
            }
        }
        if (!refundNotice) {
            // the prayer's "proposed demand of Rs {{issue.amount_tax}}": the total tax demand when code can verify it
            java.math.BigDecimal verified = DemandTotals.verifiedTotal(noticeInfo, matchedIssues,
                    input != null ? input.noticeOcrExcerpt() : null);
            if (demandRec.printed() != null && !totalDemand.startsWith("[[")) {
                // the same figure as the executive summary: the notice's stated total, else the computed one to confirm
                stageVars.put("issue.amount_tax", totalDemand);
                stageVars.put("notice.total_demand_amount", totalDemand);
            } else if (verified != null) {
                stageVars.put("issue.amount_tax", TemplateFillService.formatIndianCurrency(verified));
                stageVars.put("notice.total_demand_amount", TemplateFillService.formatIndianCurrency(verified));
            }
        }
        String sec12Body;
        if (refundNotice) {
            // a refund notice's prayer names its grounds and amounts; the stage template's generic prayer is not used
            sec12Body = refundPrayer(substantiveIssues, templateMap, ai, noticeRef, noticeDate, refundRejected,
                    stageVars.get("notice.refund_amount"), lawName(input), missingMarkers);
            notes.add("Section 12: refund prayer built by code (drop the proposed rejection ground by ground, sanction the refund"
                    + " as claimed, personal hearing); the stage template's prayer is not used.");
        } else {
            sec12Body = fillStagePlaceholders(
                    getStageSectionOrMissing(stageTpl, "12", normalizedStage, missingMarkers, assemblyFlags), stageVars, missingMarkers);
        }
        rawSections.add(new AssembledSection(12, "12 Prayer", sec12Body));

        // ---------------------------------------------------------------- Section 13 (internal)
        StringBuilder sec13 = new StringBuilder();
        sec13.append("<h3>Internal Partner Review Note</h3>");
        sec13.append("<p><strong>Notice:</strong> ").append(noticeInfo != null && noticeInfo.noticeNumber() != null ? noticeInfo.noticeNumber() : "N/A")
             .append(" | Stage template: ").append(stageTemplateLabel).append(" | Section: ").append(noticeSec).append("</p>");
        sec13.append("<p><strong>Matched Issues & Templates:</strong></p><ul>");
        Map<String, String> unsureTitles = matchedIssues.stream().anyMatch(MatchedIssue::isUnsure) ? cardTitles(matchedIssues) : Map.of();
        for (MatchedIssue issue : matchedIssues) {
            FilledTemplateResult ft = templateMap.get(issue.issueNo());
            AiIssueContent c = ai.get(issue.issueNo());
            IssueMode mode = modeFor(issue, ft);
            sec13.append("<li>Issue #").append(issue.issueNo())
                  .append(": Match Status=").append(issue.status())
                  .append(", Cards=").append(issue.cardIds())
                  .append(", Template=").append(ft != null ? ft.templateId() : "N/A")
                  .append(" (v").append(ft != null ? ft.templateVersion() : 0).append(")")
                  .append(", Written by=").append(mode == IssueMode.TEMPLATE ? "template (code)"
                          : mode == IssueMode.MISSING_PERIOD ? "nothing (period missing)"
                          : mode == IssueMode.UNSURE ? "nobody (awaiting a CA's choice of entry; no AI cost spent)"
                          : (c != null ? "AI " + c.writer() : "AI writer pending"));
            if (mode == IssueMode.AI && c != null && ft != null && ft.blocks() != null && !ft.blocks().isEmpty()) {
                Set<String> used = anchoredBlocks.getOrDefault(issue.issueNo(), Set.of());
                sec13.append(", Template blocks used=").append(used.isEmpty() ? "none" : new TreeSet<>(used));
            }
            if (issue.isDefect()) {
                sec13.append(", Kind=defect (rendered in Section 07)");
            } else if (issue.isConsequential()) {
                sec13.append(", Kind=consequential").append(issue.parentIssueNo() != null ? " (parent Issue #" + issue.parentIssueNo() + ")" : "");
            }
            // the post-matching response-stage correction ("stage_corrected: NDK-225 -> NDK-224") or its warning
            for (String f : issue.flags() != null ? issue.flags() : List.<String>of()) {
                if (f == null) continue;
                if (f.startsWith(StageResolver.ISSUE_FLAG_STAGE_CORRECTED + ": ")) {
                    String[] ids = f.substring(StageResolver.ISSUE_FLAG_STAGE_CORRECTED.length() + 2).split(" -> ");
                    if (ids.length == 2) sec13.append(", Note=stage corrected from ").append(ids[0]).append(" to ").append(ids[1]);
                } else if (f.startsWith(StageResolver.ISSUE_FLAG_STAGE_MISMATCH + ": ")) {
                    sec13.append(", Note=stage mismatch (").append(f.substring(StageResolver.ISSUE_FLAG_STAGE_MISMATCH.length() + 2))
                         .append("): no single sibling card of the right stage; check the card");
                }
            }
            // stage-correction and code defect-check flags of the issue, as on the draft's flag list
            List<IssueFlags.IssueFlag> visibleFlags = IssueFlags.of(issue);
            if (!visibleFlags.isEmpty()) {
                sec13.append(", Issue flags=").append(visibleFlags.stream().map(IssueFlags.IssueFlag::label).toList());
            }
            for (IssueFlags.IssueFlag f : visibleFlags) {
                if ("defect_disputed_by_code".equals(f.name())) {
                    sec13.append(", Note=code check finds no defect (").append(f.detail()).append("): partner to decide whether to keep it");
                } else if ("defect_added_by_code".equals(f.name())) {
                    sec13.append(", Note=defect found by code check, not by the matcher");
                }
            }
            if (ft != null && ft.cardId() != null && ft.flags() != null && ft.flags().contains("no_template_available")) {
                sec13.append(", Note=No template available for card ").append(ft.cardId());
            }
            if (ft != null && ft.flags() != null && ft.flags().contains(TemplateFillService.FLAG_TEMPLATE_WINDOW_MISMATCH)) {
                Map<String, Object> d = ft.flagDetails().getOrDefault(TemplateFillService.FLAG_TEMPLATE_WINDOW_MISMATCH, Map.of());
                sec13.append(", Note=No template version of card ").append(ft.cardId()).append(" covers the period ")
                     .append(d.getOrDefault("period_start", "?")).append(" to ").append(d.getOrDefault("period_end", "?"))
                     .append("; nearest version v").append(ft.templateVersion()).append(" (")
                     .append(blankAs(d.get("template_effective_from"), "open")).append(" to ")
                     .append(blankAs(d.get("template_effective_to"), "open")).append(") used: check the template applies");
            }
            if (ft != null && ft.flags() != null && ft.flags().contains(TemplateFillService.FLAG_PERIOD_NOT_NORMALISED)) {
                Object p = issue.facts() != null ? issue.facts().get("period") : null;
                sec13.append(", Note=Period '").append(p != null ? p : "").append("' could not be read as dates; latest template version v")
                     .append(ft.templateVersion()).append(" used: check the version applies");
            }
            if (ft != null && ft.flags() != null && ft.flags().contains(TemplateFillService.FLAG_PROVISIONAL_TEMPLATE)) {
                sec13.append(", Template status=PROVISIONAL (promoted from an approved AI section, not CA-reviewed: partner to confirm or retire)");
            }
            // matching prompt v3.2: the card's CLIENT facts the notice cannot evidence; status never depends on them
            if (issue.clientFactsToConfirm() != null && !issue.clientFactsToConfirm().isEmpty()) {
                sec13.append("<br/>Confirm with client: ").append(String.join("; ", issue.clientFactsToConfirm()));
            }
            if (mode == IssueMode.UNSURE) {
                sec13.append("<br/>").append(HtmlSanitizer.sanitize(UnsureIssues.partnerDetail(issue, unsureTitles)));
            }
            sec13.append("</li>");
        }
        for (ObjectionGap g : gaps) {
            sec13.append("<li>Issue #").append(g.issueNo()).append(": Match Status=uncovered (objection found in the notice by code,")
                  .append(" not identified by the system): ").append(g.label())
                  .append(g.title() != null && !g.title().isBlank() ? " \u2014 " + g.title() : "")
                  .append(g.parasText() != null && !g.parasText().isBlank() ? ", " + g.parasText() : "")
                  .append(", ").append(g.amountsText()).append(", Written by=nobody (a CA must add the reply; no AI cost spent)</li>");
        }
        sec13.append("</ul>");

        sec13.append("<p><strong>Procedural Objection Options (Partner to Select):</strong></p><ul>");
        Set<String> procOptions = new LinkedHashSet<>();
        for (FilledTemplateResult ft : templateMap.values()) {
            if (ft != null && ft.proceduralObjectionOptions() != null) procOptions.addAll(ft.proceduralObjectionOptions());
        }
        procOptions.addAll(proceduralOptionsForStage(normalizedStage, noticeSec));
        if (StageDetector.ANTI_PROFITEERING.equals(normalizedStage) || StageDetector.GENERIC_SCN.equals(normalizedStage)) {
            // Section 73/74/75 adjudication points do not apply to a Section 171 proceeding, and are not
            // assumed for a notice under some other provision (e.g. Section 63 / 129)
            procOptions.removeIf(o -> ADJUDICATION_PROVISION.matcher(o).find());
        }
        for (String o : procOptions) sec13.append("<li>").append(o).append("</li>");
        sec13.append("</ul>");

        if (!notes.isEmpty()) {
            sec13.append("<p><strong>Stage 3 Notes:</strong></p><ul>");
            for (String n : notes) sec13.append("<li>").append(n).append("</li>");
            sec13.append("</ul>");
        }
        sec13.append("<!-- CHECK_RESULTS_PLACEHOLDER -->");
        sec13.append(layoutMeta(input, noticeInfo, matchedIssues, substantiveIssues, defectIssues, ai, docLabel, docKind, noticeSec,
                noticeRef, noticeDate, gstin, clientName, fy, fyPhrase, taxPeriod, refundNotice ? null : taxTotalForTable(demandRec, totalDemand),
                paraMetas, cardTitles(matchedIssues), gaps).toComment());
        rawSections.add(new AssembledSection(13, "13 Internal Partner Note", sec13.toString()));

        // ---------------------------------------------------------------- Section 14
        String formattedDueDate = formatDueDateStr(noticeInfo != null ? noticeInfo.replyDueDate() : null, receiptDate, missingMarkers);
        StringBuilder sec14 = new StringBuilder();
        sec14.append("<h3>Client Summary</h3>");
        sec14.append("<p><strong>Notice Type:</strong> ").append(formatFullNoticeType(noticeSec, docKind)).append("</p>");
        sec14.append("<p><strong>Notice Reference:</strong> ").append(noticeRef).append(" dated ").append(noticeDate).append("</p>");
        sec14.append(refundNotice ? "<p><strong>Refund Proposed to be Rejected:</strong> " + refundRejected + "</p>"
                : "<p><strong>Total Amount Demanded:</strong> " + totalDemand + "</p>");
        sec14.append("<p><strong>Reply Due Date:</strong> ").append(formattedDueDate).append("</p>");
        sec14.append("<p><strong>Documents Required from Client:</strong></p>");
        if (documents.isEmpty()) {
            sec14.append("<p>[[PARTNER: list the documents required from the client]]</p>");
        } else {
            sec14.append(FREE_TEXT_START).append("<ol>");
            for (String d : documents) sec14.append("<li>").append(d).append("</li>");
            sec14.append("</ol>").append(FREE_TEXT_END);
        }
        rawSections.add(new AssembledSection(14, "14 Client Summary", sec14.toString()));

        // ---------------------------------------------------------------- Section 15
        String sec15Body = fillStagePlaceholders(
                getStageSectionOrMissing(stageTpl, "15", normalizedStage, missingMarkers, assemblyFlags), stageVars, missingMarkers);
        rawSections.add(new AssembledSection(15, "15 Filing Checklist", sec15Body));

        // ---------------------------------------------------------------- Cross-refs + continuous paragraph numbering
        List<AssembledSection> finalSections = new ArrayList<>();
        int pNumber = 1;
        for (AssembledSection sec : rawSections) {
            // a marker an AI writer or template wrote as "[[MISSING: issue.x]]" shows "[[MISSING: x]]"
            String resolvedHtml = DraftTextCleanup.stripMarkerPrefixes(
                    resolveCrossReferences(sec.bodyHtml(), blockIdToRefTag, issueNoToRefTag));
            StringBuilder numHtml = new StringBuilder();
            for (String part : resolvedHtml.split("(?=<p>|<li>|<h3>|<ol>|<ul>|<table>)")) {
                if (part.startsWith("<p>") || part.startsWith("<li>")) {
                    numHtml.append("<!-- para:").append(pNumber++).append(" -->");
                }
                numHtml.append(part);
            }
            finalSections.add(new AssembledSection(sec.num(), sec.title(), numHtml.toString()));
        }

        return new AssembledReplyResult(finalSections, finalSourceMap, assemblyFlags, missingMarkers, pendingAiMarkers);
    }

    /**
     * The catalogue title of each matched card (card id -> title, latest version), for the issue titles; empty without a
     * database (tests) or when the lookup fails.
     */
    private Map<String, String> cardTitles(List<MatchedIssue> issues) {
        Map<String, String> out = new HashMap<>();
        if (jdbcTemplate == null || issues == null) return out;
        for (MatchedIssue i : issues) {
            List<String> ids = new ArrayList<>();
            if (i.primaryCardId() != null) ids.add(i.primaryCardId());
            ids.addAll(i.candidateIds());   // an unsure issue's candidates (phase A4)
            for (String id : ids) {
                if (id == null || out.containsKey(id)) continue;
                try {
                    List<String> t = jdbcTemplate.queryForList(
                            "SELECT title FROM issue_cards WHERE card_id = ? ORDER BY version DESC LIMIT 1", String.class, id);
                    if (!t.isEmpty() && t.get(0) != null) out.put(id, t.get(0));
                } catch (RuntimeException e) {
                    log.debug("Card title lookup failed for {}: {}", id, e.getMessage());
                }
            }
        }
        return out;
    }

    /** The facts of the filing layout (letter header, issue titles and amounts, para stances) for {@link LayoutMeta#toComment}. */
    private static LayoutMeta layoutMeta(DraftingAgent.DraftingInput input, MatchedNoticeInfo noticeInfo, List<MatchedIssue> all,
                                         List<MatchedIssue> substantive, List<MatchedIssue> defects, Map<Integer, AiIssueContent> ai,
                                         String docLabel, StageResolver.DocumentKind docKind, String noticeSec, String noticeRef,
                                         String noticeDate, String gstin, String clientName, String fy, String fyPhrase, String taxPeriod,
                                         String totalDemand, List<LayoutMeta.ParaMeta> paraMetas, Map<String, String> cardTitles,
                                         List<ObjectionGap> gaps) {
        String ocr = input != null ? input.noticeOcrExcerpt() : null;
        NoticeLetterHead.Head head = NoticeLetterHead.read(ocr);
        List<LayoutMeta.IssueMeta> issues = new ArrayList<>();
        List<MatchedIssue> ordered = new ArrayList<>(substantive);
        ordered.addAll(defects);
        for (MatchedIssue i : all) if (!ordered.contains(i)) ordered.add(i);
        // one title per issue (summary table "Ground" and the issue heading), unique, never the client's name
        Map<Integer, String> titles = new LinkedHashMap<>();
        Map<Integer, MatchedIssue> byNo = new LinkedHashMap<>();
        for (MatchedIssue i : ordered) {
            titles.put(i.issueNo(), IssueTitles.title(i, ocr, cardTitles.get(i.primaryCardId()), clientName));
            byNo.put(i.issueNo(), i);
        }
        titles = IssueTitles.unique(titles, byNo);
        for (MatchedIssue i : ordered) {
            AiIssueContent c = ai.get(i.issueNo());
            String writer = c != null ? c.writer() : null;
            String writerNote = writer != null && writer.startsWith("none (") ? writer.substring(6).replaceAll("\\)$", "") : null;
            if (i.isUnsure()) writerNote = "awaiting a CA's choice between " + UnsureIssues.joinIds(i.candidateIds());
            String kind = i.isDefect() ? LayoutMeta.KIND_DEFECT : i.isConsequential() ? LayoutMeta.KIND_CONSEQUENTIAL : LayoutMeta.KIND_DEMAND;
            issues.add(new LayoutMeta.IssueMeta(i.issueNo(), titles.get(i.issueNo()), issueAmount(i), kind, i.parentIssueNo(), writerNote, null));
        }
        for (ObjectionGap g : gaps) {
            String title = g.label() + (g.title() != null && !g.title().isBlank() ? ": " + g.title() : "");
            issues.add(new LayoutMeta.IssueMeta(g.issueNo(), title, null, LayoutMeta.KIND_DEMAND, null,
                    "not identified by the system; a CA must add the reply", null));
        }
        String period = fy != null ? fyPhrase : taxPeriod;
        return new LayoutMeta(docLabel, formatFullNoticeType(noticeSec, docKind), noticeRef, noticeDate, noticeSec, lawName(input),
                period, head.officer(), head.officeLines(), clientName, head.clientAddress(), gstin,
                totalDemand != null && !totalDemand.startsWith("[[") ? totalDemand : null, issues, paraMetas, demandRows(ocr));
    }

    /**
     * The late fee, interest (when quantified) and penalty figures of the notice's demand clauses as summary-table rows:
     * "Late fee under Section 47" / "Interest under Section 50" / "Penalty proposed under Section 73(9)", in that order.
     */
    static List<LayoutMeta.DemandRow> demandRows(String noticeText) {
        List<LayoutMeta.DemandRow> out = new ArrayList<>();
        List<DemandTotals.StatedFigure> figures = DemandTotals.nonTaxDemandClauses(noticeText);
        for (DemandTotals.AmountKind k : List.of(DemandTotals.AmountKind.LATE_FEE, DemandTotals.AmountKind.INTEREST,
                DemandTotals.AmountKind.PENALTY)) {
            for (DemandTotals.StatedFigure f : figures) {
                if (f.kind() != k) continue;
                String label = (k == DemandTotals.AmountKind.PENALTY ? "Penalty proposed" : k.label())
                        + (f.section() != null ? " under " + f.section() : "");
                out.add(new LayoutMeta.DemandRow(label, TemplateFillService.formatIndianCurrency(f.amount())));
            }
        }
        return out;
    }

    private static String issueAmount(MatchedIssue i) {
        Object amt = i.facts() != null ? i.facts().get("amount") : null;
        BigDecimal v = NoticeHeaderFacts.parseAmount(amt);
        return v != null && v.signum() > 0 ? TemplateFillService.formatIndianCurrency(v) : null;
    }

    /**
     * A plain issue title ({@link IssueTitles#title}): the notice's own heading of the issue's paragraph, else a title
     * for a code-found defect, else "Demand under" the legal section; null when none (the layout prints "Issue N").
     */
    static String plainIssueTitle(MatchedIssue issue, String noticeText) {
        return IssueTitles.title(issue, noticeText, null, null);
    }

    private static final Pattern ADJUDICATION_PROVISION = Pattern.compile("(?i)\\b(?:75\\s*\\(\\s*4\\s*\\)|73\\s*\\(\\s*10\\s*\\)|74A?\\s*\\(\\s*10\\s*\\))");

    /**
     * Code-built procedural objection options for the partner note. Anti-profiteering (Section 171)
     * proceedings follow Rules 129-133, not the Section 73/74/75 adjudication provisions; a generic show
     * cause notice (provision other than 73/74/74A/171) gets neutral options only.
     */
    static List<String> proceduralOptionsForStage(String stage, String noticeSec) {
        List<String> out = new ArrayList<>();
        if (StageDetector.ANTI_PROFITEERING.equals(stage)) {
            out.add("Check whether a copy of the DGAP investigation report and the evidence relied upon was supplied, with an opportunity to file objections (Rule 133).");
            out.add("Check whether an opportunity of hearing was given before the order, if requested in writing (Rule 133(2)).");
            out.add("Verify the time limits for the DGAP investigation (Rule 129(6)) and for the order (Rule 133(1)).");
            return out;
        }
        if (StageDetector.GENERIC_SCN.equals(stage)) {
            out.add("Check whether an opportunity of personal hearing has been offered before any adverse order.");
            out.add("Verify the time limit, if any, prescribed for the proceeding under " + noticeSec + ".");
            out.add("Check whether the notice states the provision, the grounds and the computation of the amount proposed.");
            return out;
        }
        out.add("Check whether an opportunity of personal hearing has been offered (Section 75(4)).");
        if (noticeSec.matches(".*\\b73\\b.*")) {
            out.add("Verify the limitation period under Section 73(10).");
        } else if (noticeSec.matches(".*\\b74A?\\b.*")) {
            out.add("Verify the limitation period under Section 74(10).");
        }
        return out;
    }

    private static String freeText(String html) {
        return html == null || html.isBlank() ? "" : FREE_TEXT_START + html + FREE_TEXT_END;
    }

    /** One line per issue in Section 01: a long AI summary keeps its first sentence (Section 04 has the rest). */
    static String oneLineSummary(String summary) {
        String s = summary.trim();
        if (DraftTextCleanup.wordCount(s) <= SUMMARY_BULLET_MAX_WORDS) return s;
        Matcher m = Pattern.compile("^.+?[.;](?=\\s+[A-Z(]|\\s*$)", Pattern.DOTALL).matcher(s);
        return m.find() ? m.group() : s;
    }

    // ------------------------------------------------------------------ Section 04 / 06 issue bodies

    /** Demand issues in matcher order, each followed by the consequential issues whose parent it is. */
    static List<MatchedIssue> substantiveIssuesInOrder(List<MatchedIssue> issues) {
        List<MatchedIssue> out = new ArrayList<>();
        Set<Integer> placed = new HashSet<>();
        for (MatchedIssue issue : issues) {
            if (issue.isDefect() || placed.contains(issue.issueNo())) continue;
            if (issue.isConsequential() && issue.parentIssueNo() != null
                    && issues.stream().anyMatch(p -> !p.isDefect() && p.issueNo() == issue.parentIssueNo())) {
                continue;   // rendered after its parent
            }
            out.add(issue);
            placed.add(issue.issueNo());
            for (MatchedIssue child : issues) {
                if (child.isConsequential() && child.parentIssueNo() != null && child.parentIssueNo() == issue.issueNo()
                        && placed.add(child.issueNo())) {
                    out.add(child);
                }
            }
        }
        for (MatchedIssue issue : issues) {   // never drop an issue (e.g. a consequential issue of a consequential issue)
            if (!issue.isDefect() && placed.add(issue.issueNo())) out.add(issue);
        }
        return out;
    }

    /**
     * Phase A4: the body of an unsure issue in Section 04 (or 07 for a defect): its marked gap only ("[[MISSING: reply to
     * Issue 3 — awaiting CA choice between ... To decide: ...]]"); no template block and no writer text.
     */
    private static void appendUnsureGap(StringBuilder sb, int secNum, MatchedIssue issue, int[] sub, List<String> missingMarkers) {
        String marker = UnsureIssues.marker(issue);
        sb.append("<p>").append(secNum).append('.').append(sub[0]++).append(' ').append(marker).append("</p>");
        addOnce(missingMarkers, marker.replaceAll("^\\[\\[MISSING:\\s*", "").replaceAll("\\]\\]$", ""));
    }

    /** "Issue #2 (consequential to Issue #1)" for a consequential issue with a parent in the notice, else "Issue #n". */
    static String issueHeading(MatchedIssue issue, List<MatchedIssue> issues) {
        String h = "Issue #" + issue.issueNo();
        if (issue.isConsequential() && issue.parentIssueNo() != null
                && issues.stream().anyMatch(p -> p.issueNo() == issue.parentIssueNo())) {
            h += " (consequential to Issue #" + issue.parentIssueNo() + ")";
        }
        return h;
    }

    /**
     * The template / writer sections an output section is built from: 04 and 06 from themselves; 07 (a defect
     * issue's procedural objection) from both, since cards and writers only produce 04 / 05 / 06 text.
     */
    private static Set<Integer> sourceSections(int secNum) {
        return secNum == 7 ? Set.of(4, 6) : Set.of(secNum);
    }

    private void appendIssueBody(
            StringBuilder sb, int secNum, MatchedIssue issue, FilledTemplateResult ft, AiIssueContent c,
            Set<String> anchors, int[] sub, int[] globalParaNo, Map<String, String> blockIdToRefTag,
            List<SourceMapEntry> sourceMap, List<String> pendingAiMarkers, List<String> missingMarkers,
            List<String> flags, List<String> notes
    ) {
        Set<Integer> sources = sourceSections(secNum);
        switch (modeFor(issue, ft)) {
            case TEMPLATE -> {
                for (FilledBlock fb : ft.blocks()) {
                    if (sources.contains(fb.section())) {
                        appendTemplateBlock(sb, secNum, fb, ft, sub, globalParaNo, blockIdToRefTag, sourceMap);
                    }
                }
            }
            case MISSING_PERIOD -> {
                sb.append("<p>").append(secNum).append('.').append(sub[0]++).append(" [[MISSING: period]]</p>");
                addOnce(missingMarkers, "period");
                globalParaNo[0]++;
            }
            case AI -> {
                List<AiFragment> frags = new ArrayList<>();
                if (c != null && c.fragments() != null) {
                    for (AiFragment f : c.fragments()) {
                        if (sources.contains(f.section()) && f.html() != null && !f.html().isBlank()) frags.add(f);
                    }
                }
                if (frags.isEmpty()) {
                    // Section 06 may legitimately have nothing extra when 04 was written; 04 (and 07) never may.
                    if (secNum != 6 || c == null || c.fragments() == null || c.fragments().isEmpty()) {
                        sb.append("<p>").append(secNum).append('.').append(sub[0]++).append(' ').append(pendingMarker(issue.issueNo())).append("</p>");
                        addOnce(pendingAiMarkers, "PENDING_AI: Issue " + issue.issueNo());
                        addOnce(flags, "pending_ai_writer");
                        globalParaNo[0]++;
                    } else {
                        sb.append("<p>").append(secNum).append('.').append(sub[0]++)
                          .append(" The legal submissions on this issue are set out with the grounds in Section 04.</p>");
                        globalParaNo[0]++;
                    }
                    return;
                }

                List<FilledBlock> blocks = new ArrayList<>();
                List<String> reusedBlockTexts = new ArrayList<>();
                if (ft != null && ft.blocks() != null) {
                    for (FilledBlock fb : ft.blocks()) {
                        if (sources.contains(fb.section())) blocks.add(fb);
                        if (anchors != null && anchors.contains(fb.blockId())) reusedBlockTexts.add(fb.filledHtml());
                    }
                }
                // An AI paragraph that restates a reused template block is dropped: the block already says it
                frags = dropAiRestatements(frags, reusedBlockTexts, issue.issueNo(), secNum, flags, notes);
                Set<String> blockIds = new HashSet<>();
                blocks.forEach(b -> blockIds.add(b.blockId()));

                List<AiFragment> unanchored = new ArrayList<>();
                for (AiFragment f : frags) {
                    if (f.afterBlock() == null || !blockIds.contains(f.afterBlock())) {
                        if (f.afterBlock() != null) {
                            notes.add("Issue #" + issue.issueNo() + ": AI text anchored to unknown block " + f.afterBlock()
                                    + " for section " + secNum + "; placed at the end of the issue.");
                        }
                        unanchored.add(f);
                    }
                }
                for (FilledBlock fb : blocks) {
                    if (anchors != null && anchors.contains(fb.blockId())) {
                        appendTemplateBlock(sb, secNum, fb, ft, sub, globalParaNo, blockIdToRefTag, sourceMap);
                        for (AiFragment f : frags) {
                            if (fb.blockId().equals(f.afterBlock())) {
                                appendAiHtml(sb, secNum, f.html(), issue.issueNo(), c.writer(), sub, globalParaNo, sourceMap);
                            }
                        }
                    }
                }
                for (AiFragment f : unanchored) {
                    appendAiHtml(sb, secNum, f.html(), issue.issueNo(), c.writer(), sub, globalParaNo, sourceMap);
                }
            }
        }
    }

    /** Fragments with every paragraph that restates a reused template block removed (info flag + note). */
    static List<AiFragment> dropAiRestatements(List<AiFragment> frags, List<String> reusedBlockTexts, int issueNo, int secNum,
                                               List<String> flags, List<String> notes) {
        if (reusedBlockTexts.isEmpty()) return frags;
        List<AiFragment> out = new ArrayList<>();
        int dropped = 0;
        for (AiFragment f : frags) {
            ParagraphOverlap.Filtered r = ParagraphOverlap.dropRestatements(f.html(), reusedBlockTexts, ParagraphOverlap.RESTATEMENT_THRESHOLD);
            dropped += r.dropped();
            if (r.html() != null && !r.html().isBlank()) out.add(new AiFragment(f.section(), f.afterBlock(), r.html()));
        }
        if (dropped > 0) {
            addOnce(flags, "info:ai_paragraph_restates_template_block");
            notes.add("Issue #" + issueNo + ": " + dropped + " AI paragraph(s) in section " + secNum
                    + " removed because they restated a template block already printed.");
        }
        return out;
    }

    private void appendTemplateBlock(StringBuilder sb, int secNum, FilledBlock fb, FilledTemplateResult ft, int[] sub,
                                     int[] globalParaNo, Map<String, String> blockIdToRefTag, List<SourceMapEntry> sourceMap) {
        String pNum = secNum + "." + sub[0]++;
        blockIdToRefTag.put(fb.blockId(), pNum);
        String bodyText = fb.filledHtml().replaceAll("^<p>|</p>$", "");
        sb.append("<p>").append(pNum).append(' ').append(bodyText).append("</p>");
        sourceMap.add(new SourceMapEntry(globalParaNo[0]++, secNum, ft.templateId(), ft.templateVersion(), fb.blockId()));
    }

    private static final Pattern AI_PARAGRAPH = Pattern.compile("(?s)<p>(.*?)</p>");
    /** Opening inline tags a writer may put before its own enumerator ("<strong>5. ..."). */
    private static final String OPENING_TAGS = "((?:\\s*<(?:strong|b|em|i)>)*)\\s*";
    /**
     * A leading enumerator the writer added: "5." / "5)" / "(5)" / "(a)" / "a)" / "A." / "(iv)" / "IV." / "4.1" (a
     * multi-level number only before a capital letter or a bracket, so "1.5 lakh" is never cut). Group 2 = the token.
     */
    static final Pattern LEADING_ENUMERATOR = Pattern.compile("^" + OPENING_TAGS
            + "(\\(\\s*(?:\\d{1,2}|[a-zA-Z]|[ivxIVX]{2,5})\\s*\\)|(?:\\d{1,2}|[a-zA-Z]|[ivxIVX]{2,5})[.)]"
            + "|\\d{1,2}(?:\\.\\d{1,2})+\\.?(?=\\s+[A-Z(]))((?:\\s*</(?:strong|b|em|i)>)*)\\s+");
    /** A letter or upper-case roman enumerator ("A.", "(B)", "IV.") that may open a sub-heading. */
    private static final Pattern LETTER_TOKEN = Pattern.compile("^\\(?\\s*(?:[A-Z]|[IVX]{2,5})\\s*[.)]?\\)?$");
    /** A lettered line shorter than this, with no full stop at the end, is a sub-heading. */
    static final int SUBHEADING_MAX_WORDS = 15;

    /**
     * Numbers every top-level &lt;p&gt; of the AI fragment (4.n / 6.n) and records it in the source map. The writer's
     * own enumerator ("5. ...", "(a) ...", "A. ...") is removed first so a paragraph never reads "6.12 5. ...". A short
     * lettered line with no full stop ("A. The nature of the present proceedings") is an unnumbered sub-heading
     * (&lt;h4&gt;, letter kept), not a numbered paragraph.
     */
    private void appendAiHtml(StringBuilder sb, int secNum, String html, int issueNo, String writer, int[] sub,
                              int[] globalParaNo, List<SourceMapEntry> sourceMap) {
        String body = html.trim();
        if (!body.contains("<p>")) {
            body = "<p>" + body + "</p>";
        }
        Matcher m = AI_PARAGRAPH.matcher(body);
        StringBuilder out = new StringBuilder();
        int last = 0;
        while (m.find()) {
            out.append(body, last, m.start());
            last = m.end();
            AiParagraph para = aiParagraph(m.group(1));
            if (para.text().isBlank()) continue;
            if (para.heading()) {
                out.append("<h4>").append(para.text()).append("</h4>");
                continue;
            }
            int k = sub[0]++;
            out.append("<p>").append(secNum).append('.').append(k).append(' ').append(para.text()).append("</p>");
            sourceMap.add(new SourceMapEntry(globalParaNo[0]++, secNum, "AI:" + writer, 0,
                    "AI-ISSUE-" + issueNo + "-S" + secNum + "-P" + k));
        }
        out.append(body.substring(last));
        sb.append(out);
    }

    /** One AI paragraph's text (enumerator removed) and whether it is a lettered sub-heading. */
    record AiParagraph(String text, boolean heading) {}

    /** See {@link #appendAiHtml}: the paragraph's inner HTML without the writer's enumerator, or as a sub-heading. */
    static AiParagraph aiParagraph(String inner) {
        String s = inner.trim();
        Matcher e = LEADING_ENUMERATOR.matcher(s);
        if (!e.find()) return new AiParagraph(s, false);
        String token = e.group(2).trim();
        // "<strong>5.</strong> Text": the tags wrapped only the enumerator and go with it
        String rest = (e.group(3).isBlank() ? e.group(1) : "") + s.substring(e.end());
        String plain = rest.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
        if (LETTER_TOKEN.matcher(token).matches() && !plain.isEmpty() && !plain.matches("(?s).*[.;]$")
                && plain.split(" ").length < SUBHEADING_MAX_WORDS) {
            return new AiParagraph(token + " " + plain, true);
        }
        return new AiParagraph(rest.trim(), false);
    }

    // ------------------------------------------------------------------ Section 05

    /**
     * Section 05. The paragraph count is the largest of: the matcher's para_map (category form
     * {"issue": [2, 3]} or paragraph form {"3": [1]}), the numbered paragraphs found in the notice text,
     * and the paragraphs the AI writers replied to. AI replies are never dropped: a reply to a paragraph
     * beyond what the matcher and the notice text show is printed and raises a warn flag.
     */
    private String buildParaWiseReply(MatchingResult matchingResult, DraftingAgent.DraftingInput input,
                                      List<MatchedIssue> issues, Map<Integer, AiIssueContent> ai,
                                      List<String> missingMarkers, List<String> flags, List<String> notes,
                                      List<LayoutMeta.ParaMeta> paraMetas) {
        Map<String, List<Integer>> paraMap = matchingResult != null && matchingResult.paraMap() != null ? matchingResult.paraMap() : Map.of();

        Map<String, Set<Integer>> categories = new HashMap<>();
        Map<Integer, Set<Integer>> paraToIssues = new TreeMap<>();
        int matcherMax = 0;
        for (Map.Entry<String, List<Integer>> e : paraMap.entrySet()) {
            String key = e.getKey() != null ? e.getKey().trim().toLowerCase() : "";
            List<Integer> values = e.getValue() != null ? e.getValue() : List.of();
            if (PARA_CATEGORIES.contains(key)) {
                for (Integer v : values) {
                    if (v == null || v < 1) continue;
                    categories.computeIfAbsent(key, k -> new HashSet<>()).add(v);
                    matcherMax = Math.max(matcherMax, v);
                }
            } else {
                Matcher km = PARA_KEY.matcher(key);
                if (km.find()) {
                    int p = Integer.parseInt(km.group(1));
                    if (p < 1) continue;
                    Set<Integer> linked = paraToIssues.computeIfAbsent(p, k -> new TreeSet<>());
                    for (Integer v : values) if (v != null) linked.add(v);
                    matcherMax = Math.max(matcherMax, p);
                }
            }
        }
        int noticeParas = NoticeParagraphs.count(input != null ? input.noticeOcrExcerpt() : null);

        // AI para replies, keyed by notice paragraph number
        Map<Integer, List<ParaReply>> aiParaReplies = new TreeMap<>();
        for (MatchedIssue issue : issues) {
            AiIssueContent c = ai.get(issue.issueNo());
            if (c == null || c.fragments() == null) continue;
            for (AiFragment f : c.fragments()) {
                if (f.section() != 5 || f.html() == null) continue;
                Matcher m = PARA_LI.matcher(f.html());
                boolean any = false;
                while (m.find()) {
                    any = true;
                    int p = Integer.parseInt(m.group(1));
                    String text = m.group(3).trim();
                    if (p >= 1 && !text.isEmpty()) {
                        aiParaReplies.computeIfAbsent(p, k -> new ArrayList<>())
                                .add(new ParaReply(subParaLabel(m.group(2)), text, issue.issueNo()));
                    }
                }
                if (!any) {
                    notes.add("Issue #" + issue.issueNo() + ": AI para-wise text was not in 'Para N' form and was not used.");
                }
            }
        }
        int aiMax = aiParaReplies.isEmpty() ? 0 : ((TreeMap<Integer, List<ParaReply>>) aiParaReplies).lastKey();

        int known = Math.max(matcherMax, noticeParas);
        int paraCount = Math.max(known, aiMax);
        if (paraCount == 0) {
            addOnce(missingMarkers, "para_map");
            return "<p>[[MISSING: para_map]]</p>";
        }
        if (aiMax > known) {
            addOnce(flags, "warn:ai_para_beyond_notice");
            notes.add("AI para-wise replies go up to Para " + aiMax + " but the matcher para_map shows " + matcherMax
                    + " and the notice text " + noticeParas + " numbered paragraphs; all AI replies printed, check the numbering.");
        }

        Set<Integer> recordParas = categories.getOrDefault("record", Set.of());
        Set<Integer> issueParas = categories.getOrDefault("issue", Set.of());
        Set<Integer> demandParas = categories.getOrDefault("demand", Set.of());
        Set<Integer> directionParas = categories.getOrDefault("directions", Set.of());
        // matching prompt v3.5: the taxpayer's stance per paragraph; empty for earlier output (today's wording stays)
        Map<Integer, String> stanceByPara = stanceByPara(matchingResult != null ? matchingResult.paraStance() : null);
        // a paragraph that reproduces the law is noted, never denied (whatever the matcher or a writer said)
        Set<Integer> statutoryParas = NoticeParagraphs.statutoryParagraphs(input != null ? input.noticeOcrExcerpt() : null);
        List<Integer> overridden = new ArrayList<>();
        UsedSentences used = new UsedSentences();   // a point made for one paragraph is not repeated for the next

        StringBuilder sb = new StringBuilder();
        sb.append("<p>Point-by-point reply to the paragraphs of the notice:</p><ol>");
        for (int p = 1; p <= paraCount; p++) {
            sb.append("<li><strong>Para ").append(p).append(":</strong> ");
            // the stance of the filing layout's para-wise table (denied -> "See the reply to Issue N")
            String stance;
            List<MatchedIssue> refs = List.of();
            if (statutoryParas.contains(p)) {
                sb.append(STATUTORY_PARA_REPLY);
                stance = LayoutMeta.NOTED;
                if (aiParaReplies.containsKey(p) || IssueMatchingAgent.STANCE_DENIED.equals(stanceByPara.get(p))
                        || (!stanceByPara.containsKey(p) && (paraToIssues.containsKey(p) || issueParas.contains(p) || demandParas.contains(p)))) {
                    overridden.add(p);
                }
            } else if (aiParaReplies.containsKey(p)) {
                String reply = paraReplyHtml(p, aiParaReplies.get(p), used);
                sb.append(!reply.isEmpty() ? reply : replyWithRefs("Denied", linkedIssues(p, paraToIssues, issues)));
                String plain = reply.replaceAll("<[^>]+>", " ").trim().toLowerCase(Locale.ROOT);
                stance = plain.startsWith("admitted") ? LayoutMeta.ADMITTED
                        : plain.startsWith("noted") || plain.startsWith("matter of record") ? LayoutMeta.NOTED : LayoutMeta.DENIED;
                Set<Integer> writers = new TreeSet<>();
                for (ParaReply r : aiParaReplies.get(p)) if (r.issueNo() > 0) writers.add(r.issueNo());
                refs = writers.isEmpty() ? linkedIssues(p, paraToIssues, issues) : issuesByNumber(writers, p, issues);
            } else if (stanceByPara.containsKey(p)) {
                sb.append(stanceReply(stanceByPara.get(p), p, paraToIssues, issues));
                String st = stanceByPara.get(p);
                stance = IssueMatchingAgent.STANCE_ADMITTED.equals(st) ? LayoutMeta.ADMITTED
                        : IssueMatchingAgent.STANCE_NOT_APPLICABLE.equals(st) ? LayoutMeta.NOTED : LayoutMeta.DENIED;
                refs = linkedIssues(p, paraToIssues, issues);
            } else if (paraToIssues.containsKey(p)) {
                refs = issuesByNumber(paraToIssues.get(p), p, issues);
                sb.append(denialWithRefs(refs));
                stance = LayoutMeta.DENIED;
            } else if (issueParas.contains(p)) {
                refs = issuesForPara(p, issues);
                sb.append(denialWithRefs(refs));
                stance = LayoutMeta.DENIED;
            } else if (demandParas.contains(p)) {
                sb.append("Denied. The proposals in this paragraph are not sustainable for the reasons set out in Sections 04 and 06.");
                stance = LayoutMeta.DENIED;
                refs = issues.stream().filter(i -> !i.isDefect()).toList();
            } else if (directionParas.contains(p)) {
                sb.append("Noted. This reply is submitted in compliance with the direction.");
                stance = LayoutMeta.NOTED;
            } else if (recordParas.contains(p)) {
                sb.append("Matter of record; no comments.");
                stance = LayoutMeta.NOTED;
            } else {
                sb.append("[[PARTNER: reply to Para ").append(p).append(" (paragraph not classified)]]");
                stance = LayoutMeta.PARTNER;
            }
            sb.append("</li>");
            if (paraMetas != null) {
                paraMetas.add(new LayoutMeta.ParaMeta(p, stance,
                        LayoutMeta.DENIED.equals(stance) ? refs.stream().map(MatchedIssue::issueNo).toList() : List.of()));
            }
        }
        sb.append("</ol>");
        if (!statutoryParas.isEmpty()) {
            addOnce(flags, "info:statutory_para_noted");
            notes.add("Para-wise reply: notice para(s) " + statutoryParas + " reproduce statutory provisions and are Noted by code"
                    + (overridden.isEmpty() ? "." : " (a denial / AI reply replaced on para(s) " + overridden + ")."));
        }
        return sb.toString();
    }

    /**
     * The matcher's {@code para_stance} by whole paragraph number: a whole-paragraph key ("3", "Para 3") wins over
     * a sub-paragraph key ("3.1", "3(a)") of the same paragraph; keys that name no paragraph number are dropped.
     */
    static Map<Integer, String> stanceByPara(Map<String, String> paraStance) {
        if (paraStance == null || paraStance.isEmpty()) return Map.of();
        Map<Integer, String> out = new HashMap<>();
        Set<Integer> whole = new HashSet<>();
        for (Map.Entry<String, String> e : paraStance.entrySet()) {
            String key = e.getKey() != null ? e.getKey().trim() : "";
            String stance = e.getValue();
            if (stance == null || !IssueMatchingAgent.PARA_STANCES.contains(stance)) continue;
            Matcher km = PARA_KEY.matcher(key);
            if (!km.find()) continue;
            int p = Integer.parseInt(km.group(1));
            if (p < 1) continue;
            boolean isWhole = km.end() == key.length();
            if (isWhole) {
                out.put(p, stance);
                whole.add(p);
            } else if (!whole.contains(p)) {
                out.putIfAbsent(p, stance);
            }
        }
        return out;
    }

    /**
     * Section 05 line for a paragraph with a matcher stance (v3.5): "Admitted." for a factual recital, "Noted." for
     * closing formalities, and for a disputed or explained paragraph a pointer to the issue reply ("Denied. Please
     * refer to the reply to Issue #k at para 4.x." / "Explained. Please refer to ...").
     */
    private static String stanceReply(String stance, int p, Map<Integer, Set<Integer>> paraToIssues, List<MatchedIssue> issues) {
        switch (stance) {
            case IssueMatchingAgent.STANCE_ADMITTED -> {
                return "Admitted.";
            }
            case IssueMatchingAgent.STANCE_NOT_APPLICABLE -> {
                return "Noted.";
            }
            case IssueMatchingAgent.STANCE_EXPLAINED -> {
                return replyWithRefs("Explained", linkedIssues(p, paraToIssues, issues));
            }
            default -> {
                return replyWithRefs("Denied", linkedIssues(p, paraToIssues, issues));
            }
        }
    }

    /** The issues a notice paragraph is linked to: the matcher's para_map entry, else the issues' own notice_paras. */
    private static List<MatchedIssue> linkedIssues(int p, Map<Integer, Set<Integer>> paraToIssues, List<MatchedIssue> issues) {
        if (paraToIssues.containsKey(p)) return issuesByNumber(paraToIssues.get(p), p, issues);
        return issuesForPara(p, issues);   // also the category form ("issue": [p]) and paragraphs with no map entry
    }

    /**
     * One AI reply to a notice paragraph; {@code subPara} is "(c)" / ".1", or "" for the whole paragraph;
     * {@code issueNo} is the issue whose writer gave it (0 when unknown).
     */
    record ParaReply(String subPara, String text, int issueNo) {
        ParaReply(String subPara, String text) {
            this(subPara, text, 0);
        }
    }

    private static String subParaLabel(String raw) {
        return raw == null ? "" : raw.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    /** A sentence of this many words or more is dropped when it repeats (or nearly repeats) one used for another paragraph. */
    static final int REPEAT_MIN_WORDS = 6;
    /** Word-set overlap (Jaccard) at which two long sentences are the same point. */
    static final double NEAR_REPEAT_JACCARD = 0.85;
    private static final Pattern SENTENCE_SPLIT = Pattern.compile("(?<=[.;!?])\\s+(?=[A-Z(\\[<])");
    /** A bare stance sentence ("Denied.") opens many replies and is never treated as a repeat. */
    private static final Pattern STANCE_ONLY = Pattern.compile("^(?:denied|admitted|noted|explained|not admitted|partly admitted)$");
    /** "* item" / "• item" list items written inline in a paragraph. */
    private static final Pattern INLINE_BULLET = Pattern.compile("\\s+[*•]\\s+");

    /**
     * Sentences already used in Section 05 and the notice paragraph each was first used for. A sentence is a repeat
     * when its normalised text was used before in the same paragraph, or, for a sentence of {@link #REPEAT_MIN_WORDS}
     * words or more, used (exactly or with {@link #NEAR_REPEAT_JACCARD} word overlap) for any paragraph.
     */
    static final class UsedSentences {
        private final Map<String, Integer> exact = new HashMap<>();
        private final List<Map.Entry<Set<String>, Integer>> longOnes = new ArrayList<>();

        /** The paragraph the sentence repeats (its first use), or null when it is new here. */
        Integer repeatOf(String key, int para) {
            if (STANCE_ONLY.matcher(key).matches()) return null;
            Set<String> words = new HashSet<>(Arrays.asList(key.split(" ")));
            boolean isLong = key.split(" ").length >= REPEAT_MIN_WORDS;
            Integer first = exact.get(key);
            if (first != null && (first == para || isLong)) return first;
            if (isLong) {
                for (Map.Entry<Set<String>, Integer> e : longOnes) {
                    if (jaccard(words, e.getKey()) >= NEAR_REPEAT_JACCARD) return e.getValue();
                }
            }
            return null;
        }

        void add(String key, int para) {
            exact.putIfAbsent(key, para);
            if (key.split(" ").length >= REPEAT_MIN_WORDS) longOnes.add(Map.entry(new HashSet<>(Arrays.asList(key.split(" "))), para));
        }

        private static double jaccard(Set<String> a, Set<String> b) {
            Set<String> union = new HashSet<>(a);
            union.addAll(b);
            Set<String> both = new HashSet<>(a);
            both.retainAll(b);
            return union.isEmpty() ? 0 : (double) both.size() / union.size();
        }
    }

    /**
     * The Section 05 reply to notice paragraph {@code para} from the AI replies of one or more issues: whole-paragraph
     * replies first, then sub-paragraph replies in sub-para order ((a), (b), (c) / .1, .2). One reply is printed as it
     * is ("As to Para 2(c): ..." when it answers a sub-para); several are one sub-entry each, labelled "As to Para 2(a):"
     * (or "As to Issue #k:" when the sub-para is not known). A sentence that repeats one already used in this section
     * ({@link UsedSentences}) is dropped; a reply left empty by that refers to the paragraph answered first. Inline
     * "* item" lists become real bullets.
     */
    static String paraReplyHtml(int para, List<ParaReply> replies, UsedSentences used) {
        List<ParaReply> ordered = new ArrayList<>();
        for (ParaReply r : replies) if (r.subPara().isEmpty()) ordered.add(r);
        List<ParaReply> labelled = new ArrayList<>();
        for (ParaReply r : replies) if (!r.subPara().isEmpty()) labelled.add(r);
        labelled.sort(Comparator.comparing(ParaReply::subPara, ReplyAssemblyService::compareSubPara));   // stable
        ordered.addAll(labelled);

        List<String[]> entries = new ArrayList<>();   // {label, body}
        Set<String> labels = new HashSet<>();
        for (ParaReply r : ordered) {
            StringBuilder kept = new StringBuilder();
            Integer repeatsPara = null;
            for (String sentence : SENTENCE_SPLIT.split(r.text())) {
                String key = sentence.replaceAll("<[^>]+>", " ").toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
                if (key.isEmpty()) continue;
                Integer first = used.repeatOf(key, para);
                if (first != null) {
                    if (first != para && repeatsPara == null) repeatsPara = first;
                    continue;
                }
                used.add(key, para);
                if (kept.length() > 0) kept.append(' ');
                kept.append(sentence.trim());
            }
            String body;
            if (kept.length() > 0) {
                body = endSentence(kept.toString());
                if (repeatsPara != null) body += " See also the reply to Para " + repeatsPara + " above.";
            } else if (repeatsPara != null) {
                body = "Please refer to the reply to Para " + repeatsPara + " above.";
            } else {
                continue;   // only repeats of this paragraph's own sentences
            }
            String label = !r.subPara().isEmpty() ? "As to Para " + para + r.subPara()
                    : r.issueNo() > 0 ? "As to Issue #" + r.issueNo() : "";
            if (!label.isEmpty() && !labels.add(label) && r.issueNo() > 0) label += " (Issue #" + r.issueNo() + ")";
            entries.add(new String[]{label, inlineBulletsToList(body)});
        }
        if (entries.isEmpty()) return "";
        if (entries.size() == 1) {
            String[] e = entries.get(0);
            return e[0].startsWith("As to Para ") ? e[0] + ": " + e[1] : e[1];
        }
        StringBuilder sb = new StringBuilder("<ul>");
        for (String[] e : entries) {
            sb.append("<li>");
            if (!e[0].isEmpty()) sb.append("<strong>").append(e[0]).append(":</strong> ");
            sb.append(e[1]).append("</li>");
        }
        return sb.append("</ul>").toString();
    }

    /**
     * Text with "* item" / "• item" list items written inline ("... inconsistent: * the CGST entries ... * the SGST
     * entries ...") as a lead-in followed by a real &lt;ul&gt; list; text without such items is returned unchanged.
     */
    static String inlineBulletsToList(String text) {
        if (text == null) return null;
        String[] parts = INLINE_BULLET.split(" " + text.trim(), -1);
        if (parts.length < 2) return text;
        StringBuilder sb = new StringBuilder(parts[0].trim());
        sb.append("<ul>");
        int items = 0;
        for (int i = 1; i < parts.length; i++) {
            String item = parts[i].trim();
            if (item.isEmpty()) continue;
            sb.append("<li>").append(item).append("</li>");
            items++;
        }
        return items == 0 ? text : sb.append("</ul>").toString();
    }

    private static int compareSubPara(String a, String b) {
        String na = a.replaceAll("[^a-z0-9]", "");
        String nb = b.replaceAll("[^a-z0-9]", "");
        if (na.matches("\\d+") && nb.matches("\\d+")) return Integer.compare(Integer.parseInt(na), Integer.parseInt(nb));
        return na.length() != nb.length() ? Integer.compare(na.length(), nb.length()) : na.compareTo(nb);
    }

    private static String endSentence(String s) {
        String t = s.trim();
        String plain = t.replaceAll("(?:</[a-z]+>\\s*)+$", "");
        return plain.matches("(?s).*[.;:!?)\\]]$") ? t : t + ".";
    }

    /** The matched issues with the given numbers; falls back to {@link #issuesForPara} when none match. */
    private static List<MatchedIssue> issuesByNumber(Set<Integer> issueNos, int p, List<MatchedIssue> issues) {
        List<MatchedIssue> hits = new ArrayList<>();
        for (MatchedIssue issue : issues) {
            if (issueNos.contains(issue.issueNo())) hits.add(issue);
        }
        return hits.isEmpty() ? issuesForPara(p, issues) : hits;
    }

    /** Issues whose notice paragraphs include {@code p}; all issues when Stage 1 did not link paragraphs. */
    private static List<MatchedIssue> issuesForPara(int p, List<MatchedIssue> issues) {
        List<MatchedIssue> hits = new ArrayList<>();
        for (MatchedIssue issue : issues) {
            if (issue.noticeParas() != null && issue.noticeParas().stream().anyMatch(ref -> refersToPara(ref, p))) {
                hits.add(issue);
            }
        }
        return hits.isEmpty() ? issues : hits;
    }

    private static boolean refersToPara(String ref, int p) {
        Matcher m = Pattern.compile("\\d+").matcher(ref != null ? ref : "");
        while (m.find()) {
            if (Integer.parseInt(m.group()) == p) return true;
        }
        return false;
    }

    private static String denialWithRefs(List<MatchedIssue> issues) {
        return replyWithRefs("Denied", issues);
    }

    /** "{verb}. Please refer to the reply to Issue #k at para 4.x." (one issue) or the several-issues form. */
    private static String replyWithRefs(String verb, List<MatchedIssue> issues) {
        if (issues.isEmpty()) {
            return verb + ", for the reasons stated in Section 04.";
        }
        if (issues.size() == 1) {
            int n = issues.get(0).issueNo();
            return verb + ". Please refer to the reply to Issue #" + n + " at para {{ref:ISSUE-" + n + "}}.";
        }
        List<String> labels = new ArrayList<>();
        List<String> refs = new ArrayList<>();
        for (MatchedIssue i : issues) {
            labels.add("#" + i.issueNo());
            refs.add("{{ref:ISSUE-" + i.issueNo() + "}}");
        }
        return verb + ", for the reasons stated in reply to Issues " + joinAnd(labels) + " at paras " + joinAnd(refs) + ".";
    }

    // ------------------------------------------------------------------ Documents

    private static List<String> collectDocuments(List<MatchedIssue> issues, Map<Integer, FilledTemplateResult> templateMap,
                                                 Map<Integer, AiIssueContent> ai, Map<Integer, Set<String>> anchoredBlocks) {
        LinkedHashMap<String, String> docs = new LinkedHashMap<>();
        for (MatchedIssue issue : issues) {
            FilledTemplateResult ft = templateMap.get(issue.issueNo());
            AiIssueContent c = ai.get(issue.issueNo());
            IssueMode mode = modeFor(issue, ft);
            boolean templateUsed = mode == IssueMode.TEMPLATE
                    || (mode == IssueMode.AI && !anchoredBlocks.getOrDefault(issue.issueNo(), Set.of()).isEmpty());
            if (templateUsed && ft != null && ft.documents() != null) {
                for (String d : ft.documents()) docs.putIfAbsent(d.trim().toLowerCase(), d.trim());
            }
            if (mode == IssueMode.AI && c != null && c.documents() != null) {
                for (String d : c.documents()) docs.putIfAbsent(d.trim().toLowerCase(), d.trim());
            }
        }
        // the same document listed by several issues (or worded slightly differently) is listed once
        return DraftTextCleanup.mergeNearDuplicateDocuments(DraftTextCleanup.dedupeDocuments(new ArrayList<>(docs.values())));
    }

    // ------------------------------------------------------------------ Helpers

    /**
     * The "Total tax demand" row of the reply's summary table (late fee, interest and penalty follow on rows of their
     * own): the tax the notice's demand lines state; the printed total when the notice has no tax line.
     */
    static String taxTotalForTable(DemandTotals.Reconciliation rec, String printedTotal) {
        BigDecimal tax = rec != null ? rec.byKind().get(DemandTotals.AmountKind.TAX) : null;
        if (tax != null) return TemplateFillService.formatIndianCurrency(tax);
        return printedTotal;
    }

    /** The provision the notice is issued under, from the notice record; never a stage default. */
    public static String noticeSection(DraftingAgent.DraftingInput input) {
        return formatNoticeSection(noticeRecordSection(input));
    }

    /**
     * The provision the draft names (sections 01 / 02 / 12 / 13 / 14): {@link #resolveNoticeSection} over the
     * matcher's result and the notice record, "[[MISSING: notice_section]]" when neither has one. Never a default.
     */
    public static String noticeSection(MatchingResult mr, DraftingAgent.DraftingInput input) {
        // a section the notice text states in its heading (NoticeHeaderReader) wins over the matcher's reading
        Object strong = input != null && input.notice() != null ? input.notice().get("section_strong") : null;
        if (Boolean.TRUE.equals(strong) && noticeRecordSection(input) != null) return formatNoticeSection(noticeRecordSection(input));
        return formatNoticeSection(resolveNoticeSection(mr, noticeRecordSection(input)));
    }

    private static String formatNoticeSection(String sec) {
        if (sec == null || sec.isBlank()) {
            return "[[MISSING: notice_section]]";
        }
        String s = sec.trim();
        return s.matches("\\d+[A-Z]?(\\(.*)?") ? "Section " + s : s;
    }

    /** The notice record's {@code section} (from the header / triage), or null. */
    static String noticeRecordSection(DraftingAgent.DraftingInput input) {
        Object sec = input != null && input.notice() != null ? input.notice().get("section") : null;
        return sec == null || sec.toString().isBlank() ? null : sec.toString().trim();
    }

    /**
     * A provision a department document is issued under (interest letter, refund, assessment, SCN, order, penalty,
     * detention, anti-profiteering), as "Section N" with its sub-section: a charging provision such as Section 16(4)
     * is what an issue is about, never what the document is issued under.
     */
    private static final Pattern PROCEEDING_PROVISION = Pattern.compile(
            "(?i)\\b(?:section|sec\\.?|u/s\\.?)\\s*(50|54|61|62|63|64|73|74A|74|75|76|122|125|129|130|171)\\b(\\(\\d+[A-Za-z]?\\))?");

    /**
     * The provision the input document is issued under, in order: the matcher's reading of the document (its notice
     * block carries no section, so the {@code legal_section} of the main issue: the first demand issue that has one,
     * when it names a proceeding provision), then the notice record's section (the one the StageDetector used).
     * Null when neither gives one; never a hard-coded Section 73.
     */
    public static String resolveNoticeSection(MatchingResult mr, String noticeRecordSection) {
        String fromMatcher = mainIssueProvision(mr);
        if (fromMatcher != null) return fromMatcher;
        return noticeRecordSection != null && !noticeRecordSection.isBlank() ? noticeRecordSection.trim() : null;
    }

    static String mainIssueProvision(MatchingResult mr) {
        if (mr == null || mr.issues() == null) return null;
        for (MatchedIssue issue : mr.issues()) {
            if (issue.isDefect() || issue.isConsequential() || issue.facts() == null) continue;
            Object legal = issue.facts().get("legal_section");
            if (legal == null || legal.toString().isBlank() || "null".equalsIgnoreCase(legal.toString().trim())) continue;
            Matcher m = PROCEEDING_PROVISION.matcher(legal.toString());
            // the main issue is the first demand issue with a provision; a charging provision only falls back
            return m.find() ? "Section " + m.group(1).toUpperCase(Locale.ROOT) + (m.group(2) != null ? m.group(2) : "") : null;
        }
        return null;
    }

    /** True when the two sections name the same provision number (sub-sections and wording ignored). */
    public static boolean sameProvision(String a, String b) {
        return Objects.equals(provisionNumber(a), provisionNumber(b));
    }

    private static String provisionNumber(String s) {
        if (s == null) return null;
        Matcher m = Pattern.compile("(?i)(\\d+[A-Z]?)").matcher(s);
        return m.find() ? m.group(1).toUpperCase(Locale.ROOT) : null;
    }

    /** What the input document is (SCN, order, letter, intimation, notice) from its document type and heading, or null. */
    static StageResolver.DocumentKind documentKind(DraftingAgent.DraftingInput input) {
        Object type = input != null && input.notice() != null ? input.notice().get("document_type") : null;
        return StageResolver.documentKind(type != null ? type.toString() : null, input != null ? input.noticeOcrExcerpt() : null);
    }

    /** True for a document that is not a show cause notice (an order, letter, intimation or other notice). */
    private static boolean isNonScn(StageResolver.DocumentKind kind) {
        return kind != null && kind != StageResolver.DocumentKind.SCN;
    }

    private static String lawName(DraftingAgent.DraftingInput input) {
        String law = input != null ? input.law() : null;
        if (law == null || law.isBlank()) return "CGST Act, 2017";
        return law.matches(".*\\b(19|20)\\d{2}\\b.*") ? law.trim() : law.trim() + ", 2017";
    }

    private static String issueFactsLabel(MatchedIssue issue) {
        if (issue.facts() == null) return "";
        List<String> parts = new ArrayList<>();
        Object legal = issue.facts().get("legal_section");
        if (legal != null && !legal.toString().isBlank()) parts.add(legal.toString().trim());
        Object amt = issue.facts().get("amount");
        if (amt != null) {
            try {
                parts.add("amount involved: " + TemplateFillService.formatIndianCurrency(new BigDecimal(amt.toString())));
            } catch (NumberFormatException ignored) {
                // non-numeric amount from extraction: leave it out rather than print raw text
            }
        }
        return String.join("; ", parts);
    }

    /** Tax period: matcher notice block, then the notice record, then the issues' extracted periods. */
    private static String taxPeriod(MatchedNoticeInfo noticeInfo, DraftingAgent.DraftingInput input, List<MatchedIssue> issues) {
        if (noticeInfo != null && noticeInfo.taxPeriod() != null && !noticeInfo.taxPeriod().isBlank()
                && !"null".equalsIgnoreCase(noticeInfo.taxPeriod().trim())) {
            return noticeInfo.taxPeriod().trim();
        }
        Object fromNotice = input != null && input.notice() != null ? input.notice().get("tax_period") : null;
        if (fromNotice != null && !fromNotice.toString().isBlank()) return fromNotice.toString().trim();
        Set<String> periods = new LinkedHashSet<>();
        for (MatchedIssue issue : issues) {
            Object p = issue.facts() != null ? issue.facts().get("period") : null;
            if (p != null && !p.toString().isBlank() && !"null".equalsIgnoreCase(p.toString().trim())) periods.add(p.toString().trim());
        }
        return periods.isEmpty() ? null : String.join(", ", periods);
    }

    /** Date the client received the notice: from the notice record (intake/triage) or the issue facts; never inferred. */
    private static String dateOfReceipt(DraftingAgent.DraftingInput input, List<MatchedIssue> issues) {
        Map<String, Object> notice = input != null && input.notice() != null ? input.notice() : Map.of();
        for (String key : List.of("date_of_receipt", "receipt_date")) {
            Object v = notice.get(key);
            if (v != null && !v.toString().isBlank()) return formatDateStr(v.toString().trim());
        }
        for (MatchedIssue issue : issues) {
            Object v = issue.facts() != null ? issue.facts().get("date_of_receipt") : null;
            if (v != null && !v.toString().isBlank() && !"null".equalsIgnoreCase(v.toString().trim())) {
                return formatDateStr(v.toString().trim());
            }
        }
        return null;
    }

    /**
     * State of registration: the registration record's name unless it is blank or a placeholder such as
     * "Unknown State", else the name for the GSTIN's state code. Null when neither gives a real name.
     */
    static String registrationState(DraftingAgent.DraftingInput input) {
        if (input == null) return null;
        String recorded = input.registrationStateName();
        if (!GstStateCodes.isPlaceholderName(recorded)) return recorded.trim();
        return NoticeHeaderFacts.stateForGstin(input.registrationIdentifier()).orElse(null);
    }

    private static String documentType(DraftingAgent.DraftingInput input) {
        Object type = input != null && input.notice() != null ? input.notice().get("document_type") : null;
        return type != null ? type.toString() : null;
    }

    /**
     * "Rs 1,78,63,659" for the executive summary of a refund notice: the sum of the amounts of its grounds (demand and
     * consequential issues), else the notice block's total, else a [[MISSING]] marker.
     */
    static String refundProposedToBeRejected(List<MatchedIssue> issues, MatchedNoticeInfo noticeInfo) {
        BigDecimal sum = BigDecimal.ZERO;
        boolean any = false;
        for (MatchedIssue issue : issues) {
            if (issue.isDefect() || issue.facts() == null) continue;
            BigDecimal a = NoticeHeaderFacts.parseAmount(issue.facts().get("amount"));
            if (a != null && a.signum() > 0) {
                sum = sum.add(a);
                any = true;
            }
        }
        if (any) return TemplateFillService.formatIndianCurrency(sum);
        if (noticeInfo != null && noticeInfo.totalDemandAmount() != null) {
            return TemplateFillService.formatIndianCurrency(BigDecimal.valueOf(noticeInfo.totalDemandAmount()));
        }
        return "[[MISSING: refund_amount]]";
    }

    /**
     * The refund amount of a refund notice's prayer: the issue amount when exactly one ground carries one, else the
     * amount the notice names after "refund" / "Refund Application" / "for Rs." in its head; null when neither.
     */
    public static String prayerRefundAmount(List<MatchedIssue> issues, String noticeText) {
        List<BigDecimal> amounts = new ArrayList<>();
        for (MatchedIssue issue : issues) {
            if (issue.isDefect() || issue.facts() == null) continue;
            BigDecimal a = NoticeHeaderFacts.parseAmount(issue.facts().get("amount"));
            if (a != null && a.signum() > 0) amounts.add(a);
        }
        if (amounts.size() == 1) return TemplateFillService.formatIndianCurrency(amounts.get(0));
        BigDecimal fromText = NoticeHeaderFacts.refundAmountFromText(noticeText);
        return fromText != null ? TemplateFillService.formatIndianCurrency(fromText) : null;
    }

    /** An issue's own text arguing that its ground is not one Section 54 (or its Rules) allows. */
    static final Pattern ARGUES_OUTSIDE_SECTION_54 = Pattern.compile(
            "(?i)\\b(?:outside|beyond)\\s+(?:the\\s+)?(?:(?:scope|ambit|purview|four\\s+corners)\\s+of\\s+)?(?:the\\s+)?Section\\s+54\\b"
            + "|\\bnot\\s+(?:a\\s+)?(?:valid\\s+|lawful\\s+|permissible\\s+)?(?:ground|basis)\\b[^.]{0,60}?\\bSection\\s+54\\b"
            + "|\\bSection\\s+54\\b[^.]{0,60}?\\b(?:does\\s+not\\s+(?:provide|permit|contemplate|authori[sz]e)|not\\s+(?:contemplated|provided))");
    /** Matcher facts that name a ground, in order of preference. */
    private static final List<String> GROUND_LABEL_KEYS = List.of("label", "ground", "title", "allegation", "issue");
    private static final int GROUND_LABEL_MAX_WORDS = 25;

    /**
     * Section 12 of a refund notice (RFD-08): the proper officer is prayed to (a) drop the proposed rejection of the
     * refund named in the notice, ground by ground with each ground's amount when the issues carry one; (b) sanction
     * the refund as claimed; (c) grant a personal hearing before any adverse order; (d) pass any other order. A ground
     * is called outside Section 54 only when its own text (template blocks or AI sections 04 / 06) argues that point.
     */
    static String refundPrayer(List<MatchedIssue> grounds, Map<Integer, FilledTemplateResult> templateMap,
                               Map<Integer, AiIssueContent> ai, String noticeRef, String noticeDate, String rejected,
                               String claimed, String law, List<String> missingMarkers) {
        String rejectedAmount = rejected != null ? rejected : "[[MISSING: refund_amount]]";
        String claimedAmount = claimed != null ? claimed : !rejectedAmount.startsWith("[[") ? rejectedAmount : "[[MISSING: refund_amount]]";
        if (rejectedAmount.startsWith("[[") || claimedAmount.startsWith("[[")) addOnce(missingMarkers, "refund_amount");

        List<String> lines = new ArrayList<>();
        for (MatchedIssue issue : grounds) {
            StringBuilder line = new StringBuilder(groundLabel(issue));
            BigDecimal amount = issue.facts() != null ? NoticeHeaderFacts.parseAmount(issue.facts().get("amount")) : null;
            if (amount != null && amount.signum() > 0) line.append(" (").append(TemplateFillService.formatIndianCurrency(amount)).append(")");
            if (arguesOutsideSection54(issue, templateMap.get(issue.issueNo()), ai.get(issue.issueNo()))) {
                line.append(", which is not a ground for rejection under Section 54 of the ").append(law).append(" and the Rules made thereunder");
            }
            lines.add(line.toString());
        }

        StringBuilder sb = new StringBuilder();
        sb.append("<p>In view of the submissions above, it is most respectfully prayed that the proper officer may be pleased to:</p><ol>");
        sb.append("<li>drop the proposed rejection of the refund of ").append(rejectedAmount).append(" proposed in notice reference ")
          .append(noticeRef).append(" dated ").append(noticeDate);
        if (lines.isEmpty()) {
            sb.append(", on each of the grounds stated therein;");
        } else if (lines.size() == 1) {
            sb.append(", on the ground stated therein, namely ").append(lines.get(0)).append(";");
        } else {
            sb.append(", on each of the grounds stated therein, namely:<ul>");
            for (int i = 0; i < lines.size(); i++) {
                sb.append("<li>").append(lines.get(i)).append(i < lines.size() - 1 ? ";" : ".").append("</li>");
            }
            sb.append("</ul>");
        }
        sb.append("</li>");
        sb.append("<li>sanction the refund of ").append(claimedAmount).append(" as claimed in the refund application;</li>");
        sb.append("<li>grant the noticee an opportunity of personal hearing before any order adverse to the noticee is passed; and</li>");
        sb.append("<li>pass such other order as may be deemed fit in the interest of justice.</li></ol>");
        return sb.toString();
    }

    /** The ground as the matcher names it (its first sentence, at most {@value #GROUND_LABEL_MAX_WORDS} words), else "the ground at Issue #n". */
    static String groundLabel(MatchedIssue issue) {
        Map<String, Object> facts = issue.facts() != null ? issue.facts() : Map.of();
        for (String key : GROUND_LABEL_KEYS) {
            Object v = facts.get(key);
            if (v == null) continue;
            String s = HtmlSanitizer.sanitize(v.toString()).replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
            if (s.isEmpty() || "null".equalsIgnoreCase(s)) continue;
            s = s.split("(?<=[.;])\\s+(?=[A-Z(])")[0].replaceAll("[.;:]+$", "");
            String[] words = s.split(" ");
            if (words.length > GROUND_LABEL_MAX_WORDS) s = String.join(" ", Arrays.copyOf(words, GROUND_LABEL_MAX_WORDS)) + " ...";
            // "Excess ITC ..." reads "excess ITC ..." mid-sentence; an acronym ("ITC from ...") keeps its case
            boolean acronym = s.length() > 1 && Character.isUpperCase(s.charAt(1));
            return (acronym ? s : Character.toLowerCase(s.charAt(0)) + s.substring(1)) + " (Issue #" + issue.issueNo() + ")";
        }
        return "the ground at Issue #" + issue.issueNo();
    }

    /** True when the issue's template blocks or AI text (sections 04 / 06) argue the ground is outside Section 54. */
    static boolean arguesOutsideSection54(MatchedIssue issue, FilledTemplateResult ft, AiIssueContent c) {
        StringBuilder text = new StringBuilder();
        if (ft != null && ft.blocks() != null && modeFor(issue, ft) != IssueMode.MISSING_PERIOD) {
            for (FilledBlock b : ft.blocks()) if (b.filledHtml() != null) text.append(b.filledHtml()).append(' ');
        }
        if (c != null && c.fragments() != null) {
            for (AiFragment f : c.fragments()) {
                if ((f.section() == 4 || f.section() == 6) && f.html() != null) text.append(f.html()).append(' ');
            }
        }
        return ARGUES_OUTSIDE_SECTION_54.matcher(text.toString().replaceAll("<[^>]+>", " ")).find();
    }

    private static String orMissing(String value, String field, List<String> missingMarkers, List<String> flags) {
        if (value != null && !value.isBlank()) return value;
        addOnce(missingMarkers, field);
        addOnce(flags, "warn:missing_" + field);
        return "[[MISSING: " + field + "]]";
    }

    private static String pendingMarker(int issueNo) {
        return "[[PENDING_AI: Issue " + issueNo + " — partial/new, written in Stage 3]]";
    }

    private static String nonBlank(String s, String fallback) {
        return s != null && !s.isBlank() ? s : fallback;
    }

    private static String blankAs(Object v, String fallback) {
        return v == null || v.toString().isBlank() ? fallback : v.toString();
    }

    private static void addOnce(List<String> list, String v) {
        if (!list.contains(v)) list.add(v);
    }

    private static String joinAnd(List<String> items) {
        if (items.size() <= 1) return String.join("", items);
        return String.join(", ", items.subList(0, items.size() - 1)) + " and " + items.get(items.size() - 1);
    }

    /** Fills {{notice.section}}-style placeholders in stage templates; unknown names become [[MISSING: name]]. */
    private static String fillStagePlaceholders(String html, Map<String, String> vars, List<String> missingMarkers) {
        if (html == null) return "";
        Matcher m = STAGE_PLACEHOLDER.matcher(html);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String key = m.group(1);
            String val = vars.get(key);
            if (val == null || val.isBlank()) {
                String name = DraftTextCleanup.markerName(key);
                addOnce(missingMarkers, name);
                val = "[[MISSING: " + name + "]]";
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(val));
        }
        m.appendTail(sb);
        return TemplateFillService.collapseDuplicateCurrency(sb.toString());
    }

    private String getStageSectionOrMissing(
            StageTemplate stageTpl,
            String secKey,
            String stage,
            List<String> missingMarkers,
            List<String> flags
    ) {
        if (stageTpl != null && stageTpl.sections() != null && stageTpl.sections().containsKey(secKey)) {
            String val = stageTpl.sections().get(secKey);
            if (val != null && !val.isBlank()) {
                return val;
            }
        }
        // no fallback to another proceeding's template: placeholder + block flag
        String missingText = "[[MISSING: stage template for " + stage + "]]";
        addOnce(missingMarkers, missingText);
        addOnce(flags, "missing_stage_template_" + stage);
        addOnce(flags, "block:stage_template_missing");
        return "<p>" + missingText + "</p>";
    }

    private String resolveCrossReferences(
            String html,
            Map<String, String> blockIdToRef,
            Map<Integer, String> issueNoToRef
    ) {
        if (html == null) return "";

        Pattern pattern = Pattern.compile("\\{\\{ref:([^}]+)\\}\\}");
        Matcher matcher = pattern.matcher(html);

        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String refKey = matcher.group(1).trim();
            String refValue = "para [ref]";

            if (blockIdToRef.containsKey(refKey)) {
                refValue = blockIdToRef.get(refKey);
            } else if (refKey.startsWith("ISSUE-")) {
                try {
                    int issueNo = Integer.parseInt(refKey.substring(6));
                    if (issueNoToRef.containsKey(issueNo)) {
                        refValue = issueNoToRef.get(issueNo);
                    }
                } catch (NumberFormatException ignored) {}
            }

            matcher.appendReplacement(sb, Matcher.quoteReplacement(refValue));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    public StageTemplate loadStageTemplate(String stage) {
        if (inMemoryStageTemplates.containsKey(stage)) {
            return inMemoryStageTemplates.get(stage);
        }

        if (jdbcTemplate != null) {
            String sql = """
                    SELECT stage, version, effective_from, effective_to, status, sections, approved_by, approved_at, created_at
                    FROM stage_templates
                    WHERE stage = ? AND status IN ('active', 'draft')
                    ORDER BY version DESC
                    LIMIT 1
                    """;
            try {
                List<StageTemplate> list = jdbcTemplate.query(sql, (rs, rowNum) -> {
                    String st = rs.getString("stage");
                    int ver = rs.getInt("version");
                    LocalDate effFrom = rs.getDate("effective_from") != null ? rs.getDate("effective_from").toLocalDate() : null;
                    LocalDate effTo = rs.getDate("effective_to") != null ? rs.getDate("effective_to").toLocalDate() : null;
                    String stat = rs.getString("status");
                    Map<String, String> secMap = parseSectionsJson(rs.getString("sections"));
                    String appBy = rs.getString("approved_by");
                    OffsetDateTime appAt = rs.getObject("approved_at", OffsetDateTime.class);
                    OffsetDateTime crAt = rs.getObject("created_at", OffsetDateTime.class);

                    return new StageTemplate(st, ver, effFrom, effTo, stat, secMap, appBy, appAt, crAt);
                }, stage);

                if (!list.isEmpty()) {
                    return list.get(0);
                }
            } catch (Exception e) {
                log.warn("DB query for stage_templates failed: {}", e.getMessage());
            }
        }
        return null;
    }

    static String formatFullNoticeType(String noticeSec) {
        return formatFullNoticeType(noticeSec, null);
    }

    /**
     * The notice type line. A document that is not a show cause notice (order, letter, intimation, other notice) is
     * "&lt;kind&gt; issued under &lt;section&gt;", never "Show Cause Notice"; an SCN or an unknown kind keeps the
     * earlier wording.
     */
    static String formatFullNoticeType(String noticeSec, StageResolver.DocumentKind kind) {
        if (noticeSec == null || noticeSec.isBlank()) return "[[MISSING: notice_section]]";
        if (noticeSec.startsWith("[[") || noticeSec.startsWith("Show Cause Notice") || noticeSec.startsWith("Intimation of Discrepancy")) {
            return noticeSec;
        }
        if (isNonScn(kind)) {
            return kind.label() + " issued under " + (noticeSec.startsWith("Section") ? noticeSec : "Section " + noticeSec);
        }
        if (noticeSec.matches(".*\\b7[34]A?\\b.*")) {
            return "Show Cause Notice under " + (noticeSec.startsWith("Section") ? noticeSec : "Section " + noticeSec);
        }
        if (noticeSec.contains("ASMT")) {
            return "Intimation of Discrepancy under " + noticeSec;
        }
        return "Notice under " + noticeSec;
    }

    private String formatDueDateStr(String dateStr, String receiptDate, List<String> missingMarkers) {
        if (dateStr == null || dateStr.isBlank()) {
            addOnce(missingMarkers, "reply_due_date");
            return "[[MISSING: reply_due_date]]";
        }
        String trimmed = dateStr.trim();
        if (trimmed.matches("\\d{4}-\\d{2}-\\d{2}.*") || trimmed.matches("\\d{2}-\\d{2}-\\d{4}")) {
            return formatDateStr(trimmed);
        }
        // Keep the notice's own trigger event ("from service", "from receipt"); default to receipt
        Matcher days = Pattern.compile("(?i)(\\d+)\\s*days?(?:\\s+(?:from|of)\\s+(?:the\\s+)?(?:date\\s+of\\s+)?(service|receipt|issue))?").matcher(trimmed);
        if (days.find()) {
            String event = days.group(2) != null ? days.group(2).toLowerCase() : "receipt";
            if ("receipt".equals(event) && receiptDate != null) {
                return "Within " + days.group(1) + " days from receipt (date of receipt: " + receiptDate + ")";
            }
            addOnce(missingMarkers, "date_of_" + event);
            return "Within " + days.group(1) + " days from " + event + " (date of " + event + ": [[MISSING: date_of_" + event + "]])";
        }
        addOnce(missingMarkers, "reply_due_date");
        return "[[MISSING: reply_due_date]]";
    }

    /**
     * The client record's legal name, else the name the notice gives next to the taxpayer GSTIN
     * ({@link NoticeHeaderFacts#taxpayerLegalName}); null when neither (the MISSING marker stays).
     */
    static String clientLegalName(DraftingAgent.DraftingInput input) {
        if (input == null) return null;
        if (input.clientLegalName() != null && !input.clientLegalName().isBlank()) return input.clientLegalName();
        return NoticeHeaderFacts.taxpayerLegalName(input.noticeOcrExcerpt(), input.registrationIdentifier());
    }

    private static String formatClientName(String name) {
        if (name == null || name.isBlank()) return "[[MISSING: client_legal_name]]";
        if (name.startsWith("M/s ") || name.startsWith("M/S ")) return name;
        return "M/s " + name;
    }

    private static String formatDateStr(String dateStr) {
        if (dateStr == null || dateStr.isBlank()) return "[[MISSING: issue_date]]";
        if (dateStr.matches("\\d{4}-\\d{2}-\\d{2}.*")) {
            try {
                LocalDate ld = LocalDate.parse(dateStr.substring(0, 10));
                return ld.format(DateTimeFormatter.ofPattern("dd-MM-yyyy"));
            } catch (Exception ignored) {}
        }
        return dateStr;
    }

    private Map<String, String> parseSectionsJson(String json) {
        if (json == null || json.isBlank() || "{}".equals(json.trim())) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, String>>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }
}
