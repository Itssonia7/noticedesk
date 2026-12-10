package com.noticedesk.api.service.findings;

import com.noticedesk.api.agent.CitationVerificationAgent.VerifiedCitation;
import com.noticedesk.api.model.matching.DraftCheckResult;
import com.noticedesk.api.service.matching.DemandTotals;
import com.noticedesk.api.service.matching.DraftCheckService;
import com.noticedesk.api.service.matching.ReplyAssemblyService.AssembledSection;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The severity mapping, the new deterministic checks (demand lines read from the notice text, leftover anonymisation
 * tokens, template citations) and the plain-English findings. Synthetic notice text only.
 */
class DraftFindingsTest {

    private final DraftCheckService checks = new DraftCheckService(null);

    /** A synthetic Section 73 notice with lettered demand clauses. */
    static final String CLAUSE_NOTICE = """
            1. Whereas on scrutiny of returns it is observed that ITC was availed in excess.
            8. Now therefore the noticee is hereby required to show cause as to why:
            (i) ITC of Rs. 1,20,000/- availed in excess should not be demanded and recovered under Section 73(1);
            (ii) interest of Rs. 30,000/- should not be recovered under Section 50;
            (iii) penalty of Rs. 12,000/- should not be imposed under Section 73(9).
            9. The noticee may file a reply within thirty days.
            10. The total amount demanded in this notice is Rs. 1,62,000/-.
            """;

    /** A synthetic DRC-01 summary with a demand table instead of clauses. */
    static final String TABLE_NOTICE = """
            Summary of Show Cause Notice
            Details of demand:
            Tax Rs 1,20,000
            Interest Rs 30,000
            Penalty Rs 12,000
            Total Rs 1,62,000

            State Tax Officer
            """;

    private static List<AssembledSection> sections(String sec4) {
        List<AssembledSection> out = new ArrayList<>();
        for (int i = 1; i <= 15; i++) out.add(new AssembledSection(i, "S" + i, i == 4 ? sec4 : "<p>Synthetic text " + i + ".</p>"));
        return out;
    }

    @Test
    void demandLinesAreReadFromTheClausesAndFromADemandTable() {
        for (String text : List.of(CLAUSE_NOTICE, TABLE_NOTICE)) {
            List<DemandTotals.DemandLine> lines = DemandTotals.demandLines(text);
            assertEquals(List.of("tax:120000", "interest:30000", "penalty:12000"), lines.stream().map(DemandTotals.DemandLine::key).toList(),
                    text);
        }
        assertEquals("50", DemandTotals.demandLines(CLAUSE_NOTICE).get(1).section());
        assertTrue(DemandTotals.demandLines("A letter with no demand.").isEmpty());
    }

    @Test
    void aDemandLineTheReplyDoesNotAnswerIsABlockingFindingIndependentOfTheIssueList() {
        // the reply answers the tax (amount stated) and interest (Section 50 discussed), but never the penalty
        String sec4 = "<p>Issue #1: the ITC of Rs 1,20,000 is admissible.</p><p>No interest under Section 50 is payable.</p>";
        DraftCheckResult r = checks.demandCoverageCheck(sections(sec4), CLAUSE_NOTICE);
        assertFalse(r.passed());
        List<DraftFinding> f = DraftFindings.fromChecks(List.of(r));
        assertEquals(1, f.size());
        assertEquals("CHECK_DEMAND_LINES_ANSWERED#penalty:12000", f.get(0).key());
        assertTrue(f.get(0).blocking());
        assertTrue(f.get(0).message().contains("penalty of Rs 12,000"), f.get(0).message());
        assertEquals("Section 04 Issue-wise Response", f.get(0).location());

        // answered once the reply deals with the penalty
        assertTrue(checks.demandCoverageCheck(sections(sec4 + "<p>No penalty is leviable.</p>"), CLAUSE_NOTICE).passed());
        // a demand amount repeated only in the notice summary (Section 02) does not count as answered
        List<AssembledSection> onlySummary = sections("<p>Nothing.</p>");
        onlySummary.set(1, new AssembledSection(2, "S2", "<p>Tax Rs 1,20,000, interest Rs 30,000, penalty Rs 12,000.</p>"));
        assertEquals(3, ((List<?>) checks.demandCoverageCheck(onlySummary, TABLE_NOTICE).details().get("unanswered")).size());
    }

