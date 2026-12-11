package com.noticedesk.api.service.matching;

import com.noticedesk.api.agent.AssumedFact;
import com.noticedesk.api.agent.CitationVerificationAgent;
import com.noticedesk.api.agent.CitationVerificationAgent.VerifiedCitation;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchingResult;
import com.noticedesk.api.model.matching.DraftCheckResult;
import com.noticedesk.api.service.matching.ReplyAssemblyService.AssembledReplyResult;
import com.noticedesk.api.service.matching.ReplyAssemblyService.AssembledSection;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
public class DraftCheckService {

    private static final Pattern CURLY_PLACEHOLDER = Pattern.compile("\\{\\{([^}]+)\\}\\}");
    private static final Pattern UNRESOLVED_REF = Pattern.compile("\\[ref\\]", Pattern.CASE_INSENSITIVE);
    // "null and void" is a legal phrase, not a leaked null value
    private static final Pattern NULL_VALUE = Pattern.compile("\\bnull\\b(?!\\s+and\\s+void)", Pattern.CASE_INSENSITIVE);
    private static final Pattern STRAY_MARKER = Pattern.compile("\\[\\[(?!MISSING:|CONFIRM:|PENDING_AI:|PARTNER:)[^\\]]{0,40}");
    private static final Pattern INTERNAL_TEXT = Pattern.compile(
            "(?i)no template available|no_template_available|\\bCARD-\\d+\\b|\\bTPL-[A-Z0-9-]+|\\bBLK-[A-Z0-9-]+"
            + "|match status|strength note|\\[STUB\\b|\\b(?:opus|sonnet|haiku|claude|gpt-?\\d*|gemini)\\b");
    private static final Pattern SECTION_73_PROCEEDING = Pattern.compile("(?i)section\\s+73\\b");
    private static final Pattern SECTION_74_PROCEEDING = Pattern.compile("(?i)section\\s+74A?\\b");
    /** "Section 73", "Section 73(1)", "Section 73 of the CGST Act, 2017". */
    private static final String S73 = "section\\s+73(?!\\d)(?:\\s*\\(\\s*\\d+\\s*\\))?(?:\\s+of\\s+the\\s+[A-Z]+\\s+act(?:\\s*,\\s*\\d{4})?)?";
    /**
     * The standard Section 74 -> 73 fallback argument of a Section 74 reply ("the matter, if at all, falls under Section
     * 73", "only under Section 73", "Section 73 and not Section 74", "invoke Section 73", re-determination under
     * Section 73): such a mention is not a wrong proceeding.
     */
    static final Pattern SECTION_73_FALLBACK = Pattern.compile("(?i)"
            + "\\bfall(?:s|ing)?\\b[^.;]{0,40}?\\b(?:under|within)\\s+" + S73
            + "|\\b(?:if\\s+at\\s+all|at\\s+best|at\\s+the\\s+most|at\\s+most|only)\\s*,?\\s*(?:\\w+\\s+){0,3}?(?:under|within|in\\s+terms\\s+of)\\s+" + S73
            + "|" + S73 + "\\s*,?\\s*(?:and|but)\\s+not\\s+(?:under\\s+)?section\\s+74A?\\b"
            + "|\\binvok\\w*\\s+(?:only\\s+)?" + S73
            + "|\\bre-?determin\\w*\\s+(?:\\w+\\s+){0,4}?under\\s+" + S73
            + "|\\bnot\\s+(?:under\\s+)?section\\s+74A?\\b[^.;]{0,20}?\\bbut\\s+(?:under\\s+)?" + S73);

    private final NamedParameterJdbcTemplate jdbcTemplate;

    /**
     * Executes all 7 deterministic code checks on assembled reply.
     * Returns list of DraftCheckResult with severity ('block', 'warn', 'info').
     */
    public List<DraftCheckResult> runAllChecks(
            MatchingResult matchingResult,
            AssembledReplyResult assemblyResult
    ) {
        return runAllChecks(matchingResult, assemblyResult, null, null);
    }

    /**
     * @param noticeSection the provision the notice is issued under (e.g. "Section 171"); null skips the
     *                      proceeding-consistency check
     * @param stage         the stage template used (e.g. "scn_73")
     */
    public List<DraftCheckResult> runAllChecks(
            MatchingResult matchingResult,
            AssembledReplyResult assemblyResult,
            String noticeSection,
            String stage
    ) {
        return runAllChecks(matchingResult, assemblyResult, noticeSection, stage, null);
    }

    /** "Total Demand Amount: Rs 4,49,46,680" / "Total Amount Demanded:</strong> Rs ..." as stated in the reply. */
    private static final Pattern STATED_TOTAL = Pattern.compile(
            "(?i)total\\s+(?:demand\\s+amount|amount\\s+demanded|demand)\\s*:?\\s*(?:<[^>]+>\\s*)*(?:Rs\\.?|INR|₹)\\s*([\\d,]+(?:\\.\\d+)?)");

