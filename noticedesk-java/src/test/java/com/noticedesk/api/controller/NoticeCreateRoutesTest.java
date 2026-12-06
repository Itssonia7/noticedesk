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
 *   <li>POST /v1/notices answered 500: matters.deleted_at does not exist, the matters INSERT left out the NOT NULL law,
 *       and the INSERT parameters were built with Map.entry, which refuses a null optional date;</li>
 *   <li>then every notice the website adds answered 500: the website sends no ingest_channel and the default "manual"
 *       is not a value of the notices.ingest_channel CHECK;</li>
 * </ul>
 */
class NoticeCreateRoutesTest {

    private static final String TENANT = "00000000-0000-4000-8000-00000000000a";
    private static final UUID CLIENT = UUID.fromString("00000000-0000-4000-8000-000000000c01");
    private static final UUID REG = UUID.fromString("00000000-0000-4000-8000-000000000e01");
    private static final UUID MATTER = UUID.fromString("00000000-0000-4000-8000-000000000f01");

    private NamedParameterJdbcTemplate jdbc;
    private final List<String> sql = new ArrayList<>();
    private final List<Map<String, Object>> params = new ArrayList<>();

    @BeforeEach
    void setUp() {
        jdbc = mock(NamedParameterJdbcTemplate.class);
        TenantContextHolder.set(new AuthClaims("00000000-0000-4000-8000-0000000000a1", TENANT, null, "partner"));
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    private void record(String s, Map<String, Object> p) {
        sql.add(s);
        params.add(p);
    }

    private NoticeController noticeController(boolean registrationIsTheClients, String registrationType) {
        when(jdbc.queryForObject(contains("set_config"), anyMap(), eq(String.class))).thenReturn("ok");
        when(jdbc.queryForList(anyString(), anyMap())).thenAnswer(inv -> {
            String s = inv.getArgument(0);
            record(s, inv.getArgument(1));
            if (s.contains("FROM clients")) return List.of(Map.of("client_id", CLIENT));
            if (s.contains("FROM client_registrations")) {
                return registrationIsTheClients ? List.of(Map.of("registration_type", registrationType)) : List.of();
            }
            if (s.contains("FROM matters")) return List.of();   // no matter yet: one is created
            return List.of();
        });
        when(jdbc.queryForObject(contains("INSERT INTO matters"), anyMap(), eq(UUID.class))).thenAnswer(inv -> {
            record(inv.getArgument(0), inv.getArgument(1));
            return MATTER;
        });
        when(jdbc.queryForObject(contains("SELECT law FROM matters"), anyMap(), eq(String.class))).thenReturn(registrationType);
        when(jdbc.queryForObject(contains("INSERT INTO notices"), anyMap(), eq(UUID.class))).thenAnswer(inv -> {
            record(inv.getArgument(0), inv.getArgument(1));
            return UUID.randomUUID();
        });
        return new NoticeController(jdbc, mock(AuditService.class), new AppProperties());
    }

    private static NoticeController.CreateNoticeRequest request(String law) {
        // only the required fields: every optional field (dates, assignee, issue) is null
        return new NoticeController.CreateNoticeRequest(CLIENT, REG, law, "scn_73", null, null, null, null, null, null,
                null, null, null, null, null);
    }

    @Test
    void createNoticeWithOnlyTheRequiredFieldsCreatesTheMatterWithItsLaw() {
        Map<String, Object> out = noticeController(true, "GST").createNotice(request(null));
        assertEquals(MATTER, out.get("matter_id"));
        int m = indexOf("INSERT INTO matters");
        assertTrue(sql.get(m).contains("law"), sql.get(m));
        assertEquals("GST", params.get(m).get("law"));
        assertFalse(sql.stream().anyMatch(s -> s.contains("FROM matters") && s.contains("deleted_at")), sql.toString());
        Map<String, Object> notice = params.get(indexOf("INSERT INTO notices"));
        assertEquals("GST", notice.get("law"));
        assertTrue(notice.containsKey("due"));
        assertNull(notice.get("due"));
        // the website sends no ingest_channel; "manual" (the old default) is not a value of the CHECK
        assertEquals("web_upload", notice.get("channel"));
    }

    @Test
    void anIngestChannelOutsideTheCheckIs422() {
        NoticeController c = noticeController(true, "GST");
        var req = new NoticeController.CreateNoticeRequest(CLIENT, REG, "GST", "scn_73", null, null, null, null, null, null,
                null, null, null, null, "manual");
        assertThrows(AppValidationException.class, () -> c.createNotice(req));
        assertEquals("email", NoticeController.ingestChannel("email"));
    }

    @Test
    void aNoticeLawOtherThanTheRegistrationTypeIs422NotADatabaseError() {
        NoticeController c = noticeController(true, "IT");
        assertThrows(AppValidationException.class, () -> c.createNotice(request("GST")));
    }

    @Test
    void anotherClientsRegistrationIs404() {
        NoticeController c = noticeController(false, "GST");
        assertThrows(NotFoundException.class, () -> c.createNotice(request("GST")));
    }

    private int indexOf(String fragment) {
        for (int i = 0; i < sql.size(); i++) if (sql.get(i).contains(fragment)) return i;
        fail("no statement with " + fragment + " in " + sql);
        return -1;
    }

}
