package com.noticedesk.api.service.matching;

import com.noticedesk.api.service.matching.DemandTotals.AmountKind;
import com.noticedesk.api.service.matching.NoticeObjections.Objection;
import com.noticedesk.api.testsupport.SyntheticS73Notice;
import com.noticedesk.api.testsupport.SyntheticS74Notice;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Guardrail 1 (phase A3): the notice's objections counted by code, over synthetic layouts (fictional names, GSTINs from
 * the allowed list, made-up figures). Each row: the text, the layout expected, the labels, the paragraph numbers, and
 * for chosen objections the title and amounts by kind.
 */
class NoticeObjectionsTest {

    /** One expected objection: label, paragraphs, title (null = not checked), amounts by kind (null = not checked). */
    record Exp(String label, List<String> paras, String title, Map<AmountKind, Long> amounts) {}

    static Exp e(String label, List<String> paras) {
        return new Exp(label, paras, null, null);
    }

    static Exp e(String label, List<String> paras, String title, Map<AmountKind, Long> amounts) {
        return new Exp(label, paras, title, amounts);
    }

    static Stream<Arguments> layouts() {
        return Stream.of(
                // 1. the synthetic Section 73 audit notice: "7. Objection 6: ..." (paragraph number differs from the label)
                Arguments.of("s73 objections", SyntheticS73Notice.text(), NoticeObjections.SOURCE_HEADING, List.of(
                        e("Objection 1", List.of("2"), "Excess ITC in GSTR-3B over GSTR-2B", Map.of(AmountKind.TAX, 444_520L)),
                        e("Objection 2", List.of("3"), null, Map.of(AmountKind.TAX, 186_300L)),
                        e("Objection 3", List.of("4"), null, Map.of(AmountKind.TAX, 193_000L)),
                        e("Objection 4", List.of("5"), null, Map.of(AmountKind.TAX, 157_750L)),
                        e("Objection 5", List.of("6"), "Late filing of returns",
                                Map.of(AmountKind.LATE_FEE, 17_800L, AmountKind.INTEREST, 41_260L)),
                        e("Objection 6", List.of("7"), "Short payment of tax owing to GSTR-3B of September 2021",
                                Map.of(AmountKind.TAX, 128_000L)),
                        e("Objection 7", List.of("8"), "Quantum of penalty", Map.of(AmountKind.PENALTY, 25_000L)))),
                // 2. the synthetic Section 74 notice: "2. Issue No. 1: ..." with sub-paragraph 2.1
                Arguments.of("s74 issue no", SyntheticS74Notice.text(), NoticeObjections.SOURCE_HEADING, List.of(
                        e("Issue No. 1", List.of("2", "2.1"), "Blocked credit under Section 17(5)(d) on cement and steel",
                                Map.of(AmountKind.TAX, 2_864_200L)),
                        e("Issue No. 2", List.of("3", "3.1"), null, Map.of(AmountKind.TAX, 396_480L)),
                        e("Issue No. 3", List.of("4", "4.1"), null, Map.of(AmountKind.TAX, 120_000L)),
                        e("Issue No. 4", List.of("5", "5.1"), null, Map.of(AmountKind.TAX, 903_000L)),
                        e("Issue No. 5", List.of("6", "6.1"), null, Map.of(AmountKind.TAX, 211_000L)))),
                // 3. "Issue No. N:" headings with no paragraph numbers
                Arguments.of("issue no, unnumbered paragraphs", """
                        SHOW CAUSE NOTICE UNDER SECTION 73
                        Issue No. 1: Excess ITC availed. The excess works out to Rs. 1,20,000/- (CGST Rs. 60,000/- + SGST Rs. 60,000/-).
                        Issue No. 2: Interest on delayed payment. Interest of Rs. 8,400/- under Section 50 is payable.
                        Issue No. 3: Penalty. A penalty of Rs. 12,000/- under Section 73(9) is proposed.
                        """, NoticeObjections.SOURCE_HEADING, List.of(
                        e("Issue No. 1", List.of(), "Excess ITC availed", Map.of(AmountKind.TAX, 120_000L)),
                        e("Issue No. 2", List.of(), "Interest on delayed payment", Map.of(AmountKind.INTEREST, 8_400L)),
                        e("Issue No. 3", List.of(), "Penalty", Map.of(AmountKind.PENALTY, 12_000L)))),
                // 4. "Objection N -" with a dash
                Arguments.of("objection dash", """
                        3. Objection 1 - Ineligible ITC on motor vehicles. ITC of Rs. 2,40,000/- (IGST) was availed.
                        4. Objection 2 - Short reversal under Rule 42. The reversal works out to Rs. 55,500/-.
                        """, NoticeObjections.SOURCE_HEADING, List.of(
                        e("Objection 1", List.of("3"), "Ineligible ITC on motor vehicles", Map.of(AmountKind.TAX, 240_000L)),
                        e("Objection 2", List.of("4"), "Short reversal under Rule 42", Map.of(AmountKind.TAX, 55_500L)))),
                // 5. "Para N." layout: the label is the paragraph number
                Arguments.of("para n", """
                        Para 1. The noticee is registered in Delhi.
                        Para 2. Excess claim of ITC. An excess of Rs. 75,000/- is noticed.
                        Para 3. Non-payment of RCM on legal services. Tax of Rs. 18,000/- is payable.
                        """, NoticeObjections.SOURCE_HEADING, List.of(
                        e("Para 1", List.of("1")), e("Para 2", List.of("2"), "Excess claim of ITC", Map.of(AmountKind.TAX, 75_000L)),
                        e("Para 3", List.of("3"), null, Map.of(AmountKind.TAX, 18_000L)))),
                // 6. no headings: the lettered clauses after "show cause ... why"
                Arguments.of("lettered clauses only", """
                        The noticee has short paid tax for FY 2021-22.
                        5. Now therefore the noticee is hereby directed to show cause as to why:
                        (a) tax of Rs. 3,00,000/- should not be demanded and recovered under Section 73(1);
                        (b) interest should not be recovered under Section 50;
                        (c) penalty of Rs. 30,000/- should not be imposed under Section 73(9).
                        6. The noticee may file a reply.
                        """, NoticeObjections.SOURCE_DEMAND_CLAUSE, List.of(
                        e("Demand clause (a)", List.of("5"), null, Map.of(AmountKind.TAX, 300_000L)),
                        e("Demand clause (b)", List.of("5"), null, Map.of()),
                        e("Demand clause (c)", List.of("5"), null, Map.of(AmountKind.PENALTY, 30_000L)))),
                // 7. a demand table only
                Arguments.of("demand table only", """
                        INTIMATION OF TAX ASCERTAINED
                        Details of demand
                        Tax  Rs 2,00,000
                        Interest  Rs 36,000
                        Penalty  Rs 20,000
                        Total  Rs 2,56,000
                        """, NoticeObjections.SOURCE_DEMAND_TABLE, List.of(
                        e("Demand table row \"Tax\"", List.of(), null, Map.of(AmountKind.TAX, 200_000L)),
                        e("Demand table row \"Interest\"", List.of(), null, Map.of(AmountKind.INTEREST, 36_000L)),
                        e("Demand table row \"Penalty\"", List.of(), null, Map.of(AmountKind.PENALTY, 20_000L)))),
                // 8. bilingual headings, Hindi first
                Arguments.of("hindi-english headings", """
                        2. आपत्ति संख्या 1 / Objection No. 1: Excess ITC claimed. An excess of Rs. 1,10,000/- is noticed.
                        3. आपत्ति संख्या 2 / Objection No. 2: Late fee. Late fee of Rs. 5,000/- under Section 47 is payable.
                        """, NoticeObjections.SOURCE_HEADING, List.of(
                        e("आपत्ति संख्या 1", List.of("2"), "Excess ITC claimed", Map.of(AmountKind.TAX, 110_000L)),
                        e("आपत्ति संख्या 2", List.of("3"), "Late fee", Map.of(AmountKind.LATE_FEE, 5_000L)))),
                // 9. Hindi labels with Devanagari digits
                Arguments.of("hindi devanagari digits", """
                        मुद्दा १: अधिक इनपुट टैक्स क्रेडिट। राशि Rs. 40,000/- है।
                        मुद्दा २: विलंब शुल्क Rs. 2,000/-
                        """, NoticeObjections.SOURCE_HEADING, List.of(e("मुद्दा १", List.of()), e("मुद्दा २", List.of()))),
                // 10. roman numbered grounds
                Arguments.of("roman grounds", """
                        Ground I: Wrong availment of transitional credit of Rs. 90,000/-.
                        Ground II: Non-reversal of ITC on credit notes of Rs. 12,500/-.
                        """, NoticeObjections.SOURCE_HEADING, List.of(e("Ground I", List.of()), e("Ground II", List.of()))),
                // 11. heading alone on its line, the title on the next line
                Arguments.of("heading on its own line", """
                        Allegation No. 1:
                        Suppression of outward supplies found during the survey.
                        Allegation No. 2:
                        Non-payment of tax on advances received.
                        """, NoticeObjections.SOURCE_HEADING, List.of(
                        e("Allegation No. 1", List.of(), "Suppression of outward supplies found during the survey", Map.of()),
                        e("Allegation No. 2", List.of(), "Non-payment of tax on advances received", Map.of()))),
                // 12. a recap that names an objection again at a line start counts once
                Arguments.of("recap not double counted", """
                        Objection 1: Excess ITC. An excess of Rs. 10,000/- is noticed.
                        Objection 2: RCM on GTA. Tax of Rs. 4,000/- is payable.
                        Objection 1: as discussed above, the excess stands.
                        """, NoticeObjections.SOURCE_HEADING, List.of(e("Objection 1", List.of()), e("Objection 2", List.of()))),
                // 13. a notice with no numbering at all: nothing counted
                Arguments.of("no numbering", """
                        The scrutiny of your returns shows that ITC appears to have been availed in excess.
                        You are requested to explain the difference within fifteen days.
                        """, NoticeObjections.LAYOUT_NONE, List.of()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("layouts")
    void readsTheNoticesOwnObjections(String name, String text, String layout, List<Exp> expected) {
        NoticeObjections.Reading r = NoticeObjections.read(text);
        assertEquals(layout, r.layout(), name);
        assertEquals(expected.stream().map(Exp::label).toList(), r.objections().stream().map(Objection::label).toList(), name);
        for (int i = 0; i < expected.size(); i++) {
            Exp x = expected.get(i);
            Objection o = r.objections().get(i);
            assertEquals(x.paras(), o.paras(), name + " " + x.label() + " paragraphs");
            if (x.title() != null) assertEquals(x.title(), o.title(), name + " " + x.label() + " title");
            if (x.amounts() != null) {
                Map<AmountKind, Long> got = new java.util.EnumMap<>(AmountKind.class);
                o.byKind().forEach((k, v) -> got.put(k, v.longValueExact()));
                assertEquals(x.amounts().isEmpty() ? Map.of() : new java.util.EnumMap<>(x.amounts()), got, name + " " + x.label() + " amounts");
            }
        }
    }

    @Test
    void amountsAndParagraphsReadForThePartnerAndTheGap() {
        Objection o7 = NoticeObjections.read(SyntheticS73Notice.text()).objections().get(6);
        assertEquals("penalty, Rs 25,000", o7.amountsText());
        assertEquals("paragraph 8", o7.parasText());
        Objection o5 = NoticeObjections.read(SyntheticS73Notice.text()).objections().get(4);
        assertEquals("late fee, Rs 17,800; interest, Rs 41,260", o5.amountsText());
        assertTrue(o5.amounts().stream().anyMatch(v -> v.compareTo(new BigDecimal("41260")) == 0));
    }

    @Test
    void proceduralDefectsAreNotObjections() {
        // a DIN / limitation defect the code finds is listed separately; the reader never invents one from the header
        NoticeObjections.Reading r = NoticeObjections.read(SyntheticS74Notice.text());
        assertTrue(r.objections().stream().noneMatch(o -> o.title().toLowerCase().contains("din")));
    }
}
