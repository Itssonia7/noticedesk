package com.noticedesk.api.service.findings;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.DraftingAgent.DraftSection;
import com.noticedesk.api.agent.IssueMatchingAgent;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import com.noticedesk.api.agent.NewIssueDraftingAgent;
import com.noticedesk.api.agent.PartialDraftingAgent;
import com.noticedesk.api.agent.PartialDraftingAgent.PartialDraftingResult;
import com.noticedesk.api.agent.PartialDraftingAgent.PartialSectionAddition;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.controller.DraftController;
import com.noticedesk.api.exception.AppException;
import com.noticedesk.api.model.matching.DraftCheckResult;
import com.noticedesk.api.model.matching.StageTemplate;
import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.TenantContextHolder;
import com.noticedesk.api.service.AuditService;
import com.noticedesk.api.service.DocxExportService;
import com.noticedesk.api.service.DraftingPipelineResult;
import com.noticedesk.api.service.IssueMatchRecord;
import com.noticedesk.api.service.V7DraftingPipelineService;
import com.noticedesk.api.service.matching.DraftCheckService;
import com.noticedesk.api.service.matching.ReplyAssemblyService;
import com.noticedesk.api.service.matching.TemplateFillService;
import com.noticedesk.api.testsupport.SyntheticS73Notice;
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
 * Guardrail 1 (phase A3) end to end. The synthetic Section 73 audit notice (fictional names, GSTINs from the allowed list,
 * made-up figures) has seven numbered objections; the fake matcher returns the seven issues of the live run, which split
 * Objection 5 in two and never cite paragraph 8: Objection 7, the penalty objection, is dropped (the audit finding). The
 * run must store an 'uncovered' row for it, spend nothing on it, print the marked gap, raise one blocking finding, and
 * export must answer 409 until a CA edit adds a reply for it or an admin overrides.
 */
class DroppedObjectionPipelineTest {

    private static final UUID TENANT = UUID.fromString("00000000-0000-4000-8000-00000000000a");
    private static final String ADMIN = "00000000-0000-4000-8000-0000000000a1";
    private static final UUID NOTICE = UUID.fromString("00000000-0000-4000-8000-000000000d07");
    private static final String GAP = "[[MISSING: reply to Objection 7 (penalty, Rs 25,000) — not identified by the system; a CA must add it]]";

    private PartialDraftingAgent partialAgent;
    private NewIssueDraftingAgent newIssueAgent;
    private V7DraftingPipelineService pipeline;
    private InMemoryDraftFindingsService store;
    private DraftController controller;
    private final ObjectMapper om = new ObjectMapper();

    @BeforeEach
    void setUp() {
        IssueMatchingAgent matcher = mock(IssueMatchingAgent.class);
        when(matcher.matchNoticeWithOcrText(anyString(), anyString(), any(), any(), any()))
                .thenReturn(SyntheticS73Notice.matching(SyntheticS73Notice.issues(), SyntheticS73Notice.TAX_TOTAL));
        partialAgent = mock(PartialDraftingAgent.class);
        newIssueAgent = mock(NewIssueDraftingAgent.class);
        when(partialAgent.generatePartialDrafting(any(), any(), any(), anyString(), any(), anyBoolean(), any())).thenAnswer(inv -> {
            MatchedIssue i = inv.getArgument(0);
            return new PartialDraftingResult(List.of(new PartialSectionAddition(4, null, "<p>Reply to issue " + i.issueNo() + ".</p>"),
                    new PartialSectionAddition(6, null, "<p>Law on issue " + i.issueNo() + ".</p>")), List.of(), List.of(),
                    "Answered.", "test-model", "partial_drafting_v2");
        });
        ReplyAssemblyService assembly = new ReplyAssemblyService(null, null, om);
        assembly.registerInMemoryStageTemplate(new StageTemplate("scn_73", 1, LocalDate.of(2017, 7, 1), null, "active",
                Map.of("12", "<p>Prayer under {{notice.section}}.</p>", "15", "<p>Checklist.</p>"), null, null, null));
        pipeline = new V7DraftingPipelineService(matcher, null, om, new TemplateFillService(null, null, om), assembly,
                new DraftCheckService(null), partialAgent, newIssueAgent, null, null);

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
        store.putDraft(id, TENANT, NOTICE, s, r.checkContext(), List.of(), SyntheticS73Notice.text());
        store.storeForNewDraft(TENANT, NOTICE, id, r.checkResults(), DraftFindingsService.toSections(s), r.checkContext());
        return id;
    }