    /**
     * As {@link #runAllChecks(MatchingResult, AssembledReplyResult, String, String)}; with the notice text, the
     * figure check also compares the stated total demand with the notice's demand clauses.
     */
    public List<DraftCheckResult> runAllChecks(
            MatchingResult matchingResult,
            AssembledReplyResult assemblyResult,
            String noticeSection,
            String stage,
            String noticeText
    ) {
        List<DraftCheckResult> results = new ArrayList<>();

        List<AssembledSection> sections = assemblyResult.sections() != null ? assemblyResult.sections() : List.of();
        List<MatchedIssue> issues = matchingResult.issues() != null ? matchingResult.issues() : List.of();

        // 1. CHECK_ALL_SECTIONS_PRESENT (block)
        Set<Integer> presentSectionNums = new HashSet<>();
        for (AssembledSection s : sections) {
            presentSectionNums.add(s.num());
        }
        boolean all15Present = true;
        List<Integer> missingSectionNums = new ArrayList<>();
        for (int i = 1; i <= 15; i++) {
            if (!presentSectionNums.contains(i)) {
                all15Present = false;
                missingSectionNums.add(i);
            }
        }
        results.add(new DraftCheckResult(
                "CHECK_ALL_SECTIONS_PRESENT",
                "block",
                all15Present,
                Map.of("total_sections", sections.size(), "missing_sections", missingSectionNums)
        ));

        // 2. CHECK_EVERY_ISSUE_ANSWERED (block)
        boolean allIssuesAnswered = true;
        List<Integer> unansweredIssues = new ArrayList<>();
        String sec04Html = getSectionHtml(sections, 4);
        String sec06Html = getSectionHtml(sections, 6);
        String sec07Html = getSectionHtml(sections, 7);   // defect issues are answered as procedural objections

        for (MatchedIssue issue : issues) {
            boolean inSec04 = sec04Html.contains("Issue #" + issue.issueNo()) || sec04Html.contains("PENDING_AI: Issue " + issue.issueNo());
            boolean inSec06 = sec06Html.contains("Issue #" + issue.issueNo()) || sec06Html.contains("PENDING_AI: Issue " + issue.issueNo());
            boolean inSec07 = issue.isDefect()
                    && (sec07Html.contains("Issue #" + issue.issueNo()) || sec07Html.contains("PENDING_AI: Issue " + issue.issueNo()));
            if (!inSec04 && !inSec06 && !inSec07) {
                allIssuesAnswered = false;
                unansweredIssues.add(issue.issueNo());
            }
        }
        results.add(new DraftCheckResult(
                "CHECK_EVERY_ISSUE_ANSWERED",
                "block",
                allIssuesAnswered,
                Map.of("total_issues", issues.size(), "unanswered_issues", unansweredIssues)
        ));

        // 3. CHECK_PARA_MAP_ANSWERED (warn)
        Map<String, List<Integer>> paraMap = matchingResult.paraMap() != null ? matchingResult.paraMap() : Map.of();
        String sec05Html = getSectionHtml(sections, 5);
        boolean paraMapAnswered = !sec05Html.isBlank();
        results.add(new DraftCheckResult(
                "CHECK_PARA_MAP_ANSWERED",
                "block",
                paraMapAnswered,
                Map.of("para_map_categories", new ArrayList<>(new TreeSet<>(paraMap.keySet())))
        ));

        // 4. CHECK_FIGURE_CONSISTENCY (block if amounts differ from facts)
        boolean figuresConsistent = true;
        List<String> figureMismatches = new ArrayList<>();
        String fullReplyHtml = getAllSectionsHtml(sections);

        for (MatchedIssue issue : issues) {
            if (issue.facts() != null && issue.facts().containsKey("amount")) {
                Object amtObj = issue.facts().get("amount");
                if (amtObj != null) {
                    try {
                        double amt = Double.parseDouble(amtObj.toString());
                        long longAmt = Math.round(amt);
                        String formattedAmt = TemplateFillService.formatIndianCurrency(java.math.BigDecimal.valueOf(longAmt));
                        // Check if formatted amount string exists in reply text
                        String cleanNum = String.valueOf(longAmt);
                        if (!fullReplyHtml.contains(cleanNum) && !fullReplyHtml.contains(formattedAmt)) {
                            figuresConsistent = false;
                            figureMismatches.add("Issue #" + issue.issueNo() + " amount " + amt + " not found in reply text");
                        }
                    } catch (Exception ignored) {}
                }
            }
        }
        // the stated total demand (notice block and every "Total Demand Amount" in the reply) against the sum of the
        // issue amounts and the notice's demand clauses: more than 1% apart fails
        // tax / ITC issue amounts only: a late fee, interest or penalty issue is compared with its own clause below
        java.math.BigDecimal issueSum = DemandTotals.sumOfIssueAmounts(issues, noticeText);
        java.math.BigDecimal clauseTotal = DemandTotals.fromDemandClauses(noticeText);
        Set<java.math.BigDecimal> statedTotals = new LinkedHashSet<>();
        if (matchingResult.notice() != null && matchingResult.notice().totalDemandAmount() != null) {
            statedTotals.add(DemandTotals.of(matchingResult.notice().totalDemandAmount()).stripTrailingZeros());
        }
        Matcher statedM = STATED_TOTAL.matcher(fullReplyHtml);
        while (statedM.find()) {
            java.math.BigDecimal v = NoticeHeaderFacts.parseAmount(statedM.group(1));
            if (v != null) statedTotals.add(v.stripTrailingZeros());
        }
        // the reply's total against the notice's own figure: the total it states, else the sum of its demand lines; the tax
        // part is compared tax with tax (issue amounts against the demand clauses). A notice whose only lines are tax and
        // which states no total keeps the comparison of the stated total with both tax sums.
        DemandTotals.Reconciliation rec = DemandTotals.reconcile(noticeText);
        boolean taxOnly = !rec.statedFound() && rec.byKind().keySet().stream().allMatch(k -> k == DemandTotals.AmountKind.TAX);
        if (rec.printed() != null && !taxOnly) {
            String expected = TemplateFillService.formatIndianCurrency(rec.printed());
            // what the reply prints (the notice block's figure is the pipeline's working value, set to the same)
            Set<java.math.BigDecimal> printedTotals = new LinkedHashSet<>();
            Matcher printedM = STATED_TOTAL.matcher(fullReplyHtml);
            while (printedM.find()) {
                java.math.BigDecimal v = NoticeHeaderFacts.parseAmount(printedM.group(1));
                if (v != null) printedTotals.add(v.stripTrailingZeros());
            }
            for (java.math.BigDecimal stated : printedTotals) {
                if (DemandTotals.differ(stated, rec.printed())) {
                    figuresConsistent = false;
                    figureMismatches.add("Total demand " + TemplateFillService.formatIndianCurrency(stated) + " differs from "
                            + (rec.statedFound() ? "the total the notice states " : "the sum of the notice's demand lines ") + expected);
                }
            }
            if (DemandTotals.differ(issueSum, clauseTotal)) {
                figuresConsistent = false;
                figureMismatches.add("The tax in the sum of the issue amounts " + TemplateFillService.formatIndianCurrency(issueSum)
                        + " differs from the tax in the notice's demand clauses " + TemplateFillService.formatIndianCurrency(clauseTotal));
            }
            statedTotals.clear();
        }
        for (java.math.BigDecimal stated : statedTotals) {
            String shown = TemplateFillService.formatIndianCurrency(stated);
            if (DemandTotals.differ(stated, issueSum)) {
                figuresConsistent = false;
                figureMismatches.add("Total demand " + shown + " differs from the sum of the issue amounts "
                        + TemplateFillService.formatIndianCurrency(issueSum));
            }
            if (DemandTotals.differ(stated, clauseTotal)) {
                figuresConsistent = false;
                figureMismatches.add("Total demand " + shown + " differs from the notice's demand clauses "
                        + TemplateFillService.formatIndianCurrency(clauseTotal));
            }
        }
        // late fee / interest / penalty stated in the notice's demand clauses against the same kind in the issue amounts
        List<String> nonTax = DemandTotals.nonTaxMismatches(issues, noticeText);
        if (!nonTax.isEmpty()) {
            figuresConsistent = false;
            figureMismatches.addAll(nonTax);
        }
        Map<String, Object> figureDetails = new LinkedHashMap<>();
        figureDetails.put("mismatches", figureMismatches);
        if (issueSum != null) figureDetails.put("issue_sum", TemplateFillService.formatIndianCurrency(issueSum));
        if (clauseTotal != null) figureDetails.put("demand_clauses", TemplateFillService.formatIndianCurrency(clauseTotal));
        results.add(new DraftCheckResult(
                "CHECK_FIGURE_CONSISTENCY",
                "block",
                figuresConsistent,
                figureDetails
        ));

        // 5. CHECK_NO_UNRESOLVED_PLACEHOLDERS (block): over client-facing sections (all but 13), flags
        //    {{...}}, "[ref]", a bare "null", stray "[[" other than MISSING / PENDING_AI / PARTNER markers,
        //    and internal text (catalogue IDs, errors, stub output, model names).
        String clientFacingHtml = getClientFacingHtml(sections);
        String clientFacingText = clientFacingHtml.replaceAll("<!--.*?-->", "").replaceAll("<[^>]+>", " ");
        Map<String, Object> placeholderDetails = new LinkedHashMap<>();
        placeholderDetails.put("unresolved_placeholders", findAll(CURLY_PLACEHOLDER, clientFacingText, 1));
        placeholderDetails.put("unresolved_refs", findAll(UNRESOLVED_REF, clientFacingText, 0));
        placeholderDetails.put("null_values", findAll(NULL_VALUE, clientFacingText, 0));
        placeholderDetails.put("stray_markers", findAll(STRAY_MARKER, clientFacingText, 0));
        List<String> internalHits = new ArrayList<>();
        for (AssembledSection s : sections) {
            if (s.num() == 13 || s.bodyHtml() == null) continue;
            String text = s.bodyHtml().replaceAll("<!--.*?-->", "").replaceAll("<[^>]+>", " ");
            for (String hit : findAll(INTERNAL_TEXT, text, 0)) {
                internalHits.add("section " + s.num() + ": " + hit);
            }
        }
        placeholderDetails.put("internal_text", internalHits);
        boolean placeholdersClean = placeholderDetails.values().stream().allMatch(v -> ((List<?>) v).isEmpty());
        results.add(new DraftCheckResult(
                "CHECK_NO_UNRESOLVED_PLACEHOLDERS",
                "block",
                placeholdersClean,
                placeholderDetails
        ));

        // 6. CHECK_MARKERS_LIST (block if MISSING, CONFIRM or PENDING_AI markers exist): a CONFIRM marker (a fact a
        //    writer assumed, to be confirmed with the client) is counted like a MISSING marker
        Pattern missingPattern = Pattern.compile("\\[\\[MISSING: ([^\\]]+)\\]\\]");
        Pattern pendingAiPattern = Pattern.compile("\\[\\[PENDING_AI: ([^\\]]+)\\]\\]");

        Matcher missingMatcher = missingPattern.matcher(fullReplyHtml);
        List<String> rawMissing = new ArrayList<>();
        while (missingMatcher.find()) {
            rawMissing.add(missingMatcher.group(1));
        }
        // one entry per data item (normalised key, synonyms merged), shown in its first original wording
        List<String> missingMarkers = DraftTextCleanup.dedupeMarkers(rawMissing);
        List<String> confirmMarkers = DraftTextCleanup.dedupeMarkers(DraftTextCleanup.confirmMarkers(fullReplyHtml));

        Matcher pendingMatcher = pendingAiPattern.matcher(fullReplyHtml);
        List<String> pendingAiMarkers = new ArrayList<>();
        while (pendingMatcher.find()) {
            pendingAiMarkers.add(pendingMatcher.group(1));
        }

        boolean markersClean = missingMarkers.isEmpty() && pendingAiMarkers.isEmpty() && confirmMarkers.isEmpty();
        Map<String, Object> markerDetails = new LinkedHashMap<>();
        markerDetails.put("missing_count", missingMarkers.size());
        markerDetails.put("missing_markers", missingMarkers);
        markerDetails.put("confirm_count", confirmMarkers.size());
        markerDetails.put("confirm_markers", confirmMarkers);
        markerDetails.put("pending_ai_count", pendingAiMarkers.size());
        markerDetails.put("pending_ai_markers", pendingAiMarkers);
        results.add(new DraftCheckResult("CHECK_MARKERS_LIST", "block", markersClean, markerDetails));

        // 7. CHECK_NO_DUPLICATE_BLOCKS (warn)
        List<String> blockIds = new ArrayList<>();
        if (assemblyResult.paragraphSourceMap() != null) {
            for (var entry : assemblyResult.paragraphSourceMap()) {
                if (entry.blockId() != null) {
                    blockIds.add(entry.blockId());
                }
            }
        }
        Set<String> uniqueBlockIds = new HashSet<>(blockIds);
        boolean noDuplicates = blockIds.size() == uniqueBlockIds.size();
        results.add(new DraftCheckResult(
                "CHECK_NO_DUPLICATE_BLOCKS",
                "warn",
                noDuplicates,
                Map.of("total_rendered_blocks", blockIds.size(), "unique_rendered_blocks", uniqueBlockIds.size())
        ));

        // 8. CHECK_PROCEEDING_CONSISTENT (block): the code-built notice description (sections 01/02/14),
        //    the prayer (12) and the filing checklist (15) must name the notice's own provision, and the stage
        //    template must belong to the same proceeding. AI-written legal text and document lists are not
        //    read: a Section 74 reply may rightly discuss Section 73 (e.g. the Section 75(2) fallback).
        if (noticeSection != null && !noticeSection.isBlank()) {
            List<String> problems = new ArrayList<>();
            boolean is73 = noticeSection.matches(".*\\b73\\b.*");
            boolean is74 = noticeSection.matches(".*\\b74A?\\b.*");
            for (int secNum : new int[]{1, 2, 12, 14, 15}) {
                String text = withoutFreeText(getSectionHtml(sections, secNum));
                // a Section 74 reply's fallback argument names Section 73 rightly; a Section 73 template does not
                String for73 = is74 ? SECTION_73_FALLBACK.matcher(text.replaceAll("<[^>]+>", " ")).replaceAll(" ") : text;
                if (!is73 && SECTION_73_PROCEEDING.matcher(for73).find()) {
                    problems.add("section " + secNum + " refers to Section 73 but the notice is under " + noticeSection);
                }
                if (!is74 && SECTION_74_PROCEEDING.matcher(text).find()) {
                    problems.add("section " + secNum + " refers to Section 74 but the notice is under " + noticeSection);
                }
            }
            if (stage != null) {
                String st = stage.toLowerCase();
                if ((st.startsWith("scn_73") && !is73) || (st.startsWith("scn_74") && !is74)) {
                    problems.add("stage template '" + stage + "' does not match the notice provision " + noticeSection
                            + "; review Sections 12 and 15");
                }
            }
            results.add(new DraftCheckResult(
                    "CHECK_PROCEEDING_CONSISTENT",
                    "block",
                    problems.isEmpty(),
                    Map.of("notice_section", noticeSection, "stage", stage != null ? stage : "", "problems", problems)
            ));
        }

        return results;
    }

