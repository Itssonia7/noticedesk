package com.noticedesk.api.controller;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.exception.ForbiddenException;
import com.noticedesk.api.exception.NotFoundException;
import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.TenantContextHolder;
import com.noticedesk.api.service.AuditService;
import com.noticedesk.api.service.DocxExportService;
import com.noticedesk.api.service.MatchingLogStore;
import com.noticedesk.api.service.findings.InMemoryDraftFindingsService;
import com.noticedesk.api.workflow.WorkflowDispatcher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.math.BigDecimal;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Guardrail 4 (phase A3): GET /v1/drafts/{id}/matching-log is for firm admins only and never crosses firms. */
class MatchingLogRouteTest {

    private static final UUID TENANT_A = UUID.fromString("00000000-0000-4000-8000-00000000000a");
    private static final UUID TENANT_B = UUID.fromString("00000000-0000-4000-8000-00000000000b");
    private static final UUID DRAFT = UUID.fromString("00000000-0000-4000-8000-0000000000c1");
    private static final UUID DRAFT_NO_LOG = UUID.fromString("00000000-0000-4000-8000-0000000000c2");
    private static final UUID NOTICE = UUID.fromString("00000000-0000-4000-8000-0000000000d1");

    private DraftController controller;

    @BeforeEach
    void setUp() {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.queryForObject(contains("set_config"), anyMap(), eq(String.class))).thenReturn("ok");
        when(jdbc.queryForList(anyString(), anyMap())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            Map<String, Object> p = inv.getArgument(1);
            boolean firmA = TENANT_A.toString().equals(String.valueOf(p.get("tid")));
            Object did = p.get("did");
            if (sql.contains("FROM drafts")) {
                return firmA && (DRAFT.equals(did) || DRAFT_NO_LOG.equals(did)) ? List.of(new HashMap<>(Map.of("notice_id", NOTICE))) : List.of();
            }
            if (sql.equals(MatchingLogStore.SELECT_FOR_DRAFT_SQL)) {
                if (!firmA || !DRAFT.equals(did)) return List.of();
                Map<String, Object> row = new HashMap<>();
                row.put("notice_id", NOTICE);
                row.put("shortlist", "{\"shown\": \"shortlist\", \"cards\": [{\"card_id\": \"NDK-501\", \"rank\": 1, \"label_score\": 1.2}]}");
                row.put("calls", "{\"matching\": {\"model\": \"m\", \"input_tokens\": 10}}");
                row.put("issues", "[{\"issue_no\": 1, \"chosen_top_scored\": true}]");
                row.put("summary", "{\"chosen_top_scored\": 1, \"matched_issues\": 1}");
                row.put("cost_inr", new BigDecimal("0.4200"));
                return List.of(row);
            }
            return List.of();
        });
        controller = new DraftController(jdbc, mock(AuditService.class), new AppProperties(), mock(WorkflowDispatcher.class),
                mock(DocxExportService.class), new InMemoryDraftFindingsService());
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    private static void as(UUID tenant, String role) {
        TenantContextHolder.set(new AuthClaims("00000000-0000-4000-8000-0000000000a1", tenant.toString(), null, role));
    }

    @Test
    @SuppressWarnings("unchecked")
    void anAdminReadsTheLog() {
        as(TENANT_A, "partner");
        Map<String, Object> out = controller.getMatchingLog(DRAFT);
        assertEquals(DRAFT.toString(), out.get("draft_id"));
        assertEquals(NOTICE.toString(), out.get("notice_id"));
        assertEquals("shortlist", ((Map<String, Object>) out.get("shortlist")).get("shown"));
        assertEquals(1, ((Map<String, Object>) out.get("summary")).get("chosen_top_scored"));
        assertEquals(new BigDecimal("0.4200"), out.get("cost_inr"));
    }

    @Test
    void aMemberIsRefused() {
        as(TENANT_A, "member");
        assertThrows(ForbiddenException.class, () -> controller.getMatchingLog(DRAFT));
    }

    @Test
    void anotherFirmsDraftIs404_evenForItsAdmin() {
        as(TENANT_B, "partner");
        assertThrows(NotFoundException.class, () -> controller.getMatchingLog(DRAFT));
    }

    @Test
    void aDraftWithoutALogIs404() {
        as(TENANT_A, "partner");
        assertThrows(NotFoundException.class, () -> controller.getMatchingLog(DRAFT_NO_LOG));
    }
}
