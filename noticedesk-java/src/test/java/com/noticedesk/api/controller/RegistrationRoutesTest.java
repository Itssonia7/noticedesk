package com.noticedesk.api.controller;

import com.noticedesk.api.config.AppProperties;
import com.noticedesk.api.exception.AppException;
import com.noticedesk.api.exception.AppValidationException;
import com.noticedesk.api.exception.NotFoundException;
import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.TenantContextHolder;
import com.noticedesk.api.service.AuditService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
 * Regressions found by calling the website's routes on a real Postgres with all migrations (synthetic data only):
 * <ul>
 *   <li>GET /v1/registrations/{id}/notices always answered 500: the response was built with Map.of, which refuses the
 *       null last_synced_at;</li>
 *   <li>POST /v1/clients/{id}/registrations for an identifier the firm already holds answered 500 (unique key);</li>
 *   <li>POST /v1/inbox/{id}/route_manually with a null or malformed id in the body answered 500.</li>
 * </ul>
 */
class RegistrationRoutesTest {

    private static final String TENANT = "00000000-0000-4000-8000-00000000000a";
    private static final UUID CLIENT = UUID.fromString("00000000-0000-4000-8000-000000000c01");
    private static final UUID REG = UUID.fromString("00000000-0000-4000-8000-000000000e01");

    private NamedParameterJdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc = mock(NamedParameterJdbcTemplate.class);
        TenantContextHolder.set(new AuthClaims("00000000-0000-4000-8000-0000000000a1", TENANT, null, "partner"));
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    @Test
    void registrationNoticeListAnswersWithNullLastSyncedAt() {
        when(jdbc.queryForObject(contains("set_config"), anyMap(), eq(String.class))).thenReturn("ok");
        Map<String, Object> reg = new HashMap<>();
        reg.put("registration_id", REG);
        reg.put("registration_type", "GST");
        reg.put("identifier_value", "27ABCDE1234F1Z5");
        reg.put("client_id", CLIENT);
        reg.put("legal_name", "Example Synthetic Traders Pvt Ltd");
        reg.put("pan", "ABCDE1234F");
        when(jdbc.queryForList(contains("FROM client_registrations r"), anyMap())).thenReturn(List.of(reg));
        when(jdbc.queryForList(contains("FROM notices"), anyMap())).thenReturn(List.of());

        Map<String, Object> out = new RegistrationController(jdbc, mock(AuditService.class), new AppProperties())
                .getNoticesForRegistration(REG);
        @SuppressWarnings("unchecked")
        Map<String, Object> r = (Map<String, Object>) out.get("registration");
        assertTrue(r.containsKey("last_synced_at"));
        assertNull(r.get("last_synced_at"));
        assertEquals("manual", r.get("sync_method"));
        assertEquals(0, out.get("total"));
    }

    @Test
    void aRegistrationTheFirmAlreadyHoldsIs409() {
        when(jdbc.queryForObject(contains("set_config"), anyMap(), eq(String.class))).thenReturn("ok");
        when(jdbc.queryForList(contains("FROM clients"), anyMap())).thenReturn(List.of(Map.of("client_id", CLIENT, "pan", "ABCDE1234F")));
        when(jdbc.queryForList(contains("FROM client_registrations WHERE tenant_id"), anyMap()))
                .thenReturn(List.of(Map.of("registration_id", REG)));
        RoutingController c = new RoutingController(jdbc, mock(AuditService.class), new AppProperties());
        AppException e = assertThrows(AppException.class, () -> c.addRegistration(CLIENT,
                new RoutingController.AddRegistrationRequest("GST", "27ABCDE1234F1Z5", "27", "Maharashtra", null)));
        assertEquals(409, e.getHttpStatus());
        verify(jdbc, never()).queryForObject(contains("INSERT INTO client_registrations"), anyMap(), eq(UUID.class));
    }

    /** POST /v1/inbox/{id}/route_manually with "registration_id": null answered 500 (UUID.fromString(null)). */
    @Test
    void manualRoutingReadsNullOrMalformedIdsWithoutA500() {
        Map<String, Object> body = new HashMap<>();
        body.put("client_id", CLIENT.toString());
        body.put("registration_id", null);
        assertNull(RoutingController.uuidField(body, "registration_id"));
        assertNull(RoutingController.uuidField(body, "notice_id"));
        assertEquals(CLIENT, RoutingController.uuidField(body, "client_id"));
        body.put("notice_id", "not-an-id");
        assertThrows(com.noticedesk.api.exception.AppValidationException.class, () -> RoutingController.uuidField(body, "notice_id"));
        // client only, no registration: the route asks for both (422), never a 500
        when(jdbc.queryForObject(contains("set_config"), anyMap(), eq(String.class))).thenReturn("ok");
        when(jdbc.queryForList(contains("FROM documents_inbox"), anyMap())).thenReturn(List.of(Map.of("inbox_id", REG)));
        body.remove("notice_id");
        RoutingController c = new RoutingController(jdbc, mock(AuditService.class), new AppProperties());
        assertThrows(com.noticedesk.api.exception.AppValidationException.class, () -> c.routeManually(REG, body));
    }
}
