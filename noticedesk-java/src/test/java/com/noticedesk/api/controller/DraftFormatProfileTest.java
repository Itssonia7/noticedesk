package com.noticedesk.api.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.exception.AppException;
import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.TenantContextHolder;
import com.noticedesk.api.service.AuditService;
import com.noticedesk.api.service.DocxExportService;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.service.llm.LlmProvider;
import com.noticedesk.api.service.llm.LlmResponse;
import com.noticedesk.api.workflow.WorkflowDispatcher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** POST /v1/notices/{id}/draft takes the reply format (and tone) the website sends, stores it, and GET returns it. */
class DraftFormatProfileTest {

    private static final String TENANT = "00000000-0000-4000-8000-00000000000a";
    private static final String USER = "00000000-0000-4000-8000-0000000000a1";
    private static final UUID NOTICE = UUID.fromString("00000000-0000-4000-8000-0000000000f1");
    private static final UUID MATTER = UUID.fromString("00000000-0000-4000-8000-0000000000d1");
    private static final UUID DRAFT = UUID.fromString("00000000-0000-4000-8000-0000000000b1");

    private NamedParameterJdbcTemplate jdbc;
    private WorkflowDispatcher dispatcher;
    private DraftController controller;

    @BeforeEach
    void setUp() {
        jdbc = mock(NamedParameterJdbcTemplate.class);
        dispatcher = mock(WorkflowDispatcher.class);
        controller = new DraftController(jdbc, mock(AuditService.class), new AppProperties(), dispatcher,
                mock(DocxExportService.class), mock(com.noticedesk.api.service.findings.DraftFindingsService.class));
        when(jdbc.queryForObject(contains("set_config"), anyMap(), eq(String.class))).thenReturn("ok");
        when(jdbc.queryForList(contains("FROM notices"), anyMap()))
                .thenReturn(List.of(Map.of("notice_id", NOTICE, "matter_id", MATTER)));
        when(dispatcher.startGenerateDraft(anyMap()))
                .thenReturn(Map.of("draftId", DRAFT.toString(), "version", 1, "sectionsKept", 15));
        TenantContextHolder.set(new AuthClaims(USER, TENANT, null));
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> dispatchedJob() {
        ArgumentCaptor<Map<String, Object>> job = ArgumentCaptor.forClass(Map.class);
        verify(dispatcher).startGenerateDraft(job.capture());
        return job.getValue();
    }

    @Test
    void websiteBodyIsReadInSnakeCase() throws Exception {
        DraftController.GenerateDraftRequest r = new ObjectMapper().readValue("""
                {"tone": "assertive", "partner_instructions": "Stress the reconciliation.",
                 "include_cross_registration": true, "format_profile": "tabular_reconciliation"}
                """, DraftController.GenerateDraftRequest.class);
        assertEquals("assertive", r.tone());
        assertEquals("Stress the reconciliation.", r.partnerInstructions());
        assertEquals(Boolean.TRUE, r.includeCrossRegistration());
        assertEquals("tabular_reconciliation", r.formatProfile());
    }

    @Test
    void eachAllowedFormatIsAcceptedAndPassedToTheDraftingJob() {
        for (String profile : List.of("full_submission", "tabular_reconciliation", "adjournment")) {
            reset(dispatcher);
            when(dispatcher.startGenerateDraft(anyMap()))
                    .thenReturn(Map.of("draftId", DRAFT.toString(), "version", 2));

            Map<String, Object> out = controller.generateDraft(NOTICE,
                    new DraftController.GenerateDraftRequest("conciliatory", "Ask for time.", false, profile)).getBody();

            assertEquals(profile, out.get("format_profile"));
            assertEquals(DRAFT, out.get("draft_id"));
            Map<String, Object> job = dispatchedJob();
            assertEquals(profile, job.get("format_profile"));
            assertEquals("conciliatory", job.get("tone"));
            assertEquals("Ask for time.", job.get("partner_instructions"));
            assertEquals(NOTICE.toString(), job.get("notice_id"));
        }
    }

    @Test
    void aStartedRunAnswers202WithTheDraftIdAndStatusGenerating() {
        reset(dispatcher);
        when(dispatcher.startGenerateDraft(anyMap()))
                .thenReturn(Map.of("draftId", DRAFT.toString(), "version", 4, "status", "generating"));
        var res = controller.generateDraft(NOTICE, null);
        assertEquals(202, res.getStatusCode().value());
        assertEquals("generating", res.getBody().get("status"));
        assertEquals(DRAFT, res.getBody().get("draft_id"));
        assertEquals(4, res.getBody().get("version"));
    }

    @Test
    void unknownFormatIsA400AndNothingIsDrafted() {
        AppException e = assertThrows(AppException.class, () -> controller.generateDraft(NOTICE,
                new DraftController.GenerateDraftRequest("formal", null, false, "one_page_letter")));
        assertEquals(400, e.getHttpStatus());
        assertTrue(e.getMessage().contains("format_profile"));
        verifyNoInteractions(dispatcher);
    }

    @Test
    void unknownToneIsA400AndNothingIsDrafted() {
        AppException e = assertThrows(AppException.class, () -> controller.generateDraft(NOTICE,
                new DraftController.GenerateDraftRequest("aggressive", null, false, null)));
        assertEquals(400, e.getHttpStatus());
        verifyNoInteractions(dispatcher);
    }

    @Test
    void absentFormatDefaultsToFullSubmission() {
        Map<String, Object> out = controller.generateDraft(NOTICE, null).getBody();
        assertEquals("full_submission", out.get("format_profile"));
        Map<String, Object> job = dispatchedJob();
        assertEquals("full_submission", job.get("format_profile"));
        assertEquals("formal", job.get("tone"));
        assertEquals(Boolean.FALSE, job.get("include_cross_registration"));

        reset(dispatcher);
        when(dispatcher.startGenerateDraft(anyMap())).thenReturn(Map.of("draftId", DRAFT.toString(), "version", 3));
        controller.generateDraft(NOTICE, new DraftController.GenerateDraftRequest(null, null, null, null));
        assertEquals("full_submission", dispatchedJob().get("format_profile"));
    }

    @Test
    void getDraftReturnsTheStoredFormatAndNotice() {
        Map<String, Object> row = new HashMap<>();
        row.put("draft_id", DRAFT);
        row.put("matter_id", MATTER);
        row.put("version", 1);
        row.put("status", "draft");
        row.put("tone", "formal");
        row.put("format_profile", "adjournment");
        row.put("notice_id", NOTICE);
        row.put("sections_json", "[{\"num\": 1, \"title\": \"Intro\", \"body_html\": \"<p>x</p>\"}]");
        row.put("citation_summary_json", null);
        row.put("paragraph_to_source_map_json", null);
        row.put("edits_log_json", "[]");
        when(jdbc.queryForList(contains("FROM drafts d"), anyMap())).thenReturn(List.of(row));
        when(jdbc.queryForList(contains("FROM citations"), anyMap())).thenReturn(List.of());

        Map<String, Object> draft = controller.getDraft(DRAFT);

        assertEquals("adjournment", draft.get("format_profile"));
        assertEquals(NOTICE.toString(), draft.get("notice_id"));
        assertEquals(List.of(Map.of("num", 1, "title", "Intro", "body_html", "<p>x</p>")), draft.get("sections"));
        assertEquals(Map.of(), draft.get("citation_summary"));
        assertEquals(List.of(), draft.get("paragraph_to_source_map"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void dispatcherStoresFormatToneAndNoticeOnTheDraftRow() {
        LlmFactory llmFactory = mock(LlmFactory.class);
        LlmProvider llm = mock(LlmProvider.class);
        when(llmFactory.getLlmForAgent("drafting")).thenReturn(llm);
        when(llm.generateText(anyString(), anyString(), anyInt(), anyDouble())).thenReturn(new LlmResponse(
                "{\"sections\": [{\"num\": 1, \"title\": \"Intro\", \"body_html\": \"<p>x</p>\"}]}",
                "stub-model", "stub", 1, 1));
        NamedParameterJdbcTemplate db = mock(NamedParameterJdbcTemplate.class);
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("notice_id", NOTICE);
        ctx.put("law", "GST");
        when(db.queryForList(contains("FROM notices n"), anyMap())).thenReturn(List.of(ctx));
        when(db.queryForObject(contains("MAX(version)"), anyMap(), eq(Integer.class))).thenReturn(0);
        when(db.queryForObject(contains("INSERT INTO drafts"), anyMap(), eq(UUID.class))).thenReturn(DRAFT);

        WorkflowDispatcher real = new WorkflowDispatcher(llmFactory, db, new ObjectMapper(), oneShotProperties());
        Map<String, Object> job = new HashMap<>();
        job.put("notice_id", NOTICE.toString());
        job.put("matter_id", MATTER.toString());
        job.put("tenant_id", TENANT);
        job.put("user_id", USER);
        job.put("tone", "assertive");
        job.put("format_profile", "tabular_reconciliation");
        real.dispatchGenerateDraft(job);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Map<String, Object>> params = ArgumentCaptor.forClass(Map.class);
        verify(db).queryForObject(sql.capture(), params.capture(), eq(UUID.class));
        assertTrue(sql.getValue().contains("format_profile"));
        assertEquals("tabular_reconciliation", params.getValue().get("formatProfile"));
        assertEquals("assertive", params.getValue().get("tone"));
        assertEquals(NOTICE, params.getValue().get("noticeId"));
    }

    /** The one-shot path runs only behind drafting.legacy-one-shot (v7 is the default). */
    private static AppProperties oneShotProperties() {
        AppProperties p = new AppProperties();
        p.getDrafting().setLegacyOneShot(true);
        return p;
    }
}
