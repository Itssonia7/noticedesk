package com.noticedesk.api.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.CitationVerificationAgent;
import com.noticedesk.api.agent.DraftingAgent.DraftingInput;
import com.noticedesk.api.agent.IndianKanoonClient;
import com.noticedesk.api.agent.IndianKanoonClient.IkDoc;
import com.noticedesk.api.agent.IssueMatchingAgent;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedNoticeInfo;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchingResult;
import com.noticedesk.api.agent.NewIssueDraftingAgent;
import com.noticedesk.api.agent.NewIssueDraftingAgent.NewIssueDraftingResult;
import com.noticedesk.api.agent.PartialDraftingAgent;
import com.noticedesk.api.agent.PartialDraftingAgent.RawAiCitation;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.model.matching.DraftCheckResult;
import com.noticedesk.api.model.matching.ReplyTemplate;
import com.noticedesk.api.model.matching.StageTemplate;
import com.noticedesk.api.model.matching.TemplateBlock;
import com.noticedesk.api.service.citations.InMemoryLibraryCitationStore;
import com.noticedesk.api.service.citations.LibraryCitation;
import com.noticedesk.api.service.citations.LibraryCitationService;
import com.noticedesk.api.service.findings.DraftFinding;
import com.noticedesk.api.service.findings.DraftFindings;
import com.noticedesk.api.service.llm.ApiUsageLogService;
import com.noticedesk.api.service.matching.DraftCheckService;
import com.noticedesk.api.service.matching.ReplyAssemblyService;
import com.noticedesk.api.service.matching.TemplateFillService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The citation set of the 10 December paid live run (synthetic Section 74 notice), replayed with a fake IndianKanoon
 * client: 15 searches, Rs 7.50, zero verified and 15 blocking findings then. Here half the twelve non-case references
 * and two case citations (Mohit Minerals, the Kaveri Exports advance ruling) come from a filled template, the other six
 * and Pradeep Goyal from the new-issue writer. Expected (phase A2): ONE search (Pradeep Goyal, AI-written case law); no
 * search for the twelve non-case references or the template citations; no blocking citation finding; one grouped
 * "not yet verified in the library" warning (Mohit Minerals, Kaveri Exports) and one grouped "official references"
 * warning (the twelve, the two [VERIFY] ones first). The fake answers are written for this test; no network call.
 */
class Dec10CitationSetPipelineTest {

    static final String PRADEEP_GOYAL = "Pradeep Goyal v. Union of India, W.P.(C) No. 320 of 2022, decided 18.07.2022 / 2022 LiveLaw (SC) 654";
    static final String MOHIT_MINERALS = "Union of India v. Mohit Minerals Pvt. Ltd., 2022 SCC OnLine SC 657 / (2022) 10 SCC 700, Civil Appeal No. 1390 of 2022, decided 19.05.2022";
    static final String KAVERI = "Kaveri Exports, In re, AAR-Telangana, TSAAR Order No. 12 of 2023 dated 24.05.2023, [2023] 152 taxmann.com 273";

    /** The six non-case references in the template. */
    static final List<String> TEMPLATE_NON_CASE = List.of(
            "Section 75(4)",
            "Section 17(5)(d), CGST Act 2017",
            "Rule 89(1A) of the CGST Rules, inserted by Notification No. 35/2021-Central Tax dated 24.09.2021 [VERIFY]",
            "Circular No. 122/41/2019-GST dated 05.11.2019",
            "Notification No. 35/2017-Central Tax (Rate) [entry 122A, HSN 4907]",
            "CBIC FAQ (relied on in the notice)");
    /** The six non-case references the AI writer cited. */
    static final List<String> AI_NON_CASE = List.of(
            "Section 77(1), CGST Act",
            "Section 19(2), IGST Act",
            "Circular No. 128/47/2019-GST dated 23.12.2019",
            "Circular No. 162/18/2021-GST dated 25.09.2021 [VERIFY]",
            "Notification No. 14/2022-Central Tax dated 05.07.2022",
            "Notification No. 08/2017-Integrated Tax (Rate) and Notification No. 10/2017-Integrated Tax (Rate), both dated 28.06.2017");

