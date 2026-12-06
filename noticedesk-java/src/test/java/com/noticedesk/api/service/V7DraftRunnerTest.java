package com.noticedesk.api.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.exception.AppException;
import com.noticedesk.api.service.layout.ReplyLayoutBuilder;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.service.matching.DraftCheckService;
import com.noticedesk.api.workflow.V7DraftRunner;
import com.noticedesk.api.workflow.WorkflowDispatcher;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The website's draft button on the v7 run ({@link V7DraftRunner}) with a fake model client and a mocked database:
 * what is stored on the draft row, in the text and in the Word export, and the failed state. Synthetic notice only.
 */
class V7DraftRunnerTest {

    private static final String TENANT = "00000000-0000-4000-8000-00000000000a";
    private static final String USER = "00000000-0000-4000-8000-0000000000a1";
    private static final UUID NOTICE = UUID.fromString("00000000-0000-4000-8000-0000000000f1");
    private static final UUID MATTER = UUID.fromString("00000000-0000-4000-8000-0000000000d1");
    private static final UUID DRAFT = UUID.fromString("00000000-0000-4000-8000-0000000000b1");

    private final ObjectMapper om = new ObjectMapper();

    private NamedParameterJdbcTemplate db() {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.queryForObject(contains("set_config"), anyMap(), eq(String.class))).thenReturn("ok");
        when(jdbc.queryForObject(contains("MAX(version)"), anyMap(), eq(Integer.class))).thenReturn(2);
        when(jdbc.queryForObject(contains("INSERT INTO drafts"), anyMap(), eq(UUID.class))).thenReturn(DRAFT);
        Map<String, Object> row = new HashMap<>();
        row.put("notice_id", NOTICE);
        row.put("matter_id", MATTER);
        row.put("document_type", "scn_73");
        row.put("financial_year", "2019-20");
        row.put("legal_name", "Zeta Alloys Private Limited");
        row.put("pan", V7DraftRunPrivacyTest.TAXPAYER_PAN);
        row.put("identifier_value", V7DraftRunPrivacyTest.TAXPAYER_GSTIN);
        row.put("registration_type", "GSTIN");
        row.put("inbox_text", V7DraftRunPrivacyTest.syntheticNotice());
        when(jdbc.queryForList(contains("FROM notices n"), anyMap())).thenReturn(List.of(row));
        when(jdbc.update(anyString(), anyMap())).thenReturn(1);
        return jdbc;
    }

    private V7DraftRunner runner(NamedParameterJdbcTemplate jdbc, String newIssueAnswer) {
        AppProperties props = V7DraftRunPrivacyTest.props();
        LlmFactory models = new V7DraftRunPrivacyTest.FakeModels(props, Map.of("matching", V7DraftRunPrivacyTest.MATCHING_JSON,
                "new_issue", newIssueAnswer, "partial_drafting", "{\"variables\": {}}", "shortlist", "{\"card_ids\": [\"CARD-900\"]}"));
        return new V7DraftRunner(jdbc, V7DraftRunPrivacyTest.service(props, models), new DraftCheckService(null),
                mock(AuditService.class), om, null);
    }

    private static Map<String, Object> job() {
        Map<String, Object> job = new HashMap<>();
        job.put("notice_id", NOTICE.toString());
        job.put("matter_id", MATTER.toString());
        job.put("tenant_id", TENANT);
        job.put("user_id", USER);
        job.put("tone", "formal");
        job.put("format_profile", "full_submission");
        return job;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> updates(NamedParameterJdbcTemplate jdbc, String sqlPart) {
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Map<String, Object>> params = ArgumentCaptor.forClass(Map.class);
        verify(jdbc, atLeast(0)).update(sql.capture(), params.capture());
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < sql.getAllValues().size(); i++) {
            if (sql.getAllValues().get(i).contains(sqlPart)) out.add(params.getAllValues().get(i));
        }
        return out;
    }

    @Test
    void theStoredDraftAndItsWordExportCarryTheRealValuesAndNoPlaceholder() throws Exception {
        NamedParameterJdbcTemplate jdbc = db();
        Map<String, Object> out = runner(jdbc, V7DraftRunPrivacyTest.NEW_ISSUE_JSON).run(job());

        assertEquals(DRAFT.toString(), out.get("draftId"));
        assertEquals(3, out.get("version"));
        // the row was created as 'generating' first
        ArgumentCaptor<String> insert = ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForObject(insert.capture(), anyMap(), eq(UUID.class));
        assertTrue(insert.getValue().contains("'generating'"));

        List<Map<String, Object>> complete = updates(jdbc, "SET status = 'draft'");
        assertEquals(1, complete.size(), "one completing update");
        assertTrue(updates(jdbc, "status = 'failed'").isEmpty());
        Map<String, Object> stored = complete.get(0);
        String sectionsJson = (String) stored.get("sections");
        String note = (String) stored.get("note");
        for (String placeholder : List.of("NOTICEE COMPANY", "Noticee Company", "27AAAAA0001A1Z1", "AAAAA0001A")) {
            assertFalse(sectionsJson.contains(placeholder), "placeholder in the stored sections: " + placeholder);
            assertFalse(note != null && note.contains(placeholder), "placeholder in the stored partner note: " + placeholder);
        }
        assertTrue(sectionsJson.contains(V7DraftRunPrivacyTest.TAXPAYER_GSTIN), "the real GSTIN is stored");
        assertTrue(sectionsJson.toUpperCase().contains("ZETA ALLOYS"), "the real name is stored");
        assertTrue(((java.math.BigDecimal) stored.get("cost")).signum() > 0, "the run's cost is recorded on the row");

        // the Word export reads the stored sections exactly as DraftController.exportDraft does
        List<Map<String, Object>> sections = om.readValue(sectionsJson, new TypeReference<>() {});
        List<ReplyLayoutBuilder.Section> layout = new ArrayList<>();
        for (Map<String, Object> sec : sections) {
            layout.add(new ReplyLayoutBuilder.Section(((Number) sec.get("num")).intValue(), String.valueOf(sec.get("title")),
                    String.valueOf(sec.get("body_html"))));
        }
        byte[] docx = new DocxExportService().renderReplyDocx(ReplyLayoutBuilder.build(layout), true);
        StringBuilder text = new StringBuilder();
        try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(docx))) {
            for (XWPFParagraph p : doc.getParagraphs()) text.append(p.getText()).append('\n');
            for (XWPFTable t : doc.getTables()) text.append(t.getText()).append('\n');
        }
        String word = text.toString();
        assertTrue(word.contains(V7DraftRunPrivacyTest.TAXPAYER_GSTIN), word);
        assertTrue(word.toUpperCase().contains("ZETA ALLOYS"), word);
        assertFalse(word.contains("NOTICEE COMPANY") || word.contains("AAAAA0001A"), word);
    }

    /**
     * Base step 7: a completed run stores the draft's findings: the pipeline's checks (with the demand lines read from the
     * notice text), the restored sections for the anonymisation-token check, and the check context for edit re-checks.
     */
    @Test
    @SuppressWarnings("unchecked")
    void theCompletedRunStoresTheFindingsWithTheRestoredTextAndTheCheckContext() {
        NamedParameterJdbcTemplate jdbc = db();
        V7DraftRunner r = runner(jdbc, V7DraftRunPrivacyTest.NEW_ISSUE_JSON);
        com.noticedesk.api.service.findings.DraftFindingsService findings =
                mock(com.noticedesk.api.service.findings.DraftFindingsService.class);
        r.setFindingsService(findings);
        r.run(job());

        ArgumentCaptor<List<com.noticedesk.api.model.matching.DraftCheckResult>> checks = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<com.noticedesk.api.service.matching.ReplyAssemblyService.AssembledSection>> sections =
                ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<Map<String, Object>> ctx = ArgumentCaptor.forClass(Map.class);
        verify(findings).storeForNewDraft(eq(UUID.fromString(TENANT)), eq(NOTICE), eq(DRAFT), checks.capture(), sections.capture(),
                ctx.capture());
        assertTrue(checks.getValue().stream().anyMatch(c -> "CHECK_DEMAND_LINES_ANSWERED".equals(c.checkName())));
        assertEquals(15, sections.getValue().size());
        assertTrue(sections.getValue().stream().noneMatch(s -> s.bodyHtml().contains("NOTICEE COMPANY")),
                "the token check sees the restored text");
        assertTrue(ctx.getValue().containsKey(com.noticedesk.api.service.V7DraftingPipelineService.CTX_ISSUES));
        assertFalse(String.valueOf(ctx.getValue()).contains("NOTICEE COMPANY"), "the stored context carries real values only");
    }

    @Test
    void aFailedRunMarksTheRowFailedWithTheReasonAndAnswers422() {
        NamedParameterJdbcTemplate jdbc = db();
        AppException e = assertThrows(AppException.class, () -> runner(jdbc, "not json at all").run(job()));

        assertEquals(422, e.getHttpStatus());
        assertEquals("draft_failed", e.getCode());
        assertTrue(e.getMessage().startsWith("A model call failed and the draft run was stopped"), e.getMessage());
        assertEquals(DRAFT.toString(), e.getDetails().get("draft_id"));
        List<Map<String, Object>> failed = updates(jdbc, "status = 'failed'");
        assertEquals(1, failed.size());
        assertEquals(e.getMessage(), failed.get(0).get("reason"));
        assertTrue(updates(jdbc, "SET status = 'draft'").isEmpty(), "nothing half-written is stored as complete");
        assertTrue(updates(jdbc, "INSERT INTO citations").isEmpty());
    }

    @Test
    void theDispatcherRunsV7ByDefaultAndTheOneShotOnlyBehindTheFlag() {
        V7DraftRunner runner = mock(V7DraftRunner.class);
        when(runner.run(anyMap())).thenReturn(Map.of("draftId", DRAFT.toString(), "version", 1));
        LlmFactory llm = mock(LlmFactory.class);
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);

        WorkflowDispatcher dispatcher = new WorkflowDispatcher(llm, jdbc, om, new AppProperties());
        dispatcher.setV7DraftRunner(runner);
        assertEquals(DRAFT.toString(), dispatcher.dispatchGenerateDraft(job()).get("draftId"));
        verify(runner).run(anyMap());
        verifyNoInteractions(llm);

        // a failed v7 run is not retried on the one-shot path
        when(runner.run(anyMap())).thenThrow(new AppException("stopped", "draft_failed", 422));
        assertThrows(AppException.class, () -> dispatcher.dispatchGenerateDraft(job()));
        verifyNoInteractions(llm);

        // no runner and the flag off: refused, never a silent one-shot
        WorkflowDispatcher bare = new WorkflowDispatcher(llm, jdbc, om, new AppProperties());
        assertThrows(IllegalStateException.class, () -> bare.dispatchGenerateDraft(job()));
        verifyNoInteractions(llm);
    }
}