    /** Check name of {@link #assumedFactsCheck}. */
    public static final String CHECK_ASSUMED_FACTS = "CHECK_ASSUMED_FACTS";

    /**
     * Stage 3 check (warn, never block) listing every fact the AI writers assumed: the {@code assumed_facts} they
     * returned (as "Issue #n: fact" lines, with the sentence each supports) and the [[CONFIRM: ...]] markers found in
     * the draft (de-duplicated). Passes when there is neither. The partner confirms each fact with the client; the
     * CONFIRM markers themselves also fail CHECK_MARKERS_LIST (block) until they are resolved.
     *
     * @param assumedFacts "Issue #n" -> the facts that issue's writer returned
     * @param sections     the assembled sections (the CONFIRM markers are read from all of them)
     */
    public DraftCheckResult assumedFactsCheck(Map<Integer, List<AssumedFact>> assumedFacts, List<AssembledSection> sections) {
        List<String> facts = new ArrayList<>();
        List<Map<String, Object>> detailed = new ArrayList<>();
        if (assumedFacts != null) {
            for (Map.Entry<Integer, List<AssumedFact>> e : assumedFacts.entrySet()) {
                for (AssumedFact f : e.getValue() != null ? e.getValue() : List.<AssumedFact>of()) {
                    if (f == null || f.fact() == null || f.fact().isBlank()) continue;
                    facts.add("Issue #" + e.getKey() + ": " + f.fact());
                    Map<String, Object> d = new LinkedHashMap<>();
                    d.put("issue_no", e.getKey());
                    d.put("fact", f.fact());
                    if (f.sentence() != null && !f.sentence().isBlank()) d.put("sentence", f.sentence());
                    detailed.add(d);
                }
            }
        }
        List<String> markers = DraftTextCleanup.dedupeMarkers(DraftTextCleanup.confirmMarkers(getAllSectionsHtml(sections != null ? sections : List.of())));
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("assumed_count", facts.size());
        details.put("assumed_facts", facts);
        details.put("assumed_facts_detail", detailed);
        details.put("confirm_count", markers.size());
        details.put("confirm_markers", markers);
        return new DraftCheckResult(CHECK_ASSUMED_FACTS, "warn", facts.isEmpty() && markers.isEmpty(), details);
    }

