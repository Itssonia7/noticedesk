package com.noticedesk.api.service.findings;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.DraftingAgent.DraftSection;
import com.noticedesk.api.agent.IssueMatchingAgent;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import com.noticedesk.api.agent.NewIssueDraftingAgent;
import com.noticedesk.api.agent.NewIssueDraftingAgent.NewIssueDraftingResult;
import com.noticedesk.api.agent.PartialDraftingAgent;
import com.noticedesk.api.agent.PartialDraftingAgent.PartialDraftingResult;
import com.noticedesk.api.agent.PartialDraftingAgent.PartialSectionAddition;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.controller.DraftController;
import com.noticedesk.api.exception.AppException;
import com.noticedesk.api.model.matching.DraftCheckResult;
import com.noticedesk.api.model.matching.IssueCard;
import com.noticedesk.api.model.matching.ReplyTemplate;
import com.noticedesk.api.model.matching.StageTemplate;
import com.noticedesk.api.model.matching.TemplateBlock;
import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.TenantContextHolder;
import com.noticedesk.api.service.AuditService;
import com.noticedesk.api.service.DocxExportService;
import com.noticedesk.api.service.DraftingPipelineResult;
import com.noticedesk.api.service.IssueMatchRecord;
import com.noticedesk.api.service.V7DraftingPipelineService;
import com.noticedesk.api.service.matching.CatalogueService;
import com.noticedesk.api.service.matching.DraftCheckService;
import com.noticedesk.api.service.matching.IssueFlags;
import com.noticedesk.api.service.matching.ReplyAssemblyService;
import com.noticedesk.api.service.matching.TemplateFillService;
import com.noticedesk.api.service.matching.UnsureIssues;
import com.noticedesk.api.testsupport.SyntheticUnsureNotices;
import com.noticedesk.api.workflow.WorkflowDispatcher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Phase A4 end to end with fake model answers (no model call). The synthetic Section 73 notice has three objections that
 * sit between sibling cards with the deciding fact not in the notice; the fake matcher answers them "unsure". Such an
 * issue is not written (no template fill, no writer call), carries a marked gap and a "reply awaited" summary line, is
 * listed in the partner note with its candidates and deciding facts, is stored with status unsure, raises ONE blocking
 * finding, and that finding closes on an edit that writes the reply (or by an admin override). A candidate whose ready
 * draft is not valid for the notice stays listed but marked; fewer than two usable candidates reduce the issue.
 */
class UnsureIssuePipelineTest {

    private static final UUID TENANT = UUID.fromString("00000000-0000-4000-8000-00000000000a");
    private static final String ADMIN = "00000000-0000-4000-8000-0000000000a1";
    private static final UUID NOTICE = UUID.fromString("00000000-0000-4000-8000-000000000a41");

    private PartialDraftingAgent partialAgent;
    private NewIssueDraftingAgent newIssueAgent;
    private TemplateFillService fill;
    private V7DraftingPipelineService pipeline;
    private IssueMatchingAgent matcher;
    private InMemoryDraftFindingsService store;
    private DraftController controller;
    private final Map<String, IssueCard> cards = new LinkedHashMap<>();
    private final ObjectMapper om = new ObjectMapper();

