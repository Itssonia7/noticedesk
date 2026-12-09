package com.noticedesk.api.service.llm;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.testsupport.TestAppProperties;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** The per-draft safeguards of the website's draft run: strict cost cap and stop after failed calls in a row. */
class DraftRunGuardTest {

    private static AppProperties pricedProps() {
        AppProperties props = new AppProperties();
        AppProperties.Pricing.ModelPrice price = new AppProperties.Pricing.ModelPrice();
        price.setInputPerMillion(3.0);
        price.setOutputPerMillion(15.0);
        props.getPricing().getModels().put("priced-model", price);
        return props;
    }

    @Test
    void defaultsComeFromApplicationYml() {
        AppProperties yml = TestAppProperties.fromApplicationYml();
        assertFalse(yml.getDrafting().isLegacyOneShot(), "v7 is the default; the one-shot path is opt-in");
        DraftRunGuard guard = DraftRunGuard.fromProperties(yml);
        assertEquals(0, new BigDecimal("60").compareTo(guard.maxCostInr()));
        assertEquals(2, guard.maxConsecutiveFailures());
        assertEquals(0, new BigDecimal("60").compareTo(DraftRunGuard.fromProperties(new AppProperties()).maxCostInr()));
    }

    @Test
    void strictBudgetStopsTheRunBeforeACallThatWouldPassTheCap() {
        AppProperties props = pricedProps();
        ApiUsageLogService pricing = new ApiUsageLogService(null, props);
        NoticeCallBudget budget = new DraftRunGuard(new BigDecimal("1"), 2).budget(props, pricing);
        assertTrue(budget.stopsOnRefusal());
        // small call: fits under INR 1
        assertNull(budget.refusalReason("matching", NoticeCallBudget.Prompt.uncached("priced-model", 200), 100));
        // 20,000 output tokens at $15/M = $0.30 = INR 26.4 > INR 1: refused, and the refusal stops the run
        CostCapExceededException e = assertThrows(CostCapExceededException.class,
                () -> budget.refusalReason("new_issue", NoticeCallBudget.Prompt.uncached("priced-model", 200), 20000));
        assertTrue(e.getMessage().contains("exceeds the cap of INR 1"), e.getMessage());
        assertInstanceOf(LlmFatalException.class, e, "agents pass fatal errors on, never a fallback");
        assertEquals(1, budget.budgetRefusals());
        // an unpriced model cannot be capped: refused too
        assertThrows(CostCapExceededException.class,
                () -> budget.refusalReason("matching", NoticeCallBudget.Prompt.uncached("unpriced", 10), 10));
        // a fixed-cost call (IndianKanoon) past the cap
        budget.addSpentInr(new BigDecimal("0.99"));
        assertThrows(CostCapExceededException.class, () -> budget.refusalReasonForFixedCost("ik_search", new BigDecimal("0.5")));
        budget.addSpentInr(new BigDecimal("0.5"));
        assertThrows(CostCapExceededException.class, () -> budget.refusalReason("partial_drafting"));
    }

    @Test
    void theDefaultBudgetStillOnlyReportsARefusal() {
        AppProperties props = pricedProps();
        props.getLlm().setMaxCostInrPerNotice(1.0);
        NoticeCallBudget budget = NoticeCallBudget.fromProperties(props, new ApiUsageLogService(null, props));
        assertFalse(budget.stopsOnRefusal());
        assertNotNull(budget.refusalReason("new_issue", NoticeCallBudget.Prompt.uncached("priced-model", 200), 20000));
    }

    @Test
    void failedCallsInARowStopTheRunThroughTheUsageService() {
        ApiUsageLogService usage = new ApiUsageLogService(null, new AppProperties());
        DraftRunGuard guard = new DraftRunGuard(null, 2);
        try (DraftRunContext ignored = DraftRunContext.open(UUID.randomUUID(), UUID.randomUUID(), guard)) {
            usage.reportOutcome("new_issue", 1, false, "bad_json");
            usage.reportOutcome("new_issue", 2, true, null);
            assertEquals(0, guard.consecutiveFailures(), "a usable retry resets the count");
            usage.reportOutcome("partial_drafting", 1, false, "bad_json");
            LlmFatalException e = assertThrows(LlmFatalException.class,
                    () -> usage.reportOutcome("partial_drafting", 2, false, "max_tokens"));
            assertTrue(e.getMessage().startsWith("2 consecutive failed or unusable model calls"), e.getMessage());
            assertTrue(e.getMessage().contains("drafting.max-consecutive-failures=2"), e.getMessage());
        }
        // outside a run nothing is counted
        usage.reportOutcome("x", 1, false, "y");
        usage.reportOutcome("x", 2, false, "y");
    }
}
