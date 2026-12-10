package com.noticedesk.api.service.citations;

import com.noticedesk.api.service.citations.ReferenceClassifier.Reference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.stream.Stream;

import static com.noticedesk.api.service.citations.ReferenceClass.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The reference classifier, table-driven: every reference of the 10 December live run (a synthetic Section 74 notice)
 * and realistic variants. Published case names, circular and notification numbers are public legal references.
 */
class ReferenceClassifierTest {

    /** The twelve non-case references searched as cases on 10 December, and the three case-law / ruling citations. */
    static final List<String> DEC10_NON_CASE = List.of(
            "Section 75(4)",
            "Section 17(5)(d), CGST Act 2017",
            "Section 77(1), CGST Act",
            "Section 19(2), IGST Act",
            "Rule 89(1A) of the CGST Rules, inserted by Notification No. 35/2021-Central Tax dated 24.09.2021 [VERIFY]",
            "Circular No. 122/41/2019-GST dated 05.11.2019",
            "Circular No. 128/47/2019-GST dated 23.12.2019",
            "Circular No. 162/18/2021-GST dated 25.09.2021 [VERIFY]",
            "Notification No. 35/2017-Central Tax (Rate) [entry 122A, HSN 4907]",
            "Notification No. 14/2022-Central Tax dated 05.07.2022",
            "Notification No. 08/2017-Integrated Tax (Rate) and Notification No. 10/2017-Integrated Tax (Rate), both dated 28.06.2017",
            "CBIC FAQ (relied on in the notice)");
    static final String PRADEEP_GOYAL = "Pradeep Goyal v. Union of India, W.P.(C) No. 320 of 2022, decided 18.07.2022 / 2022 LiveLaw (SC) 654";
    static final String MOHIT_MINERALS = "Union of India v. Mohit Minerals Pvt. Ltd., 2022 SCC OnLine SC 657 / (2022) 10 SCC 700, Civil Appeal No. 1390 of 2022, decided 19.05.2022";
    static final String KAVERI = "Kaveri Exports, In re, AAR-Telangana, TSAAR Order No. 12 of 2023 dated 24.05.2023, [2023] 152 taxmann.com 273";