    @BeforeEach
    void setUp() {
        matcher = mock(IssueMatchingAgent.class);
        answer(SyntheticUnsureNotices.godavariIssues());
        partialAgent = mock(PartialDraftingAgent.class);
        newIssueAgent = mock(NewIssueDraftingAgent.class);
        when(partialAgent.generatePartialDrafting(any(), any(), any(), anyString(), any(), anyBoolean(), any())).thenAnswer(inv -> {
            MatchedIssue i = inv.getArgument(0);
            return new PartialDraftingResult(List.of(new PartialSectionAddition(4, null, "<p>Reply to issue " + i.issueNo() + ".</p>"),
                    new PartialSectionAddition(6, null, "<p>Law on issue " + i.issueNo() + ".</p>")), List.of(), List.of(),
                    "Answered.", "test-model", "partial_drafting_v2");
        });
        when(newIssueAgent.generateNewIssueDraft(any(), any(), anyString(), anyString(), any(), anyBoolean(), any())).thenAnswer(inv -> {
            MatchedIssue i = inv.getArgument(0);
            return new NewIssueDraftingResult(i.issueNo(), "<p>New-issue ground for issue " + i.issueNo() + ".</p>", "",
                    "<p>New-issue law for issue " + i.issueNo() + ".</p>", List.of(), null, List.of(), "Written afresh.",
                    "test-model", "new_issue_v2");
        });
        fill = spy(new TemplateFillService(null, null, om));
        ReplyAssemblyService assembly = new ReplyAssemblyService(null, null, om);
        assembly.registerInMemoryStageTemplate(new StageTemplate("scn_73", 1, LocalDate.of(2017, 7, 1), null, "active",
                Map.of("12", "<p>Prayer under {{notice.section}}.</p>", "15", "<p>Checklist.</p>"), null, null, null));
        pipeline = new V7DraftingPipelineService(matcher, null, om, fill, assembly, new DraftCheckService(null), partialAgent,
                newIssueAgent, null, null);
        for (List<String> pair : SyntheticUnsureNotices.SIBLING_PAIRS) {
            for (String id : pair) card(id);
        }
        CatalogueService catalogue = mock(CatalogueService.class);
        when(catalogue.cardsById()).thenReturn(cards);
        pipeline.setCatalogueService(catalogue);

        store = new InMemoryDraftFindingsService();
        store.users.put(ADMIN, "Synthetic Partner");
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.queryForObject(contains("set_config"), anyMap(), eq(String.class))).thenReturn("ok");
        when(jdbc.queryForList(anyString(), anyMap())).thenAnswer(inv -> draftQuery(inv.getArgument(0), inv.getArgument(1)));
        when(jdbc.update(anyString(), anyMap())).thenReturn(1);
        DocxExportService docx = mock(DocxExportService.class);
        when(docx.renderReplyDocx(any(), anyBoolean())).thenReturn(new byte[]{1});
        controller = new DraftController(jdbc, mock(AuditService.class), new AppProperties(), mock(WorkflowDispatcher.class), docx, store);
        TenantContextHolder.set(new AuthClaims(ADMIN, TENANT.toString(), null, "partner"));
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    private void answer(List<MatchedIssue> issues) {
        when(matcher.matchNoticeWithOcrText(anyString(), anyString(), any(), any(), any()))
                .thenReturn(SyntheticUnsureNotices.matching(issues));
    }

    private void card(String id) {
        cards.put(id, new IssueCard(id, 1, "Title " + id, "s", List.of(), null, null, List.of(), List.of(), List.of(), null, "active",
                null, null, null));
    }

    /** A ready draft for {@code id} valid only from {@code from} (FY 2021-22 falls outside when {@code from} is later). */
    private void readyDraft(String id, LocalDate from) {
        fill.registerInMemoryTemplate(new ReplyTemplate("TPL-" + id, 1, id, from, null, "active",
                List.of(new TemplateBlock("BLK-" + id, 4, "<p>READY DRAFT OF " + id + "</p>", List.of(), null)), List.of(), List.of(),
                "Summary " + id + ".", List.of(), null, null, null));
    }

    private List<Map<String, Object>> draftQuery(String sql, Map<String, Object> p) {
        Object did = p.get("did");
        if (sql.contains("FROM matters m")) return List.of(new HashMap<>(Map.of("client_legal_name", "Synthetic", "financial_year", "2021-22")));
        if (!sql.contains("FROM drafts") || !(did instanceof UUID id) || !store.drafts.containsKey(id)) return List.of();
        Map<String, Object> row = new HashMap<>();
        row.put("draft_id", did);
        row.put("matter_id", UUID.randomUUID());
        row.put("version", 1);
        row.put("status", "draft");
        row.put("sections_json", "[]");
        row.put("internal_partner_note", "");
        return List.of(row);
    }

    private static String section(DraftingPipelineResult r, int n) {
        return r.draft().sections().stream().filter(s -> s.num() == n).map(DraftSection::bodyHtml).findFirst().orElse("");
    }

