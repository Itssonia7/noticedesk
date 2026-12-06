package com.noticedesk.api.security;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** With AUTH_DEV_HEADERS_ENABLED=true in development the X-Dev-* headers identify the caller (local curl use). */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://localhost:5432/noticedesk_test",
        "spring.flyway.enabled=false",
        "noticedesk.environment=development",
        "noticedesk.auth.dev-headers-enabled=true"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class DevHeaderFlagTest {

    static final String USER = "00000000-0000-4000-8000-0000000000a1";
    static final String TENANT = "00000000-0000-4000-8000-00000000000a";

    @Autowired MockMvc mvc;
    @MockBean AuthStore store;
    @MockBean NamedParameterJdbcTemplate jdbc;
    @MockBean PlatformTransactionManager transactionManager;

    @Test
    void devHeadersWorkOnlyWhenTheFlagIsOn() throws Exception {
        when(jdbc.queryForList(contains("FROM users WHERE user_id"), anyMap())).thenReturn(List.of(
                Map.of("user_id", USER, "name", "Synthetic User", "role", "staff")));
        mvc.perform(get("/v1/session").header("X-Dev-User-Id", USER).header("X-Dev-Tenant-Id", TENANT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tenant_id").value(TENANT));
        mvc.perform(get("/v1/session")).andExpect(status().isUnauthorized());
    }
}