    private void exportRefusedFor(UUID d) {
        AppException e = assertThrows(AppException.class, () -> controller.exportDraft(d, "reply"));
        assertEquals(409, e.getHttpStatus());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> findings = (List<Map<String, Object>>) e.getDetails().get("findings");
        assertTrue(findings.stream().anyMatch(f -> DraftCheckService.CHECK_OBJECTIONS_COVERED.equals(f.get("check"))), findings.toString());
    }

    private void overrideAllOpenBlocking(UUID d) {
        for (Map<String, Object> f : store.openBlocking(TENANT, d)) {
            controller.overrideFinding(d, UUID.fromString(f.get("finding_id").toString()),
                    new DraftController.OverrideRequest("Partner reviewed the synthetic reply: acceptable."));
        }
    }

    @Test
    void aDroppedObjection_isStoredUncovered_costsNothing_isAMarkedGap_andBlocks() {
        DraftingPipelineResult r = pipeline.runPipeline(SyntheticS73Notice.input());

        // the uncovered row: its own issue number after the matcher's seven, status uncovered, kind demand, writer partner
        IssueMatchRecord row = r.issueMatches().stream().filter(m -> m.issueNo() == 8).findFirst().orElseThrow();
        assertEquals(V7DraftingPipelineService.STATUS_UNCOVERED, row.status());
        assertEquals("demand", row.kind());
        assertEquals(List.of("8"), row.noticeParas());
        assertEquals(IssueMatchRecord.WRITER_PARTNER, row.writer());
        assertEquals("25000", row.facts().get("amount_penalty"));
        assertEquals("Objection 7", row.facts().get("label"));
        assertTrue(row.cardIds().isEmpty());
        assertEquals(8, r.issueMatches().size(), "seven matcher issues and one uncovered objection");

        // nothing spent on it: the writers were asked for the seven matcher issues only
        Set<Integer> written = new TreeSet<>();
        for (var inv : mockingDetails(partialAgent).getInvocations()) written.add(((MatchedIssue) inv.getArguments()[0]).issueNo());
        assertEquals(Set.of(1, 2, 3, 4, 5, 6, 7), written);
        verifyNoInteractions(newIssueAgent);

        // the marked gap in the issue-wise section, and the partner note
        String s04 = section(r, 4);
        assertTrue(s04.contains("Issue #8 Grounds of Defence"), s04);
        assertTrue(s04.contains(GAP), s04);
        String s13 = section(r, 13);
        assertTrue(s13.contains("Objections in the notice by code: 7. Issues identified: 7. Uncovered: 1."), s13);
        assertTrue(s13.contains("Issue #8: UNCOVERED objection of the notice: Objection 7 (\"Quantum of penalty\"), paragraph 8,"
                + " penalty, Rs 25,000"), s13);

        // one blocking finding naming the objection, its paragraph and amount
        DraftCheckResult check = r.checkResults().stream()
                .filter(c -> c.checkName().equals(DraftCheckService.CHECK_OBJECTIONS_COVERED)).findFirst().orElseThrow();
        assertFalse(check.passed());
        List<DraftFinding> findings = DraftFindings.fromChecks(List.of(check));
        assertEquals(1, findings.size());
        DraftFinding f = findings.get(0);
        assertEquals(FindingSeverity.BLOCKING, f.severity());
        assertEquals("CHECK_OBJECTIONS_COVERED#objection-7", f.key());
        assertTrue(f.message().startsWith("Objection 7 of the notice \"Quantum of penalty\" (penalty, Rs 25,000, paragraph 8) is not"
                + " answered: the system did not identify it as an issue"), f.message());
        assertTrue(f.message().contains("penalty Rs 1,10,957 under Section 73(9)"), "the demand clause's penalty is named with it: " + f.message());

        // the demand-lines check does not report the same penalty lines a second time
        DraftCheckResult lines = r.checkResults().stream()
                .filter(c -> c.checkName().equals(DraftCheckService.CHECK_DEMAND_LINES_ANSWERED)).findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> unanswered = (List<Map<String, Object>>) lines.details().get("unanswered");
        assertTrue(unanswered.stream().noneMatch(l -> String.valueOf(l.get("key")).startsWith("penalty:")), unanswered.toString());

        // all seven objections but the seventh are covered: no grouped "issues without an objection" warning is needed for
        // issue 6 (consequential, paragraph 6 = Objection 5)
        assertTrue(r.checkResults().stream().noneMatch(c -> c.checkName().equals(DraftCheckService.CHECK_OBJECTIONS_COUNTED)));
    }