    private final ObjectMapper om = new ObjectMapper();
    private IssueMatchingAgent matchingAgent;
    private NewIssueDraftingAgent newIssueAgent;
    private IndianKanoonClient ikClient;
    private TemplateFillService fill;
    private ReplyAssemblyService assembly;
    private AppProperties props;
    private final List<String> asked = new ArrayList<>();
    private ReplyTemplate template;

    @BeforeEach
    void setUp() throws Exception {
        fill = new TemplateFillService(null, null, om);
        assembly = new ReplyAssemblyService(null, null, om);
        assembly.registerInMemoryStageTemplate(new StageTemplate("scn_74", 1, null, null, "active",
                Map.of("12", "<p>Prayer under {{notice.section}}.</p>", "15", "<p>Checklist.</p>"), null, null, null));
        List<String> templateCites = new ArrayList<>(TEMPLATE_NON_CASE);
        templateCites.add(MOHIT_MINERALS);
        templateCites.add(KAVERI);
        template = new ReplyTemplate("TPL-SYN-74", 1, "CARD-SYN-74", LocalDate.of(2017, 7, 1), LocalDate.of(2099, 12, 31), "active",
                List.of(new TemplateBlock("BLK-SYN-04", 4, "<p>Synthetic ground: the refund formula of Rule 89(1A) [VERIFY] applies and"
                                + " no hearing under Section 75(4) was given.</p>", templateCites.subList(0, 4), null),
                        new TemplateBlock("BLK-SYN-06", 6, "<p>Synthetic submission relying on the Mohit Minerals judgment and an advance"
                                + " ruling.</p>", templateCites.subList(4, templateCites.size()), null)),
                List.of(), List.of(), "Synthetic summary.", List.of(), null, null, null);
        fill.registerInMemoryTemplate(template);

        matchingAgent = mock(IssueMatchingAgent.class);
        newIssueAgent = mock(NewIssueDraftingAgent.class);
        ikClient = mock(IndianKanoonClient.class);
        props = new AppProperties();
        props.getCitation().setIndiankanoonApiToken("synthetic-token");
        props.getCitation().getIndiankanoon().setCostInrPerSearch(0.50);

        MatchedNoticeInfo info = new MatchedNoticeInfo("SYN/74/1", "DIN-SYN", "2026-11-20", "within 30 days", "2021-22", "FY 2021-22",
                250000.0, "Officer");
        MatchingResult mr = new MatchingResult(info, List.of(
                new MatchedIssue(1, "full", List.of("CARD-SYN-74"), "w", List.of(),
                        Map.of("period", "FY 2021-22", "amount", 150000.0, "legal_section", "Section 74"), List.of("2"), List.of()),
                new MatchedIssue(2, "none", List.of(), "w", List.of(),
                        Map.of("period", "FY 2021-22", "amount", 100000.0, "legal_section", "Section 74"), List.of("3"), List.of())),
                Map.of("issue", List.of(2, 3)), List.of(), List.of(), "h", 1, 1, 0, 0);
        when(matchingAgent.matchNoticeWithOcrText(anyString(), anyString(), any(), any(), any())).thenReturn(mr);

        List<RawAiCitation> aiCites = new ArrayList<>();
        for (String s : AI_NON_CASE) aiCites.add(new RawAiCitation(s, null, null, null, "reference"));
        aiCites.add(new RawAiCitation(PRADEEP_GOYAL, "Supreme Court", 2022, null, "limitation"));
        when(newIssueAgent.generateNewIssueDraft(any(), any(), anyString(), anyString(), any(), anyBoolean(), any()))
                .thenReturn(new NewIssueDraftingResult(2, "<p>Synthetic second ground; see Pradeep Goyal v. Union of India and"
                        + " Circular No. 162/18/2021-GST [VERIFY].</p>", "<li><strong>Para 3:</strong> Denied.</li>",
                        "<p>Synthetic law.</p>", aiCites, "Fine.", List.of(), "Second summary.", "test-model-new", "new_issue_v2"));

        when(ikClient.search(anyString(), anyString())).thenAnswer(inv -> {
            String q = inv.getArgument(1);
            asked.add(q);
            if (q.equals("Pradeep Goyal v. Union of India")) {
                return List.of(new IkDoc("101", "Pradeep Goyal vs Union Of India on 18 July, 2022", "Supreme Court of India", "2022-07-18"));
            }
            return List.of();
        });
    }

