package com.noticedesk.api.controller;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.TenantContextHolder;
import com.noticedesk.api.service.AuditService;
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

/**
 * Regressions found on a real Postgres (synthetic data only):
 * <ul>
 *   <li>PATCH /v1/notices/{id} with a due / hearing date answered 500: the JSON string was bound to a date column
 *       without a cast;</li>
 *   <li>the saved issue / assignee were never returned: GET read them from the parsed JSON only;</li>
 *   <li>GET /v1/notices/{id}/timeline answered 500: the notice id was bound as text against audit_logs.entity_id
 *       (uuid).</li>
 * </ul>
 */
class NoticeUpdateRoutesTest {

    private static final String TENANT = "00000000-0000-4000-8000-00000000000a";
    private static final UUID NOTICE = UUID.fromString("00000000-0000-4000-8000-000000000d01");

    private NamedParameterJdbcTemplate jdbc;
    private NoticeController controller;

    @BeforeEach
    void setUp() {
        jdbc = mock(NamedParameterJdbcTemplate.class);
        TenantContextHolder.set(new AuthClaims("00000000-0000-4000-8000-0000000000a1", TENANT, null, "partner"));
        when(jdbc.queryForObject(contains("set_config"), anyMap(), eq(String.class))).thenReturn("ok");
        when(jdbc.queryForList(contains("FROM notices WHERE notice_id"), anyMap())).thenReturn(List.of(Map.of("notice_id", NOTICE)));
        controller = new NoticeController(jdbc, mock(AuditService.class), new AppProperties());
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    @Test
    @SuppressWarnings("unchecked")
    void datesAndTheAssigneeAreCastToTheirColumnTypes() {
        Map<String, Object> body = new HashMap<>();
        body.put("due_date", "2027-01-20");
        body.put("hearing_date", "");
        body.put("assigned_to", "00000000-0000-4000-8000-0000000000a2");
        body.put("issue", "ITC mismatch FY 2021-22");
        Map<String, Object> row = new HashMap<>();
        row.put("notice_id", NOTICE);
        row.put("client_id", UUID.randomUUID());
        row.put("client_legal_name", "Example Synthetic Traders Pvt Ltd");
        row.put("client_pan", "ABCDE1234F");
        row.put("registration_id", UUID.randomUUID());
        row.put("registration_type", "GST");
        row.put("registration_identifier", "27ABCDE1234F1Z5");
        row.put("issue", "ITC mismatch FY 2021-22");
        when(jdbc.queryForList(contains("WHERE n.notice_id = :nid"), anyMap())).thenReturn(List.of(row));
        Map<String, Object> out = controller.updateNotice(NOTICE, body);
        // the saved issue comes back from the column (it was read from the parsed JSON only)
        assertEquals("ITC mismatch FY 2021-22", ((Map<String, Object>) out.get("notice")).get("issue"));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Map<String, Object>> params = ArgumentCaptor.forClass(Map.class);
        verify(jdbc).update(sql.capture(), params.capture());
        assertTrue(sql.getValue().contains("due_date = CAST(:due_date AS date)"), sql.getValue());
        assertTrue(sql.getValue().contains("hearing_date = CAST(:hearing_date AS date)"), sql.getValue());
        assertTrue(sql.getValue().contains("assigned_to = CAST(:assigned_to AS uuid)"), sql.getValue());
        assertTrue(sql.getValue().contains("issue = :issue"), sql.getValue());
        assertNull(params.getValue().get("hearing_date"), "an emptied date clears the column instead of failing the cast");
    }

    @Test
    @SuppressWarnings("unchecked")
    void theTimelineBindsTheNoticeIdAsAUuid() {
        when(jdbc.queryForList(contains("FROM audit_logs"), anyMap())).thenReturn(List.of());
        controller.getTimeline(NOTICE);
        ArgumentCaptor<Map<String, Object>> params = ArgumentCaptor.forClass(Map.class);
        verify(jdbc).queryForList(contains("FROM audit_logs"), params.capture());
        assertEquals(NOTICE, params.getValue().get("nid"));
    }
}