    /**
     * Stage 3 citation checks over the AI citations:
     * CHECK_AI_CITATIONS_VERIFIED (block) fails on any VERIFIED_PARTIAL or NOT_CHECKED;
     * CHECK_AI_CITATIONS_REMOVED (warn) fails when NOT_FOUND citations were removed from the text.
     */
    public List<DraftCheckResult> citationChecks(List<VerifiedCitation> citations) {
        // one case is counted once, whatever spelling each writer used (CitationVerificationAgent.citationIdentity)
        Map<String, VerifiedCitation> byCase = new LinkedHashMap<>();
        for (VerifiedCitation c : citations != null ? citations : List.<VerifiedCitation>of()) {
            if (c != null) byCase.putIfAbsent(CitationVerificationAgent.citationIdentity(c.caseName()), c);
        }
        List<VerifiedCitation> list = new ArrayList<>(byCase.values());
        List<String> unverified = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        for (VerifiedCitation c : list) {
            String label = c.caseName() + " [" + c.status() + (c.details() != null ? ": " + c.details() : "") + "]";
            if ("VERIFIED_PARTIAL".equals(c.status()) || "NOT_CHECKED".equals(c.status())) {
                unverified.add(label);
            } else if ("NOT_FOUND".equals(c.status())) {
                removed.add(label);
            }
        }
        return List.of(
                new DraftCheckResult("CHECK_AI_CITATIONS_VERIFIED", "block", unverified.isEmpty(),
                        Map.of("total", list.size(), "unverified", unverified)),
                new DraftCheckResult("CHECK_AI_CITATIONS_REMOVED", "warn", removed.isEmpty(),
                        Map.of("removed", removed))
        );
    }

