package com.noticedesk.api.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.IndianKanoonClient.IkDoc;
import com.noticedesk.api.agent.PartialDraftingAgent.RawAiCitation;
import com.noticedesk.api.config.AppProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Case-law search queries are built from the party names (not the docket numbers, reporter citations and dates), with a
 * fixed ladder of fallbacks counted against the cap, and a hit is judged on normalised party names plus year / court.
 * The fake answers below have the shape of IndianKanoon's search answer (title "X vs Y on d Month, yyyy", docsource,
 * publishdate); they are written for this test, NOT recorded from the live service, and no network call is made.
 */
class CaseLawQueryLadderTest {

    static final String PRADEEP_GOYAL = "Pradeep Goyal v. Union of India, W.P.(C) No. 320 of 2022, decided 18.07.2022 / 2022 LiveLaw (SC) 654";
    static final String MOHIT_MINERALS = "Union of India v. Mohit Minerals Pvt. Ltd., 2022 SCC OnLine SC 657 / (2022) 10 SCC 700, Civil Appeal No. 1390 of 2022, decided 19.05.2022";
    static final String KAVERI = "Kaveri Exports, In re, AAR-Telangana, TSAAR Order No. 12 of 2023 dated 24.05.2023, [2023] 152 taxmann.com 273";

