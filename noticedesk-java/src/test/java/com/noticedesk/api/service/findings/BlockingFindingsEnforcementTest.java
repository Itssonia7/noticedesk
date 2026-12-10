package com.noticedesk.api.service.findings;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.agent.CitationVerificationAgent.VerifiedCitation;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedIssue;
import com.noticedesk.api.agent.IssueMatchingAgent.MatchedNoticeInfo;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.controller.DraftController;
import com.noticedesk.api.exception.AppException;
import com.noticedesk.api.exception.AppValidationException;
import com.noticedesk.api.exception.ForbiddenException;
import com.noticedesk.api.exception.NotFoundException;
import com.noticedesk.api.model.matching.DraftCheckResult;
import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.TenantContextHolder;
import com.noticedesk.api.service.AuditService;
import com.noticedesk.api.service.DocxExportService;
import com.noticedesk.api.service.V7DraftingPipelineService;
import com.noticedesk.api.workflow.WorkflowDispatcher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Base step 7: a draft with a serious problem cannot leave the system as if it were fine.
 *
 * <p>For every blocking finding type a synthetic draft triggers it, GET /v1/drafts/{id}/export answers 409 with the
 * finding (approval too), and then either an edit of the text (the deterministic re-check closes the finding) or a
 * firm admin's override with a reason unblocks it: export answers 200. A member's override is refused; the routes
 * answer 404 for another firm's draft. The draft store is in memory ({@link InMemoryDraftFindingsService}); the
 * re-check, merge, override rules and the controller are the real code. Synthetic data only.
 */
class BlockingFindingsEnforcementTest {

    private static final UUID TENANT_A = UUID.fromString("00000000-0000-4000-8000-00000000000a");
    private static final UUID TENANT_B = UUID.fromString("00000000-0000-4000-8000-00000000000b");
    private static final String ADMIN = "00000000-0000-4000-8000-0000000000a1";
    private static final String MEMBER = "00000000-0000-4000-8000-0000000000a2";
    private static final String ADMIN_B = "00000000-0000-4000-8000-0000000000b1";
    private static final UUID NOTICE = UUID.fromString("00000000-0000-4000-8000-000000000d01");
    private static final UUID MATTER = UUID.fromString("00000000-0000-4000-8000-000000000f01");

    private final ObjectMapper om = new ObjectMapper();
    private InMemoryDraftFindingsService store;
    private DraftController controller;
    private DocxExportService docx;
    private int version = 1;

    @BeforeEach
    void setUp() throws Exception {
        store = new InMemoryDraftFindingsService();
        store.users.put(ADMIN, "Synthetic Partner");
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.queryForObject(contains("set_config"), anyMap(), eq(String.class))).thenReturn("ok");
        when(jdbc.queryForList(anyString(), anyMap())).thenAnswer(inv -> draftQuery(inv.getArgument(0), inv.getArgument(1)));
        when(jdbc.update(anyString(), anyMap())).thenReturn(1);
        docx = mock(DocxExportService.class);
        when(docx.renderReplyDocx(any(), anyBoolean())).thenReturn(new byte[]{1, 2, 3});
        controller = new DraftController(jdbc, mock(AuditService.class), new AppProperties(), mock(WorkflowDispatcher.class),
                docx, store);
        as(ADMIN, TENANT_A, "partner");
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    private static void as(String user, UUID tenant, String role) {
        TenantContextHolder.set(new AuthClaims(user, tenant.toString(), null, role));
    }