    /** Check name of {@link #demandCoverageCheck}. */
    public static final String CHECK_DEMAND_LINES_ANSWERED = "CHECK_DEMAND_LINES_ANSWERED";
    /** Check name of {@link #anonymisationTokenCheck}. */
    public static final String CHECK_NO_ANONYMISATION_TOKENS = "CHECK_NO_ANONYMISATION_TOKENS";
    /** Check name of {@link #templateCitationCheck}. */
    public static final String CHECK_TEMPLATE_CITATIONS_VERIFIED = "CHECK_TEMPLATE_CITATIONS_VERIFIED";
    /** The reply sections that answer the notice: issue-wise response, para-wise reply, legal submissions, objections. */
    public static final List<Integer> ANSWERING_SECTIONS = List.of(4, 5, 6, 7);

    /**
     * Independent issue coverage (block): the demand lines the notice itself states ({@link DemandTotals#demandLines},
     * read by code from the demand clauses or the demand table, no model call), each checked against the answering
     * sections 04-07 ({@link DemandTotals#answers}). A demand line the reply does not answer fails, whatever issues the
     * matcher listed. Passes when the notice text yields no demand line (nothing to compare; noted in the details).
     */
    public DraftCheckResult demandCoverageCheck(List<AssembledSection> sections, String noticeText) {
        return demandCoverageCheck(sections, noticeText, Set.of());
    }