    @Test
    void exportAnswers409_untilACaEditAddsTheReply() throws Exception {
        DraftingPipelineResult r = pipeline.runPipeline(SyntheticS73Notice.input());
        UUID d = stored(r);
        exportRefusedFor(d);

        // an edit that only deletes the marker, writing nothing: still open
        List<Map<String, Object>> s = sections(r.draft().sections());
        for (Map<String, Object> m : s) {
            if (Integer.valueOf(4).equals(m.get("num"))) m.put("body_html", m.get("body_html").toString().replace(GAP, ""));
        }
        UUID emptied = UUID.randomUUID();
        store.putDraft(emptied, TENANT, NOTICE, s, null, List.of(), SyntheticS73Notice.text());
        store.carryForEdit(TENANT, NOTICE, d, emptied, 2, DraftFindingsService.toSections(s));
        assertTrue(store.openBlocking(TENANT, emptied).stream().anyMatch(f -> DraftCheckService.CHECK_OBJECTIONS_COVERED.equals(f.get("check"))));

        // a CA edit that writes the reply to Objection 7: the finding closes
        for (Map<String, Object> m : s) {
            if (Integer.valueOf(4).equals(m.get("num"))) {
                m.put("body_html", m.get("body_html") + "<p>As to Objection 7, no penalty under Section 73(9) or Section 125 is"
                        + " leviable where the tax itself is not payable.</p>");
            }
        }
        UUID fixed = UUID.randomUUID();
        store.putDraft(fixed, TENANT, NOTICE, s, null, List.of(), SyntheticS73Notice.text());
        store.carryForEdit(TENANT, NOTICE, emptied, fixed, 3, DraftFindingsService.toSections(s));
        assertTrue(store.openBlocking(TENANT, fixed).stream().noneMatch(f -> DraftCheckService.CHECK_OBJECTIONS_COVERED.equals(f.get("check"))),
                store.findings(TENANT, fixed).toString());
        assertTrue(store.findings(TENANT, fixed).stream().anyMatch(f -> DraftCheckService.CHECK_OBJECTIONS_COVERED.equals(f.get("check"))
                && "closed".equals(f.get("status"))), "closed, not lost");

        // the other blocking findings of this synthetic draft are unrelated to the objection: once a partner has dealt with
        // them, export is allowed
        overrideAllOpenBlocking(fixed);
        assertEquals(200, controller.exportDraft(fixed, "reply").getStatusCode().value());
        exportRefusedFor(d);   // the first version keeps its finding
    }

    @Test
    void exportAnswers409_untilAnAdminOverrides() throws Exception {
        UUID d = stored(pipeline.runPipeline(SyntheticS73Notice.input()));
        exportRefusedFor(d);
        overrideAllOpenBlocking(d);
        Map<String, Object> f = store.findings(TENANT, d).stream()
                .filter(x -> DraftCheckService.CHECK_OBJECTIONS_COVERED.equals(x.get("check"))).findFirst().orElseThrow();
        assertEquals("overridden", f.get("status"));
        assertEquals(200, controller.exportDraft(d, "reply").getStatusCode().value());
    }

    @Test
    void whenTheMatcherCoversEveryObjection_thereIsNoGap() {
        List<MatchedIssue> all = new ArrayList<>(SyntheticS73Notice.issues());
        all.add(SyntheticS73Notice.issue(8, "consequential", "Section 73(9) and Section 125", "25000", List.of("8"), null));
        IssueMatchingAgent matcher = mock(IssueMatchingAgent.class);
        when(matcher.matchNoticeWithOcrText(anyString(), anyString(), any(), any(), any()))
                .thenReturn(SyntheticS73Notice.matching(all, SyntheticS73Notice.TAX_TOTAL));
        ReplyAssemblyService assembly = new ReplyAssemblyService(null, null, om);
        V7DraftingPipelineService p = new V7DraftingPipelineService(matcher, null, om, new TemplateFillService(null, null, om), assembly,
                new DraftCheckService(null), partialAgent, newIssueAgent, null, null);
        DraftingPipelineResult r = p.runPipeline(SyntheticS73Notice.input());
        assertTrue(r.issueMatches().stream().noneMatch(m -> V7DraftingPipelineService.STATUS_UNCOVERED.equals(m.status())));
        assertTrue(r.checkResults().stream().noneMatch(c -> c.checkName().equals(DraftCheckService.CHECK_OBJECTIONS_COVERED)));
        assertTrue(section(r, 13).contains("Objections in the notice by code: 7. Issues identified: 8. Uncovered: 0."));
    }

