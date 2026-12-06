package com.noticedesk.api.controller;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.exception.AppException;
import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.TenantContextHolder;
import com.noticedesk.api.service.AuditService;
import com.noticedesk.api.service.DocxExportService;
import com.noticedesk.api.workflow.WorkflowDispatcher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Draft rows of a v7 run in progress ('generating') or stopped ('failed') are not versions the website opens. */
class DraftRunStatesTest {

    private static final String TENANT = "00000000-0000-4000-8000-00000000000a";
    private static final UUID MATTER = UUID.fromString("00000000-0000-4000-8000-0000000000d1");
    private static final UUID DRAFT = UUID.fromString("00000000-0000-4000-8000-0000000000b1");

    private NamedParameterJdbcTemplate jdbc;
    private DraftController controller;

    @BeforeEach
    void setUp() {
        jdbc = mock(NamedParameterJdbcTemplate.class);
        controller = new DraftController(jdbc, mock(AuditService.class), new AppProperties(), mock(WorkflowDispatcher.class),
                mock(DocxExportService.class), mock(com.noticedesk.api.service.findings.DraftFindingsService.class));
        when(jdbc.queryForObject(contains("set_config"), anyMap(), eq(String.class))).thenReturn("ok");
        TenantContextHolder.set(new AuthClaims("00000000-0000-4000-8000-0000000000a1", TENANT, null));
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    @Test
    @SuppressWarnings("unchecked")
    void theVersionListLeavesOutRunStatesUnlessAskedFor() {
        when(jdbc.queryForList(contains("FROM matters"), anyMap())).thenReturn(List.of(Map.of("matter_id", MATTER)));
        when(jdbc.queryForList(contains("FROM drafts d"), anyMap())).thenReturn(List.of());
        controller.listDrafts(MATTER);
        controller.listDrafts(MATTER, true);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Map<String, Object>> params = ArgumentCaptor.forClass(Map.class);
        verify(jdbc, times(4)).queryForList(sql.capture(), params.capture()); // matter check + version list, twice
        List<Integer> draftQueries = new java.util.ArrayList<>();
        for (int i = 0; i < sql.getAllValues().size(); i++) {
            if (sql.getAllValues().get(i).contains("FROM drafts d")) draftQueries.add(i);
        }
        assertEquals(2, draftQueries.size());
        assertTrue(sql.getAllValues().get(draftQueries.get(1)).contains("d.status NOT IN ('generating', 'failed')"));
        assertEquals(false, params.getAllValues().get(draftQueries.get(0)).get("includeFailed"));
        assertEquals(true, params.getAllValues().get(draftQueries.get(1)).get("includeFailed"));
    }

    @Test
    void aFailedDraftShowsItsReasonAndCannotBeExportedOrEdited() {
        Map<String, Object> row = new HashMap<>();
        row.put("draft_id", DRAFT);
        row.put("matter_id", MATTER);
        row.put("version", 4);
        row.put("status", "failed");
        row.put("sections_json", "[]");
        row.put("failure_reason", "Stopped at the per-draft cost cap of INR 25.");
        row.put("cost_inr", new BigDecimal("24.5"));
        when(jdbc.queryForList(contains("FROM drafts d"), anyMap())).thenReturn(List.of(row));
        when(jdbc.queryForList(contains("FROM citations"), anyMap())).thenReturn(List.of());
        Map<String, Object> d = controller.getDraft(DRAFT);
        assertEquals("failed", d.get("status"));
        assertEquals("Stopped at the per-draft cost cap of INR 25.", d.get("failure_reason"));
        assertEquals(24.5, d.get("cost_inr"));

        AppException export = assertThrows(AppException.class, () -> controller.exportDraft(DRAFT, "reply"));
        assertEquals(409, export.getHttpStatus());

        Map<String, Object> editRow = new HashMap<>(row);
        editRow.put("matter_id", MATTER);
        when(jdbc.queryForList(contains("FROM drafts WHERE draft_id"), anyMap())).thenReturn(List.of(editRow));
        AppException edit = assertThrows(AppException.class, () -> controller.editSection(DRAFT,
                new DraftController.EditSectionRequest(1, "<p>x</p>", null)));
        assertEquals(409, edit.getHttpStatus());
    }
}
