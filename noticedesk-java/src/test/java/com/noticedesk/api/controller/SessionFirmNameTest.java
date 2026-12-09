package com.noticedesk.api.controller;

import com.noticedesk.api.security.AuthClaims;
import com.noticedesk.api.security.TenantContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** GET /v1/session carries the signed-in user's own name and the firm's name (the website shows them, not a demo identity). */
class SessionFirmNameTest {

    private static final String TENANT = "00000000-0000-4000-8000-00000000000a";
    private static final String USER = "00000000-0000-4000-8000-0000000000a1";

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    @Test
    void theSessionNamesTheUserAndTheFirm() {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.queryForObject(contains("set_config"), anyMap(), eq(String.class))).thenReturn("ok");
        when(jdbc.queryForList(contains("FROM users"), anyMap())).thenReturn(List.of(Map.of("user_id", USER,
                "name", "Asha Partner", "email", "asha@example.test", "role", "partner")));
        when(jdbc.queryForList(contains("FROM tenants"), anyMap(), eq(String.class))).thenReturn(List.of("Example Associates"));
        TenantContextHolder.set(new AuthClaims(USER, TENANT, "asha@example.test", "partner"));

        Map<String, Object> s = new SessionController(jdbc).getSession();
        assertEquals("Asha Partner", s.get("name"));
        assertEquals("Example Associates", s.get("firm_name"));
        assertEquals(TENANT, s.get("tenant_id"));
    }
}