    /**
     * As {@link #demandCoverageCheck(List, String)}, leaving out the demand lines whose key is in {@code reportedElsewhere}:
     * the lines that belong to an objection of the notice no issue covers ({@link #objectionCoverageCheck}), which reports
     * them once with the objection.
     */
    public DraftCheckResult demandCoverageCheck(List<AssembledSection> sections, String noticeText, Set<String> reportedElsewhere) {
        List<DemandTotals.DemandLine> lines = new ArrayList<>(DemandTotals.demandLines(noticeText));
        if (reportedElsewhere != null && !reportedElsewhere.isEmpty()) lines.removeIf(l -> reportedElsewhere.contains(l.key()));
        StringBuilder answering = new StringBuilder();
        for (AssembledSection s : sections != null ? sections : List.<AssembledSection>of()) {
            if (ANSWERING_SECTIONS.contains(s.num()) && s.bodyHtml() != null) {
                answering.append(s.bodyHtml().replaceAll("<!--.*?-->", " ").replaceAll("<[^>]+>", " ")).append('\n');
            }
        }
        List<Map<String, Object>> unanswered = new ArrayList<>();
        for (DemandTotals.DemandLine l : lines) {
            if (DemandTotals.answers(answering.toString(), l)) continue;
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("key", l.key());
            d.put("kind", l.kind().label());
            d.put("amount", TemplateFillService.formatIndianCurrency(l.amount()));
            if (l.section() != null) d.put("section", "Section " + l.section());
            d.put("notice_text", l.text());
            unanswered.add(d);
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("demand_lines", lines.size());
        details.put("unanswered", unanswered);
        return new DraftCheckResult(CHECK_DEMAND_LINES_ANSWERED, "block", unanswered.isEmpty(), details);
    }

    /** Check name of {@link #objectionCoverageCheck} (blocking, one finding per uncovered objection). */
    public static final String CHECK_OBJECTIONS_COVERED = "CHECK_OBJECTIONS_COVERED";
    /** Check name of the grouped warning: matcher issues that map to no objection the code found. */
    public static final String CHECK_ISSUES_WITHOUT_OBJECTION = "CHECK_ISSUES_WITHOUT_OBJECTION";
    /** Check name of the warning: the notice's objections could not be counted by code for this layout. */
    public static final String CHECK_OBJECTIONS_COUNTED = "CHECK_OBJECTIONS_COUNTED";

    /** Keys of an uncovered objection entry (pipeline, check context, finding details). */
    public static final String OBJ_KEY = "key";
    public static final String OBJ_LABEL = "label";
    public static final String OBJ_TITLE = "title";
    public static final String OBJ_PARAS = "paras";
    public static final String OBJ_AMOUNTS = "amounts";
    public static final String OBJ_MARKER = "marker";
    public static final String OBJ_LINE_KEYS = "demand_line_keys";

    /**
     * Guardrail 1 (blocking): every objection the code counted in the notice that no matched issue covers. At generation
     * each such objection has a marked gap in Section 04 and fails. After a CA edit it still fails while its gap marker
     * is in the text, or when the marker was removed without a reply: the answering sections (04 to 07) must then name
     * the objection's label ("Objection 7"), state one of its amounts, or carry its heading. Details: the objections
     * still open (each with key, label, title, paragraphs, amounts, issue number, marker and the demand lines it stands for).
     */
    @SuppressWarnings("unchecked")
    public DraftCheckResult objectionCoverageCheck(List<AssembledSection> sections, List<Map<String, Object>> uncovered) {
        StringBuilder raw = new StringBuilder();
        StringBuilder answering = new StringBuilder();
        for (AssembledSection s : sections != null ? sections : List.<AssembledSection>of()) {
            if (s.bodyHtml() == null) continue;
            raw.append(s.bodyHtml()).append('\n');
            if (ANSWERING_SECTIONS.contains(s.num())) {
                answering.append(s.bodyHtml().replaceAll("<!--.*?-->", " ").replaceAll("<[^>]+>", " ")
                        .replaceAll("\\[\\[[^\\]]*\\]\\]", " ")).append('\n');
            }
        }
        String text = answering.toString();
        String norm = ObjectionCoverage.normalise(text);
        List<Map<String, Object>> open = new ArrayList<>();
        for (Map<String, Object> o : uncovered != null ? uncovered : List.<Map<String, Object>>of()) {
            Object marker = o.get(OBJ_MARKER);
            boolean markerLeft = marker != null && raw.indexOf(marker.toString()) >= 0;
            if (markerLeft || !answered(text, norm, o)) open.add(o);
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("uncovered", open);
        return new DraftCheckResult(CHECK_OBJECTIONS_COVERED, "block", open.isEmpty(), details);
    }

    /** Fewest words of reply text under an unsure issue's heading for {@link #unsureResolvedCheck} to count it as written. */
    public static final int MIN_UNSURE_REPLY_WORDS = 12;

    /**
     * Phase A4 (blocking, one finding per unsure issue): an issue the matcher could not decide between two or three cards
     * is never written; it fails while its gap marker is anywhere in the text, or while the part of Section 04 (Section 07
     * for a defect) under its "Issue #N" heading holds fewer than {@link #MIN_UNSURE_REPLY_WORDS} words of reply text
     * (markers, tags and the paragraph number left out). Details: the unsure issues still open (each with issue number,
     * candidates, deciding facts and marker).
     */
    public DraftCheckResult unsureResolvedCheck(List<AssembledSection> sections, List<Map<String, Object>> unsure) {
        StringBuilder raw = new StringBuilder();
        for (AssembledSection s : sections != null ? sections : List.<AssembledSection>of()) {
            if (s.bodyHtml() != null) raw.append(s.bodyHtml()).append('\n');
        }
        List<Map<String, Object>> open = new ArrayList<>();
        for (Map<String, Object> u : unsure != null ? unsure : List.<Map<String, Object>>of()) {
            Object marker = u.get(UnsureIssues.U_MARKER);
            boolean markerLeft = marker != null && raw.indexOf(marker.toString()) >= 0;
            Object no = u.get(UnsureIssues.U_ISSUE_NO);
            boolean written = no != null && (replyWords(getSectionHtml(sections, 4), no.toString()) >= MIN_UNSURE_REPLY_WORDS
                    || replyWords(getSectionHtml(sections, 7), no.toString()) >= MIN_UNSURE_REPLY_WORDS);
            if (markerLeft || !written) open.add(u);
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("unsure", open);
        return new DraftCheckResult(UnsureIssues.CHECK_UNSURE_RESOLVED, "block", open.isEmpty(), details);
    }

    /**
     * Words of reply text in {@code html} under the heading that names "Issue #n" (an h3 starting with it), up to the next
     * heading; without such a heading, after the first mention of "Issue #n". 0 when the issue is not named at all.
     */
    static int replyWords(String html, String issueNo) {
        if (html == null || html.isEmpty()) return 0;
        String id = "Issue #" + Pattern.quote(issueNo) + "(?![0-9])";
        Matcher h = Pattern.compile("<h3>\\s*" + id + "[^<]*</h3>").matcher(html);
        int from;
        if (h.find()) {
            from = h.end();
        } else {
            Matcher m = Pattern.compile(id).matcher(html);
            if (!m.find()) return 0;
            from = m.end();
        }
        int next = html.indexOf("<h3", from);
        String body = html.substring(from, next >= 0 ? next : html.length())
                .replaceAll("<!--.*?-->", " ").replaceAll("\\[\\[[^\\]]*\\]\\]", " ").replaceAll("<[^>]+>", " ");
        int words = 0;
        for (String w : body.trim().split("\\s+")) if (w.matches(".*\\p{L}.*")) words++;
        return words;
    }

    /** True when the answering text names the objection's label, states one of its amounts, or carries its heading. */
    private static boolean answered(String text, String norm, Map<String, Object> o) {
        Object label = o.get(OBJ_LABEL);
        if (label != null && !label.toString().isBlank()) {
            String l = ObjectionCoverage.normalise(label.toString());
            if (!l.isEmpty() && Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(l) + "(?![\\p{N}])").matcher(norm).find()) return true;
        }
        if (o.get(OBJ_AMOUNTS) instanceof List<?> amounts) {
            for (Object a : amounts) {
                java.math.BigDecimal v = NoticeHeaderFacts.parseAmount(a);
                if (v != null && v.signum() > 0 && DemandTotals.mentionsAmount(text, v)) return true;
            }
        }
        Object title = o.get(OBJ_TITLE);
        if (title != null) {
            String t = ObjectionCoverage.normalise(title.toString());
            if (t.split(" ").length >= 3 && norm.contains(t)) return true;
        }
        return false;
    }

    /** The demand-line keys of the objections {@link #objectionCoverageCheck} still reports (left out of the demand-lines check). */
    @SuppressWarnings("unchecked")
    public static Set<String> lineKeysOf(DraftCheckResult objectionCheck) {
        Set<String> out = new LinkedHashSet<>();
        if (objectionCheck == null || objectionCheck.details() == null) return out;
        if (objectionCheck.details().get("uncovered") instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof Map<?, ?> m && m.get(OBJ_LINE_KEYS) instanceof List<?> keys) {
                    for (Object k : keys) if (k != null) out.add(k.toString());
                }
            }
        }
        return out;
    }

