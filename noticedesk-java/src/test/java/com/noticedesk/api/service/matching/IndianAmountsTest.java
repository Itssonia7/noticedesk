package com.noticedesk.api.service.matching;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Rupee amounts in the forms notices use ({@link IndianAmounts}, {@link NoticeHeaderFacts#parseAmount}). */
class IndianAmountsTest {

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "4,49,46,680                  | 44946680",
            "44,94,680/-                  | 4494680",
            "Rs. 44,94,680                | 4494680",
            "Rs.44,94,680/-               | 4494680",
            "Rs 44,94,680.00              | 4494680.00",
            "INR 4494680                  | 4494680",
            "₹44,94,680                   | 4494680",
            "₹ 89,89,360/-                | 8989360",
            "4,494,680                    | 4494680",
            "₹44.95 lakh                  | 4495000",
            "Rs. 44.95 lakhs              | 4495000",
            "Rs 4.49 crore                | 44900000",
            "2 Cr.                        | 20000000",
            "1,12,00,000                  | 11200000",
            "1,00,00,00,000               | 1000000000",
    })
    void parsesIndianFormats(String text, String expected) {
        assertEquals(0, new BigDecimal(expected).compareTo(IndianAmounts.parse(text)), text);
        assertEquals(0, new BigDecimal(expected).compareTo(NoticeHeaderFacts.parseAmount(text)), text);
    }

    @ParameterizedTest(name = "{0} is not one number")
    @CsvSource(delimiter = '|', value = {"4,4946,680", "44,9,4680"})
    void misGroupedNumbersAreNotRead(String text) {
        assertTrue(IndianAmounts.findAll(text, true).isEmpty(), text);
    }

    @Test
    void lakhAndCroreAreMarkedApproximate() {
        assertTrue(IndianAmounts.first("₹44.95 lakh", true).approximate());
        assertFalse(IndianAmounts.first("Rs. 44,94,680/-", true).approximate());
    }

    @Test
    void inProseOnlyMarkedAmountsAreRead() {
        List<IndianAmounts.Amount> all = IndianAmounts.findAll(
                "Within 30 days under Section 74(1), tax of Rs. 28,64,200/- and penalty of ₹ 44.95 lakh were proposed.", true);
        assertEquals(List.of(new BigDecimal("2864200"), new BigDecimal("4495000")), all.stream().map(IndianAmounts.Amount::value).toList());
    }

    @Test
    void demandTableRowsAndClausesReadLakhForms() {
        String table = "Details of demand:\nTax       Rs. 44.95 lakh\nPenalty   Rs. 44,94,680/-\nTotal     ₹89.90 lakh\n";
        List<DemandTotals.DemandLine> lines = DemandTotals.demandLines(table);
        assertEquals(List.of("tax:4495000", "penalty:4494680"), lines.stream().map(DemandTotals.DemandLine::key).toList());
        DemandTotals.StatedTotal t = DemandTotals.statedTotal(table);
        assertEquals(0, new BigDecimal("8990000").compareTo(t.amount()));
        assertTrue(t.approximate());
    }
}
