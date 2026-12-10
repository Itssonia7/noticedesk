package com.noticedesk.api.service.citations;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Parties, year and court read from case-law citations (published case names; no network call). */
class CaseCitationTest {

    static Stream<Arguments> table() {
        return Stream.of(
                // citation, petitioner, respondent, year, exact year, court
                Arguments.of(ReferenceClassifierTest.PRADEEP_GOYAL, "Pradeep Goyal", "Union of India", 2022, true, "Supreme Court"),
                Arguments.of(ReferenceClassifierTest.MOHIT_MINERALS, "Union of India", "Mohit Minerals Pvt. Ltd.", 2022, true, "Supreme Court"),
                Arguments.of(ReferenceClassifierTest.KAVERI, "Kaveri Exports", null, 2023, true, "AAR Telangana"),
                Arguments.of("M/s Example Traders v. State of Gujarat, 2023 (70) GSTL 123 (Guj HC)", "Example Traders", "State of Gujarat", 2023, false, "Gujarat High Court"),
                Arguments.of("Example Ltd. vs. Commissioner of CGST, Delhi, 2021 SCC OnLine Del 1234", "Example Ltd.", "Commissioner of CGST, Delhi", 2021, false, "Delhi High Court"),
                Arguments.of("CCE v. Dhiren Chemical Industries, (2002) 2 SCC 127", "CCE", "Dhiren Chemical Industries", 2002, false, "Supreme Court"),
                Arguments.of("In re Synthetic Polymers Pvt Ltd", "Synthetic Polymers Pvt Ltd", null, null, false, null),
                Arguments.of("In re: Example Foods (AAR Karnataka) [2022] 140 taxmann.com 12", "Example Foods", null, 2022, false, "AAR Karnataka"),
                Arguments.of("LGW Industries Ltd v. UOI, W.P.A. No. 23512 of 2019 (Cal HC)", "LGW Industries Ltd", "UOI", 2019, false, "Calcutta High Court"),
                Arguments.of("Jotun India Pvt Ltd v UOI 2019 (29) GSTL 3 (Bom)", "Jotun India Pvt Ltd", "UOI", 2019, false, "Bombay High Court"),
                Arguments.of("Hindustan Steel Ltd v. State of Orissa", "Hindustan Steel Ltd", "State of Orissa", null, false, null),
                Arguments.of("Example Motors v. CCE, CESTAT Mumbai, Final Order No. A/85/2020", "Example Motors", "CCE", null, false, "CESTAT"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("table")
    void readsPartiesYearAndCourt(String citation, String petitioner, String respondent, Integer year, boolean exact, String court) {
        CaseCitation c = CaseCitation.parse(citation);
        assertEquals(petitioner, c.petitioner(), citation);
        assertEquals(respondent, c.respondent(), citation);
        assertEquals(year, c.year(), citation);
        if (year != null) assertEquals(exact, c.yearExact(), citation);
        assertEquals(court, c.court(), citation);
    }
}