    private static List<Map<String, Object>> sections(List<DraftSection> list) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (DraftSection s : list) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("num", s.num());
            m.put("title", s.title());
            m.put("body_html", s.bodyHtml());
            out.add(m);
        }
        return out;
    }

    private UUID stored(DraftingPipelineResult r) {
        UUID id = UUID.randomUUID();
        List<Map<String, Object>> s = sections(r.draft().sections());
        store.putDraft(id, TENANT, NOTICE, s, r.checkContext(), List.of(), SyntheticUnsureNotices.godavari());
        store.storeForNewDraft(TENANT, NOTICE, id, r.checkResults(), DraftFindingsService.toSections(s), r.checkContext());
        return id;
    }

    private static IssueMatchRecord row(DraftingPipelineResult r, int no) {
        return r.issueMatches().stream().filter(m -> m.issueNo() == no).findFirst().orElseThrow();
    }

    private static String marker(int issueNo, String a, String b, String question) {
        return "[[MISSING: reply to Issue " + issueNo + " — awaiting CA choice between " + a + " and " + b + ". To decide: "
                + question + "]]";
    }

    private Set<Integer> writtenByPartialWriter() {
        Set<Integer> written = new TreeSet<>();
        for (var inv : mockingDetails(partialAgent).getInvocations()) written.add(((MatchedIssue) inv.getArguments()[0]).issueNo());
        return written;
    }

    @Test
    void anUnsureIssue_isAMarkedGap_notWritten_storedUnsure_andOneBlockingFindingEach() {
        DraftingPipelineResult r = pipeline.runPipeline(SyntheticUnsureNotices.godavariInput());

        // no writer call and no template fill for the three unsure issues: no cost
        assertEquals(Set.of(4, 5, 6, 7), writtenByPartialWriter());
        verifyNoInteractions(newIssueAgent);
        for (int no = 1; no <= 3; no++) {
            final int n = no;
            verify(fill, never()).fillTemplateForIssue(argThat(i -> i != null && i.issueNo() == n), any(), any());
        }

        // the marked gap in the issue-wise section, nothing in the legal submissions, "reply awaited" in the summary
        String s04 = section(r, 4);
        String gap1 = marker(1, "NDK-901", "NDK-902", SyntheticUnsureNotices.DECIDING_FACTS.get(0));
        assertTrue(s04.contains("Issue #1 Grounds of Defence"), s04);
        assertTrue(s04.contains(gap1), s04);
        assertTrue(s04.contains(marker(3, "NDK-921", "NDK-922", SyntheticUnsureNotices.DECIDING_FACTS.get(2))), s04);
        assertFalse(section(r, 6).contains("Legal Submissions for Issue #1<"), "nothing is written for an unsure issue");
        String s01 = section(r, 1);
        assertTrue(s01.contains("Reply awaited: a CA is to choose between NDK-901 and NDK-902"), s01);

        // the partner note: candidates with reasons, deciding facts, the counts line
        String s13 = section(r, 13);
        assertTrue(s13.contains("Issue #2: Match Status=unsure"), s13);
        assertTrue(s13.contains("Written by=nobody (awaiting a CA's choice of entry; no AI cost spent)"), s13);
        assertTrue(s13.contains("Candidates: NDK-911: fits if the deciding fact goes the NDK-911 way; NDK-912: fits if the deciding"
                + " fact goes the NDK-912 way. To decide: " + SyntheticUnsureNotices.DECIDING_FACTS.get(1) + "."), s13);
        assertTrue(s13.contains("Issue #1: UNSURE between NDK-901 (Title NDK-901) and NDK-902 (Title NDK-902)"), s13);
        assertTrue(s13.contains("Objections in the notice by code: 7. Issues identified: 7. Uncovered: 0."), s13);
        assertTrue(s13.contains("Matched: 0. Partial: 4. Unsure: 3. No entry: 0. Uncovered: 0."), s13);

        // the stored row
        IssueMatchRecord row = row(r, 1);
        assertEquals("unsure", row.status());
        assertTrue(row.cardIds().isEmpty());
        assertEquals(IssueMatchRecord.WRITER_PARTNER, row.writer());
        assertEquals(List.of("NDK-901", "NDK-902"), row.candidatesForStorage().stream().map(m -> m.get("card_id")).toList());
        assertEquals("fits if the deciding fact goes the NDK-901 way", row.candidatesForStorage().get(0).get("reason"));
        assertEquals(List.of(SyntheticUnsureNotices.DECIDING_FACTS.get(0)), row.decidingFacts());
        assertEquals("awaiting a CA's choice between NDK-901 and NDK-902: the notice does not state the fact that decides between them",
                row.statusReason());

        // ONE blocking finding per unsure issue, in plain English, naming the candidates by id and title and the deciding facts
        DraftCheckResult check = r.checkResults().stream().filter(c -> c.checkName().equals(UnsureIssues.CHECK_UNSURE_RESOLVED))
                .findFirst().orElseThrow();
        assertFalse(check.passed());
        List<DraftFinding> findings = DraftFindings.fromChecks(List.of(check));
        assertEquals(3, findings.size());
        DraftFinding f = findings.get(0);
        assertEquals(FindingSeverity.BLOCKING, f.severity());
        assertEquals("CHECK_UNSURE_RESOLVED#issue-1", f.key());
        assertEquals("Issue #1 needs a CA's choice: the system could not decide between NDK-901 (Title NDK-901) and NDK-902"
                + " (Title NDK-902), because the notice does not state the fact that decides between them, so no reply was drafted"
                + " for it. To decide: " + SyntheticUnsureNotices.DECIDING_FACTS.get(0) + ". Choose the entry (POST"
                + " /v1/drafts/{id}/issues/1/choose) and write the reply at the marked gap in Section 04.", f.message());
        // the unsure issue is answered by its heading, so the every-issue check does not report it a second time
        DraftCheckResult every = r.checkResults().stream().filter(c -> c.checkName().equals("CHECK_EVERY_ISSUE_ANSWERED"))
                .findFirst().orElseThrow();
        assertTrue(every.passed(), every.details().toString());
    }

    @Test
    void theFindingClosesOnAnEditThatWritesTheReply_notOnOneThatOnlyDeletesTheMarker() {
        DraftingPipelineResult r = pipeline.runPipeline(SyntheticUnsureNotices.godavariInput());
        UUID d = stored(r);
        assertTrue(store.openBlocking(TENANT, d).stream().filter(f -> UnsureIssues.CHECK_UNSURE_RESOLVED.equals(f.get("check"))).count() == 3);
        AppException e = assertThrows(AppException.class, () -> controller.exportDraft(d, "reply"));
        assertEquals(409, e.getHttpStatus());

        String gap1 = marker(1, "NDK-901", "NDK-902", SyntheticUnsureNotices.DECIDING_FACTS.get(0));
        List<Map<String, Object>> s = sections(r.draft().sections());
        for (Map<String, Object> m : s) {
            if (Integer.valueOf(4).equals(m.get("num"))) m.put("body_html", m.get("body_html").toString().replace(gap1, ""));
        }
        UUID emptied = UUID.randomUUID();
        store.putDraft(emptied, TENANT, NOTICE, s, null, List.of(), SyntheticUnsureNotices.godavari());
        store.carryForEdit(TENANT, NOTICE, d, emptied, 2, DraftFindingsService.toSections(s));
        assertTrue(open(emptied).contains("CHECK_UNSURE_RESOLVED#issue-1"), "only the marker was deleted: still open");

        for (Map<String, Object> m : s) {
            if (Integer.valueOf(4).equals(m.get("num"))) {
                m.put("body_html", m.get("body_html").toString().replace("<h3>Issue #1 Grounds of Defence</h3>",
                        "<h3>Issue #1 Grounds of Defence</h3><p>The supplier's registration was cancelled after the invoice dates, so"
                                + " the credit availed on those invoices was validly taken and is not liable to be reversed.</p>"));
            }
        }
        UUID fixed = UUID.randomUUID();
        store.putDraft(fixed, TENANT, NOTICE, s, null, List.of(), SyntheticUnsureNotices.godavari());
        store.carryForEdit(TENANT, NOTICE, emptied, fixed, 3, DraftFindingsService.toSections(s));
        Set<String> now = open(fixed);
        assertFalse(now.contains("CHECK_UNSURE_RESOLVED#issue-1"), now.toString());
        assertTrue(now.contains("CHECK_UNSURE_RESOLVED#issue-2") && now.contains("CHECK_UNSURE_RESOLVED#issue-3"), now.toString());
        assertTrue(store.findings(TENANT, fixed).stream().anyMatch(f -> "CHECK_UNSURE_RESOLVED#issue-1".equals(f.get("key"))
                && "closed".equals(f.get("status"))), "closed, not lost");
    }

    @Test
    void theFindingClosesByAdminOverride() throws Exception {
        UUID d = stored(pipeline.runPipeline(SyntheticUnsureNotices.godavariInput()));
        for (Map<String, Object> f : store.openBlocking(TENANT, d)) {
            controller.overrideFinding(d, UUID.fromString(f.get("finding_id").toString()),
                    new DraftController.OverrideRequest("Partner chose the entries and will write the replies offline."));
        }
        assertTrue(store.findings(TENANT, d).stream().filter(f -> UnsureIssues.CHECK_UNSURE_RESOLVED.equals(f.get("check")))
                .allMatch(f -> "overridden".equals(f.get("status"))));
        assertEquals(200, controller.exportDraft(d, "reply").getStatusCode().value());
    }

    private Set<String> open(UUID draft) {
        Set<String> out = new TreeSet<>();
        for (Map<String, Object> f : store.openBlocking(TENANT, draft)) out.add(String.valueOf(f.get("key")));
        return out;
    }

    @Test
    void aCandidateWhoseReadyDraftIsNotValid_staysListedAndMarked_whenTwoAreStillUsable() {
        List<MatchedIssue> issues = new ArrayList<>(SyntheticUnsureNotices.godavariIssues());
        issues.set(0, SyntheticUnsureNotices.unsure(1, List.of("NDK-901", "NDK-902", "NDK-903"), SyntheticUnsureNotices.DECIDING_FACTS.get(0),
                "Section 16(2)(c)", "236400", List.of("2")));
        card("NDK-903");
        answer(issues);
        readyDraft("NDK-902", LocalDate.of(2024, 4, 1));
        DraftingPipelineResult r = pipeline.runPipeline(SyntheticUnsureNotices.godavariInput());

        IssueMatchRecord row = row(r, 1);
        assertEquals("unsure", row.status());
        assertEquals(3, row.candidatesForStorage().size());
        Object why = row.candidatesForStorage().get(1).get("ready_draft_not_valid");
        assertNotNull(why, row.candidatesForStorage().toString());
        assertTrue(why.toString().startsWith("period"), why.toString());
        assertTrue(section(r, 13).contains("NDK-902: fits if the deciding fact goes the NDK-902 way [ready draft not valid: period"),
                section(r, 13));
        assertFalse(String.join("", r.draft().sections().stream().map(DraftSection::bodyHtml).toList()).contains("READY DRAFT OF NDK-902"));
    }

    @Test
    void oneUsableCandidateLeft_isPartialOnIt_writtenByThePartialWriter_withTheReductionFlagged() {
        readyDraft("NDK-902", LocalDate.of(2024, 4, 1));
        DraftingPipelineResult r = pipeline.runPipeline(SyntheticUnsureNotices.godavariInput());

        IssueMatchRecord row = row(r, 1);
        assertEquals("partial", row.status());
        assertEquals(List.of("NDK-901"), row.cardIds());
        assertTrue(row.candidatesForStorage().isEmpty());
        assertTrue(row.statusReason().startsWith("reduced from unsure: ready draft not valid for NDK-902 (period"), row.statusReason());
        assertTrue(row.statusReason().endsWith("; partial on NDK-901"), row.statusReason());
        assertEquals(IssueMatchRecord.WRITER_AI_PARTIAL, row.writer());
        assertTrue(writtenByPartialWriter().contains(1), "written by the partial writer as today");
        assertTrue(section(r, 13).contains("Issue #1: the system was unsure between NDK-901 and NDK-902; ready draft not valid for NDK-902"),
                section(r, 13));
        // a warning finding for the reduction
        List<DraftFinding> w = DraftFindings.fromChecks(IssueFlags.checkResults(List.of(issueOf(r, 1))));
        assertTrue(w.stream().anyMatch(f -> f.key().equals("REDUCED_FROM_UNSURE#1") && FindingSeverity.WARNING.equals(f.severity())), w.toString());
        // two unsure issues remain
        assertTrue(section(r, 13).contains("Matched: 0. Partial: 5. Unsure: 2. No entry: 0. Uncovered: 0."), section(r, 13));
    }

    @Test
    void noUsableCandidateLeft_isNone_andTakesTheNewIssuePath() {
        readyDraft("NDK-901", LocalDate.of(2024, 4, 1));
        readyDraft("NDK-902", LocalDate.of(2024, 4, 1));
        DraftingPipelineResult r = pipeline.runPipeline(SyntheticUnsureNotices.godavariInput());

        IssueMatchRecord row = row(r, 1);
        assertEquals("none", row.status());
        assertTrue(row.cardIds().isEmpty());
        assertEquals("NDK-901", row.proposedCardId(), "the first candidate is kept as the proposed entry");
        assertEquals(IssueMatchRecord.WRITER_AI_NEW_ISSUE, row.writer());
        verify(newIssueAgent).generateNewIssueDraft(argThat(i -> i.issueNo() == 1), any(), anyString(), anyString(), any(), anyBoolean(), any());
        assertTrue(section(r, 13).contains("Matched: 0. Partial: 4. Unsure: 2. No entry: 1. Uncovered: 0."), section(r, 13));
    }

    private MatchedIssue issueOf(DraftingPipelineResult r, int no) {
        IssueMatchRecord m = row(r, no);
        return new MatchedIssue(m.issueNo(), m.status(), m.kind(), m.cardIds(), m.alternateCardIds(), m.why(), m.notThisIf(), m.facts(),
                m.noticeParas(), m.flags(), m.factsToConfirm(), null);
    }

    @Test
    void theMatchingLogRecordsTheRankAndScoreOfEachCandidate() {
        List<IssueCard> shown = new ArrayList<>(cards.values());
        var sl = new com.noticedesk.api.service.matching.CardShortlister.Shortlist(shown, List.of(),
                com.noticedesk.api.service.matching.CardShortlister.LEVEL_STAGE, 40, 12, Set.of(), Set.of(), 0, "off", List.of());
        Map<String, Double> scores = new LinkedHashMap<>();
        scores.put("NDK-902", 0.9);
        scores.put("NDK-901", 0.5);
        var telemetry = new com.noticedesk.api.service.matching.MatchingTelemetry(null, null, scores, Map.of("prompt", "issue_matching_v4_0"));
        var mr = new IssueMatchingAgent.MatchingResult(SyntheticUnsureNotices.godavariNotice(), SyntheticUnsureNotices.godavariIssues(),
                Map.of(), List.of(), List.of(), "h", 1, 1, 0, 0, Map.of(), Map.of(), sl, telemetry);
        List<String> lines = new ArrayList<>();
        Map<String, Object> log = V7DraftingPipelineService.buildMatchingLog(mr, lines);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> issues = (List<Map<String, Object>>) log.get("issues");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cands = (List<Map<String, Object>>) issues.get(0).get("candidates");
        assertEquals("NDK-901", cands.get(0).get("card_id"));
        assertEquals(2, cands.get(0).get("rank"));
        assertEquals(0.5, cands.get(0).get("label_score"));
        assertEquals("NDK-902", cands.get(1).get("card_id"));
        assertEquals(1, cands.get(1).get("rank"));
        assertNull(issues.get(3).get("candidates"), "a partial issue has no candidates");
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) log.get("summary");
        assertEquals(3, summary.get("unsure_issues"));
    }
}
