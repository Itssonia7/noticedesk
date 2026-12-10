package com.noticedesk.api.service;

import com.noticedesk.api.model.matching.DraftCheckResult;
import com.noticedesk.api.service.findings.DraftFinding;
import com.noticedesk.api.service.findings.DraftFindings;
import com.noticedesk.api.service.findings.DraftFindingsService;
import com.noticedesk.api.service.matching.DemandTotals;
import com.noticedesk.api.service.matching.IndianAmounts;
import com.noticedesk.api.testsupport.SyntheticS74Notice;
import com.noticedesk.api.workflow.V7DraftRunner;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Fault 2 of the 10 December live run: the draft printed "Total Demand Amount: Rs 44,94,680" with no reconciliation,
 * while an earlier laptop run had printed Rs 4,49,46,680 for the same structure of notice. The total is now reconciled
 * from the notice text: (a) the total the notice states, (b) the sum of its demand lines (tax, interest, penalty and
 * late fee kept apart). The reply prints (a); with no (a) it prints (b) marked [[CONFIRM]]; both go to the partner note
 * and a difference (or a missing (a)) is a warning finding.
 */
class TotalDemandReconciliationTest {

    private static final BigDecimal TAX = new BigDecimal("4494680");

    // ------------------------------------------------------------------ the reconciliation on the two synthetic notices

    @Test
    void theDrc01FixtureStatesItsTotalAndTheDemandLinesAgree() {
        DemandTotals.Reconciliation r = DemandTotals.reconcile(SyntheticS74Drc01Notice.text());
        assertTrue(r.statedFound());
        assertEquals(0, new BigDecimal("8989360").compareTo(r.stated().amount()));
        assertEquals(0, new BigDecimal("8989360").compareTo(r.linesSum()));
        assertEquals(0, TAX.compareTo(r.byKind().get(DemandTotals.AmountKind.TAX)));
        assertEquals(0, TAX.compareTo(r.byKind().get(DemandTotals.AmountKind.PENALTY)), "the Section 74 penalty equal to the tax");
        assertFalse(r.byKind().containsKey(DemandTotals.AmountKind.INTEREST));
        assertTrue(r.interestUnquantified(), "interest as applicable");
        assertFalse(r.differ());
        assertFalse(r.needsWarning());
        assertEquals(0, new BigDecimal("8989360").compareTo(r.printed()));
        assertTrue(r.noteLine().contains("Rs 89,89,360") && r.noteLine().contains("Tax Rs 44,94,680 + Penalty Rs 44,94,680"), r.noteLine());
    }

    @Test
    void theVindhyaNoticeStatesNoTotal_soTheDemandLinesArePrintedToConfirm() {
        DemandTotals.Reconciliation r = DemandTotals.reconcile(SyntheticS74Notice.text());
        assertFalse(r.statedFound());
        assertEquals(0, TAX.compareTo(r.linesSum()), "Rs 34,71,680 + Rs 10,23,000");
        assertTrue(r.interestUnquantified() && r.penaltyUnquantified());
        assertTrue(r.needsWarning());
        String w = r.warning();
        assertTrue(w.contains("does not state a total") && w.contains("Rs 44,94,680") && w.contains("[[CONFIRM]]"), w);
        assertTrue(r.breakdown().contains("penalty equal to the tax, not stated as an amount"), r.breakdown());
    }

    @Test
    void aStatedTotalThatDiffersFromTheLinesIsPrintedAndWarnedWithBothAmounts() {
        String text = SyntheticS74Drc01Notice.text().replace("Rs. 89,89,360/-", "Rs. 90,00,000/-");
        DemandTotals.Reconciliation r = DemandTotals.reconcile(text);
        assertEquals(0, new BigDecimal("9000000").compareTo(r.printed()));
        assertTrue(r.differ());
        String w = r.warning();
        assertTrue(w.contains("Rs 90,00,000") && w.contains("Rs 89,89,360"), w);
    }

    @Test
    void clausesNumberedOneTwoThreeAtTheLineStartAreRead() {
        String text = SyntheticS74Notice.text().replace("(i) ITC", "(1) ITC").replace("(ii) IGST", "(2) IGST")
                .replace("(iii) interest", "(3) interest").replace("(iv) penalty", "(4) penalty");
        assertEquals(0, TAX.compareTo(DemandTotals.fromDemandClauses(text)));
        assertEquals(0, TAX.compareTo(DemandTotals.reconcile(text).linesSum()));
        // "Section 74(1)" in running text is not a clause mark
        assertEquals(0, TAX.compareTo(DemandTotals.fromDemandClauses(SyntheticS74Notice.text())));
    }

    // ------------------------------------------------------------------ how one notice gave two totals