    /**
     * Placeholder shapes of the notice anonymiser ({@link com.noticedesk.api.service.privacy.NoticeAnonymiser}): a
     * restored draft must carry none of them. Name placeholders are matched in capitals only ("the noticee company" in
     * ordinary prose is not a placeholder).
     */
    static final Pattern ANONYMISATION_TOKEN = Pattern.compile(
            "\\bNOTICEE COMPANY\\b|\\bSUPPLIER \\d+\\b|\\bPERSON \\d+\\b|\\bADDRESS \\d+\\b|\\bperson\\d+@example\\.com\\b"
            + "|(?<![A-Z0-9])(?:\\d{2}AAAAA0\\d{3}A[0-9A-Z]Z[0-9A-Z]|AAAAA0\\d{3}A|U00000AA0000AAA\\d{6})(?![A-Z0-9])");

    /** Leftover anonymisation tokens in the final text (block), section by section; run on the restored draft. */
    public DraftCheckResult anonymisationTokenCheck(List<AssembledSection> sections) {
        List<String> hits = new ArrayList<>();
        for (AssembledSection s : sections != null ? sections : List.<AssembledSection>of()) {
            if (s.bodyHtml() == null) continue;
            String text = s.bodyHtml().replaceAll("<!--.*?-->", " ").replaceAll("<[^>]+>", " ");
            for (String t : findAll(ANONYMISATION_TOKEN, text, 0)) hits.add("section " + s.num() + ": " + t);
            if (s.title() != null) for (String t : findAll(ANONYMISATION_TOKEN, s.title(), 0)) hits.add("section " + s.num() + " title: " + t);
        }
        return new DraftCheckResult(CHECK_NO_ANONYMISATION_TOKENS, "block", hits.isEmpty(), Map.of("tokens", hits));
    }