    static Stream<Arguments> table() {
        return Stream.of(
                // ---- the 10 December run
                Arguments.of("Section 75(4)", STATUTE),
                Arguments.of("Section 17(5)(d), CGST Act 2017", STATUTE),
                Arguments.of("Section 77(1), CGST Act", STATUTE),
                Arguments.of("Section 19(2), IGST Act", STATUTE),
                Arguments.of("Rule 89(1A) of the CGST Rules, inserted by Notification No. 35/2021-Central Tax dated 24.09.2021 [VERIFY]", STATUTE),
                Arguments.of("Circular No. 122/41/2019-GST dated 05.11.2019", CIRCULAR),
                Arguments.of("Circular No. 128/47/2019-GST dated 23.12.2019", CIRCULAR),
                Arguments.of("Circular No. 162/18/2021-GST dated 25.09.2021 [VERIFY]", CIRCULAR),
                Arguments.of("Notification No. 35/2017-Central Tax (Rate) [entry 122A, HSN 4907]", NOTIFICATION),
                Arguments.of("Notification No. 14/2022-Central Tax dated 05.07.2022", NOTIFICATION),
                Arguments.of("Notification No. 08/2017-Integrated Tax (Rate) and Notification No. 10/2017-Integrated Tax (Rate), both dated 28.06.2017", NOTIFICATION),
                Arguments.of("CBIC FAQ (relied on in the notice)", FAQ_OR_PRESS),
                Arguments.of(PRADEEP_GOYAL, CASE_LAW),
                Arguments.of(MOHIT_MINERALS, CASE_LAW),
                Arguments.of(KAVERI, ADVANCE_RULING),
                // ---- statutes: abbreviations, u/s, r/w, spacing, Hindi
                Arguments.of("u/s 74(1) of the CGST Act, 2017", STATUTE),
                Arguments.of("U/S.73 r/w Section 122", STATUTE),
                Arguments.of("Sec. 16(2)(c) r/w Rule 36(4) of CGST Rules", STATUTE),
                Arguments.of("S. 129(3)", STATUTE),
                Arguments.of("Section74 of CGST Act", STATUTE),
                Arguments.of("section 16 (4) cgst act", STATUTE),
                Arguments.of("Sec 50(1) proviso", STATUTE),
                Arguments.of("धारा 74, केंद्रीय माल और सेवा कर अधिनियम, 2017", STATUTE),
                Arguments.of("नियम 86A", STATUTE),
                Arguments.of("Schedule II, entry 5(b) of the CGST Act", STATUTE),
                Arguments.of("Article 265 of the Constitution of India", STATUTE),
                Arguments.of("Explanation to Section 15(3)", STATUTE),
                Arguments.of("Second proviso to Section 16(2)", STATUTE),
                Arguments.of("CGST Act, 2017 – Section 16(4)", STATUTE),
                Arguments.of("Rule 142(1A) (pre-show-cause intimation) [verify]", STATUTE),
                Arguments.of("see Section 61 of the CGST Act", STATUTE),
                // ---- notifications, circulars, instructions, FAQs
                Arguments.of("Notfn. No. 10/2017-CT(R)", NOTIFICATION),
                Arguments.of("Notfn.No.40/2017-Central Tax (Rate)", NOTIFICATION),
                Arguments.of("N/N 01/2017-Integrated Tax (Rate)", NOTIFICATION),
                Arguments.of("अधिसूचना सं. 13/2017-केंद्रीय कर (दर)", NOTIFICATION),
                Arguments.of("Notification 13/2017-CT(R) r/w Notification 22/2017-CT(R)", NOTIFICATION),
                Arguments.of("Entry 122A of Notification No. 35/2017-Central Tax (Rate)", NOTIFICATION),
                Arguments.of("Circ. No. 170/02/2022-GST", CIRCULAR),
                Arguments.of("Cir. No. 183/15/2022-GST dated 27.12.2022", CIRCULAR),
                Arguments.of("CBIC Circular No. 171/03/2022-GST", CIRCULAR),
                Arguments.of("Board's Circular No. 1076/02/2020-CX", CIRCULAR),
                Arguments.of("Para 3.2 of Circular No. 183/15/2022-GST", CIRCULAR),
                Arguments.of("Instruction No. 01/2022-23 [GST-Investigation] dated 30.05.2022", INSTRUCTION_OR_ORDER),
                Arguments.of("Removal of Difficulty Order No. 02/2017-Central Tax", INSTRUCTION_OR_ORDER),
                Arguments.of("Order No. 01/2020-Central Tax dated 25.06.2020", INSTRUCTION_OR_ORDER),
                Arguments.of("CBIC Press Release dated 18.10.2018", FAQ_OR_PRESS),
                Arguments.of("GST Flyer on Composition Levy", FAQ_OR_PRESS),
                Arguments.of("FAQs on Refund (CBIC, 15.03.2018)", FAQ_OR_PRESS),
                // ---- case law: reporters, dockets, courts
                Arguments.of("Safari Retreats Pvt. Ltd. v. Chief Commissioner of CGST, 2024 INSC 756", CASE_LAW),
                Arguments.of("M/s Bharti Airtel Ltd. vs. Union of India (2021) 10 SCC 1", CASE_LAW),
                Arguments.of("ABC Ltd. vs Commissioner of CGST, Delhi, 2023 (70) GSTL 123 (Del)", CASE_LAW),
                Arguments.of("CCE v. Dhiren Chemical Industries, (2002) 2 SCC 127", CASE_LAW),
                Arguments.of("In re: Synthetic Polymers Pvt Ltd", CASE_LAW),
                Arguments.of("Arise India Ltd. v. Commissioner of Trade & Taxes, Delhi, 2018-TIOL-11-SC-VAT", CASE_LAW),
                Arguments.of("LGW Industries Ltd v. UOI, W.P.A. No. 23512 of 2019 (Cal HC)", CASE_LAW),
                Arguments.of("Suncraft Energy v. Asst. Commissioner, MANU/WB/1234/2023", CASE_LAW),
                Arguments.of("Synthetic Traders, SLP(C) No. 12345/2023 (SC)", CASE_LAW),
                Arguments.of("D.Y. Beathel Enterprises v. STO, (2021) 127 taxmann.com 80 (Mad)", CASE_LAW),
                Arguments.of("Commissioner v. Example Industries, CA No. 1234 of 2019", CASE_LAW),
                Arguments.of("Jotun India Pvt Ltd v UOI 2019 (29) GSTL 3 (Bom)", CASE_LAW),
                Arguments.of("Example Motors v. CCE, CESTAT Mumbai, Final Order No. A/85/2020", CASE_LAW),
                Arguments.of("Example Enterprises, R/SCA No. 1234 of 2021 (Guj HC)", CASE_LAW),
                Arguments.of("Example Steels v/s State of Gujarat", CASE_LAW),
                Arguments.of("Example Steels बनाम State of Gujarat", CASE_LAW),
                Arguments.of("Example Exports versus Union of India 2023 (70) GSTL 123", CASE_LAW),
                // ---- advance rulings
                Arguments.of("In re Kaveri Exports (AAR Telangana)", ADVANCE_RULING),
                Arguments.of("Advance Ruling No. KAR ADRG 12/2023", ADVANCE_RULING),
                Arguments.of("AAAR-Maharashtra in M/s Synthetic Foods, Order No. MAH/AAAR/01/2023", ADVANCE_RULING),
                // a writ against an appellate ruling is a court case
                Arguments.of("Synthetic Foods Pvt Ltd v. Appellate Authority for Advance Ruling, W.P. No. 1234 of 2022 (Bom HC)", CASE_LAW),
                // ---- other
                Arguments.of("CIT-001", OTHER),
                Arguments.of("GST Council 47th meeting recommendation", OTHER),
                Arguments.of("Order-in-Original No. 12/2023 dated 01.04.2023", OTHER),
                Arguments.of("", OTHER));
    }