    static Stream<Arguments> ladders() {
        return Stream.of(
                Arguments.of(PRADEEP_GOYAL, List.of("Pradeep Goyal v. Union of India", "pradeep goyal 2022")),
                Arguments.of(MOHIT_MINERALS, List.of("Union of India v. Mohit Minerals Pvt. Ltd.", "union india mohit minerals", "mohit minerals 2022")),
                Arguments.of(KAVERI, List.of("Kaveri Exports", "kaveri exports 2023")),
                Arguments.of("M/s Example Traders v. State of Gujarat, 2023 (70) GSTL 123 (Guj HC)",
                        List.of("Example Traders v. State of Gujarat", "example traders 2023")),
                Arguments.of("Example Ltd. vs. Commissioner of CGST, Delhi, 2021 SCC OnLine Del 1234",
                        List.of("Example Ltd. vs. Commissioner of CGST, Delhi", "example commissioner central", "example 2021")),
                Arguments.of("CCE v. Example Chemicals, (2002) 2 SCC 127", List.of("CCE v. Example Chemicals", "example chemicals 2002")),
                Arguments.of("In re Example Polymers Pvt Ltd", List.of("Example Polymers Pvt Ltd")),
                // seven words as searched: the two-words-a-party short form is a second rung; no year, no third
                Arguments.of("Acme Steel Ltd v. Union of India", List.of("Acme Steel Ltd v. Union of India", "acme steel union india")),
                Arguments.of("Diya Agencies v. State Tax Officer", List.of("Diya Agencies v. State Tax Officer")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("ladders")
    void theLadderIsBuiltFromThePartyNames(String citation, List<String> expected) {
        var parsed = com.noticedesk.api.service.citations.CaseCitation.parse(citation);
        assertEquals(expected, CitationVerificationAgent.searchLadder(citation, parsed.court(), parsed.year(), false));
    }

    @Test
    void beforeThisChangeTheWholeCitationWasSearched() {
        // the first search of 10 December carried the docket number, the date and the second report: no title has that
        assertTrue(CitationVerificationAgent.searchQuery(PRADEEP_GOYAL).contains("W.P.(C) No. 320 of 2022"));
        assertEquals("Pradeep Goyal v. Union of India", CitationVerificationAgent.searchLadder(PRADEEP_GOYAL, null, 2022, false).get(0));
    }

    @Test
    void withFiltersOnTheCourtAndYearGoAsFilters() {
        assertEquals(List.of("Pradeep Goyal v. Union of India doctypes: supremecourt", "pradeep goyal fromdate: 1-1-2021 todate: 31-12-2022"),
                CitationVerificationAgent.searchLadder(PRADEEP_GOYAL, "Supreme Court", 2022, true));
    }

    // ------------------------------------------------------------------ verification against fake answers

    static IkDoc doc(String id, String title, String source, String date) {
        return new IkDoc(id, title, source, date);
    }

    static final List<IkDoc> UNRELATED = List.of(
            doc("900", "Vodafone Idea Ltd vs Union Of India on 1 March, 2022", "Bombay High Court", "2022-03-01"),
            doc("901", "Tata Teleservices Ltd vs Union Of India on 5 July, 2017", "Delhi High Court", "2017-07-05"));

    static Stream<Arguments> verifications() {
        return Stream.of(
                // citation, fake answers by query, expected status, expected searches
                Arguments.of(PRADEEP_GOYAL, Map.of("Pradeep Goyal v. Union of India",
                        List.of(doc("1", "Pradeep Goyal vs Union Of India on 18 July, 2022", "Supreme Court of India", "2022-07-18"))),
                        "VERIFIED", 1),
                Arguments.of(MOHIT_MINERALS, Map.of("Union of India v. Mohit Minerals Pvt. Ltd.",
                        List.of(doc("2", "Union Of India vs M/S Mohit Minerals Pvt. Ltd. on 19 May, 2022", "Supreme Court of India", "2022-05-19"))),
                        "VERIFIED", 1),
                // the full names miss (other judgments), the short form finds it
                Arguments.of(MOHIT_MINERALS, Map.of("Union of India v. Mohit Minerals Pvt. Ltd.", UNRELATED,
                        "union india mohit minerals",
                        List.of(doc("2", "Union Of India vs M/S Mohit Minerals Pvt. Ltd. on 19 May, 2022", "Supreme Court of India", "2022-05-19"))),
                        "VERIFIED", 2),
                Arguments.of("M/s Example Traders v. State of Gujarat, 2023 (70) GSTL 123 (Guj HC)", Map.of("Example Traders v. State of Gujarat",
                        List.of(doc("3", "M/S Example Traders vs State Of Gujarat on 3 March, 2023", "Gujarat High Court", "2023-03-03"))),
                        "VERIFIED", 1),
                // the reported year may be the year after the judgment
                Arguments.of("M/s Example Traders v. State of Gujarat, 2023 (70) GSTL 123 (Guj HC)", Map.of("Example Traders v. State of Gujarat",
                        List.of(doc("3", "M/S Example Traders vs State Of Gujarat on 20 December, 2022", "Gujarat High Court", "2022-12-20"))),
                        "VERIFIED", 1),
                // only the distinctive party and the year find it (third rung; the short form missed too)
                Arguments.of("Example Ltd. vs. Commissioner of CGST, Delhi, 2021 SCC OnLine Del 1234", Map.of(
                        "Example Ltd. vs. Commissioner of CGST, Delhi", UNRELATED,
                        "example 2021", List.of(doc("4", "Example Limited vs Commissioner Of Central Goods And Services Tax, Delhi on 5 May, 2021",
                                "Delhi High Court", "2021-05-05"))),
                        "VERIFIED", 3),
                Arguments.of("CCE v. Example Chemicals, (2002) 2 SCC 127", Map.of("CCE v. Example Chemicals",
                        List.of(doc("5", "Commissioner Of Central Excise vs Example Chemicals on 10 January, 2002", "Supreme Court of India", "2002-01-10"))),
                        "VERIFIED", 1),
                // a decision date is exact: a judgment of another year is a partial match
                Arguments.of("Example Steels v. State of Gujarat, decided 12.03.2019 (Guj HC)", Map.of("Example Steels v. State of Gujarat",
                        List.of(doc("6", "Example Steels vs State Of Gujarat on 12 March, 2020", "Gujarat High Court", "2020-03-12"))),
                        "VERIFIED_PARTIAL", 1),
                // the court named differs from the docsource: partial
                Arguments.of("Example Steels v. State of Gujarat, 2019 (25) GSTL 9 (Bom)", Map.of("Example Steels v. State of Gujarat",
                        List.of(doc("6", "Example Steels vs State Of Gujarat on 12 March, 2019", "Gujarat High Court", "2019-03-12"))),
                        "VERIFIED_PARTIAL", 1),
                // a single-party "In re" citation without a year: one rung only
                Arguments.of("In re Example Polymers Pvt Ltd", Map.of(), "NOT_FOUND", 1),
                // nothing found on any rung: every rung was one search
                Arguments.of(PRADEEP_GOYAL, Map.of(), "NOT_FOUND", 2));
    }

    @ParameterizedTest(name = "{2} after {3} search(es): {0}")
    @MethodSource("verifications")
    void verifiesAgainstFakeAnswers(String citation, Map<String, List<IkDoc>> answers, String status, int searches) throws Exception {
        IndianKanoonClient ik = mock(IndianKanoonClient.class);
        List<String> asked = new ArrayList<>();
        when(ik.search(anyString(), anyString())).thenAnswer(inv -> {
            String q = inv.getArgument(1);
            asked.add(q);
            return answers.getOrDefault(q, List.of());
        });
        AppProperties props = new AppProperties();
        props.getCitation().setIndiankanoonApiToken("synthetic-token");
        CitationVerificationAgent agent = new CitationVerificationAgent(new ObjectMapper(), props, null, null, ik);

        // as the writers give it: the citation text, no structured court or year (both read from the text)
        var result = agent.verifyAiCitations(List.of(new RawAiCitation(citation, null, null, null, "x")), UUID.randomUUID());

        assertEquals(status, result.citations().get(0).status(), result.citations().get(0).details() + " / asked " + asked);
        assertEquals(searches, asked.size(), asked.toString());
        assertEquals(searches, result.summary().get("ik_calls"));
    }

    @Test
    void theLadderStopsAtTheCallCap() throws Exception {
        IndianKanoonClient ik = mock(IndianKanoonClient.class);
        when(ik.search(anyString(), anyString())).thenReturn(UNRELATED);
        AppProperties props = new AppProperties();
        props.getCitation().setIndiankanoonApiToken("synthetic-token");
        props.getCitation().setMaxCallsPerDraft(2);
        CitationVerificationAgent agent = new CitationVerificationAgent(new ObjectMapper(), props, null, null, ik);
        var r = agent.verifyAiCitations(List.of(new RawAiCitation(MOHIT_MINERALS, null, null, null, "x")), UUID.randomUUID());
        assertEquals("NOT_FOUND", r.citations().get(0).status());
        assertTrue(r.citations().get(0).details().endsWith("; no third search (IK call cap reached)"), r.citations().get(0).details());
        assertEquals(2, r.summary().get("ik_calls"));
    }

    @Test
    void theDistinctivePartyIsTheOneThatIsNotTheState() {
        var p = com.noticedesk.api.service.citations.CaseCitation.parse(MOHIT_MINERALS);
        assertEquals("mohit minerals", CitationVerificationAgent.distinctiveParty(p));
        assertEquals("example chemicals", CitationVerificationAgent.distinctiveParty(
                com.noticedesk.api.service.citations.CaseCitation.parse("CCE v. Example Chemicals")));
        assertNull(CitationVerificationAgent.distinctiveParty(
                com.noticedesk.api.service.citations.CaseCitation.parse("Union of India v. State of Gujarat")));
    }
}