    /**
     * Re-check of a draft made BEFORE phase A2 (its check context lists template citation names, not library entries);
     * since phase A2 the pipeline uses {@link com.noticedesk.api.service.citations.DraftCitationReport#templateCheck}
     * (stored one-time library results, no search) and the re-check only passes case law here.
     * Citations that came from filled templates (block): every one must be VERIFIED. NOT_CHECKED (no token, the
     * per-draft IndianKanoon call cap or the cost cap reached, an API error) counts as unverified and fails, and so do
     * VERIFIED_PARTIAL and NOT_FOUND (a template citation is never removed from CA text by code; the partner fixes it).
     */
    public DraftCheckResult templateCitationCheck(List<VerifiedCitation> citations) {
        Map<String, VerifiedCitation> byCase = new LinkedHashMap<>();
        for (VerifiedCitation c : citations != null ? citations : List.<VerifiedCitation>of()) {
            if (c != null && c.caseName() != null) byCase.putIfAbsent(CitationVerificationAgent.citationIdentity(c.caseName()), c);
        }
        List<Map<String, Object>> failed = new ArrayList<>();
        for (VerifiedCitation c : byCase.values()) {
            if (CitationVerificationAgent.VERIFIED.equals(c.status())) continue;
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("case", c.caseName());
            d.put("status", c.status());
            if (c.details() != null) d.put("reason", c.details());
            failed.add(d);
        }
        return new DraftCheckResult(CHECK_TEMPLATE_CITATIONS_VERIFIED, "block", failed.isEmpty(),
                Map.of("total", byCase.size(), "unverified", failed));
    }

    /**
     * Turns pipeline / assembly / template flags of the form {@code "<severity>:<name>"} (severity block,
     * warn or info) into failed draft checks named {@code FLAG_<NAME>}; other flags are internal only.
     */
    public List<DraftCheckResult> flagChecks(Collection<String> flags) {
        List<DraftCheckResult> out = new ArrayList<>();
        if (flags == null) return out;
        Set<String> seen = new HashSet<>();
        for (String f : flags) {
            if (f == null) continue;
            int colon = f.indexOf(':');
            if (colon <= 0) continue;
            String severity = f.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            if (!Set.of("block", "warn", "info").contains(severity)) continue;
            String name = "FLAG_" + f.substring(colon + 1).trim().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]+", "_");
            if (seen.add(name)) {
                out.add(new DraftCheckResult(name, severity, false, Map.of("flag", f)));
            }
        }
        return out;
    }

    /**
     * Persists check results into draft_flags table in the database after draft creation.
     */
    public void persistDraftFlags(
            UUID tenantId,
            UUID noticeId,
            UUID draftId,
            List<DraftCheckResult> checkResults
    ) {
        if (jdbcTemplate == null || tenantId == null || noticeId == null || draftId == null || checkResults == null) {
            return;
        }

        String sql = """
                INSERT INTO draft_flags (tenant_id, notice_id, draft_id, check_name, severity, passed, details)
                VALUES (:tenantId, :noticeId, :draftId, :checkName, :severity, :passed, :details::jsonb)
                """;

        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();

        for (DraftCheckResult check : checkResults) {
            try {
                String detailsJson = mapper.writeValueAsString(check.details() != null ? check.details() : Map.of());
                MapSqlParameterSource params = new MapSqlParameterSource()
                        .addValue("tenantId", tenantId)
                        .addValue("noticeId", noticeId)
                        .addValue("draftId", draftId)
                        .addValue("checkName", check.checkName())
                        .addValue("severity", check.severity())
                        .addValue("passed", check.passed())
                        .addValue("details", detailsJson);

                jdbcTemplate.update(sql, params);
            } catch (Exception e) {
                log.warn("Failed to persist draft_flag '{}': {}", check.checkName(), e.getMessage());
            }
        }
    }

    private static final Pattern FREE_TEXT = Pattern.compile(
            Pattern.quote(ReplyAssemblyService.FREE_TEXT_START) + ".*?" + Pattern.quote(ReplyAssemblyService.FREE_TEXT_END),
            Pattern.DOTALL);

    /** The code-built text of a section: AI text and gathered lists (marked by the assembly) removed. */
    static String withoutFreeText(String html) {
        return html == null ? "" : FREE_TEXT.matcher(html).replaceAll(" ");
    }

    private String getSectionHtml(List<AssembledSection> sections, int secNum) {
        for (AssembledSection s : sections) {
            if (s.num() == secNum) {
                return s.bodyHtml() != null ? s.bodyHtml() : "";
            }
        }
        return "";
    }

    private String getClientFacingHtml(List<AssembledSection> sections) {
        StringBuilder sb = new StringBuilder();
        for (AssembledSection s : sections) {
            if (s.num() != 13 && s.bodyHtml() != null) {
                sb.append(s.bodyHtml()).append("\n");
            }
        }
        return sb.toString();
    }

    private static List<String> findAll(Pattern p, String text, int group) {
        List<String> out = new ArrayList<>();
        Matcher m = p.matcher(text);
        while (m.find()) out.add(m.group(group).trim());
        return out;
    }

    private String getAllSectionsHtml(List<AssembledSection> sections) {
        StringBuilder sb = new StringBuilder();
        for (AssembledSection s : sections) {
            if (s.bodyHtml() != null) {
                sb.append(s.bodyHtml()).append("\n");
            }
        }
        return sb.toString();
    }
}