    /** The draft lookups of the draft routes, answered from the in-memory store and filtered by the caller's firm. */
    private List<Map<String, Object>> draftQuery(String sql, Map<String, Object> p) {
        Object did = p.get("did");
        InMemoryDraftFindingsService.Draft d = did instanceof UUID id ? store.drafts.get(id) : null;
        boolean mine = d != null && p.get("tid") != null && d.tenantId.toString().equals(p.get("tid").toString());
        if (sql.contains("FROM matters m")) {
            Map<String, Object> ctx = new HashMap<>();
            ctx.put("client_legal_name", "Example Synthetic Traders Pvt Ltd");
            ctx.put("financial_year", "2021-22");
            return List.of(ctx);
        }
        if (!sql.contains("FROM drafts") || !mine) return List.of();
        Map<String, Object> row = new HashMap<>();
        row.put("draft_id", did);
        row.put("matter_id", MATTER);
        row.put("version", 1);
        row.put("status", "draft");
        row.put("sections_json", "[{\"num\":1,\"title\":\"01 Executive Summary\",\"body_html\":\"<p>x</p>\"}]");
        row.put("internal_partner_note", "");
        return List.of(row);
    }

    // ------------------------------------------------------------------ synthetic drafts

    /** The 15 sections of a clean synthetic reply to {@link DraftFindingsTest#CLAUSE_NOTICE} (Section 73). */
    private static Map<Integer, String> cleanText() {
        Map<Integer, String> t = new LinkedHashMap<>();
        for (int i = 1; i <= 15; i++) t.put(i, "<p>Synthetic text " + i + ".</p>");
        t.put(1, "<p>Reply to the show cause notice under Section 73 of the CGST Act, 2017. Total Demand Amount: Rs 1,62,000</p>");
        t.put(4, "<p>Issue #1: the ITC of Rs 1,20,000 is admissible.</p>"
                + "<p>No interest under Section 50 is payable and no penalty is leviable.</p>");
        t.put(6, "<p>The conditions of Section 16 are met.</p>");
        t.put(12, "<p>It is prayed that the proceedings under Section 73 be dropped.</p>");
        return t;
    }

    private static List<Map<String, Object>> sections(Map<Integer, String> text) {
        List<Map<String, Object>> out = new ArrayList<>();
        text.forEach((n, body) -> {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("num", n);
            s.put("title", String.format("%02d Section", n));
            s.put("body_html", body);
            out.add(s);
        });
        return out;
    }

