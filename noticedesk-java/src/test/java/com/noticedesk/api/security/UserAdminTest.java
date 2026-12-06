package com.noticedesk.api.security;

import com.noticedesk.api.testsupport.TestSessions;
import com.noticedesk.api.testsupport.TestSessions.TestUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** User management is admin-only and always acts inside the admin's own firm. Synthetic ids and emails. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://localhost:5432/noticedesk_test",
        "spring.flyway.enabled=false"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class UserAdminTest {

    static final String TENANT_A = "00000000-0000-4000-8000-00000000000a";
    static final String TENANT_B = "00000000-0000-4000-8000-00000000000b";
    static final TestUser ADMIN_A = new TestUser("00000000-0000-4000-8000-0000000000a0", TENANT_A,
            "admin@firm-a.example", "managing_partner", 0);
    static final TestUser MEMBER_A = new TestUser("00000000-0000-4000-8000-0000000000a1", TENANT_A,
            "member@firm-a.example", "staff", 0);
    static final String USER_B = "00000000-0000-4000-8000-0000000000b1";

    @Autowired MockMvc mvc;
    @Autowired SessionTokenService tokens;
    @MockBean AuthStore store;
    @MockBean NamedParameterJdbcTemplate jdbc;
    @MockBean PlatformTransactionManager transactionManager;
    TestSessions sessions;

    @BeforeEach
    void setUp() {
        sessions = new TestSessions(tokens, store).register(ADMIN_A).register(MEMBER_A);
    }

    @Test
    void memberIsForbidden() throws Exception {
        mvc.perform(get("/v1/users").with(sessions.as(MEMBER_A))).andExpect(status().isForbidden());
        mvc.perform(post("/v1/users").with(sessions.as(MEMBER_A)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"X\",\"email\":\"x@firm-a.example\",\"password\":\"a-long-enough-passphrase\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/v1/users/" + MEMBER_A.userId() + "/disable").with(sessions.as(MEMBER_A)))
                .andExpect(status().isForbidden());
        verify(store, never()).createUser(any(), any(), any(), any(), any());
        verify(store, never()).setDisabled(any(), any(), anyBoolean());
    }

    @Test
    void anonymousIs401() throws Exception {
        mvc.perform(get("/v1/users")).andExpect(status().isUnauthorized());
    }

    @Test
    void adminCreatesUsersInTheirOwnFirmOnly() throws Exception {
        when(store.createUser(any(), any(), any(), any(), any())).thenReturn("00000000-0000-4000-8000-0000000000a2");
        mvc.perform(post("/v1/users").with(sessions.as(ADMIN_A)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"New Staff\",\"email\":\"New@Firm-A.example\",\"role\":\"manager\","
                                + "\"password\":\"a-long-enough-passphrase\",\"tenant_id\":\"" + TENANT_B + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.tenant_id").value(TENANT_A));
        verify(store).createUser(eq(TENANT_A), eq("New Staff"), eq("new@firm-a.example"), eq("manager"), startsWith("$2"));
    }

    @Test
    void adminCannotCreateClientRoleOrWeakPasswords() throws Exception {
        mvc.perform(post("/v1/users").with(sessions.as(ADMIN_A)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"C\",\"email\":\"c@firm-a.example\",\"role\":\"client\","
                                + "\"password\":\"a-long-enough-passphrase\"}"))
                .andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/v1/users").with(sessions.as(ADMIN_A)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"C\",\"email\":\"c@firm-a.example\",\"password\":\"short\"}"))
                .andExpect(status().isUnprocessableEntity());
        verify(store, never()).createUser(any(), any(), any(), any(), any());
    }

    @Test
    void duplicateEmailIs409() throws Exception {
        when(store.loginEmailTaken("dup@firm-a.example")).thenReturn(true);
        mvc.perform(post("/v1/users").with(sessions.as(ADMIN_A)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"D\",\"email\":\"dup@firm-a.example\",\"password\":\"a-long-enough-passphrase\"}"))
                .andExpect(status().isConflict());
    }

    @Test
    void adminOfFirmACannotTouchAUserOfFirmB() throws Exception {
        // the store only matches rows of the admin's firm: a firm B user is "not found"
        when(store.setPasswordHash(eq(USER_B), eq(TENANT_A), anyString())).thenReturn(false);
        when(store.setDisabled(USER_B, TENANT_A, true)).thenReturn(false);
        mvc.perform(post("/v1/users/" + USER_B + "/password").with(sessions.as(ADMIN_A))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"password\":\"a-long-enough-passphrase\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/v1/users/" + USER_B + "/disable").with(sessions.as(ADMIN_A)))
                .andExpect(status().isNotFound());
        verify(store, never()).setPasswordHash(any(), eq(TENANT_B), any());
        verify(store, never()).setDisabled(any(), eq(TENANT_B), anyBoolean());
    }

    @Test
    void listIsScopedToTheAdminsFirm() throws Exception {
        when(store.listUsers(TENANT_A)).thenReturn(List.of());
        mvc.perform(get("/v1/users").with(sessions.as(ADMIN_A)).param("tenant_id", TENANT_B))
                .andExpect(status().isOk());
        verify(store).listUsers(TENANT_A);
        verify(store, never()).listUsers(TENANT_B);
    }

    @Test
    void adminCannotDisableThemself() throws Exception {
        mvc.perform(post("/v1/users/" + ADMIN_A.userId() + "/disable").with(sessions.as(ADMIN_A)))
                .andExpect(status().isUnprocessableEntity());
    }
}
