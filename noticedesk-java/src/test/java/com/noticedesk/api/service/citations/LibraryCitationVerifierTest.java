package com.noticedesk.api.service.citations;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.CitationVerificationAgent;
import com.noticedesk.api.agent.IndianKanoonClient;
import com.noticedesk.api.agent.IndianKanoonClient.IkDoc;
import com.noticedesk.api.agent.IndianKanoonFatalException;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.exception.AppException;
import com.noticedesk.api.service.llm.ApiUsageLogService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.noticedesk.api.service.citations.LibraryCitationServiceTest.template;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * The one-time library check: dry run, the hard maximum, resumable, never the same key twice, results stored. Fake
 * IndianKanoon client (answers written for this test, shaped like the search API's); no network call.
 */
class LibraryCitationVerifierTest {

    static final String CASE_A = "Example Traders v. State of Gujarat, 2023 (70) GSTL 123 (Guj HC)";   // ladder: 2 searches
    static final String CASE_B = "Example Chemicals v. Union of India, (2019) 5 SCC 1";              // ladder: 2 searches
    static final String CASE_C = "Example Polymers Ltd v. Commissioner of CGST, Delhi, decided 12.03.2021 (Del)"; // ladder: 3

    InMemoryLibraryCitationStore store;
    LibraryCitationService library;
    IndianKanoonClient ik;
    AppProperties props;
    LibraryCitationVerifier verifier;
    List<String> asked;

    @BeforeEach
    void setUp() throws Exception {
        store = new InMemoryLibraryCitationStore();
        library = new LibraryCitationService(store);
        ik = mock(IndianKanoonClient.class);
        asked = new ArrayList<>();
        Map<String, List<IkDoc>> answers = new HashMap<>();
        answers.put("Example Traders v. State of Gujarat",
                List.of(new IkDoc("31", "M/S Example Traders vs State Of Gujarat on 3 March, 2023", "Gujarat High Court", "2023-03-03")));
        answers.put("Example Chemicals v. Union of India",
                List.of(new IkDoc("32", "Example Chemicals Ltd vs Union Of India on 9 May, 2016", "Supreme Court of India", "2016-05-09")));
        when(ik.search(anyString(), anyString())).thenAnswer(inv -> {
            String q = inv.getArgument(1);
            asked.add(q);
            return answers.getOrDefault(q, List.of());
        });
        props = new AppProperties();
        props.getCitation().setIndiankanoonApiToken("synthetic-token");
        props.getCitation().getIndiankanoon().setCostInrPerSearch(0.50);
        CitationVerificationAgent agent = new CitationVerificationAgent(new ObjectMapper(), props, new ApiUsageLogService(null, props), null, ik);
        verifier = new LibraryCitationVerifier(library, agent, props);

        // two templates share case A (and its spelling differs); an advance ruling and a section are never searched
        library.sync(List.of(
                template("TPL-1", 1, "CARD-1", List.of(CASE_A, CASE_B, "Section 16(4), CGST Act", "In re Example Foods (AAR Karnataka)")),
                template("TPL-2", 1, "CARD-2", List.of("M/s Example Traders vs State of Gujarat, 2023 (70) GSTL 123 (Guj HC)", CASE_C))));
    }

    private List<LibraryCitation> caseRecords() {
        return store.list(null, "case_law", null, false);
    }

    @Test
    void syncAndDryRunSearchNothingAndWriteNothing() {
        assertTrue(asked.isEmpty(), "the sync lists citations only");
        int writes = store.inserts + store.updates;
        Map<String, Object> r = verifier.run(0, false);
        assertEquals(true, r.get("dry_run"));
        assertEquals(3, r.get("distinct_case_citations_to_search"), "case A once for its two records");
        assertEquals(3, r.get("searches_needed_min"));
        assertEquals(7, r.get("searches_needed_max"), "2 + 2 + 3 rungs");
        assertEquals(0, new BigDecimal("1.50").compareTo((BigDecimal) r.get("cost_inr_min")));
        assertEquals(0, new BigDecimal("3.50").compareTo((BigDecimal) r.get("cost_inr_max")));
        assertEquals(1, r.get("advance_rulings_for_partner"));
        assertEquals(0, r.get("searches_made"));
        // dry_run true with a maximum is still a dry run
        assertEquals(true, verifier.run(50, true).get("dry_run"));
        assertTrue(asked.isEmpty());
        assertEquals(writes, store.inserts + store.updates);
    }

    @Test
    void theMaximumIsRespected_andTheRunResumesWithoutSearchingAKeyTwice() {
        Map<String, Object> first = verifier.run(3, false);   // A (ladder 2, found on 1) and B (ladder 2) fit in 3; C (3) waits
        assertTrue((int) first.get("searches_made") <= 3, first.toString());
        int afterFirst = asked.size();
        assertEquals(afterFirst, first.get("searches_made"));

        Map<String, Object> second = verifier.run(10, false);
        Map<String, Object> third = verifier.run(10, false);
        assertEquals(0, third.get("searches_made"), "nothing left to search");
        assertEquals(0, third.get("distinct_case_citations_to_search"));

        // every query was asked once only, across the three runs
        assertEquals(asked.size(), new java.util.HashSet<>(asked).size(), asked.toString());
        assertTrue(caseRecords().stream().noneMatch(c -> "unchecked".equals(c.status())), caseRecords().toString());
        assertEquals((int) first.get("searches_made") + (int) second.get("searches_made"), asked.size());
    }

    @Test
    void aKeyWhoseLadderDoesNotFitIsLeftForTheNextRun() {
        Map<String, Object> r = verifier.run(1, false);
        // case A needs up to 2 searches: it does not fit in 1, nothing is searched
        assertEquals(0, r.get("searches_made"));
        assertEquals(3, r.get("remaining"));
        assertEquals("maximum of 1 search(es) reached", r.get("stopped_reason"));
        assertTrue(asked.isEmpty());
    }

    @Test
    void resultsAreStoredOnEveryRecordOfTheKey() {
        Map<String, Object> r = verifier.run(20, false);
        assertEquals(3, r.get("checked"));
        for (LibraryCitation c : caseRecords()) {
            if (c.normalisedKey().contains("traders")) {
                assertEquals("verified", c.status(), c.toString());
                assertEquals("M/S Example Traders vs State Of Gujarat on 3 March, 2023", c.matchedTitle());
                assertEquals("Gujarat High Court", c.matchedCourt());
                assertEquals("2023-03-03", c.matchedDate());
                assertEquals("https://indiankanoon.org/doc/31/", c.matchedUrl());
                assertEquals("31", c.matchedDocId());
                assertEquals("indiankanoon", c.checkMethod());
                assertNotNull(c.checkedAt());
                assertEquals(1, c.searchAttempts());
            } else if (c.normalisedKey().contains("chemicals")) {
                assertEquals("partial", c.status(), "a 2016 judgment for a 2019 report: year mismatch");
                assertTrue(c.checkDetail().contains("year"), c.checkDetail());
            } else {
                assertEquals("not_found", c.status());
                assertEquals(3, c.searchCount());
            }
        }
        assertEquals(2, caseRecords().stream().filter(c -> c.normalisedKey().contains("traders")).count());
        assertEquals(1, asked.stream().filter(q -> q.startsWith("Example Traders")).count(), "case A searched once for both templates");
        // the advance ruling and the section were never searched
        assertTrue(asked.stream().noneMatch(q -> q.toLowerCase().contains("foods") || q.contains("16(4)")), asked.toString());
        // A and B are found on their first rung, C misses on all three: 5 searches at 0.50
        assertEquals(5, asked.size(), asked.toString());
        assertEquals(5, r.get("searches_made"));
        assertEquals(0, new BigDecimal("2.50").compareTo((BigDecimal) r.get("cost_inr")));
    }

    @Test
    void aNewTemplateVersionGetsTheStoredResultWithoutASearch() {
        verifier.run(20, false);
        int searches = asked.size();
        library.sync(List.of(template("TPL-1", 2, "CARD-1", List.of(CASE_A)), template("TPL-2", 1, "CARD-2", List.of(CASE_C))));
        LibraryCitation v2 = store.forTemplate("TPL-1", 2).get(0);
        assertEquals("verified", v2.status());
        assertEquals("copied", v2.checkMethod());
        assertEquals(0, verifier.run(20, false).get("searches_made"));
        assertEquals(searches, asked.size());
    }

    @Test
    void anApiErrorLeavesTheCitationUnchecked_andItIsNotSearchedAgain() throws Exception {
        reset(ik);
        when(ik.search(anyString(), anyString())).thenAnswer(inv -> {
            asked.add(inv.getArgument(1));
            throw new IOException("synthetic network error");
        });
        Map<String, Object> r = verifier.run(20, false);
        assertEquals(3, ((Map<?, ?>) r.get("results")).get("error"));
        assertTrue(caseRecords().stream().allMatch(c -> "unchecked".equals(c.status()) && c.searchAttempts() == 1));
        int searched = asked.size();
        Map<String, Object> again = verifier.run(20, false);
        assertEquals(0, again.get("searches_made"));
        assertEquals(3, again.get("case_citations_tried_before_with_api_error"));
        assertEquals(searched, asked.size());
    }

    @Test
    void anAuthErrorStopsTheRun_andAMissingTokenSearchesNothing() throws Exception {
        reset(ik);
        when(ik.search(anyString(), anyString())).thenThrow(IndianKanoonFatalException.forHttpStatus(401));
        Map<String, Object> r = verifier.run(20, false);
        assertTrue(r.get("stopped_reason").toString().contains("HTTP 401"), r.toString());
        assertTrue(caseRecords().stream().allMatch(c -> "unchecked".equals(c.status()) && c.searchAttempts() == 0));

        props.getCitation().setIndiankanoonApiToken(null);
        if (System.getenv("INDIANKANOON_API_TOKEN") == null) {
            AppException e = assertThrows(AppException.class, () -> verifier.run(20, false));
            assertEquals(422, e.getHttpStatus());
        }
    }
}