    /**
     * Website path, 10 December: Rs 44,94,680 = the tax clauses of the notice (para 8 (i) + (ii)), chosen by the code
     * check (DemandTotals.fromDemandClauses in verifyTotalDemand) over the matcher's figure. It equals the upload parse's
     * totalDemandAmount only because both are the tax total: the v7 draft never read the upload parse's total.
     * Laptop path, earlier run (testsupport.SyntheticS74Notice.LIVE_WRONG_TOTAL): Rs 4,49,46,680 = the matcher's
     * total_demand_amount, a model output printed unchecked before the code check existed. It cannot be parsed from the
     * notice: no amount in the text is 4,49,46,680 or adds up to it; its digits are 44,94,680 with one digit added.
     */
    @Test
    void theTwoFiguresAreTheTaxClausesAndAModelOutput() {
        String text = SyntheticS74Notice.text();
        assertEquals(0, TAX.compareTo(DemandTotals.fromDemandClauses(text)));
        List<BigDecimal> amounts = IndianAmounts.findAll(text, true).stream().map(IndianAmounts.Amount::value).toList();
        assertFalse(amounts.contains(new BigDecimal("44946680")), amounts.toString());
        assertEquals("4494680", "44946680".replaceFirst("6", ""), "one digit inserted, not a grouping error");
        // no grouping of the notice's own digits reads as 4,49,46,680: 44,94,680 parses to 44,94,680 in either style
        assertEquals(0, TAX.compareTo(IndianAmounts.parse("Rs. 44,94,680/-")));
        assertEquals(0, TAX.compareTo(IndianAmounts.parse("4,494,680")));

        // the matcher's figure is no longer used whenever the notice text yields one
        List<String> notes = new ArrayList<>();
        Set<String> flags = new LinkedHashSet<>();
        Double printed = V7DraftingPipelineService.verifyTotalDemand(SyntheticS74Notice.LIVE_WRONG_TOTAL, SyntheticS74Notice.issues(),
                text, UUID.randomUUID(), notes, flags, new LinkedHashMap<>());
        assertEquals(4_494_680d, printed);
        // and not even when the text has no demand clause or total: the issue amounts overrule a matcher figure 10x off
        String noClauses = text.substring(0, text.indexOf("8. NOW THEREFORE"));
        assertEquals(4_494_680d, V7DraftingPipelineService.verifyTotalDemand(SyntheticS74Notice.LIVE_WRONG_TOTAL,
                SyntheticS74Notice.issues(), noClauses, UUID.randomUUID(), new ArrayList<>(), new LinkedHashSet<>(), new LinkedHashMap<>()));
    }

    // ------------------------------------------------------------------ the website path end to end

    @SuppressWarnings("unchecked")
    private static Map<String, Object> run(NamedParameterJdbcTemplate jdbc, List<DraftCheckResult> checksOut) {
        V7DraftRunner r = SyntheticS74Drc01Notice.runner(jdbc, 44_946_680d);   // the matcher reads the total wrong
        DraftFindingsService findings = mock(DraftFindingsService.class);
        r.setFindingsService(findings);
        r.run(SyntheticS74Drc01Notice.job());
        ArgumentCaptor<List<DraftCheckResult>> checks = ArgumentCaptor.forClass(List.class);
        verify(findings).storeForNewDraft(any(), any(), any(), checks.capture(), any(), any());
        checksOut.addAll(checks.getValue());
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Map<String, Object>> params = ArgumentCaptor.forClass(Map.class);
        verify(jdbc, atLeast(0)).update(sql.capture(), params.capture());
        for (int i = 0; i < sql.getAllValues().size(); i++) {
            if (sql.getAllValues().get(i).contains("SET status = 'draft'")) return params.getAllValues().get(i);
        }
        throw new AssertionError("no completed draft");
    }

    @Test
    void theReplyPrintsTheNoticesStatedTotalInTheSummaryAndThePrayer() {
        List<DraftCheckResult> checks = new ArrayList<>();
        String sections = (String) run(SyntheticS74Drc01Notice.db("DRC-01"), checks).get("sections");
        assertTrue(sections.contains("Total Demand Amount: Rs 89,89,360."), "executive summary");
        assertTrue(sections.contains("proposing a total demand of Rs 89,89,360 be dropped"), "prayer");
        // the matcher's wrong figure is only named in the partner note, as corrected
        assertFalse(sections.contains("Total Demand Amount: Rs 4,49,46,680"));
        assertTrue(sections.contains("the matcher gave Rs 4,49,46,680"), "partner note");
        assertFalse(sections.contains("CONFIRM: total demand"), "the notice states its total: nothing to confirm");
        assertTrue(sections.contains("Total demand reconciliation: the notice states Rs 89,89,360"), "partner note");
        assertTrue(sections.contains("add up to Rs 89,89,360 (Tax Rs 44,94,680 + Penalty Rs 44,94,680"), "partner note");
        assertTrue(checks.stream().noneMatch(c -> c.checkName().equals("FLAG_TOTAL_DEMAND_RECONCILIATION")));
        DraftCheckResult figures = checks.stream().filter(c -> c.checkName().equals("CHECK_FIGURE_CONSISTENCY")).findFirst().orElseThrow();
        assertTrue(figures.passed(), figures.details().toString());
    }

    @Test
    void aDifferenceIsAWarningFindingWithBothAmounts_andTheOfficersFigureIsPrinted() {
        NamedParameterJdbcTemplate jdbc = SyntheticS74Drc01Notice.db("DRC-01");
        String changed = SyntheticS74Drc01Notice.text().replace("Rs. 89,89,360/-", "Rs. 90,00,000/-");
        @SuppressWarnings("unchecked")
        Map<String, Object> row = new java.util.HashMap<>((Map<String, Object>) jdbc.queryForList("FROM notices n", Map.of()).get(0));
        row.put("inbox_text", changed);
        when(jdbc.queryForList(contains("FROM notices n"), anyMap())).thenReturn(List.of(row));

        List<DraftCheckResult> checks = new ArrayList<>();
        String sections = (String) run(jdbc, checks).get("sections");
        assertTrue(sections.contains("Total Demand Amount: Rs 90,00,000."), "the officer's figure");
        assertTrue(sections.contains("THE TWO FIGURES DIFFER"), "partner note");
        DraftCheckResult warn = checks.stream().filter(c -> c.checkName().equals("FLAG_TOTAL_DEMAND_RECONCILIATION"))
                .findFirst().orElseThrow();
        assertEquals("warn", warn.severity());
        DraftFinding f = DraftFindings.fromChecks(List.of(warn)).get(0);
        assertEquals("warning", f.severity());
        assertTrue(f.message().contains("Rs 90,00,000") && f.message().contains("Rs 89,89,360"), f.message());
    }
}