    @Test
    void aNoticeWithNoCountableObjections_isOneWarning_neverABlockOrASilentPass() {
        IssueMatchingAgent matcher = mock(IssueMatchingAgent.class);
        when(matcher.matchNoticeWithOcrText(anyString(), anyString(), any(), any(), any()))
                .thenReturn(SyntheticS73Notice.matching(List.of(SyntheticS73Notice.issues().get(0)), 444520d));
        V7DraftingPipelineService p = new V7DraftingPipelineService(matcher, null, om, new TemplateFillService(null, null, om),
                new ReplyAssemblyService(null, null, om), new DraftCheckService(null), partialAgent, newIssueAgent, null, null);
        var in = SyntheticS73Notice.input();
        var unnumbered = new com.noticedesk.api.agent.DraftingAgent.DraftingInput(in.matterId(), in.tone(), in.partnerInstructions(),
                in.clientLegalName(), in.clientPan(), in.clientEntityType(), in.registrationType(), in.registrationIdentifier(),
                in.registrationStateName(), in.law(), in.financialYear(), in.assessmentYear(), in.notice(), in.rawExtractedJson(),
                "SHOW CAUSE NOTICE UNDER SECTION 73\nThe records show excess ITC of Rs. 4,44,520/- availed in FY 2021-22.",
                in.priorMatters(), in.siblingNotices(), in.documents(), in.crossRegistrationContext(), in.supportingDocuments(),
                in.pendingRequirements(), in.ragContext(), in.confidenceAssessment());
        DraftingPipelineResult r = p.runPipeline(unnumbered);
        List<DraftFinding> f = DraftFindings.fromChecks(r.checkResults().stream()
                .filter(c -> c.checkName().equals(DraftCheckService.CHECK_OBJECTIONS_COUNTED)).toList());
        assertEquals(1, f.size());
        assertEquals(FindingSeverity.WARNING, f.get(0).severity());
        assertTrue(f.get(0).message().startsWith("The notice's objections could not be counted by code for this layout; the issue"
                + " list is the system's reading only"));
        assertTrue(r.checkResults().stream().noneMatch(c -> c.checkName().equals(DraftCheckService.CHECK_OBJECTIONS_COVERED)));
    }

    @Test
    void aMatcherIssueMappingToNoObjection_isOneGroupedWarning() {
        List<MatchedIssue> all = new ArrayList<>(SyntheticS73Notice.issues());
        all.add(SyntheticS73Notice.issue(8, "consequential", "Section 73(9)", "25000", List.of("8"), null));
        all.add(SyntheticS73Notice.issue(9, "demand", "Section 16(4)", "9999", List.of("12"), null));
        IssueMatchingAgent matcher = mock(IssueMatchingAgent.class);
        when(matcher.matchNoticeWithOcrText(anyString(), anyString(), any(), any(), any()))
                .thenReturn(SyntheticS73Notice.matching(all, SyntheticS73Notice.TAX_TOTAL));
        V7DraftingPipelineService p = new V7DraftingPipelineService(matcher, null, om, new TemplateFillService(null, null, om),
                new ReplyAssemblyService(null, null, om), new DraftCheckService(null), partialAgent, newIssueAgent, null, null);
        DraftingPipelineResult r = p.runPipeline(SyntheticS73Notice.input());
        List<DraftCheckResult> w = r.checkResults().stream()
                .filter(c -> c.checkName().equals(DraftCheckService.CHECK_ISSUES_WITHOUT_OBJECTION)).toList();
        assertEquals(1, w.size());
        List<DraftFinding> f = DraftFindings.fromChecks(w);
        assertEquals(FindingSeverity.WARNING, f.get(0).severity());
        assertTrue(f.get(0).message().startsWith("1 issue(s) the system identified map to no objection the code found in the notice:"
                + " issue #9 (notice paragraphs 12, amount 9999)"), f.get(0).message());
    }
}