    @Test
    void leftoverAnonymisationTokensAreBlocking() {
        List<AssembledSection> s = sections("<p>The reply of NOTICEE COMPANY Private Limited, GSTIN 27AAAAA0000A1Z5, signed by PERSON 2.</p>");
        DraftCheckResult r = checks.anonymisationTokenCheck(s);
        assertFalse(r.passed());
        assertEquals(3, ((List<?>) r.details().get("tokens")).size(), r.details().toString());
        assertTrue(DraftFindings.fromChecks(List.of(r)).get(0).blocking());
        // prose in lower case is not a placeholder
        assertTrue(checks.anonymisationTokenCheck(sections("<p>The noticee company replies.</p>")).passed());
    }

    @Test
    void templateCitationsMustBeVerifiedAndACappedCheckIsUnverified() {
        VerifiedCitation ok = new VerifiedCitation("Synthetic Traders v Union of India", null, null, "VERIFIED", null, null, 1.0,
                "passed", null, "SC", 2020, null);
        VerifiedCitation capped = new VerifiedCitation("Example Industries v State", null, null, "NOT_CHECKED", null, null, 0.0,
                "flagged", "IK call cap reached (15)", null, null, null);
        DraftCheckResult r = checks.templateCitationCheck(List.of(ok, capped));
        assertFalse(r.passed());
        List<DraftFinding> f = DraftFindings.fromChecks(List.of(r));
        assertEquals(1, f.size());
        assertTrue(f.get(0).blocking());
        assertTrue(f.get(0).message().contains("could not be checked (IK call cap reached (15)), so it is unverified"), f.get(0).message());
        assertTrue(checks.templateCitationCheck(List.of(ok)).passed());
    }

    @Test
    void theSeverityMappingCoversEveryRequiredBlockingType() {
        for (String blocking : List.of("CHECK_EVERY_ISSUE_ANSWERED", "CHECK_DEMAND_LINES_ANSWERED", "CHECK_FIGURE_CONSISTENCY",
                "CHECK_AI_CITATIONS_VERIFIED", "CHECK_TEMPLATE_CITATIONS_VERIFIED", "CHECK_NO_UNRESOLVED_PLACEHOLDERS",
                "CHECK_MARKERS_LIST", "CHECK_NO_ANONYMISATION_TOKENS", "CHECK_PROCEEDING_CONSISTENT", "STAGE_MISMATCH#2",
                "FLAG_TEMPLATE_WINDOW_MISMATCH", "FLAG_PERIOD_NOT_NORMALISED")) {
            assertEquals(FindingSeverity.BLOCKING, FindingSeverity.of(blocking), blocking);
        }
        for (String warning : List.of("CHECK_PARA_MAP_ANSWERED", "CHECK_NO_DUPLICATE_BLOCKS", "CHECK_ASSUMED_FACTS",
                "CHECK_AI_CITATIONS_REMOVED", "FLAG_PROVISIONAL_TEMPLATE", "FLAG_ANONYMISER_RESIDUAL", "DEFECT_ADDED_BY_CODE#1")) {
            assertEquals(FindingSeverity.WARNING, FindingSeverity.of(warning), warning);
        }
    }

    @Test
    void perItemChecksGiveOneFindingPerItemAndPassedChecksNone() {
        List<DraftFinding> f = DraftFindings.fromChecks(List.of(
                new DraftCheckResult("CHECK_EVERY_ISSUE_ANSWERED", "block", false, Map.of("unanswered_issues", List.of(2, 3))),
                new DraftCheckResult("CHECK_MARKERS_LIST", "block", true, Map.of()),
                new DraftCheckResult("FLAG_TEMPLATE_WINDOW_MISMATCH", "warn", false, Map.of("flag", "warn:template_window_mismatch",
                        "card_id", "CARD-SYN-1", "period", "FY 2018-19", "template_version", 2, "template_effective_from", "2021-01-01",
                        "template_effective_to", ""))));
        assertEquals(List.of("CHECK_EVERY_ISSUE_ANSWERED#2", "CHECK_EVERY_ISSUE_ANSWERED#3", "FLAG_TEMPLATE_WINDOW_MISMATCH"),
                f.stream().map(DraftFinding::key).toList());
        assertTrue(f.stream().allMatch(DraftFinding::blocking));
        assertTrue(f.get(2).message().contains("No version of the reply template for card CARD-SYN-1 covers the issue period FY 2018-19"),
                f.get(2).message());
    }

    @Test
    void amountsMatchInIndianOrPlainForm() {
        assertTrue(DemandTotals.mentionsAmount("Rs. 1,20,000/-", new BigDecimal("120000")));
        assertTrue(DemandTotals.mentionsAmount("an amount of 120000", new BigDecimal("120000")));
        assertFalse(DemandTotals.mentionsAmount("Rs 11,20,000", new BigDecimal("120000")));
    }
}