    private V7DraftingPipelineService pipeline(LibraryCitationService library) {
        ApiUsageLogService usage = new ApiUsageLogService(null, props);
        CitationVerificationAgent agent = new CitationVerificationAgent(om, props, usage, null, ikClient);
        V7DraftingPipelineService p = new V7DraftingPipelineService(matchingAgent, null, om, fill, assembly, new DraftCheckService(null),
                mock(PartialDraftingAgent.class), newIssueAgent, null, agent, props, usage);
        if (library != null) p.setLibraryCitationService(library);
        return p;
    }

    private static DraftingInput input() {
        return new DraftingInput(UUID.randomUUID(), "formal", null, "Synthetic Traders Private Limited", null, null, null,
                "27AAAAA0000A1Z5", "Maharashtra", "CGST Act", "2021-22", null,
                Map.of("document_type", "scn_74", "section", "Section 74"), Map.of(),
                "Show cause notice under Section 74.\n1. Intro.\n2. Refund wrongly granted.\n3. Other ground.",
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null, null);
    }

    private static DraftCheckResult check(DraftingPipelineResult r, String name) {
        return r.checkResults().stream().filter(c -> c.checkName().equals(name)).findFirst().orElseThrow(() -> new AssertionError(name));
    }

    private static String section(DraftingPipelineResult r, int num) {
        return r.draft().sections().stream().filter(s -> s.num() == num).findFirst().orElseThrow().bodyHtml();
    }

