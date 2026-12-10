package com.noticedesk.api.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.model.matching.DraftCheckResult;
import com.noticedesk.api.service.findings.DraftFinding;
import com.noticedesk.api.service.findings.DraftFindings;
import com.noticedesk.api.service.findings.DraftFindingsService;
import com.noticedesk.api.service.llm.LlmFactory;
import com.noticedesk.api.service.matching.DraftCheckService;
import com.noticedesk.api.workflow.V7DraftRunner;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Fault 3 of the 10 December live run: one issue_matches row per issue is stored with every draft, with the restored
 * (real) text, the writer of each section and the draft id; a failed insert never fails the draft but becomes a warning
 * finding. The website's draft run ({@link V7DraftRunner}) with a fake model client and a mocked database.
 */
class V7DraftRunnerIssueMatchesTest {

    private static final String TENANT = "00000000-0000-4000-8000-00000000000a";
    private static final UUID NOTICE = UUID.fromString("00000000-0000-4000-8000-0000000000f1");
    private static final UUID MATTER = UUID.fromString("00000000-0000-4000-8000-0000000000d1");
    private static final UUID DRAFT = UUID.fromString("00000000-0000-4000-8000-0000000000b1");

    private NamedParameterJdbcTemplate db() {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.queryForObject(contains("set_config"), anyMap(), eq(String.class))).thenReturn("ok");
        when(jdbc.queryForObject(contains("MAX(version)"), anyMap(), eq(Integer.class))).thenReturn(0);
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

    private V7DraftRunner runner(NamedParameterJdbcTemplate jdbc) {
        AppProperties props = V7DraftRunPrivacyTest.props();
        LlmFactory models = new V7DraftRunPrivacyTest.FakeModels(props, Map.of("matching", V7DraftRunPrivacyTest.MATCHING_JSON,
                "new_issue", V7DraftRunPrivacyTest.NEW_ISSUE_JSON, "partial_drafting", "{\"variables\": {}}",
                "shortlist", "{\"card_ids\": [\"CARD-900\"]}"));
        return new V7DraftRunner(jdbc, V7DraftRunPrivacyTest.service(props, models), new DraftCheckService(null),
                mock(AuditService.class), new ObjectMapper(), null);
    }

    private static Map<String, Object> job() {
        Map<String, Object> job = new HashMap<>();
        job.put("notice_id", NOTICE.toString());
        job.put("matter_id", MATTER.toString());
        job.put("tenant_id", TENANT);
        job.put("user_id", "00000000-0000-4000-8000-0000000000a1");
        job.put("tone", "formal");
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
    void everyIssueIsStoredWithTheDraftIdTheWriterAndRealValuesOnly() {
        NamedParameterJdbcTemplate jdbc = db();
        runner(jdbc).run(job());

        List<Map<String, Object>> rows = updates(jdbc, "INSERT INTO issue_matches");
        assertFalse(rows.isEmpty(), "issue matches were written");
        for (Map<String, Object> r : rows) {
            assertEquals(DRAFT.toString(), r.get("did"));
            assertEquals(TENANT, r.get("tid"));
            assertEquals(NOTICE.toString(), r.get("nid"));
            assertNotNull(r.get("writer"), "the writer of the section is recorded");
            assertNotNull(r.get("status"));
            String all = r.toString();
            for (String placeholder : List.of("NOTICEE COMPANY", "27AAAAA0001A1Z1", "AAAAA0001A")) {
                assertFalse(all.contains(placeholder), "placeholder stored in issue_matches: " + placeholder + " in " + all);
            }
        }
        // the rows are written in the draft's store transaction, before the findings
        assertEquals(1, updates(jdbc, "SET status = 'draft'").size());
    }

    @Test
    @SuppressWarnings("unchecked")
    void aFailedInsertKeepsTheDraftAndRaisesAWarningFinding() {
        NamedParameterJdbcTemplate jdbc = db();
        when(jdbc.update(contains("INSERT INTO issue_matches"), anyMap()))
                .thenThrow(new org.springframework.jdbc.BadSqlGrammarException("insert", "INSERT INTO issue_matches",
                        new java.sql.SQLException("new row violates row-level security policy for table \"issue_matches\"", "42501")));
        V7DraftRunner r = runner(jdbc);
        DraftFindingsService findings = mock(DraftFindingsService.class);
        r.setFindingsService(findings);

        Map<String, Object> out = r.run(job());
        assertEquals(DRAFT.toString(), out.get("draftId"), "the draft is stored");
        assertEquals(1, updates(jdbc, "SET status = 'draft'").size());

        ArgumentCaptor<List<DraftCheckResult>> checks = ArgumentCaptor.forClass(List.class);
        verify(findings).storeForNewDraft(any(), any(), any(), checks.capture(), any(), any());
        DraftCheckResult warn = checks.getValue().stream()
                .filter(c -> V7DraftRunner.CHECK_ISSUE_MATCHES_NOT_SAVED.equals(c.checkName())).findFirst().orElseThrow();
        assertEquals("warn", warn.severity());
        List<DraftFinding> f = DraftFindings.fromChecks(List.of(warn));
        assertEquals(1, f.size());
        assertEquals("warning", f.get(0).severity());
        assertTrue(f.get(0).message().contains("could not be saved"), f.get(0).message());
        assertTrue(f.get(0).message().contains("row-level security"), f.get(0).message());
    }

    @Test
    void theRestoreStepPutsTheRealValuesIntoTheIssueRecords() {
        IssueMatchRecord anon = new IssueMatchRecord(1, "demand", List.of("4"), "partial", List.of("CARD-1"), List.of(),
                "NOTICEE COMPANY availed ITC", List.of(), List.of("Ask NOTICEE COMPANY for invoices"), List.of(),
                Map.of("party", "NOTICEE COMPANY"), IssueMatchRecord.WRITER_AI_PARTIAL);
        DraftingPipelineResult r = new DraftingPipelineResult(null, List.of(), Map.of(), 0, 0, 0, 0, 0, "end_turn", List.of(),
                List.of(), List.of(), Map.of(), List.of(anon));
        DraftingPipelineResult restored = V7DraftPipelineService.restore(r, s -> s.replace("NOTICEE COMPANY", "Zeta Alloys Private Limited"));
        IssueMatchRecord m = restored.issueMatches().get(0);
        assertEquals("Zeta Alloys Private Limited availed ITC", m.why());
        assertEquals(List.of("Ask Zeta Alloys Private Limited for invoices"), m.factsToConfirm());
        assertEquals("Zeta Alloys Private Limited", m.facts().get("party"));
        assertEquals(IssueMatchRecord.WRITER_AI_PARTIAL, m.writer());
    }
}