    private Map<String, Object> ctx(List<MatchedIssue> issues, List<?> templateCitations) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put(V7DraftingPipelineService.CTX_NOTICE_SECTION, "Section 73");
        c.put(V7DraftingPipelineService.CTX_STAGE, "scn_73");
        c.put(V7DraftingPipelineService.CTX_NOTICE, om.convertValue(
                new MatchedNoticeInfo("REF-SYN-1", null, "20-11-2026", "30 days", "2021-22", "2021-22", 120000.0, null), Map.class));
        c.put(V7DraftingPipelineService.CTX_ISSUES, om.convertValue(issues, List.class));
        c.put(V7DraftingPipelineService.CTX_PARA_MAP, Map.of("demand", List.of(8)));
        c.put(V7DraftingPipelineService.CTX_TEMPLATE_CITATIONS, templateCitations);
        return c;
    }

    private static MatchedIssue issue(int no, Double amount) {
        Map<String, Object> facts = new HashMap<>();
        if (amount != null) facts.put("amount", amount);
        facts.put("legal_section", "Section 73(1)");
        facts.put("period", "FY 2021-22");
        return new MatchedIssue(no, "full", List.of("CARD-SYN-1"), "synthetic", List.of(), facts, List.of("8"), List.of());
    }

    private static VerifiedCitation citation(String name, String status, String details) {
        return new VerifiedCitation(name, null, null, status, null, null, 0.0, "flagged", details, null, null, null);
    }

    /** A draft whose findings are computed by the deterministic checks (as for an edited or earlier draft). */
    private UUID draft(Map<Integer, String> text, Map<String, Object> ctx, List<VerifiedCitation> citations) {
        UUID id = UUID.randomUUID();
        store.putDraft(id, TENANT_A, NOTICE, sections(text), ctx, citations, DraftFindingsTest.CLAUSE_NOTICE);
        store.ensureChecked(TENANT_A, id);
        return id;
    }

    /** A freshly generated draft with the pipeline's own check results (flags that no text re-check can see). */
    private UUID generated(Map<Integer, String> text, Map<String, Object> ctx, List<DraftCheckResult> pipelineChecks) {
        UUID id = UUID.randomUUID();
        store.putDraft(id, TENANT_A, NOTICE, sections(text), ctx, List.of(), DraftFindingsTest.CLAUSE_NOTICE);
        store.storeForNewDraft(TENANT_A, NOTICE, id, pipelineChecks, DraftFindingsService.toSections(sections(text)), ctx);
        return id;
    }

    /** The edit route's re-check: a new version with the edited text, findings carried and re-checked. */
    private UUID edit(UUID old, Map<Integer, String> newText, List<VerifiedCitation> citations) {
        UUID id = UUID.randomUUID();
        store.putDraft(id, TENANT_A, NOTICE, sections(newText), null, citations, DraftFindingsTest.CLAUSE_NOTICE);
        store.carryForEdit(TENANT_A, NOTICE, old, id, ++version, DraftFindingsService.toSections(sections(newText)));
        return id;
    }

    // ------------------------------------------------------------------ assertions

    private AppException exportRefused(UUID draftId, String check) {
        AppException e = assertThrows(AppException.class, () -> controller.exportDraft(draftId, "reply"));
        assertEquals(409, e.getHttpStatus());
        assertEquals("draft_blocked", e.getCode());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> findings = (List<Map<String, Object>>) e.getDetails().get("findings");
        assertTrue(findings.stream().anyMatch(f -> check.equals(f.get("check")) && "blocking".equals(f.get("severity"))),
                findings.toString());
        AppException approve = assertThrows(AppException.class, () -> controller.approveDraft(draftId));
        assertEquals(409, approve.getHttpStatus());
        AppException fin = assertThrows(AppException.class, () -> controller.setStatus(draftId, new DraftController.StatusRequest("final")));
        assertEquals(409, fin.getHttpStatus());
        return e;
    }

    private void exportAllowed(UUID draftId) throws Exception {
        assertEquals(200, controller.exportDraft(draftId, "reply").getStatusCode().value());
        assertEquals("final", controller.approveDraft(draftId).get("status"));
    }

    private void blocksThenFixedByEdit(String check, Map<Integer, String> bad, UnaryOperator<Map<Integer, String>> fix,
                                       Map<String, Object> ctx, List<VerifiedCitation> citations) throws Exception {
        UUID d = draft(bad, ctx, citations);
        exportRefused(d, check);
        UUID fixed = edit(d, fix.apply(new LinkedHashMap<>(bad)), citations);
        assertTrue(store.openBlocking(TENANT_A, fixed).isEmpty(), store.findings(TENANT_A, fixed).toString());
        assertTrue(store.findings(TENANT_A, fixed).stream()
                .anyMatch(f -> check.equals(f.get("check")) && "closed".equals(f.get("status"))), "the finding is closed, not lost");
        exportAllowed(fixed);
        // the earlier version keeps its finding: it still cannot be exported
        exportRefused(d, check);
    }

    private UUID openFindingId(UUID draftId, String check) {
        return UUID.fromString(String.valueOf(store.findings(TENANT_A, draftId).stream()
                .filter(f -> check.equals(f.get("check")) && "open".equals(f.get("status"))).findFirst().orElseThrow()
                .get("finding_id")));
    }

    private void blocksThenAdminOverride(UUID d, String check) throws Exception {
        exportRefused(d, check);
        for (Map<String, Object> f : store.openBlocking(TENANT_A, d)) {
            controller.overrideFinding(d, UUID.fromString(f.get("finding_id").toString()),
                    new DraftController.OverrideRequest("Partner reviewed: acceptable for this synthetic reply."));
        }
        Map<String, Object> overridden = store.findings(TENANT_A, d).stream().filter(f -> check.equals(f.get("check"))).findFirst().orElseThrow();
        assertEquals("overridden", overridden.get("status"));
        @SuppressWarnings("unchecked")
        Map<String, Object> o = (Map<String, Object>) overridden.get("override");
        assertEquals("Synthetic Partner", o.get("by_name"));
        assertNotNull(o.get("at"));
        assertEquals("Partner reviewed: acceptable for this synthetic reply.", o.get("reason"));
        exportAllowed(d);
    }

    // ------------------------------------------------------------------ the blocking types

    @Test
    void aCleanDraftHasNoBlockingFindingAndExports() throws Exception {
        UUID d = draft(cleanText(), ctx(List.of(issue(1, 120000.0)), List.of()), List.of());
        assertTrue(store.openBlocking(TENANT_A, d).isEmpty(), store.findings(TENANT_A, d).toString());
        exportAllowed(d);
    }

    @Test
    void anIssueTheReplyDoesNotAnswerBlocks() throws Exception {
        blocksThenFixedByEdit("CHECK_EVERY_ISSUE_ANSWERED", cleanText(), t -> {
            t.put(4, t.get(4) + "<p>Issue #2: the second ground is answered.</p>");
            return t;
        }, ctx(List.of(issue(1, 120000.0), issue(2, null)), List.of()), List.of());
    }

    @Test
    void aDemandLineOfTheNoticeTheReplyDoesNotAnswerBlocksWhateverTheIssueList() throws Exception {
        Map<Integer, String> bad = cleanText();
        bad.put(4, "<p>Issue #1: the ITC of Rs 1,20,000 is admissible.</p>");   // interest and penalty never answered
        blocksThenFixedByEdit("CHECK_DEMAND_LINES_ANSWERED", bad, t -> {
            t.put(4, t.get(4) + "<p>Interest under Section 50 and the penalty do not arise.</p>");
            return t;
        }, ctx(List.of(issue(1, 120000.0)), List.of()), List.of());
    }

    @Test
    void aTotalDemandNotMatchingTheNoticeBlocks() throws Exception {
        Map<Integer, String> bad = cleanText();
        bad.put(1, "<p>Reply under Section 73. Total Demand Amount: Rs 12,00,000</p>");
        blocksThenFixedByEdit("CHECK_FIGURE_CONSISTENCY", bad, t -> {
            t.put(1, "<p>Reply under Section 73. Total Demand Amount: Rs 1,62,000</p>");
            return t;
        }, ctx(List.of(issue(1, 120000.0)), List.of()), List.of());
    }

    @Test
    void aCitationNeverVerifiedBlocksUntilRemovedOrOverridden() throws Exception {
        Map<Integer, String> bad = cleanText();
        bad.put(6, "<p>The conditions of Section 16 are met; see Synthetic Traders v Union of India.</p>");
        List<VerifiedCitation> cites = List.of(citation("Synthetic Traders v Union of India", "NOT_CHECKED", "IK call cap reached (15)"));
        blocksThenFixedByEdit("CHECK_AI_CITATIONS_VERIFIED", bad, t -> {
            t.put(6, "<p>The conditions of Section 16 are met.</p>");
            return t;
        }, ctx(List.of(issue(1, 120000.0)), List.of()), cites);
        // the same finding can instead be accepted by an admin
        UUID d = draft(bad, ctx(List.of(issue(1, 120000.0)), List.of()), cites);
        blocksThenAdminOverride(d, "CHECK_AI_CITATIONS_VERIFIED");
    }

    @Test
    void aTemplateCitationLeftUncheckedByTheCallCapBlocks() throws Exception {
        Map<Integer, String> bad = cleanText();
        bad.put(6, "<p>The conditions of Section 16 are met (Example Industries v State of Gujarat).</p>");
        List<VerifiedCitation> cites = List.of(citation("Example Industries v State of Gujarat", "NOT_CHECKED", "IK call cap reached (1)"));
        Map<String, Object> ctx = ctx(List.of(issue(1, 120000.0)), List.of("Example Industries v State of Gujarat"));
        UUID d = draft(bad, ctx, cites);
        AppException e = exportRefused(d, "CHECK_TEMPLATE_CITATIONS_VERIFIED");
        assertTrue(e.getDetails().toString().contains("so it is unverified"), e.getDetails().toString());
        blocksThenAdminOverride(d, "CHECK_TEMPLATE_CITATIONS_VERIFIED");
    }

    /** A template citation entry of the check context as the pipeline stores it since phase A2. */
    private static Map<String, Object> libraryEntry(String text, String refClass, String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("text", text);
        m.put("class", refClass);
        m.put("status", status);
        m.put("card_id", "CARD-SYN-1");
        m.put("template_id", "TPL-SYN-1");
        m.put("template_version", 1);
        m.put("reason", "No judgment with this case name among the 0 hit(s)");
        return m;
    }

    @Test
    void aLibraryCaseStoredAsNotFoundBlocksUntilItIsRemovedFromTheText() throws Exception {
        Map<Integer, String> bad = cleanText();
        bad.put(6, "<p>The conditions of Section 16 are met (Example Industries v State of Gujarat).</p>");
        List<VerifiedCitation> cites = List.of(citation("Example Industries v State of Gujarat", "NOT_FOUND", "library: not_found"));
        Map<String, Object> ctx = ctx(List.of(issue(1, 120000.0)),
                List.of(libraryEntry("Example Industries v State of Gujarat", "case_law", "not_found")));
        blocksThenFixedByEdit("CHECK_TEMPLATE_CITATIONS_VERIFIED", bad, t -> {
            t.put(6, "<p>The conditions of Section 16 are met.</p>");
            return t;
        }, ctx, cites);
        UUID d = draft(bad, ctx, cites);
        AppException e = exportRefused(d, "CHECK_TEMPLATE_CITATIONS_VERIFIED");
        assertTrue(e.getDetails().toString().contains("fix it in the library entry or have a partner verify it"), e.getDetails().toString());
    }

    @Test
    void aLibraryCaseNotYetVerified_aStatute_andAnOldDraftsStatuteNeverBlock() throws Exception {
        Map<Integer, String> text = cleanText();
        text.put(6, "<p>Section 75(4) requires a hearing (Example Industries v State of Gujarat).</p>");
        List<VerifiedCitation> cites = List.of(citation("Example Industries v State of Gujarat", "NOT_CHECKED", "library: unchecked"));
        UUID d = draft(text, ctx(List.of(issue(1, 120000.0)), List.of(
                libraryEntry("Example Industries v State of Gujarat", "case_law", "unchecked"),
                libraryEntry("Section 75(4)", "statute", "not_searchable"))), cites);
        exportAllowed(d);

        // a draft made before phase A2 listed a statute as a template citation, NOT_FOUND after a case-law search:
        // the re-check no longer turns it into a blocking finding
        UUID old = draft(text, ctx(List.of(issue(1, 120000.0)), List.of("Section 75(4)")),
                List.of(citation("Section 75(4)", "NOT_FOUND", "No judgment with this case name among the 0 hit(s)")));
        exportAllowed(old);
    }

    @Test
    void anUnfilledPlaceholderBlocks() throws Exception {
        Map<Integer, String> bad = cleanText();
        bad.put(4, bad.get(4) + "<p>The supplier is {{issue.supplier_name}}.</p>");
        blocksThenFixedByEdit("CHECK_NO_UNRESOLVED_PLACEHOLDERS", bad, t -> {
            t.put(4, cleanText().get(4));
            return t;
        }, ctx(List.of(issue(1, 120000.0)), List.of()), List.of());
    }

    @Test
    void aMissingInformationMarkerBlocks() throws Exception {
        Map<Integer, String> bad = cleanText();
        bad.put(3, "<p>The goods were received on [[MISSING: date_of_receipt]].</p>");
        blocksThenFixedByEdit("CHECK_MARKERS_LIST", bad, t -> {
            t.put(3, "<p>The goods were received on 01-04-2021.</p>");
            return t;
        }, ctx(List.of(issue(1, 120000.0)), List.of()), List.of());
    }

    @Test
    void anAnonymisationTokenLeftInTheTextBlocks() throws Exception {
        Map<Integer, String> bad = cleanText();
        bad.put(3, "<p>NOTICEE COMPANY Private Limited, GSTIN 27AAAAA0000A1Z5, is a registered person.</p>");
        blocksThenFixedByEdit("CHECK_NO_ANONYMISATION_TOKENS", bad, t -> {
            t.put(3, "<p>Example Synthetic Traders Private Limited, GSTIN 27ABCDE1234F1Z5, is a registered person.</p>");
            return t;
        }, ctx(List.of(issue(1, 120000.0)), List.of()), List.of());
    }

    @Test
    void aSection74ReplyToASection73NoticeBlocks() throws Exception {
        Map<Integer, String> bad = cleanText();
        bad.put(12, "<p>It is prayed that the proceedings under Section 74 be dropped.</p>");
        blocksThenFixedByEdit("CHECK_PROCEEDING_CONSISTENT", bad, t -> {
            t.put(12, cleanText().get(12));
            return t;
        }, ctx(List.of(issue(1, 120000.0)), List.of()), List.of());
    }

    @Test
    void aStageMismatchOfAnIssueBlocksUntilAnAdminOverrides() throws Exception {
        UUID d = generated(cleanText(), ctx(List.of(issue(1, 120000.0)), List.of()), List.of(
                new DraftCheckResult("STAGE_MISMATCH#1", "warn", false, Map.of("issue_no", 1, "flag", "stage_mismatch: scn_73 vs appeal"))));
        blocksThenAdminOverride(d, "STAGE_MISMATCH");
    }

    @Test
    void aTemplateVersionNotCoveringThePeriodBlocksAndAnEditDoesNotClearIt() throws Exception {
        UUID d = generated(cleanText(), ctx(List.of(issue(1, 120000.0)), List.of()), List.of(
                new DraftCheckResult("FLAG_TEMPLATE_WINDOW_MISMATCH", "warn", false, Map.of("flag", "warn:template_window_mismatch",
                        "card_id", "CARD-SYN-1", "period", "FY 2017-18", "template_version", 2,
                        "template_effective_from", "2021-01-01", "template_effective_to", ""))));
        exportRefused(d, "FLAG_TEMPLATE_WINDOW_MISMATCH");
        // judgment, not text: an edit carries it over open
        UUID edited = edit(d, cleanText(), List.of());
        exportRefused(edited, "FLAG_TEMPLATE_WINDOW_MISMATCH");
        blocksThenAdminOverride(edited, "FLAG_TEMPLATE_WINDOW_MISMATCH");
        // and the override is carried to the next edit with its who / when / why
        UUID again = edit(edited, cleanText(), List.of());
        Map<String, Object> f = store.findings(TENANT_A, again).stream()
                .filter(x -> "FLAG_TEMPLATE_WINDOW_MISMATCH".equals(x.get("check"))).findFirst().orElseThrow();
        assertEquals("overridden", f.get("status"));
        assertNotNull(f.get("override"));
        exportAllowed(again);
    }

    @Test
    void anOverrideStaysWhileTheProblemRemainsAfterAnEdit() throws Exception {
        Map<Integer, String> bad = cleanText();
        bad.put(4, bad.get(4) + "<p>The supplier is {{issue.supplier_name}}.</p>");
        UUID d = draft(bad, ctx(List.of(issue(1, 120000.0)), List.of()), List.of());
        blocksThenAdminOverride(d, "CHECK_NO_UNRESOLVED_PLACEHOLDERS");
        Map<Integer, String> other = new LinkedHashMap<>(bad);
        other.put(2, "<p>Edited notice understanding.</p>");
        UUID edited = edit(d, other, List.of());
        assertEquals("overridden", store.findings(TENANT_A, edited).stream()
                .filter(x -> "CHECK_NO_UNRESOLVED_PLACEHOLDERS".equals(x.get("check"))).findFirst().orElseThrow().get("status"));
        exportAllowed(edited);
        // a NEW problem introduced by an edit is a new open finding
        Map<Integer, String> worse = new LinkedHashMap<>(other);
        worse.put(3, "<p>Received on [[MISSING: date_of_receipt]].</p>");
        exportRefused(edit(edited, worse, List.of()), "CHECK_MARKERS_LIST");
    }

    // ------------------------------------------------------------------ who may override

    @Test
    void aMemberCannotOverrideAndTheDraftStaysBlocked() {
        Map<Integer, String> bad = cleanText();
        bad.put(3, "<p>Received on [[MISSING: date_of_receipt]].</p>");
        UUID d = draft(bad, ctx(List.of(issue(1, 120000.0)), List.of()), List.of());
        UUID fid = openFindingId(d, "CHECK_MARKERS_LIST");
        assertEquals(true, controller.getFindings(d).get("can_override"));
        as(MEMBER, TENANT_A, "staff");
        assertEquals(false, controller.getFindings(d).get("can_override"));
        assertThrows(ForbiddenException.class, () -> controller.overrideFinding(d, fid,
                new DraftController.OverrideRequest("Member trying to accept the finding.")));
        assertEquals("open", store.findings(TENANT_A, d).get(0).get("status"));
        exportRefused(d, "CHECK_MARKERS_LIST");
    }

    @Test
    void anOverrideNeedsAWrittenReasonAndOnlyOpenFindingsCanBeOverridden() {
        Map<Integer, String> bad = cleanText();
        bad.put(3, "<p>Received on [[MISSING: date_of_receipt]].</p>");
        UUID d = draft(bad, ctx(List.of(issue(1, 120000.0)), List.of()), List.of());
        UUID fid = openFindingId(d, "CHECK_MARKERS_LIST");
        assertThrows(AppValidationException.class, () -> controller.overrideFinding(d, fid, new DraftController.OverrideRequest("  ok ")));
        assertThrows(AppValidationException.class, () -> controller.overrideFinding(d, fid, null));
        controller.overrideFinding(d, fid, new DraftController.OverrideRequest("Date to be confirmed at the hearing."));
        AppException twice = assertThrows(AppException.class, () -> controller.overrideFinding(d, fid,
                new DraftController.OverrideRequest("Date to be confirmed at the hearing.")));
        assertEquals(409, twice.getHttpStatus());
        assertThrows(IllegalArgumentException.class, () -> store.override(TENANT_A, d, fid, ADMIN, "short"));
    }

    // ------------------------------------------------------------------ tenant isolation

    @Test
    void anotherFirmCannotSeeOverrideOrExportTheDraft() {
        Map<Integer, String> bad = cleanText();
        bad.put(3, "<p>Received on [[MISSING: date_of_receipt]].</p>");
        UUID d = draft(bad, ctx(List.of(issue(1, 120000.0)), List.of()), List.of());
        UUID fid = openFindingId(d, "CHECK_MARKERS_LIST");
        as(ADMIN_B, TENANT_B, "managing_partner");
        assertThrows(NotFoundException.class, () -> controller.getFindings(d));
        assertThrows(NotFoundException.class, () -> controller.overrideFinding(d, fid,
                new DraftController.OverrideRequest("Another firm trying to override.")));
        assertThrows(NotFoundException.class, () -> controller.exportDraft(d, "reply"));
        assertThrows(NotFoundException.class, () -> controller.approveDraft(d));
        // the service itself sees nothing of firm A's draft from firm B
        assertTrue(store.findings(TENANT_B, d).isEmpty());
        assertEquals(DraftFindingsService.OverrideResult.NOT_FOUND,
                store.override(TENANT_B, d, fid, ADMIN_B, "Another firm trying to override."));
        as(ADMIN, TENANT_A, "partner");
        assertEquals("open", store.findings(TENANT_A, d).get(0).get("status"));
    }
}