    @Test
    void onlyTheAiWrittenCaseIsSearched_andTheFindingsAreTheDecidedOnes() {
        DraftingPipelineResult r = pipeline(null).runPipeline(input());

        // one search: the AI-written case, by its party names
        assertEquals(List.of("Pradeep Goyal v. Union of India"), asked);
        for (String s : TEMPLATE_NON_CASE) assertFalse(asked.stream().anyMatch(q -> q.contains(s.substring(0, 12))), s);
        for (String s : AI_NON_CASE) assertFalse(asked.stream().anyMatch(q -> q.contains(s.substring(0, 12))), s);
        assertTrue(asked.stream().noneMatch(q -> q.contains("Mohit") || q.contains("Kaveri")));
        assertEquals(1, r.citationSummary().get("ik_calls"));
        assertEquals(0, new BigDecimal("0.50").compareTo((BigDecimal) r.citationSummary().get("ik_cost_inr")));
        assertEquals(1L, r.citationSummary().get("verified"));

        // findings: the AI case verified; nothing blocking from citations; one pending warning; one official warning
        assertTrue(check(r, "CHECK_AI_CITATIONS_VERIFIED").passed());
        assertTrue(check(r, DraftCheckService.CHECK_TEMPLATE_CITATIONS_VERIFIED).passed());
        List<DraftFinding> findings = DraftFindings.fromChecks(r.checkResults());
        List<DraftFinding> citationFindings = findings.stream().filter(f -> f.check().contains("CITATION") || f.check().contains("REFERENCE")).toList();
        assertEquals(2, citationFindings.size(), citationFindings.toString());
        assertTrue(citationFindings.stream().noneMatch(DraftFinding::blocking), citationFindings.toString());
        assertTrue(findings.stream().noneMatch(f -> f.message().contains("no judgment with this name was found")), findings.toString());

        DraftCheckResult pending = check(r, "CHECK_LIBRARY_CITATIONS_PENDING");
        List<?> pendingItems = (List<?>) pending.details().get("citations");
        assertEquals(2, pendingItems.size(), pending.details().toString());
        assertTrue(pendingItems.toString().contains("Mohit Minerals") && pendingItems.toString().contains("not yet verified in the library"));
        assertTrue(pendingItems.toString().contains("Kaveri Exports") && pendingItems.toString().contains("advance ruling, to be verified by a partner"));

        DraftCheckResult official = check(r, "CHECK_OFFICIAL_REFERENCES");
        List<?> refs = (List<?>) official.details().get("references");
        assertEquals(12, refs.size(), official.details().toString());
        assertEquals(2L, official.details().get("verify_marked"));
        assertTrue(((Map<?, ?>) refs.get(0)).get("verify").equals(true) && ((Map<?, ?>) refs.get(1)).get("verify").equals(true),
                "the [VERIFY] ones first");
        DraftFinding officialFinding = findings.stream().filter(f -> f.check().equals("CHECK_OFFICIAL_REFERENCES")).findFirst().orElseThrow();
        assertTrue(officialFinding.message().startsWith("Official references used in this reply (not case law, not searched): marked to verify: [VERIFY]"),
                officialFinding.message());

        // the citations table: the AI case and the template case / ruling; no statute is a "citation" any more
        assertEquals(3, r.citations().size(), r.citations().toString());

        // [VERIFY] never in the client-facing text; in the partner note (Section 13)
        for (var s : r.draft().sections()) {
            if (s.num() != 13) assertFalse(s.bodyHtml().contains("[VERIFY]"), "section " + s.num() + ": " + s.bodyHtml());
        }
        String s13 = section(r, 13);
        assertTrue(s13.contains("[VERIFY] Rule 89(1A)"), s13);
        assertTrue(s13.contains("Citations block: case law 2, advance ruling 1"), s13);
        assertTrue(s13.contains("IndianKanoon searches in this run: 1, cost Rs 0.50"), s13);
    }

    @Test
    void storedLibraryResultsDecideTheTemplateFindings_stillWithoutASearch() {
        InMemoryLibraryCitationStore store = new InMemoryLibraryCitationStore();
        LibraryCitationService library = new LibraryCitationService(store);
        library.sync(List.of(template));
        LibraryCitation mohit = store.list(null, "case_law", null, false).get(0);
        store.update(mohit.withSearchResult("partial", "Union Of India vs M/S Mohit Minerals Pvt. Ltd. on 19 May, 2022",
                "Supreme Court of India", "2022-05-19", "https://indiankanoon.org/doc/102/", "102",
                "Name matched; mismatch in court (cited: Delhi High Court, IndianKanoon: Supreme Court of India)", 1, library.now()));
        LibraryCitation kaveri = store.list(null, "advance_ruling", null, false).get(0);
        library.recordManual(kaveri.citationId(), "verified_manually", "AAR Telangana order copy on file", "read by the partner", "user-1");

        DraftingPipelineResult r = pipeline(library).runPipeline(input());

        assertEquals(List.of("Pradeep Goyal v. Union of India"), asked, "template citations are never searched");
        DraftCheckResult tc = check(r, DraftCheckService.CHECK_TEMPLATE_CITATIONS_VERIFIED);
        assertFalse(tc.passed());
        List<DraftFinding> blocking = DraftFindings.fromChecks(List.of(tc));
        assertEquals(1, blocking.size());
        assertTrue(blocking.get(0).blocking());
        assertTrue(blocking.get(0).message().contains("card CARD-SYN-74, template TPL-SYN-74 version 1"), blocking.get(0).message());
        assertTrue(blocking.get(0).message().contains("fix it in the library entry or have a partner verify it"), blocking.get(0).message());
        assertTrue(check(r, "CHECK_LIBRARY_CITATIONS_PENDING").passed(), "nothing pending: Mohit has a result, Kaveri a manual verification");
    }
}