    @ParameterizedTest(name = "{1}: {0}")
    @MethodSource("table")
    void classifies(String raw, ReferenceClass expected) {
        assertEquals(expected, ReferenceClassifier.classify(raw).refClass(), raw);
    }

    @Test
    void theTableHasEveryDecemberReferenceAndThirtyMoreVariants() {
        List<String> rows = table().map(a -> (String) a.get()[0]).toList();
        for (String s : DEC10_NON_CASE) assertTrue(rows.contains(s), s);
        assertTrue(rows.containsAll(List.of(PRADEEP_GOYAL, MOHIT_MINERALS, KAVERI)));
        assertTrue(rows.size() - DEC10_NON_CASE.size() - 3 >= 30, "variants: " + (rows.size() - 15));
    }

    @Test
    void noneOfTheDecemberNonCaseReferencesIsCaseLaw() {
        for (String s : DEC10_NON_CASE) {
            Reference r = ReferenceClassifier.classify(s);
            assertFalse(r.caseLaw(), s);
            assertFalse(r.refClass().searchable(), s);
            for (Reference p : r.parts()) assertFalse(p.caseLaw(), s + " / part " + p.text());
        }
    }

    @Test
    void theVerifyMarkerIsStrippedAndKeptAsAFlag() {
        Reference r = ReferenceClassifier.classify("Circular No. 162/18/2021-GST dated 25.09.2021 [VERIFY]");
        assertTrue(r.verifyMarker());
        assertEquals("Circular No. 162/18/2021-GST dated 25.09.2021", r.text());
        assertFalse(ReferenceClassifier.classify("Circular No. 128/47/2019-GST dated 23.12.2019").verifyMarker());
        assertTrue(ReferenceClassifier.classify("Rule 142(1A) [[VERIFY]]").verifyMarker());
        assertEquals("Section 16 applies.", ReferenceClassifier.withoutVerifyMarker("Section 16 [VERIFY] applies."));
    }

    @Test
    void aCompoundReferenceIsSplitAndTypedByItsHead() {
        Reference rule = ReferenceClassifier.classify(
                "Rule 89(1A) of the CGST Rules, inserted by Notification No. 35/2021-Central Tax dated 24.09.2021 [VERIFY]");
        assertEquals(STATUTE, rule.refClass());
        assertEquals(List.of(STATUTE, NOTIFICATION), rule.parts().stream().map(Reference::refClass).toList());
        assertEquals("Rule 89(1A) of the CGST Rules", rule.parts().get(0).text());

        Reference two = ReferenceClassifier.classify(
                "Notification No. 08/2017-Integrated Tax (Rate) and Notification No. 10/2017-Integrated Tax (Rate), both dated 28.06.2017");
        assertEquals(2, two.parts().size());
        assertTrue(two.parts().stream().allMatch(p -> p.refClass() == NOTIFICATION));

        Reference rw = ReferenceClassifier.classify("Sec. 16(2)(c) r/w Rule 36(4) of CGST Rules");
        assertEquals(List.of(STATUTE, STATUTE), rw.parts().stream().map(Reference::refClass).toList());

        // a single reference has itself as its only part; a case-law head is never split
        assertEquals(1, ReferenceClassifier.classify("Section 75(4)").parts().size());
        assertEquals(1, ReferenceClassifier.classify("Mahindra & Mahindra v. Union of India and others").parts().size());
    }

    @Test
    void normalisedKeysJoinSpellingsOfTheSameReference() {
        assertEquals(key("Circular No. 122/41/2019-GST dated 05.11.2019"), key("circular 122/41/2019-GST"));
        assertEquals(key("M/s ABC Pvt. Ltd. v. Union of India, (2023) 5 SCC 1"), key("ABC Private Limited vs UOI"));
        assertEquals("case_law:pradeep goyal v union india", key(PRADEEP_GOYAL));
        assertEquals("advance_ruling:kaveri exports", key(KAVERI));
        assertNotEquals(key("Section 16(4)"), key("Section 16(2)"));
        assertEquals(key("Section 16(4), CGST Act"), key("Sec. 16(4) of the CGST Act, 2017"));
        assertEquals(key("Section 16(4), CGST Act"), key("u/s 16(4) of CGST Act"));
        assertTrue(key("Section 75(4)").startsWith("statute:"));
    }

    private static String key(String s) {
        return ReferenceClassifier.classify(s).key();
    }
}
