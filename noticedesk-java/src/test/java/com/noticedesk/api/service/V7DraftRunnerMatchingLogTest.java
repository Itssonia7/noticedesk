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

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Guardrail 4 (phase A3) through the website's draft run: the anonymised notice, the real matcher and title pass on fake
 * models (no paid call), the restore step and the store. The matching log is stored with the draft (tenant, notice,
 * draft) with real values only; a failed insert keeps the draft and raises a warning finding.
 */
class V7DraftRunnerMatchingLogTest {

    private static final String TENANT = "00000000-0000-4000-8000-00000000000a";
    private static final UUID NOTICE = UUID.fromString("00000000-0000-4000-8000-0000000000f2");
    private static final UUID MATTER = UUID.fromString("00000000-0000-4000-8000-0000000000d2");
    private static final UUID DRAFT = UUID.fromString("00000000-0000-4000-8000-0000000000b2");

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
    void theMatchingLogIsStoredWithTheDraft_underTheTenant_realValuesOnly_noText() {
        NamedParameterJdbcTemplate jdbc = db();
        runner(jdbc).run(job());

        List<Map<String, Object>> rows = updates(jdbc, "INSERT INTO matching_logs");
        assertEquals(1, rows.size(), "one log per draft run");
        Map<String, Object> r = rows.get(0);
        assertEquals(TENANT, r.get("tid"));
        assertEquals(NOTICE.toString(), r.get("nid"));
        assertEquals(DRAFT.toString(), r.get("did"));
        String all = r.toString();
        // the calls were measured: the title pass and the matching call, each with its model and tokens
        assertTrue(r.get("calls").toString().contains("\"title_pass\":{"), r.get("calls").toString());
        assertTrue(r.get("calls").toString().contains("\"matching\":{"), r.get("calls").toString());
        assertTrue(r.get("calls").toString().contains("\"reasoning_tokens_note\""), r.get("calls").toString());
        // ids and numbers only: no anonymisation placeholder, no client detail, no notice text
        for (String s : List.of("NOTICEE COMPANY", "27AAAAA0001A1Z1", "AAAAA0001A", "Zeta Alloys", V7DraftRunPrivacyTest.TAXPAYER_GSTIN,
                V7DraftRunPrivacyTest.TAXPAYER_PAN)) {
            assertFalse(all.contains(s), "not in the matching log: " + s + " in " + all);
        }
        assertEquals(1, updates(jdbc, "SET status = 'draft'").size());
    }

    @Test
    @SuppressWarnings("unchecked")
    void aFailedLogInsertKeepsTheDraftAndRaisesAWarningFinding() {
        NamedParameterJdbcTemplate jdbc = db();
        when(jdbc.update(contains("INSERT INTO matching_logs"), anyMap()))
                .thenThrow(new org.springframework.jdbc.BadSqlGrammarException("insert", "INSERT INTO matching_logs",
                        new java.sql.SQLException("relation \"matching_logs\" does not exist", "42P01")));
        V7DraftRunner r = runner(jdbc);
        DraftFindingsService findings = mock(DraftFindingsService.class);
        r.setFindingsService(findings);

        Map<String, Object> out = r.run(job());
        assertEquals(DRAFT.toString(), out.get("draftId"), "the draft is stored");
        assertEquals(1, updates(jdbc, "SET status = 'draft'").size());

        ArgumentCaptor<List<DraftCheckResult>> checks = ArgumentCaptor.forClass(List.class);
        verify(findings).storeForNewDraft(any(), any(), any(), checks.capture(), any(), any());
        DraftCheckResult warn = checks.getValue().stream()
                .filter(c -> V7DraftingPipelineService.CHECK_MATCHING_LOG.equals(c.checkName())).findFirst().orElseThrow();
        assertEquals("warn", warn.severity());
        List<DraftFinding> f = DraftFindings.fromChecks(List.of(warn));
        assertEquals("warning", f.get(0).severity());
        assertTrue(f.get(0).message().contains("does not exist"), f.get(0).message());
    }
}
